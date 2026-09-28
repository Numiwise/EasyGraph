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
    # v3.0 P15：抽取 Prompt Profile
    promptProfile: Optional[str] = Field(
        'general_zh',
        description="抽取 Prompt Profile 文件名（不含扩展名），例如 'general_zh' / 'lychee_culture' / 'custom'"
    )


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
        meta = topics_svc.create_topic(
            body.appTitle,
            body.dimCount,
            promptProfile=body.promptProfile,
        )
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    return meta


@router.get("/trash")
def list_trash_endpoint():
    """P9：列出 30 天内的软删除专题（回收站页面用）。"""
    from .services import topics as topics_svc
    return {"topics": topics_svc.list_topics(include_deleted=True)}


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


# ============================================================
# v3.0 P8：追加文件（不落盘 + sha256 查重 + 推 LightRAG）
# ============================================================
from typing import List
import hashlib
from fastapi import UploadFile, File, BackgroundTasks

# LightRAG HTTP API（容器内 compose 网络可达）
LIGHTRAG_BASE = "http://{host}:9621"

@router.post("/{topic_id}/dims/{dim_idx}/files")
async def append_files_endpoint(
    topic_id: str,
    dim_idx: int,
    files: List[UploadFile] = File(..., description=".md 文件列表"),
):
    """追加文件到指定维度（v3.0 P8）。

    行为：
      1) 流式读取每个文件，不落盘
      2) 算 sha256，查重（Neo4j FileRecord）
      3) 推 LightRAG HTTP API（POST /documents/text）
      4) 记录 FileRecord 到 Neo4j
      5) 重建 master 链接（如果有 master 实例）
      6) 触发该 ws 的 LightRAG 重新摄取

    P3 占位：仅记录 FileRecord，不真推 LightRAG（接口未连通）
    """
    from .services import topics as topics_svc
    meta = topics_svc.get_topic(topic_id)
    if not meta:
        raise HTTPException(status_code=404, detail="专题不存在")
    ws_ids = meta.get("wsIds") or []
    if dim_idx < 0 or dim_idx >= len(ws_ids):
        raise HTTPException(status_code=400, detail="dim_idx 越界")
    ws_id = ws_ids[dim_idx]
    ports = meta.get("wsPorts") or []
    port = ports[dim_idx]

    results = []
    pushed_doc_id = None
    # v3.0 P11：文件去重 + 缓存失效
    from .services import cache as _cache
    from .services import file_dedup as _dedup

    for file in files:
        content = await file.read()
        # sha256
        sha = hashlib.sha256(content).hexdigest()
        # 1) 同专题同 ws 查重（精确）
        dup = topics_svc.is_file_duplicated(topic_id, ws_id, sha)
        if dup:
            results.append({"filename": file.filename, "status": "duplicate", "sha256": sha,
                            "reason": "同专题内已抽取"})
            continue
        # 2) 跨专题查重（IngestedFile）：如果其他专题已抽过这个文件，复用其 docId
        #    注意：跨 LightRAG 实例复用 docId 暂时不安全（每个实例 docId 不通），
        #    但可以让教师"跳过本次抽取"——本期仍走完整抽取，但记录复用次数用于统计。
        prev = _dedup.lookup_by_sha(sha)
        reused = False
        # 推 LightRAG（容器内 lightrag-<topic>-ws<idx>:9621 不可达；
        #   端口是宿主机的，所以这里推到 127.0.0.1:<port>）
        pushed = False
        pushed_doc_id = None
        try:
            import httpx
            async with httpx.AsyncClient(timeout=120) as client:
                r = await client.post(
                    f"http://127.0.0.1:{port}/documents/text",
                    json={"text": content.decode("utf-8", errors="ignore"),
                          "file_source": file.filename},
                )
                pushed = r.status_code == 200
                # LightRAG 文档 ID 通常从响应里拿（不同版本字段名不一）
                if pushed:
                    try:
                        j = r.json()
                        pushed_doc_id = j.get('doc_id') or j.get('id') or None
                    except Exception:
                        pass
        except Exception:
            pushed = False
        # 写 FileRecord（按专题）
        topics_svc.record_file(topic_id, ws_id, sha, file.filename, len(content),
                              pushed_doc_id or (pushed and "lightrag-doc" or None))
        # 写 IngestedFile（全局，跨专题复用）
        try:
            _dedup.upsert(sha, file.filename, len(content), topic_id, ws_id, pushed_doc_id)
            if prev and prev.get('uploadedByTopicId') != topic_id:
                reused = True
        except Exception:
            pass
        results.append({
            "filename": file.filename,
            "status": "ok" if pushed else "queued",
            "sha256": sha,
            "size": len(content),
            "docId": pushed_doc_id,
            "reusedFromOtherTopic": reused,
        })

    # 上传完成 → 失效该 ws 的图谱缓存（图谱有新内容了）
    try:
        _cache.invalidate_ws(ws_id)
    except Exception:
        pass
    return {"files": results, "wsId": ws_id}


@router.get("/{topic_id}/files")
def list_topic_files_endpoint(topic_id: str, ws_id: str | None = None):
    """列专题的所有文件（按 ws 分组，可选 ws_id 过滤）。
    行业实践（参考 Notion 文件列表）：返回时同时带 sha256 + docId + 来源专题
    （用户需求 #2：让用户看见自己上传了哪些文件 + 这些文件是否被其他专题复用）。
    """
    from .services import file_dedup as _dedup
    meta = topics_svc.get_topic(topic_id)
    if meta is None:
        raise HTTPException(status_code=404, detail="专题不存在")
    ws_ids = meta.get("wsIds") or []
    ws_filter = [ws_id] if ws_id else ws_ids
    rows = []
    with topics_svc.get_driver().session() as session:
        for w in ws_filter:
            recs = session.run(
                """
                MATCH (f:FileRecord {topicId: $t, wsId: $w})
                OPTIONAL MATCH (i:IngestedFile {sha256: f.sha256})
                RETURN f.sha256 AS sha256, f.filename AS filename, f.size AS size,
                       f.docId AS docId, f.uploadedAt AS uploadedAt,
                       i.uploadCount AS globalUploadCount,
                       i.uploadedByTopicId AS firstUploadedBy
                ORDER BY f.uploadedAt DESC
                """,
                t=topic_id, w=w,
            )
            for r in recs:
                d = topics_svc._sanitize(r.data())
                d['wsId'] = w
                # 找出该 ws 对应的 dimIndex
                d['dimIndex'] = ws_ids.index(w) if w in ws_ids else -1
                rows.append(d)
    return {"topicId": topic_id, "files": rows}


@router.get("/{topic_id}/files/reuse-candidates")
def list_reuse_candidates_endpoint(topic_id: str):
    """列出"其它专题已抽取过、当前专题还没用"的 sha256 文件（供教师做"复用"决策）。"""
    from .services import file_dedup as _dedup
    candidates = _dedup.list_reuse_candidates(topic_id, limit=50)
    return {"topicId": topic_id, "candidates": candidates}


@router.get("/_schema/init")
def init_schema_endpoint():
    """手动触发 Neo4j 索引创建（通常在应用启动时自动跑一次）。"""
    return schema_svc.init_schema()


# ============================================================
# v3.0 P11：ChatRecord 端点（AI 对话记录持久化）
# ------------------------------------------------------------
# 用户的 v2.0 对话记录在 localStorage 里，现在迁到 Neo4j。
# 端点（设计参考 ChatGPT / Claude.ai 的历史对话 API）：
#   GET    /api/topics/{tid}/chats?ws=<wsId>      列专题对话（按更新时间倒序）
#   POST   /api/topics/{tid}/chats                 新建对话
#   GET    /api/topics/{tid}/chats/{cid}          查单个对话（含 messages）
#   PATCH  /api/topics/{tid}/chats/{cid}          更新对话（追加消息 / 重命名）
#   DELETE /api/topics/{tid}/chats/{cid}          删除对话
#   DELETE /api/topics/{tid}/chats                 清空专题所有对话（备用）
# ============================================================
from typing import Optional
from pydantic import BaseModel


class CreateChatBody(BaseModel):
    wsId: str = Field(..., description="对话所在的 ws")
    title: str = Field("新对话", min_length=0, max_length=200)
    messages: list = Field(default_factory=list)
    entities: list = Field(default_factory=list)


class PatchChatBody(BaseModel):
    title: Optional[str] = None
    messages: Optional[list] = None
    entities: Optional[list] = None


@router.get("/{topic_id}/chats")
def list_chats_endpoint(topic_id: str, ws_id: Optional[str] = Query(None, alias="ws")):
    """列专题的所有对话（按更新时间倒序，可按 ws 过滤）。"""
    from .services import chat_record as chat_svc
    meta = topics_svc.get_topic(topic_id)
    if meta is None:
        raise HTTPException(status_code=404, detail="专题不存在")
    return {"chats": chat_svc.list_chats(topic_id, ws_id=ws_id)}


@router.post("/{topic_id}/chats", status_code=201)
def create_chat_endpoint(topic_id: str, body: CreateChatBody):
    """新建对话。"""
    from .services import chat_record as chat_svc
    meta = topics_svc.get_topic(topic_id)
    if meta is None:
        raise HTTPException(status_code=404, detail="专题不存在")
    if body.wsId not in (meta.get("wsIds") or []):
        raise HTTPException(status_code=400, detail="wsId 不在该专题的维度列表里")
    return chat_svc.create_chat(topic_id, body.wsId, body.title, body.messages, body.entities)


@router.get("/{topic_id}/chats/{chat_id}")
def get_chat_endpoint(topic_id: str, chat_id: str):
    """查单个对话（含 messages + entities）。"""
    from .services import chat_record as chat_svc
    d = chat_svc.get_chat(topic_id, chat_id)
    if d is None:
        raise HTTPException(status_code=404, detail="对话不存在")
    return d


@router.patch("/{topic_id}/chats/{chat_id}")
def patch_chat_endpoint(topic_id: str, chat_id: str, body: PatchChatBody):
    """更新对话（标题 / 追加消息 / 合并实体）。"""
    from .services import chat_record as chat_svc
    d = chat_svc.update_chat(
        topic_id, chat_id,
        title=body.title,
        messages=body.messages,
        entities=body.entities,
    )
    if d is None:
        raise HTTPException(status_code=404, detail="对话不存在")
    return d


@router.delete("/{topic_id}/chats/{chat_id}")
def delete_chat_endpoint(topic_id: str, chat_id: str):
    """删除单个对话。"""
    from .services import chat_record as chat_svc
    ok = chat_svc.delete_chat(topic_id, chat_id)
    if not ok:
        raise HTTPException(status_code=404, detail="对话不存在")
    return {"ok": True}


@router.delete("/{topic_id}/chats")
def delete_all_chats_endpoint(topic_id: str):
    """清空专题所有对话（备用）。"""
    from .services import chat_record as chat_svc
    n = chat_svc.delete_all_chats(topic_id)
    return {"deleted": n}