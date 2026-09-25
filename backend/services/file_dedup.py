#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
file_dedup.py —— v3.0 跨专题文件去重与 LightRAG 实例共享
==================================================================
背景：
    LightRAG 抽取（chunk + embedding + entity/relation extract）是非常耗时的
    步骤（每个 .md 平均 5-15s）。如果不同专题上传同一个 .md，重复抽取就是
    巨大的浪费（CPU + LLM API 费用）。

    我们的解决思路（不引入新数据库）：
      1) 用 Neo4j 现有库（7688 展示库）记一张 IngestedFile 表（轻量，仅 sha256 + 路径 + 1次记录）
      2) 抽文件时先查 IngestedFile.sha256：
         - 命中 + 在同 ws 已抽取 → 直接返回 LightRAG 的 docId（秒级）
         - 命中 + 在其他 ws 已抽取 → LightRAG 跨实例不行，但 entity/relation 已
           抽取过可考虑直接复用（本期暂不实现跨实例实体合并，留作 P12）
         - 未命中 → 推 LightRAG 抽取 + 写 IngestedFile
      3) 写 FileRecord 时也写 IngestedFile（幂等 MERGE）

    行业实践参考：
      - LightRAG 自己的 doc_id 是 per-workspace 的（启动时 WORKSPACE 变量决定）
      - LightRAG 1.5.6 还不支持跨实例 query 合并 → 跨专题复用只能"省 LightRAG
        抽取时间 + embedding 费用"，实体仍按专题隔离（这正是用户要的：隔离）

设计要点：
    - 复用 Neo4j 展示库，不引入新库（用户需求 #5）
    - MERGE 写 IngestedFile 节点（首次上传首次写，重复上传不写）
    - 提供 `lookup_by_sha(sha)` 供 API 层在上传时秒级返回"是否已抽取"
    - 缓存到内存（进程级 LRU）减少 Neo4j 查询次数（用户需求 #7 的思路）
"""
from __future__ import annotations

import hashlib
from functools import lru_cache

from ..db import get_driver, _sanitize


# 进程级 LRU 缓存（key=sha256 → IngestedFile 节点数据）
# 默认 1024 个条目（每个 sha256 256 bit = 32 bytes，1MB 左右）
@lru_cache(maxsize=1024)
def _cache_get(sha256: str) -> dict | None:
    """缓存版 IngestedFile 查询；改由 invalidate() 清。"""
    return _db_get(sha256)


def _db_get(sha256: str) -> dict | None:
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            MATCH (f:IngestedFile {sha256: $s})
            RETURN f.sha256 AS sha256, f.filename AS filename, f.size AS size,
                   f.firstUploadedAt AS firstUploadedAt,
                   f.uploadedByTopicId AS uploadedByTopicId,
                   f.wsId AS wsId, f.docId AS docId
            """,
            s=sha256,
        ).single()
        if not rec:
            return None
        return _sanitize(rec.data())


def lookup_by_sha(sha256: str) -> dict | None:
    """公开 API：查某个 sha256 是否已经被其他专题抽取过。
    返回 None 表示未抽取（要走 LightRAG 完整流程）。
    返回 dict 表示已抽取（看 wsId 决定能否直接复用 docId）。
    """
    if not sha256:
        return None
    return _cache_get(sha256)


def upsert(sha256: str, filename: str, size: int, topic_id: str, ws_id: str, doc_id: str | None) -> dict:
    """把"已抽取文件"写入 IngestedFile（MERGE 幂等）。
    重复调用不会覆盖原值（除非首次 wsId 不同）。
    """
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            MERGE (f:IngestedFile {sha256: $s})
            ON CREATE SET f.filename = $n, f.size = $sz,
                          f.firstUploadedAt = datetime(),
                          f.uploadedByTopicId = $t, f.wsId = $w,
                          f.docId = $did, f.uploadCount = 1
            ON MATCH SET f.uploadCount = coalesce(f.uploadCount, 0) + 1,
                          f.lastReusedAt = datetime()
            RETURN f.sha256 AS sha256, f.filename AS filename, f.size AS size,
                   f.firstUploadedAt AS firstUploadedAt,
                   f.uploadedByTopicId AS uploadedByTopicId,
                   f.wsId AS wsId, f.docId AS docId,
                   f.uploadCount AS uploadCount, f.lastReusedAt AS lastReusedAt
            """,
            s=sha256, n=filename, sz=size, t=topic_id, w=ws_id, did=doc_id,
        ).single()
        # 清缓存（让下次读拿到最新值）
        _cache_get.cache_clear()
        return _sanitize(rec.data())


def compute_sha256(content: bytes) -> str:
    """辅助：算 sha256（hex）。"""
    return hashlib.sha256(content).hexdigest()


def list_reuse_candidates(topic_id: str, limit: int = 20) -> list[dict]:
    """列出"其它专题已抽取过"的 sha256 文件，可作为复用候选展示给教师。"""
    driver = get_driver()
    with driver.session() as session:
        recs = session.run(
            """
            MATCH (f:IngestedFile)
            WHERE f.uploadedByTopicId <> $tid
            RETURN f.sha256 AS sha256, f.filename AS filename, f.size AS size,
                   f.uploadedByTopicId AS uploadedByTopicId,
                   f.wsId AS wsId, f.uploadCount AS uploadCount,
                   f.firstUploadedAt AS firstUploadedAt
            ORDER BY f.uploadCount DESC, f.firstUploadedAt DESC
            LIMIT $lim
            """,
            tid=topic_id, lim=limit,
        )
        return [_sanitize(r.data()) for r in recs]