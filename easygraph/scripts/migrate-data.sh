#!/usr/bin/env bash
# ============================================================================
# migrate-data.sh —— 从源端导出的备份文件恢复 V5 全套数据到目标端
# ============================================================================
# 用法（在目标端服务器上执行）：
#   bash scripts/migrate-data.sh <备份目录>
#   例：bash scripts/migrate-data.sh /opt/easygraph-v5/migrate
#
# 备份目录里应该有这些文件（由 scripts/export-data.ps1 在源端导出）：
#   mysql_easygraph.sql   MySQL 业务库（mysqldump 全量）
#   pg_lightrag.sql       PostgreSQL 的 LightRAG 库（pg_dump 单库）
#   qdrant_bk.tar.gz      Qdrant 向量库（storage 目录打包）
#   s3_bk.tar.gz          MinIO 原始文件（data 目录打包）
#   prompts.tar.gz        抽取提示词（entity_type/*.yml）
#   neo4j/nodes.csv       Neo4j 节点（由 export_neo4j_csv.py 生成）
#   neo4j/rels.csv        Neo4j 关系
#   neo4j/import_nodes.cypher / import_rels.cypher
#
# 【顺序很关键，不能乱】
#   1. MySQL    —— 先停 backend（否则它会写库），导入后重启
#   2. Neo4j    —— 先停 lightrag（否则它会写图），导入后重启
#   3. Qdrant   —— 必须停容器才能替换 storage 目录（在线恢复会损坏索引）
#   4. Postgres —— 同上；用 psql 逻辑恢复
#   5. S3       —— 停 MinIO 后覆盖 data 目录
#   6. prompts  —— 停三个读写方后覆盖提示词卷
#   最后统一重启并校验。
# ============================================================================
set -u

M="${1:-/opt/easygraph-v5/migrate}"
COMPOSE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROJECT="easygraph-v5"
C="docker compose -p $PROJECT -f $COMPOSE_DIR/docker-compose.yml -f $COMPOSE_DIR/docker-compose.cloud.yml"

GREEN='\033[0;32m'; YELLOW='\033[1;33m'; RED='\033[0;31m'; NC='\033[0m'
log()  { echo -e "${GREEN}[$(date +%H:%M:%S)]${NC} $*"; }
warn() { echo -e "${YELLOW}[$(date +%H:%M:%S)] WARN${NC} $*"; }
fail() { echo -e "${RED}[$(date +%H:%M:%S)] FAIL${NC} $*"; }

[ -d "$M" ] || { fail "备份目录不存在: $M"; exit 1; }

# ============================================================================
# 1. MySQL 业务库
# ============================================================================
log "1/6 MySQL 业务库"
$C stop backend >/dev/null 2>&1
# 目标库是 Flyway 建出来的空壳（含 flyway_schema_history），
# 直接 DROP 重建再导入，比逐表 DELETE 干净。
docker exec easygraph-mysql mysql -ueasygraph -pLightRAG2026mysql \
  -e "DROP DATABASE IF EXISTS easygraph; CREATE DATABASE easygraph CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;" 2>&1 | grep -v Warning
docker exec -i easygraph-mysql mysql -ueasygraph -pLightRAG2026mysql easygraph \
  < "$M/mysql_easygraph.sql" 2>&1 | grep -vi warning | head -5
echo -n "  校验 topic/sub_topic/topic_file: "
docker exec easygraph-mysql mysql -ueasygraph -pLightRAG2026mysql easygraph -N -B -e \
  "SELECT (SELECT COUNT(*) FROM topic), (SELECT COUNT(*) FROM sub_topic), (SELECT COUNT(*) FROM topic_file);" 2>&1 | grep -v Warning
$C up -d backend >/dev/null 2>&1
log "  MySQL 完成"

# ============================================================================
# 2. Neo4j 图数据
# ============================================================================
log "2/6 Neo4j 图数据"
if [ -f "$M/neo4j/nodes.csv" ]; then
  bash "$COMPOSE_DIR/scripts/import_neo4j_csv.sh" "$M/neo4j" "${NEO4J_PASSWORD:-LightRAG2026neo4j}"
else
  warn "  跳过（没有 $M/neo4j/nodes.csv）"
fi

# ============================================================================
# 3. Qdrant 向量库
# ============================================================================
log "3/6 Qdrant 向量库"
if [ -f "$M/qdrant_bk.tar.gz" ]; then
  $C stop qdrant >/dev/null 2>&1
  # 停容器后覆盖 storage 目录 —— 在线替换会损坏索引
  docker run --rm -v easygraph-v5_easygraph_qdrant_data:/dst -v "$M":/src alpine sh -c \
    "rm -rf /dst/* && tar xzf /src/qdrant_bk.tar.gz -C /dst && ls /dst" 2>&1 | tail -5
  $C up -d qdrant >/dev/null 2>&1
  log "  Qdrant 完成"
else
  warn "  跳过（没有 $M/qdrant_bk.tar.gz）"
fi

# ============================================================================
# 4. Elasticsearch 关键词索引
# ============================================================================
# 为什么单独一步：ES 索引是独立的一份数据，不在任何 SQL/图库里。
#   漏掉它，关键词检索会静默失效（图谱能看，但搜不到文档）。
#   索引的 mapping 必须与源端一致，否则 text 变 keyword 会让中文分词失效。
log "4/7 Elasticsearch 关键词索引"
if [ -f "$M/es/docs.ndjson" ]; then
  python3 "$COMPOSE_DIR/scripts/import_es_index.py" \
    "http://127.0.0.1:19200" "lightrag-doc-files" "$M/es" 2>&1 | sed 's/^/  /'
else
  warn "  跳过（没有 $M/es/docs.ndjson）"
fi

# ============================================================================
# 5. PostgreSQL KV
# ============================================================================
log "5/7 PostgreSQL KV"
if [ -f "$M/pg_lightrag.sql" ]; then
  $C stop postgres lightrag >/dev/null 2>&1
  # 容器停了不能 exec，先 start 让它初始化数据目录，再拷文件进去
  docker start easygraph-postgres >/dev/null 2>&1
  for i in $(seq 1 30); do
    docker exec easygraph-postgres pg_isready -U lightrag 2>/dev/null | grep -q "accepting connections" && break
    sleep 3
  done
  docker cp "$M/pg_lightrag.sql" easygraph-postgres:/tmp/pg_lightrag.sql
  # 清空目标 schema 再恢复
  docker exec easygraph-postgres psql -U lightrag -d lightrag \
    -c "DROP SCHEMA public CASCADE; CREATE SCHEMA public;" 2>&1 | tail -1
  docker exec easygraph-postgres psql -U lightrag -d lightrag -v ON_ERROR_STOP=0 \
    -f /tmp/pg_lightrag.sql 2>&1 | grep -iE "^ERROR|FATAL" | head -5
  echo -n "  表数量(期望8): "
  docker exec easygraph-postgres psql -U lightrag -d lightrag -t -c \
    "SELECT count(*) FROM information_schema.tables WHERE table_schema='public';" 2>&1 | tr -d ' \r\n'
  echo ""
  $C up -d postgres lightrag >/dev/null 2>&1
  log "  PostgreSQL 完成"
else
  warn "  跳过（没有 $M/pg_lightrag.sql）"
fi

# ============================================================================
# 5. MinIO 原始文件
# ============================================================================
log "6/7 MinIO 原始文件"
if [ -f "$M/s3_bk.tar.gz" ]; then
  $C stop s3 >/dev/null 2>&1
  docker run --rm -v easygraph-v5_easygraph_s3_data:/dst -v "$M":/src alpine sh -c \
    "rm -rf /dst/* && tar xzf /src/s3_bk.tar.gz -C /dst && ls /dst" 2>&1 | tail -3
  $C up -d s3 >/dev/null 2>&1
  log "  MinIO 完成"
else
  warn "  跳过（没有 $M/s3_bk.tar.gz）"
fi

# ============================================================================
# 6. 抽取提示词
# ============================================================================
log "7/7 抽取提示词"
if [ -f "$M/prompts.tar.gz" ]; then
  # backend 写、lightrag 与 llm-service 读，三方都要停
  $C stop backend lightrag llm-service >/dev/null 2>&1
  docker run --rm -v easygraph-v5_easygraph_prompts:/dst -v "$M":/src alpine sh -c \
    "tar xzf /src/prompts.tar.gz -C /dst && find /dst -type f | wc -l" 2>&1 | tail -2
  $C up -d backend lightrag llm-service >/dev/null 2>&1
  log "  提示词完成"
else
  warn "  跳过（没有 $M/prompts.tar.gz）"
fi

# ============================================================================
# 7. 校验
# ============================================================================
echo
log "等待服务就绪"
for i in $(seq 1 24); do
  CODE=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 http://127.0.0.1:12800/api/topics 2>/dev/null)
  echo -ne "\r  [$((i*6))s] /api/topics -> $CODE"
  [ "$CODE" = "200" ] && break
  sleep 6
done
echo

echo
log "数据迁移完成，汇总："
echo "--- MySQL ---"
docker exec easygraph-mysql mysql -ueasygraph -pLightRAG2026mysql easygraph -e \
  "SELECT (SELECT COUNT(*) FROM topic) AS topic, (SELECT COUNT(*) FROM sub_topic) AS sub_topic,
          (SELECT COUNT(*) FROM topic_file) AS doc, (SELECT COUNT(*) FROM conversation) AS conv,
          (SELECT COUNT(*) FROM message) AS msg;" 2>&1 | grep -v Warning
echo "--- Neo4j ---"
CYPHER="docker exec easygraph-neo4j cypher-shell -u neo4j -p ${NEO4J_PASSWORD:-LightRAG2026neo4j} --format plain"
$CYPHER "MATCH (n:all_topics) WITH count(n) AS c MATCH ()-[r:DIRECTED]->() RETURN c, count(r);" 2>&1 | tail -1
echo "--- PostgreSQL ---"
docker exec easygraph-postgres psql -U lightrag -d lightrag -t -c \
  "SELECT 'ent=' || (SELECT count(*) FROM lightrag_entity_chunks)
        || ' rel=' || (SELECT count(*) FROM lightrag_relation_chunks);" 2>&1 | tr -d ' \r\n'
echo ""
echo "--- MinIO 文件数 ---"
docker exec easygraph-s3 sh -c "find /data -type f | wc -l" 2>&1
echo "--- Elasticsearch 索引 ---"
curl -s --max-time 8 "http://127.0.0.1:19200/_cat/indices?h=index,docs.count" 2>&1
