# 模块定位：/llm/chat/stream 的传输层，只负责把图产生的帧转成 HTTP 字节流。
"""/llm/chat/stream —— 聊天（壳转发，SSE 流式）。"""
# 模块职责：问答流程的 HTTP 入口。Java 壳把前端聊天请求 POST 到本路由，
# 本路由驱动 langgraph 问答工作流（4 路召回 + rerank + 拼 prompt + GPT 生成），
# 以 NDJSON 流式把生成内容逐帧推回。
# 被谁调用：Java 后端壳（/llm 前缀由 main.py include_router 挂载）。
# NDJSON 帧协议（每帧一行 JSON + \n，前端按行解析）：
#   meta → delta* → evidence → [error] → stream_end
# 出错后果：工作流抛异常时不会 500（响应已开始），而是吐 error 帧 + stream_end，
# 保证前端能优雅收尾而不是挂死在连接上。
# 延迟注解求值，兼容 AsyncIterator[bytes] 等新式标注
from __future__ import annotations

# 序列化每一帧 NDJSON；ensure_ascii=False 保证中文原样输出
import json
# 保留（未直接使用，logger 走 structlog）
import logging
# 异步生成器类型标注：StreamingResponse 支持消费 async generator
from typing import AsyncIterator

# 结构化日志，event=kv 形式输出，便于按 request_id/事件名聚合检索
import structlog
# 路由容器：把 /stream 端点分组，由 main.py 统一 include
from fastapi import APIRouter
# 流式响应：边生成边发送，不让客户端等全部生成完
from fastapi.responses import StreamingResponse

# 懒加载单例的问答工作流（compile 结果，ainvoke/astream 可用）
from app.graphs.chat import get_chat_graph
# Pydantic 请求模型：FastAPI 自动做 body 校验（topic_ids 1~5 个等），不合法直接 422
from app.schemas import ChatRequest

# structlog 的 bound logger，所有日志自动带模块上下文
log = structlog.get_logger()
 
# 本模块路由实例，main.py include_router(router, prefix="/llm/chat")
router = APIRouter()


# 路由：前端聊天消息经 Java 壳转发到这里，是问答链路的服务端入口
@router.post("/stream")
# 处理函数：承接壳转发的聊天请求，跑 langgraph 工作流并流式回帧
async def chat_stream(req: ChatRequest):
    """SSE 流式聊天 —— 内部跑 langgraph 工作流（4 路召回 + rerank + 拼 prompt + GPT）。"""
    # 业务归属：问答流程总入口。
    # 原理：FastAPI 的 async def 端点跑在事件循环上；返回 StreamingResponse 时，
    # ASGI 层持续消费 gen() 产出的 bytes 块并写给客户端（chunked transfer）。
    # 请求契约：ChatRequest（question/topic_ids/mode/conv_id/history），非法 body 在
    # 进入函数前就被 Pydantic 拦成 422。
    # 出错后果：见帧协议 —— 异常被包成 error 帧下发，绝不裸抛（此时响应头已发出）。
    # 记录问答开始：带上 topic 数量、检索模式、问题长度，便于后续统计与慢查询定位
    log.info("chat.start", topic_ids=req.topic_ids, mode=req.mode, q_len=len(req.question or ""))

    # 取编译好的问答工作流单例（懒加载 + lru_cache，进程内只 compile 一次）
    graph = get_chat_graph()

    # 帧生成器：NDJSON 协议的具体编排出处，被 StreamingResponse 消费
    async def gen() -> AsyncIterator[bytes]:
        """帧生成器：NDJSON 协议的具体编排出处。"""
        # 原理：yield 一个 bytes 块，ASGI 就写一次 socket；生成器内部 await 时
        # 事件循环可去处理其他请求，实现"生成与传输并行"。
        # 0) meta 帧 —— 先给前端回执：本次问答的主题与检索模式，前端可据此渲染 UI 状态
        yield _ndjson({
            # 帧类型：前端收到即进入"生成中"态
            "type": "meta",
            # 主题 id 列表，前端用来展示本次回答覆盖了哪些主题
            "topic_ids": req.topic_ids,
            # 检索模式（mix/local/...），前端/日志据此判断召回策略
            "mode": req.mode})

        # 1) 跑工作流 —— await ainvoke 阻塞在生成器内部，期间客户端只收到 meta 帧（等待期）
        try:
            # ainvoke 整体跑完 9 个节点（召回/rerank/build_prompt/astream 生成）才返回最终 state
            result = await graph.ainvoke({
                # 用户问题，召回与生成的核心输入
                "question": req.question,
                # 主题范围，决定 workspace/prompt 主题段
                "topic_ids": req.topic_ids,
                # LightRAG 检索模式（mix/local/...），透传给召回节点
                "mode": req.mode,
                # 会话 id，用于日志链路关联
                "conv_id": req.conv_id,
                # 多轮历史，None 时归一为空列表避免 NoneType 遍历崩溃；传完即开始执行
                "history": req.history or []})
        # 工作流任何节点抛出的未捕获异常都在此兜住
        except Exception as e:
            # 记错误日志后下发 error 帧：连接层面已 200，只能用帧内错误传递失败
            log.error("chat_workflow_failed", error=str(e))
            # 告知前端失败原因（可直接展示）
            yield _ndjson({"type": "error", "error": str(e)})
            # 必须补结束帧，否则前端会一直等流关闭
            yield _ndjson({"type": "stream_end"})
            # 终止生成器，连接随之关闭
            return

        # 2) delta 流 —— 把节点内 astream 收集到的增量文本逐帧下发（本实现是"跑完再回放"，非边生成边推）
        # 缺 key 或 None 时兜底空列表，避免迭代崩溃
        for delta in result.get("delta_chunks", []) or []:
            # 每个增量一段，前端拼接成完整回答
            yield _ndjson({"type": "delta", "text": delta})

        # 3) evidence 帧 —— 有实体或关系的证据子图才下发，前端渲染成图谱视图
        # 兜底空 dict，state 缺 key 时不崩
        ev = result.get("evidence_graph") or {}
        # 空证据不发空帧，减少前端无意义渲染
        if ev and (ev.get("entities") or ev.get("relations")):
            # 带上证据子图，前端据此画实体-关系图
            yield _ndjson({"type": "evidence", "evidence": ev})

        # 4) 结束 —— 工作流内部软失败（error 字段）也要下发 error 帧告知前端
        # 节点级失败（如某路召回挂了）记录在 state.error，不抛异常
        if result.get("error"):
            # 把软失败原因告知前端，但已生成的 delta 仍然有效
            yield _ndjson({"type": "error", "error": result["error"]})
        # 结束帧是前端停止 loading 的唯一可靠信号，必须发送
        yield _ndjson({"type": "stream_end"})

    # media_type 用 x-ndjson：前端按行 split 解析每帧；响应头先行返回，状态码此刻即 200
    return StreamingResponse(gen(), media_type="application/x-ndjson")


# 工具函数：把一帧 dict 编码成 NDJSON 字节，extract/generate 两个流式端点同协议
def _ndjson(obj: dict) -> bytes:
    """把一帧 dict 编码为一行 NDJSON 字节。"""
    # 原理：NDJSON = 每条 JSON 一行，\n 是帧分隔符；ensure_ascii=False 保留中文原样
    # （否则前端拿到的都是形如 uXXXX 的转义序列，日志不可读且体积膨胀）。
    # 出错后果：obj 含不可序列化对象会抛 TypeError —— 上游已保证只放基础类型。
    # dumps → 拼 \n → 编码为 ASGI 要求的 bytes
    return (json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8")
