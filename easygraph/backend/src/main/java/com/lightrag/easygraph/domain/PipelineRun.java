// 定义当前类所属的Java包路径
package com.lightrag.easygraph.domain;

// 导入 MyBatis-Plus 注解类
// IdType：主键生成策略枚举，这里用 INPUT 表示 id 由 Service 层自己赋值
import com.baomidou.mybatisplus.annotation.IdType;
// TableId：标记主键字段，并声明主键生成方式
import com.baomidou.mybatisplus.annotation.TableId;
// TableName：声明实体对应的数据库表名
import com.baomidou.mybatisplus.annotation.TableName;

// 导入 Java 8 时间类
// Instant：UTC 时间戳，记录管线各阶段的时间点
import java.time.Instant;

// 文件顶部的多行注释块（说明 PipelineRun 实体的设计背景）
/*
 * ============================================================================
 * PipelineRun —— 壳侧管线的运行记录（对应表 pipeline_run）
 * ============================================================================
 *
 * 一句话：一行 = 一次管线执行（抽取一次，或回答一次）。
 *
 * 为什么要有这个实体？
 *   LightRAG 内部有自己的管线，但它的进度只在容器日志里，前端看不到。
 *   壳把"抽取"和"回答"两条流程都显式建模：每一步调pipelineRunService.stage()
 *   落一行，前端据此渲染进度条，运营日志也据此展示。
 *
 * 两种 kind 的区别：
 *   extract —— 抽取管线。文件 → 提示词切换 → LightRAG 抽取 → 打 label → 建索引
 *   answer  —— 回答管线。图检索 → 召回 → 去重 → 重排 → 生成 → 落库
 *
 * 状态机：
 *   queued  已在 Redis 队列里，等worker 消费
 *   running worker 正在执行
 *   done    正常结束
 *   failed  异常结束（error 有值）
 *
 * mode 字段（仅抽取管线用）：
 *   队列元素只是本表的 id，执行参数一律从这行读回。所以"首次抽取"和
 *   "重抽取"的区别必须落在表上，不能只写在调用方的注释里——
 *   new / reextract 决定 worker 要不要先删掉 LightRAG 里的旧文档。
 *
 * 时间字段约定：created_at / updated_at 由 Service 层显式赋值（不用 DB 默认值），
 *   与本项目其他实体保持一致；started_at / finished_at 只在running/done 时写。
 *
 * ============================================================================
 */

// @TableName 注解告诉 MyBatis-Plus 本实体映射数据库的 pipeline_run 表
@TableName("pipeline_run")
// 声明 PipelineRun 类
public class PipelineRun {

    /** 主键（UUID 字符串，ASSIGN_UUID 由 Service 生成）。 */
    // @TableId 标记此字段为主键，INPUT 策略由业务代码自己赋值
    @TableId(type = IdType.INPUT)
    // 主键 id 字段
    private String id;

    /** 管线类型：extract / answer。 */
    // 管线类型字段
    private String kind;

    /** 运行状态：queued / running / done / failed。 */
    // 运行状态字段
    private String status;

    /** 当前阶段 key（与代码阶段枚举对应，如 "extracting"）。 */
    // 当前阶段字段
    private String stage;

    /** 0-100 整数进度。 */
    // 进度字段
    private Integer progress;

    // 主题 id 字段
    private String topicId;

    // 子主题 id 字段
    private String subTopicId;

    /** 抽取管线 = topic_file.id；回答管线 = qa_trace.qa_id。 */
    // 关联 id 字段
    private String refId;

    /** 冗余标题：抽取管线存文件名，回答管线存问题摘要。 */
    // 标题字段
    private String title;

    /** 链路追踪 id，与运营日志面板的 requestId 同一个。 */
    // 链路追踪 id 字段
    private String requestId;

    /** 阶段快照 JSON：[{key,label,progress,status,note,at}, ...]。 */
    // 阶段快照 JSON 字段
    private String stagesJson;

    /** 失败原因（status=failed 时有值）。 */
    // 错误信息字段
    private String error;

    /**
     * 执行模式：new（首次抽取）/ reextract（先删旧文档再抽）/ NULL（回答管线）。
     */
    // 执行模式字段
    private String mode;

    // 开始时间字段
    private Instant startedAt;

    // 结束时间字段
    private Instant finishedAt;

    // 创建时间字段
    private Instant createdAt;

    // 更新时间字段
    private Instant updatedAt;

    /**
     * 逻辑删除标记（不用 @TableLogic 插件，改由 Service 显式写时间戳）。
     * 加了 @TableLogic 会与全局 logic-delete-value: now() 冲突，
     * 生成出空值的 deleted_at= 条件导致 SQL 语法错误。
     */
    // 软删时间字段
    private Instant deletedAt;

    // ====== getter / setter ======
    // id 的 getter 方法
    public String getId() { return id; }
    // id 的 setter 方法
    public void setId(String id) { this.id = id; }
    // kind 的 getter 方法
    public String getKind() { return kind; }
    // kind 的 setter 方法
    public void setKind(String kind) { this.kind = kind; }
    // status 的 getter 方法
    public String getStatus() { return status; }
    // status 的 setter 方法
    public void setStatus(String status) { this.status = status; }
    // stage 的 getter 方法
    public String getStage() { return stage; }
    // stage 的 setter 方法
    public void setStage(String stage) { this.stage = stage; }
    // progress 的 getter 方法
    public Integer getProgress() { return progress; }
    // progress 的 setter 方法
    public void setProgress(Integer progress) { this.progress = progress; }
    // topicId 的 getter 方法
    public String getTopicId() { return topicId; }
    // topicId 的 setter 方法
    public void setTopicId(String topicId) { this.topicId = topicId; }
    // subTopicId 的 getter 方法
    public String getSubTopicId() { return subTopicId; }
    // subTopicId 的 setter 方法
    public void setSubTopicId(String subTopicId) { this.subTopicId = subTopicId; }
    // refId 的 getter 方法
    public String getRefId() { return refId; }
    // refId 的 setter 方法
    public void setRefId(String refId) { this.refId = refId; }
    // title 的 getter 方法
    public String getTitle() { return title; }
    // title 的 setter 方法
    public void setTitle(String title) { this.title = title; }
    // requestId 的 getter 方法
    public String getRequestId() { return requestId; }
    // requestId 的 setter 方法
    public void setRequestId(String requestId) { this.requestId = requestId; }
    // stagesJson 的 getter 方法
    public String getStagesJson() { return stagesJson; }
    // stagesJson 的 setter 方法
    public void setStagesJson(String stagesJson) { this.stagesJson = stagesJson; }
    // error 的 getter 方法
    public String getError() { return error; }
    // error 的 setter 方法
    public void setError(String error) { this.error = error; }
    // mode 的 getter 方法
    public String getMode() { return mode; }
    // mode 的 setter 方法
    public void setMode(String mode) { this.mode = mode; }
    // startedAt 的 getter 方法
    public Instant getStartedAt() { return startedAt; }
    // startedAt 的 setter 方法
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    // finishedAt 的 getter 方法
    public Instant getFinishedAt() { return finishedAt; }
    // finishedAt 的 setter 方法
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }
    // createdAt 的 getter 方法
    public Instant getCreatedAt() { return createdAt; }
    // createdAt 的 setter 方法
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    // updatedAt 的 getter 方法
    public Instant getUpdatedAt() { return updatedAt; }
    // updatedAt 的 setter 方法
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    // deletedAt 的 getter 方法
    public Instant getDeletedAt() { return deletedAt; }
    // deletedAt 的 setter 方法
    public void setDeletedAt(Instant deletedAt) { this.deletedAt = deletedAt; }
// 类定义的右花括号
}
