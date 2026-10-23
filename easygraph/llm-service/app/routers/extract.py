# 模块定位：/llm/extract 的传输层，同步与流式两种形态共用同一套抽取图。
"""/llm/extract —— 文档抽取（SSE 流式：每节点完成时吐一帧 progress）。"""
# 模块职责：抽取流程的 HTTP 入口，提供两种形态——POST /llm/extract 同步一次性返回结果
# （简单调用/测试用）、POST /llm/extract/stream 流式返回进度帧（前端实时展示抽取进度）。
# 被谁调用：Java 后端壳（/llm 前缀由 main.py include_router 挂载）。
# 流式帧协议（NDJSON，每帧一行 JSON）：meta → progress(10%) → progress(30%) →
# progress(70%) → progress(90%) → result(100%) → stream_end；任一阶段失败则
# error + stream_end 提前收尾。
# 出错后果：同步端点失败时 error 字段随响应体返回（HTTP 仍 200）；流式端点失败时
# 响应头已发出，只能以 error 帧传递——两者都不用 5xx 表达业务失败。
# 延迟注解求值，兼容 list[dict] 等新式标注
from __future__ import annotations

# NDJSON 帧序列化
import json
# 保留（logger 实际走 structlog）
import logging
# 流式生成器的类型标注，StreamingResponse 消费
from typing import AsyncIterator

# 结构化日志：抽取开始/各阶段失败均有 event 可查
import structlog
# 路由容器
from fastapi import APIRouter
# NDJSON 流式响应载体
from fastapi.responses import StreamingResponse

# 抽取工作流的 3 个核心节点：流式端点手动编排复用节点函数，不必每次编译整个图
from app.graphs.extract import (
    # 阶段 2：调 LightRAG /documents/text 做实体关系抽取
    call_lightrag_extract_node,
    # 阶段 1：读主题的 extraction prompt YML
    load_topic_prompt_node,
    # 完整工作流末节点（本文件同步端点经由图自动执行，流式端点不单独调它）
    return_to_java_node,
    # 阶段 3：给实体/关系打 topic 标签 + 字段映射
    tag_with_topic_node,
    # 以上四个节点函数就是抽取链路可复用的全部编排单元
)

# Pydantic 模型：请求校验 + 响应结构声明（OpenAPI 文档同步生成）
from app.schemas import ExtractRequest, ExtractResponse

# structlog bound logger
log = structlog.get_logger()
# main.py 以 prefix="/llm/extract" 挂载
router = APIRouter()


# 路由：Java 壳导入小文件或调试时走同步形态，一次拿到完整抽取结果
@router.post("")
# 端点处理函数：同步抽取，一次性返回实体/关系结果
async def extract(req: ExtractRequest) -> ExtractResponse:
    """文档抽取：返回结构化结果（同步，用于简单调用）。"""
    # 业务归属：抽取流程（非流式形态）。
    # 原理：async 端点 + await graph.ainvoke，整个 4 节点工作流跑完才返回；
    # 请求契约：ExtractRequest（doc_id/topic_id/text/file_type/sub_topic_names），
    # 响应模型 ExtractResponse 声明返回类型，FastAPI 据此再做一次出口校验/过滤。
    # 出错后果：工作流软失败时 error 字段带回；若端点本身抛异常则走 main.py
    # 的 unhandled_exception_handler 兜底 500——调用方必须同时看 HTTP 码和 error 字段。
    # 记抽取开始：doc_id + topic_id 是排障时定位"哪篇文档抽取失败"的主键
    log.info("extract.sync.start", doc_id=req.doc_id, topic_id=req.topic_id)

    # 局部导入 get_extract_graph：避免模块加载期就触发图的编译（保持导入轻量）
    from app.graphs.extract import get_extract_graph
    # 懒加载单例编译图（load→extract→tag→return 线性编排）
    graph = get_extract_graph()

    # 初始 state：langgraph 节点返回 partial dict，按 key merge 进这份 state 逐节点累积
    result = await graph.ainvoke({
        # topic_file 主键，回传时原样带回
        "doc_id": req.doc_id,
        # 主题 id，prompt 加载与打标都要用
        "topic_id": req.topic_id,
        # 文档全文，LightRAG 抽取的输入
        "text": req.text,
        # 文件类型（text/pdf/md），当前仅透传记录
        "file_type": req.file_type,
        # 子主题名列表（prompt 注入用），None 归一为 []，最后一个字段传完即开始执行
        "sub_topic_names": req.sub_topic_names or []})

    # 把工作流 state 裁剪成对外的响应结构：只回传实体/关系/错误，内部中间态不外泄
    return ExtractResponse(
        # 原样回传，便于壳层对账
        doc_id=req.doc_id,
        # 原样回传
        topic_id=req.topic_id,
        # 打标后的实体列表；节点未写入时兜底空列表
        entities=result.get("entities", []),
        # 打标后的关系列表
        relations=result.get("relations", []),
        # 软失败信息（None 表示成功），交给 response_model 做出口校验后序列化
        error=result.get("error"))


# 路由：Java 壳把抽取当成「有进度条的任务」时走流式形态，前端边收帧边展示
@router.post("/stream")
# 端点处理函数：流式抽取，逐帧回报进度，长任务不阻塞前端
async def extract_stream(req: ExtractRequest):
    """SSE 流式文档抽取 —— 每节点完成时吐一帧 progress 帧。"""
    # 帧类型：meta 表示工作流启动；progress 是节点完成（{stage, pct, message}）；
    # result 是最终结果（{entities, relations, error}）；error 表示异常；
    # stream_end 表示结束（前端据此停止 loading）。
    # 业务归属：抽取流程（流式形态）。
    # 原理：与完整图等价的 4 阶段被"手动内联编排"进一个 async 生成器——每个阶段
    # 直接调节点函数而非 ainvoke 整图，这样才能在节点间隙插进度帧。
    # 出错后果：任何阶段失败都立即 error + stream_end 收尾，绝不挂住连接；
    # 由于响应头已先发出，失败只能靠帧表达，HTTP 状态码始终是 200。
    # 记流式抽取开始：text_len 用于评估 LightRAG 耗时（长文档抽取可达 1-2 分钟）
    log.info("extract.stream.start", doc_id=req.doc_id, topic_id=req.topic_id, text_len=len(req.text or ""))

    # 帧生成器：真正被 StreamingResponse 消费的异步迭代器
    async def gen() -> AsyncIterator[bytes]:
        """帧生成器：手动编排 4 阶段并逐帧 yield 进度。"""
        # 原理：StreamingResponse 每收到一个 yield 就写一次 socket；
        # 阶段间插入 progress 帧的代价是放弃 langgraph 的 state merge 自动化，
        # 改为手动在局部变量间传递中间结果。
        # ===== meta 帧 =====
        # 先发启动回执：前端立刻建立"进行中"状态，且拿到 doc/topic 用于展示
        yield _ndjson({
            # 帧类型：前端按 type 分发处理逻辑
            "type": "meta",
            # 文档主键，回显给前端做对账
            "doc_id": req.doc_id,
            # 主题 id，前端据此显示抽的是哪个主题
            "topic_id": req.topic_id})

        # 三个局部变量横跨 4 阶段传递中间结果（替代 langgraph 的 state merge）
        # 阶段 3 产出，默认空
        entities: list[dict] = []
        # 阶段 3 产出，默认空
        relations: list[dict] = []
        # 软失败信息，任一阶段失败时写入
        error: str | None = None

        # ===== 阶段 1：加载主题 prompt（10%）=====
        # 每阶段独立 try：失败互不拖累，且能定位是哪一阶段出错
        try:
            # 发 10% 进度帧：告诉前端当前在加载哪一主题的抽取 prompt
            yield _ndjson({"type": "progress", "stage": "loading_prompt", "pct": 10,
                           # 进度文案直接展示给用户，带上 topic_id 便于核对
                           "message": f"加载主题 {req.topic_id} 的抽取 prompt"})
            # 直接调节点函数（非 async，同步 IO 读 YML）；传最小 state 子集即可，节点只读它用到的 key
            state1 = load_topic_prompt_node({"topic_id": req.topic_id, "text": req.text})
            # 节点软失败：prompt YML 缺失/解析失败，flag 未置位
            if not state1.get("topic_prompt_loaded"):
                # 取节点错误信息，兜底统一文案
                error = state1.get("error") or "topic_prompt_load_failed"
                # 下发 error 帧
                yield _ndjson({"type": "error", "error": error})
                # 结束帧，前端停止等待
                yield _ndjson({"type": "stream_end"})
                # 阶段 1 失败即终止，后续阶段无输入可用
                return
        # 节点本身抛异常（如文件系统错误）在此兜住
        except Exception as e:
            # 带阶段前缀，前端/日志可直接定位失败阶段
            error = f"load_prompt_failed: {e}"
            # 把异常文本作为 error 帧下发
            yield _ndjson({"type": "error", "error": error})
            # 补结束帧，避免前端一直等流关闭
            yield _ndjson({"type": "stream_end"})
            # 生成器结束，连接随之关闭
            return

        # ===== 阶段 2：LightRAG 抽取（10% → 70%）=====
        # 单独 try：抽取是外部调用，网络层异常要能被兜住而不是中断整条流
        try:
            # 发 30% 进度帧：LightRAG 内部做 chunk + LLM 抽取，是最耗时段（1-2 分钟），提示用户耐心等待
            yield _ndjson({"type": "progress", "stage": "extracting", "pct": 30,
                           # 文案说明耗时预期，降低用户以为卡死的概率
                           "message": "LightRAG 正在抽取实体和关系（最长 1-2 分钟）"})
            # 调 LightRAG /documents/text 节点（同步封装，内部跑事件循环）；失败时节点软失败而非抛异常
            state2 = call_lightrag_extract_node({"doc_id": req.doc_id, "text": req.text, "topic_id": req.topic_id})
            # 原始抽取结果（lightrag 返回的 entities/relations 结构），供阶段 3 消费
            raw = state2.get("raw_extraction") or {}
            # LightRAG 调用失败：只记 warning，抽取结果为空但流程继续（允许产出空图谱）
            if state2.get("error"):
                # 把节点错误写进日志，后续仍会产出空实体列表
                log.warning("extract_lightrag_warn", error=state2["error"])
            # 发 70% 进度帧：抽取完成，进入打标阶段
            yield _ndjson({"type": "progress", "stage": "extracting_done", "pct": 70,
                           # 文案宣告进入打标阶段，让进度条有连续感
                           "message": "LightRAG 抽取完成，正在打主题标签"})
        # 网络层异常（连接拒绝/超时抛出而非软失败）
        except Exception as e:
            # 带阶段前缀，便于区分是 LightRAG 挂了还是代码问题
            error = f"lightrag_extract_failed: {e}"
            # 把异常文本作为 error 帧下发
            yield _ndjson({"type": "error", "error": error})
            # 补结束帧
            yield _ndjson({"type": "stream_end"})
            # 生成器结束，连接关闭
            return

        # ===== 阶段 3：主题打标（70% → 90%）=====
        # 单独 try：打标是纯内存操作，异常说明阶段 2 的 raw 结构异常
        try:
            # 把 raw_extraction 交给打标节点：字段映射 entity_name→name、src_id→source_chunk_ids、写 topic_id
            state3 = tag_with_topic_node({
                # 阶段 2 的产物，手动传递（等价于图的 state merge）
                "raw_extraction": raw,
                # 打标目标主题，写进每个实体/关系
                "topic_id": req.topic_id})
            # 打标后的实体，空抽取时为 []
            entities = state3.get("entities", [])
            # 打标后的关系
            relations = state3.get("relations", [])
            # 发 90% 进度帧：带上实体/关系数量，前端可即时展示规模
            yield _ndjson({"type": "progress", "stage": "tagging_done", "pct": 90,
                           # 文案带计数，用户能立刻判断抽取质量
                           "message": f"主题打标完成：{len(entities)} 实体 / {len(relations)} 关系"})
        # 打标是纯内存操作，异常通常意味着 raw 结构异常
        except Exception as e:
            # 带阶段前缀
            error = f"tagging_failed: {e}"
            # 把异常文本作为 error 帧下发
            yield _ndjson({"type": "error", "error": error})
            # 补结束帧
            yield _ndjson({"type": "stream_end"})
            # 生成器结束，连接关闭
            return

        # ===== 阶段 4：返回结果（100%）=====
        # result 帧承载最终结构化结果（等价同步端点的响应体），error 字段传递软失败
        yield _ndjson({
            # 帧类型：前端收到即拿最终数据
            "type": "result",
            # 文档主键，回显
            "doc_id": req.doc_id,
            # 主题 id，回显
            "topic_id": req.topic_id,
            # 打标后的实体，可直接入库
            "entities": entities,
            # 打标后的关系，可直接入库
            "relations": relations,
            # 软失败信息（阶段 2 的 warning 不写这里，保持语义为「流程失败」）
            "error": error})
        # stream_end 帧：前端据此停止 loading；此后生成器结束、连接关闭
        yield _ndjson({
            # 帧类型：结束标记
            "type": "stream_end"})

    # x-ndjson 与 chat 流式端点同协议，前端可复用同一套按行解析器
    return StreamingResponse(gen(), media_type="application/x-ndjson")


# 工具函数：把一帧 dict 编码成 NDJSON 字节，两个流式端点共用这一种帧格式
def _ndjson(obj: dict) -> bytes:
    """dict → 一行 NDJSON 字节：JSON 序列化 + \\n 帧分隔 + utf-8 编码。"""
    # 原理：ensure_ascii=False 保留中文；\n 是前端 split 的依据；
    # 缺 \n 会导致多帧粘连、前端 JSON.parse 失败——这是协议级关键点。
    # 序列化 → 拼分隔符 → 编码成 ASGI 要求的 bytes
    return (json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8")
