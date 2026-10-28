// ============================================================================
// import_nodes.cypher —— 导入实体节点（幂等，可重复执行）
// ============================================================================
// 用法：把本文件与 nodes.csv 一起放到 Neo4j 容器的 import 目录，然后
//   docker exec easygraph-neo4j cypher-shell -u neo4j -p <密码> \
//     -f /var/lib/neo4j/import/import_nodes.cypher
//
// 为什么用 MERGE 而不是 CREATE：
//   MERGE 以 entity_id 为键，重复执行不会产生重影节点，
//   出错重跑也安全。LightRAG 里 entity_id 就是实体的唯一标识。
//
// 前提：nodes.csv 由 scripts/export_neo4j_csv.py 生成。
//   该脚本已把字段内的换行/制表符清洗掉并保证无 BOM，
//   否则 LOAD CSV 会解析错位（表现为 row.entity_id 恒为 null）。
// ============================================================================
LOAD CSV WITH HEADERS FROM 'file:///nodes.csv' AS row
MERGE (n:all_topics {entity_id: row.entity_id})
SET n.entity_type = row.entity_type,
    n.description  = row.description,
    n.file_path    = row.file_path,
    n.source_id    = row.source_id,
    n.created_at   = toInteger(row.created_at),
    n.truncate     = row.truncate;
