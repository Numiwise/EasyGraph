# 模块定位：本服务访问 lightrag-server 的唯一出口，只做 HTTP 收发，不做编排
"""LightRAG 客户端（HTTP 调独立 lightrag-server 容器）。"""

# 定位：lightrag 是纯粹的"抽取 + 检索"工具容器，LLM 编排全在本服务（langgraph）。
# 原设计是 Python 直调（import lightrag），但容器化后不可行：
#   - 本服务镜像是 python:3.11-slim，lightrag fork 要求 python 3.12
#   - 走 HTTP 同样满足"壳掌控 LLM、lightrag 只干活"的边界，且部署解耦
#
# lightrag 容器（easygraph-lightrag）WORKSPACE=all_topics（单实例大图），
# 本客户端所有请求带 LIGHTRAG-WORKSPACE 头（workspace 选择机制）。
#
# 被谁调用：
# - ainsert_document → graphs/extract.py 的 call_lightrag_extract_node（抽取流程核心步）
# - aquery_data      → retrieval/lightrag_recall.py（问答 4 路召回中的 3 路代理）
# - get_lightrag     → routers/health.py（探活，run_in_executor 线程池执行）
#
# 原理（httpx 异步）：httpx.AsyncClient 是纯异步 HTTP 客户端，await 期间事件
# 循环可切换去处理其他协程——4 路召回能并发的根基就在这里；每次请求新建
# AsyncClient（async with）虽牺牲一点连接复用，但换来"连接生命周期确定性关闭"。
# 出错后果：网络不通/超时抛 httpx.ConnectError/TimeoutException，非 2xx 时
# raise_for_status 抛 HTTPStatusError——本层不吞异常，由调用方决定降级方式。
from __future__ import annotations

# httpx：异步/同步双模式 HTTP 客户端（异步用于业务调用，同步仅探活）
import httpx
# Any：请求体 dict 的类型标注
from typing import Any

# get_settings：读 lightrag 容器地址与 workspace 配置
from app.settings import get_settings


# 内部工具：拼基地址，后面所有端点都在它的返回值上追加路径
def _base_url() -> str:
    """取 lightrag 容器基地址（去尾部 / 保证拼路径不出现双斜杠）。"""

    # 原理：配置里的地址可能带/不带尾斜杠，统一 rstrip 后拼接是防御性写法；
    # 少了这一步会出现 //health 这类路径，部分网关会直接 404。
    # 出错后果：配置错地址时后续请求连接失败，由调用方按超时/拒绝处理。
    #
    # get_settings 是 lru_cache 单例，这里是纯内存读取
    return get_settings().lightrag_base_url.rstrip("/")


# 内部工具：构造请求头，把 workspace 选择显式带给 lightrag-server
def _headers() -> dict[str, str]:
    """构造请求头：LIGHTRAG-WORKSPACE 指定目标工作空间。"""

    # 业务含义：workspace=all_topics 是"所有主题共享一张大图"架构的关键——
    # 头缺失时 lightrag-server 用默认 workspace，会导致抽取/召回打到空图
    # （查不到任何数据但不报错，是隐蔽事故）。
    # 出错后果：ws 为空时返回空 dict（不带头），此时结果取决于服务端默认值。
    #
    # 读 workspace 配置（默认 all_topics，见 settings）
    ws = get_settings().lightrag_workspace
    # workspace 非空才带头：保持"显式配置才生效"的语义
    return {"LIGHTRAG-WORKSPACE": ws} if ws else {}


# 探活入口：health 端点把它丢进线程池调用，用同步 HTTP 判断 lightrag 容器是否可用
def get_lightrag() -> dict:
    """同步探活（health.py 用）。lightrag /health 返回 healthy 才算 ready。"""

    # 原理：故意用同步 httpx.get——调用方（health 端点）会通过
    # loop.run_in_executor 把它丢进线程池，不阻塞事件循环。
    # 出错后果：连接拒绝/超时/非 healthy 三种情况都会抛异常，health 端点
    # 捕获后把 lightrag_ready 置 False（degraded），绝不在这里返回假成功。
    #
    # 同步 GET /health，5 秒超时（探活要快失败，快速暴露依赖故障）
    resp = httpx.get(f"{_base_url()}/health", timeout=5.0)
    # 非 2xx 直接抛 HTTPStatusError（如 503 = lightrag 内部依赖挂了）
    resp.raise_for_status()
    # 解析 JSON 响应体（{"status": "healthy", ...}）
    data = resp.json()
    # 二次校验业务状态：HTTP 200 不代表 healthy（lightrag 可能返回 degraded）
    if data.get("status") != "healthy":
        # 抛 RuntimeError：health 端点据此判 degraded，避免假阳性探活
        raise RuntimeError(f"lightrag not healthy: {data.get('status')}")
    # 探活通过，返回原始数据（调用方目前只关心是否抛异常）
    return data


# 文档入库入口：抽取图把原文交给它，由 lightrag 内部完成 chunk、实体抽取与入图
async def ainsert_document(doc_id: str, text: str) -> dict:
    """异步插入文档（主题抽取工作流调用）。"""

    # 走 lightrag /documents/text：它内部完成 chunk + 实体抽取 + 入图，
    # workspace=all_topics 所以统一写进大图（主题归属由壳层 docId 映射维护）。
    # 业务含义：抽取流程的核心步——文档原文进去，实体/关系写入 Neo4j + 向量库；
    # 这一步失败 = 文档不入图，后续问答召回不到它。
    # 出错后果：600 秒超时兜底长文档（内部跑 LLM 很慢）；超时/异常由
    # call_lightrag_extract_node 捕获转为软失败（error 字段），Java 可重试。
    #
    # async with：请求结束（无论成败）一定关闭 AsyncClient，防连接泄漏
    async with httpx.AsyncClient(timeout=600.0) as client:
        # POST 文档：ids=[doc_id] 让 lightrag 用幂等 id 入库（重复插入覆盖而非重复建）
        resp = await client.post(
            # 目标路径：/documents/text 是"直接喂纯文本入库"的端点
            f"{_base_url()}/documents/text",
            # text=全文原文；ids 列表形式是 lightrag API 契约（单文档单 id）
            json={"text": text, "ids": [doc_id]},
            # workspace 头：保证写进共享大图而非默认空间
            headers=_headers(),
        # 请求参数结束，拿到响应对象
        )
        # 非 2xx 抛异常（如 500 = lightrag 内部 LLM 调用失败），由上层软失败处理
        resp.raise_for_status()
        # 返回原始 JSON：data 字段含 entities/relationships/chunks（tag_with_topic 消费）
        return resp.json()


# 召回入口：问答图的三路召回共用这一个 HTTP 通道，差别只在 mode 与条数参数
async def aquery_data(
    # question：用户问题原文，LightRAG 内部据此做向量/图/关键词检索
    question: str,
    # mode：召回模式（naive 纯向量 / local 一跳图 / global 全局关系 / hybrid / mix）
    mode: str = "mix",
    # only_need_context：True 只要结构化上下文，不触发 LLM 生成
    only_need_context: bool = True,
    # top_k：图谱侧（实体/关系）返回条数上限，None 表示用 LightRAG 默认值
    top_k: int | None = None,
    # chunk_top_k：文本片段返回条数上限，与 top_k 分开控制候选池规模
    chunk_top_k: int | None = None,
    # max_total_tokens：LightRAG 内部上下文 token 预算，None 表示用服务端默认
    max_total_tokens: int | None = None,
    # enable_rerank：是否启用 LightRAG 内层 rerank，默认关（壳侧统一重排）
    enable_rerank: bool = False,
    # 返回值：/query/data 的原始 JSON（{"status","message","data","metadata"}）
) -> dict:
    """异步查询大图（问答 4 路召回中 naive/local/mix 三路的统一 HTTP 通道）。"""

    # workspace=all_topics，永远拿大图。
    # 5 个 mode 全部支持（naive / local / global / hybrid / mix）。
    # 返回 lightrag /query/data 原始 JSON：{"status","message","data":{...},"metadata"}，
    # 调用方（lightrag_recall）按 result["data"] 解析，结构兼容。
    # 业务含义：问答流程是"召回 → 融合去重 → 壳侧 rerank → 拼 prompt 生成"，
    # 本函数只负责第一步的一条通道；only_need_context=True 时省掉一次 LLM 生成。
    # enable_rerank=False：关掉 LightRAG 内层 rerank——内层分数不透出到
    # /query/data，且壳侧统一用专用 reranker 重排一次，内层再 rank 属于重复付费。
    # top_k / chunk_top_k：显式传参放大召回广度（不依赖 lightrag 容器 .env 默认值）。
    # max_total_tokens：LightRAG 侧的上下文预算；太小会在内部把候选 chunk 截掉，
    # 放大它才能拿到完整的召回池（不影响最终 prompt，prompt 由壳侧 rerank 控制）。
    # 出错后果：180 秒超时兜底 mix 模式（图+向量都算，最慢的路）；异常向上
    # 传给 gather(return_exceptions=True) 做单路降级；若不降级，单路超时会让整条
    # 问答请求 HTTP 500。
    #
    # 只把显式给了值的参数放进请求体：None 让 lightrag 用自己的默认值
    payload: dict[str, Any] = {
        # query：用户问题，lightRAG 内部按 mode 做检索
        "query": question,
        # mode：naive(纯向量)/local(1跳图扩展)/mix(图+向量混合)等
        "mode": mode,
        # True：只要上下文不要 LLM 生成（省一次 LLM 调用）
        "only_need_context": only_need_context,
        # 非流式：一次性拿全量 JSON（召回阶段不需要逐 delta）
        "stream": False,
        # 关掉内层 rerank（壳侧统一重排，见 retrieval/rerank.py）
        "enable_rerank": enable_rerank,
    # 基础请求体构造结束
    }
    # 只有调用方显式给了值才覆盖：避免把 None 发给服务端改变其默认行为
    if top_k is not None:
        # 图谱侧条数：放大候选池，交给壳侧 rerank 精排
        payload["top_k"] = top_k
    # 同理，chunk 侧条数也是显式才覆盖
    if chunk_top_k is not None:
        # 文本片段条数：与 top_k 配合保证候选充足
        payload["chunk_top_k"] = chunk_top_k
    # token 预算同理，None 时让服务端用自身配置
    if max_total_tokens is not None:
        # 放大预算，避免服务端内部提前截断候选
        payload["max_total_tokens"] = max_total_tokens

    # 每次请求独立 client：180s 超时（查询比插入快，但仍需容忍大图遍历）
    async with httpx.AsyncClient(timeout=180.0) as client:
        # POST /query/data：结构化查询端点（区别于 /query 的文本答案端点）
        resp = await client.post(
            # 目标路径：/query/data 只回结构化数据，不回 LLM 生成的文本
            f"{_base_url()}/query/data",
            # 请求体：上面按需组装的 payload（紧凑 JSON，无多余字段）
            json=payload,
            # workspace 头：始终查共享大图
            headers=_headers(),
        # 请求参数结束，拿到响应对象
        )
        # 非 2xx 抛异常：4 路召回的 gather 会捕获此异常降级该路为空
        resp.raise_for_status()
        # 原始 JSON 交给 lightrag_recall 做字段标准化
        return resp.json()
