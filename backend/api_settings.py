#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
api_settings.py —— v3.0 P12 LLM / Embedding 设置的 REST 端点
==================================================================
端点：
    GET    /api/settings              读设置（key 是掩码）
    PUT    /api/settings              写设置（key 是明文 → 后端加密）
    POST   /api/settings/test/llm         测试 LLM 连通
    POST   /api/settings/test/embedding   测试 Embedding 连通
    POST   /api/settings/reveal-key       一次性返回某 section 的明文 key
                                              （前端"显示完整"按钮用）
    GET    /api/settings/status       启停状态（是否配好 FERNET_KEY 等）
"""
from __future__ import annotations

import asyncio
import logging
import time
from typing import Optional

import httpx
from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field

from .services import settings as settings_svc
from .config import BRIDGE_TOKEN

_LOG = logging.getLogger("lightrag.api_settings")

router = APIRouter(prefix="/api/settings", tags=["settings"])


# ============================================================
# Pydantic 模型
# ============================================================
class SettingsLLM(BaseModel):
    provider: Optional[str] = None
    protocol: Optional[str] = None       # v3 新增：openai / anthropic / gemini
    bindingHost: Optional[str] = None
    endpoint: Optional[str] = None       # v3 新增：路径（/v1/chat/completions 等）
    modelName: Optional[str] = None
    apiKey: Optional[str] = None  # 明文或 ENC: 前缀


class SettingsEmbedding(BaseModel):
    provider: Optional[str] = None
    protocol: Optional[str] = None
    bindingHost: Optional[str] = None
    endpoint: Optional[str] = None
    modelName: Optional[str] = None
    apiKey: Optional[str] = None
    dim: Optional[int] = None


class UpdateSettingsBody(BaseModel):
    llm: Optional[SettingsLLM] = None
    embedding: Optional[SettingsEmbedding] = None


class RevealKeyBody(BaseModel):
    section: str = Field(..., description="llm / embedding")
    reason: Optional[str] = Field(None, description="调试原因（日志记录）")


# ============================================================
# 工具：测试 LLM / Embedding 连通性
# ============================================================
async def _test_endpoint(section: str, settings: dict) -> dict:
    """通用连通测试：按协议构造最小请求看是否返回 200。

    支持三种协议（参考各供应商官方文档）：
      - openai    : POST {host}{endpoint},  Authorization: Bearer xxx
      - anthropic : POST {host}{endpoint},  x-api-key: xxx, anthropic-version: 2023-06-01
      - gemini    : POST {host}/v1beta/models/{model}:generateContent
                                |:embedContent,  ?key=xxx 或 x-goog-api-key

    section: 'llm' 或 'embedding'
    settings: 已解密的 settings[section] 字典
    返回：{ok, message, latency_ms}
    """
    sec_cfg = settings.get(section, {})
    host = (sec_cfg.get("bindingHost") or "").rstrip("/")
    endpoint = sec_cfg.get("endpoint") or ""
    protocol = (sec_cfg.get("protocol") or sec_cfg.get("provider") or "openai").lower()
    api_key = sec_cfg.get("apiKey") or ""
    model = sec_cfg.get("modelName") or ""

    if not host:
        return {"ok": False, "message": "未配置 Base URL", "latency_ms": 0}
    if not api_key:
        return {"ok": False, "message": "未配置 API Key", "latency_ms": 0}
    if not model:
        return {"ok": False, "message": "未配置模型名", "latency_ms": 0}

    # 按协议构造 URL + headers + body
    url, headers, payload = _build_test_request(
        protocol=protocol,
        section=section,
        host=host,
        endpoint=endpoint,
        api_key=api_key,
        model=model,
    )

    t0 = time.time()
    try:
        async with httpx.AsyncClient(timeout=20) as client:
            r = await client.post(url, headers=headers, json=payload)
        latency_ms = int((time.time() - t0) * 1000)
        if r.status_code == 200:
            return {"ok": True, "message": f"连接成功（{latency_ms}ms）", "latency_ms": latency_ms}
        # 取一段 error body
        try:
            err = r.json()
            msg = err.get("error", {}).get("message") if isinstance(err.get("error"), dict) else err.get("message")
        except Exception:
            msg = r.text[:200]
        return {"ok": False, "message": f"HTTP {r.status_code}: {msg or 'unknown'}", "latency_ms": latency_ms}
    except httpx.TimeoutException:
        return {"ok": False, "message": "连接超时（20s）", "latency_ms": int((time.time() - t0) * 1000)}
    except Exception as e:  # noqa: BLE001
        return {"ok": False, "message": f"连接失败：{str(e)[:200]}", "latency_ms": int((time.time() - t0) * 1000)}


def _build_test_request(protocol: str, section: str, host: str, endpoint: str,
                        api_key: str, model: str):
    """按协议构造测试连通用的 URL / headers / body。返回 (url, headers, payload)。"""
    if protocol == "anthropic":
        # Claude: POST {host}{endpoint}  body 含 messages / model / max_tokens
        url = f"{host}{endpoint}"
        headers = {
            "x-api-key": api_key,
            "anthropic-version": "2023-06-01",
            "Content-Type": "application/json",
        }
        payload = {
            "model": model,
            "max_tokens": 5,
            "messages": [{"role": "user", "content": "hi"}],
        }
        return url, headers, payload

    if protocol == "gemini":
        # Gemini: POST {host}/v1beta/models/{model}:generateContent|:embedContent
        #   - 用 query string ?key=xxx（也支持 header x-goog-api-key）
        if section == "embedding":
            path = f"/v1beta/models/{model}:embedContent"
        else:
            path = f"/v1beta/models/{model}:generateContent"
        url = f"{host}{path}?key={api_key}"
        headers = {"Content-Type": "application/json"}
        if section == "embedding":
            payload = {"content": {"parts": [{"text": "test"}]}}
        else:
            payload = {
                "contents": [{"parts": [{"text": "hi"}]}],
                "generationConfig": {"maxOutputTokens": 5},
            }
        return url, headers, payload

    # 默认 OpenAI 兼容
    if not endpoint:
        endpoint = "/v1/chat/completions" if section == "llm" else "/v1/embeddings"
    url = f"{host}{endpoint}"
    headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
    if section == "llm":
        payload = {"model": model, "messages": [{"role": "user", "content": "hi"}], "max_tokens": 5}
    else:
        payload = {"model": model, "input": "test"}
    return url, headers, payload


# ============================================================
# 路由
# ============================================================
@router.get("")
def get_settings_endpoint():
    """读设置（key 是掩码）。"""
    return settings_svc.get_settings(plain_keys=False)


@router.put("")
def update_settings_endpoint(body: UpdateSettingsBody):
    """写设置。"""
    patch = {}
    if body.llm:
        patch["llm"] = body.llm.model_dump(exclude_none=True)
    if body.embedding:
        patch["embedding"] = body.embedding.model_dump(exclude_none=True)
    if not patch:
        raise HTTPException(status_code=400, detail="没有可更新的字段")
    return settings_svc.update_settings(patch)


@router.get("/status")
def settings_status_endpoint():
    """前端启动时用：检查是否已配置 / FERNET_KEY 是否可用。"""
    s = settings_svc.get_settings(plain_keys=False)
    fernet_ok = True
    fernet_msg = ""
    try:
        # 测试 FERNET_KEY 真的可用（用 encrypt + decrypt 测一遍）
        test = settings_svc.encrypt_value("test")
        assert settings_svc.decrypt_value(test) == "test"
    except Exception as e:  # noqa: BLE001
        fernet_ok = False
        fernet_msg = str(e)[:200]
    llm_configured = bool(s.get("llm", {}).get("apiKey"))
    embed_configured = bool(s.get("embedding", {}).get("apiKey"))
    return {
        "fernetOk": fernet_ok,
        "fernetMessage": fernet_msg,
        "llmConfigured": llm_configured,
        "embeddingConfigured": embed_configured,
        "needsSetup": not (fernet_ok and llm_configured and embed_configured),
        "meta": s.get("meta", {}),
    }


@router.post("/test/llm")
async def test_llm_endpoint():
    """测试 LLM 连通性。"""
    settings = settings_svc.get_settings(plain_keys=True)
    result = await _test_endpoint("llm", settings)
    settings_svc.record_test_result("llm", result["ok"], result["message"])
    return result


@router.post("/test/embedding")
async def test_embedding_endpoint():
    """测试 Embedding 连通性。"""
    settings = settings_svc.get_settings(plain_keys=True)
    result = await _test_endpoint("embedding", settings)
    settings_svc.record_test_result("embedding", result["ok"], result["message"])
    return result


@router.post("/reveal-key")
def reveal_key_endpoint(body: RevealKeyBody):
    """一次性返回某 section 的明文 key（用于前端"显示完整"按钮）。

    安全考虑：
      - 仅 api-bridge 内部用，绝不暴露给前端 JS
      - 这条端点当前不需要鉴权（因为 Bridge Token 已经在中间件里校验）
      - 但前端调用此端点时应在 UI 上提示"密码将被解密显示"
    """
    if body.section not in ("llm", "embedding"):
        raise HTTPException(status_code=400, detail="section 必须是 llm / embedding")
    s = settings_svc.get_settings(plain_keys=True)
    plain = (s.get(body.section, {}) or {}).get("apiKey") or ""
    _LOG.info("reveal-key: section=%s reason=%s", body.section, body.reason or "")
    if not plain:
        return {"plainKey": "", "hasKey": False}
    return {"plainKey": plain, "hasKey": True, "masked": settings_svc.mask_value(plain)}