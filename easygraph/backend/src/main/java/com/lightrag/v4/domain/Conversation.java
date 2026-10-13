package com.lightrag.v4.domain;

/*
 * ============================================================================
 * Conversation —— conversation 表的实体（V4 通用多主题版的会话管理）
 * ============================================================================
 *
 * 一句话：一个"用户会话" = 一条连续的多轮问答。
 *
 * 设计要点：
 *   - 服务端持久化（不再 localStorage），跨设备可看
 *   - 按 topic 隔离（不主题的会话互不影响）
 *   - 可指定 sub_topic（更精细的隔离）
 *   - "记忆轮数" memory_lens：超过此数自动摘要前文（LLM 压缩），省 token
 *
 * 与 message 的关系：
 *   conversation 1 — N message
 *   message.position 决定会话内的顺序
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

import java.io.Serializable;
import java.time.Instant;

/**
 * Conversation 实体（与 conversation 表对应）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("conversation")
public class Conversation implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键。前缀 "cv_" 让 id 一看就知道是 conversation。 */
    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    /** 归属主题 id。 */
    @TableField("topic_id")
    private String topicId;

    /** 归属子主题 id（NULL = 主题全部，不细分）。 */
    @TableField("sub_topic_id")
    private String subTopicId;

    /** 会话标题（用户给或自动取首问）。 */
    @TableField("title")
    private String title;

    /** 最近一次用的查询模式（mix / local / global / hybrid / naive / bypass / llm）。 */
    @TableField("mode")
    private String mode;

    /** 最近一次的来源（lightrag / pure-llm）。 */
    @TableField("source")
    private String source;

    /** 自动摘要文本（超轮时把旧对话压成一段，给后续提问当 system 上下文）。 */
    @TableField("summary_text")
    private String summaryText;

    /** 摘要覆盖了多少条消息（position >= 此值的新消息保留原文，更早的已"压缩"进 summary）。 */
    @TableField("summary_msg_count")
    private Integer summaryMsgCount;

    /**
     * "记忆轮数"：N。超过则触发摘要。
     * 每超过 N 轮对话自动摘要一次。默认 12。
     */
    @TableField("memory_turns")
    private Integer memoryTurns;

    /** 状态：active / archived。 */
    @TableField("status")
    private String status;

    @TableField("created_at")
    private Instant createdAt;

    @TableField("updated_at")
    private Instant updatedAt;

    @TableField("deleted_at")
    private Instant deletedAt;
}