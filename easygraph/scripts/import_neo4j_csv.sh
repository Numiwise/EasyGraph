#!/usr/bin/env bash
# ============================================================================
# import_neo4j_csv.sh —— 在目标端把 CSV 导入 Neo4j（含 topic/sub 标签恢复）
# ============================================================================
# 用法：
#   bash scripts/import_neo4j_csv.sh <csv目录> <Neo4j密码>
#
# 例：
#   bash scripts/import_neo4j_csv.sh /opt/easygraph-v5/migrate/neo4j <密码>
#
# 前提：
#   - CSV 由 export_neo4j_csv.py 生成（已清洗控制字符、无 BOM）
#   - CSV 已放到 Neo4j 容器的 import 目录（/var/lib/neo4j/import）
#   - nodes.csv 带 labels 列（源端节点上真实的 topic_/sub_ 标签）
#
# 【标签恢复是必须的，而且只能"照搬"不能"反推"】
#   LightRAG 写入实体节点时带三类标签：
#     all_topics          —— LightRAG 自己的 workspace 主标签（MERGE 时就打）
#     topic_<topicId>    —— 主题级隔离（图谱页按主题过滤）
#     sub_<subTopicId>   —— 子主题级隔离
#   后两类是壳（EasyGraph）按"文档属于哪个主题/子图"追加的。
#
#   为什么不能从业务库反推：
#     1) 同一份文档（同一个 doc_id）可以被上传到【不同的子图】——
#        topic_file 表里就有这种行（同名文件多行，如 electromagnetism.md
#        同时属于"电磁学"和"大学物理"两个子图）。
#     2) LightRAG 以 doc_id 为主键，同一文档二次抽取会【重建节点】，
#        节点最终只带最后一次抽取时打的那个 sub_ 标签。
#     3) 于是源端节点的标签集 = 各轮抽取"最后一次覆盖"的结果，
#        任何基于 doc_id 的反推规则都还原不出来。
#   实测：反推出来的子图实体数与源端在 4 个子图上对不上（差 30~127 个节点）。
#
#   结论：标签是【事实】，只能照搬。
#   所以 export_neo4j_csv.py 在导出节点时多带一列 labels，
#   本脚本直接把这一列原样 SET 回目标端 —— 1:1 复刻源端结构。
# ============================================================================
set -u

CSV_DIR="${1:-/opt/easygraph-v5/migrate/neo4j}"
NEO_PASSWORD="${2:-LightRAG2026neo4j}"
CONTAINER="easygraph-neo4j"
MYSQL_CONTAINER="easygraph-mysql"
MYSQL_USER="easygraph"
MYSQL_PASS="LightRAG2026mysql"
MYSQL_DB="easygraph"

CYPHER="docker exec $CONTAINER cypher-shell -u neo4j -p $NEO_PASSWORD --format plain"

GREEN='\033[0;32m'; YELLOW='\033[1;33m'; RED='\033[0;31m'; NC='\033[0m'
log()  { echo -e "${GREEN}[$(date +%H:%M:%S)]${NC} $*"; }
warn() { echo -e "${YELLOW}[$(date +%H:%M:%S)] WARN${NC} $*"; }
fail() { echo -e "${RED}[$(date +%H:%M:%S)] FAIL${NC} $*"; }

# ============================================================================
# 1. 停 LightRAG（它会写图，导入期间必须停）
# ============================================================================
log "停 LightRAG（避免导入期间写图）"
cd "$(dirname "$0")/.." 2>/dev/null || cd /opt/easygraph-v5/repo/easygraph
docker compose -p easygraph-v5 -f docker-compose.yml -f docker-compose.cloud.yml \
  stop lightrag 2>&1 | tail -1

# ============================================================================
# 2. 拷贝 CSV 与 Cypher 到容器 import 目录
# ============================================================================
log "拷贝 CSV 到 Neo4j import 目录"
for F in nodes.csv rels.csv; do
  if [ ! -f "$CSV_DIR/$F" ]; then
    fail "缺少 $CSV_DIR/$F"
    exit 1
  fi
  docker cp "$CSV_DIR/$F" "$CONTAINER:/var/lib/neo4j/import/$F" 2>&1
done

# Neo4j 5.x 的 LOAD CSV 只允许读 import 目录下的文件
docker exec "$CONTAINER" mkdir -p /var/lib/neo4j/import 2>&1

# 导入用的 Cypher 脚本也要进容器：
# 它们与 CSV 同目录（scripts/neo4j/），但 cypher-shell -f 读的是容器内路径，
# 所以必须显式复制 —— 漏了这一步会报 "No such file or directory"，
# 而且因为 cypher-shell 找不到文件时不报错退出，脚本会静默导入 0 个节点。
SCRIPT_DIR="$(dirname "$0")/neo4j"
for F in import_nodes.cypher import_rels.cypher; do
  if [ ! -f "$SCRIPT_DIR/$F" ]; then
    fail "缺少 $SCRIPT_DIR/$F"
    exit 1
  fi
  docker cp "$SCRIPT_DIR/$F" "$CONTAINER:/var/lib/neo4j/import/$F" 2>&1
done

# ============================================================================
# 3. 清空图（导入前先归零，保证可重跑）
# ============================================================================
log "清空现有图数据"
$CYPHER "MATCH (n) DETACH DELETE n;" 2>&1 | head -3
echo -n "  清空后节点数: "
$CYPHER "MATCH (n) RETURN count(n);" 2>&1 | tail -1

# ============================================================================
# 4. 导入节点
# ============================================================================
log "导入节点"
docker exec "$CONTAINER" cypher-shell -u neo4j -p "$NEO_PASSWORD" --format plain \
  -f /var/lib/neo4j/import/import_nodes.cypher 2>&1 | head -8
NODE_CNT=$($CYPHER "MATCH (n:all_topics) RETURN count(n);" 2>&1 | tail -1)
echo "  节点数: $NODE_CNT"

# ============================================================================
# 5. 导入关系
# ============================================================================
log "导入关系"
docker exec "$CONTAINER" cypher-shell -u neo4j -p "$NEO_PASSWORD" --format plain \
  -f /var/lib/neo4j/import/import_rels.cypher 2>&1 | head -8
REL_CNT=$($CYPHER "MATCH ()-[r:DIRECTED]->() RETURN count(r);" 2>&1 | tail -1)
echo "  关系数: $REL_CNT"

# ============================================================================
# 6. 恢复 topic_ / sub_ 标签
# ============================================================================
# 标签直接取自 nodes.csv 的 labels 列 —— 那是源端节点上真实存在的标签事实。
#
# 【为什么不能反推】
#   曾经的思路是"从业务库 topic_file 反查 doc_id -> topic_id/sub_topic_id，
#   再用 source_id CONTAINS/STARTS WITH doc_id 定位节点打标签"。这条路走不通：
#     1) 同一份文档（同一个 doc_id）可以被上传到【不同的子图】——
#        topic_file 表里就有这种行（同名文件多行，如 electromagnetism.md
#        同时属于"电磁学"和"大学物理"两个子图）。
#     2) LightRAG 以 doc_id 为主键，同一文档二次抽取会【重建节点】，
#        节点最终只带最后一次抽取时打的那个 sub_ 标签。
#     3) 于是源端节点的标签集 = 所有历史抽取轮次的"最后一次覆盖"结果，
#        任何基于 doc_id 的反推规则都还原不出来。
#   实测：反推出来的子图实体数与源端在 4 个子图上对不上（差 30~127 个节点）。
#
#   结论：标签是【事实】，只能照搬，不能推算。
#
# 实现：Neo4j 的 SET n:<label> 要求 label 名是字面量，不能在运行时动态拼接
#   （除非装 APOC）。所以这里先扫出 CSV 里出现过的全部标签名，
#   为每个标签生成一条 Cypher：
#     MATCH (n:all_topics) WHERE '标签名' IN split(coalesce(n._labels,''), '|')
#     SET n:`标签名`
#   再执行。CSV 里的 labels 列已用 '|' 连接，一一对应。
log "恢复标签（直接搬 nodes.csv 的 labels 列）"

# 一次性做完两件事：
#   1) 生成 node_labels.csv（entity_id + labels 两列，供 LOAD CSV 读）
#   2) 生成 labels.cypher（每个标签一条 SET 语句）
# 脚本最后一行输出标签种类数。
#
# 为什么按标签逐条生成语句：
#   Neo4j 的 SET n:<label> 要求 label 名是字面量，不能运行时拼接
#   （除非装 APOC 插件）。标签种类是几十个量级，逐条生成完全够用。
#
# 为什么用 entity_id 精确匹配而不是 source_id：
#   source_id 里含 '<SEP>' 与中文，字符串比较容易被引号/编码坑到；
#   entity_id 是干净的主键，MERGE 时用的就是它。
LABEL_CNT=$(python3 - "$CSV_DIR/nodes.csv" "$CSV_DIR/node_labels.csv" /tmp/labels.cypher <<'PYEOF'
import csv, sys

src, labels_csv, cypher_out = sys.argv[1:4]

# 1) 读源 CSV，收集标签集合 + 写两列 CSV
labels = set()
rows = []
with open(src, encoding="utf-8", newline="") as f:
    for row in csv.DictReader(f):
        v = (row.get("labels") or "").strip()
        if not v:
            continue
        rows.append((row["entity_id"], v))
        for l in v.split("|"):
            l = l.strip()
            if l:
                labels.add(l)

with open(labels_csv, "w", encoding="utf-8", newline="") as f:
    w = csv.writer(f, quoting=csv.QUOTE_ALL, lineterminator="\n")
    w.writerow(["entity_id", "labels"])
    for eid, v in rows:
        w.writerow([eid, v])

# 2) 每个标签一条 Cypher
with open(cypher_out, "w", encoding="utf-8") as f:
    for l in sorted(labels):
        f.write("LOAD CSV WITH HEADERS FROM 'file:///node_labels.csv' AS row\n")
        f.write("MATCH (n:all_topics {entity_id: row.entity_id})\n")
        f.write("WHERE '%s' IN split(coalesce(row.labels, ''), '|')\n" % l)
        f.write("SET n:`%s`;\n" % l)

print(len(labels))
PYEOF
)
echo "  标签种类数: $LABEL_CNT"

if [ "$LABEL_CNT" -gt 0 ]; then
  # LOAD CSV 只能读容器 import 目录里的文件
  docker cp "$CSV_DIR/node_labels.csv" "$CONTAINER:/var/lib/neo4j/import/node_labels.csv" 2>&1
  docker cp /tmp/labels.cypher "$CONTAINER:/var/lib/neo4j/import/labels.cypher"
  docker exec "$CONTAINER" cypher-shell -u neo4j -p "$NEO_PASSWORD" --format plain \
    -f /var/lib/neo4j/import/labels.cypher 2>&1 | head -8
fi

# ============================================================================
# 7. 校验
# ============================================================================
echo
log "校验"
echo -n "  节点(带 topic_ 标签): "
$CYPHER "MATCH (n:all_topics) WHERE any(l IN labels(n) WHERE l STARTS WITH 'topic_') RETURN count(n);" 2>&1 | tail -1
echo -n "  节点(带 sub_ 标签):   "
$CYPHER "MATCH (n:all_topics) WHERE any(l IN labels(n) WHERE l STARTS WITH 'sub_') RETURN count(n);" 2>&1 | tail -1
echo -n "  topic 标签种类:        "
$CYPHER "MATCH (n:all_topics) UNWIND labels(n) AS l WITH l WHERE l STARTS WITH 'topic_' RETURN count(DISTINCT l);" 2>&1 | tail -1
echo -n "  sub 标签种类:          "
$CYPHER "MATCH (n:all_topics) UNWIND labels(n) AS l WITH l WHERE l STARTS WITH 'sub_' RETURN count(DISTINCT l);" 2>&1 | tail -1
# 标签个数分布：与源端比对的关键指纹（多标签节点必须一致）
echo "  标签个数分布:"
$CYPHER "MATCH (n:all_topics) RETURN size(labels(n)) AS c, count(n) AS cnt ORDER BY c;" 2>&1 | tail -n +2 | sed 's/^/    /'

# ============================================================================
# 8. 恢复 LightRAG
# ============================================================================
log "恢复 LightRAG"
docker compose -p easygraph-v5 -f docker-compose.yml -f docker-compose.cloud.yml \
  up -d lightrag 2>&1 | tail -1

echo
log "图数据导入完成（节点 $NODE_CNT / 关系 $REL_CNT）"

# ============================================================================
# 9. 硬校验：导入结果必须非空
# ============================================================================
# cypher-shell 找不到脚本文件时不报错退出，会静默导入 0 个节点；
# 后面 "恢复 LightRAG" 照常跑，看起来一切正常，实际图是空的。
# 所以这里必须显式检查，失败就以非 0 退出码结束。
if [ "$NODE_CNT" -lt 1 ] || [ "$REL_CNT" -lt 1 ]; then
  fail "导入结果为空（节点 $NODE_CNT / 关系 $REL_CNT）—— 图谱不可用，请检查 import 目录与 CSV"
  exit 5
fi
log "导入结果校验通过"
