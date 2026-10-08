package com.lightrag.v4.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;

import java.time.Instant;

/**
 * SubTopic 持久化实体。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("sub_topic")
public class SubTopic {

    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    @TableField("topic_id")
    private String topicId;

    private String name;
    private String description;

    @TableField("order_idx")
    private int orderIdx;

    @TableField("lightrag_instance_id")
    private String lightragInstanceId;

    @TableField("neo4j_label")
    private String neo4jLabel;

    private String status;

    @TableField("prompt_profile")
    private String promptProfile;

    @TableField("finalized_at")
    private Instant finalizedAt;

    @TableField("created_at")
    private Instant createdAt;

    @TableField("updated_at")
    private Instant updatedAt;
}