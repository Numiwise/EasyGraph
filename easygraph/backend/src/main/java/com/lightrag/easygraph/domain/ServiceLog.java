// 定义当前类所属的Java包路径
package com.lightrag.easygraph.domain;

// 导入 MyBatis-Plus 注解类
// IdType：主键生成策略枚举，这里用 AUTO 走数据库自增
import com.baomidou.mybatisplus.annotation.IdType;
// TableId：标记主键字段，并声明主键生成方式
import com.baomidou.mybatisplus.annotation.TableId;
// TableName：声明实体对应的数据库表名
import com.baomidou.mybatisplus.annotation.TableName;

// 导入 Java 8 时间类
// Instant：UTC 时间戳，记录日志写入时刻
import java.time.Instant;

// 文件顶部的多行注释块（说明 ServiceLog 实体的设计背景）
/*
 * ============================================================================
 * ServiceLog —— 外部服务推来的日志（对应表 service_log）
 * ============================================================================
 *
 * 一句话：接收 llm-service 等Python 服务 POST 过来的运行日志。
 *
 * 为什么需要它？
 *   AdminLogController 的日志原本全是"业务表投影"（把 ingest_track / qa_trace /
 *   conversation 拼成统一行结构），只能反映业务动作，反映不了
 *   "Python 工作流第 3 个节点耗时 800ms"这类运行信息。
 *   排查问题时最需要的恰恰是后者。
 *
 * 谁写入？只有 llm-service 的 log_sink（批量 POST /api/admin/log/ingest）。
 * 谁读取？AdminLogController 读出来并入统一日志视图。
 *
 * 注意：本表只做 append，不做逻辑删除（逻辑删除字段保留是为了与项目其它
 *       实体的全局 MyBatis-Plus 配置保持一致，避免配置差异导致行为不一致）。
 *
 * ============================================================================
 */

// @TableName 注解告诉 MyBatis-Plus 本实体映射数据库的 service_log 表
@TableName("service_log")
// 声明 ServiceLog 类
public class ServiceLog {

    /** 自增主键——日志表只 append 不改，自增最省事。 */
    // @TableId 标记此字段为主键，AUTO 策略使用数据库自增
    @TableId(type = IdType.AUTO)
    // 主键 id 字段
    private Long id;

    /** 来源服务名（llm-service 等）。 */
    // 来源服务名字段
    private String service;

    /** 服务内模块名（如 workflow / retriever），用于日志面板二级筛选。 */
    // 模块名字段
    private String module;

    /** 事件名（如 node_done / query_fail），便于按业务事件聚合统计。 */
    // 事件名字段
    private String event;

    /** 日志级别：INFO / WARN / ERROR——面板按级别染色显示。 */
    // 日志级别字段
    private String level;

    /** 日志正文（一行摘要，详情进 payload）。 */
    // 日志正文字段
    private String message;

    /** 关联主题 id（可空）——把运行日志挂回具体主题，方便上下文排查。 */
    // 主题 id 字段
    private String topicId;

    /** 关联 LightRAG 文档 id（可空）——抽取类日志用它定位是哪个文档出的问题。 */
    // 文档 id 字段
    private String docId;

    /** 链路追踪 id——与 pipeline_run.request_id 同源，可跨表串起一次完整请求。 */
    // 链路追踪 id 字段
    private String requestId;

    /** 该步骤耗时毫秒数（性能排查的核心字段）。 */
    // 耗时毫秒数字段
    private Integer durationMs;

    /** 附加信息（JSON 字符串），结构由各 Python 服务自定义。 */
    // 附加信息字段
    private String payload;

    /** 日志写入时间。 */
    // 创建时间字段
    private Instant createdAt;

    /** 逻辑删除标记（同 PipelineRun：不加 @TableLogic，避免与全局 now() 配置冲突）。 */
    // 软删时间字段
    private Instant deletedAt;

    // ====== getter / setter ======
    // id 的 getter 方法
    public Long getId() { return id; }
    // id 的 setter 方法
    public void setId(Long id) { this.id = id; }
    // service 的 getter 方法
    public String getService() { return service; }
    // service 的 setter 方法
    public void setService(String service) { this.service = service; }
    // module 的 getter 方法
    public String getModule() { return module; }
    // module 的 setter 方法
    public void setModule(String module) { this.module = module; }
    // event 的 getter 方法
    public String getEvent() { return event; }
    // event 的 setter 方法
    public void setEvent(String event) { this.event = event; }
    // level 的 getter 方法
    public String getLevel() { return level; }
    // level 的 setter 方法
    public void setLevel(String level) { this.level = level; }
    // message 的 getter 方法
    public String getMessage() { return message; }
    // message 的 setter 方法
    public void setMessage(String message) { this.message = message; }
    // topicId 的 getter 方法
    public String getTopicId() { return topicId; }
    // topicId 的 setter 方法
    public void setTopicId(String topicId) { this.topicId = topicId; }
    // docId 的 getter 方法
    public String getDocId() { return docId; }
    // docId 的 setter 方法
    public void setDocId(String docId) { this.docId = docId; }
    // requestId 的 getter 方法
    public String getRequestId() { return requestId; }
    // requestId 的 setter 方法
    public void setRequestId(String requestId) { this.requestId = requestId; }
    // durationMs 的 getter 方法
    public Integer getDurationMs() { return durationMs; }
    // durationMs 的 setter 方法
    public void setDurationMs(Integer durationMs) { this.durationMs = durationMs; }
    // payload 的 getter 方法
    public String getPayload() { return payload; }
    // payload 的 setter 方法
    public void setPayload(String payload) { this.payload = payload; }
    // createdAt 的 getter 方法
    public Instant getCreatedAt() { return createdAt; }
    // createdAt 的 setter 方法
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    // deletedAt 的 getter 方法
    public Instant getDeletedAt() { return deletedAt; }
    // deletedAt 的 setter 方法
    public void setDeletedAt(Instant deletedAt) { this.deletedAt = deletedAt; }
// 类定义的右花括号
}
