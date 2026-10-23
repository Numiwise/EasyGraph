// 定义当前类所属的Java包路径
package com.lightrag.easygraph.domain;

// 文件顶部的多行注释块（说明 Conversation 实体的设计背景）
/*
 * ============================================================================
 * Conversation —— conversation 表的实体（通用多主题版的会话管理）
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
 * Conversation 实体（与 conversation 表对应）。
 */
// @Data 注解触发 Lombok 生成 getter/setter/toString/equals/hashCode
@Data
// @NoArgsConstructor 注解触发 Lombok 生成无参构造器
@NoArgsConstructor
// @AllArgsConstructor 注解触发 Lombok 生成全字段构造器
@AllArgsConstructor
// @TableName 注解告诉 MyBatis-Plus 本实体映射数据库的 conversation 表
@TableName("conversation")
// 声明 Conversation 类实现 Serializable 接口
public class Conversation implements Serializable {

    // 定义序列化版本号
    private static final long serialVersionUID = 1L;

    /** 主键。前缀 "cv_" 让 id 一看就知道是 conversation。 */
    // @TableId 标记此字段为主键，ASSIGN_UUID 策略自动生成 UUID
    @TableId(type = IdType.ASSIGN_UUID)
    // 主键 id 字段
    private String id;

    /** 归属主题 id。 */
    // @TableField 显式映射到数据库列名 topic_id
    @TableField("topic_id")
    // 归属主题 id 字段
    private String topicId;

    /** 归属子主题 id（NULL = 主题全部，不细分）。 */
    // @TableField 显式映射到数据库列名 sub_topic_id
    @TableField("sub_topic_id")
    // 归属子主题 id 字段
    private String subTopicId;

    /** 会话标题（用户给或自动取首问）。 */
    // @TableField 显式映射到数据库列名 title
    @TableField("title")
    // 会话标题字段
    private String title;

    /** 最近一次用的查询模式（mix / local / global / hybrid / naive / bypass / llm）。 */
    // @TableField 显式映射到数据库列名 mode
    @TableField("mode")
    // 查询模式字段
    private String mode;

    /** 最近一次的来源（lightrag / pure-llm）。 */
    // @TableField 显式映射到数据库列名 source
    @TableField("source")
    // 来源字段
    private String source;

    /** 自动摘要文本（超轮时把旧对话压成一段，给后续提问当 system 上下文）。 */
    // @TableField 显式映射到数据库列名 summary_text
    @TableField("summary_text")
    // 摘要文本字段
    private String summaryText;

    /** 摘要覆盖了多少条消息（position >= 此值的新消息保留原文，更早的已"压缩"进 summary）。 */
    // @TableField 显式映射到数据库列名 summary_msg_count
    @TableField("summary_msg_count")
    // 摘要消息数字段
    private Integer summaryMsgCount;

    /**
     * "记忆轮数"：N。超过则触发摘要。
     * 每超过 N 轮对话自动摘要一次。默认 12。
     */
    // @TableField 显式映射到数据库列名 memory_turns
    @TableField("memory_turns")
    // 记忆轮数字段
    private Integer memoryTurns;

    /** 状态：active / archived。 */
    // @TableField 显式映射到数据库列名 status
    @TableField("status")
    // 状态字段
    private String status;

    /** 创建时间。 */
    // @TableField 显式映射到数据库列名 created_at
    @TableField("created_at")
    // 创建时间字段
    private Instant createdAt;

    /** 更新时间（每写入一条 message 都会顺带刷新，用于会话列表按活跃度排序）。 */
    // @TableField 显式映射到数据库列名 updated_at
    @TableField("updated_at")
    // 更新时间字段
    private Instant updatedAt;

    /** 软删时间（非空 = 用户已删除该会话，查询时一律过滤）。 */
    // @TableField 显式映射到数据库列名 deleted_at
    @TableField("deleted_at")
    // 软删时间字段
    private Instant deletedAt;
// 类定义的右花括号
}
