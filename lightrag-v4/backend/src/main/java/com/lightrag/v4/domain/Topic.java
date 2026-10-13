package com.lightrag.v4.domain;

/*
 * ============================================================================
 * Topic —— 主题表（topic）对应的实体类
 * ============================================================================
 *
 * 一句话：本类 = 数据库 topic 表 = MyBatis-Plus "ORM" 自动映射。
 *
 * 谁 new 它？
 *   - TopicService.create() / autoSplitWithLlm() —— 写入数据库
 *   - TopicController.list() / get()           —— 读出来给前端
 *
 * 它对应的数据库表：
 *   CREATE TABLE topic ( id, title, description, status, sub_topic_strategy, sub_topic_count, master_merge_enabled, prompt_profile, review_required, created_at, updated_at, deleted_at, status )
 *
 * 关键概念（给初学者看）
 *
 * (1) MyBatis-Plus
 *     自动生成的 SQL mapper。本类只标"字段 → 列"映射，所有 CRUD 方法都不用写。
 *     比如 topicMapper.insert(t) 自动跑 INSERT INTO topic (...) VALUES (...)；
 *     topicMapper.selectById(id) 自动跑 SELECT * FROM topic WHERE id=?。
 *
 * (2) Lombok
 *     Java 库：通过注解自动生成样板代码。
 *     - @Data           = 自动生成 getter/setter/equals/hashCode/toString
 *     - @NoArgsConstructor = 自动生成无参构造器（MyBatis-Plus 反序列化需要）
 *     - @AllArgsConstructor = 自动生成全字段构造器
 *     编译时生成（运行时只多几个方法）。
 *
 * (3) @TableName("topic")
 *     告诉 MyBatis-Plus：本实体映射的表叫 "topic"。
 *     默认是类名小写（= topic），显式写更清晰。
 *
 * (4) @TableId(type = IdType.ASSIGN_UUID)
 *     主键字段。IdType.ASSIGN_UUID 让 MyBatis-Plus 在 insert 时自动填 UUID
 *     （形如 t_4d5e...；前缀 "t_" 是自定义的）。
 *     H2 兼容 MODE=MySQL 才支持 default ... UUID() 这种 SQL 函数。
 *
 * (5) @TableField("sub_topic_count")
 *     字段名映射：Java 的 subTopicCount 字段 → DB 的 sub_topic_count 列。
 *     默认驼峰转下划线；写不写都行。这里显式写是为了"读起来对应清楚"。
 *
 * (6) transient（java 关键字）
 *     不参与序列化。本类没用到，给将来扩展留个提示。
 *
 * ============================================================================
 */

// IdType —— MyBatis-Plus 主键策略枚举（ASSIGN_UUID / AUTO / INPUT 等）
import com.baomidou.mybatisplus.annotation.IdType;
// TableField —— 标记实体字段对应的数据库列名（字段名 ≠ 列名时显式声明）
import com.baomidou.mybatisplus.annotation.TableField;
// TableId —— 标记实体主键字段（可指定生成策略）
import com.baomidou.mybatisplus.annotation.TableId;
// TableName —— 标记实体对应的数据库表名（@TableName("topic")）
import com.baomidou.mybatisplus.annotation.TableName;
// AllArgsConstructor —— Lombok 注解，编译期生成"全字段构造器"
import lombok.AllArgsConstructor;
// Data —— Lombok 注解，编译期生成 getter/setter/toString/equals/hashCode
import lombok.Data;
// NoArgsConstructor —— Lombok 注解，编译期生成"无参构造器"
import lombok.NoArgsConstructor;

// Serializable —— Java 序列化接口（实体类惯例实现，跨进程传递也要）
import java.io.Serializable;
// Instant —— Java 8 时间戳（写入 createdAt / updatedAt 字段）
import java.time.Instant;

/**
 * Topic 实体（映射数据库 topic 表）。
 *
 * Lombok @Data 自动生成：
 *   - getId() / setId(id) ... 共 14 对 getter/setter
 *   - equals(Object) / hashCode() —— 按所有字段比较
 *   - toString() —— 形如 "Topic(id=..., title=..., ...)"
 *
 * MyBatis-Plus 看到 @TableName("topic") 就知道 CRUD 用哪张表。
 */
@Data
@NoArgsConstructor          // 自动生成 public Topic() {}
@AllArgsConstructor         // 自动生成 public Topic(全部 14 个字段) {}
@TableName("topic")
public class Topic implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 主键 id。
     *
     * @TableId 标"这是主键"。
     * type = IdType.ASSIGN_UUID：insert 时让 MP 自动填 UUID（前置 "t_" 是 type 前缀字段）。
     */
    // 注：MP 3.5.7 没有 prefix 字段；3.5.9+ 才有。这里只设 type。
    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    /** 主题标题（用户填的）。 */
    @TableField("title")
    private String title;

    /** 主题描述。 */
    @TableField("description")
    private String description;

    /**
     * 主题状态。
     *   "draft"   - 创建后还没拆子主题
     *   "ready"   - 已拆完
     *   "building"- 抽取中
     *   "deleted" - 软删（deleted_at 也写）
     */
    @TableField("status")
    private String status;

    /**
     * 拆分子主题策略。
     *   "llm_auto"    - LLM 自动拆（默认）
     *   "user_defined"- 用户手动定义（本期等同 llm_auto）
     */
    @TableField("sub_topic_strategy")
    private String subTopicStrategy;

    /** 已拆多少个子主题（前端卡片展示用）。 */
    @TableField("sub_topic_count")
    private Integer subTopicCount;

    /** 是否启用 master 视图合并（V4 暂未启用，留着）。 */
    @TableField("master_merge_enabled")
    private Boolean masterMergeEnabled;

    /**
     * 抽取 prompt 模板名。
     *   "general_zh" - 中文通用
     *   将来可加："law_zh" / "med_zh" / ...
     */
    @TableField("prompt_profile")
    private String promptProfile;

    /** 是否需要人工 review（V4 暂未启用，留着）。 */
    @TableField("review_required")
    private Boolean reviewRequired;

    /** 创建时间。Instant = 不可变值对象。 */
    @TableField("created_at")
    private Instant createdAt;

    /** 最后更新时间（每次 update 时自动写）。 */
    @TableField("updated_at")
    private Instant updatedAt;

    /** 软删时间。null = 未删。 */
    @TableField("deleted_at")
    private Instant deletedAt;
}
