package com.lightrag.v4.controller;

import com.lightrag.v4.service.ingest.IngestService;
import com.lightrag.v4.service.ingest.IngestTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文件上传 + 抽取管道进度轮询（task G.upload）。
 *
 * 端点：
 *   POST /api/upload?topicId=xxx          上传一个或多个文件，返回 trackIds[]
 *   GET  /api/ingest/{trackId}            轮询管道状态
 */
@RestController
public class UploadController {

    private static final Logger log = LoggerFactory.getLogger(UploadController.class);

    private final IngestService ingestService;
    private final IngestTracker tracker;

    public UploadController(IngestService ingestService, IngestTracker tracker) {
        this.ingestService = ingestService;
        this.tracker = tracker;
    }

    @PostMapping(value = "/api/upload")
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam String topicId,
            @RequestParam(value = "files", required = false) List<MultipartFile> files) {
        Map<String, Object> resp = new LinkedHashMap<>();
        if (files == null || files.isEmpty()) {
            resp.put("ok", false);
            resp.put("error", "files 不能为空");
            return ResponseEntity.badRequest().body(resp);
        }
        java.util.List<String> trackIds = new java.util.ArrayList<>();
        for (MultipartFile mf : files) {
            if (mf.isEmpty()) continue;
            String trk = tracker.newTrackId();
            tracker.init(trk, mf.getOriginalFilename(), null);
            trackIds.add(trk);
            try {
                byte[] content = mf.getBytes();
                // 关键：放新线程跑流水线
                ingestService.runAsync(trk, topicId, mf.getOriginalFilename(), content);
            } catch (Exception e) {
                log.error("[UploadController] 读文件失败", e);
                tracker.fail(trk, "read file failed: " + e.getMessage());
            }
        }
        resp.put("ok", true);
        resp.put("trackIds", trackIds);
        resp.put("count", trackIds.size());
        return ResponseEntity.ok(resp);
    }

    @GetMapping("/api/ingest/{trackId}")
    public ResponseEntity<Map<String, Object>> ingestStatus(@PathVariable String trackId) {
        Map<String, Object> snap = tracker.get(trackId);
        if (snap == null) {
            return ResponseEntity.status(404).body(Map.of("ok", false, "error", "trackId 不存在"));
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.putAll(snap);
        return ResponseEntity.ok(resp);
    }
}
