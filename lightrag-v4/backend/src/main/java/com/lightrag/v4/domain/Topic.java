package com.lightrag.v4.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.TableField;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;

import java.time.Instant;

/**
 * Topic 持久化实体（v1.0：H2 + MyBatis-Plus）。
 *
 * 子话题用 v_sub_topic 表结构（sub_topics 表保留、之后拆分）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("topic")
public class Topic {

    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    private String title;
    private String description;

    @TableField("status")
    private String status;                 // draft / building / ready / deleted

    @TableField("sub_topic_strategy")
    private String subTopicStrategy;       // user_defined / llm_auto

    @TableField("sub_topic_count")
    private int subTopicCount;

    @TableField("master_merge_enabled")
    private boolean masterMergeEnabled;

    @TableField("prompt_profile")
    private String promptProfile;

    @TableField("review_required")
    private boolean reviewRequired;

    @TableField("created_at")
    private Instant createdAt;

    @TableField("updated_at")
    private Instant updatedAt;

    @TableField("deleted_at")
    private Instant deletedAt;
}