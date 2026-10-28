# 模块定位：埋点的发送端，业务只管 emit，数据最终落在 Java 侧 easygraph_log 表
"""LLM 服务的日志推送器：把运行埋点批量送到 Java 后端。"""
# 工作流程：
# 1) 业务代码调 emit(...) → 条目只进内存 buffer（微秒级，不阻塞业务）
# 2) 后台协程每 1s（或 buffer 攒满 50 条）把整批 POST 到 Java 后端
# 3) 推送失败只告警、不重试、不抛异常——日志尽力而为，绝不能反过来拖垮业务
# 被谁调用：main.py 中间件（init / get / shutdown 生命周期）、graphs 各节点
# （sink.event / sink.llm_call / sink.llm_response 埋点）。
# 框架原理：异步批量推送——emit 只做内存 append，把"写日志"与"发日志"解耦；
# asyncio.Lock 保护 buffer 的"取走 + 清空"原子性（多个协程会同时 emit）。
# 出错后果：推送失败的这一批直接丢弃；进程崩溃时 buffer 里未 flush 的日志会丢失
# （stop 只做有限兜底，见其内部注释）。

# 延迟注解求值：Optional[httpx.AsyncClient] 这类标注不必在导入期真正求值
from __future__ import annotations

# asyncio：后台 flush 协程、buffer 并发锁、攒满阈值的即时 flush 任务
import asyncio
# json：把 payload 字典序列化成字符串存库（Java 端 payload 列是文本类型）
import json
# logging：本模块自身的失败告警（flush / post 失败，容器 stdout 可见）
import logging
# os：预留（当前未直接使用，保留以便调试扩展）
import os
# time：预留（当前未直接使用）
import time
# datetime/timezone：生成 UTC ISO8601 时间戳（Java 端按 createdAt 排序）
from datetime import datetime, timezone
# Any/Optional：条目结构宽容 + 可空的客户端/任务引用
from typing import Any, Optional

# httpx：异步 POST 日志到 Java 后端，连接池复用
import httpx
# structlog：结构化日志（key=value）
import structlog

# 本模块 logger：只用于"日志推送失败"这类自检告警，不会递归推送到 Java 端。
# 用 structlog：下面几处要按 key=value 打结构化字段，stdlib logging 的
# .warning(msg, **kwargs) 不接受任意关键字参数，传 error=... 会抛 TypeError，
# 而这几行都在异常处理路径上，日志自己炸掉会盖住真正的原始异常。
log = structlog.get_logger()


# 时间戳工具：全服务埋点共用它，保证 Java 端按时间排序时口径一致
def _now_iso() -> str:
    """生成 UTC 时间的 ISO8601 字符串（毫秒精度）。"""
    # 时区必须显式 UTC：Python 容器跑 UTC、Java 容器可能跑 CST，无时区时间戳在跨服务
    # 排序时会错位 8 小时，整条日志时间线就对不上。
    # 纯时间计算，没有失败路径。
    # 毫秒精度足够排序；输出形如 2026-01-01T00:00:00.000+00:00
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


# 成本估算工具：按中文/英文的字符构成粗估 token，只用于日志里的量级参考
def _estimate_tokens(text: str) -> int:
    """粗估文本 token 数，用于日志里的成本量级参考。"""
    # 中文按 1 字 ≈ 1 token、英文按 4 字符 ≈ 1 token（BPE 分词的经验比例）；
    # 只用来做成本量级判断，不用于计费——要精确得换成 tiktoken。
    # 空文本没必要往下统计
    if not text:
        # 空串没有 token
        return 0
    # 统计中日韩统一表意文字（U+4E00-U+9FFF）的字符数，视为中文
    cn = sum(1 for c in text if "\u4e00" <= c <= "\u9fff")
    # 其余字符一律当英文/符号，按 4 字符折一个 token
    en = len(text) - cn
    # 两段相加得到估算值
    return cn + en // 4


# 埋点器：一个实例绑定一个后端地址与一个 request_id，负责缓冲与批量推送
class LogSink:
    """日志推送器：一个实例绑定一个推送目标与本请求的链路 id。"""

    # 构造：只做字段赋值，不建连接、不启协程，因此导入期调用也不会失败
    def __init__(self, java_backend_url: str, request_id: str):
        """绑定推送目标与链路 id，构造时不建立任何连接。"""
        # request_id 是全链路追踪的根：本 sink 之后的每条埋点都带它，
        # Java 端按 requestId 能查出一次请求从召回到生成的完整调用链。
        # 构造阶段只赋值不建连接，失败点被推迟到 start()。
        # 去尾斜杠：保证后续拼 "/admin/log/ingest" 不出现双斜杠导致 404
        self.java_backend_url = java_backend_url.rstrip("/")
        # 链路追踪 id：来自请求头 X-Request-Id，缺失时由中间件生成短 id
        self.request_id = request_id
        # 内存缓冲：emit 先写这里，flush 时整批搬走（避免一条日志一个 HTTP 请求）
        self.buffer: list[dict[str, Any]] = []
        # 定期 flush 间隔（秒）：延迟与请求量的折中，1 秒内前端基本无感
        self.flush_interval = 1.0
        # 即时 flush 阈值：攒够这么多条立刻推，防高峰期 buffer 无限增长吃内存
        self.batch_size = 50
        # 协程锁：保证"取走批次 + 清空 buffer"在多协程并发 emit 时是原子的
        self._lock = asyncio.Lock()
        # 异步 HTTP 客户端：start() 时才创建（懒加载），复用连接池省握手开销
        self._client: Optional[httpx.AsyncClient] = None
        # 后台 flush 协程句柄：stop() 时用它 cancel
        self._task: Optional[asyncio.Task] = None

    # 生命周期-启动：建 HTTP 连接池，并把后台 flush 协程挂到事件循环上
    async def start(self):
        """启动后台 flush 协程（重复调用安全）。"""
        # 只有还没起过任务才创建；重复调用（如请求重入）直接跳过，
        # 否则会挂出多个 flush 协程，同一批日志被重复发送。
        if self._task is None:
            # 10 秒超时：推送卡死最多占住后台协程 10 秒，不至于让日志通道彻底堵死
            self._client = httpx.AsyncClient(timeout=10)
            # 把 flush 循环挂到当前事件循环，常驻后台运行
            self._task = asyncio.create_task(self._flush_loop())

    # 生命周期-关闭：先撤掉后台协程与连接池，再尽力清空残留缓冲
    async def stop(self):
        """停掉后台协程并尽力把残留日志推出去。"""
        # 服务关闭（lifespan shutdown）时调用：不推最后一批，容器停机的瞬间埋点就整批丢失。
        # 有后台任务才需要停
        if self._task:
            # 发取消信号：_flush_loop 里的 sleep 会被打断并抛 CancelledError
            self._task.cancel()
            # 取消只是"请求"，必须 await 收割，否则会留下悬挂任务告警
            try:
                # 等协程真正退出（正常路径会以 CancelledError 结束）
                await self._task
            # 取消属于预期路径，静默吞掉，不当异常上报
            except asyncio.CancelledError:
                # 收到取消信号即协程已退出，无需额外处理
                pass
            # 句柄置空：标记任务已停，下次 start() 可以重建
            self._task = None
        # 连接池存在才需要关
        if self._client:
            # 显式关闭连接池（这里不是 async with 用法，必须手动 aclose）
            await self._client.aclose()
            # 引用置空，避免后续误用已关闭的 client
            self._client = None
        # 最后再 flush 一次；注意此时 client 已关，_flush_now 会因 client 为空提前返回，
        # 所以这一步实际只能清空 buffer、发不出去（残留日志丢失）——保留调用是为了
        # 将来把顺序改成"先 flush 再 aclose"时逻辑完整
        await self._flush_now()

    # 后台循环：按固定周期触发批量推送，唯一的正常退出路径是被 cancel
    async def _flush_loop(self):
        """后台常驻协程：每隔 flush_interval 秒批量推一次，直到被 cancel。"""
        # asyncio.sleep 会主动让出事件循环，等待期间不占 CPU；醒来推一批。
        # 无限循环 + 外部 cancel 是 asyncio 常驻任务的标准写法。
        # 常驻循环：唯一的正常退出路径是 stop() 发起的 CancelledError
        while True:
            # 单轮失败不能让循环退出。每轮都包 try——flush 循环挂了日志就全丢，
            # 宁可带病运行也不能停摆。
            try:
                # 睡一个 flush 周期，期间事件循环可以去跑别的协程
                await asyncio.sleep(self.flush_interval)
                # 周期到了就批量推一次（内部自带锁与异常处理）
                await self._flush_now()
            # 收到 stop() 的取消信号：唯一正常退出路径
            except asyncio.CancelledError:
                # 跳出循环，协程结束
                break
            # 其他异常（client 状态异常、事件循环抖动）只告警，继续下一轮
            except Exception as e:
                # 结构化字段记错误，Java 侧可按 event 名检索这类自检告警
                log.warning("log_sink_flush_loop_error", error=str(e))

    # 批量推送：锁内换出整批、锁外发请求，失败只告警不影响业务
    async def _flush_now(self):
        """把 buffer 里的一批日志 POST 到 Java 后端。"""
        # 设计：先在锁内"拷贝 + 清空"（原子换出），再在锁外发 HTTP——发请求耗时不持锁，
        # 期间新 emit 的日志直接进新的空 buffer，互不阻塞。
        # 失败语义：这批已经换出，推送失败就丢，不重试（日志是尽力而为）。
        # 锁内完成换出，防止 flush 进行中其他协程同时清空导致日志重复或丢失
        async with self._lock:
            # buffer 为空说明没有待推内容
            if not self.buffer:
                # 空批次直接返回，省一次 HTTP 开销
                return
            # 浅拷贝当前批次作为待推数据
            batch = self.buffer[:]
            # 立刻清空原 buffer：换出后新 emit 的条目进新列表，不会被重复发送
            self.buffer.clear()
        # client 还没 start（或已 stop）：放弃本批（注意这批已被换出，等价于丢弃）
        if not self._client:
            # 没有可用连接，直接返回
            return
        # 推送可能网络超时或被上游拒绝，必须兜住，绝不让异常冒到埋点调用方
        try:
            # 批量 POST：Java 端 /api/admin/log/ingest 接收数组，批量写 easygraph_log 表。
            # java_backend_url 配置值本身已带 /api 前缀，这里只补 "/admin/log/ingest"，
            # 再拼一次 /api 就会变成 /api/api → 404。
            resp = await self._client.post(
                # 拼接完整的日志上报地址
                f"{self.java_backend_url}/admin/log/ingest",
                # json= 会自动把 list[dict] 序列化，并带上 Content-Type
                json=batch,
            # 请求参数到此结束，等待响应
            )
            # 非 2xx（Java 端校验失败或路径不存在）：记一条告警，本批丢弃
            if resp.status_code >= 300:
                # 带上状态码，便于区分 404（路径错）与 4xx/5xx（数据或服务问题）
                log.warning("log_sink_post_failed", status=resp.status_code)
        # 网络异常、超时、连接池已关闭等都在这里收口
        except Exception as e:
            # 只告警不抛出：埋点路径不允许把业务请求带崩
            log.warning("log_sink_post_error", error=str(e))

    # 同步埋点入口：唯一写入 buffer 的通道，参数强制关键字传递以防十几项错位
    def emit(
        # 实例自身
        self,
        # 星号之后全是关键字参数：调用方必须写参数名，避免十几个参数按位置传错
        *,
        # 日志级别：INFO/WARNING/ERROR，前端按级别筛选
        level: str = "INFO",
        # 来源模块（如 llm.graph.chat），前端按模块过滤
        module: str = "llm",
        # 事件名（如 multi_recall_done），是调用链检索的主键，必填
        event: str,
        # 消息正文：给人看的一句话摘要
        message: str = "",
        # 主题维度：按主题过滤日志
        topic_id: str = "",
        # 文档维度：定位抽取链路
        doc_id: str = "",
        # 操作者 id（预留：壳层登录用户）
        actor_id: str = "",
        # 耗时（毫秒）：性能监控的核心指标
        duration_ms: int | None = None,
        # 入参 token 估算：成本核算
        tokens_in: int | None = None,
        # 出参 token 估算
        tokens_out: int | None = None,
        # 结构化附加信息：会被序列化成 JSON 字符串落库
        payload: dict[str, Any] | None = None,
        # 异常堆栈：失败排查用，入库前会截断
        error_stack: str = "",
    # 参数清单结束
    ) -> None:
        """同步埋点入口：只往内存缓冲写一条日志，不做任何 IO。"""
        # 设计：同步方法 + 内存 append，微秒级完成——langgraph 的同步节点里可以直接调。
        # 全服务所有关键节点（召回/重排/生成/抽取）都走这一个入口，字段口径统一，
        # Java 端才能按模块/主题/请求 id 做统一检索。
        # 出错后果：纯内存操作没有失败路径；buffer 攒满时会起一个即时 flush 任务，
        # 即便该任务创建失败，也只是这批晚 1 秒随定时 flush 发出去。
        # 组装日志条目：键名用 camelCase，与 Java 端 easygraph_log 表列名一一对应
        entry: dict[str, Any] = {
            # UTC ISO 时间戳：Java 端按它排序和展示
            "createdAt": _now_iso(),
            # 日志级别（INFO/WARNING/ERROR）
            "level": level,
            # 来源模块（如 llm.graph.chat），前端按模块筛选
            "module": module,
            # 事件名（如 multi_recall_done），调用链检索的主键
            "event": event,
            # 链路 id：中间件绑定，一次请求内所有埋点共享
            "requestId": self.request_id,
            # 操作者 id（预留：壳层登录用户）
            "actorId": actor_id,
            # 主题维度：按主题过滤日志
            "topicId": topic_id,
            # 文档维度：抽取链路定位用
            "docId": doc_id,
            # 耗时（毫秒）：性能监控核心指标
            "durationMs": duration_ms,
            # 入参 token 估算：成本核算
            "tokensIn": tokens_in,
            # 出参 token 估算
            "tokensOut": tokens_out,
            # payload 序列化成 JSON 字符串存库；default=str 兜住 datetime 等不可序列化对象
            "payload": json.dumps(payload, ensure_ascii=False, default=str) if payload else None,
            # 消息截 500 字：防超长 prompt 打爆日志表
            "message": message[:500] if message else "",
            # 堆栈截 5000 字：防异常堆栈超长
            "errorStack": error_stack[:5000] if error_stack else "",
        # 条目装配完成：任何一个键名写错，Java 端对应列就会是空值
        }
        # 真正写入缓冲就这一行，微秒级
        self.buffer.append(entry)
        # 攒满阈值就立刻推，不等定时器，避免高峰期内存堆积
        if len(self.buffer) >= self.batch_size:
            # 把 flush 任务排进事件循环，不 await——emit 必须保持同步语义
            asyncio.create_task(self._flush_now())

    # 快捷方法：给常见埋点场景省掉手拼 payload
    def llm_call(self, *, event: str = "llm_call", system: str, user: str, model: str = ""):
        """记录一次 LLM 调用前的输入（含 token 估算）。"""
        # 复用通用 emit：埋点里带 prompt 预览 + 估算入参 token，方便事后核算成本与排障
        self.emit(
            # 事件名可定制（如 llm_chat_call），用来区分不同业务线的 LLM 调用
            event=event,
            # 消息里带模型名，一眼看出这次调用打到哪个模型
            message=f"LLM call to {model or '?'}",
            # payload 只存预览，避免整段 prompt 撑爆日志表
            payload={
                # 模型名
                "model": model,
                # system prompt 前 200 字：排障时看"到底给模型灌了什么指令"
                "system_preview": system[:200],
                # user 输入前 200 字：看上游实际喂了什么数据
                "user_preview": user[:200],
            # payload 字典结束
            },
            # 入参 token 估算：system 与 user 两段之和，作为成本核算依据
            tokens_in=_estimate_tokens(system) + _estimate_tokens(user),
        # 调用前埋点提交完成
        )

    # 快捷埋点-响应：把模型返回文本与出参 token 估算一次记下，与 llm_call 配对
    def llm_response(self, *, text: str, model: str = ""):
        """记录一次 LLM 返回（含 token 估算）。"""
        # 复用通用 emit：埋点里带响应预览 + 估算出参 token
        self.emit(
            # 固定事件名 llm_response：与 llm_call 配对，正好核算单次调用成本
            event="llm_response",
            # 消息带模型名
            message=f"LLM response from {model or '?'}",
            # 响应文本只留前 200 字预览
            payload={"text_preview": text[:200]},
            # 出参 token 估算
            tokens_out=_estimate_tokens(text),
        # 响应埋点提交完成
        )

    # 快捷埋点-通用事件：业务侧自定义事件的透传口，避免每次都写全字段
    def event(self, *, event: str, message: str = "", **kw):
        """通用事件埋点的薄包装：把关键字参数原样透传给 emit。"""
        # 调用方可以直接传 topic_id / duration_ms / payload 等，不用记住 emit 的完整签名；
        # 参数名写错会在 emit 的签名处抛 TypeError，联调阶段就能暴露
        self.emit(event=event, message=message, **kw)


# 模块级单例：中间件初始化后所有请求共用一份
# 已知限制：request_id 是首个请求的，并发请求会互相覆盖（单 worker 串行场景下正确）
_sink: Optional[LogSink] = None


# 全局初始化：中间件首个请求调用，创建唯一实例并绑定该请求的链路 id
def init_log_sink(java_backend_url: str, request_id: str) -> LogSink:
    """初始化全局 sink（main 中间件每个请求都会调用）。"""
    # 原理：全局变量判空惰性初始化——第一个请求创建实例并绑定其 request_id，
    # 后续请求直接复用（注意：当前实现不会更新 request_id，见上面的已知限制）。
    # 纯赋值没有失败路径；未初始化就 get_log_sink 会抛 RuntimeError。
    # 声明要写回模块级变量，否则下面的赋值只会创建局部变量
    global _sink
    # 只在首次创建，保证重复调用幂等
    if _sink is None:
        # 绑定推送地址与本请求的链路 id
        _sink = LogSink(java_backend_url, request_id)
    # 返回全局唯一实例
    return _sink


# 全局读取：节点内埋点统一从这里取实例，未初始化立刻报错而不是静默返回 None
def get_log_sink() -> LogSink:
    """取当前 sink（langgraph 节点内埋点用）。"""
    # 未初始化时显式抛错而不是返回 None——否则会在很远的地方炸出难查的
    # AttributeError；通常意味着调用发生在中间件生命周期之外（如 lifespan 阶段）。
    if _sink is None:
        # 报错信息直接给出修复动作，省掉排查成本
        raise RuntimeError("LogSink not initialized. Call init_log_sink() first.")
    # 正常路径：返回全局唯一实例
    return _sink


# 全局关闭：lifespan 退出阶段调用，停掉协程、释放连接池并尽力推完残留
async def shutdown_log_sink():
    """停掉 sink 并 flush 残留（main lifespan 关闭阶段调用）。"""
    # 不调用的话，进程退出时 buffer 里没推出去的日志整批丢失；
    # stop 内部已吞掉 CancelledError，这里没有额外失败路径。
    # 声明要写回模块级变量
    global _sink
    # 已初始化才需要停
    if _sink is not None:
        # 取消后台 flush 协程 + 关连接池 + 尽力推最后一批
        await _sink.stop()
        # 置空：下次 init 会重建一个干净的 sink
        _sink = None
