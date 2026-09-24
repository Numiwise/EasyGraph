#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
api_topics.py —— v3.0 专题管理的 FastAPI 路由
==================================================================
本文件挂载到 main.py：app.include_router(api_topics.router)

端点清单（v3.0 P1 范围）：
    GET    /api/topics                       列出活跃专题
    GET    /api/topics?include_deleted=true  列出含软删除的（回收站用）
    POST   /api/topics                       创建专题 {appTitle, dimCount}
    GET    /api/topics/{id}                  查单个专题（含所有 DimMeta）
    DELETE /api/topics/{id}                  软删除
    POST   /api/topics/{id}/restore          恢复（仅 30 天内）

P1 暂不实现（留给后续阶段）：
    POST   /api/topics/{id}/build            P4 实现
    POST   /api/topics/{id}/dims/.../files   P8 实现
    POST   /api/topics/{id}/purge            P9 实现
==================================================================
"""
from __future__ import annotations

from typing import Optional

from fastapi import APIRouter, HTTPException, Query
from pydantic import BaseModel, Field

from .services import topics as topics_svc
from .services import storage as storage_svc
from .services import build as build_svc
from .services import neo4j_schema as schema_svc


router = APIRouter(prefix="/api/topics", tags=["topics"])


# ============================================================
# 请求 / 响应模型（Pydantic 用于自动校验 + Swagger 文档）
# ============================================================
class CreateTopicBody(BaseModel):
    """POST /api/topics 的请求体"""
    appTitle: str = Field(..., min_length=1, max_length=64, description="专题名（教师填的）")
    dimCount: int = Field(..., ge=1, le=64, description="维度数（4/6/8/自定义 N）")


# ============================================================
# 路由
# ============================================================
@router.get("")
def list_topics_endpoint(include_deleted: bool = Query(False, description="是否含软删除的专题")):
    """列出专题。默认只看活跃；include_deleted=true 时含回收站。"""
    return {"topics": topics_svc.list_topics(include_deleted=include_deleted)}


@router.post("")
def create_topic_endpoint(body: CreateTopicBody):
    """创建专题空壳：分配 topicId + 端口段 + 写 TopicMeta 节点。"""
    try:
        meta = topics_svc.create_topic(body.appTitle, body.dimCount)
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    return meta


@router.get("/{topic_id}")
def get_topic_endpoint(topic_id: str):
    """查单个专题详情（含 TopicMeta + 所有 DimMeta）。"""
    meta = topics_svc.get_topic(topic_id)
    if meta is None:
        raise HTTPException(status_code=404, detail="专题不存在")
    return meta


@router.delete("/{topic_id}")
def soft_delete_topic_endpoint(topic_id: str):
    """软删除专题（status='deleted'，30 天内可恢复）。"""
    result = topics_svc.soft_delete_topic(topic_id)
    if not result.get("ok"):
        raise HTTPException(status_code=404, detail=result.get("error", "删除失败"))
    return result


@router.post("/{topic_id}/restore")
def restore_topic_endpoint(topic_id: str):
    """从软删除恢复（仅 30 天内可恢复，由前端判断）。"""
    result = topics_svc.restore_topic(topic_id)
    if not result.get("ok"):
        raise HTTPException(status_code=400, detail=result.get("error", "恢复失败"))
    return result


@router.get("/{topic_id}/storage")
def get_topic_storage_endpoint(topic_id: str):
    """查专题的文件系统布局 + 各 ws 文件清单（v3.0 P2）。

    返回数据示例：
        {
          "exists": true,
          "topicRoot": "/path/to/data/topics/t_xxx_tea",
          "wsDirs": {
            "t_xxx_g00_master": {"inputFiles": [...], "fileCount": 12, ...},
            "t_xxx_g01":        {"inputFiles": [...], "fileCount": 5, ...},
            ...
          }
        }
    """
    meta = topics_svc.get_topic(topic_id)
    if meta is None:
        raise HTTPException(status_code=404, detail="专题不存在")
    info = storage_svc.get_topic_storage_info(topic_id)
    info["topicMeta"] = {"id": meta["id"], "status": meta.get("status"), "wsIds": meta.get("wsIds")}
    return info


@router.post("/{topic_id}/storage/link-master")
def link_master_files_endpoint(topic_id: str):
    """把专题所有 sub 维度的真实文件链接到 master 目录（v3.0 P2）。

    触发时机：教师上传完所有维度的文件后，或追加文件后调用。
    """
    meta = topics_svc.get_topic(topic_id)
    if meta is None:
        raise HTTPException(status_code=404, detail="专题不存在")
    ws_ids = meta.get("wsIds") or []
    if len(ws_ids) < 2:
        raise HTTPException(status_code=400, detail="维度数 < 1，不需要构建 master 链接")
    result = storage_svc.link_master_files(topic_id, ws_ids)
    return result


@router.post("/{topic_id}/build")
async def start_build_endpoint(topic_id: str):
    """启动建图流程（v3.0 P4）。

    行为：
      - 生成 data/topics/<id>/build.sh（含 N+1 条 docker run 命令）
      - 标记 TopicMeta.status='building'
      - 返回脚本路径（教师需在宿主机手动执行）

    生产态替换方案（P4 演进）：
      - 宿主机跑 agent 服务，接收 HTTP 请求代调 docker
      - 当前简化为"写脚本 + 等人工执行"
    """
    return await build_svc.start_build(topic_id)


@router.get("/{topic_id}/build/status")
async def build_status_endpoint(topic_id: str):
    """查询建图进度（前端轮询用，v3.0 P4）。

    返回：
        {
          "status": "draft"/"building"/"ready"/"failed",
          "readyCount": 已就绪的 ws 数,
          "totalCount": 总 ws 数,
          "allReady": 是否全部就绪,
          "wsStatus": {ws_id: {port, ready, info}, ...},
        }

    当 readyCount == totalCount 时自动把 status 切到 'ready'。
    """
    return await build_svc.check_build_status(topic_id)


@router.get("/_schema/init")
def init_schema_endpoint():
    """手动触发 Neo4j 索引创建（通常在应用启动时自动跑一次）。"""
    return schema_svc.init_schema()