package com.lightrag.v4.domain;

/*
 * ============================================================================
 * IngestTrack —— 上传 trackId 表（ingest_track）对应的实体类（P6）
 * ============================================================================
 *
 * 一句话：把原来内存里的 ConcurrentHashMap<trackId, progress> 搬到数据库。
 *        重启不丢，前端轮询 /api/ingest/{id} 不会突然 404。
 *
 * 谁 new 它？
 *   - IngestTracker.init()       —— 写入新 track
 *   - IngestTracker.stage()      —— 更新 stage / progress / note / events
 *
 * 它对应的数据库表：
 *   CREATE TABLE ingest_track (
 *     id, topic_id, filename, stage, progress, note,
 *     events (JSONB), created_at, updated_at
 *   )
 *   详见 src/main/resources/db/migration/V1__init.sql
 *
 * 关键概念（给初学者看）
 *
 * (1) MyBatis-Plus 同样套路
 *     @TableName + Lombok @Data + @TableId + @TableField
 *
 * (2) events JSONB
 *     Postgres JSONB 列；MyBatis-Plus 不直接支持，要自定义 TypeHandler。
 *     这里用 String 存 JSON 文本（H2 兼容）；读写时手动 JSON 序列化。
 *     进阶：可引入 mybatis-plus-json-extension 库自动处理。
 *
 * (3) 不放 transient 字段
 *     之前 IngestTracker 的 inner Map 有 events list；现在 DB 持久化为文本。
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

import java.io.Serializable;
import java.time.Instant;

/**
 * IngestTrack 实体（映射数据库 ingest_track 表）。
 *
 * 每条记录 = 一个上传任务 + 它的当前进度。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("ingest_track")
public class IngestTrack implements Serializable {

    private static final long serialVersionUID = 1L;

    /** trackId（"trk_<时间戳>_<8位随机>"）。 */
    @TableId(type = IdType.INPUT)   // INPUT = 由业务代码自己填（不要 MP 自动 UUID）
    private String id;

    /** 上传时所属的主题 id。 */
    @TableField("topic_id")
    private String topicId;

    /** 原始文件名（UI 显示）。 */
    @TableField("filename")
    private String filename;

    /**
     * 当前阶段。
     *   init / uploading / classifying / uploading_to_lightrag / done / failed
     */
    @TableField("stage")
    private String stage;

    /** 进度 0..100。 */
    @TableField("progress")
    private Integer progress;

    /** 当前阶段的文字描述。 */
    @TableField("note")
    private String note;

    /**
     * 事件流 JSON 字符串。
     * 形如 '[{"at":1760000000000,"stage":"uploading","progress":10,"note":"..."}, ...]'
     */
    @TableField("events")
    private String events;

    @TableField("created_at")
    private Instant createdAt;

    @TableField("updated_at")
    private Instant updatedAt;
}