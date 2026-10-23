# 模块定位：纯 LLM 对话（不检索知识库）的 HTTP 入口。
""" /llm/chat —— 纯 LLM 通道：system 提示词来自 app/prompts/free_chat.txt。

Java 壳的 mode=llm 分支调用这里；壳只传问题与历史，不再持有任何提示词文案。
调用方若显式传 system，则以传入值为准（用于未来的自定义人格），否则用文件默认值。
"""
from __future__ import annotations

import json
import logging
from typing import Any, AsyncIterator

from fastapi import APIRouter, HTTPException
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from app.clients.error_map import classify_llm_error
from app.graphs.prompt_simple import build_free_chat_messages, free_chat, get_chat_model_for

log = logging.getLogger(__name__)

# main.py 以 prefix="/llm/chat" 挂载
router = APIRouter()


class FreeChatRequest(BaseModel):
    """纯 LLM 对话请求。"""
    question: str
    # 多轮历史：[{role, content}]，role=user/assistant
    history: list[dict[str, Any]] = Field(default_factory=list)
    # 可选的自定义 system；为空时用 prompts/free_chat.txt
    system: str = ""
    # 采样温度（用户可调）；null 表示用服务端默认值
    temperature: float | None = None


@router.post("/free")
async def free(req: FreeChatRequest) -> dict[str, str]:
    """纯 LLM 一次性回答。"""
    try:
        return {"answer": await free_chat(req.question, req.history, req.system, req.temperature)}
    except Exception as e:
        # 把上游异常翻译成合适的 HTTP 状态码，Java 侧据此给出"Key 失效/限流/上游故障"
        info = classify_llm_error(e)
        status = 401 if info["code"] == "LLM_AUTH_FAILED" else (
            429 if info["code"] == "LLM_QUOTA_EXCEEDED" else 502)
        log.error("free_chat_failed error=%s", e)
        raise HTTPException(status_code=status, detail=info["error"])


@router.post("/free/stream")
async def free_stream(req: FreeChatRequest):
    """纯 LLM 流式回答（NDJSON：delta* → [error] → stream_end）。"""
    # 按用户温度取客户端（bind 只影响本次调用，不污染单例）
    chat = get_chat_model_for(req.temperature)
    messages = build_free_chat_messages(req.question, req.history, req.system)

    async def gen() -> AsyncIterator[bytes]:
        try:
            async for chunk in chat.astream(messages):
                text = chunk.content if hasattr(chunk, "content") else str(chunk)
                if text:
                    yield _ndjson({"type": "delta", "text": text})
        except Exception as e:
            # 响应头已发出，只能帧内报错；错误码供 Java 映射成用户提示
            info = classify_llm_error(e)
            log.error("free_chat_stream_failed error=%s", e)
            yield _ndjson({"type": "error", "code": info["code"], "error": info["error"]})
        finally:
            # 前端/壳靠这一帧收尾，缺了会一直等
            yield _ndjson({"type": "stream_end"})

    return StreamingResponse(gen(), media_type="application/x-ndjson")


def _ndjson(obj: dict[str, Any]) -> bytes:
    """一行 JSON + 换行（ensure_ascii=False 保留中文）。"""
    return (json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8")
