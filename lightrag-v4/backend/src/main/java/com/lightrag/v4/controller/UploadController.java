package com.lightrag.v4.controller;

/*
 * ============================================================================
 * UploadController —— "/api/upload" + "/api/ingest/{trackId}"
 * ============================================================================
 *
 * 这一对端点负责 V4 的"文件摄取管道"。
 *
 * 业务：
 *   1) 前端用 multipart/form-data 上传文件
 *   2) 后端立刻返 trackId（不阻塞上传）
 *   3) 后台跑"分类 → 推 LightRAG → 轮询进度"
 *   4) 前端用 trackId 不断轮询 /api/ingest/{trackId} 拿到 stage / progress
 *
 * ----------------------------------------------------------------------------
 * 几个关键概念
 * ----------------------------------------------------------------------------
 *
 * (1) multipart/form-data
 *     HTTP 上传文件的编码方式。Postman / el-upload 都用它。
 *     Spring 用 @RequestParam("files") MultipartFile 接收。
 *
 * (2) @Async
 *     把"文件处理"放到后台线程池跑。HTTP 立刻返 trackId，不阻塞用户。
 *     关键：在 @EnableAsync 启动类开关打开的情况下才能用（V4LightragApplication 有加）。
 *
 * (3) IngestTracker
 *     内存里一个 ConcurrentHashMap<String, Map>（进程内的）。
 *     用 trackId 查 stage / progress。
 *     注意：H2 重启会丢；这是 V4 的简化（生产场景可以换成 PG / Redis）。
 *
 * ============================================================================
 */

import com.lightrag.v4.service.ingest.IngestService;
import com.lightrag.v4.service.ingest.IngestTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文件上传 + 进度轮询入口。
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

    /**
     * POST /api/upload?topicId=xxx
     *
     * Multipart 上传。前端用 Element Plus 的 el-upload 自动会发。
     * 后端立刻返 trackIds[]，处理在 @Async runAsync() 跑。
     */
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
        List<String> trackIds = new ArrayList<>();
        for (MultipartFile mf : files) {
            if (mf.isEmpty()) continue;
            // 每个文件独立一个 trackId，方便前端分开显示进度
            String trk = tracker.newTrackId();
            tracker.init(trk, mf.getOriginalFilename(), null);
            trackIds.add(trk);
            try {
                byte[] content = mf.getBytes();
                // 关键：扔到 @Async 线程池跑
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

    /**
     * GET /api/ingest/{trackId} —— 轮询单个文件的摄取进度。
     *
     * 业务形态：
     *   { ok, trackId, filename, stage: "uploading|classifying|uploading_to_lightrag|done|failed",
     *     progress: 0-100, events: [{at, stage, note}, ...] }
     *
     * stage 命名见 IngestTracker.init() 注释。
     */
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
