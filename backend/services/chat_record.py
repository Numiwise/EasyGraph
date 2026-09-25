#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
chat_record.py —— v3.0 AI 对话记录持久化到 Neo4j
==================================================================
背景（用户需求 #6）：
    v2.0 的对话记录存在浏览器 localStorage 里（key=qchat_<ws>_<convId>）。
    问题：
      - 换浏览器 / 清理浏览器数据 → 历史对话丢失
      - 没法在团队/教师间共享
      - 没法基于历史做"高质量问答"统计

    解决方案：
      - 把对话记录从 localStorage 迁到 Neo4j（复用现有 7688 展示库）
      - 用 ChatRecord 节点存一条完整对话（含 messages + entities）
      - 用 (TopicMeta)-[:HAS_CHAT]->(ChatRecord) 关系索引

设计要点：
    - messages 是 JSON 字符串（Neo4j 没有强类型数组节点，JSON 字符串最简单）
    - entities 是本次对话涉及到的实体列表（用于"走过的子图"复现）
    - 单字段读 → 用 GET /api/topics/{tid}/chats/{cid}
    - 列表 → 用 GET /api/topics/{tid}/chats
    - 删除 → DELETE /api/topics/{tid}/chats/{cid}
    - 更新（追加消息 / 重命名） → PATCH /api/topics/{tid}/chats/{cid}

行业实践：
    - Notion / Obsidian 的笔记 = 单个 doc 节点 + 富文本
    - ChatGPT 的对话持久化 = Conversation 节点 + Message 子节点
    - 我们折中：用 ChatRecord 单节点 + JSON messages（实现简单，查询快）
"""
from __future__ import annotations

import json
import time

from ..db import get_driver, _sanitize


def gen_chat_id() -> str:
    """生成 ChatRecord.id（c_<ts>_<rand>）。"""
    return 'c_' + str(int(time.time())) + '_' + hex(int(time.time() * 1000) & 0xfffff)[2:]


def create_chat(topic_id: str, ws_id: str, title: str, messages: list, entities: list) -> dict:
    """新建对话（前端"新建对话"按钮触发）。
    返回完整 ChatRecord（含生成的 id）。
    """
    cid = gen_chat_id()
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            MATCH (t:TopicMeta {id: $tid})
            CREATE (c:ChatRecord {
              id: $cid, topicId: $tid, wsId: $w, title: $title,
              messages: $msg, entities: $ent,
              createdAt: datetime(), updatedAt: datetime(),
              messageCount: $mc
            })
            MERGE (t)-[:HAS_CHAT]->(c)
            RETURN c.id AS id, c.topicId AS topicId, c.wsId AS wsId, c.title AS title,
                   c.messages AS messages, c.entities AS entities,
                   c.createdAt AS createdAt, c.updatedAt AS updatedAt,
                   c.messageCount AS messageCount
            """,
            tid=topic_id, cid=cid, w=ws_id, title=title,
            msg=json.dumps(messages or [], ensure_ascii=False),
            ent=json.dumps(entities or [], ensure_ascii=False),
            mc=len(messages or []),
        ).single()
        return _sanitize(rec.data())


def get_chat(topic_id: str, chat_id: str) -> dict | None:
    """查单个对话（含 messages + entities）。"""
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            MATCH (t:TopicMeta {id: $tid})-[:HAS_CHAT]->(c:ChatRecord {id: $cid})
            RETURN c.id AS id, c.topicId AS topicId, c.wsId AS wsId, c.title AS title,
                   c.messages AS messages, c.entities AS entities,
                   c.createdAt AS createdAt, c.updatedAt AS updatedAt,
                   c.messageCount AS messageCount
            """,
            tid=topic_id, cid=chat_id,
        ).single()
        if not rec:
            return None
        d = _sanitize(rec.data())
        # 反序列化 JSON
        try:
            d['messages'] = json.loads(d.get('messages') or '[]')
        except (json.JSONDecodeError, TypeError):
            d['messages'] = []
        try:
            d['entities'] = json.loads(d.get('entities') or '[]')
        except (json.JSONDecodeError, TypeError):
            d['entities'] = []
        return d


def list_chats(topic_id: str, ws_id: str | None = None, limit: int = 200) -> list[dict]:
    """列专题下的所有对话（按更新时间倒序）。
    可选 ws_id 过滤（前端左侧栏按 ws 隔离）。
    不返回 messages 详情（只返回 meta + messageCount），列表更轻。
    """
    driver = get_driver()
    where = "MATCH (t:TopicMeta {id: $tid})-[:HAS_CHAT]->(c:ChatRecord)"
    params = {'tid': topic_id, 'lim': limit}
    if ws_id:
        where += " WHERE c.wsId = $w"
        params['w'] = ws_id
    where += " RETURN c.id AS id, c.topicId AS topicId, c.wsId AS wsId, c.title AS title, c.messageCount AS messageCount, c.createdAt AS createdAt, c.updatedAt AS updatedAt ORDER BY c.updatedAt DESC LIMIT $lim"
    with driver.session() as session:
        recs = session.run(where, **params)
        return [_sanitize(r.data()) for r in recs]


def update_chat(topic_id: str, chat_id: str, *, title: str | None = None,
                messages: list | None = None, entities: list | None = None) -> dict | None:
    """更新对话（PATCH 语义：只更新非空字段）。"""
    driver = get_driver()
    sets = ['c.updatedAt = datetime()']
    params = {'tid': topic_id, 'cid': chat_id}
    if title is not None:
        sets.append('c.title = $title')
        params['title'] = title
    if messages is not None:
        sets.append('c.messages = $msg')
        sets.append('c.messageCount = $mc')
        params['msg'] = json.dumps(messages, ensure_ascii=False)
        params['mc'] = len(messages)
    if entities is not None:
        sets.append('c.entities = $ent')
        params['ent'] = json.dumps(entities, ensure_ascii=False)
    cypher = f"""
        MATCH (t:TopicMeta {{id: $tid}})-[:HAS_CHAT]->(c:ChatRecord {{id: $cid}})
        SET {', '.join(sets)}
        RETURN c.id AS id, c.topicId AS topicId, c.wsId AS wsId, c.title AS title,
               c.messageCount AS messageCount, c.updatedAt AS updatedAt
    """
    with driver.session() as session:
        rec = session.run(cypher, **params).single()
        if not rec:
            return None
        return _sanitize(rec.data())


def delete_chat(topic_id: str, chat_id: str) -> bool:
    """删除单个对话（DETACH 会一并删 HAS_CHAT 关系）。"""
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            MATCH (c:ChatRecord {id: $cid, topicId: $tid})
            DETACH DELETE c
            RETURN count(c) AS n
            """,
            tid=topic_id, cid=chat_id,
        ).single()
        return bool(rec and rec.get('n', 0) > 0)


def delete_all_chats(topic_id: str) -> int:
    """专题删除时清理所有对话（保留给将来 purge_topic 用）。"""
    driver = get_driver()
    with driver.session() as session:
        rec = session.run(
            """
            MATCH (:TopicMeta {id: $tid})-[:HAS_CHAT]->(c:ChatRecord)
            DETACH DELETE c
            RETURN count(c) AS n
            """,
            tid=topic_id,
        ).single()
        return int(rec.get('n', 0) if rec else 0)