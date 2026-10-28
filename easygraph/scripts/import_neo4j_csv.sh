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
#   - MySQL 业务库里已有 topic_file 表（标签映射要从那里取）
#
# 【标签恢复是必须的】
#   LightRAG 写入实体节点时带两类标签：
#     topic_<topicId>    —— 主题级隔离（图谱页按主题过滤）
#     sub_<subTopicId>  —— 子主题级隔离
#   标签名里带的是 ID，不是名字，无法从 CSV 直接还原。
#   所以要从业务库 topic_file 表反查：
#     doc_id       → 实体节点的 source_id 前缀（source_id = doc_id + '-chunk-NNN'）
#     topic_id     → topic_<id>
#     sub_topic_id → sub_<id>
#   业务库的 doc_id 字段本身已经带 'doc-' 前缀，拼接时不要再加一次。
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
log "恢复标签（从业务库反查 doc_id -> topic_id/sub_topic_id）"

# 映射查询：doc_id 已经带 'doc-' 前缀
docker exec "$MYSQL_CONTAINER" mysql -u"$MYSQL_USER" -p"$MYSQL_PASS" "$MYSQL_DB" -N -B \
  -e "SELECT DISTINCT tf.doc_id, tf.topic_id, IFNULL(tf.sub_topic_id,'') FROM topic_file tf WHERE tf.doc_id IS NOT NULL AND tf.doc_id <> '';" \
  2>&1 | grep -v Warning > /tmp/docmap.tsv

MAP_CNT=$(wc -l < /tmp/docmap.tsv)
echo "  映射条数: $MAP_CNT"

if [ "$MAP_CNT" -gt 0 ]; then
  # 生成 Cypher：每条文档一条语句
  # 用 while read 逐行处理，避免 shell 对 $ 与引号的层层转义
  : > /tmp/label_cypher.cypher
  while IFS=$'\t' read -r DOC TID SID; do
    [ -z "$DOC" ] && continue
    LBL="topic_$TID"
    [ -n "$SID" ] && LBL="$LBL:sub_$SID"
    echo "MATCH (n:all_topics) WHERE n.source_id STARTS WITH '${DOC}-chunk-' SET n:$LBL;" \
      >> /tmp/label_cypher.cypher
  done < /tmp/docmap.tsv

  docker cp /tmp/label_cypher.cypher "$CONTAINER:/var/lib/neo4j/import/labels.cypher"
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

# ============================================================================
# 8. 恢复 LightRAG
# ============================================================================
log "恢复 LightRAG"
docker compose -p easygraph-v5 -f docker-compose.yml -f docker-compose.cloud.yml \
  up -d lightrag 2>&1 | tail -1

echo
log "图数据导入完成（节点 $NODE_CNT / 关系 $REL_CNT）"
