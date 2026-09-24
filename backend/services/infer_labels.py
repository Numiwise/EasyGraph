#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
infer_labels.py —— v3.0 LLM 反向归纳 DimMeta 标签
==================================================================
业务用途：
    教师新建专题后，每个维度的"卡片元数据"（name/badge/color/desc）
    由 LLM 根据该维度图谱的实际内容反向生成：
      - 拉取该 ws 的所有 entity_type + 每个类型的前 5 个示例实体
      - 调 LLM 生成 {name, badge, color, desc}
      - 写入 Neo4j (:DimMeta) 节点

P6 设计要点：
    - 触发时机：build 完成后自动一次，教师可手动触发
    - LLM 调通依赖 nginx /llm/ 反代（已在 nginx-webviz.conf 配置）
    - LLM 失败时 fallback：生成"维度 N"的占位 label，不阻塞 build
    - 返回 DimMeta 节点
==================================================================
"""
from __future__ import annotations

import json
import time

import httpx

from ..db import get_driver, _sanitize


# LLM 反代地址（nginx /llm/ 反代到 SiliconFlow OpenAI 兼容接口）
LLM_BASE_URL = "http://nginx/llm/v1"
LLM_MODEL = "deepseek-ai/DeepSeek-V3"


# ============================================================
# 从 Neo4j 拉 entity_type 统计
# ============================================================
def _fetch_type_stats(ws_id: str) -> list[dict]:
    """拉取 ws_id 下所有 entity_type + 每种类型的前 5 个示例实体。"""
    driver = get_driver()
    with driver.session() as session:
        # 兼容多种 label 形式（直接 ws_id 或 Node-(ws_id)）
        recs = session.run(
            """
            MATCH (n) WHERE n.entity_type IS NOT NULL
              AND (n.workspace = $ws OR labels(n)[0] = $ws OR toString(n.topicId) = $ws)
            WITH n.entity_type AS t, collect(DISTINCT n.entity_id)[..5] AS samples, count(n) AS cnt
            RETURN t, samples, cnt
            ORDER BY cnt DESC
            LIMIT 8
            """,
            ws=ws_id,
        )
        return [_sanitize(r.data()) for r in recs]


# ============================================================
# 调 LLM 生成 DimMeta
# ============================================================
def _call_llm_for_dim_meta(ws_id: str, types: list[dict]) -> dict:
    """调 LLM 生成 {name, badge, color, desc}。

    返回 dict（含上述 4 个字段）。失败时抛异常由 caller 处理。
    """
    # 构造 prompt
    type_lines = "\n".join(
        f"- 类型「{t['t']}」：{t['cnt']} 个，例如：{','.join(str(s) for s in t.get('samples') or [])}"
        for t in types
    )
    prompt = (
        f"你是教学知识图谱的「卡片设计师」。下面是一个知识图谱维度的实体类型统计：\n\n"
        f"{type_lines}\n\n"
        "请生成这张卡片的展示元数据（JSON，字段固定为 name/badge/color/desc）：\n"
        "- name: 6-8 字以内的中文标题\n"
        "- badge: 1-2 字的徽标字符（如「人」「地」「事」）\n"
        "- color: 主色调 hex（如 #4fa3ff），按类型特征选色（人物=蓝、地点=绿、典故=紫等）\n"
        "- desc: 25 字以内的简介\n\n"
        "只返回 JSON，不要任何解释。示例：{\"name\":\"茶人与典故\",\"badge\":\"人\",\"color\":\"#4fa3ff\",\"desc\":\"陆羽苏轼等人物和茶诗茶事\"}"
    )

    with httpx.Client(timeout=60) as client:
        resp = client.post(
            f"{LLM_BASE_URL}/chat/completions",
            json={
                "model": LLM_MODEL,
                "messages": [
                    {"role": "system", "content": "你是教学知识图谱的卡片设计师。"},
                    {"role": "user", "content": prompt},
                ],
                "temperature": 0.3,
                "max_tokens": 200,
            },
        )
        if resp.status_code != 200:
            raise RuntimeError(f"LLM HTTP {resp.status_code}: {resp.text[:200]}")
        data = resp.json()
        text = data["choices"][0]["message"]["content"].strip()
        # 解析 JSON（LLM 可能包在 ```json ... ``` 里）
        if text.startswith("```"):
            text = text.split("```", 2)[1]
            if text.startswith("json"):
                text = text[4:]
            text = text.strip().rstrip("`").strip()
        result = json.loads(text)
        # 字段校验
        for k in ("name", "badge", "color", "desc"):
            if k not in result:
                raise RuntimeError(f"LLM 输出缺少字段 {k}: {text[:200]}")
        return result


# ============================================================
# 写 DimMeta 节点
# ============================================================
def write_dim_meta(topic_id: str, ws_id: str, dim_index: int, meta: dict, inferred_by: str = "llm") -> None:
    """写 (:DimMeta) 节点。"""
    driver = get_driver()
    with driver.session() as session:
        session.run(
            """
            MERGE (m:DimMeta {id: $id})
            SET m.topicId = $topicId,
                m.wsId = $wsId,
                m.index = $idx,
                m.name = $name,
                m.badge = $badge,
                m.color = $color,
                m.desc = $desc,
                m.inferredBy = $by,
                m.inferredAt = datetime(),
                m.manuallyEdited = false,
                m.entityCount = 0,
                m.fileCount = 0
            """,
            id=f"{topic_id}_dim_{dim_index}",
            topicId=topic_id,
            wsId=ws_id,
            idx=dim_index,
            name=meta["name"],
            badge=meta["badge"],
            color=meta["color"],
            desc=meta["desc"],
            by=inferred_by,
        )


# ============================================================
# 主入口：为一个 ws 推断并写 DimMeta
# ============================================================
def infer_dim_meta_for_ws(topic_id: str, ws_id: str, dim_index: int) -> dict:
    """为单个 ws 推断 DimMeta。

    返回：dict（含 ok, name, badge, color, desc, error）
    """
    try:
        types = _fetch_type_stats(ws_id)
        if not types:
            # 没有 entity 数据 → fallback 占位标签
            fallback = {
                "name": f"维度 {dim_index}",
                "badge": str(dim_index)[:1],
                "color": "#94a3b8",
                "desc": "暂无数据，待 LightRAG 抽取完成后自动生成",
            }
            write_dim_meta(topic_id, ws_id, dim_index, fallback, inferred_by="fallback")
            return {"ok": True, "wsId": ws_id, "dimIndex": dim_index, **fallback, "source": "fallback"}

        meta = _call_llm_for_dim_meta(ws_id, types)
        write_dim_meta(topic_id, ws_id, dim_index, meta, inferred_by="qwen2.5-7b")
        return {"ok": True, "wsId": ws_id, "dimIndex": dim_index, **meta, "source": "llm"}
    except Exception as e:  # noqa: BLE001
        # LLM 失败 → fallback 不阻塞 build
        fallback = {
            "name": f"维度 {dim_index}",
            "badge": str(dim_index)[:1],
            "color": "#94a3b8",
            "desc": f"LLM 推断失败: {str(e)[:80]}",
        }
        write_dim_meta(topic_id, ws_id, dim_index, fallback, inferred_by="error")
        return {"ok": False, "wsId": ws_id, "dimIndex": dim_index, "error": str(e), **fallback, "source": "error"}


def infer_all_dims(topic_id: str, ws_ids: list[str]) -> dict:
    """为整个专题的所有 ws（除 master）推断 DimMeta。"""
    # master（第 0 个）也推断一份，但通常教师只看 sub
    results = []
    for idx, ws_id in enumerate(ws_ids):
        r = infer_dim_meta_for_ws(topic_id, ws_id, idx)
        results.append(r)
    return {"topicId": topic_id, "results": results}


# ============================================================
# 手动触发接口（前端"重新生成标签"按钮）
# ============================================================
def relabel_dim(topic_id: str, dim_index: int, ws_ids: list[str]) -> dict:
    """手动重新生成某维度的 DimMeta。"""
    if dim_index < 0 or dim_index >= len(ws_ids):
        return {"ok": False, "error": f"dim_index 越界: {dim_index}"}
    return infer_dim_meta_for_ws(topic_id, ws_ids[dim_index], dim_index)