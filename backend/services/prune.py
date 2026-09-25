#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
prune.py —— v3.0 Neo4j 剪裁服务（k-core）
==================================================================
业务用途：
    LightRAG 抽完图谱后，Neo4j 展示库里会有大量"度=1"的离散点
    （单条孤立的实体-关系）。这些点对教学展示无意义（看起来散乱），
    需要按 k-core 算法删除：
      - degree < k 的节点 + 它相连的边
      - 反复迭代直到图稳定
      - 默认 k=2（你的方案 #5：k ≤ 2 默认）

P5 设计要点：
    - 只剪裁指定 ws_id 的节点（不影响其它专题/v2.0 老数据）
    - 剪裁前统计节点/边数；剪裁后返回 delta，让前端展示"剪掉了 N 个节点"
    - 异步接口，方便大型图谱
    - 幂等：剪裁已剪裁过的图谱不会出错
==================================================================
"""
from __future__ import annotations

import time
from typing import Iterable

from ..db import get_driver, _sanitize


DEFAULT_K = 2  # 用户定：默认 k ≤ 2


def prune_workspace(ws_id: str, k: int = DEFAULT_K) -> dict:
    """对指定 ws_id 做 k-core 剪裁。

    参数：
        ws_id: Neo4j label（如 g00_master_all 或 t_xxx_g00_master）
        k:     k-core 的 k 值（保留 degree ≥ k 的节点）

    返回：
        dict: {deletedNodes, deletedEdges, beforeNodes, beforeEdges, afterNodes, afterEdges, elapsedMs}
    """
    if k < 1:
        raise ValueError(f"k 必须 >= 1，得到 {k}")

    driver = get_driver()
    t0 = time.time()
    with driver.session() as session:
        # 1) 剪裁前统计
        before = session.run(
            f"MATCH (n:`{ws_id}`) RETURN count(n) AS nodes",
        ).single()
        before_nodes = before["nodes"]
        before_edges = session.run(
            f"MATCH ()-[r]->() WHERE type(r) <> '' AND (startNode(r).`{ws_id}` IS NOT NULL OR labels(startNode(r))[0] = $ws) RETURN count(r) AS edges",
            ws=ws_id,
        ).single()
        before_edges_count = before_edges["edges"] if before_edges else 0

        # 2) 删除 degree < k 的节点（DETACH DELETE 自动删边）
        #    反复迭代直到稳定（k-core 算法）
        #    简单实现：循环删除 degree<k 的节点，直到没有可删的
        total_deleted_nodes = 0
        for iteration in range(10):  # 最多 10 轮（防死循环）
            result = session.run(
                """
                MATCH (n) WHERE labels(n)[0] = $ws AND size((n)-[]-()) < $k
                WITH collect(n) AS victims
                FOREACH (n IN victims | DETACH DELETE n)
                RETURN size(victims) AS deleted_this_round
                """,
                ws=ws_id, k=k,
            ).single()
            deleted = result["deleted_this_round"]
            total_deleted_nodes += deleted
            if deleted == 0:
                break

        # 3) 剪裁后统计
        after_nodes = session.run(
            f"MATCH (n:`{ws_id}`) RETURN count(n) AS nodes",
        ).single()["nodes"]
        after_edges = session.run(
            f"MATCH (n:`{ws_id}`)-[r]->() RETURN count(r) AS edges",
        ).single()["edges"]

    return {
        "wsId": ws_id,
        "k": k,
        "beforeNodes": before_nodes,
        "beforeEdges": before_edges_count,
        "deletedNodes": total_deleted_nodes,
        "afterNodes": after_nodes,
        "afterEdges": after_edges,
        "elapsedMs": int((time.time() - t0) * 1000),
    }


def prune_topic(topic_id: str, ws_ids: list[str], k: int = DEFAULT_K) -> dict:
    """对整个专题的 N+1 个 ws 都做 k-core 剪裁。

    P5 设计：建图完成后批量调用一次。
    """
    results = []
    for ws_id in ws_ids:
        try:
            r = prune_workspace(ws_id, k)
            results.append({"wsId": ws_id, **r, "ok": True})
        except Exception as e:  # noqa: BLE001
            results.append({"wsId": ws_id, "ok": False, "error": str(e)})
    # 剪裁完 → 缓存失效（图谱节点数变了）
    try:
        from . import cache as _cache
        _cache.invalidate_topic(topic_id, ws_ids)
    except Exception:
        pass
    return {
        "topicId": topic_id,
        "k": k,
        "results": results,
        "totalDeletedNodes": sum(r.get("deletedNodes", 0) for r in results),
    }