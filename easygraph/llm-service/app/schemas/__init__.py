"""Pydantic 数据模型：当前只保留健康检查响应。

各业务端点的请求/响应模型就近定义在对应 router 里（如 routers/prompt.py），
避免一个巨大的 schemas 文件里混着大量已下线端点的模型。
"""
from __future__ import annotations

from typing import Literal

from pydantic import BaseModel


class HealthResponse(BaseModel):
    """GET /llm/health 响应。"""
    # 聚合状态：两个依赖都就绪才是 ok
    status: Literal["ok", "degraded"]
    # LLM 出口是否可用
    llm_ready: bool
    # LightRAG 是否可达
    lightrag_ready: bool
