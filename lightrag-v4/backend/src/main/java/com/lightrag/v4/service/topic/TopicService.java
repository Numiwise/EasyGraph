package com.lightrag.v4.service.topic;

import com.lightrag.v4.client.LlmClient;
import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.repository.mapper.SubTopicMapper;
import com.lightrag.v4.repository.mapper.TopicMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * TopicService（v1.2 持久化 + 真 LLM autoSplit）。
 *
 * - Topic / SubTopic 写 H2（MyBatis-Plus）
 * - autoSplit 优先走 langchain4j ChatLanguageModel；失败 fallback
 */
@Service
public class TopicService {

    private static final Logger log = LoggerFactory.getLogger(TopicService.class);

    private final TopicMapper topicMapper;
    private final SubTopicMapper subTopicMapper;
    private final LlmClient llmClient;

    public TopicService(TopicMapper topicMapper,
                        SubTopicMapper subTopicMapper,
                        LlmClient llmClient) {
        this.topicMapper = topicMapper;
        this.subTopicMapper = subTopicMapper;
        this.llmClient = llmClient;
    }

    @Transactional
    public Topic create(String title, String description, String strategy) {
        Topic t = new Topic();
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

        topicMapper.insert(t);

        if ("llm_auto".equals(t.getSubTopicStrategy())) {
            autoSplitWithLlm(t);
        }

        // 重新拉一次拿到最终 ID 与更新时间
        return topicMapper.selectById(t.getId());
    }

    /**
     * 自动拆子主题（langchain4j LLM 优先，失败 fallback）。
     * 每次拆完同步更新 Topic.sub_topic_count + status。
     */
    @Transactional
    public void autoSplitWithLlm(Topic t) {
        List<Map<String, String>> llmResult;
        try {
            llmResult = llmClient.splitSubTopics(t.getTitle(), t.getDescription());
        } catch (Exception e) {
            log.warn("[TopicService] LLM 调用异常，走 fallback: {}", e.getMessage());
            llmResult = llmClient.fallbackSubTopics(t.getTitle());
        }

        for (int i = 0; i < llmResult.size(); i++) {
            Map<String, String> seg = llmResult.get(i);
            String nm = trim(seg.get("name"));
            String desc = trim(seg.get("description"));
            if (nm.isEmpty()) nm = "子主题" + (i + 1);

            SubTopic st = new SubTopic();
            st.setTopicId(t.getId());
            st.setName(nm);
            st.setDescription(desc);
            st.setOrderIdx(i);
            st.setLightragInstanceId("g0" + (i + 1) + "_" + t.getId());
            st.setNeo4jLabel("g0" + (i + 1) + "_" + t.getId());
            st.setStatus("pending");
            st.setCreatedAt(Instant.now());
            st.setUpdatedAt(Instant.now());
            subTopicMapper.insert(st);
        }
        t.setSubTopicCount(llmResult.size());
        t.setStatus("ready");
        t.setUpdatedAt(Instant.now());
        topicMapper.updateById(t);
    }

    public List<Topic> listAll() {
        List<Topic> all = topicMapper.selectList(null);
        return all.stream()
                .sorted(Comparator.comparing(Topic::getCreatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                .toList();
    }

    public Topic findById(String id) {
        return topicMapper.selectById(id);
    }

    public List<SubTopic> findSubTopicsByTopicId(String topicId) {
        return subTopicMapper.selectByTopicId(topicId);
    }

    @Transactional
    public boolean softDelete(String id) {
        Topic t = topicMapper.selectById(id);
        if (t == null) return false;
        Topic upd = new Topic();
        upd.setId(id);
        upd.setStatus("deleted");
        upd.setUpdatedAt(Instant.now());
        upd.setDeletedAt(Instant.now());
        topicMapper.updateById(upd);
        return true;
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
