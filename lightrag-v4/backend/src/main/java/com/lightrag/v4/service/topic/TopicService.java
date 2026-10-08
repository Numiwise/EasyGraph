package com.lightrag.v4.service.topic;

import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.Topic;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TopicService（v1.0 内存版 — 演示用，正式版替换为 MyBatis-Plus + MySQL）。
 *
 * 职责：
 *   1) 创建 topic（默认 llm_auto 路径）
 *   2) 自动生成 sub_topics（stub：模拟 LLM 输出，实际版接 langchain4j）
 *   3) finalize 子主题（锁定 final_at）
 *   4) 列表 / 详情 / 软删除
 */
@Service
public class TopicService {

    private final Map<String, Topic> topics = new ConcurrentHashMap<>();

    public Topic create(String title, String description, String strategy) {
        String id = "t_" + UUID.randomUUID().toString().substring(0, 8);
        Topic t = new Topic();
        t.setId(id);
        t.setTitle(title);
        t.setDescription(description);
        t.setStatus("draft");
        t.setSubTopicStrategy(strategy != null ? strategy : "llm_auto");
        t.setSubTopicCount(0);
        t.setMasterMergeEnabled(true);
        t.setPromptProfile("general_zh");
        t.setReviewRequired(true);
        t.setCreatedAt(Instant.now());
        t.setUpdatedAt(Instant.now());

        if ("llm_auto".equals(t.getSubTopicStrategy())) {
            // stub：实际版调 LLM
            autoSplitStub(t);
        }
        topics.put(id, t);
        return t;
    }

    /** LLM 自动定子主题（stub：固定 4 个示例）。 */
    private void autoSplitStub(Topic t) {
        String[][] samples = {
            {"背景与起源", "这个主题的形成背景、起源、发展"},
            {"核心要素", "三条"},
            {"应用与影响", "三条"},
            {"延伸与展望", "三条"}
        };
        for (int i = 0; i < samples.length; i++) {
            String sid = "sub_" + UUID.randomUUID().toString().substring(0, 6);
            String gLabel = "g0" + (i + 1) + "_" + t.getId();
            SubTopic st = new SubTopic(sid, t.getId(), samples[i][0], samples[i][1],
                    i, gLabel, gLabel, "pending", null, Instant.now());
            t.getSubTopics().add(st);
        }
        t.setSubTopicCount(t.getSubTopics().size());
        t.setStatus("ready");
    }

    public List<Topic> listAll() {
        return topics.values().stream()
                .sorted(Comparator.comparing(Topic::getCreatedAt).reversed())
                .toList();
    }

    public Optional<Topic> findById(String id) {
        return Optional.ofNullable(topics.get(id));
    }

    public boolean softDelete(String id) {
        Topic t = topics.get(id);
        if (t == null) return false;
        t.setStatus("deleted");
        t.setUpdatedAt(Instant.now());
        return true;
    }

    /** 演示用，添加一个 sub_topic 到已存在 topic。 */
    public Topic addSubTopic(String topicId, String name, String description) {
        Topic t = topics.get(topicId);
        if (t == null) return null;
        // 自动 finalize（演示版）：一旦添加 sub_topic 就锁定整个 topic
        int idx = t.getSubTopics().size() + 1;
        String sid = "sub_" + UUID.randomUUID().toString().substring(0, 6);
        String gLabel = "g0" + idx + "_" + t.getId();
        SubTopic st = new SubTopic(sid, t.getId(), name, description,
                idx, gLabel, gLabel, "pending", null, Instant.now());
        t.getSubTopics().add(st);
        t.setSubTopicCount(t.getSubTopics().size());
        t.setUpdatedAt(Instant.now());
        return t;
    }
}