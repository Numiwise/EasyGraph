#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
api_llm.py —— v3.0 P14 纯 LLM 流式对话端点（不走 RAG）
==================================================================
背景（用户需求）：
    之前 QueryView 只能调 lightrag 的 /query/stream（RAG 模式）。
    实际上教师经常需要"纯 LLM 对话"能力（出题 / 翻译 / 总结 / 通用问答），
    不依赖任何图谱或文档。

设计原则：
    - 复用 settings.enc.json 里的 LLM 配置（用户在 SettingsView 已填好）
    - 不暴露 API key 给前端（统一走 api-bridge + Bridge Token）
    - 支持三种协议（OpenAI / Anthropic / Gemini）—— 按 settings.protocol 自动选
    - 真正的流式（SSE 风格 NDJSON，前端 fetch + reader 解析）
    - 历史对话不存 Neo4j（纯 LLM 不属于专题"对话"）

端点：
    POST /api/llm/chat/stream
        body: { messages: [{role, content}, ...], temperature?, max_tokens? }
        响应：application/x-ndjson（每行一个 JSON）
              { "delta": "...", "done": false }   一段一段
              { "delta": "", "done": true, "usage": {...}, "latency_ms": 1234 }
              { "error": "..." }

行业实践：
    - OpenAI Python SDK 的 AsyncClient.stream()：标准做法；退路用 httpx 流式 POST
    - Anthropic messages.stream()：官方 SDK 同样支持
    - Gemini generate_content_stream()：但 GenAI SDK 在某些 Python 版本上不稳
    - 我们的实现统一用 httpx（避免 SDK 版本依赖），按 protocol 构造 body
"""
from __future__ import annotations

import json
import logging
import time
from typing import List, Optional

import httpx
from fastapi import APIRouter
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from .services import settings as settings_svc

_LOG = logging.getLogger("lightrag.api_llm")
router = APIRouter(prefix="/api/llm", tags=["llm"])


# ============================================================
# Pydantic 模型
# ============================================================
class Message(BaseModel):
    role: str = Field(..., pattern="^(system|user|assistant)$")
    content: str = Field(..., min_length=1, max_length=32000)


class ChatRequest(BaseModel):
    messages: List[Message] = Field(..., min_length=1, max_length=50)
    temperature: Optional[float] = Field(None, ge=0.0, le=2.0)
    max_tokens: Optional[int] = Field(None, ge=1, le=8192)


# ============================================================
# 协议构造（与 api_settings.py 同步）
# ============================================================
def _resolve_target(sec: dict) -> tuple[str, dict, dict, str]:
    """按 settings.protocol 构造完整的 url / headers / body 模板 / 流式路径。

    返回：(url, headers, payload_template, stream_path)
    payload_template 内的 '___MESSAGES___' 由调用方替换。
    """
    protocol = (sec.get("protocol") or sec.get("provider") or "openai").lower()
    host = (sec.get("bindingHost") or "").rstrip("/")
    endpoint = sec.get("endpoint") or ""
    model = sec.get("modelName") or ""
    api_key = sec.get("apiKey") or ""

    if protocol == "anthropic":
        url = f"{host}{endpoint or '/v1/messages'}"
        headers = {
            "x-api-key": api_key,
            "anthropic-version": "2023-06-01",
            "Content-Type": "application/json",
        }
        # Anthropic body：messages + max_tokens 必填；system 单独字段
        payload = {
            "model": model,
            "max_tokens": 1024,
            "messages": "___MESSAGES___",
        }
        return url, headers, payload, "/v1/messages"

    if protocol == "gemini":
        url = f"{host}{endpoint or f'/v1beta/models/{model}:streamGenerateContent'}?key={api_key}"
        headers = {"Content-Type": "application/json"}
        # Gemini: contents 是 [{role, parts:[{text}]}]
        payload = {
            "contents": "___CONTENTS___",
            "generationConfig": {"maxOutputTokens": 1024},
        }
        return url, headers, payload, f"/v1beta/models/{model}:streamGenerateContent"

    # OpenAI 兼容（默认）
    url = f"{host}{endpoint or '/v1/chat/completions'}"
    headers = {
        "Authorization": f"Bearer {api_key}",
        "Content-Type": "application/json",
    }
    payload = {
        "model": model,
        "messages": "___MESSAGES___",
        "stream": True,
    }
    return url, headers, payload, "/v1/chat/completions"


def _split_system_messages(messages: List[dict]) -> tuple[List[dict], List[dict], str]:
    """把 system 消息从 messages 里抽出来（Anthropic 单独字段）。
    返回 (non_system_messages, system_messages, system_combined_text)。"""
    sys_msgs = [m for m in messages if m.get("role") == "system"]
    non_sys = [m for m in messages if m.get("role") != "system"]
    sys_text = "\n\n".join(m.get("content", "") for m in sys_msgs)
    return non_sys, sys_msgs, sys_text


def _messages_to_gemini_contents(messages: List[dict]) -> list:
    """OpenAI 风格 messages → Gemini contents 格式。"""
    out = []
    for m in messages:
        role = m.get("role", "user")
        # Gemini 只认 user / model（assistant → model）
        if role == "assistant":
            role = "model"
        out.append({"role": role, "parts": [{"text": m.get("content", "")}]})
    return out


# ============================================================
# 流式 NDJSON 编码
# ============================================================
def _ndjson(obj: dict) -> bytes:
    """一行一个 JSON，\\n 结尾（与 lightrag /query/stream 兼容）。"""
    return (json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8")


# ============================================================
# SSE / 流解析（按协议抽取增量 token）
# ============================================================
async def _iter_openai_stream(resp: httpx.Response):
    """OpenAI 兼容：SSE，每行 'data: {json}' 或 'data: [DONE]'。"""
    async for line in resp.aiter_lines():
        if not line:
            continue
        if line.startswith("data:"):
            payload = line[5:].strip()
        else:
            payload = line
        if payload == "[DONE]":
            return
        if not payload:
            continue
        try:
            obj = json.loads(payload)
        except (json.JSONDecodeError, ValueError):
            continue
        # choices[0].delta.content
        for choice in obj.get("choices") or []:
            delta = (choice.get("delta") or {}).get("content")
            if delta:
                yield delta


async def _iter_anthropic_stream(resp: httpx.Response):
    """Anthropic SSE：event: <type>,data: <json>。我们只关心 content_block_delta 事件。"""
    cur_event = None
    async for line in resp.aiter_lines():
        line = line.strip()
        if not line:
            continue
        if line.startswith("event:"):
            cur_event = line[6:].strip()
        elif line.startswith("data:"):
            payload = line[5:].strip()
            if cur_event == "content_block_delta" and payload:
                try:
                    obj = json.loads(payload)
                    delta = (obj.get("delta") or {}).get("text")
                    if delta:
                        yield delta
                except (json.JSONDecodeError, ValueError):
                    continue


async def _iter_gemini_stream(resp: httpx.Response):
    """Gemini streamGenerateContent：响应是 JSON 数组（每行一个完整 JSON）。"""
    async for line in resp.aiter_lines():
        line = line.strip()
        if not line or line.startswith("["):
            continue
        if line.endswith("]"):
            line = line[:-1]
        try:
            obj = json.loads(line)
        except (json.JSONDecodeError, ValueError):
            continue
        for cand in obj.get("candidates") or []:
            content = cand.get("content") or {}
            for part in content.get("parts") or []:
                if "text" in part:
                    yield part["text"]


# ============================================================
# 路由
# ============================================================
@router.post("/chat/stream")
async def chat_stream_endpoint(body: ChatRequest):
    """纯 LLM 流式对话（NDJSON 输出）。

    行为：
      - 读 settings.enc.json 拿当前激活的 LLM 配置
      - 按 protocol 构造 url + headers + payload
      - httpx 流式请求上游 LLM
      - 把增量 token 转为 NDJSON 推给前端
    """
    # 1) 拿当前 LLM 设置
    s = settings_svc.get_settings(plain_keys=True)
    sec = (s or {}).get("llm") or {}
    if not sec.get("apiKey"):
        # 单条 NDJSON 错误
        async def _err_gen():
            yield _ndjson({"error": "LLM 未配置：请到 ⚙ 设置 填入 API Key", "done": True})
        return StreamingResponse(_err_gen(), media_type="application/x-ndjson")
    if not sec.get("bindingHost") or not sec.get("modelName"):
        async def _err_gen():
            yield _ndjson({"error": "LLM 配置不完整（缺 Base URL 或模型名）", "done": True})
        return StreamingResponse(_err_gen(), media_type="application/x-ndjson")

    url, headers, payload_tmpl, _ = _resolve_target(sec)
    protocol = (sec.get("protocol") or sec.get("provider") or "openai").lower()

    # 2) 构造 payload
    messages = [m.model_dump() for m in body.messages]
    temperature = body.temperature if body.temperature is not None else 0.7
    max_tokens = body.max_tokens if body.max_tokens is not None else 1024

    if protocol == "anthropic":
        non_sys, sys_msgs, sys_text = _split_system_messages(messages)
        if not non_sys:
            async def _err_gen():
                yield _ndjson({"error": "Anthropic 至少需要一条 user 消息", "done": True})
            return StreamingResponse(_err_gen(), media_type="application/x-ndjson")
        payload = json.loads(json.dumps(payload_tmpl).replace('"___MESSAGES___"', json.dumps(non_sys, ensure_ascii=False)))
        if sys_text:
            payload["system"] = sys_text
        payload["max_tokens"] = max_tokens
        if body.temperature is not None:
            payload["temperature"] = temperature
        iter_fn = _iter_anthropic_stream

    elif protocol == "gemini":
        contents = _messages_to_gemini_contents(messages)
        payload = json.loads(json.dumps(payload_tmpl).replace('"___CONTENTS___"', json.dumps(contents, ensure_ascii=False)))
        payload["generationConfig"]["maxOutputTokens"] = max_tokens
        if body.temperature is not None:
            payload["generationConfig"]["temperature"] = temperature
        iter_fn = _iter_gemini_stream

    else:  # openai
        payload = json.loads(json.dumps(payload_tmpl).replace('"___MESSAGES___"', json.dumps(messages, ensure_ascii=False)))
        if body.temperature is not None:
            payload["temperature"] = temperature
        if body.max_tokens is not None:
            payload["max_tokens"] = max_tokens
        iter_fn = _iter_openai_stream

    # 3) 流式代理
    async def _gen():
        t0 = time.time()
        full_text = ""
        try:
            async with httpx.AsyncClient(timeout=httpx.Timeout(60.0, connect=10.0)) as client:
                async with client.stream("POST", url, headers=headers, json=payload) as resp:
                    if resp.status_code != 200:
                        err_body = await resp.aread()
                        yield _ndjson({
                            "error": f"上游 HTTP {resp.status_code}: {err_body.decode('utf-8', errors='replace')[:200]}",
                            "done": True,
                        })
                        return
                    async for delta in iter_fn(resp):
                        full_text += delta
                        yield _ndjson({"delta": delta, "done": False})
                    yield _ndjson({
                        "delta": "",
                        "done": True,
                        "latency_ms": int((time.time() - t0) * 1000),
                        "model": sec.get("modelName", ""),
                        "protocol": protocol,
                    })
        except httpx.TimeoutException:
            yield _ndjson({"error": "上游 LLM 超时（60s）", "done": True})
        except Exception as e:  # noqa: BLE001
            _LOG.warning("LLM stream failed: %s", e)
            yield _ndjson({"error": f"LLM 调用失败：{str(e)[:200]}", "done": True})
        finally:
            _LOG.info("LLM stream done: latency=%.2fs model=%s chars=%d",
                      time.time() - t0, sec.get("modelName", ""), len(full_text))

    return StreamingResponse(_gen(), media_type="application/x-ndjson")