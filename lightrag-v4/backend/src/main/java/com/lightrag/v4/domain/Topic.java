package com.lightrag.v4.domain;

/*
 * ============================================================================
 * Topic —— 主题表对应的实体类
 * ============================================================================
 *
 * 这是与 H2 内存数据库的 "topic" 表一一对应的 Java 类。MyBatis-Plus 看这些
 * Lombok 注解就能自动生成 SQL（insert / selectById / updateById / ...）。
 *
 * ----------------------------------------------------------------------------
 * 几个关键概念（给初学者）
 * ----------------------------------------------------------------------------
 *
 * (1) Lombok 注解
 *     - @Data 自动生成 getter / setter / toString / equals / hashCode / 构造器
 *     - @NoArgsConstructor 自动生成无参构造器（MyBatis 反序列化需要）
 *     - @AllArgsConstructor 自动生成全字段构造器（有时手动写时方便）
 *
 *     装上 lombok 插件 + 在 build.gradle 加
 *         annotationProcessor 'org.projectlombok:lombok:1.18.34'
 *         compileOnly        'org.projectlombok:lombok:1.18.34'
 *     编译器才认这些注解。
 *
 * (2) MyBatis-Plus 注解
 *     - @TableName("topic") —— 显式告诉 MP 这个类映射到 "topic" 表
 *     - @TableId(type = IdType.ASSIGN_UUID) —— 主键由 MP 自动生成 UUID
 *         插入前无需 setId()，MP 在 SQL 阶段帮你生成。
 *     - @TableField("status") —— 这个字段映射到表里的 "status" 列
 *         （对于下划线转驼峰的字段也可以省略，但显式写出来更清楚）
 *
 * (3) H2 schema（建表 SQL）见 src/main/resources/schema.sql
 *     topic 表的设计：
 *       id              VARCHAR(36) PRIMARY KEY
 *       title           VARCHAR(255)
 *       description     CLOB
 *       status          VARCHAR(32)   -- draft / building / ready / deleted
 *       sub_topic_strategy  VARCHAR(32)   -- llm_auto / user_defined
 *       sub_topic_count INT
 *       master_merge_enabled  BOOLEAN
 *       prompt_profile  VARCHAR(64)
 *       review_required BOOLEAN
 *       created_at, updated_at, deleted_at  TIMESTAMP
 *
 * ----------------------------------------------------------------------------
 * 一个 Topic 的生命周期
 * ----------------------------------------------------------------------------
 *
 *   create topic (status=draft) —— LLM 拆分 (status=building) —— 拆分完成 (status=ready)
 *                                                                  ↓
 *                                  用户软删除 (status=deleted, deleted_at=now)
 *
 *   字段含义：
 *     - title           "苏轼《惠州一绝》与荔枝文化"
 *     - description     "围绕荔枝文化的宋诗研究专题"
 *     - sub_topic_strategy   "llm_auto" 表示自动拆，否则未来是手动指定。
 *     - sub_topic_count   自动拆完后被写入。
 *     - master_merge_enabled  V4 默认不启用 master 视图（保留字段给将来）。
 *     - prompt_profile     "general_zh" / "lychee_culture" 等抽取 prompt 模板名。
 *     - review_required    V4 暂不强制人工 review，仅记录字段。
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
 * Topic 实体（映射 H2 的 "topic" 表）。
 *
 * 关键 MyBatis-Plus 注解：
 *   - @TableName("topic")   —— 表名
 *   - @TableId(type = IdType.ASSIGN_UUID) —— MP 自动生成 UUID 主键
 *   - @TableField("status") —— 字段 → 列名（可省略自动驼峰）
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("topic")
public class Topic {

    /** 主键。MP 在 insert 时自动生成 UUID。 */
    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    /** 主题显示名。 */
    private String title;

    /** 主题说明，长文本。 */
    private String description;

    /** 状态：draft（刚建）/ building（拆子主题中）/ ready（可用）/ deleted（软删）。 */
    @TableField("status")
    private String status;

    /** 子主题拆分策略：llm_auto 表示用 LLM 自动拆。 */
    @TableField("sub_topic_strategy")
    private String subTopicStrategy;

    /** 子主题数量（拆完后被 Service 写入，前端卡片展示用）。 */
    @TableField("sub_topic_count")
    private int subTopicCount;

    /** V4 默认不启用 master 合并视图。保留字段给将来用。 */
    @TableField("master_merge_enabled")
    private boolean masterMergeEnabled;

    /** 抽取 prompt 模板名（V4 默认 "general_zh"）。 */
    @TableField("prompt_profile")
    private String promptProfile;

    /** V4 暂不强制人工 review。仅记录字段。 */
    @TableField("review_required")
    private boolean reviewRequired;

    /** 创建时间戳。 */
    @TableField("created_at")
    private Instant createdAt;

    /** 最后更新时间戳。 */
    @TableField("updated_at")
    private Instant updatedAt;

    /** 软删时间戳，未删则 null（MyBatis-Plus 逻辑删除插件也认这个字段）。 */
    @TableField("deleted_at")
    private Instant deletedAt;
}
