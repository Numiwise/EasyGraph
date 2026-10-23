// 定义当前类所属的Java包路径
package com.lightrag.easygraph.domain;

// 文件顶部的多行注释块（说明子主题实体的设计背景）
/*
 * ============================================================================
 * SubTopic —— 子主题表（sub_topic）对应的实体类
 * ============================================================================
 *
 * 一句话：本类 = 数据库 sub_topic 表的实体。每个 topic 可拆出 3-6 个 SubTopic。
 *
 * 关键字段：
 *   topicId             - 父主题 id
 *   orderIdx            - 子主题的"第几个"
 *   lightragInstanceId  - LightRAG 容器实例 id（"g01_<topicId>"）
 *   neo4jLabel          - Neo4j label（= lightragInstanceId）
 *   status              - pending / provisioning / ready / extracted
 *
 * ============================================================================
 */

// IdType —— MyBatis-Plus 主键策略枚举
import com.baomidou.mybatisplus.annotation.IdType;
// TableField —— 标记实体字段对应的数据库列名
import com.baomidou.mybatisplus.annotation.TableField;
// TableId —— 标记实体主键字段
import com.baomidou.mybatisplus.annotation.TableId;
// TableName —— 标记实体对应的数据库表名（@TableName("sub_topic")）
import com.baomidou.mybatisplus.annotation.TableName;
// AllArgsConstructor —— Lombok 注解，编译期生成"全字段构造器"
import lombok.AllArgsConstructor;
// Data —— Lombok 注解，编译期生成 getter/setter/toString/equals/hashCode
import lombok.Data;
// NoArgsConstructor —— Lombok 注解，编译期生成"无参构造器"
import lombok.NoArgsConstructor;

// Serializable —— Java 序列化接口
import java.io.Serializable;
// Instant —— Java 8 时间戳（写入 createdAt / updatedAt 字段）
import java.time.Instant;

/**
 * SubTopic 实体（映射数据库 sub_topic 表）。
 *
 * 每个 topic 可拆出 3-6 个 SubTopic，每个绑定一个独立 LightRAG 容器。
 */
// @Data 注解触发 Lombok 生成 getter/setter/toString/equals/hashCode
@Data
// @NoArgsConstructor 注解触发 Lombok 生成无参构造器
@NoArgsConstructor
// @AllArgsConstructor 注解触发 Lombok 生成全字段构造器
@AllArgsConstructor
// @TableName 注解告诉 MyBatis-Plus 本实体映射数据库的 sub_topic 表
@TableName("sub_topic")
// 声明 SubTopic 类实现 Serializable 接口
public class SubTopic implements Serializable {

    // 定义序列化版本号
    private static final long serialVersionUID = 1L;

    /** 主键。前缀 "st_" 让 id 一看就知道是 sub_topic。 */
    // 注：MP 3.5.7 没有 prefix 字段；3.5.9+ 才有。这里只设 type。
    // @TableId 标记此字段为主键，ASSIGN_UUID 策略自动生成 UUID
    @TableId(type = IdType.ASSIGN_UUID)
    // 主键 id 字段
    private String id;

    /** 父主题 id（指向 topic.id）。 */
    // @TableField 显式映射到数据库列名 topic_id
    @TableField("topic_id")
    // 父主题 id 字段
    private String topicId;

    /** 子主题名（LLM 拆出来的，比如"苏轼《惠州一绝》原文解析"）。 */
    // @TableField 显式映射到数据库列名 name
    @TableField("name")
    // 子主题名字段
    private String name;

    /** 子主题描述。 */
    // @TableField 显式映射到数据库列名 description
    @TableField("description")
    // 子主题描述字段
    private String description;

    /** 排序号（0..N-1）。前端按这个排序。 */
    // @TableField 显式映射到数据库列名 order_idx
    @TableField("order_idx")
    // 排序号字段
    private Integer orderIdx;

    /**
     * LightRAG 实例 id。
     * 约定：g01_<topicId> / g02_<topicId> / ...
     * EasyGraph demo 里直接当容器名用（easygraph-lightrag-<lightragInstanceId>）。
     */
    // @TableField 显式映射到数据库列名 lightrag_instance_id
    @TableField("lightrag_instance_id")
    // LightRAG 实例 id 字段
    private String lightragInstanceId;

    /** Neo4j label（= lightragInstanceId）。Neo4j 上按这个分库。 */
    // @TableField 显式映射到数据库列名 neo4j_label
    @TableField("neo4j_label")
    // Neo4j label 字段
    private String neo4jLabel;

    /**
     * 状态（历史字段）。
     *
     * 单 LightRAG 方案下子主题不再独占容器，建子主题时只写 "pending"，
     * 之后没有代码再改写它；容器编排相关的 "provisioning" / "ready" 已随编排器一起删除。
     * 前端不读这个字段（子主题是否可用只看它是否存在于 sub_topic 表）。
     */
    // @TableField 显式映射到数据库列名 status
    @TableField("status")
    // 状态字段
    private String status;

    /**
     * 是否系统内置子主题（用户需求："每个主题创建时，必须有个其他的子主题"）。
     *
     * true  = 系统兜底子主题（名字恒为「其他」）：每个主题必有且仅有一个，
     *         不受 LLM 拆分结果和用户自定义影响，也不能被改名 / 删除 / 数量调整掉。
     *         文档上传时若用户不指定（或 AI 无法判定），一律归到它，
     *         保证 topic_file.sub_topic_id 永不为空（否则该文档在所有子图里都看不到）。
     * false = 普通子主题（LLM 拆出来的 / 用户手动加的），可改名可删。
     *
     * 用布尔列而不是靠名字判断：用户可能把名字改成别的，光看 name='其他' 就失效了。
     */
    // @TableField 显式映射到数据库列名 is_system
    @TableField("is_system")
    // 是否系统内置子主题字段
    private Boolean isSystem;

    /**
     * 卡片右上角徽标（用户需求："这个字不应写死，而是 LLM 根据子主题来定，
     * 应该在主题创建环节搞好"）。
     *
     * 值由 LLM 在创建主题 / 拆子主题时产出，约定是**一个汉字或一个 emoji**。
     * 存库而不是每次渲染现算的原因：徽标要和子主题一样稳定、可 PATCH、可导出，
     * 而且"创建环节定一次"本身就是需求。
     *
     * 允许为空（存量数据 / LLM 没给）：前端此时回退到"按 id 哈希轮转"的兜底字。
     */
    // @TableField 显式映射到数据库列名 icon
    @TableField("icon")
    // 徽标字段
    private String icon;

    /** 最后更新时间。 */
    // @TableField 显式映射到数据库列名 updated_at
    @TableField("updated_at")
    // 最后更新时间字段
    private Instant updatedAt;

    /** 软删时间（暂未启用）。 */
    // @TableField 显式映射到数据库列名 deleted_at
    @TableField("deleted_at")
    // 软删时间字段
    private Instant deletedAt;
// 类定义的右花括号
}
