package com.lightrag.v4.controller;

/*
 * ============================================================================
 * DocController —— "/api/docs/*" 文档管理页 API（V4 新增）
 * ============================================================================
 *
 * 一句话：把 topic_file 表变成"文档管理"页的可读视图。
 *
 * 关键端点：
 *   GET    /api/docs                    全部文件（带可选过滤：?topicId=&status=&shareKey=&limit=）
 *   GET    /api/docs/{id}               单文件详情
 *   GET    /api/docs/by_share/{key}     跨主题共享视图（找哪些主题引用了这份文件）
 *   POST   /api/docs/share              把一份文件分享到另一主题 / 子主题
 *                                          body: {fileId, newTopicId, newSubTopicId}
 *   DELETE /api/docs/{id}               软删（topic_file.deleted_at = now）
 *
 * 谁调它？
 *   - 前端 DocView.vue（文档管理页）
 *
 * 它调谁？
 *   - TopicFileMapper（基础查 / 软删）
 *   - FileStorageService.shareToSubTopic（跨主题共享）
 *
 * ============================================================================
 */

import com.lightrag.v4.client.Neo4jClient;
import com.lightrag.v4.client.LightRagClient;
import com.lightrag.v4.client.LightRagPgClient;
import com.lightrag.v4.domain.IngestTrack;
import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.domain.TopicFile;
import com.lightrag.v4.repository.mapper.IngestTrackMapper;
import com.lightrag.v4.repository.mapper.SubTopicMapper;
import com.lightrag.v4.repository.mapper.TopicFileMapper;
import com.lightrag.v4.repository.mapper.TopicMapper;
import com.lightrag.v4.search.DocSearchService;
import com.lightrag.v4.service.ingest.IngestTracker;
import com.lightrag.v4.storage.FileStorageService;
// Spring web
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DocController —— 文档管理页 API（V4 升级版）。
 *
 * 端点：
 *   GET    /api/docs                  列文档（按主题/状态/share_key 过滤）
 *   GET    /api/docs/{id}             单文档简版
 *   GET    /api/docs/{id}/info        单文档完整元数据（主题/子主题/阶段/进度/事件/共享列表）
 *   GET    /api/docs/by_share/{key}   跨主题共享视图
 *   GET    /api/docs/search           ES 多字段全文检索
 *   DELETE /api/docs/{id}             软删
 *
 * V4 升级：去掉跨主题分享端点（用户说不需要 share 按钮了；保留 by_share 查询供后端其他模块查询）。
 */
@RestController
@RequestMapping("/api/docs")
public class DocController {

    private final TopicFileMapper topicFileMapper;
    private final FileStorageService fileStorageService;
    private final TopicMapper topicMapper;
    private final IngestTracker ingestTracker;
    private final IngestTrackMapper ingestTrackMapper;
    private final DocSearchService docSearchService;
    private final LightRagClient lightragClient;
    private final String singleWorkspace;
    // Neo4j 客户端 + 子主题 mapper：文档详情页要按 docId 查该文档贡献的实体/关系/块
    private final Neo4jClient neo4j;
    private final SubTopicMapper subTopicMapper;
    // LightRAG PG 客户端：详情页"块"面板要从 lightrag_doc_chunks 表拿原文文本（Neo4j 只存 chunk id）
    private final LightRagPgClient lightragPg;

    public DocController(TopicFileMapper topicFileMapper,
                         FileStorageService fileStorageService,
                         TopicMapper topicMapper,
                         IngestTracker ingestTracker,
                         IngestTrackMapper ingestTrackMapper,
                         DocSearchService docSearchService,
                         LightRagClient lightragClient,
                         @Value("${lightrag.single-workspace:g00_master_all}") String singleWorkspace,
                         Neo4jClient neo4j,
                         SubTopicMapper subTopicMapper,
                         LightRagPgClient lightragPg) {
        this.topicFileMapper = topicFileMapper;
        this.fileStorageService = fileStorageService;
        this.topicMapper = topicMapper;
        this.ingestTracker = ingestTracker;
        this.ingestTrackMapper = ingestTrackMapper;
        this.docSearchService = docSearchService;
        this.lightragClient = lightragClient;
        this.singleWorkspace = singleWorkspace;
        this.neo4j = neo4j;
        this.subTopicMapper = subTopicMapper;
        this.lightragPg = lightragPg;
    }

    /**
     * GET /api/docs —— 列文档（带可选过滤 + 分页）。
     *
     * 过滤字段：
     * @param topicId    只列该主题（NULL = 全部）
     * @param subTopicId 只列该子主题（NULL = 全部子主题/主题总图）
     * @param status     pending / processing / extracted / failed（NULL = 全部）
     * @param shareKey   按 share_key 找跨主题引用（互斥，会跳过其它过滤）
     * @param page       页码（从 1 开始；默认 1）
     * @param pageSize   一页多少（默认 20；上限 100）
     *
     * 响应：{ok, count, total, page, pageSize, totalPages, files}
     *   - count:    本页大小
     *   - total:    全量总数（用于分页 UI）
     *   - totalPages: 向上取整的总页数
     *
     * 用户要求："一页 20 个文档，加页面跳转、下一页等，按行业常规标准，允许用户选择多少文档一页，上限 100，可选 20,30,40 等，每 10 一跳"。
     */
    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String topicId,
                                    @RequestParam(required = false) String subTopicId,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(required = false) String shareKey,
                                    @RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int pageSize) {
        Map<String, Object> resp = new LinkedHashMap<>();
        // 兜底：page ≥ 1，pageSize ∈ [10, 100]
        int realPage = Math.max(page, 1);
        int realSize = Math.min(Math.max(pageSize, 10), 100);
        int offset = (realPage - 1) * realSize;
        List<TopicFile> files;
        long total = 0;
        // shareKey 路径保持单文件列表（不分页）；其它路径用统一分页
        if (shareKey != null && !shareKey.isBlank()) {
            files = topicFileMapper.selectByShareKey(shareKey);
            total = files.size();
        } else {
            files = topicFileMapper.listWithFilters(emptyToNull(topicId), emptyToNull(subTopicId), emptyToNull(status), realSize, offset);
            total = topicFileMapper.countWithFilters(emptyToNull(topicId), emptyToNull(subTopicId), emptyToNull(status));
        }
        long totalPages = (total + realSize - 1) / realSize;
        resp.put("ok", true);
        resp.put("files", enrich(files));
        resp.put("count", files.size());
        resp.put("total", total);
        resp.put("page", realPage);
        resp.put("pageSize", realSize);
        resp.put("totalPages", totalPages);
        return resp;
    }
    private static String emptyToNull(String s) { return (s == null || s.isBlank()) ? null : s; }

    /**
     * GET /api/docs/{id} —— 单文件详情。
     */
    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        Map<String, Object> resp = new LinkedHashMap<>();
        TopicFile tf = topicFileMapper.selectById(id);
        if (tf == null) {
            resp.put("ok", false);
            resp.put("error", "file not found");
            return resp;
        }
        List<Map<String, Object>> enriched = enrich(List.of(tf));
        resp.put("ok", true);
        resp.put("file", enriched.get(0));
        return resp;
    }

    /**
     * GET /api/docs/{id}/info —— 单文档完整元数据（文档管理详情页用）。
     *
     * 字段：
     *   file              文档基本信息（enrich 输出）
     *   topic             主题信息（id + title + description）
     *   subTopic          子主题信息（NULL = 主题全部）
     *   track             抽取进度（stage / progress / note / events）
     *   references        跨主题引用：同 share_key 的所有记录
     *   lightragWorkspace 单例 LightRAG 的 workspace 名（= topicId）
     */
    @GetMapping("/{id}/info")
    public Map<String, Object> info(@PathVariable String id) {
        Map<String, Object> resp = new LinkedHashMap<>();
        TopicFile tf = topicFileMapper.selectById(id);
        if (tf == null) {
            resp.put("ok", false);
            resp.put("error", "file not found");
            return resp;
        }
        // 1) 文档基础 + enrich（带 topicTitle）
        List<Map<String, Object>> enriched = enrich(List.of(tf));
        resp.put("ok", true);
        resp.put("file", enriched.get(0));

        // 2) 主题详情
        if (tf.getTopicId() != null) {
            Topic t = topicMapper.selectById(tf.getTopicId());
            if (t != null) {
                Map<String, Object> topic = new LinkedHashMap<>();
                topic.put("id", t.getId());
                topic.put("title", t.getTitle());
                topic.put("description", t.getDescription());
                topic.put("status", t.getStatus());
                resp.put("topic", topic);
            }
        }
        // 3) 子主题：当前 TopicFile 记录的 sub_topic_id 只是个 id；查 sub_topic 表
        if (tf.getSubTopicId() != null) {
            // 简化：直接返 subTopicId 字符串，避免额外依赖 SubTopicMapper
            //   文档管理详情里展示"子主题: g0X_人物与文献"已经够用
            resp.put("subTopicId", tf.getSubTopicId());
        }
        // 4) 抽取进度：找该文件最新一条 ingest_track
        List<IngestTrack> tracks = ingestTrackMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<IngestTrack>()
                        .eq("topic_id", tf.getTopicId())
                        .eq("filename", tf.getFilename())
                        .orderByDesc("updated_at")
                        .last("LIMIT 1")
        );
        if (!tracks.isEmpty()) {
            IngestTrack tr = tracks.get(0);
            Map<String, Object> track = new LinkedHashMap<>();
            track.put("trackId", tr.getId());
            track.put("stage", tr.getStage());
            track.put("progress", tr.getProgress());
            track.put("note", tr.getNote());
            // events 反序列化
            track.put("events", parseEvents(tr.getEvents()));
            track.put("updatedAt", tr.getUpdatedAt());
            track.put("createdAt", tr.getCreatedAt());
            resp.put("track", track);
        }
        // 5) 跨主题引用（share_key 相同的记录）：让用户知道这个文件还被谁用
        if (tf.getShareKey() != null && !tf.getShareKey().isBlank()) {
            List<TopicFile> refs = topicFileMapper.selectByShareKey(tf.getShareKey());
            List<Map<String, Object>> refsOut = enrich(refs);
            // 标记"自己"
            for (Map<String, Object> r : refsOut) {
                if (id.equals(r.get("id"))) r.put("isSelf", true);
            }
            resp.put("references", refsOut);
            resp.put("shareKey", tf.getShareKey());
        }
        // 6) 子主题名 + 子主题描述（前端"概览"弹窗展示用）
        if (tf.getSubTopicId() != null && !tf.getSubTopicId().isBlank()) {
            var st = subTopicMapper.selectById(tf.getSubTopicId());
            if (st != null) {
                resp.put("subTopicName", st.getName() == null ? "" : st.getName());
                resp.put("subTopicDescription", st.getDescription() == null ? "" : st.getDescription());
            }
        }
        // 7) 实体 / 关系数（前端"概览"弹窗展示用；跟 list 用同一份算法）
        //    chunks_count=0 → 返 null（前端显示"未抽取"）
        Integer[] er = entityRelationCountOf(tf);
        resp.put("entityCount", er == null ? null : er[0]);
        resp.put("relationCount", er == null ? null : er[1]);
        return resp;
    }

    /**
     * GET /api/docs/{id}/detail —— 文档详情页数据（块 + 实体 + 关系，来自克隆图）。
     *
     * 数据链路（用户要求"点击文件跳转详情，能看到块、实体列表、关系列表"）：
     *   1) topic_file 拿 shareKey（= LightRAG docId 前 32 位）+ 归属（topic/subTopic）
     *   2) Neo4j 克隆图按 source_id CONTAINS 'doc-{shareKey}' 过滤：
     *      - 实体：该文档贡献的全部实体（name/type/description/filePath）
     *      - 关系：两端实体都来自该文档的边（source/rel/target）
     *      - 块：   从实体 source_id 拆出的 chunk id 全集（doc-xxx-chunk-000…）
     *   3) 检索范围：文档挂在子图则只查该子图；挂在主题（subTopicId 空）则遍历所有子图
     *      （并集），Java 层按 name 去重。
     *
     * 响应：{
     *   ok, file:{…}, topic, subTopicId, subTopicLabel,
     *   chunks: ["doc-xxx-chunk-000", …],
     *   entities: [{name, type, description, filePath}],
     *   relations: [{source, rel, target}]
     * }
     */
    @GetMapping("/{id}/detail")
    public Map<String, Object> detail(@PathVariable String id) {
        Map<String, Object> resp = new LinkedHashMap<>();
        TopicFile tf = topicFileMapper.selectById(id);
        if (tf == null) {
            resp.put("ok", false);
            resp.put("error", "文档不存在");
            return resp;
        }
        resp.put("ok", true);
        // 1) 基础元数据（复用 enrich：含 topicTitle/subTopicName 等展示字段）
        List<Map<String, Object>> enriched = enrich(List.of(tf));
        resp.put("file", enriched.isEmpty() ? Map.of() : enriched.get(0));
        Topic t = topicMapper.selectById(tf.getTopicId());
        resp.put("topic", t != null ? t : Map.of());
        // 顶层冗余一份 subTopicName（详情页直接用，免得到 file 字段里翻）
        String subName = "";
        if (tf.getSubTopicId() != null && !tf.getSubTopicId().isBlank()) {
            var st = subTopicMapper.selectById(tf.getSubTopicId());
            if (st != null) subName = st.getName() == null ? "" : st.getName();
        }
        resp.put("subTopicName", subName);
        resp.put("subTopicId", tf.getSubTopicId() != null ? tf.getSubTopicId() : "");

        // 1.5) 原文内容（Markdown 渲染用；用户要求"原文页签显示原文"）
        //      与 download 端点同样的取文件逻辑，转字符串返回
        try {
            String sp = tf.getStoragePath() == null ? "" : tf.getStoragePath();
            byte[] bytes = null;
            if (!sp.isBlank() && !sp.startsWith("lightrag-internal/")) {
                bytes = fileStorageService.read(sp);
            } else {
                java.io.File originalFile = locateOriginalInMountedDir(tf);
                if (originalFile != null && originalFile.exists()) {
                    bytes = java.nio.file.Files.readAllBytes(originalFile.toPath());
                }
            }
            resp.put("rawContent", bytes != null ? new String(bytes, java.nio.charset.StandardCharsets.UTF_8) : "");
        } catch (Exception e) {
            resp.put("rawContent", "");
        }

        // 2) 确定检索范围 label 列表
        List<String> labels = new java.util.ArrayList<>();
        String subLabel = "";
        if (tf.getSubTopicId() != null && !tf.getSubTopicId().isBlank()) {
            // 文档挂在子图：直接用该子图 label
            var st = subTopicMapper.selectById(tf.getSubTopicId());
            if (st != null && st.getNeo4jLabel() != null) {
                labels.add(st.getNeo4jLabel());
                subLabel = st.getNeo4jLabel();
            }
        } else {
            // 文档挂在主题（总图范围）：遍历该主题所有子图（并集），同名实体/边去重
            var subs = subTopicMapper.selectByTopicId(tf.getTopicId());
            for (var st : subs) {
                if (st.getNeo4jLabel() != null && !st.getNeo4jLabel().isBlank()) {
                    labels.add(st.getNeo4jLabel());
                }
            }
        }
        resp.put("subTopicLabel", subLabel);

        // 3) 从克隆图抽该文档的实体 / 关系 / 块（多 label 时合并去重）
        String docId = tf.getShareKey() != null ? tf.getShareKey() : "";
        List<Map> entities = new java.util.ArrayList<>();
        List<Map> relations = new java.util.ArrayList<>();
        java.util.Set<String> entNames = new java.util.LinkedHashSet<>();
        java.util.Set<String> relKeys = new java.util.LinkedHashSet<>();
        java.util.Set<String> chunkIds = new java.util.TreeSet<>();
        for (String label : labels) {
            // 实体（每 label 上限 200，多 label 合并）
            for (Map e : neo4j.entitiesByDocId(label, docId, 200)) {
                String nm = String.valueOf(e.get("name"));
                if (entNames.add(nm)) entities.add(e);
            }
            // 关系（两端都来自本文档；限 500）
            for (Map r : neo4j.relationsByDocId(label, docId, 500)) {
                String k = r.get("source") + "|" + r.get("rel") + "|" + r.get("target");
                if (relKeys.add(k)) relations.add(r);
            }
            // chunk id 全集（TreeSet 自动排序）
            chunkIds.addAll(neo4j.chunkIdsByDocId(label, docId));
        }
        resp.put("chunks", new java.util.ArrayList<>(chunkIds));

        // 3.5) 把 chunk id 列表转成"块原文文本"（用户要求"看的块只是块名称而不是块具体文本，请修正"）。
        // 数据源：LightRAG PG 表 lightrag_doc_chunks（id → content）。
        // 流程：先按 chunk id 一次性查 PG 拿文本，存成 Map<id, content>；
        //       然后按 chunk idx 顺序输出 [{chunkId, chunkIdx, content, contentPreview}]，
        //       其中 contentPreview = 前 200 字（UI 列表用），content = 完整文本（展开后看）。
        java.util.Map<String, String> chunkTexts = new java.util.LinkedHashMap<>();
        if (!chunkIds.isEmpty()) {
            for (Map<String, String> c : lightragPg.getChunkTexts(new java.util.ArrayList<>(chunkIds))) {
                chunkTexts.put(c.get("chunkId"), c.get("content"));
            }
        }
        List<Map<String, Object>> chunkItems = new java.util.ArrayList<>();
        java.util.regex.Pattern idxPat = java.util.regex.Pattern.compile("-chunk-(\\d+)$");
        for (String cid : chunkIds) {
            Map<String, Object> it = new java.util.LinkedHashMap<>();
            it.put("chunkId", cid);
            int idx = -1;
            try {
                java.util.regex.Matcher m = idxPat.matcher(cid);
                if (m.find()) idx = Integer.parseInt(m.group(1));
            } catch (Exception ignore) {}
            it.put("chunkIdx", idx);
            String text = chunkTexts.getOrDefault(cid, "");
            it.put("content", text);
            // 预览：去掉换行 + 截前 160 字（保证一屏内能看到开头）
            String preview = text == null ? "" : text.replaceAll("\\s+", " ").trim();
            if (preview.length() > 160) preview = preview.substring(0, 160) + "…";
            it.put("contentPreview", preview);
            chunkItems.add(it);
        }
        resp.put("chunkItems", chunkItems);

        resp.put("entities", entities);
        resp.put("relations", relations);
        resp.put("chunkCount", chunkIds.size());
        resp.put("entityCount", entities.size());
        resp.put("relationCount", relations.size());
        return resp;
    }

    /**
     * GET /api/docs/{id}/download —— 下载文件本体。
     *
     * 路径（V4 用户要求"放对象存储 + 允许下载"）：
     *   1) storagePath 不以 lightrag-internal/ 开头（= MinIO key） → FileStorageService.read
     *   2) storagePath 以 lightrag-internal/ 开头（= LightRAG 内部记录）→ 文件本体其实在容器内
     *      "/var/lightrag-v4/originals/{sub_topic_chinese_name}/Markdown转写/xxx.md"。
     *      用 shareKey 反查 Neo4j 拿 sub_topic_label → sub_topic.name → 拼路径，
     *      然后用 "最长公共子串" 在该子目录里找最匹配文件，读字节给用户。
     *      （原文目录是宿主机 bind 进来的只读卷，import-originals 已经验证存在）。
     */
    @GetMapping("/{id}/download")
    public ResponseEntity<?> download(@PathVariable String id) {
        TopicFile tf = topicFileMapper.selectById(id);
        if (tf == null) return ResponseEntity.notFound().build();
        String sp = tf.getStoragePath() == null ? "" : tf.getStoragePath();
        String filename = tf.getFilename() == null ? "document.md" : tf.getFilename();
        try {
            byte[] bytes = null;
            // 路径 1：MinIO object key
            if (!sp.isBlank() && !sp.startsWith("lightrag-internal/")) {
                bytes = fileStorageService.read(sp);
            } else {
                // 路径 2：从容器内 /var/lightrag-v4/originals/ 找原文
                java.io.File originalFile = locateOriginalInMountedDir(tf);
                if (originalFile != null && originalFile.exists()) {
                    bytes = java.nio.file.Files.readAllBytes(originalFile.toPath());
                    filename = originalFile.getName();
                }
            }
            if (bytes == null) {
                return ResponseEntity.status(404).body(Map.of(
                    "ok", false,
                    "error", "找不到原文（既不在对象存储也不在本地原文目录）"
                ));
            }
            String encoded = java.net.URLEncoder.encode(filename, java.nio.charset.StandardCharsets.UTF_8)
                    .replace("+", "%20");
            return ResponseEntity.ok()
                    .header("Content-Type", "application/octet-stream")
                    .header("Content-Disposition", "attachment; filename*=UTF-8''" + encoded)
                    .body(bytes);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of(
                "ok", false,
                "error", "读取失败：" + e.getMessage()
            ));
        }
    }

    /**
     * locateOriginalInMountedDir —— 在 /var/lightrag-v4/originals/ 整个目录下扫所有 .md/.txt，
     *                              找文件最匹配的本地原文（按"原文所在子目录名/文件名"与 LightRAG
     *                              文件名/子主题名/Neo4j label 三方做最长公共子串打分）。
     *
     * 背景：原文目录是中文目录名（"地点与交通"），sub_topic.name 也是中文（"地点与贡道"），
     *       两者命名略不同。所以干脆不做目录精确匹配，而是扫整个 originals 目录的所有 md，
     *       对每条文件做"和 LightRAG 文件名 + 子主题候选名"的最长公共子串打分，挑最佳。
     */
    private java.io.File locateOriginalInMountedDir(TopicFile tf) {
        java.io.File originals = new java.io.File("/var/lightrag-v4/originals");
        if (!originals.exists()) return null;
        // 收集所有候选名（LightRAG 文件名 + sub_topic.name + Neo4j label）
        java.util.List<String> candidateNames = new java.util.ArrayList<>();
        String lightragFilename = tf.getFilename() == null ? "" : tf.getFilename();
        candidateNames.add(stripExt(lightragFilename).toLowerCase());
        if (tf.getSubTopicId() != null && !tf.getSubTopicId().isBlank()) {
            var st = subTopicMapper.selectById(tf.getSubTopicId());
            if (st != null) {
                candidateNames.add(stripExt(st.getName()).toLowerCase());
                if (st.getNeo4jLabel() != null) candidateNames.add(st.getNeo4jLabel().toLowerCase());
            }
        }
        if (tf.getShareKey() != null) {
            String label = neo4j.subTopicLabelOfDocId("doc-" + tf.getShareKey());
            if (label != null) candidateNames.add(label.toLowerCase());
        }
        // 扫所有 md/txt
        java.util.List<java.io.File> all = new java.util.ArrayList<>();
        java.io.File[] subDirs = originals.listFiles();
        if (subDirs == null) return null;
        for (java.io.File sub : subDirs) {
            if (!sub.isDirectory()) continue;
            // 优先 "Markdown转写/" 子目录；否则直接子目录
            java.io.File mdDir = new java.io.File(sub, "Markdown转写");
            java.io.File scan = mdDir.exists() ? mdDir : sub;
            if (!scan.isDirectory()) continue;
            java.io.File[] files = scan.listFiles((f) -> f.isFile() && (f.getName().endsWith(".md") || f.getName().endsWith(".txt")));
            if (files != null) all.addAll(java.util.Arrays.asList(files));
        }
        if (all.isEmpty()) return null;
        // 打分
        java.io.File best = null;
        int bestScore = 0;
        for (java.io.File f : all) {
            String key = stripExt(f.getName()).toLowerCase();
            int sc = 0;
            for (String cand : candidateNames) {
                if (cand.isEmpty()) continue;
                int cur = longestCommonPrefixSuffix(key, cand);
                if (cur > sc) sc = cur;
            }
            if (sc > bestScore) { bestScore = sc; best = f; }
        }
        // 阈值 6（避免误把不相关文件当作命中）
        return bestScore >= 6 ? best : null;
    }

    /**
     * enrichPublic —— enrich 的公开版（供 ChunkController 复用）。
     * enrich 是私有辅助方法（给文档行补 topicTitle/subTopicName）；
     * 块详情页也要同样的富化，故暴露一个公开入口，避免复制代码。
     */
    public List<Map<String, Object>> enrichPublic(List<TopicFile> files) {
        return enrich(files);
    }

    /**
     * parseEvents —— 反序列化 events JSON 字符串（失败返空 list）。
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseEvents(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * GET /api/docs/search —— ES 多字段全文检索。
     *
     * 查询参数：
     *   q           关键词（NULL 时退化为按 topicId/status/shareKey 过滤的 MySQL 查询）
     *   topicId     按主题过滤
     *   status      按状态过滤
     *   shareKey    按 share_key 过滤
     *   limit       上限（默认 50）
     *
     * 响应：{ok, source, count, hits, query}
     *   source = "elasticsearch" 或 "mysql-fallback"
     */
    @GetMapping("/search")
    public Map<String, Object> search(@RequestParam(required = false) String q,
                                      @RequestParam(required = false) String topicId,
                                      @RequestParam(required = false) String status,
                                      @RequestParam(required = false) String shareKey,
                                      @RequestParam(defaultValue = "50") int limit) {
        try {
            Map<String, Object> r = docSearchService.search(q, topicId, status, shareKey, Math.max(1, Math.min(limit, 200)));
            r.put("ok", true);
            return r;
        } catch (Exception e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("ok", false);
            err.put("error", e.getMessage());
            return err;
        }
    }

    /**
     * GET /api/docs/by_share/{key} —— 跨主题共享视图。
     *
     * 用于"这份文件还被哪些主题引用"的反向查询。
     */
    @GetMapping("/by_share/{key}")
    public Map<String, Object> byShare(@PathVariable String key) {
        Map<String, Object> resp = new LinkedHashMap<>();
        List<TopicFile> files = topicFileMapper.selectByShareKey(key);
        resp.put("ok", true);
        resp.put("shareKey", key);
        resp.put("files", enrich(files));
        resp.put("count", files.size());
        return resp;
    }

    // POST /api/docs/share 端点已删除（用户不需要跨主题分享按钮）
//   by_share 视图保留（后端 / 其他模块仍可按文件编号查找跨主题引用）

    /**
     * DELETE /api/docs/{id} —— 删除文档映射。
     *
     * 用户要求的删除逻辑：
     *   - 该文档只有 1 条 topic_file 映射 → 全删（topic_file 行 + lightrag PG/Neo4j/Qdrant 数据）
     *   - 该文档有多条映射（被多个子主题/主题引用）→ 只删这一条映射（壳删除），lightrag 数据保留
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        Map<String, Object> resp = new LinkedHashMap<>();
        TopicFile tf = topicFileMapper.selectById(id);
        if (tf == null) {
            resp.put("ok", false);
            resp.put("error", "file not found");
            return ResponseEntity.status(404).body(resp);
        }
        String shareKey = tf.getShareKey();
        // 统计该 shareKey 对应的活跃映射数（排除已软删的）
        int activeCount = 0;
        if (shareKey != null && !shareKey.isBlank()) {
            activeCount = (int) topicFileMapper.selectByShareKey(shareKey).stream()
                    .filter(f -> f.getDeletedAt() == null)
                    .count();
        }
        if (activeCount <= 1) {
            // 唯一映射 → 全删：删 topic_file 行 + 尝试删 lightrag 中的文档数据
            topicFileMapper.deleteById(id);  // 硬删（不再软删）
            if (shareKey != null && !shareKey.isBlank()) {
                String docId = "doc-" + shareKey;
                boolean lightragOk = lightragClient.deleteDocument(docId);
                resp.put("lightragDeleted", lightragOk);
            }
            resp.put("mode", "full");
        } else {
            // 多条映射 → 壳删除：只删这条 topic_file 映射，lightrag 数据保留（其他子主题还在用）
            topicFileMapper.softDeleteById(id);
            resp.put("mode", "mapping");
            resp.put("remainingMappings", activeCount - 1);
        }
        resp.put("ok", true);
        resp.put("id", id);
        return ResponseEntity.ok(resp);
    }

    /**
     * POST /api/docs/fix-mapping —— 批量修正子主题映射。
     *
     * 用户要求："有些怎么子主题是全部，正常应该都有子主题，请到 lightrag 原 V2.3 核实。
     * 我希望整个映射都还原 V2.3 的正确映射。"
     *
     * 算法：
     *   1) 找出所有 sub_topic_id=null 且未删除的文档
     *   2) 对每篇文档，遍历其归属主题的所有子图 label，用 Neo4j 查询该 label 下
     *      该文档贡献的实体数
     *   3) 取实体数最多的那个子图 → 更新 topic_file.sub_topic_id
     *   4) 如果所有子图都是 0 → 保持 null（确实无法确定归属）
     */
    @PostMapping("/fix-mapping")
    public Map<String, Object> fixMapping() {
        Map<String, Object> resp = new LinkedHashMap<>();
        // 找所有 subTopicId=null、未删除的文档
        List<TopicFile> orphans = topicFileMapper.listWithFilters(null, null, null, 1000, 0)
                .stream().filter(f -> (f.getSubTopicId() == null || f.getSubTopicId().isBlank()) && f.getDeletedAt() == null)
                .collect(java.util.stream.Collectors.toList());
        int fixed = 0, skipped = 0;
        for (TopicFile tf : orphans) {
            String docId = "doc-" + tf.getShareKey();
            // 该主题下所有子图 label
            List<SubTopic> subs = subTopicMapper.selectByTopicId(tf.getTopicId());
            if (subs == null || subs.isEmpty()) { skipped++; continue; }
            // 找实体数最多的子图
            String bestLabel = null;
            int bestCount = 0;
            for (SubTopic st : subs) {
                if (st.getNeo4jLabel() == null) continue;
                try {
                    int cnt = neo4j.entitiesByDocId(st.getNeo4jLabel(), docId, 500).size();
                    if (cnt > bestCount) { bestCount = cnt; bestLabel = st.getNeo4jLabel(); }
                } catch (Exception ignored) {}
            }
            if (bestLabel != null && bestCount > 0) {
                // 找到最佳子图 → 更新 sub_topic_id
                final String matchedLabel = bestLabel;
                SubTopic matched = subs.stream().filter(s -> matchedLabel.equals(s.getNeo4jLabel())).findFirst().orElse(null);
                if (matched != null) {
                    tf.setSubTopicId(matched.getId());
                    topicFileMapper.updateById(tf);
                    fixed++;
                } else {
                    skipped++;
                }
            } else {
                skipped++;  // 所有子图都是 0 实体，确实无法确定
            }
        }
        resp.put("ok", true);
        resp.put("total", orphans.size());
        resp.put("fixed", fixed);
        resp.put("skipped", skipped);
        return resp;
    }

    // ================ 私有 ================

    /**
     * enrich —— 给每条文件记录加 topicTitle / subTopicName（前端展示不用再查）。
     */
    private List<Map<String, Object>> enrich(List<TopicFile> files) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (files == null) return out;
        // 缓存 topic 标题（一次请求里多个文件可能同主题）
        Map<String, String> titleCache = new HashMap<>();
        // 子主题名缓存（同一次请求里多行可能同子主题；key = sub_topic_id）
        Map<String, String> subTitleCache = new HashMap<>();
        // 子主题图谱标识缓存（neo4j_label，前端"子主题"按钮跳子图用）
        Map<String, String> subLabelCache = new HashMap<>();
        for (TopicFile f : files) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", f.getId());
            m.put("topicId", f.getTopicId());
            m.put("subTopicId", f.getSubTopicId());
            m.put("filename", f.getFilename());
            m.put("contentHash", f.getContentHash());
            m.put("shareKey", f.getShareKey());
            m.put("chunksCount", f.getChunksCount());
            m.put("status", f.getStatus());
            m.put("uploadedAt", f.getUploadedAt());
            m.put("updatedAt", f.getUpdatedAt());
            // 实体/关数量（用户要求："文档管理页增加抽取多少个实体、关系的统计"）
            //   用 shareKey 在 Neo4j 中 CONTAINS 源 chunk id 的实体/边做去重计数；
            //   多子图（sub_topic=NULL 即主题总图）→ 遍历所有子图 label 合并去重。
            //   chunks_count=0 → 返 null（前端显示"未抽取"）
            Integer[] er = entityRelationCountOf(f);
            m.put("entityCount", er == null ? null : er[0]);
            m.put("relationCount", er == null ? null : er[1]);
            // topicTitle
            String tid = f.getTopicId();
            String title = titleCache.get(tid);
            if (title == null && tid != null) {
                Topic t = topicMapper.selectById(tid);
                title = t == null ? null : t.getTitle();
                titleCache.put(tid, title);
            }
            m.put("topicTitle", title);
            // subTopicName（用户要求："子主题名字不对，应该像'荔枝品种'这样的有意义的表述"）
            // 前端不再从 id 猜名字，直接用 sub_topic.name
            String stId = f.getSubTopicId();
            String stName = null;
            String stLabel = null;
            if (stId != null && !stId.isBlank()) {
                stName = subTitleCache.get(stId);
                stLabel = subLabelCache.get(stId);
                if (stName == null) {
                    var st = subTopicMapper.selectById(stId);
                    stName = st == null ? null : st.getName();
                    stLabel = st == null ? null : st.getNeo4jLabel();
                    subTitleCache.put(stId, stName);
                    subLabelCache.put(stId, stLabel);
                }
            }
            m.put("subTopicName", stName == null ? "" : stName);
            // 子主题的图谱标识（前端"子主题"按钮点击 → 直接进入该子图）
            m.put("subTopicLabel", stLabel == null ? "" : stLabel);
            out.add(m);
        }
        return out;
    }

    /**
     * POST /api/docs/sync-lightrag —— 把单例 LightRAG 已抽取的文档同步回填到 topic_file。
     *
     * 背景：V2 的 83 篇荔枝文档是直接克隆进 PG/Neo4j/Qdrant 的（没走 V4 上传流程），
     * 所以 topic_file 表里只有一条通过 V4 上传的记录。文档管理页看不到其余 83 篇。
     * 本端点把 LightRAG /documents 的 processed 文档逐条回填到 topic_file：
     *   - topicId 固定为当前 singleWorkspace 对应的示范主题
     *   - storagePath = null（文件本体在 lightrag rag_storage，不在 MinIO）
     *   - content_hash = docId（用 docId 前 32 字符做 share_key 去重）
     *   - chunks_count = LightRAG 报告的数字
     *   - status = extracted
     *
     * 调一次即可（幂等：已存在的 filename+topicId 不重复插入）。
     *
     * @param topicId 给文档挂到哪个主题（默认 t_demo_lychee_v2）
     */
    @PostMapping("/sync-lightrag")
    @SuppressWarnings("unchecked")
    public Map<String, Object> syncFromLightrag(
            @RequestParam(defaultValue = "t_demo_lychee_v2") String topicId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            // 1) 拿 LightRAG 文档列表（带 X-Workspace g00_master_all）
            var mono = lightragClient.health(lightragClient.baseUrl()).onErrorReturn(Map.of());
            mono.block(); // 等一下确认连接

            // 同步拉 /documents
            Map<String, Object> docResp = org.springframework.web.reactive.function.client.WebClient.builder()
                    .baseUrl(lightragClient.baseUrl())
                    .build()
                    .get()
                    .uri("/documents")
                    .header("X-Workspace", singleWorkspace)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .timeout(java.time.Duration.ofSeconds(30))
                    .onErrorReturn(Map.of())
                    .block();

            if (docResp == null || docResp.isEmpty()) {
                resp.put("ok", false);
                resp.put("error", "无法访问 LightRAG /documents 端点");
                return resp;
            }

            Object statuses = docResp.get("statuses");
            if (!(statuses instanceof Map)) {
                resp.put("ok", false);
                resp.put("error", "LightRAG 响应格式不对（缺 statuses）");
                return resp;
            }

            int inserted = 0;
            int skipped = 0;
            // 遍历 processed + pending + failed 三个列表
            for (String key : List.of("processed", "pending", "failed")) {
                Object listObj = ((Map<String, Object>) statuses).get(key);
                if (!(listObj instanceof List)) continue;
                List<Map<String, Object>> docs = (List<Map<String, Object>>) listObj;
                for (Map<String, Object> doc : docs) {
                    // 从 content_summary 第一行提取 filename（"# 01a-妃子笑-xxx.md\n..."）
                    String contentSummary = doc.get("content_summary") == null ? "" : String.valueOf(doc.get("content_summary"));
                    String filename = "";
                    if (!contentSummary.isBlank()) {
                        String firstLine = contentSummary.split("\n")[0].trim();
                        // 去掉可能的 "# " 前缀
                        if (firstLine.startsWith("# ")) firstLine = firstLine.substring(2).trim();
                        filename = firstLine;
                    }
                    if (filename.isBlank()) filename = "unknown_" + (doc.get("id") == null ? System.currentTimeMillis() : doc.get("id"));

                    // 用 filename + topicId 去重（查 topic_file 表）
                    List<TopicFile> existing = topicFileMapper.selectByTopicId(topicId);
                    boolean exists = false;
                    for (TopicFile ef : existing) {
                        if (filename.equals(ef.getFilename())) { exists = true; break; }
                    }
                    if (exists) { skipped++; continue; }

                    // docId 形如 "doc-{32位md5}" → shareKey 存完整 id（去掉 "doc-" 前缀也行，
                    // 但存完整 id 让前端在详情页直接拼 prefix；详情端点的 Neo4j 查询会用它 CONTAINS）
                    String docId = doc.get("id") == null ? "" : String.valueOf(doc.get("id"));
                    // 兼容老逻辑（之前用 substring(0,32) 存了截断版本，会造成 Neo4j CONTAINS 漏匹配）
                    // 这里取"doc-" 后面的真实 md5（恰好 32 字符），保证跟 Neo4j source_id 精确匹配
                    String shareKey = docId.startsWith("doc-") ? docId.substring(4) : docId;

                    // status 映射
                    String status = key.equals("processed") ? "extracted"
                                 : key.equals("pending")   ? "pending"
                                 : "failed";

                    // 子主题归属（用户要求"壳应该维护所属主题和子主题，而不是都是全部"）：
                    //   去 Neo4j 克隆图里查"这个 doc-id 出现在哪个子图 label"，
                    //   反查 sub_topic 表得到 sub_topic_id。
                    //   - 若只有一个子图 label → 精确归属该子主题
                    //   - 跨多个子图 或 找不到 → 留 NULL（表示"主题总图"范围）
                    String subTopicId = null;
                    try {
                        String subLabel = neo4j.subTopicLabelOfDocId(docId);
                        if (subLabel != null && !subLabel.isBlank()) {
                            var subs = subTopicMapper.selectByTopicId(topicId);
                            for (var st : subs) {
                                if (subLabel.equals(st.getNeo4jLabel())) {
                                    subTopicId = st.getId();
                                    break;
                                }
                            }
                        }
                    } catch (Exception ignore) {}

                    TopicFile tf = new TopicFile();
                    tf.setId(java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 24));
                    tf.setTopicId(topicId);
                    tf.setSubTopicId(subTopicId);
                    tf.setFilename(filename);
                    tf.setStoragePath("lightrag-internal/" + docId);   // 文件本体在 LightRAG rag_storage，不在 MinIO
                    tf.setContentHash(shareKey);
                    tf.setShareKey(shareKey);
                    tf.setChunksCount(doc.get("chunks_count") instanceof Number ? ((Number) doc.get("chunks_count")).intValue() : 0);
                    tf.setStatus(status);
                    tf.setUploadedAt(java.time.Instant.now());
                    tf.setUpdatedAt(java.time.Instant.now());
                    topicFileMapper.insert(tf);
                    inserted++;
                }
            }
            resp.put("ok", true);
            resp.put("inserted", inserted);
            resp.put("skipped", skipped);
            resp.put("topicId", topicId);
            resp.put("totalInTopic", topicFileMapper.selectByTopicId(topicId).size());
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }

    /**
     * POST /api/docs/reindex-subtopic —— 把某主题的所有 topic_file 反查 Neo4j 填 sub_topic_id。
     *
     * 用户要求："壳应该维护所属主题和子主题，而不是都是现在的全部"。
     * sync-lightrag 只对新插入的行做映射；存量 78 行是历史没填的。
     * 本端点做"事后回填"：遍历该主题下 sub_topic_id IS NULL 的所有记录，
     * 去 Neo4j 查 docId 出现在哪个子图 label，反查 sub_topic.id 写回。
     *
     * 响应：{ok, scanned, updated, skipped}
     */
    @PostMapping("/reindex-subtopic")
    public Map<String, Object> reindexSubtopic(@RequestParam(defaultValue = "t_demo_lychee_v2") String topicId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            // 取该主题下所有无 sub_topic_id 的记录
            List<TopicFile> all = topicFileMapper.selectByTopicId(topicId);
            var subs = subTopicMapper.selectByTopicId(topicId);
            int scanned = 0, updated = 0, skipped = 0;
            for (TopicFile tf : all) {
                scanned++;
                if (tf.getShareKey() == null || tf.getShareKey().isBlank()) { skipped++; continue; }
                String docId = "doc-" + tf.getShareKey();
                String subLabel = neo4j.subTopicLabelOfDocId(docId);
                if (subLabel == null || subLabel.isBlank()) { skipped++; continue; }
                String foundSubTopicId = null;
                for (var st : subs) {
                    if (subLabel.equals(st.getNeo4jLabel())) { foundSubTopicId = st.getId(); break; }
                }
                if (foundSubTopicId == null) { skipped++; continue; }
                // 已经在该子主题里 → 跳过
                if (foundSubTopicId.equals(tf.getSubTopicId())) { skipped++; continue; }
                TopicFile upd = new TopicFile();
                upd.setId(tf.getId());
                upd.setSubTopicId(foundSubTopicId);
                upd.setUpdatedAt(java.time.Instant.now());
                topicFileMapper.updateById(upd);
                updated++;
            }
            resp.put("ok", true);
            resp.put("scanned", scanned);
            resp.put("updated", updated);
            resp.put("skipped", skipped);
            resp.put("topicId", topicId);
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }

    /**
     * POST /api/docs/import-originals —— 把本机 "知识图谱/{子主题}/Markdown转写/*.md" 批量迁移到 MinIO，
     *                                  同时把对应 topic_file.storagePath 从 lightrag-internal/... 替换成 MinIO key。
     *
     * 业务背景：
     *   LightRAG V2 的 83 篇荔枝原文是直接克隆到 PG/Neo4j 的（没经过 V4 上传流程），
     *   topic_file.storagePath 一直是 'lightrag-internal/doc-{md5}' 形式，下载功能因此打不开。
     *   现在仓库里的 "知识图谱/" 文件夹就是这批原文。我们遍历它们 → 上传到 MinIO → 回填 storagePath。
     *
     * 入参（可选）：
     *   topicId    归属主题 id（默认 t_demo_lychee_v2）
     *   rootPath   知识图谱根目录（绝对路径；默认 = 后端进程工作目录下 "知识图谱"）
     *
     * 匹配策略：
     *   - 子主题中文目录名 → sub_topic.name 匹配 → 取 sub_topic.id
     *   - 文件名（去后缀） → topic_file.filename LIKE/再startsWith 匹配 → 命中的行更新 storagePath
     *   - 命中的同一份字节 hash 算出来若跟 lightrag-internal 行的 share_key 一致 → 直接覆盖；
     *     不一致（理论上不会发生） → 当成新文件再插一行（兜底）
     *
     * 响应：{ok, scanned, uploaded, mapped, skipped, items:[{sub, filename, fileId, key}]}
     */
    @PostMapping("/import-originals")
    public Map<String, Object> importOriginals(
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "t_demo_lychee_v2") String topicId,
            @org.springframework.web.bind.annotation.RequestParam(required = false) String rootPath) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            // 1) 解析根目录
            java.io.File root;
            if (rootPath != null && !rootPath.isBlank()) {
                root = new java.io.File(rootPath);
            } else {
                // 优先容器内挂载点；兜底再扫宿主机工作目录
                root = new java.io.File("/var/lightrag-v4/originals");
                if (!root.exists() || !root.isDirectory()) {
                    String cwd = System.getProperty("user.dir");
                    java.io.File try1 = new java.io.File(cwd, "知识图谱");
                    if (!try1.exists()) {
                        try1 = new java.io.File(new java.io.File(cwd).getParentFile(), "知识图谱");
                    }
                    root = try1;
                }
            }
            if (!root.exists() || !root.isDirectory()) {
                resp.put("ok", false);
                resp.put("error", "知识图谱根目录不存在：" + root.getAbsolutePath());
                return resp;
            }
            // 2) 扫描本地原文树：构建 {小写文件名 → File} 索引 + {小写目录名 → 子主题} 映射
            var subs = subTopicMapper.selectByTopicId(topicId);
            java.util.Map<String, String> subNameToId = new java.util.HashMap<>();
            for (var st : subs) subNameToId.put(st.getName(), st.getId());
            java.util.Map<String, java.io.File> localIndex = new java.util.HashMap<>();
            java.util.List<java.io.File> localAll = new java.util.ArrayList<>();
            int scanned = 0;
            java.io.File[] subDirs = root.listFiles();
            if (subDirs == null) {
                resp.put("ok", false);
                resp.put("error", "无法读取子目录");
                return resp;
            }
            for (java.io.File subDir : subDirs) {
                if (!subDir.isDirectory()) continue;
                // 先看 "Markdown转写/"（V2 的命名），没有就直接扫子目录
                java.io.File mdDir = new java.io.File(subDir, "Markdown转写");
                java.io.File[] files = mdDir.exists() ? mdDir.listFiles() : subDir.listFiles();
                if (files == null) continue;
                for (java.io.File f : files) {
                    if (!f.isFile()) continue;
                    String lower = f.getName().toLowerCase();
                    if (!(lower.endsWith(".md") || lower.endsWith(".txt"))) continue;
                    scanned++;
                    localIndex.putIfAbsent(f.getName().toLowerCase(), f);
                    localAll.add(f);
                }
            }
            int uploaded = 0, mapped = 0, renamed = 0, skipped = 0, notFound = 0;
            java.util.List<Map<String, Object>> items = new java.util.ArrayList<>();
            java.util.Set<String> usedLocalFiles = new java.util.HashSet<>();

            // 3) 正向遍历 topic_file 行：用 Neo4j 的 file_path 找真实原文件名（带 .md 后缀）
            for (TopicFile tf : topicFileMapper.selectByTopicId(topicId)) {
                if (tf.getShareKey() == null || tf.getShareKey().isBlank()) { skipped++; continue; }
                // 已指向对象存储（非 lightrag-internal）的行：跳过（已迁移过）
                if (tf.getStoragePath() != null && !tf.getStoragePath().startsWith("lightrag-internal/")) continue;
                try {
                    // 3.1) 权威原文件名：从 LightRAG 自己的 doc_status 表查（lightrag_doc_status.file_path）。
                    //   这是 LightRAG 上传/克隆时记录的真实原始文件名（带 .md 后缀），
                    //   比按 Neo4j 的 file_path（多文件 <SEP> 列表，反猜不可靠）准确得多。
                    String realName = lightragPg.docFilePath("doc-" + tf.getShareKey());
                    java.io.File localFile = null;
                    if (!realName.isBlank()) {
                        localFile = localIndex.get(realName.toLowerCase());
                        // 兜底：file_path 可能带路径前缀（如 "../原始资料/xxx.md"）→ 只取文件名
                        if (localFile == null) {
                            int slash = Math.max(realName.lastIndexOf('/'), realName.lastIndexOf('\\'));
                            String base = slash >= 0 ? realName.substring(slash + 1) : realName;
                            localFile = localIndex.get(base.toLowerCase());
                        }
                    }
                    // 3.2) 权威名找不到 → 用当前 filename（标题）精确比对
                    if (localFile == null && tf.getFilename() != null) {
                        localFile = localIndex.get(tf.getFilename().toLowerCase());
                    }
                    if (localFile == null) { notFound++; continue; }
                    usedLocalFiles.add(localFile.getAbsolutePath());

                    // 3.3) 读字节 → S3 put → 更新 filename（真实原名，带 .md）+ storagePath
                    byte[] bytes = java.nio.file.Files.readAllBytes(localFile.toPath());
                    String subForPath = tf.getSubTopicId() != null ? tf.getSubTopicId() : "unmapped";
                    String objectKey = topicId + "/originals/" + subForPath + "/" + localFile.getName();
                    putObject(objectKey, bytes);
                    TopicFile upd = new TopicFile();
                    upd.setId(tf.getId());
                    upd.setStoragePath(objectKey);
                    // 文件名改成真实原名（带 .md 后缀）→ 前端"格式"列正确显示 Markdown
                    if (!localFile.getName().equals(tf.getFilename())) {
                        upd.setFilename(localFile.getName());
                        renamed++;
                    }
                    upd.setContentHash(FileStorageService.sha256Hex(bytes));
                    upd.setUpdatedAt(java.time.Instant.now());
                    topicFileMapper.updateById(upd);
                    mapped++;
                    items.add(java.util.Map.of(
                        "fileId", tf.getId(),
                        "oldName", tf.getFilename() == null ? "" : tf.getFilename(),
                        "filename", localFile.getName(),
                        "key", objectKey, "op", "mapped"));
                } catch (Throwable ex) {
                    skipped++;
                    items.add(java.util.Map.of(
                        "fileId", tf.getId(),
                        "op", "skipped", "reason", String.valueOf(ex.getMessage())));
                }
            }

            // 4) 反向补齐：本地存在但没有任何 topic_file 行引用的 md → 补插新行（防止漏）
            //   dup 检查改为"预载文件名 Set"（逐行查库曾漏拦造成重复）；每插一行立刻登记。
            java.util.Set<String> knownNames = new java.util.HashSet<>();
            for (TopicFile tf0 : topicFileMapper.selectByTopicId(topicId)) {
                if (tf0.getFilename() != null) knownNames.add(tf0.getFilename().toLowerCase());
            }
            for (java.io.File f : localAll) {
                if (usedLocalFiles.contains(f.getAbsolutePath())) continue;
                if (knownNames.contains(f.getName().toLowerCase())) continue;   // 已有同名行 → 不重复插
                try {
                    byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
                    String hash = FileStorageService.sha256Hex(bytes);
                    String shareKey = hash.substring(0, Math.min(32, hash.length()));
                    // 目录名 → sub_topic_id
                    String parentDir = f.getParentFile() == null ? "" : f.getParentFile().getName();
                    if ("Markdown转写".equals(parentDir) && f.getParentFile().getParentFile() != null) {
                        parentDir = f.getParentFile().getParentFile().getName();
                    }
                    String subTopicId = subNameToId.get(parentDir);
                    String objectKey = topicId + "/originals/" + (subTopicId == null ? "unmapped" : subTopicId) + "/" + f.getName();
                    putObject(objectKey, bytes);
                    TopicFile nt = new TopicFile();
                    nt.setId(java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 24));
                    nt.setTopicId(topicId);
                    nt.setSubTopicId(subTopicId);
                    nt.setFilename(f.getName());
                    nt.setStoragePath(objectKey);
                    nt.setContentHash(hash);
                    nt.setShareKey(shareKey);
                    nt.setChunksCount(0);
                    nt.setStatus("extracted");
                    nt.setUploadedAt(java.time.Instant.now());
                    nt.setUpdatedAt(java.time.Instant.now());
                    topicFileMapper.insert(nt);
                    knownNames.add(f.getName().toLowerCase());   // 登记，防止同名文件重复插
                    uploaded++;
                    items.add(java.util.Map.of(
                        "sub", parentDir, "filename", f.getName(),
                        "fileId", nt.getId(), "key", objectKey, "op", "new"));
                } catch (Throwable ex) {
                    skipped++;
                }
            }
            resp.put("ok", true);
            resp.put("topicId", topicId);
            resp.put("root", root.getAbsolutePath());
            resp.put("scanned", scanned);
            resp.put("uploaded", uploaded);
            resp.put("mapped", mapped);
            resp.put("renamed", renamed);
            resp.put("notFound", notFound);
            resp.put("skipped", skipped);
            resp.put("items", items);
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }

    /** 把 bytes 直接打到 MinIO（FileStorageService.store 会插一行，本端点要的是"只放字节不插行"）。 */
    private void putObject(String objectKey, byte[] bytes) {
        software.amazon.awssdk.core.sync.RequestBody body = software.amazon.awssdk.core.sync.RequestBody.fromBytes(bytes);
        software.amazon.awssdk.services.s3.model.PutObjectRequest req = software.amazon.awssdk.services.s3.model.PutObjectRequest.builder()
                .bucket(fileStorageService.getBucket())
                .key(objectKey)
                .contentType("application/octet-stream")
                .build();
        fileStorageService.getS3().putObject(req, body);
    }

    /**
     * entityRelationCountOf —— 计算一份 topic_file 在克隆图上贡献的实体/关系去重数。
     *
     * 算法：
     *   1) 该文档挂在子图 → 只查该 label
     *   2) 该文档挂在主题（sub_topic_id NULL） → 遍历主题所有子图 label，结果按 name 去重
     * 实现：用 Neo4jClient.entitiesByDocId / relationsByDocId 拉两份（带 limit 500），返回 size。
     *
     * （EasyGraph 文档管理页要"实体/关系数"列；原本 detail 接口已经做了，但 list 页要更轻的版本）
     *
     * 关键：chunks_count=0 的文档 Neo4j 里一定没有节点 → 应该返 null（"未抽取"），
     * 而不是返 [0, 0]（"抽取了 0 个"）。这与 StatsController 的处理保持一致。
     * 返类型 Integer[]：null 表示未抽取（前端显示"未抽取"），非 null 是真实计数。
     */
    private Integer[] entityRelationCountOf(TopicFile f) {
        try {
            // 1) chunks_count=0 → 必未抽取 → 返 null（前端显示"未抽取"）
            if (f.getChunksCount() == null || f.getChunksCount() == 0) {
                return null;
            }
            String shareKey = f.getShareKey();
            if (shareKey == null || shareKey.isBlank()) return null;
            String docId = "doc-" + shareKey;
            java.util.List<String> labels = new java.util.ArrayList<>();
            if (f.getSubTopicId() != null && !f.getSubTopicId().isBlank()) {
                var st = subTopicMapper.selectById(f.getSubTopicId());
                if (st != null && st.getNeo4jLabel() != null) labels.add(st.getNeo4jLabel());
            } else {
                var subs = subTopicMapper.selectByTopicId(f.getTopicId());
                for (var st : subs) {
                    if (st.getNeo4jLabel() != null) labels.add(st.getNeo4jLabel());
                }
            }
            if (labels.isEmpty()) return null;
            java.util.Set<String> entNames = new java.util.LinkedHashSet<>();
            java.util.Set<String> relKeys = new java.util.LinkedHashSet<>();
            for (String lab : labels) {
                for (Map e : neo4j.entitiesByDocId(lab, docId, 500)) {
                    entNames.add(String.valueOf(e.get("name")));
                }
                for (Map r : neo4j.relationsByDocId(lab, docId, 500)) {
                    relKeys.add(String.valueOf(r.get("source")) + "|" + String.valueOf(r.get("rel")) + "|" + String.valueOf(r.get("target")));
                }
            }
            return new Integer[]{entNames.size(), relKeys.size()};
        } catch (Exception ex) {
            return null;
        }
    }

/** 模糊匹配文件名（去掉 .md/.txt 后缀做"长公共子串"对比）。
     * 背景：sync-lightrag 时 LightRAG 文件名可能跟原文 .md 不完全一致
     *   原"01a-妃子笑-百科品种词条-百度百科.md"
     *   LightRAG "妃子笑-百科品种词条_形态产地分布-百度百科.md"
     * 两个的核心信息"百科品种词条-百度百科"是一致的，按"最长公共子串 ≥ 12 字符"命中。
     */
    private TopicFile findByFilename(java.util.Map<String, TopicFile> index, String name) {
        if (index.containsKey(name)) return index.get(name);
        String base = stripExt(name).toLowerCase();
        TopicFile best = null;
        int bestScore = 0;
        for (var e : index.entrySet()) {
            String kb = stripExt(e.getKey()).toLowerCase();
            int score = longestCommonPrefixSuffix(base, kb);
            if (score > bestScore) {
                bestScore = score;
                best = e.getValue();
            }
        }
        // 阈值：≥ 12 字符才认；否则视为不命中（避免误把"01a-..."匹配到"01b-..."）
        return bestScore >= 12 ? best : null;
    }

    /** 去掉 .md / .txt 后缀。 */
    private static String stripExt(String s) {
        String l = s.toLowerCase();
        if (l.endsWith(".md")) return s.substring(0, s.length() - 3);
        if (l.endsWith(".txt")) return s.substring(0, s.length() - 4);
        return s;
    }

    /** 两字符串"最长公共连续段"长度（粗略 LCS 但用滑动窗口）。 */
    private static int longestCommonPrefixSuffix(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        int max = 0;
        for (int i = 0; i < a.length(); i++) {
            for (int j = i + 6; j <= a.length(); j++) { // 段至少 6 字符
                String sub = a.substring(i, j);
                if (b.contains(sub) && sub.length() > max) max = sub.length();
            }
            if (max >= 24) break;
        }
        return max;
    }

    /**
     * POST /api/docs/upload —— 新增文档（用户要求"增量问题"：手动上传文件到指定主题/子主题）。
     *
     * 入参（multipart/form-data）：
     *   file         文件本体（支持 .docx/.pdf/.md/.txt）
     *   topicId      必填：所属主题
     *   subTopicId   可选：所属子主题（NULL = 主题总图范围）
     *   autoSubTopic 可选：传 "true" 时，若未指定 subTopicId 则由 LLM 推断（待后续接 LLM）
     *
     * 业务流：
     *   1) 校验：topicId 必须存在；文件名后缀在白名单内（.docx/.pdf/.md/.txt）
     *   2) 把文件交给单例 LightRAG 上传（透传到它的 POST /documents，由 LightRAG 抽取 + 入库）
     *   3) LightRAG 抽取完后，sync-lightrag 的子主题映射逻辑再走一遍（自动写入 topic_file）
     *      —— 简化：本端点直接把文件落进 topic_file 占位，状态为 pending，
     *         抽取完成由 LightRAG 异步回报（下次 sync-lightrag 会补）。
     *         这里选轻量实现：等 LightRAG 上传完返回 200 后直接调 syncFromLightrag 同步。
     *
     * 响应：{ok, filename, topicId, subTopicId, docId}
     */
    @org.springframework.web.bind.annotation.PostMapping("/upload")
    public Map<String, Object> upload(
            @org.springframework.web.bind.annotation.RequestParam("file") org.springframework.web.multipart.MultipartFile file,
            @org.springframework.web.bind.annotation.RequestParam("topicId") String topicId,
            @org.springframework.web.bind.annotation.RequestParam(required = false) String subTopicId,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "false") boolean autoSubTopic) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            // 1) 校验主题
            Topic topic = topicMapper.selectById(topicId);
            if (topic == null) {
                resp.put("ok", false);
                resp.put("error", "主题 id 不存在：" + topicId);
                return resp;
            }
            // 2) 校验文件后缀
            String origName = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
            String lower = origName.toLowerCase();
            boolean ok = lower.endsWith(".docx") || lower.endsWith(".pdf") || lower.endsWith(".md") || lower.endsWith(".txt");
            if (!ok) {
                resp.put("ok", false);
                resp.put("error", "暂不支持的文件格式，仅支持 .docx/.pdf/.md/.txt");
                return resp;
            }
            // 3) 转发给单例 LightRAG 上传
            String docId;
            try {
                Map<String, Object> lightragResp = lightragClient.uploadDocument(file, singleWorkspace);
                docId = String.valueOf(lightragResp.get("doc_id"));
            } catch (Exception ex) {
                resp.put("ok", false);
                resp.put("error", "上传到 LightRAG 失败：" + ex.getMessage());
                return resp;
            }
            // 4) 落库：直接插一条 pending 记录，等下次 sync-lightrag 时升级为 extracted
            String shareKey = docId.startsWith("doc-") ? docId.substring(4) : docId;
            TopicFile tf = new TopicFile();
            tf.setId(java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 24));
            tf.setTopicId(topicId);
            tf.setSubTopicId((subTopicId != null && !subTopicId.isBlank()) ? subTopicId : null);
            tf.setFilename(origName);
            tf.setStoragePath("lightrag-internal/" + docId);
            tf.setContentHash(shareKey);
            tf.setShareKey(shareKey);
            tf.setChunksCount(0);
            tf.setStatus("pending");
            tf.setUploadedAt(java.time.Instant.now());
            tf.setUpdatedAt(java.time.Instant.now());
            // 去重：同 topicId + shareKey 已存在 → 不再写
            if (topicFileMapper.existsByDedupKey(topicId, tf.getSubTopicId(), shareKey) > 0) {
                resp.put("ok", true);
                resp.put("filename", origName);
                resp.put("topicId", topicId);
                resp.put("subTopicId", tf.getSubTopicId());
                resp.put("docId", docId);
                resp.put("note", "已存在，跳过重复入库");
                return resp;
            }
            topicFileMapper.insert(tf);
            resp.put("ok", true);
            resp.put("filename", origName);
            resp.put("topicId", topicId);
            resp.put("subTopicId", tf.getSubTopicId());
            resp.put("docId", docId);
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }

    /**
     * GET /api/docs/suggest-subtopic —— AI 辅助决定子主题。
     *
     * 简化实现（用户要求"子主题可以 AI 辅助定"）：
     *   - 把当前主题的所有子主题名字 + 文件名喂给 LLM，让它选最贴的一个
     *   - 走 lightragClient.simpleLLM(...)；不依赖聊天上下文
     *
     * 入参 query：{topicId, filename, content?}
     * 响应：{ok, suggested, reason}
     */
    @GetMapping("/suggest-subtopic")
    public Map<String, Object> suggestSubtopic(
            @org.springframework.web.bind.annotation.RequestParam String topicId,
            @org.springframework.web.bind.annotation.RequestParam String filename,
            @org.springframework.web.bind.annotation.RequestParam(required = false) String content) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            // 取子主题列表
            var subs = subTopicMapper.selectByTopicId(topicId);
            if (subs == null || subs.isEmpty()) {
                resp.put("ok", false);
                resp.put("error", "该主题没有子主题，无需 AI 辅助");
                return resp;
            }
            // 构造 prompt：让 LLM 在子主题列表里挑一个最匹配的
            StringBuilder opts = new StringBuilder();
            for (var st : subs) {
                opts.append("- id=").append(st.getId()).append(", name=").append(st.getName())
                    .append(", desc=").append(st.getDescription() == null ? "" : st.getDescription())
                    .append("\n");
            }
            String prompt = "你需要根据文档名（" + filename + "）和片段（" + (content == null ? "" : content.substring(0, Math.min(300, content.length()))) +
                    "），从下列子主题里选最贴切的一个。\n" +
                    "子主题列表：\n" + opts +
                    "\n只返回形如 id=xxx@id 的行（不要其它内容）。";
            String answer;
            try {
                answer = lightragClient.simpleLLM(prompt, 60);
            } catch (Exception ex) {
                answer = "";
            }
            // 解析 LLM 答案
            String suggested = "";
            java.util.regex.Pattern p = java.util.regex.Pattern.compile("id=([\\w_\\-]+)");
            var m = p.matcher(answer);
            if (m.find()) suggested = m.group(1);
            // 兜底：答案必须是子主题之一
            final var subList = subs;
            final String sugg = suggested;
            if (!suggested.isBlank()) {
                boolean valid = subList.stream().anyMatch(s -> s.getId().equals(sugg));
                if (!valid) suggested = "";
            }
            resp.put("ok", true);
            resp.put("suggested", suggested);
            resp.put("reason", answer);
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }
}