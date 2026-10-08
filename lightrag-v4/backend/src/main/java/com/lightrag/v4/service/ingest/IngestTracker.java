package com.lightrag.v4.service.ingest;

import com.lightrag.v4.client.LlmClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 抽取管道追踪（内存版，task G）。
 *
 * 跟踪每次 file upload 后执行的：
 *   1) LLM 文件分类 → sub_topic
 *   2) 推 LightRAG（POST /documents/upload）
 *   3) 等 LightRAG pipeline 完结（GET /track_status/...）
 *
 * 任何 UI 通过 GET /api/ingest/{trackId} 拉当前状态即可（轮询简单，
 * 也可以走 SSE，后续如要做实时进度再升级）。
 */
@Component
public class IngestTracker {

    private static final Logger log = LoggerFactory.getLogger(IngestTracker.class);

    /** trackId -> 进度快照。 */
    private final Map<String, Map<String, Object>> store = new ConcurrentHashMap<>();

    public String newTrackId() {
        return "trk_" + Long.toHexString(System.currentTimeMillis()) + "_" +
                Integer.toHexString((int) (Math.random() * 0xFFFF));
    }

    public void init(String trackId, String filename, String targetSubTopic) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("trackId", trackId);
        snap.put("filename", filename);
        snap.put("targetSubTopic", targetSubTopic);
        snap.put("stage", "uploading");
        snap.put("progress", 0);
        snap.put("events", new java.util.ArrayList<Map<String, String>>());
        snap.put("createdAt", System.currentTimeMillis());
        store.put(trackId, snap);
        log.info("[IngestTracker] init trackId={} file={} → {}", trackId, filename, targetSubTopic);
    }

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

    public Map<String, Object> get(String trackId) {
        return store.get(trackId);
    }
}
