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
//
// 【labels 列 = 子图归属，直接照搬】
//   LightRAG 只写 all_topics；topic_/sub_ 标签是壳按"文档属于哪个主题/子图"
//   追加的。一个实体常被多份文档提到，会同时带多个 sub_ 标签。
//   这些标签是【事实】而不是能推算出来的结果 —— 同一份文档可能被上传到
//   不同子图，而 LightRAG 以 doc_id 为主键，二次抽取会重建节点，
//   最终节点只带最后一次抽取的标签。反推规则还原不出来，只能照搬。
//
//   所以这里直接用 apoc 或内建 split 把 labels 列拆开逐个 SET。
//   内建做法（FOREACH + CASE）见下方 —— 不依赖 APOC 插件。
// ============================================================================
LOAD CSV WITH HEADERS FROM 'file:///nodes.csv' AS row
MERGE (n:all_topics {entity_id: row.entity_id})
SET n.entity_type = row.entity_type,
    n.description  = row.description,
    n.file_path    = row.file_path,
    n.source_id    = row.source_id,
    n.created_at   = toInteger(row.created_at),
    n.truncate     = row.truncate;

// ---------------------------------------------------------------------------
// 恢复 topic_/sub_ 标签
// ---------------------------------------------------------------------------
// labels 列是用 '|' 连接的标签名列表。拆开逐个 SET。
// FOREACH 里不能直接写 SET n:xxx（label 名必须是字面量），所以用
// CALL { } 子查询 + 动态标签名的写法：Neo4j 5 支持
//   CALL apoc.create.addLabels(n, [...])   -- 需要 APOC
// 不用 APOC 的纯 Cypher 做法：用 CASE 把已知标签名映射成
//   REMOVE/SET 的组合 —— 但标签种类随数据变化，不可行。
//
// 最终采用【由目标端脚本预生成 Cypher】的方案：
//   导入脚本（import_neo4j_csv.sh）读出 nodes.csv 里出现过的全部标签名，
//   为每个标签生成一条 "MATCH ... WHERE labels 含该标签 ... SET n:`标签`"，
//   再执行。这样既不依赖 APOC，也不用在 Cypher 里做动态 label。
//
// 这一段（只设 all_topics 主标签）保证即便后续标签脚本没跑，
// 图谱页至少不会因为缺标签而整体空掉。
