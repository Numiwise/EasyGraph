package com.lightrag.v4.controller;

/*
 * ============================================================================
 * StatsController —— 主题统计接口（首页卡片数字）
 * ============================================================================
 *
 * 数字来源（单 LightRAG 方案）：
 *   - 实体数 = Neo4jClient.countByLabel(workspaceLabel)
 *   - 关系数 = Cypher COUNT
 *   - 文档数 = PostgresKvClient.countDocsByWorkspace(workspaceLabel)
 *
 *   注意：V4 单 LightRAG 方案下，workspace = topicId（即所有 sub_topic
 *   共用一个 workspace，按文档 source_chunk_id 区分；本 EasyGraph demo 简化，
 *   每主题的实体/关系总数 = sub_topic 表上对应的 Neo4j label 统计）。
 *
 *   用户上传新文件后，会出现"Neo4j 里有新节点但 lightrag_doc_status 还没 status=processed"
 *   的状态；这是正常的 — 等 LightRAG 跑完抽取就会自动对齐。
 *
 * 性能：
 *   - 每个 sub_topic 都要 count + count(relations) → 进 Neo4j 2 次查询
 *   - 缓存：第一次查询的结果写 Redis（TTL 10 分钟）
 *   - 文件入库完成后通过 GraphCacheService.invalidateTopic(topicId) 让数字自愈
 *
 * ============================================================================
 */

import com.fasterxml.jackson.core.type.TypeReference;
import com.lightrag.v4.cache.GraphCacheService;
import com.lightrag.v4.client.Neo4jClient;
import com.lightrag.v4.client.PostgresKvClient;
import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.TopicFile;
import com.lightrag.v4.client.LightRagPgClient;
import com.lightrag.v4.repository.mapper.SubTopicMapper;
import com.lightrag.v4.repository.mapper.TopicFileMapper;
import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.repository.mapper.TopicMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/topics")
public class StatsController {

    private final SubTopicMapper subTopicMapper;
    private final Neo4jClient neo4jClient;
    private final PostgresKvClient postgresKvClient;
    private final GraphCacheService cache;
    private final TopicFileMapper topicFileMapper;
    private final TopicMapper topicMapper;
    // LightRAG PG 客户端：洞察页"块"列表要展示块原文（不能只有 id）
    private final LightRagPgClient lightragPg;

    public StatsController(SubTopicMapper subTopicMapper,
                           Neo4jClient neo4jClient,
                           PostgresKvClient postgresKvClient,
                           GraphCacheService cache,
                           TopicFileMapper topicFileMapper,
                           TopicMapper topicMapper,
                           LightRagPgClient lightragPg) {
        this.subTopicMapper = subTopicMapper;
        this.neo4jClient = neo4jClient;
        this.postgresKvClient = postgresKvClient;
        this.cache = cache;
        this.topicFileMapper = topicFileMapper;
        this.topicMapper = topicMapper;
        this.lightragPg = lightragPg;
    }

    /**
     * GET /api/topics/{id}/stats —— 主题统计（V4 单 LightRAG 方案）
     *
     * 返回每个 sub_topic 的实体数/关系数/文档数 + 总计。
     * 整个 map 走 Redis 缓存：key = "v4:graph:stats:{id}"。
     */
    @GetMapping("/{id}/stats")
    public Map<String, Object> stats(@PathVariable String id) {
        return cache.getOrLoad("stats", id,
                () -> computeStats(id),
                new TypeReference<Map<String, Object>>() {});
    }

    /** 实际算 stats（缓存未命中时跑）。 */
    private Map<String, Object> computeStats(String id) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("topicId", id);

        List<SubTopic> subs = subTopicMapper.selectByTopicId(id);
        if (subs == null) subs = List.of();

        long totalEntities = 0, totalRelations = 0, totalDocs = 0;
        List<Map<String, Object>> subStats = new ArrayList<>();
        // 取该主题下"按 sub_topic_id 分组"的文档数（topic_file 表）
        Map<String, Long> docsBySubTopic = topicFileCountBySubTopic(id);
        for (SubTopic st : subs) {
            String label = st.getNeo4jLabel();
            if (label == null || label.isEmpty()) continue;

            long entities = neo4jClient.countByLabel(label);
            if (entities < 0) entities = 0;
            long rels = countRelationsByLabel(label);
            // 文档数：优先用 topic_file 按 sub_topic_id 统计（EasyGraph 后端权威映射）；
            // 老 V2 数据（V2.3 直接 clone 到 Neo4j 的）在 lightrag_doc_status 里 → 兜底
            // 注意：countDocsByWorkspace 失败时返 -1，要夹成 0，不能污染总数
            long docs = docsBySubTopic.getOrDefault(st.getId(), 0L);
            if (docs == 0) {
                long fb = postgresKvClient.countDocsByWorkspace(label, true);
                docs = fb > 0 ? fb : 0;
            }

            totalEntities += entities;
            totalRelations += rels;
            totalDocs += docs;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", st.getId());
            row.put("name", st.getName());
            // 子主题描述（用户要求"总览里面的子主题应该跟主题页一致，有描述"）
            row.put("description", st.getDescription() == null ? "" : st.getDescription());
            row.put("neo4jLabel", label);
            row.put("entities", entities);
            row.put("relations", rels);
            row.put("docs", docs);
            subStats.add(row);
        }
        out.put("totalEntities", totalEntities);
        out.put("totalRelations", totalRelations);
        // 未归到任何子图的文档数（sub_topic_id IS NULL）：也属于主题总图范围。
        // totalDocs = 各子图文档之和 + 未归类文档（首页卡片"文档"总数要与文档管理页一致）
        long rootDocs = docsBySubTopic.getOrDefault("__root__", 0L);
        out.put("totalDocs", totalDocs + rootDocs);
        out.put("rootDocs", rootDocs);
        out.put("subTopics", subStats);
        return out;
    }

    /**
     * topicFileCountBySubTopic —— 拉主题下"按 sub_topic_id 分组"的已抽取文档数。
     *
     * 返回 Map<sub_topic_id 或 "__root__", docCount>：
     *   - key 是 sub_topic.id；NULL 子主题（topic_file.sub_topic_id IS NULL）归到 "__root__"
     *   - 用于首页 / 主题详情 / 统计接口展示"每个子图对应多少文档"
     *
     * 数据源：topic_file.status='extracted'（EasyGraph 后端的"已抽取"标准）。
     */
    private Map<String, Long> topicFileCountBySubTopic(String topicId) {
        Map<String, Long> out = new java.util.HashMap<>();
        // 用 listWithFilters 取每页（最多 1000 行，覆盖一个主题的全部文档）
        java.util.List<com.lightrag.v4.domain.TopicFile> all = topicFileMapper.listWithFilters(topicId, null, "extracted", 1000, 0);
        for (var tf : all) {
            String key = tf.getSubTopicId() == null ? "__root__" : tf.getSubTopicId();
            out.merge(key, 1L, Long::sum);
        }
        return out;
    }

    /** 关系数查询。 */
    private long countRelationsByLabel(String label) {
        try (org.neo4j.driver.Session s = neo4jClient.driverSession()) {
            return s.run(
                "MATCH (n:`" + label + "`)-[r]-() RETURN count(r) AS c"
            ).single().get("c").asLong();
        } catch (Exception e) {
            return 0;
        }
    }

    /* ============================================================
     * GET /api/topics/{id}/insights —— 主题洞察页（"实体/关系/文档/块"四视图）
     * ------------------------------------------------------------
     * 用户要求："实体、关系、文档这几个统计应该能点击，进入一个详情页……
     *           应该能看到这个主题的实体列表、关系列表、文档列表、chunk 列表等，
     *           然后允许切换主题来看。"
     *
     * 设计：
     *   - 范围（scope）由 subTopicId 决定：
     *       subTopicId 为空 → 主题总图（并集：遍历该主题所有子图，Java 层按 name 去重）
     *       subTopicId 非空 → 单个子图
     *   - 实体/关系/块来自 Neo4j（只读克隆图，不复制数据）
     *   - 文档来自 topic_file（按 sub_topic_id 过滤）
     *   - 每个列表都有上限（limit，默认 300），保证首屏不卡
     *
     * 响应：
     * {
     *   ok, topic:{id,title,description}, subTopics:[{id,name,neo4jLabel}],
     *   scope:{subTopicId, subTopicLabel, subTopicName, isUnion},
     *   stats:{entities, relations, docs, chunks},
     *   entities:[{name,type,description}],
     *   relations:[{source,rel,relDesc,relKeywords,target}],
     *   docs:[{id,filename,status,chunksCount,updatedAt,subTopicId}],
     *   chunks:["doc-xxx-chunk-000", …]
     * }
     * ============================================================ */
    @GetMapping("/{id}/insights")
    public Map<String, Object> insights(@PathVariable String id,
                                        @RequestParam(required = false) String subTopicId,
                                        @RequestParam(defaultValue = "300") int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        int realLimit = Math.min(Math.max(limit, 20), 1000);

        // 1) 主题 + 子图列表
        Topic topic = topicMapper.selectById(id);
        List<SubTopic> subs = subTopicMapper.selectByTopicId(id);
        if (subs == null) subs = List.of();
        out.put("ok", true);
        out.put("topic", topic != null ? topic : Map.of());

        List<Map<String, Object>> subRows = new ArrayList<>();
        for (SubTopic st : subs) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", st.getId());
            r.put("name", st.getName());
            r.put("neo4jLabel", st.getNeo4jLabel());
            subRows.add(r);
        }
        out.put("subTopics", subRows);

        // 2) 确定 scope：要查哪（几）个 label
        List<String> labels = new ArrayList<>();
        Map<String, Object> scope = new LinkedHashMap<>();
        String subName = "";
        if (subTopicId != null && !subTopicId.isBlank()) {
            for (SubTopic st : subs) {
                if (subTopicId.equals(st.getId())) {
                    if (st.getNeo4jLabel() != null && !st.getNeo4jLabel().isBlank()) {
                        labels.add(st.getNeo4jLabel());
                    }
                    subName = st.getName();
                    break;
                }
            }
            scope.put("subTopicId", subTopicId);
            scope.put("subTopicLabel", labels.isEmpty() ? "" : labels.get(0));
            scope.put("subTopicName", subName);
            scope.put("isUnion", false);
        }
        if (labels.isEmpty()) {
            // 主题总图（并集）：把该主题所有子图 label 都纳进来，Java 层去重
            for (SubTopic st : subs) {
                if (st.getNeo4jLabel() != null && !st.getNeo4jLabel().isBlank()) {
                    labels.add(st.getNeo4jLabel());
                }
            }
            scope.put("subTopicId", "");
            scope.put("subTopicLabel", "g00_master_all");
            scope.put("subTopicName", "总图（并集）");
            scope.put("isUnion", true);
        }
        out.put("scope", scope);

        // 3) 实体 / 关系 / 块（多 label 时 Java 层按 key 去重合并）
        java.util.Set<String> entKeys = new java.util.LinkedHashSet<>();
        List<Map> entities = new ArrayList<>();
        java.util.Set<String> relKeys = new java.util.LinkedHashSet<>();
        List<Map> relations = new ArrayList<>();
        java.util.TreeSet<String> chunkIds = new java.util.TreeSet<>();
        for (String label : labels) {
            for (Map e : neo4jClient.entitiesByLabel(label, realLimit)) {
                // 去重键 = name（不同子图可能都有"杨贵妃"）
                if (entKeys.add(String.valueOf(e.get("name")))) entities.add(e);
            }
            for (Map r : neo4jClient.relationsByLabel(label, realLimit)) {
                String k = r.get("source") + "|" + r.get("target") + "|" + r.get("rel");
                if (relKeys.add(k)) relations.add(r);
            }
            chunkIds.addAll(neo4jClient.chunkIdsByLabel(label, realLimit));
        }
        out.put("entities", entities);
        out.put("relations", relations);
        // 块列表：不能只有 id（用户反馈"块只出现代号，没出现内容"）。
        // 从 LightRAG PG 批量取原文 → 输出 [{chunkId, content, preview}]。
        // preview = 去换行后前 120 字（列表紧凑展示），content = 完整文本（块详情弹窗用）。
        List<Map<String, Object>> chunkItems = new ArrayList<>();
        if (!chunkIds.isEmpty()) {
            java.util.Map<String, String> textMap = new java.util.HashMap<>();
            for (Map<String, String> c : lightragPg.getChunkTexts(new ArrayList<>(chunkIds))) {
                textMap.put(c.get("chunkId"), c.get("content"));
            }
            for (String cid : chunkIds) {
                Map<String, Object> it = new LinkedHashMap<>();
                it.put("chunkId", cid);
                String text = textMap.getOrDefault(cid, "");
                it.put("content", text);
                String preview = text.replaceAll("\\s+", " ").trim();
                if (preview.length() > 120) preview = preview.substring(0, 120) + "…";
                it.put("preview", preview);
                chunkItems.add(it);
            }
        }
        out.put("chunkItems", chunkItems);
        out.put("chunks", new ArrayList<>(chunkIds));   // 兼容旧字段（只要 id 的调用方）

        // 4) 文档（topic_file；scope 是单子图时按 sub_topic_id 过滤）
        String subFilter = scope.get("isUnion").equals(Boolean.TRUE) ? null : subTopicId;
        List<TopicFile> docs = topicFileMapper.listWithFilters(id, subFilter, null, realLimit, 0);
        // 4.1) 每篇文档的实体/关系计数：每个 label 一次聚合查询后合并（用户要求"文档行要有实体/关系数"）
        //   关键：chunks_count=0 的文档 Neo4j 里一定没有节点 → entity/relationCount 应该返 null（"未抽取"），
        //   而不是返 0（"抽取了 0 个"）。
        java.util.Map<String, long[]> docCounts = new java.util.HashMap<>();
        for (String lab : labels) {
            for (var en : neo4jClient.docEntityRelCountsByLabel(lab).entrySet()) {
                long[] cur = docCounts.computeIfAbsent(en.getKey(), k -> new long[]{0, 0});
                cur[0] += en.getValue()[0];
                cur[1] += en.getValue()[1];
            }
        }
        List<Map<String, Object>> docRows = new ArrayList<>();
        // 子主题名/图谱标识缓存（同一次请求多行可能同子主题）
        java.util.Map<String, SubTopic> subCache = new java.util.HashMap<>();
        String topicTitle = topic != null ? topic.getTitle() : "";
        for (TopicFile tf : docs) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("id", tf.getId());
            d.put("filename", tf.getFilename());
            d.put("status", tf.getStatus());
            d.put("chunksCount", tf.getChunksCount());
            d.put("updatedAt", tf.getUpdatedAt());
            d.put("subTopicId", tf.getSubTopicId() == null ? "" : tf.getSubTopicId());
            // 主题 / 子主题显示名 + 子主题图谱标识（前端"主题/子主题"按钮可跳转）
            d.put("topicId", id);
            d.put("topicTitle", topicTitle);
            String stId = tf.getSubTopicId();
            if (stId != null && !stId.isBlank()) {
                SubTopic st = subCache.computeIfAbsent(stId, k -> subTopicMapper.selectById(k));
                d.put("subTopicName", st != null && st.getName() != null ? st.getName() : "");
                d.put("subTopicLabel", st != null && st.getNeo4jLabel() != null ? st.getNeo4jLabel() : "");
            } else {
                d.put("subTopicName", "");
                d.put("subTopicLabel", "");
            }
            // 实体 / 关系 数：
            //   - chunks_count > 0：从 docCounts 取
            //   - chunks_count = 0：Neo4j 必无节点 → 返 null（前端显示"未抽取"）
            if (tf.getChunksCount() == null || tf.getChunksCount() == 0) {
                d.put("entityCount", null);
                d.put("relationCount", null);
            } else {
                long[] cnt = docCounts.getOrDefault("doc-" + tf.getShareKey(), new long[]{0, 0});
                d.put("entityCount", cnt[0]);
                d.put("relationCount", cnt[1]);
            }
            docRows.add(d);
        }
        out.put("docs", docRows);

        // 5) 统计（列表 size 就是当前范围内的数量；文档用真实 count）
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("entities", entities.size());
        stats.put("relations", relations.size());
        stats.put("chunks", chunkIds.size());
        stats.put("docs", topicFileMapper.countWithFilters(id, subFilter, null));
        out.put("stats", stats);
        return out;
    }
}