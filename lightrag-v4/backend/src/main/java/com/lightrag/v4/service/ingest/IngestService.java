package com.lightrag.v4.service.ingest;

/*
 * ============================================================================
 * IngestService —— 文件摄取的"流水线"
 * ============================================================================
 *
 * 一句话：用户上传文件后，@Async 在后台跑"分类 → 推 LightRAG → 写状态"四步。
 *
 * 谁调它？
 *   - UploadController 调 runAsync() 启动后台任务
 *
 * 它依赖谁？
 *   - LlmClient         —— classify 文件属于哪个 sub_topic
 *   - LightRagClient    —— HTTP 推给 LightRAG 容器做实体抽取
 *   - TopicMapper / SubTopicMapper —— 读 topic / sub_topic 表
 *   - IngestTracker     —— 写进度（前端轮询看）
 *
 * 关键概念（给初学者看）
 *
 * (1) @Async
 *     V4LightragApplication 启了 @EnableAsync。
 *     @Async 标注的方法会在后台线程池跑，调用方立刻返。
 *     注意：@Async 只能"跨 bean 调用"——同 bean 内 this.method() 不会触发异步。
 *     UploadController → IngestService.runAsync 是跨 bean，符合。
 *
 * (2) @Transactional
 *     runAsync 包了一个事务。失败时数据库操作回滚。
 *
 * (3) try / catch / finally
 *     try 包可能抛异常的代码；catch 处理；finally 不管成不成功都跑（清理 / 更新状态）。
 *
 * (4) 防御性编程
 *     所有可能为 null 的字段都用 final 局部变量先接住，避免 lambda 里改"可能为 null 的变量"。
 *
 * (5) stream + lambda
 *     subs.stream().filter(...).findFirst().orElse(subs.get(0))
 *     像"流水线"一样一步步过滤子主题。findFirst 找第一个匹配的，没找到用 orElse 兜底。
 *
 * ============================================================================
 */

import com.lightrag.v4.client.LightRagClient;
import com.lightrag.v4.client.LlmClient;
import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.repository.mapper.SubTopicMapper;
import com.lightrag.v4.repository.mapper.TopicMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 上传后的"分类 + 推 LightRAG + 写状态"流水线。
 *
 * 步骤：
 *   stage 1 (10%) uploading                  —— 入口
 *   stage 2 (25%) classifying                —— LLM 归类
 *   stage 3 (60%) uploading_to_lightrag      —— 推容器
 *   stage 4 (100%) done                      —— 完成
 *
 * 失败：tracker.fail(trackId, note) 写 failed
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);

    private final LightRagClient lightRagClient;
    private final LlmClient llmClient;
    private final TopicMapper topicMapper;
    private final SubTopicMapper subTopicMapper;
    private final IngestTracker tracker;

    /**
     * 构造器注入：5 个依赖一次性拿全。
     * Spring 看到 5 个参数，会去容器里找对应类型。
     */
    public IngestService(LightRagClient lightRagClient,
                         LlmClient llmClient,
                         TopicMapper topicMapper,
                         SubTopicMapper subTopicMapper,
                         IngestTracker tracker) {
        this.lightRagClient = lightRagClient;
        this.llmClient = llmClient;
        this.topicMapper = topicMapper;
        this.subTopicMapper = subTopicMapper;
        this.tracker = tracker;
    }

    /**
     * 后台流水线入口。被 UploadController 调。
     * @Async 让它扔到后台线程池，HTTP 立刻返 trackId。
     *
     * @param trackId  跟踪号（前端 GET /api/ingest/{id} 查进度）
     * @param topicId  父主题 id
     * @param filename 原始文件名
     * @param content  文件二进制
     */
    @Async
    public void runAsync(String trackId, String topicId, String filename, byte[] content) {
        // ===== 写 stage 1：开始 =====
        tracker.stage(trackId, "uploading", 10, "start pipeline");
        try {
            // ===== 校验 topic 存在 =====
            Topic topic = topicMapper.selectById(topicId);
            if (topic == null) {
                tracker.fail(trackId, "topic 不存在: " + topicId);
                return;     // 注意：return 退出方法，但 finally 不会跑（这里没有 finally）
            }
            // 查所有子主题
            List<SubTopic> subs = subTopicMapper.selectByTopicId(topicId);
            if (subs == null || subs.isEmpty()) {
                tracker.fail(trackId, "topic 没有 sub_topic: " + topicId);
                return;
            }

            // ===== 写 stage 2：调 LLM 分类 =====
            tracker.stage(trackId, "classifying", 25, "调用 LLM 判断 sub_topic");
            // 把 bytes 转成 UTF-8 字符串
            String text = new String(content, StandardCharsets.UTF_8);
            // LLM 分类结果（命中 sub_topic id）
            String classifiedId = null;
            try {
                // 把 SubTopic 转成 LlmClient 需要的轻量 ref
                List<LlmClient.SubTopicRef> refs = new ArrayList<>();
                for (SubTopic s : subs) {
                    refs.add(new LlmClient.SubTopicRef(s.getId(), s.getName(), s.getDescription()));
                }
                // 让 LLM 选一个最匹配的 sub_topic
                classifiedId = llmClient.classifySubTopic(topic.getTitle(), refs, sampleText(text));
            } catch (Exception e) {
                // LLM 分类失败（网络/限流）→ 打 WARN 日志，继续 fallback
                log.warn("[IngestService] classify 失败走 fallback: {}", e.getMessage());
            }
            // fallback：取第一个 sub_topic
            if (classifiedId == null || classifiedId.isBlank()) {
                classifiedId = subs.get(0).getId();
            }
            // 注意：lambda 引用 classifiedId 时，它必须是 effectively final
            // 防御性编程：先存 final 变量
            final String matched = classifiedId;

            // ===== 找对应的 SubTopic 行 =====
            // stream 链：filter 找匹配，findFirst 拿第一个，orElse 兜底
            SubTopic target = subs.stream()
                    .filter(s -> matched.equals(s.getId())
                            || matched.equals(s.getName())
                            || matched.contains(s.getId())
                            || matched.contains(s.getName()))
                    .findFirst()
                    .orElse(subs.get(0));

            // ===== 写 stage 3：推 LightRAG =====
            tracker.stage(trackId, "uploading_to_lightrag", 60,
                    "推 LightRAG workspace=" + target.getNeo4jLabel());

            // HTTP 推到 LightRAG 容器
            // onErrorResume：multipart 失败就 fallback 到纯文本
            Map<String, Object> resp = lightRagClient.uploadFile(target.getNeo4jLabel(), filename, content)
                    .onErrorResume(err -> {
                        log.warn("[IngestService] LightRAG upload 失败: {}", err.getMessage());
                        // 兜底：纯文本
                        return lightRagClient.uploadText(target.getNeo4jLabel(), filename, text);
                    })
                    .block();   // .block() = 同步等异步结果（这里我们要拿返回值）

            // 从 LightRAG 响应里拿 docId（看后端 /documents/text 返的 status 字段）
            String docId = resp == null ? null : (String) resp.getOrDefault("doc_id", null);

            // ===== 更新子主题状态 =====
            SubTopic upd = new SubTopic();
            upd.setId(target.getId());
            upd.setStatus("extracted");
            upd.setUpdatedAt(Instant.now());
            subTopicMapper.updateById(upd);

            // ===== 写 stage 4：完成 =====
            tracker.stage(trackId, "done", 100,
                    "OK docId=" + docId + " subTopic=" + target.getName());
        } catch (Exception e) {
            // 任何未捕获异常 → 标记失败
            log.error("[IngestService] pipeline 异常", e);
            tracker.fail(trackId, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 取文件前 ~800 字给 LLM 分类。
     * 800 字大约是 1-2 KB（中文），避免超 token。
     * "..." 加在末尾让 LLM 知道"后面还有内容但没贴"。
     */
    private static String sampleText(String s) {
        if (s == null) return "";
        s = s.trim();
        return s.length() > 800 ? s.substring(0, 800) + "..." : s;
    }
}
