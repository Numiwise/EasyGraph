// 定义当前类所属的Java包路径
package com.lightrag.easygraph.domain;

// 文件顶部的多行注释块（说明 Message 实体的设计背景）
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

// 导入 MyBatis-Plus 注解类
// IdType：主键生成策略枚举，这里用 ASSIGN_UUID 让框架生成 UUID 字符串
import com.baomidou.mybatisplus.annotation.IdType;
// TableField：把 Java 字段显式绑定到数据库列名，避免命名风格差异导致映射失败
import com.baomidou.mybatisplus.annotation.TableField;
// TableId：标记主键字段，并声明主键生成方式
import com.baomidou.mybatisplus.annotation.TableId;
// TableName：声明实体对应的数据库表名，BaseMapper 的增删改查据此拼 SQL
import com.baomidou.mybatisplus.annotation.TableName;
// 导入 Lombok 注解类
// AllArgsConstructor：编译期生成全字段构造器
import lombok.AllArgsConstructor;
// Data：编译期生成 getter/setter/toString/equals/hashCode
import lombok.Data;
// NoArgsConstructor：编译期生成无参构造器，供 MyBatis 反射使用
import lombok.NoArgsConstructor;

// 导入 Java 标准库
// Serializable：标记本类可序列化，便于缓存与传输
import java.io.Serializable;
// Instant：UTC 时间戳，与数据库 timestamp 列对应
import java.time.Instant;

/**
 * Message 实体（与 message 表对应）。
 */
// @Data 注解触发 Lombok 生成 getter/setter/toString/equals/hashCode
@Data
// @NoArgsConstructor 注解触发 Lombok 生成无参构造器
@NoArgsConstructor
// @AllArgsConstructor 注解触发 Lombok 生成全字段构造器
@AllArgsConstructor
// @TableName 注解告诉 MyBatis-Plus 本实体映射数据库的 message 表
@TableName("message")
// 声明 Message 类实现 Serializable 接口
public class Message implements Serializable {

    // 定义序列化版本号
    private static final long serialVersionUID = 1L;

    /** 主键。前缀 "msg_"。 */
    // @TableId 标记此字段为主键，ASSIGN_UUID 策略自动生成 UUID
    @TableId(type = IdType.ASSIGN_UUID)
    // 主键 id 字段
    private String id;

    /** 所属 conversation id。 */
    // @TableField 显式映射到数据库列名 conversation_id
    @TableField("conversation_id")
    // 所属会话 id 字段
    private String conversationId;

    /** 角色：user / ai / system。 */
    // @TableField 显式映射到数据库列名 role
    @TableField("role")
    // 角色字段
    private String role;

    /** 纯文本内容（必须非空，最常用）。 */
    // @TableField 显式映射到数据库列名 content_text
    @TableField("content_text")
    // 纯文本内容字段
    private String contentText;

    /** 渲染后的 markdown html（前端 v-html 用；可空）。 */
    // @TableField 显式映射到数据库列名 content_html
    @TableField("content_html")
    // HTML 内容字段
    private String contentHtml;

    /** 此条消息用的查询模式（仅 ai）。 */
    // @TableField 显式映射到数据库列名 mode
    @TableField("mode")
    // 查询模式字段
    private String mode;

    /** 通道来源（仅 ai）：lightrag / pure-llm。 */
    // @TableField 显式映射到数据库列名 source
    @TableField("source")
    // 来源字段
    private String source;

    /** 引用文档列表的 JSON 字符串（仅 ai 消息有；可空）。 */
    // @TableField 显式映射到数据库列名 refs_json
    @TableField("refs_json")
    // 引用 JSON 字段
    private String refsJson;

    /** 会话内顺序（0-based）。 */
    // @TableField 显式映射到数据库列名 position
    @TableField("position")
    // 位置字段
    private Integer position;

    /** 创建时间（即该条消息的发生时刻）。 */
    // @TableField 显式映射到数据库列名 created_at
    @TableField("created_at")
    // 创建时间字段
    private Instant createdAt;

    /** 软删时间（非空 = 已随会话删除，查询时过滤）。 */
    // @TableField 显式映射到数据库列名 deleted_at
    @TableField("deleted_at")
    // 软删时间字段
    private Instant deletedAt;
// 类定义的右花括号
}
