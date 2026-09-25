#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
neo4j_schema.py —— v3.0 通用化的 Neo4j 索引 / 约束迁移
==================================================================
v3.0 在 Neo4j 展示库新增三个 label：
  TopicMeta：每个专题一个节点（专题元数据 + 软删除标记 + 端口规划）
  DimMeta：  每个维度一个节点（前端卡片展示用，LLM 反向归纳生成）
  FileRecord：每个上传过的文件一条记录（sha256 查重 + LightRAG docId 反查）

本文件职责：
  1) 启动时执行 CREATE CONSTRAINT / CREATE INDEX（幂等，IF NOT EXISTS）
  2) 后续 v3.x 升级时的 schema 迁移也在这里追加新函数

设计要点：
  - 不引入 alembic 等重型迁移工具：本项目 schema 简单，5 条语句够用
  - 写入库（lightrag-neo4j:7687）不动，那是 LightRAG 自己的存储
  - 本文件只管展示库（neo4j-display:7688）
==================================================================
"""
from __future__ import annotations

from ..db import get_driver, _sanitize


# TopicMeta：id 唯一约束 + status 普通索引（回收站列表查询常用）
_TOPICMETA_STMTS = [
    "CREATE CONSTRAINT topicmeta_id IF NOT EXISTS FOR (n:TopicMeta) REQUIRE n.id IS UNIQUE",
    "CREATE INDEX topicmeta_status IF NOT EXISTS FOR (n:TopicMeta) ON (n.status)",
]

# DimMeta：id 唯一约束 + topicId 普通索引（按专题列出所有维度时用）
_DIMMETA_STMTS = [
    "CREATE CONSTRAINT dimmeta_id IF NOT EXISTS FOR (n:DimMeta) REQUIRE n.id IS UNIQUE",
    "CREATE INDEX dimmeta_topic IF NOT EXISTS FOR (n:DimMeta) ON (n.topicId)",
]

# FileRecord：(topicId, wsId, sha256) 复合唯一约束 + docId 普通索引（按 docId 反查）
#   v3.0 复用：在 (wsId, sha256) 维度上再加唯一索引 — 同一文件被不同专题复用时
#   可以借这条索引快速查重（见 file_dedup.py）
_FILERECORD_STMTS = [
    "CREATE CONSTRAINT filerecord_pk IF NOT EXISTS FOR (n:FileRecord) REQUIRE (n.topicId, n.wsId, n.sha256) IS UNIQUE",
    "CREATE INDEX filerecord_topic IF NOT EXISTS FOR (n:FileRecord) ON (n.topicId)",
    "CREATE INDEX filerecord_doc IF NOT EXISTS FOR (n:FileRecord) ON (n.docId)",
    "CREATE INDEX filerecord_sha IF NOT EXISTS FOR (n:FileRecord) ON (n.sha256)",
]

# ChatRecord：v3.0 P11 —— AI 对话记录从 localStorage 迁到 Neo4j
#   标签设计：
#     (t:TopicMeta)-[:HAS_CHAT]->(c:ChatRecord)
#   一个 ChatRecord 代表一次完整对话（含 messages / entities / createdAt）
#   字段：
#     id          : 全局唯一 (c_<timestamp>_<rand>)
#     topicId     : 所属专题（CHILD_OF 关系）
#     wsId        : 当时对话所在的 ws（子图）
#     title       : 自动取的对话标题（首条问题前 24 字）
#     messages    : JSON 字符串 [{role,text,ts,srcIds,fps,entities}]
#     entities    : JSON 字符串（涉及实体 + 关系，回顾用）
#     createdAt / updatedAt
_CHATRECORD_STMTS = [
    "CREATE CONSTRAINT chatrecord_id IF NOT EXISTS FOR (n:ChatRecord) REQUIRE n.id IS UNIQUE",
    "CREATE INDEX chatrecord_topic IF NOT EXISTS FOR (n:ChatRecord) ON (n.topicId)",
    "CREATE INDEX chatrecord_ws IF NOT EXISTS FOR (n:ChatRecord) ON (n.wsId)",
]

# IngestedFile：v3.0 P11 —— 跨专题的"已抽取文件"全局索引（轻量）
#   当教师 A 上传了某个 .md，其他专题可以直接复用（避免 LightRAG 重抽）。
#   字段：
#     sha256      : 文件指纹（唯一）
#     filename    : 原文件名（方便复用时显示）
#     size        : 字节数
#     firstUploadedAt : 首次入库时间
#     uploadedByTopicId : 首次上传的专题 id（追踪来源）
#     wsId        : 首次上传的 ws（保留 LightRAG 实例的标识）
#   跨专题复用：当某专题上传同 sha256 文件时，detected_by_siblings=true，
#   可提示教师"这个文件在「专题X」已经抽取过，要不要复用？"
_INGESTEDFILE_STMTS = [
    "CREATE CONSTRAINT ingestedfile_sha IF NOT EXISTS FOR (n:IngestedFile) REQUIRE n.sha256 IS UNIQUE",
]

ALL_STMTS = (
    _TOPICMETA_STMTS + _DIMMETA_STMTS + _FILERECORD_STMTS
    + _CHATRECORD_STMTS + _INGESTEDFILE_STMTS
)


def init_schema() -> dict:
    """启动时调用：创建所有 v3.0 新增的 label / index / constraint。"""
    driver = get_driver()
    result = {"created": 0, "existed": 0, "errors": []}
    with driver.session() as session:
        for stmt in ALL_STMTS:
            try:
                session.run(stmt)
                result["created"] += 1
            except Exception as e:  # noqa: BLE001
                msg = str(e)
                # IF NOT EXISTS 静默跳过但并发场景可能抛"已存在"——视为成功
                if "already exists" in msg or "EquivalentSchemaRuleAlreadyExists" in msg:
                    result["existed"] += 1
                else:
                    result["errors"].append({"stmt": stmt[:80], "error": msg})
    return result


def list_all_topicmeta() -> list[dict]:
    """列出所有 TopicMeta 节点（含软删除的）—— 给回收站页面用。"""
    driver = get_driver()
    with driver.session() as session:
        recs = session.run(
            """
            MATCH (n:TopicMeta)
            RETURN n.id AS id, n.appTitle AS appTitle, n.status AS status,
                   n.dimCount AS dimCount, n.createdAt AS createdAt,
                   n.deletedAt AS deletedAt
            ORDER BY n.createdAt DESC
            """
        )
        return [_sanitize(rec.data()) for rec in recs]