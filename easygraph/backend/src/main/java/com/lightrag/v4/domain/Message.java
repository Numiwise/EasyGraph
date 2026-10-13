package com.lightrag.v4.domain;

/*
 * ============================================================================
 * Message —— message 表的实体（EasyGraph 会话记忆系统的"消息"原子）
 * ============================================================================
 *
 * 一句话：会话内的一条消息（用户问 / AI 答 / 系统提示）。
 *
 * 字段语义：
 *   role               user / ai / system
 *   content_text       纯文本（最常见，最重要）
 *   content_html       渲染后的 markdown html（前端 v-html 用；可空）
 *   mode               此条消息用的查询模式（仅 ai 消息）
 *   source             通道来源：lightrag / pure-llm（仅 ai 消息）
 *   refs_json          引用文档的元信息（[1][2][3]，JSON 字符串）
 *   position           会话内的顺序（0-based，由服务端分配）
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
 * Message 实体（与 message 表对应）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("message")
public class Message implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键。前缀 "msg_"。 */
    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    /** 所属 conversation id。 */
    @TableField("conversation_id")
    private String conversationId;

    /** 角色：user / ai / system。 */
    @TableField("role")
    private String role;

    /** 纯文本内容（必须非空，最常用）。 */
    @TableField("content_text")
    private String contentText;

    /** 渲染后的 markdown html（前端 v-html 用；可空）。 */
    @TableField("content_html")
    private String contentHtml;

    /** 此条消息用的查询模式（仅 ai）。 */
    @TableField("mode")
    private String mode;

    /** 通道来源（仅 ai）：lightrag / pure-llm。 */
    @TableField("source")
    private String source;

    /** 引用文档列表的 JSON 字符串（仅 ai 消息有；可空）。 */
    @TableField("refs_json")
    private String refsJson;

    /** 会话内顺序（0-based）。 */
    @TableField("position")
    private Integer position;

    @TableField("created_at")
    private Instant createdAt;

    @TableField("deleted_at")
    private Instant deletedAt;
}