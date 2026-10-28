#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
export_es_index.py —— 导出 Elasticsearch 索引的 mapping 与全部文档。

为什么需要单独导出 ES：
    EasyGraph 的关键词检索走 Elasticsearch（索引 lightrag-doc-files）。
    这个索引不在 MySQL / Neo4j / Qdrant / PostgreSQL 任何一库里，
    是独立的一份数据。搬环境时漏掉它，关键词检索会静默失效
    （表现为「图谱能看，但搜不到文档」）。

导出两个东西：
    mapping.json  —— 索引的字段定义（text/keyword/date 各字段类型）
    docs.ndjson   —— 全部文档，每行一个 JSON（_bulk 导入格式）

用法：
    python export_es_index.py <es_uri> <索引名> <输出目录>

示例：
    python export_es_index.py http://127.0.0.1:19200 lightrag-doc-files ./migrate/es
"""
from __future__ import annotations

import json
import sys
import urllib.request
from pathlib import Path


def es_get(uri: str, path: str) -> dict:
    """对 ES 发一个 GET 请求，返回解析后的 JSON。"""
    req = urllib.request.Request(f"{uri}/{path}", method="GET")
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read().decode("utf-8"))


def es_post(uri: str, path: str, body: dict) -> dict:
    """对 ES 发一个 POST 请求，返回解析后的 JSON。"""
    req = urllib.request.Request(
        f"{uri}/{path}",
        data=json.dumps(body).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=120) as resp:
        return json.loads(resp.read().decode("utf-8"))


def export_mapping(uri: str, index: str, out: Path) -> dict:
    """导出索引 mapping。返回 properties 段（导入端建索引时要用）。"""
    data = es_get(uri, f"{index}/_mapping")
    # 响应形如 {"<index>": {"mappings": {...}}}
    props = {}
    for value in data.values():
        props = value.get("mappings", {}).get("properties", {})
    (out / "mapping.json").write_text(
        json.dumps(props, ensure_ascii=False, indent=2), encoding="utf-8")
    return props


def export_docs(uri: str, index: str, out: Path, page_size: int = 500) -> int:
    """分页拉全部文档，写成 _bulk 可直接吃的 NDJSON。

    每行格式：{"index": {"_index": "<index>", "_id": "<id>"}}\\n{"<字段>": ...}
    —— 第一行是操作头，第二行是文档体，这是 ES bulk API 的标准格式。
    """
    docs_path = out / "docs.ndjson"
    total = 0
    ids: list[str] = []

    with docs_path.open("w", encoding="utf-8", newline="") as f:
        # 用 scroll API 翻页：先 search 拿第一批 + scroll_id，再 scroll 后续
        resp = es_post(uri, f"{index}/_search?scroll=2m", {
            "size": page_size,
            "query": {"match_all": {}},
            "sort": ["_doc"],
        })
        scroll_id = resp.get("_scroll_id")
        hits = resp.get("hits", {}).get("hits", [])

        while hits:
            for h in hits:
                meta = {"index": {"_index": index, "_id": h["_id"]}}
                f.write(json.dumps(meta, ensure_ascii=False) + "\n")
                f.write(json.dumps(h.get("_source", {}), ensure_ascii=False) + "\n")
                ids.append(h["_id"])
                total += 1

            if not scroll_id:
                break
            # scroll 拉下一页
            resp = es_post(uri, "_search/scroll", {
                "scroll": "2m",
                "scroll_id": scroll_id,
            })
            scroll_id = resp.get("_scroll_id")
            hits = resp.get("hits", {}).get("hits", [])

        # 清理 scroll 上下文
        if scroll_id:
            try:
                es_post(uri, "_search/scroll", {"scroll_id": [scroll_id]})
            except Exception:
                pass

    # 单独存一份 id 清单，方便导入后核对条数
    (out / "ids.json").write_text(
        json.dumps(ids, ensure_ascii=False, indent=2), encoding="utf-8")
    return total


def main() -> int:
    if len(sys.argv) < 4:
        print("用法: python export_es_index.py <es_uri> <index> <out_dir>")
        return 1

    uri, index, out_dir = sys.argv[1:4]
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)

    print(f"=== 导出 ES 索引 {index} ===")

    props = export_mapping(uri, index, out)
    fields = list(props.keys())
    print(f"  mapping.json: {len(fields)} 个字段 -> {fields}")

    total = export_docs(uri, index, out)
    print(f"  docs.ndjson: {total} 个文档")

    if total == 0:
        print("  !! 索引是空的，导出无意义")
        return 2

    size = (out / "docs.ndjson").stat().st_size
    print(f"  备份包大小: {size/1024/1024:.2f} MB")
    return 0


if __name__ == "__main__":
    sys.exit(main())
