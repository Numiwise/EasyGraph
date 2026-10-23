# 模块定位：把 rerank 与流式生成两个纯 AI 原子能力直接暴露成 HTTP 端点。
"""/llm/rerank 与 /llm/generate/stream —— Java 壳可直接调用的两个 AI 能力节点。"""
# 定位：Java 后端现在是问答链路的唯一编排者（召回 → 主题过滤 → 合并 → 重排 →
# 生成），它只把「纯 AI 的两步」下放给本服务：
#   - POST /llm/rerank          cross-encoder 重排（不生成文本）；
#   - POST /llm/generate/stream 拿着壳拼好的 system prompt 做流式生成。
# 为什么不在本服务做召回：LightRAG 的召回结果是原始结构（entities/relationships/chunks），
# 主题过滤必须依赖壳侧的主题映射表（topic_binding / topic_file）才能精确到 chunk/实体/关系。
# 把召回留在壳里，过滤才有事实依据，也避免本服务反向依赖业务数据库。
# 出错后果：两个端点都走「失败即报错」策略——不降级、不返回假数据。
# Java 侧会把它翻译成 LLM_UNAVAILABLE 错误帧直接展示给用户。
from __future__ import annotations

# json：NDJSON 帧编码
import json
# logging：本地日志
import logging
# Any：请求体字段是宽松 JSON
from typing import Any, AsyncIterator

# APIRouter：注册到 main.py
from fastapi import APIRouter
# StreamingResponse：逐帧下发
from fastapi.responses import StreamingResponse
# pydantic：请求体校验（字段缺失直接在入口 422）
from pydantic import BaseModel, Field
# langchain 消息类型：system / human / ai 分离，模型行为更可控
from langchain_core.messages import AIMessage, HumanMessage, SystemMessage

# 统一 LLM 客户端（进程级单例）
from app.clients.openai_chat import get_chat_model
# 复用已有重排实现（RRF + cross-encoder + 阈值）
from app.retrieval.rerank import rerank_chunks
# 上游异常分类：Key 失效 / 额度限流 / 其它
from app.clients.error_map import classify_llm_error

# 模块日志（标准 logging，容器 stdout 可见）
log = logging.getLogger(__name__)

# 本模块路由；main.py 以 prefix="/llm" 挂载
router = APIRouter()


# Pydantic 模型：重排请求里的单个候选，入口校验不通过会直接 422，不进入业务逻辑
class RerankChunk(BaseModel):
    """重排候选：壳只需要给 id 与正文，其余字段原样带回。"""

    # chunk 业务主键（LightRAG 的 doc-xxx-chunk-001）
    chunk_id: str = ""
    # chunk 正文（送 cross-encoder 打分）
    content: str = ""


# Pydantic 模型：POST /llm/rerank 的请求体契约，FastAPI 用它在入口做类型与缺省值校验
class RerankRequest(BaseModel):
    """POST /llm/rerank 请求体。"""

    # 用户问题：作为 cross-encoder 的 query
    query: str
    # 待重排候选（壳已做过主题过滤）
    chunks: list[RerankChunk] = Field(default_factory=list)
    # 最终保留条数；不传用配置里的 RERANK_TOP_K
    top_k: int | None = None


# Pydantic 模型：POST /llm/generate/stream 的请求体契约，system 与 question 缺失都会 422
class GenerateRequest(BaseModel):
    """POST /llm/generate/stream 请求体。"""

    # 壳拼好的完整 system prompt（含主题信息、引用片段、回答约束）
    system: str
    # 用户原始问题
    question: str
    # 多轮历史：[{role, content}]，role=user/assistant
    history: list[dict[str, Any]] = Field(default_factory=list)


# 路由：Java 壳在召回归并后调用，拿到带分数的排序结果再拼 prompt
@router.post("/rerank")
# 端点处理函数：/rerank —— 对候选 chunk 做交叉编码重排，返回打分后的顺序
async def rerank(req: RerankRequest) -> dict[str, Any]:
    """cross-encoder 重排。"""
    # 原理：把壳过滤后的 chunk 列表送 rerank_chunks（单路来源，RRF 只起序号作用），
    # 返回带 score 的顺序。失败时 rerank_chunks 内部会降级为原序并标 rerank_score=None，
    # 这里把该标记如实带回，壳可以据此在日志里区分「重排生效」与「降级」。
    # 请求契约：{query, chunks:[{chunk_id, content}], top_k?}；响应 {ok, chunks:[...]}。
    # 出错后果：本函数不抛业务异常；极端情况下返回空列表，由壳判定为无证据。
    # 转成 rerank_chunks 认识的 dict（它读 chunk_id / content）
    items = [{"chunk_id": c.chunk_id, "content": c.content} for c in req.chunks]
    # 记候选规模与 top_k：判断「重排是否真的裁掉了内容」时最直观的两个数
    log.info("llm_rerank", n=len(items), top_k=req.top_k)
    # 单路候选：rank 缺失时 rerank 内部按 0 处理，等价于按入参顺序
    ranked = await rerank_chunks(req.query, items, top_k=req.top_k)
    # 固定返回 ok=True：降级与否体现在每个 chunk 的 score 字段上，不改变响应形状
    return {"ok": True, "chunks": ranked}


# 路由：Java 壳把拼好的 system prompt 发来，这里边生成边回帧（首字延迟最低）
@router.post("/generate/stream")
# 端点处理函数：流式生成回答，按 NDJSON 逐帧返回，前端可边收边渲染
async def generate_stream(req: GenerateRequest):
    """流式生成（真流式，收到一段吐一段）。"""
    # 原理：langchain astream 返回异步迭代器，每个元素是一小段生成文本；
    # 本端点把每段包成一行 NDJSON 立即写出，Java 再转成 SSE 转发前端。
    # 与旧 /llm/chat/stream 的区别：那个是「整图跑完再回放 delta」，
    # 这里是边生成边下发，首字延迟从「全生成完」降到「首 token」。
    # 请求契约：{system, question, history}；帧协议：delta* → [error] → stream_end。
    # 出错后果：异常时下发 error 帧 + stream_end，不裸断连接。
    # 进程级单例客户端（streaming=True）
    chat = get_chat_model()

    # 帧生成器：被 StreamingResponse 消费，每 yield 一次就写一次 socket
    async def gen() -> AsyncIterator[bytes]:
        """逐帧生成器。"""
        # 组装消息：system 承载全部检索上下文与约束，human 只放问题
        messages: list[Any] = [SystemMessage(content=req.system)]
        # 历史按 role 还原：assistant → AIMessage，其余一律当 user
        for m in req.history or []:
            # 取角色并兜底成 user：历史里出现未知 role 时按用户发言处理
            role = str(m.get("role", "user"))
            # 取正文并转字符串，避免 None 传进消息体导致模型端 400
            text = str(m.get("content", ""))
            # 空内容历史直接丢弃：部分厂商不接受 content 为空的消息
            if not text:
                # 跳到下一条历史
                continue
            # 还原消息类型：assistant 用 AIMessage，模型才能区分哪些话是自己说过的
            messages.append(AIMessage(content=text) if role == "assistant" else HumanMessage(content=text))
        # 当前问题放最后
        messages.append(HumanMessage(content=req.question))

        # 生成阶段单独兜异常：响应头已发出，只能靠帧报错
        try:
            # astream：真流式，逐 delta 下发
            async for chunk in chat.astream(messages):
                # 有的 provider 会发空 delta，跳过避免前端收到空帧
                text = chunk.content if hasattr(chunk, "content") else str(chunk)
                # 只下发非空增量，减少无意义网络往返
                if text:
                    # 每段文本打成 delta 帧，Java 侧按序拼接即完整回答
                    yield _ndjson({"type": "delta", "text": text})
        # 生成中途任何异常（上游断流/超时）都在此兜住
        except Exception as e:
            # 已开始响应，只能帧内报错；Java 会转成错误帧
            log.error("generate_stream_failed", error=str(e))
            # 分类：Key 失效 / 额度限流 / 其它，让前端能给出可执行的提示
            info = classify_llm_error(e)
            # 把错误码与提示包成 error 帧下发；Java 侧会转成 SSE error 帧给浏览器
            yield _ndjson({"type": "error", "code": info["code"], "error": info["error"]})
        # 无论成功还是报错都补结束帧，保证生成器一定正常收尾
        finally:
            # 结束帧是前端停止 loading 的唯一可靠信号
            yield _ndjson({"type": "stream_end"})

    # media_type 必须是 x-ndjson：Java 侧按行切分解析，写成 text/plain 会拿不到分帧语义
    return StreamingResponse(gen(), media_type="application/x-ndjson")


# 工具函数：把一帧 dict 编码成 NDJSON 字节，和 extract/chat 两个流式端点协议一致
def _ndjson(obj: dict[str, Any]) -> bytes:
    """一行 JSON + 换行；ensure_ascii=False 保留中文原样。"""
    # 序列化后补 \n 作为帧分隔符，再编码成 ASGI 要求的 bytes
    return (json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8")
