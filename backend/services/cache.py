#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
cache.py —— v3.0 进程内内存缓存（按专题+维度隔离）
==================================================================
背景（用户需求 #7）：
    GraphView / QueryView 每次切换 ws 都查 Neo4j 拿全图 → 几百毫秒延迟。
    图数据变更频率很低（教师上传文件后才会变）。
    用进程级 LRU 缓存（key=wsId → nodes/edges/types）就能省 90% 查询时间。

设计要点：
    - 进程级（per-process）缓存：每容器一份；不引入 Redis（用户需求 #5：不另起库）
    - key = wsId；value = { nodes, edges, types, ts }
    - LRU + TTL 双重保护：
        · TTL 默认 60s（避免内存无限增长 + 缓解"过期不一致"问题）
        · LRU maxsize=32（专题多但同时活跃 ≤10 个，每个 ≤3 个 ws）
    - 主动失效：
        · 当教师"追加文件" / "完成构建" / "剪裁" 时，调用 invalidate(wsId)
        · 让"数据真改了"立即能看到
    - 缓存不存元数据，只存已经从 Neo4j 拿到的"扁平数据"（nodes/edges/types）
        GraphView 直接拿来渲染，无需再问后端。

行业实践：
    - Redis 是单点的"跨实例"共享缓存；本项目每个专题独立 LightRAG 容器，
      单实例内 LRU 已经够用（同时在线用户少、教师场景）
    - 替代 Redis：每个 Python 进程自带 functools.lru_cache
    - 我们加了一层手动 TTL + invalidate，因为 lru_cache 本身不支持 TTL
"""
from __future__ import annotations

import time
from collections import OrderedDict
from threading import Lock
from typing import Any


class _TTLCache:
    """极简的 LRU + TTL 缓存（线程安全）。

    用 OrderedDict 实现 LRU：
      - 读到的 key 移到末尾（最近访问）
      - 写时若超 size：淘汰头部（最久未访问）
    """

    def __init__(self, maxsize: int = 32, ttl_seconds: float = 60.0):
        self.maxsize = maxsize
        self.ttl = ttl_seconds
        self._data: OrderedDict[str, tuple[float, Any]] = OrderedDict()
        self._lock = Lock()

    def get(self, key: str) -> Any | None:
        with self._lock:
            if key not in self._data:
                return None
            ts, val = self._data[key]
            if (time.time() - ts) > self.ttl:
                del self._data[key]
                return None
            # 命中：移到末尾（最近访问）
            self._data.move_to_end(key)
            return val

    def set(self, key: str, val: Any) -> None:
        with self._lock:
            if key in self._data:
                self._data.move_to_end(key)
            self._data[key] = (time.time(), val)
            # 超 size：淘汰头部
            while len(self._data) > self.maxsize:
                self._data.popitem(last=False)

    def invalidate(self, key: str) -> None:
        with self._lock:
            self._data.pop(key, None)

    def invalidate_all(self) -> None:
        with self._lock:
            self._data.clear()

    def stats(self) -> dict:
        with self._lock:
            return {
                'size': len(self._data),
                'maxsize': self.maxsize,
                'ttl': self.ttl,
            }


# ============================================================
# 三个常用缓存（GraphView / QueryView 各一份）
# ============================================================

# 图谱节点/关系缓存：key=wsId → {nodes, edges, ts}
graph_cache = _TTLCache(maxsize=32, ttl_seconds=60.0)

# 实体类型缓存：key=wsId → [type1, type2, ...]
types_cache = _TTLCache(maxsize=32, ttl_seconds=120.0)

# 单节点属性缓存：key=(wsId, name) → props
node_cache = _TTLCache(maxsize=128, ttl_seconds=300.0)


# ============================================================
# 失效接口（被业务代码调用）
# ============================================================
def invalidate_ws(ws_id: str) -> None:
    """某个 ws 的数据变更了（教师追加文件、剪裁、build 完成）→ 清掉三个缓存的对应条目。"""
    graph_cache.invalidate(ws_id)
    types_cache.invalidate(ws_id)
    # node_cache 是 (wsId, name) 复合 key，清掉所有以 wsId 开头的
    # 简单做法：遍历 node_cache 找到匹配的全部 pop
    # 这里偷懒：清整个 node_cache（最多 128 个条目）
    node_cache.invalidate_all()


def invalidate_topic(topic_id: str, ws_ids: list[str]) -> None:
    """专题级的失效：build 完成、删除专题时调用。"""
    for ws in ws_ids:
        invalidate_ws(ws)


def invalidate_all() -> None:
    """全部失效（紧急调试 / admin 调用）。"""
    graph_cache.invalidate_all()
    types_cache.invalidate_all()
    node_cache.invalidate_all()


# ============================================================
# 缓存装饰器（让 queries.py 一行接入）
# ============================================================
def cached_graph(ws_id: str) -> dict | None:
    return graph_cache.get(ws_id)


def store_graph(ws_id: str, payload: dict) -> None:
    graph_cache.set(ws_id, payload)


def cached_types(ws_id: str) -> list | None:
    return types_cache.get(ws_id)


def store_types(ws_id: str, payload: list) -> None:
    types_cache.set(ws_id, payload)


def cached_node(ws_id: str, name: str) -> dict | None:
    return node_cache.get(f'{ws_id}|{name}')


def store_node(ws_id: str, name: str, payload: dict) -> None:
    node_cache.set(f'{ws_id}|{name}', payload)