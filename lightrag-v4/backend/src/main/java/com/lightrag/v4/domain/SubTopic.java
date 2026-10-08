package com.lightrag.v4.domain;

/*
 * ============================================================================
 * SubTopic —— 子主题实体
 * ============================================================================
 *
 * 一个 Topic 被 LLM 拆成多个 SubTopic，每个 SubTopic 绑：
 *   - 一个 neo4j_label（g01_xxx / g02_xxx ...）—— Neo4j 图谱按这个 label 分
 *   - 一个 lightragInstanceId（LightRAG Docker 容器名）
 *   - 一个 status（pending → extracted）
 *
 * SubTopic 是 V4 的"最小业务单元"：
 *   当用户上传一份文件时，IngestService 会先用 LLM 判断它属于哪个 sub_topic，
 *   然后推到对应 LightRAG 容器做实体抽取。
 *
 * ----------------------------------------------------------------------------
 * 字段解释
 * ----------------------------------------------------------------------------
 *
 *   id                      主键 UUID
 *   topicId                 父 topic 的 id（FK，逻辑外键）
 *   name                    "苏轼贬谪惠州" 这种
 *   description             LLM 给出的子主题说明
 *   orderIdx                0,1,2,3... 给前端列表排序用
 *   lightragInstanceId      容器名（g0X_<topicId>），provision 时按这个起容器
 *   neo4jLabel              Neo4j label（g0X_<topicId>），后续 Neo4j 写入用
 *   status                  "pending"（未起容器） / "extracted"（已抽取过至少一文件）
 *   promptProfile           抽取模板（继承自父 topic）
 *   finalizedAt             子主题"锁死"时间戳（一旦 finalize 就不能再合并/拆分）
 *                           V4 暂未用 final 机制，但字段先留好
 *   createdAt / updatedAt   时间戳
 *
 * ============================================================================
 */

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 子主题实体（映射 H2 "sub_topic" 表）。
 *
 * 一个 Topic 拥有 N 个 SubTopic。每个 SubTopic 都对应一个独立的 LightRAG 容器
 * 和 Neo4j label，文件上传时 LLM 会自动判断归到哪个 sub_topic。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("sub_topic")
public class SubTopic {

    /** 主键 UUID。 */
    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    /** 父主题 id（来自 topic.id）。 */
    @TableField("topic_id")
    private String topicId;

    /** 子主题名，比如 "苏轼贬谪惠州"。 */
    private String name;

    /** LLM 自动生成的一段说明（简短描述）。 */
    private String description;

    /** 排序字段，0-based。前面一行 / 卡片位置用。 */
    @TableField("order_idx")
    private int orderIdx;

    /** LightRAG 容器名约定：g0X_<topicId>，docker-java provision 时按这个起。 */
    @TableField("lightrag_instance_id")
    private String lightragInstanceId;

    /** Neo4j label 约定：g0X_<topicId>，Neo4jClient 写入实体时挂这个 label。 */
    @TableField("neo4j_label")
    private String neo4jLabel;

    /** 状态：pending（刚建，还没起容器）/ extracted（已上传过文件，LightRAG 抽过实体）。 */
    private String status;

    /** 抽取 prompt 模板（默认继承父 topic）。 */
    @TableField("prompt_profile")
    private String promptProfile;

    /** 子主题锁死时间戳（V4 当前未启用 final 化但字段保留）。 */
    @TableField("finalized_at")
    private Instant finalizedAt;

    @TableField("created_at")
    private Instant createdAt;

    @TableField("updated_at")
    private Instant updatedAt;
}
