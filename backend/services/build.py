#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
build.py —— v3.0 专题建图流程编排
==================================================================
业务用途：
    教师点击"开始构建图谱"时，本服务负责：
      1) 生成 docker run 脚本（写到 data/topics/<id>/build.sh）
      2) 把 TopicMeta.status 设为 'building'
      3) 等教师手动执行 build.sh（开发态的妥协；详见 lightrag_manager.py）
      4) 轮询所有 ws 的 LightRAG /health 直到全部就绪
      5) 触发 master 链接（如果还没建）
      6) 把 TopicMeta.status 设为 'ready'

设计要点：
    - 整个流程是异步的（P3 前端可以轮询进度）
    - 当前实现：写脚本 + 标记 status='building'，等人工触发。
      真正"全自动启动容器"需要宿主机 agent（P4 演进项）。
    - 标记状态用 Neo4j TopicMeta.status 字段，前端 GET /api/topics/{id} 看到

状态机：
    draft   → building  → ready
                     ↓
                   failed
==================================================================
"""
from __future__ import annotations

import asyncio
import datetime
from pathlib import Path

from . import lightrag_manager as lm
from . import topics as topics_svc
from . import prune as prune_svc
from . import infer_labels as infer_svc
from ..db import get_driver, _sanitize


async def _post_build_pipeline(topic_id: str, ws_ids: list[str]) -> None:
    """建图完成后的后台处理：剪裁 + LLM 反向归纳标签。

    P5 + P6：跑完后 Neo4j 里的图谱更干净（删离散点），DimMeta 节点写好。
    失败不抛异常（已用 fallback）。
    """
    try:
        # 1) k-core 剪裁
        prune_result = prune_svc.prune_topic(topic_id, ws_ids)
        print(f"[post-build] prune: {prune_result.get('totalDeletedNodes', 0)} nodes deleted")
    except Exception as e:  # noqa: BLE001
        print(f"[post-build] prune failed: {e}")
    try:
        # 2) LLM 反向归纳标签
        infer_result = infer_svc.infer_all_dims(topic_id, ws_ids)
        print(f"[post-build] infer_labels: {len(infer_result.get('results', []))} dims")
    except Exception as e:  # noqa: BLE001
        print(f"[post-build] infer_labels failed: {e}")


async def start_build(topic_id: str) -> dict:
    """启动建图流程（异步编排）。

    返回：
        dict: {ok, status, scriptPath, message}
    """
    meta = topics_svc.get_topic(topic_id)
    if not meta:
        return {"ok": False, "error": "专题不存在"}
    if meta["status"] == "deleted":
        return {"ok": False, "error": "专题已被删除"}

    ws_ids = meta.get("wsIds") or []
    ports = meta.get("wsPorts") or []
    if len(ws_ids) != len(ports) or not ws_ids:
        return {"ok": False, "error": "专题元数据异常：wsIds 与 wsPorts 长度不匹配"}

    # 标记 status='building'
    _set_topic_status(topic_id, "building")

    # 生成 build.sh 脚本
    try:
        script_path = lm.write_build_script(topic_id, ws_ids, ports)
    except Exception as e:  # noqa: BLE001
        _set_topic_status(topic_id, "failed", error=str(e))
        return {"ok": False, "error": f"生成启动脚本失败: {e}"}

    # 生成 stop.sh（教师停用时用）
    try:
        stop_path = lm.write_stop_script(topic_id, ws_ids)
    except Exception:
        stop_path = None

    # 后台任务：等用户手动执行 build.sh 后，自动检测就绪状态
    #   这里没法"等用户执行"，所以 P4 简化为：标记 status='building'，
    #   让前端轮询显示"等待教师执行 build.sh"
    return {
        "ok": True,
        "status": "building",
        "scriptPath": str(script_path),
        "stopScriptPath": str(stop_path) if stop_path else None,
        "wsCount": len(ws_ids),
        "ports": ports,
        "message": (
            f"已生成启动脚本。请在宿主机执行：\n"
            f"  bash {script_path}\n"
            f"启动完成后，状态会自动转为 ready。"
        ),
    }


async def check_build_status(topic_id: str) -> dict:
    """查询建图进度（前端轮询用）。

    返回：
        dict: {
          "status": "draft"/"building"/"ready"/"failed",
          "wsStatus": {ws_id: {ready: bool, info: {...}}, ...},
          "readyCount": N,
          "totalCount": M,
        }
    """
    meta = topics_svc.get_topic(topic_id)
    if not meta:
        return {"ok": False, "error": "专题不存在"}

    ws_ids = meta.get("wsIds") or []
    ports = meta.get("wsPorts") or []
    ws_status = {}
    for ws_id, port in zip(ws_ids, ports):
        # 即使 status 不是 building，也允许查看就绪状态（教师可能没启动 build 也想看）
        h = await lm.check_lightrag_health(port)
        ws_status[ws_id] = {
            "port": port,
            "ready": h["ready"],
            "info": h["info"],
        }
    ready_count = sum(1 for s in ws_status.values() if s["ready"])

    # 全部 ready → 自动转 status='ready' + 触发剪裁 + LLM 反向归纳
    if ready_count == len(ws_ids) and len(ws_ids) > 0 and meta["status"] != "ready":
        _set_topic_status(topic_id, "ready")
        # 失效缓存：建图完成意味着图谱数据可能变化（剪裁会删孤立点）
        try:
            from . import cache as _cache
            _cache.invalidate_topic(topic_id, ws_ids)
        except Exception:
            pass
        # 后台异步执行：剪裁 + LLM 推断（不阻塞响应）
        asyncio.create_task(_post_build_pipeline(topic_id, ws_ids))

    return {
        "ok": True,
        "status": meta["status"],
        "wsStatus": ws_status,
        "readyCount": ready_count,
        "totalCount": len(ws_ids),
        "allReady": ready_count == len(ws_ids) and len(ws_ids) > 0,
    }


def _set_topic_status(topic_id: str, status: str, error: str | None = None) -> None:
    """直接更新 TopicMeta.status（不抛异常）。"""
    driver = get_driver()
    with driver.session() as session:
        if error:
            session.run(
                """
                MATCH (n:TopicMeta {id: $id})
                SET n.status = $s, n.updatedAt = datetime(), n.lastError = $err
                """,
                id=topic_id, s=status, err=error,
            )
        else:
            session.run(
                """
                MATCH (n:TopicMeta {id: $id})
                SET n.status = $s, n.updatedAt = datetime()
                """,
                id=topic_id, s=status,
            )