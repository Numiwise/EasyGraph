# 模块定位：本服务访问 lightrag-server 的唯一出口，且只用于健康探活。
"""LightRAG 客户端（HTTP）——仅保留探活能力。

边界说明（与 Java/Python 分工一致）：
  - LightRAG 的“召回”由 Java 总管道调用（`SingleLightragClient.queryContext`）；
  - LightRAG 的“抽取”由 Java 触发（`IngestService` → `/documents/upload`）；
  - llm-service 不做召回、不做抽取，因此这里只剩一个 `get_lightrag()` 探活函数，
    避免 Python 侧出现第二条检索/抽取通道。

出错后果：网络不通/超时/非 healthy 都会抛异常，由 `routers/health.py` 捕获并降级。
"""
from __future__ import annotations

# httpx：同步 HTTP 客户端（探活走线程池，不阻塞事件循环）
import httpx

# get_settings：读 lightrag 容器地址（llm_service 的配置单例）
from app.settings import get_settings


def _base_url() -> str:
    """取 lightrag 容器基地址（去尾部斜杠，避免拼出 //health）。"""
    # 配置可能带/不带尾斜杠，统一 rstrip 后再拼路径
    return get_settings().lightrag_base_url.rstrip("/")


def get_lightrag() -> dict:
    """同步探活：`/health` 返回 healthy 才算就绪。"""
    # 用同步 httpx.get：调用方（health 端点）会把它丢进线程池，不阻塞事件循环
    resp = httpx.get(f"{_base_url()}/health", timeout=5.0)
    # 非 2xx（如 503）直接抛异常，由 health 端点判为 degraded
    resp.raise_for_status()
    # 解析响应体：{"status": "healthy", ...}
    data = resp.json()
    # HTTP 200 不代表业务健康：status 不是 healthy 也要抛错
    if data.get("status") != "healthy":
        raise RuntimeError(f"lightrag not healthy: {data.get('status')}")
    # 探活通过，返回原始数据（调用方只关心是否抛异常）
    return data
