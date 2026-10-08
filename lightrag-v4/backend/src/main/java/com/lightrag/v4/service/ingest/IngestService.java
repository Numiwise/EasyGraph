package com.lightrag.v4.service.ingest;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lightrag.v4.client.LightRagClient;
import com.lightrag.v4.client.LlmClient;
import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.repository.mapper.SubTopicMapper;
import com.lightrag.v4.repository.mapper.TopicMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文件摄取流水线（task G）。
 *
 * 步骤：
 *   1. 算 sha256，写 FileRecord 到 Neo4j（v1.1 跳过，下面直接跳过）
 *   2. LLM auto-classify 看属于哪个 sub_topic；找不到用 fallback：取第一个
 *   3. 推 LightRAG（POST /documents/upload multipart）
 *   4. 写 sub_topic 的 docId + updated_at
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);

    private final LightRagClient lightRagClient;
    private final LlmClient llmClient;
    private final TopicMapper topicMapper;
    private final SubTopicMapper subTopicMapper;
    private final IngestTracker tracker;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String lightragBaseUrl;

    public IngestService(LightRagClient lightRagClient,
                         LlmClient llmClient,
                         TopicMapper topicMapper,
                         SubTopicMapper subTopicMapper,
                         IngestTracker tracker,
                         @Value("${lightrag.python-base-url:http://127.0.0.1:9621}") String baseUrl) {
        this.lightRagClient = lightRagClient;
        this.llmClient = llmClient;
        this.topicMapper = topicMapper;
        this.subTopicMapper = subTopicMapper;
        this.tracker = tracker;
        this.lightragBaseUrl = baseUrl;
    }

    /**
     * 异步入口：UI 上传完文件后立即拿到 trackId，这里开始跑流水线。
     */
    @Async
    public void runAsync(String trackId, String topicId, String filename, byte[] content) {
        tracker.stage(trackId, "uploading", 10, "start pipeline");
        try {
            Topic topic = topicMapper.selectById(topicId);
            if (topic == null) {
                tracker.fail(trackId, "topic 不存在: " + topicId);
                return;
            }
            List<SubTopic> subs = subTopicMapper.selectByTopicId(topicId);
            if (subs == null || subs.isEmpty()) {
                tracker.fail(trackId, "topic 没有 sub_topic: " + topicId);
                return;
            }

            // Step 1：LLM classify
            tracker.stage(trackId, "classifying", 25, "调用 LLM 判断 sub_topic");
            String text = new String(content, StandardCharsets.UTF_8);
            String classifiedSub = null;
            try {
                java.util.List<LlmClient.SubTopicRef> refs = new java.util.ArrayList<>();
                for (SubTopic s : subs) refs.add(new LlmClient.SubTopicRef(s.getId(), s.getName(), s.getDescription()));
                classifiedSub = llmClient.classifySubTopic(topic.getTitle(), refs, sampleText(text));
            } catch (Exception e) {
                log.warn("[IngestService] classify 失败走 fallback: {}", e.getMessage());
            }
            if (classifiedSub == null || classifiedSub.isBlank()) {
                classifiedSub = subs.get(0).getId();
            }
            final String matched = classifiedSub;
            SubTopic target = subs.stream()
                    .filter(s -> matched.equals(s.getId())
                            || matched.equals(s.getName())
                            || matched.contains(s.getId())
                            || matched.contains(s.getName()))
                    .findFirst().orElse(subs.get(0));

            tracker.stage(trackId, "uploading_to_lightrag", 60,
                    "推 LightRAG workspace=" + target.getNeo4jLabel());

            // Step 2：推 LightRAG /documents/upload
            Map<String, Object> resp = lightRagClient.uploadFile(target.getNeo4jLabel(), filename, content)
                    .onErrorResume(err -> {
                        log.warn("[IngestService] LightRAG upload 失败: {}", err.getMessage());
                        // 兜底：用 upload-text
                        return lightRagClient.uploadText(target.getNeo4jLabel(), filename, text);
                    })
                    .block();
            String docId = resp == null ? null : (String) resp.getOrDefault("doc_id", null);

            // Step 3：更新 SubTopic status + 时间
            SubTopic upd = new SubTopic();
            upd.setId(target.getId());
            upd.setStatus("extracted");
            upd.setUpdatedAt(Instant.now());
            subTopicMapper.updateById(upd);

            tracker.stage(trackId, "done", 100,
                    "OK docId=" + docId + " subTopic=" + target.getName());

        } catch (Exception e) {
            log.error("[IngestService] pipeline 异常", e);
            tracker.fail(trackId, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 取文件前 800 字给 LLM 分类（防止 token 爆）。 */
    private static String sampleText(String s) {
        if (s == null) return "";
        s = s.trim();
        return s.length() > 800 ? s.substring(0, 800) + "..." : s;
    }
}
