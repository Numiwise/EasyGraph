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
_FILERECORD_STMTS = [
    "CREATE CONSTRAINT filerecord_pk IF NOT EXISTS FOR (n:FileRecord) REQUIRE (n.topicId, n.wsId, n.sha256) IS UNIQUE",
    "CREATE INDEX filerecord_topic IF NOT EXISTS FOR (n:FileRecord) ON (n.topicId)",
    "CREATE INDEX filerecord_doc IF NOT EXISTS FOR (n:FileRecord) ON (n.docId)",
]

ALL_STMTS = _TOPICMETA_STMTS + _DIMMETA_STMTS + _FILERECORD_STMTS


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