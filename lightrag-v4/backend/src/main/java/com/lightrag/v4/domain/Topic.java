package com.lightrag.v4.domain;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Topic 领域对象（v1.0 内存版 — 之后迁 MyBatis-Plus 持久化到 MySQL）。
 *
 * 不变量：
 *   - sub_topics 在 finalize_at == null 之前可增删改；之后锁定
 *   - sub_topic_count 在 finalize 后立即可锁（修改走 sub_topic_policy 字段）
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Topic {

    private String id;
    private String title;
    private String description;
    private String status;                  // draft / building / ready / deleted
    private String subTopicStrategy;        // user_defined / llm_auto
    private int subTopicCount;
    private boolean masterMergeEnabled;
    private String promptProfile;
    private boolean reviewRequired;
    private Instant createdAt;
    private Instant updatedAt;
    private List<SubTopic> subTopics = new ArrayList<>();
}