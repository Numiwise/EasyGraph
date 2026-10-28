// ============================================================================
// import_rels.cypher —— 导入实体关系（幂等，可重复执行）
// ============================================================================
// 用法：把本文件与 rels.csv 一起放到 Neo4j 容器的 import 目录，然后
//   docker exec easygraph-neo4j cypher-shell -u neo4j -p <密码> \
//     -f /var/lib/neo4j/import/import_rels.cypher
//
// 关系类型说明：LightRAG 写入时统一用 DIRECTED，属性有 7 个：
//   description / keywords / weight / file_path / source_id / created_at / truncate
//
// 为什么用 MERGE 建边：
//   与节点同理，重复执行不会产生重复边。
//
// 注意端点定位方式：
//   用 WHERE a.entity_id = row.src AND b.entity_id = row.dst 精确匹配。
//   不要写成 MATCH (a),(b) 的笛卡尔积形式 —— 节点多时会产生大量中间结果，
//   慢且容易触发内存问题。
// ============================================================================
LOAD CSV WITH HEADERS FROM 'file:///rels.csv' AS row
MATCH (a:all_topics), (b:all_topics)
WHERE a.entity_id = row.src AND b.entity_id = row.dst
MERGE (a)-[r:DIRECTED]->(b)
SET r.description = row.description,
    r.keywords    = row.keywords,
    r.weight      = toFloat(row.weight),
    r.file_path   = row.file_path,
    r.source_id   = row.source_id,
    r.created_at  = toInteger(row.created_at),
    r.truncate    = row.truncate;
