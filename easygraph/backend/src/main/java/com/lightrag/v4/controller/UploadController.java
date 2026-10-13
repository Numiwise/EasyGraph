package com.lightrag.v4.controller;

/*
 * ============================================================================
 * UploadController —— "/api/upload" + "/api/ingest/{trackId}" + "/api/files/{topicId}"
 * ============================================================================
 *
 * 一句话：用户上传文件 → 后端存盘 + 写 topic_file 映射 + 启动异步抽取。
 *
 * 单 LightRAG 方案下的关键改动：
 *   - 不再为每个 sub_topic 起容器 → 文件落到 FileStorageService（EasyGraph 本地）
 *   - 启动 IngestService.runAsync() 异步调单 LightRAG 抽取
 *   - topic_file 记录每个文件的"主题归属"
 *
 * ============================================================================
 */

// IngestService —— 上传流水线
import com.lightrag.v4.service.ingest.IngestService;
// IngestTracker —— 内存进度账本
import com.lightrag.v4.service.ingest.IngestTracker;
// FileStorageService —— EasyGraph 后端对象存储（文件落盘 + topic_file 映射）
import com.lightrag.v4.storage.FileStorageService;
// TopicFile —— 文件实体
import com.lightrag.v4.domain.TopicFile;
// TopicFileMapper —— DAO
import com.lightrag.v4.repository.mapper.TopicFileMapper;
// LightRagOccupancyService —— LightRAG 占用时拒绝上传
import com.lightrag.v4.client.LightRagOccupancyService;

// Logger —— SLF4J
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
// ResponseEntity
import org.springframework.http.ResponseEntity;
// web.bind.annotation
import org.springframework.web.bind.annotation.*;
// MultipartFile
import org.springframework.web.multipart.MultipartFile;

// ArrayList
import java.util.ArrayList;
// LinkedHashMap
import java.util.LinkedHashMap;
// List
import java.util.List;
// Map
import java.util.Map;

@RestController
public class UploadController {

    private static final Logger log = LoggerFactory.getLogger(UploadController.class);

    private final IngestService ingestService;
    private final IngestTracker tracker;
    private final FileStorageService fileStorageService;
    private final TopicFileMapper topicFileMapper;
    private final LightRagOccupancyService occupancy;

    public UploadController(IngestService ingestService,
                            IngestTracker tracker,
                            FileStorageService fileStorageService,
                            TopicFileMapper topicFileMapper,
                            LightRagOccupancyService occupancy) {
        this.ingestService = ingestService;
        this.tracker = tracker;
        this.fileStorageService = fileStorageService;
        this.topicFileMapper = topicFileMapper;
        this.occupancy = occupancy;
    }

    /**
     * POST /api/upload?topicId=xxx
     *
     * 接收 multipart 文件，落盘 + 写 topic_file + 启动 @Async 抽取。
     */
    @PostMapping(value = "/api/upload")
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam String topicId,
            @RequestParam(value = "subTopicId", required = false) String subTopicId,
            @RequestParam(value = "files", required = false) List<MultipartFile> files) {
        Map<String, Object> resp = new LinkedHashMap<>();
        if (files == null || files.isEmpty()) {
            resp.put("ok", false);
            resp.put("error", "files 不能为空");
            return ResponseEntity.badRequest().body(resp);
        }

        // ===== 检查 LightRAG 是否被占用（创建主题 / 重启 prompt）=====
        // 占用时禁止新增（避免 LightRAG 半重启状态时上传 → 抽取失败）
        if (occupancy.isBusy()) {
            resp.put("ok", false);
            resp.put("error", "LightRAG 正在被其它操作占用（创建主题 / 重启 prompt），请稍后再试");
            resp.put("current", occupancy.currentBusy());
            return ResponseEntity.status(503).body(resp);
        }

        // subTopicId 兜底：传 "" 当 null 处理
        String subId = (subTopicId == null || subTopicId.isBlank()) ? null : subTopicId;

        List<String> trackIds = new ArrayList<>();
        int count = 0;
        for (MultipartFile f : files) {
            if (f.isEmpty()) continue;
            try {
                byte[] content = f.getBytes();
                // 1) 后端存文件 + 写 topic_file（含 subTopicId 归属）
                TopicFile tf = fileStorageService.store(topicId, subId, f.getOriginalFilename(), content);
                // 2) 给每个文件一个 trackId，让前端能轮询
                String trackId = "trk_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                tracker.init(trackId, topicId, tf.getFilename());
                // 3) 启动后台抽取任务（@Async）
                ingestService.runAsync(trackId, tf);
                trackIds.add(trackId);
                count++;
            } catch (Exception e) {
                log.error("[UploadController] 处理文件 {} 失败", f.getOriginalFilename(), e);
            }
        }
        resp.put("ok", count > 0);
        resp.put("trackIds", trackIds);
        resp.put("count", count);
        return ResponseEntity.ok(resp);
    }

    /**
     * GET /api/ingest/{trackId} —— 轮询单文件抽取进度。
     */
    @GetMapping("/api/ingest/{trackId}")
    public Map<String, Object> status(@PathVariable String trackId) {
        return tracker.get(trackId);
    }

    /**
     * GET /api/files/{topicId} —— 列某主题的所有文件（TopicView 上传 tab 用）。
     */
    @GetMapping("/api/files/{topicId}")
    public Map<String, Object> listFiles(@PathVariable String topicId) {
        List<TopicFile> files = topicFileMapper.selectByTopicId(topicId);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("topicId", topicId);
        resp.put("files", files);
        resp.put("count", files == null ? 0 : files.size());
        return resp;
    }
}