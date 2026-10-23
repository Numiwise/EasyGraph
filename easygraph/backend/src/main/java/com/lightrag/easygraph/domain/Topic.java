// 定义当前类所属的Java包路径
package com.lightrag.easygraph.domain;

// 文件顶部的多行注释块（说明类的设计背景和关键字段含义）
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
// @Data 注解触发 Lombok 在编译时生成 getter/setter/toString/equals/hashCode 方法
@Data
// @NoArgsConstructor 注解触发 Lombok 生成无参构造器（MyBatis-Plus 反序列化需要）
@NoArgsConstructor
// @AllArgsConstructor 注解触发 Lombok 生成全字段构造器
@AllArgsConstructor
// @TableName 注解告诉 MyBatis-Plus 本实体映射数据库的 topic 表
@TableName("topic")
// 声明 Topic 类实现 Serializable 接口，支持序列化
public class Topic implements Serializable {

    // 定义序列化版本号（Serializable 接口要求）
    private static final long serialVersionUID = 1L;

    /**
     * 主键 id。
     *
     * @TableId 标"这是主键"。
     * type = IdType.ASSIGN_UUID：insert 时让 MP 自动填 UUID（前置 "t_" 是 type 前缀字段）。
     */
    // 注：MP 3.5.7 没有 prefix 字段；3.5.9+ 才有。这里只设 type。
    // @TableId 标记此字段为主键，ASSIGN_UUID 策略让 MyBatis-Plus 自动生成 UUID
    @TableId(type = IdType.ASSIGN_UUID)
    // 主键 id 字段声明
    private String id;

    /** 主题标题（用户填的）。 */
    // @TableField 显式映射 Java 字段到数据库列名 title
    @TableField("title")
    // 主题标题字段
    private String title;

    /** 主题描述。 */
    // @TableField 显式映射到数据库列名 description
    @TableField("description")
    // 主题描述字段
    private String description;

    // @TableField 显式映射到数据库列名 icon
    @TableField("icon")
    // 主题卡片右上角徽标（LLM 在创建主题时按标题生成，缺失时前端兜底用标题首字）
    private String icon;

    /**
     * 主题状态。
     *   "draft"   - 创建后还没拆子主题
     *   "ready"   - 已拆完
     *   "building"- 抽取中
     *   "deleted" - 软删（deleted_at 也写）
     */
    // @TableField 显式映射到数据库列名 status
    @TableField("status")
    // 主题状态字段
    private String status;

    /**
     * 拆分子主题策略。
     *   "llm_auto"    - LLM 自动拆（默认）
     *   "user_defined"- 用户手动定义（本期等同 llm_auto）
     */
    // @TableField 显式映射到数据库列名 sub_topic_strategy
    @TableField("sub_topic_strategy")
    // 子主题拆分策略字段
    private String subTopicStrategy;

    /** 已拆多少个子主题（前端卡片展示用）。 */
    // @TableField 显式映射到数据库列名 sub_topic_count
    @TableField("sub_topic_count")
    // 子主题数量字段
    private Integer subTopicCount;

    /** 是否启用 master 视图合并（暂未启用，留着）。 */
    // @TableField 显式映射到数据库列名 master_merge_enabled
    @TableField("master_merge_enabled")
    // master 视图合并开关字段
    private Boolean masterMergeEnabled;

    /**
     * 抽取 prompt 模板名。
     *   "general_zh" - 中文通用
     *   将来可加："law_zh" / "med_zh" / ...
     */
    // @TableField 显式映射到数据库列名 prompt_profile
    @TableField("prompt_profile")
    // prompt 模板名称字段
    private String promptProfile;

    /**
     * 主题级抽取提示词正文（新增）。
     *
     * 用户在"主题页 → 抽取设置"里编辑它。保存时后端做两件事：
     *   1) 写库（本列），保证前端刷新后能回显；
     *   2) 落盘成 LightRAG 真正读取的文件：
     *        {LIGHTRAG_PROMPT_DIR}/entity_type/{workspace}.yml
     *      LightRAG 在 operate.py 每次抽取前按 workspace 热加载该 yml，
     *      所以改完对"后续抽取"立即生效，不需要重启 LightRAG 容器。
     *
     * 为空 = 使用 LightRAG 自带的 _default.yml（通用抽取提示词）。
     */
    // @TableField 显式映射到数据库列名 extract_prompt
    @TableField("extract_prompt")
    // 抽取提示词正文字段
    private String extractPrompt;

    /**
     * 抽取提示词的【模板】（带占位符，未填充）。
     *
     * 用户需求："关于主题抽取 prompt，应该按照 lightrag 官方示例改写，
     * 然后又有占位符，这些占位符是根据主题填。"
     *
     * 结构 = LightRAG 官方 entity_type_prompt.sample.yml 的三段式：
     *   entity_types_guidance: |        ← 这里写 {{entity_types}} 占位符
     *   entity_extraction_examples:     ← {tuple_delimiter} 等 LightRAG 占位符
     *   entity_extraction_json_examples:
     *
     * 真正给 LightRAG 读的不是这一列，而是 extract_prompt（填充后的成品）。
     * 本列只存"骨架"，便于用户反复调整结构而不动素材。
     */
    // @TableField 显式映射到数据库列名 prompt_template
    @TableField("prompt_template")
    // 抽取提示词模板字段
    private String promptTemplate;

    /**
     * 占位符素材：实体类型清单（YAML 列表文本）。
     *
     * = 用户与 LLM 在"创建主题"时共同敲定的本体，一行一个「- 类型名：说明」。
     * 填进模板的 {{entity_types}}。
     */
    // @TableField 显式映射到数据库列名 entity_types
    @TableField("entity_types")
    // 实体类型清单字段
    private String entityTypes;

    /**
     * 占位符素材：结构化主题本体 JSON。
     *
     * 形如 {"subTopics":[...],"entityTypes":[...],"relationTypes":[...],
     *       "extractionStyle":"...","language":"中文"}
     * 填进模板的 {{sub_topics}} / {{relation_types}} /
     * {{extraction_style}} / {{language}}。
     */
    // @TableField 显式映射到数据库列名 entity_types_json
    @TableField("entity_types_json")
    // 实体类型 JSON 字段
    private String entityTypesJson;

    /** 是否需要人工 review（暂未启用，留着）。 */
    // @TableField 显式映射到数据库列名 review_required
    @TableField("review_required")
    // 是否需要人工 review 字段
    private Boolean reviewRequired;

    /** 创建时间。Instant = 不可变值对象。 */
    // @TableField 显式映射到数据库列名 created_at
    @TableField("created_at")
    // 创建时间字段
    private Instant createdAt;

    /** 最后更新时间（每次 update 时自动写）。 */
    // @TableField 显式映射到数据库列名 updated_at
    @TableField("updated_at")
    // 最后更新时间字段
    private Instant updatedAt;

    /** 软删时间。null = 未删。 */
    // @TableField 显式映射到数据库列名 deleted_at
    @TableField("deleted_at")
    // 软删时间字段
    private Instant deletedAt;
// 类定义的右花括号
}
