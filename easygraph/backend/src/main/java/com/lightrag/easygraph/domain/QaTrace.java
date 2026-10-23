// 定义当前类所属的Java包路径
package com.lightrag.easygraph.domain;

// 导入 MyBatis-Plus 注解类
// IdType：主键生成策略枚举，这里用 ASSIGN_ID 走雪花算法
import com.baomidou.mybatisplus.annotation.IdType;
// TableField：把 JSON 字符串字段显式绑定到数据库列名
import com.baomidou.mybatisplus.annotation.TableField;
// TableId：标记主键字段，并声明主键生成方式
import com.baomidou.mybatisplus.annotation.TableId;
// TableName：声明实体对应的数据库表名
import com.baomidou.mybatisplus.annotation.TableName;
// 导入 Lombok 注解类
// Data：编译期生成 getter/setter/toString/equals/hashCode
import lombok.Data;

// 导入 Java 8 时间类
// Instant：UTC 时间戳，记录这次问答的写入时刻
import java.time.Instant;

/**
 * qa_trace —— 一次问答的"图路径快照"（关键）。
 *
 * 为什么需要这张表？
 * --------------------------------------------------------------------------
 * LightRAG 内部在 Neo4j 上有完整图（entity + relation），但用户问"为什么会得到这个答案"时，
 * LLM 答案里的"AI 走过的图"无法在 LightRAG 内部留痕。壳层需要单独存一份"这次问答走了哪些
 * 节点 / 哪些关系"，作为"答案溯源"的素材。
 *
 * 调用链（完整）：
 *   1) 用户提问 → ChatController.chatStream
 *   2) 流式调 lightrag.queryStream → 拿到 entity_ids / relation_ids / references / chunks
 *   3) 流结束后调 qaTraceService.record(...) → 本表 insert 一行
 *   4) 用户点击 AI 答案旁的"📍 看 AI 走过的图"按钮 → GET /api/qa/trace/{id}/graph
 *   5) QaController 调 TopicGraphCropService.cropByQaTrace(topicId, this.trace)
 *      → 裁剪 Neo4j 子图，只保留 trace 涉及的节点 + 关系
 *   6) 前端 GraphView 用 cropByQaTrace 的 result 渲染"AI 走过的图"
 *
 * 字段说明：
 *   id              — 业务主键 "qa_xxx"
 *   conversationId  — 所属会话 id
 *   topicId         — 主题 id（多主题提问时存主主题 id）
 *   subTopicId      — 子主题 id（已不用，仅兼容旧数据；多主题过滤由 LLM 服务内部做）
 *   question        — 用户问题
 *   answer          — AI 回答（截断 65535 字符，超出会被 MySQL TEXT 截断）
 *   mode            — lightrag 模式（mix/local/global/...）
 *   entityIdsJson   — AI 答案涉及的实体名（JSON 数组，list of string）
 *   relationIdsJson — AI 答案涉及的关系（JSON 数组，list of "source|REL|target" 字符串）
 *   referenceIdsJson— LightRAG references 的 reference_id 列表（用于点开原文）
 *   chunksJson      — 命中的 chunk 列表（JSON 数组，每个元素是 chunk 详情）
 *   createdAt       — 写入时间戳
 *
 * 4 个 JSON 列都用 String 而非 List/Object 存储的原因：
 *   - MyBatis-Plus 直接处理对象嵌套比较麻烦
 *   - 用 Jackson 在 Service 层手写 toJson / parseJson 即可
 *   - 字段名后缀加 "Json" 是隐性约定，告诉"这列是 JSON 字符串，不是真的对象"
 */
// @Data 注解触发 Lombok 生成 getter/setter/toString/equals/hashCode
@Data
// @TableName 注解告诉 MyBatis-Plus 本实体映射数据库的 qa_trace 表
@TableName("qa_trace")
// 声明 QaTrace 类
public class QaTrace {

    /** 业务主键（"qa_xxx" 前缀，MP 雪花 ID 生成——不依赖数据库自增，便于流结束前就确定 id）。 */
    // @TableId 标记此字段为主键，ASSIGN_ID 策略使用雪花算法生成 ID
    @TableId(value = "id", type = IdType.ASSIGN_ID)
    // 主键 id 字段
    private String id;

    /** 所属会话 id（外键指向 conversation.id，用于按会话回溯历史问答）。 */
    // @TableField 显式映射到数据库列名 conversation_id
    @TableField("conversation_id")
    // 所属会话 id 字段
    private String conversationId;

    /** 主题 id——多主题提问时存"主主题"id，裁图时按它定位 workspace。 */
    // @TableField 显式映射到数据库列名 topic_id
    @TableField("topic_id")
    // 主题 id 字段
    private String topicId;

    /** 子主题 id（历史字段，仅兼容旧数据；多主题过滤已由 LLM 服务内部完成）。 */
    // @TableField 显式映射到数据库列名 sub_topic_id
    @TableField("sub_topic_id")
    // 子主题 id 字段
    private String subTopicId;

    /** 用户原始问题（原样落库，溯源时与答案对照）。 */
    // @TableField 显式映射到数据库列名 question
    @TableField("question")
    // 用户问题字段
    private String question;

    /** AI 回答全文；MySQL TEXT 上限 65535，超长会被静默截断。 */
    // @TableField 显式映射到数据库列名 answer
    @TableField("answer")
    // AI 回答字段
    private String answer;

    /** 本次问答用的检索模式（mix / local / global / hybrid / naive 等）。 */
    // @TableField 显式映射到数据库列名 mode
    @TableField("mode")
    // 检索模式字段
    private String mode;

    /** AI 答案涉及的实体名，JSON 数组——裁"AI 走过的图"时据此筛 Neo4j 节点。 */
    // @TableField 显式映射到数据库列名 entity_ids
    @TableField("entity_ids")
    // 实体 id 列表 JSON 字段
    private String entityIdsJson;

    /** AI 答案涉及的关系，JSON 数组，元素形如 "src|REL|tgt"——裁图时据此补节点间连边。 */
    // @TableField 显式映射到数据库列名 relation_ids
    @TableField("relation_ids")
    // 关系 id 列表 JSON 字段
    private String relationIdsJson;

    /** LightRAG references 的 reference_id 列表（JSON 数组），用于前端点开引用原文。 */
    // @TableField 显式映射到数据库列名 reference_ids
    @TableField("reference_ids")
    // 引用 id 列表 JSON 字段
    private String referenceIdsJson;

    /** 命中的 chunk 明细列表（JSON 数组），是"答案出处"的直接证据。 */
    // @TableField 显式映射到数据库列名 chunks
    @TableField("chunks")
    // chunk 列表 JSON 字段
    private String chunksJson;

    /** 写入时间戳（记录这次问答发生时刻）。 */
    // @TableField 显式映射到数据库列名 created_at
    @TableField("created_at")
    // 创建时间字段
    private Instant createdAt;
// 类定义的右花括号
}
