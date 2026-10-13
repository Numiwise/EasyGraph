package com.lightrag.v4.domain;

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
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("sub_topic")
public class SubTopic implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键。前缀 "st_" 让 id 一看就知道是 sub_topic。 */
    // 注：MP 3.5.7 没有 prefix 字段；3.5.9+ 才有。这里只设 type。
    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    /** 父主题 id（指向 topic.id）。 */
    @TableField("topic_id")
    private String topicId;

    /** 子主题名（LLM 拆出来的，比如"苏轼《惠州一绝》原文解析"）。 */
    @TableField("name")
    private String name;

    /** 子主题描述。 */
    @TableField("description")
    private String description;

    /** 排序号（0..N-1）。前端按这个排序。 */
    @TableField("order_idx")
    private Integer orderIdx;

    /**
     * LightRAG 实例 id。
     * 约定：g01_<topicId> / g02_<topicId> / ...
     * EasyGraph demo 里直接当容器名用（v4-lightrag-<lightragInstanceId>）。
     */
    @TableField("lightrag_instance_id")
    private String lightragInstanceId;

    /** Neo4j label（= lightragInstanceId）。Neo4j 上按这个分库。 */
    @TableField("neo4j_label")
    private String neo4jLabel;

    /**
     * 状态。
     *   "pending"      - 等用户起容器
     *   "provisioning" - docker-java 拉容器中
     *   "ready"        - 容器跑起来了
     *   "extracted"    - 已有文件被抽取
     *   "failed"       - 起容器失败
     */
    @TableField("status")
    private String status;

    /** 最后更新时间。 */
    @TableField("updated_at")
    private Instant updatedAt;

    /** 软删时间（暂未启用）。 */
    @TableField("deleted_at")
    private Instant deletedAt;
}
