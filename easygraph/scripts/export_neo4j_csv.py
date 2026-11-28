#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
export_neo4j_csv.py —— 从 Neo4j 导出可安全迁移的 CSV（节点 + 关系）。

为什么需要这个脚本（踩过的坑）：
    LightRAG 抽取出的实体名里含 LaTeX 公式，例如
        "$\\nabla \\cdot \\mathbf{F} = \\rho \\frac{\\partial B}{\\partial t}$"
    这类字符串里带有**真实的换行符与制表符**。
    用 cypher-shell 直接输出 CSV 时，多行字段会破坏引号配对，
    目标端 LOAD CSV 解析后字段整体错位 ——
    表现是「节点数基本对，但关系一条都建不出来」。

    本脚本走 Neo4j HTTP API 拿 JSON，再用 Python 的 csv 模块写文件：
      - csv 模块自带正确的引号转义
      - 写之前把字段内的 \\r \\n \\t 统一换成空格，保证每条记录物理单行
      - utf-8 无 BOM + LF 换行（Neo4j 的 LOAD CSV 对 BOM 敏感，
        带 BOM 时首列列名会变成 "\\ufeffentity_id"，row.entity_id 恒为 null）

用法：
    python export_neo4j_csv.py <neo4j_http_uri> <user> <password> <输出目录>

示例：
    python export_neo4j_csv.py http://127.0.0.1:17476 neo4j <密码> ./migrate/neo4j
"""
from __future__ import annotations

import base64
import csv
import json
import sys
import urllib.request
from pathlib import Path

# 字段里的控制字符要清掉：换行 / 回车 / 制表符
# 注意：str.translate 的键必须是单字符，所以 \r\n 由 \r 和 \n 各自命中
CTRL_MAP = str.maketrans({
    "\r": " ",
    "\n": " ",
    "\t": " ",
})

# 节点列：与 LightRAG 写入 Neo4j 的属性一一对应
#
# labels 列是【子图归属的事实】：LightRAG 自己只写 all_topics，
# topic_/sub_ 这两类标签是壳（EasyGraph）按"文档属于哪个主题/子图"追加的。
# 同一个实体常被多份文档提到 → 节点上会带多个 sub_ 标签。
#
# 为什么必须把 labels 一起搬过去（踩过的坑）：
#   曾经想在目标端用 "source_id 里包含哪个 doc_id" 反查该打哪些标签，
#   但同一份文档（同一个 doc_id）可能被上传到【不同的子图】——
#   壳的 topic_file 表里就有这样的行（同名文件多行）。
#   而 LightRAG 用 doc_id 作主键，二次抽取会把节点重建，
#   于是节点最终只带最后一次抽取时的那个子图标签。
#   反查规则永远还原不出"这个节点同时属于 3 个子图"的事实。
#   直接搬运 labels 列才能 1:1 复刻源端的子图结构。
NODE_CYPHER = (
    "MATCH (n) RETURN "
    "n.entity_id AS entity_id, "
    "n.entity_type AS entity_type, "
    "n.description AS description, "
    "n.file_path AS file_path, "
    "n.source_id AS source_id, "
    "n.created_at AS created_at, "
    "n.truncate AS truncate, "
    "[l IN labels(n) WHERE l <> 'all_topics'] AS labels"
)
NODE_HEADERS = ["entity_id", "entity_type", "description",
                "file_path", "source_id", "created_at", "truncate", "labels"]

# 关系列：端点用 entity_id 表示（LightRAG 的关系端点就是按 entity_id 关联的）
REL_CYPHER = (
    "MATCH (a)-[r:DIRECTED]->(b) RETURN "
    "a.entity_id AS src, "
    "b.entity_id AS dst, "
    "r.description AS description, "
    "r.keywords AS keywords, "
    "r.weight AS weight, "
    "r.file_path AS file_path, "
    "r.source_id AS source_id, "
    "r.created_at AS created_at, "
    "r.truncate AS truncate"
)
REL_HEADERS = ["src", "dst", "description", "keywords", "weight",
               "file_path", "source_id", "created_at", "truncate"]


def query(uri: str, user: str, password: str, cypher: str,
          columns: list[str]) -> list[dict]:
    """通过 HTTP API 执行一条只读查询，返回行列表（每行是 dict）。

    Neo4j HTTP API 在 resultDataContents=["row"] 模式下，
    每条 data 是 {"row": [v1, v2, ...]}，即按 SELECT 顺序的数组，
    不是 key-value。这里按 columns 顺序还原成 dict。
    """
    payload = {
        "statements": [{
            "statement": cypher,
            "resultDataContents": ["row"],
        }]
    }
    req = urllib.request.Request(
        f"{uri}/db/neo4j/tx/commit",
        data=json.dumps(payload).encode("utf-8"),
        headers={
            "Content-Type": "application/json",
            "Authorization": "Basic " + base64.b64encode(
                f"{user}:{password}".encode("utf-8")).decode("ascii"),
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=300) as resp:
        body = json.loads(resp.read().decode("utf-8"))

    if body.get("errors"):
        raise RuntimeError(f"Neo4j 返回错误: {body['errors']}")

    rows = []
    for result in body.get("results", []):
        for item in result.get("data", []):
            values = item.get("row", [])
            # 兼容两种形态：数组 或 已是 dict
            if isinstance(values, dict):
                rows.append(values)
            else:
                rows.append({c: v for c, v in zip(columns, values)})
    return rows


def clean(value) -> str:
    """把任意值转成单行字符串：None -> ''，其余去掉控制字符。

    列表（labels 列）用 '|' 连接成单串 —— Neo4j 的 label 名里不含 '|'，
    用它做分隔符不会有歧义。
    """
    if value is None:
        return ""
    if isinstance(value, (list, tuple)):
        value = "|".join(str(v) for v in value)
    if not isinstance(value, str):
        value = str(value)
    return value.translate(CTRL_MAP)


def write_csv(path: Path, headers: list[str], rows: list[dict]) -> None:
    """写 CSV：utf-8 无 BOM、LF 换行、QUOTE_ALL（字段一律加引号，最稳）。"""
    with path.open("w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(
            f, fieldnames=headers, quoting=csv.QUOTE_ALL, lineterminator="\n")
        writer.writeheader()
        for row in rows:
            writer.writerow({h: clean(row.get(h)) for h in headers})


def main() -> int:
    if len(sys.argv) < 5:
        print("用法: python export_neo4j_csv.py <uri> <user> <pass> <out_dir>")
        return 1

    uri, user, password, out_dir = sys.argv[1:5]
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)

    # ---- 节点 ----
    node_rows = query(uri, user, password, NODE_CYPHER, NODE_HEADERS)
    write_csv(out / "nodes.csv", NODE_HEADERS, node_rows)
    print(f"  nodes.csv: {len(node_rows)} 行")

    # ---- 关系 ----
    rel_rows = query(uri, user, password, REL_CYPHER, REL_HEADERS)
    write_csv(out / "rels.csv", REL_HEADERS, rel_rows)
    print(f"  rels.csv: {len(rel_rows)} 行")

    # ---- 自检 1：端点是否都能在节点集里找到 ----
    # 有悬空端点时，目标端 MATCH 会少建边，必须提前发现
    node_ids = {clean(r.get("entity_id")) for r in node_rows}
    dangling_src = sum(1 for r in rel_rows if clean(r.get("src")) not in node_ids)
    dangling_dst = sum(1 for r in rel_rows if clean(r.get("dst")) not in node_ids)
    print(f"  悬空起点: {dangling_src}  悬空终点: {dangling_dst}")
    if dangling_src or dangling_dst:
        print("  !! 存在悬空端点，关系导入会丢边")
        return 2

    # ---- 自检 2：清洗后是否还有控制字符 ----
    # 注意：要检查【清洗后】的值。
    # 原始值里必然有 \r\n\t（LaTeX 公式里的换行），clean() 已经把它们换成空格；
    # 若在这里查原始值，永远会报同样的数量，等于没有校验。
    bad = 0
    for r in node_rows + rel_rows:
        for v in r.values():
            if any(c in clean(v) for c in "\r\n\t"):
                bad += 1
                break
    print(f"  仍含控制字符的记录: {bad}")
    if bad:
        print("  !! CSV 里还有控制字符，目标端 LOAD CSV 会解析错位")
        return 3

    # ---- 自检 3：标签是否带上 ----
    # labels 列是子图归属的事实，缺了它目标端就还原不出子图结构。
    labeled = sum(1 for r in node_rows if clean(r.get("labels")))
    label_kinds = set()
    for r in node_rows:
        for l in clean(r.get("labels")).split("|"):
            l = l.strip()
            if l:
                label_kinds.add(l)
    print(f"  带标签的节点: {labeled} / {len(node_rows)}  标签种类: {len(label_kinds)}")
    if not labeled:
        print("  !! 节点上没有 topic_/sub_ 标签，目标端会没有子图")
        return 4

    print("  导出完成，可以拷到目标端用 LOAD CSV 导入")
    return 0


if __name__ == "__main__":
    sys.exit(main())
