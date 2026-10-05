#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
topics.py —— 专题（Topic）的 CRUD + 端口分配
==================================================================
v3.0 通用化的核心数据对象。一个专题 = 一个独立的知识图谱领域，包含了：
  - 1 个 master 实例（g00）+ N 个 sub 实例（g01..g0N）
  - 自己的端口段（basePort 起始的 N+1 个连续端口）
  - 自己专属的 Neo4j label 前缀 + FileRecord 集合

本文件职责：
  1) create_topic(appTitle, dimCount)  -> 生成 topicId + 端口段 + 写 Neo4j
  2) get_topic(topicId)               -> TopicMeta + 所有 DimMeta 列表
  3) list_topics(include_deleted)     -> 列出专题
  4) soft_delete_topic(topicId)       -> 标记 status='deleted' + 记录 deletedAt
  5) restore_topic(topicId)           -> 撤销软删除
  6) purge_topic(topicId)             -> 彻底删除（暂未实现容器清理，留给 P4）

topicId 命名规则：
  t_<unix_ts>_<slug>  例如 t_1727123456_tea
  - 人类可读（含主题 slug）
  - 时间序排序友好（按字典序就是按创建时间）
  - 与工作区 id（gXX_<slug>）前缀不同，避免混淆

端口分配策略：
  - 第一个专题从 9621 开始（与 v2.0 兼容，方便老实例继续用）
  - 后续专题往后顺延：第二个从 9621 + 第一个的端口数 + 1
  - 这样老容器（g01..g06 占 9622..9627）继续可用，不会被覆盖
==================================================================
"""
from __future__ import annotations

import re
import time

from . import storage as storage_svc
from ..db import get_driver, _sanitize


# 第一个专题的基准端口（与 v2.0 实例兼容：g00=9621, g01=9622...g06=9627）
DEFAULT_BASE_PORT = 9621

# v2.0 老实例硬编码占用的端口（lightrag-server + lightrag-g01..g06）
# 这些容器不在我们的 Neo4j TopicMeta 里，端口分配时必须主动避开
# 如果你部署时改了 v2.0 的端口，这里也要同步改
V2_LEGACY_PORTS = frozenset({9621, 9622, 9623, 9624, 9625, 9626, 9627})


# ============================================================
# 工具函数
# ============================================================
def _slugify(text: str) -> str:
    """把任意字符串变成 ASCII slug。

    - 去标点 / 转小写
    - 中文 / 非 ASCII 字符 → 直接去掉（保留 unicode 字母数字）
    - 多余下划线合并 + 去首尾
    - 空结果回退到 'topic'
    """
    s = re.sub(r"[^A-Za-z0-9\u4e00-\u9fff]+", "_", (text or "").strip())
    s = re.sub(r"_+", "_", s).strip("_").lower()
    return s or "topic"


def _allocate_ports(dim_count: int, exclude: set[int] | None = None,
                    start_at: int = DEFAULT_BASE_PORT) -> tuple[int, list[int]]:
    """为新专题分配 N+1 个连续端口（master + N 个 sub）。

    参数：
        dim_count: 维度数 N（专题内维度数）
        exclude:   不允许占用的端口集合（v2.0 老实例的端口）
        start_at:  起点端口（默认 DEFAULT_BASE_PORT=9621；测试可改成其它值）

    返回：
        (base_port, [master_port, sub1_port, ..., subN_port])
        其中 master_port = base_port, sub_i_port = base_port + i

    实现：从 start_at 开始往上找，连续 N+1 个都未被占用的段。
    """
    # 把 v2.0 老实例端口与用户传入的 exclude 合并
    used = set(exclude or set()) | V2_LEGACY_PORTS
    total = dim_count + 1  # master + N sub
    base = start_at
    while True:
        candidate = list(range(base, base + total))
        if all(p not in used for p in candidate):
            return base, candidate
        base += total  # 跳到下一段


def _used_ports() -> set[int]:
    """从 Neo4j 拉所有活跃专题的端口集合（status != 'deleted'）。"""
    driver = get_driver()
    with driver.session() as session:
        recs = session.run(
            """
            MATCH (n:TopicMeta)
            WHERE n.status IS NULL OR n.status <> 'deleted'
            RETURN n.wsPorts AS ports
            """
        )
        used: set[int] = set()
        for rec in recs:
            for p in rec.get("ports") or []:
                try:
                    used.add(int(p))
                except (TypeError, ValueError):
                    pass
        return used


# ============================================================
# 私有：把 TopicMeta 写入 Neo4j（与目录写入拆开便于测试/重用）
# ============================================================
def _persist_topic_node(
    topic_id: str, app_title: str, dim_count: int, ws_ids: list[str],
    ports: list[int], base_port: int, prompt_profile: str,
) -> dict:
    """在 Neo4j 创建 TopicMeta 节点并返回其元数据。"""
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            CREATE (n:TopicMeta {
                id: $id,
                appTitle: $title,
                status: 'draft',
                dimCount: $dc,
                wsIds: $ws_ids,
                wsPorts: $ports,
                basePort: $bp,
                promptProfile: $pp,
                createdAt: datetime(),
                updatedAt: datetime(),
                deletedAt: null,
                fileCount: 0,
                entityCount: 0,
                edgeCount: 0
            })
            RETURN n.id AS id, n.appTitle AS appTitle, n.status AS status,
                   n.dimCount AS dimCount, n.wsIds AS wsIds, n.wsPorts AS wsPorts,
                   n.basePort AS basePort, n.promptProfile AS promptProfile,
                   n.createdAt AS createdAt
            """,
            id=topic_id,
            title=app_title,
            dc=dim_count,
            ws_ids=ws_ids,
            ports=ports,
            bp=base_port,
            pp=prompt_profile,
        ).single()
    return _sanitize(rec.data())


def _persist_topic_storage(
    topic_id: str, app_title: str, dim_count: int, ws_ids: list[str],
    base_port: int, ports: list[int], prompt_profile: str, meta: dict,
) -> None:
    """写专题目录骨架 + 配置文件（storage 失败也不抛 — 由调用方决定如何处置）。"""
    try:
        storage = storage_svc.create_topic_layout(topic_id, ws_ids)
        storage_svc.write_topic_config(
            topic_id,
            meta={
                "appTitle": app_title,
                "dimCount": dim_count,
                "basePort": base_port,
                "wsPorts": ports,
                "status": "draft",
                "promptProfile": prompt_profile,
            },
            storage=storage,
        )
    except Exception as e:  # noqa: BLE001
        # 目录创建失败不阻塞专题创建（专题在 Neo4j 里已存在，可手动修复目录）
        meta["storageError"] = str(e)


# ============================================================
# CRUD 主体
# ============================================================
def create_topic(app_title: str, dim_count: int, *, prompt_profile: str = 'general_zh') -> dict:
    """创建新专题。

    参数：
        app_title: 专题名（教师填的，如"茶文化"）
        dim_count: 维度数（4/6/8/自定义 N）
        prompt_profile: v3.0 P15 — 抽取 Prompt Profile 文件名（不含扩展名）。
                        默认 'general_zh'；也支持 'lychee_culture'、'custom' 等。
                        写入 TopicMeta.promptProfile 字段，build.sh 据此设置
                        LightRAG 容器的 ENTITY_TYPE_PROMPT_FILE 环境变量。

    返回：
        dict：完整 TopicMeta 节点内容（含生成的 topicId + wsIds + ports）

    流程：
        1) 参数校验（dim_count + prompt_profile 白名单）
        2) 端口分配（避开 V2_LEGACY_PORTS + 现有活跃专题端口）
        3) topic_id 生成（t_<ts>_<slug>）+ wsIds 列表（master + N sub）
        4) 写 Neo4j（_persist_topic_node）
        5) 写存储（_persist_topic_directory，失败不阻塞）
    """
    if not (1 <= dim_count <= 64):
        raise ValueError(f"dim_count 必须在 1..64 之间，得到 {dim_count}")

    # v3.0 P15：白名单 prompt_profile（防止前端误传任意文件名）
    _ALLOWED_PROFILES = {'general_zh', 'lychee_culture', 'custom'}
    if prompt_profile not in _ALLOWED_PROFILES:
        raise ValueError(
            f"prompt_profile '{prompt_profile}' 不在白名单 {_ALLOWED_PROFILES} 中"
        )

    base_port, ports = _allocate_ports(dim_count, exclude=_used_ports())

    ts = int(time.time())
    topic_id = f"t_{ts}_{_slugify(app_title)}"

    # wsIds 列表：第 0 个是 master，后 N 个是 sub
    ws_ids = [f"{topic_id}_g{idx:02d}_master" if idx == 0 else f"{topic_id}_g{idx:02d}" for idx in range(dim_count + 1)]

    # 4) 写 Neo4j TopicMeta 节点
    meta = _persist_topic_node(
        topic_id=topic_id,
        app_title=app_title,
        dim_count=dim_count,
        ws_ids=ws_ids,
        ports=ports,
        base_port=base_port,
        prompt_profile=prompt_profile,
    )
    # 5) 写目录骨架 + 配置 JSON（失败仅记录到 meta.storageError，不阻塞）
    _persist_topic_storage(
        topic_id=topic_id,
        app_title=app_title,
        dim_count=dim_count,
        ws_ids=ws_ids,
        base_port=base_port,
        ports=ports,
        prompt_profile=prompt_profile,
        meta=meta,
    )
    return meta


def get_topic(topic_id: str) -> dict | None:
    """查单个专题的元数据（含所有 DimMeta）。

    内部一次 session 内两次 Cypher（拿 TopicMeta + 拿 DimMeta 列表）。
    两次而非一次 union 因为 DimMeta 字段多，union 反而可读性差 + 返回
    多行会触发 driver 警告。
    """
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            MATCH (t:TopicMeta {id: $id})
            RETURN t.id AS id, t.appTitle AS appTitle, t.status AS status,
                   t.dimCount AS dimCount, t.wsIds AS wsIds, t.wsPorts AS wsPorts,
                   t.basePort AS basePort, t.createdAt AS createdAt,
                   t.updatedAt AS updatedAt, t.deletedAt AS deletedAt,
                   t.fileCount AS fileCount, t.entityCount AS entityCount,
                   t.edgeCount AS edgeCount
            """,
            id=topic_id,
        ).single()
        if not rec:
            return None
        data = _sanitize(rec.data())
        # 把每个 DimMeta 的具体内容也带回去（前端要 name/badge/color/desc）
        dims_rec = session.run(
            """
            MATCH (d:DimMeta {topicId: $id})
            RETURN d.id AS id, d.wsId AS wsId, d.index AS index,
                   d.name AS name, d.badge AS badge, d.color AS color, d.desc AS desc,
                   d.fileCount AS fileCount, d.entityCount AS entityCount,
                   d.inferredBy AS inferredBy, d.manuallyEdited AS manuallyEdited
            ORDER BY d.index
            """,
            id=topic_id,
        )
        data["dims"] = [_sanitize(r.data()) for r in dims_rec]
        return data


def list_topics(include_deleted: bool = False) -> list[dict]:
    """列专题（默认只看活跃，include_deleted=True 时包含软删除的）。"""
    driver = get_driver()
    cypher = "MATCH (n:TopicMeta)"
    if not include_deleted:
        cypher += " WHERE n.status IS NULL OR n.status <> 'deleted'"
    cypher += " RETURN n.id AS id, n.appTitle AS appTitle, n.status AS status, n.dimCount AS dimCount, n.createdAt AS createdAt ORDER BY n.createdAt DESC"
    with driver.session() as session:
        recs = session.run(cypher)
        return [_sanitize(r.data()) for r in recs]


def soft_delete_topic(topic_id: str) -> dict:
    """软删除：标记 status='deleted' + 记录 deletedAt。

    实际容器 / 文件清理留给 P4（build/启动时再处理）。
    """
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            MATCH (n:TopicMeta {id: $id})
            SET n.status = 'deleted',
                n.deletedAt = datetime(),
                n.updatedAt = datetime()
            RETURN n.id AS id, n.status AS status, n.deletedAt AS deletedAt
            """,
            id=topic_id,
        ).single()
        if not rec:
            return {"ok": False, "error": "专题不存在"}
    # v3.0 P2：把目录 + 配置移到 .trash/（30 天保留）
    try:
        storage_svc.soft_move_to_trash(topic_id)
    except Exception as e:  # noqa: BLE001
        # 文件移动失败不阻塞软删除（Neo4j 标记已生效）
        pass
    return {"ok": True, **_sanitize(rec.data())}


def restore_topic(topic_id: str) -> dict:
    """从软删除恢复（仅 30 天内可恢复，由前端判断；后端不做时间校验）。"""
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            MATCH (n:TopicMeta {id: $id})
            WHERE n.status = 'deleted'
            SET n.status = 'ready',
                n.deletedAt = null,
                n.updatedAt = datetime()
            RETURN n.id AS id, n.status AS status
            """,
            id=topic_id,
        ).single()
        if not rec:
            return {"ok": False, "error": "专题不存在或未被删除"}
    # v3.0 P2：从 .trash/ 移回
    try:
        storage_svc.restore_from_trash(topic_id)
    except Exception:  # noqa: BLE001
        pass
    return {"ok": True, **_sanitize(rec.data())}


# ============================================================
# v3.0 P8：FileRecord 查重 + 记录
# ============================================================
def is_file_duplicated(topic_id: str, ws_id: str, sha256: str) -> bool:
    """按 (topicId, wsId, sha256) 查 Neo4j FileRecord，存在即重复。"""
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            MATCH (f:FileRecord {topicId: $t, wsId: $w, sha256: $s})
            RETURN f.docId AS did
            """,
            t=topic_id, w=ws_id, s=sha256,
        ).single()
        return rec is not None


def record_file(topic_id: str, ws_id: str, sha256: str, filename: str,
                size: int, doc_id: str | None) -> None:
    """记录 FileRecord 节点（v3.0 P8）。"""
    driver = get_driver()
    with driver.session() as session:
        # 1) 写 / 更新 FileRecord
        session.run(
            """
            MERGE (f:FileRecord {topicId: $t, wsId: $w, sha256: $s})
            SET f.filename = $n,
                f.size = $sz,
                f.docId = $did,
                f.uploadedAt = datetime()
            """,
            t=topic_id, w=ws_id, s=sha256, n=filename, sz=size, did=doc_id,
        )
        # 2) 同步更新 TopicMeta.fileCount + ws 对应 dim 的 fileCount（如果有 DimMeta）
        session.run(
            """
            MATCH (t:TopicMeta {id: $t})
            SET t.fileCount = coalesce(t.fileCount, 0) + 1,
                t.updatedAt = datetime()
            WITH t
            OPTIONAL MATCH (d:DimMeta {topicId: $t, wsId: $w})
            SET d.fileCount = coalesce(d.fileCount, 0) + 1,
                d.updatedAt = datetime()
            """,
            t=topic_id, w=ws_id,
        )