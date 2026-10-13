package com.lightrag.v4.service.ingest;

/*
 * ============================================================================
 * IngestTracker —— "trackId → 进度" 的持久化账本（P6：从内存搬到 Postgres）
 * ============================================================================
 *
 * 一句话：每条上传文件对应一行 ingest_track 表记录。
 *        启动后即便后端重启，进度也不会丢；前端轮询 /api/ingest/{id} 不会突然 404。
 *
 * 谁调它？
 *   - UploadController  → newTrackId() / init() / get()
 *   - IngestService      → stage() / fail()
 *   - 前端                → GET /api/ingest/{trackId}（间接）
 *
 * 它依赖谁？
 *   - IngestTrackMapper（MyBatis-Plus）—— CRUD 数据库
 *
 * 关键概念（给初学者看）
 *
 * (1) 为什么从内存搬到 DB？
 *     - 重启不丢：之前是 ConcurrentHashMap，进程退出清零
 *     - 多副本可扩：将来后端跑 2 个 pod，内存 Map 各管各的会不一致
 *     - 可观测：直接 SQL 查进度；以前得加 debug 端点
 *
 * (2) events 字段 JSON 序列化
 *     数据库 events 列是 TEXT/JSONB；Java 端用 String 存 JSON 文本。
 *     读写时手动 Jackson 序列化（ObjectMapper.writeValueAsString / readValue）。
 *
 * (3) "init 之后只 update"
 *     init() 做 INSERT（带初始 events=[]）；
 *     stage()/fail() 做 UPDATE（覆盖 stage/progress/note/events）。
 *     这样不会留下半截脏记录。
 *
 * (4) trackId 命名规则不变
 *     "trk_<时间戳ms>_<随机>" —— 形如 trk_1760000000000_a3f8
 *
 * (5) stage 字符串约定不变
 *     "init" / "uploading" / "classifying" / "uploading_to_lightrag" / "done" / "failed"
 *
 * ============================================================================
 */

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lightrag.v4.domain.IngestTrack;
import com.lightrag.v4.repository.mapper.IngestTrackMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 上传 trackId → 进度 的持久化账本。
 *
 * 进程重启后数据保留在 Postgres；前端可放心轮询。
 */
@Component
public class IngestTracker {

    private static final Logger log = LoggerFactory.getLogger(IngestTracker.class);

    // MyBatis-Plus DAO（构造器注入）
    private final IngestTrackMapper mapper;
    // Jackson ObjectMapper 单例（线程安全）
    private static final ObjectMapper OM = new ObjectMapper();

    public IngestTracker(IngestTrackMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 新建 trackId（不写库；由 init() 写）。
     * @return 新 ID
     */
    public String newTrackId() {
        return "trk_" + System.currentTimeMillis() + "_" +
                UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * 初始化一个 trackId 的骨架（stage='init', progress=0, events=[]）。
     *
     * 行为：
     *   - INSERT 一行到 ingest_track 表
     *   - 写入 topicId（必须传；前端 UploadController 拿得到）
     *
     * @param trackId   新 ID
     * @param topicId   父主题 id
     * @param filename  原始文件名
     */
    public void init(String trackId, String topicId, String filename) {
        // 兜底：万一 caller 没传 topicId 也不会崩
        if (topicId == null || topicId.isBlank()) {
            log.warn("[IngestTracker] init 不带 topicId, trackId={}", trackId);
        }
        IngestTrack t = new IngestTrack();
        t.setId(trackId);
        t.setTopicId(topicId == null ? "" : topicId);
        t.setFilename(filename == null ? "" : filename);
        t.setStage("init");
        t.setProgress(0);
        t.setNote("");
        t.setEvents("[]");
        Instant now = Instant.now();
        t.setCreatedAt(now);
        t.setUpdatedAt(now);
        // MyBatis-Plus insert = INSERT INTO ingest_track ...
        mapper.insert(t);
        log.debug("[IngestTracker] init trackId={} topicId={} filename={}", trackId, topicId, filename);
    }

    /**
     * 推进 stage / progress / note，并追加 event 到 events 数组。
     *
     * 行为：
     *   - SELECT 旧行
     *   - 反序列化 events JSON
     *   - 追加新 event
     *   - UPDATE stage/progress/note/events/updated_at
     *
     * 注意：有并发写风险（同 trackId 被两个线程同时 stage）。
     * 实际上 runAsync 是单生产者，stage() 永远只有一个调用方，安全。
     */
    public void stage(String trackId, String stage, int progress, String note) {
        // 1) SELECT
        IngestTrack t = mapper.selectById(trackId);
        if (t == null) {
            log.warn("[IngestTracker] stage 找不到 trackId={}", trackId);
            return;
        }
        // 2) 反序列化 events
        List<Map<String, Object>> events = readEvents(t.getEvents());
        // 3) 追加新 event
        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("at", System.currentTimeMillis());
        evt.put("stage", stage);
        evt.put("progress", progress);
        evt.put("note", note == null ? "" : note);
        events.add(evt);
        // 4) UPDATE
        t.setStage(stage);
        t.setProgress(progress);
        t.setNote(note == null ? "" : note);
        t.setEvents(writeEvents(events));
        t.setUpdatedAt(Instant.now());
        mapper.updateById(t);
    }

    /**
     * 标记失败（stage='failed'）。
     */
    public void fail(String trackId, String note) {
        stage(trackId, "failed", 0, note);
    }

    /**
     * 取快照。找不到返 null。
     *
     * 返 Map 给前端；结构与之前内存版 100% 兼容（前端代码不用改）。
     */
    public Map<String, Object> get(String trackId) {
        IngestTrack t = mapper.selectById(trackId);
        if (t == null) return null;
        // 拼成 LinkedHashMap 保持顺序
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("trackId", t.getId());
        snap.put("topicId", t.getTopicId());
        snap.put("filename", t.getFilename());
        snap.put("stage", t.getStage());
        snap.put("progress", t.getProgress());
        snap.put("note", t.getNote());
        // events 反序列化回 List<Map> 给前端
        snap.put("events", readEvents(t.getEvents()));
        return snap;
    }

    /**
     * 按 topicId 拉最近 N 条（TopicView 上传 tab 用）。
     */
    public List<IngestTrack> listByTopic(String topicId, int limit) {
        QueryWrapper<IngestTrack> qw = new QueryWrapper<>();
        qw.eq("topic_id", topicId);
        qw.orderByDesc("updated_at");
        qw.last("LIMIT " + Math.max(1, Math.min(limit, 100)));
        return mapper.selectList(qw);
    }

    // =================== private helpers ===================

    /**
     * JSON 字符串 → List<Map>。失败返空 list。
     */
    private List<Map<String, Object>> readEvents(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        try {
            // TypeReference 解决泛型擦除问题
            return OM.readValue(json, new TypeReference<List<Map<String, Object>>>() {});
        } catch (Exception e) {
            log.warn("[IngestTracker] events 反序列化失败: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * List<Map> → JSON 字符串。失败返 "[]"。
     */
    private String writeEvents(List<Map<String, Object>> events) {
        try {
            return OM.writeValueAsString(events);
        } catch (Exception e) {
            log.warn("[IngestTracker] events 序列化失败: {}", e.getMessage());
            return "[]";
        }
    }
}