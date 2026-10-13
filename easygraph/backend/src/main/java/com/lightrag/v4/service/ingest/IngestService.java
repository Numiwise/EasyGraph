package com.lightrag.v4.service.ingest;

/*
 * ============================================================================
 * IngestService —— EasyGraph 上传流水线（单 LightRAG 方案）
 * ============================================================================
 *
 * 一句话：用户上传文件后，@Async 在后台跑"读盘 → 推单 LightRAG → 写状态"。
 *
 * 与老版（per-sub_topic 容器）的区别：
 *   - 老版：每个 sub_topic 起独立 LightRAG 容器；按 subTopicId 路由到对应容器
 *   - 新版（单 LightRAG）：所有文件都推到 SingleLightRagManager.BASE_URL，
 *           workspace 字段传 topicId，LightRAG 自己按 workspace 隔离
 *
 * 谁调它？
 *   - UploadController.upload() → ingestService.runAsync(trackId, topicFile)
 *
 * 它依赖谁？
 *   - FileStorageService   —— 读文件字节
 *   - LightRagClient       —— HTTP 推单 LightRAG
 *   - TopicFileMapper      —— 写 topic_file 状态 (processing → extracted)
 *   - IngestTracker        —— 写进度给前端轮询
 *
 * ============================================================================
 */

// FileStorage —— 读后端对象存储（S3 mock / MinIO / AWS S3）上的文件
import com.lightrag.v4.storage.FileStorageService;
// LightRagClient —— HTTP 胶水
import com.lightrag.v4.client.LightRagClient;
// LlmClient —— 留给将来扩展（动态 prompt）
import com.lightrag.v4.client.LlmClient;
// TopicFile —— 文件实体
import com.lightrag.v4.domain.TopicFile;
// TopicFileMapper —— DAO
import com.lightrag.v4.repository.mapper.TopicFileMapper;
// GraphCacheService —— Redis 缓存
import com.lightrag.v4.cache.GraphCacheService;
// Logger
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
// Async
import org.springframework.scheduling.annotation.Async;
// Service
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

/**
 * 单 LightRAG 方案下的"文件 → 主题"抽取流水线。
 *
 * 步骤：
 *   stage 1 (10%) uploading             —— 入口
 *   stage 2 (30%) reading               —— 读盘
 *   stage 3 (70%) uploading_to_lightrag —— 推单 LightRAG
 *   stage 4 (100%) done                 —— 完成
 *
 * 失败：tracker.fail(trackId, note) 写 failed
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);

    private final LightRagClient lightRagClient;
    private final FileStorageService fileStorageService;
    private final TopicFileMapper topicFileMapper;
    private final IngestTracker tracker;
    private final LlmClient llmClient;   // 当前未用，预留做"动态 prompt"
    private final GraphCacheService graphCache;  // 抽取完成 → invalidate 缓存

    public IngestService(LightRagClient lightRagClient,
                         FileStorageService fileStorageService,
                         TopicFileMapper topicFileMapper,
                         IngestTracker tracker,
                         LlmClient llmClient,
                         GraphCacheService graphCache) {
        this.lightRagClient = lightRagClient;
        this.fileStorageService = fileStorageService;
        this.topicFileMapper = topicFileMapper;
        this.tracker = tracker;
        this.llmClient = llmClient;
        this.graphCache = graphCache;
    }

    /**
     * 后台流水线入口。被 UploadController 调。
     * @Async 让它扔到后台线程池，HTTP 立刻返 trackId。
     *
     * 单 LightRAG 方案：
     *   - 文件已经存到 FileStorageService（topic_file 已写一行 status='pending'）
     *   - 这里只读盘 + 推单 LightRAG + 更新 topic_file 状态
     */
    @Async
    public void runAsync(String trackId, TopicFile tf) {
        // ===== stage 1：入口 =====
        tracker.stage(trackId, "uploading", 10, "start pipeline");
        try {
            // ===== stage 2：读盘 =====
            tracker.stage(trackId, "reading", 30, "读取后端磁盘文件");
            byte[] content = fileStorageService.read(tf.getStoragePath());
            if (content == null || content.length == 0) {
                tracker.fail(trackId, "文件内容为空");
                updateStatus(tf.getId(), "failed");
                return;
            }
            // 抽前 800 字符给 LLM 抽实体（LightRAG 容器自己会做完整抽取，这里不需要）
            String text = new String(content, StandardCharsets.UTF_8);

            // ===== stage 3：推单 LightRAG =====
            // 单 LightRAG 方案：所有文件都走 BASE_URL + workspace=topicId
            String workspace = tf.getTopicId();
            String baseUrl = LightRagClient.buildBaseUrl("127.0.0.1", 9721);
            tracker.stage(trackId, "uploading_to_lightrag", 70,
                    "推单 LightRAG workspace=" + workspace);

            // LightRAG HTTP multipart 上传
            Map<String, Object> resp = lightRagClient.uploadFile(baseUrl, workspace, tf.getFilename(), content)
                    .onErrorResume(err -> {
                        // multipart 失败 fallback 纯文本
                        log.warn("[IngestService] uploadFile 失败 fallback text: {}", err.getMessage());
                        return lightRagClient.uploadText(baseUrl, workspace, tf.getFilename(), text);
                    })
                    .block();
            String docId = resp == null ? null : (String) resp.getOrDefault("doc_id", null);
            log.info("[IngestService] LightRAG 抽完 docId={} workspace={}", docId, workspace);

            // ===== 更新 topic_file 状态 =====
            updateStatus(tf.getId(), "extracted");

            // ===== invalidate Redis 图缓存 =====
            // 新文件入库后，Neo4j 实体/关系数会变 → 删掉 stats 缓存让下次重算
            graphCache.invalidateTopic(tf.getTopicId());

            // ===== stage 4：完成 =====
            tracker.stage(trackId, "done", 100,
                    "OK docId=" + docId + " topic=" + tf.getTopicId());
        } catch (Exception e) {
            log.error("[IngestService] pipeline 异常", e);
            tracker.fail(trackId, e.getClass().getSimpleName() + ": " + e.getMessage());
            updateStatus(tf.getId(), "failed");
        }
    }

    /**
     * 更新 topic_file 的 status + updated_at（minimal update）。
     */
    private void updateStatus(String fileId, String status) {
        try {
            TopicFile upd = new TopicFile();
            upd.setId(fileId);
            upd.setStatus(status);
            upd.setUpdatedAt(Instant.now());
            topicFileMapper.updateById(upd);
        } catch (Exception e) {
            log.warn("[IngestService] 更新 topic_file 状态失败 fileId={}", fileId, e);
        }
    }
}