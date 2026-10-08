package com.lightrag.v4.service.ingest;

/*
 * ============================================================================
 * IngestTracker —— 进程内的"摄取进度"内存快照
 * ============================================================================
 *
 * 业务背景：
 *   文件上传是异步的，前端拿到 trackId 后要反复 GET /api/ingest/{id} 问进度。
 *   V4 简化：进度存进 ConcurrentHashMap，重启就清零。
 *   生产可以升级到 Redis 或数据库。
 *
 * 关键概念：
 *   - ConcurrentHashMap 是线程安全的（多 @Async / 多 HTTP 线程并发写没问题）
 *   - 每个 trackId 对应一个 Map：{ trackId, filename, stage, progress, events[] }
 *   - events[] 里每条事件是 {at, stage, note}，前端能展开看到时间线
 *
 * ============================================================================
 */

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * V4 简易摄取进度跟踪。
 *
 * 公开方法：
 *   newTrackId()         生成 "trk_<timestamp>_<randhex>" 形式 id
 *   init(trackId, fn, ws)  在 map 里创建一个快照
 *   stage(trackId, ...)  推进度 + 时间线
 *   fail(trackId, note)  标记失败
 *   get(trackId)         前端 GET /api/ingest/{id} 读快照
 */
@Component
public class IngestTracker {

    private static final Logger log = LoggerFactory.getLogger(IngestTracker.class);

    /**
     * trackId → 快照（嵌套 Map / List 不是 immutable，但字段值是 final 引用，足够 demo）
     */
    private final Map<String, Map<String, Object>> store = new ConcurrentHashMap<>();

    /** 生成一个 trackId。 */
    public String newTrackId() {
        return "trk_" + Long.toHexString(System.currentTimeMillis()) + "_" +
                Integer.toHexString((int) (Math.random() * 0xFFFF));
    }

    /**
     * 在 store 里放一个初始快照。
     * 用 LinkedHashMap 保留字段顺序，便于返回给前端时 JSON 字段稳定。
     */
    public void init(String trackId, String filename, String targetSubTopic) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("trackId", trackId);
        snap.put("filename", filename);
        snap.put("targetSubTopic", targetSubTopic);
        snap.put("stage", "uploading");
        snap.put("progress", 0);
        snap.put("events", new ArrayList<Map<String, String>>());
        snap.put("createdAt", System.currentTimeMillis());
        store.put(trackId, snap);
        log.info("[IngestTracker] init trackId={} file={} → {}", trackId, filename, targetSubTopic);
    }

    /**
     * 推进一步；同时写一条时间线事件。
     * @param note 给人看的描述（"调用 LLM 判断 sub_topic" 这种）
     */
    public void stage(String trackId, String stage, int progress, String note) {
        Map<String, Object> snap = store.get(trackId);
        if (snap == null) return;
        snap.put("stage", stage);
        snap.put("progress", progress);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> evs = (List<Map<String, String>>) snap.get("events");
        Map<String, String> ev = new LinkedHashMap<>();
        ev.put("at", String.valueOf(System.currentTimeMillis()));
        ev.put("stage", stage);
        ev.put("progress", String.valueOf(progress));
        if (note != null) ev.put("note", note);
        evs.add(ev);
        log.info("[IngestTracker] {} stage={} progress={} note={}", trackId, stage, progress, note);
    }

    /** 标记整条失败。 */
    public void fail(String trackId, String note) {
        Map<String, Object> snap = store.get(trackId);
        if (snap == null) return;
        snap.put("stage", "failed");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> evs = (List<Map<String, String>>) snap.get("events");
        Map<String, String> ev = new LinkedHashMap<>();
        ev.put("at", String.valueOf(System.currentTimeMillis()));
        ev.put("stage", "failed");
        ev.put("note", note);
        evs.add(ev);
        log.warn("[IngestTracker] failed trackId={} note={}", trackId, note);
    }

    /** GET /api/ingest/{id} 用它读快照。 */
    public Map<String, Object> get(String trackId) {
        return store.get(trackId);
    }
}
