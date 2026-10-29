#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
import_es_index.py —— 把导出的 ES 索引恢复到目标端。

流程：
    1. 用导出的 mapping 建索引（字段类型必须与源端一致，
       否则 text 变 keyword 之类会让中文分词失效）
    2. 用 _bulk API 灌入全部文档
    3. refresh 索引，校验文档数

用法：
    python import_es_index.py <es_uri> <索引名> <备份目录>

示例：
    python import_es_index.py http://127.0.0.1:19200 lightrag-doc-files /opt/easygraph-v5/migrate/es
"""
from __future__ import annotations

import json
import sys
import urllib.error
import urllib.request
from pathlib import Path


def es_request(uri: str, method: str, path: str, body=None, raw: bytes | None = None):
    """对 ES 发请求。raw 非空时按原始字节发（bulk 要用 ndjson）。"""
    data = raw if raw is not None else (
        json.dumps(body).encode("utf-8") if body is not None else None)
    headers = {"Content-Type": "application/json"}
    if raw is not None:
        headers["Content-Type"] = "application/x-ndjson"
    req = urllib.request.Request(f"{uri}/{path}", data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=180) as resp:
        return json.loads(resp.read().decode("utf-8"))


def index_exists(uri: str, index: str) -> bool:
    """索引是否已存在。"""
    try:
        es_request(uri, "GET", f"{index}/_mapping")
        return True
    except urllib.error.HTTPError:
        return False


def main() -> int:
    if len(sys.argv) < 4:
        print("用法: python import_es_index.py <es_uri> <index> <备份目录>")
        return 1

    uri, index, src = sys.argv[1:4]
    src = Path(src)

    mapping_file = src / "mapping.json"
    docs_file = src / "docs.ndjson"
    if not mapping_file.exists() or not docs_file.exists():
        print(f"!! 缺少 {mapping_file} 或 {docs_file}")
        return 1

    print(f"=== 恢复 ES 索引 {index} ===")

    props = json.loads(mapping_file.read_text(encoding="utf-8"))

    # ---- 1. 建索引 ----
    if index_exists(uri, index):
        print(f"  索引已存在，先删除重建（保证 mapping 与源端一致）")
        try:
            es_request(uri, "DELETE", index)
        except Exception as e:
            print(f"  !! 删除失败: {e}")
            return 2

    body = {"settings": {"number_of_shards": 1,
                          # 单节点部署：副本永远分配不到，设为 0 让集群健康状态为 green
                          # （与 EsClient.ensureIndex 的配置保持一致）
                          "number_of_replicas": 0},
            "mappings": {"properties": props}}
    es_request(uri, "PUT", index, body=body)
    print(f"  索引已创建，字段 {len(props)} 个")

    # ---- 2. bulk 灌数据 ----
    # 分批发，每批 500 行（250 文档），避免单次请求体过大
    batch: list[bytes] = []
    total = 0
    errors = 0

    def flush():
        nonlocal total, errors
        if not batch:
            return
        payload = b"\n".join(batch) + b"\n"
        resp = es_request(uri, "POST", "_bulk", raw=payload)
        if resp.get("errors"):
            for item in resp.get("items", []):
                op = item.get("index", {})
                if op.get("error"):
                    errors += 1
                    if errors <= 3:
                        print(f"  !! 导入错误: {op['error']}")
        total += len(batch) // 2
        batch.clear()

    with docs_file.open("rb") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            batch.append(line)
            if len(batch) >= 1000:   # 500 文档
                flush()
    flush()

    print(f"  导入文档: {total} 个，错误 {errors} 个")

    # ---- 3. refresh 并校验 ----
    es_request(uri, "POST", f"{index}/_refresh")

    count = es_request(uri, "GET", f"{index}/_count")
    actual = count.get("count", 0)
    print(f"  索引内实际文档数: {actual}")

    if actual != total:
        print(f"  !! 数量不符（导入 {total} / 实际 {actual}）")
        return 3

    print("  ES 索引恢复完成")
    return 0


if __name__ == "__main__":
    sys.exit(main())
