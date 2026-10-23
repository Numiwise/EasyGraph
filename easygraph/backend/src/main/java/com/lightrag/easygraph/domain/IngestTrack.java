// 定义当前类所属的Java包路径
package com.lightrag.easygraph.domain;

// 文件顶部的多行注释块（说明 IngestTrack 实体的设计背景）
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

// 导入 MyBatis-Plus 注解类
// IdType：主键生成策略枚举（INPUT=自己赋值，ASSIGN_UUID=框架生成 UUID，AUTO=数据库自增）
import com.baomidou.mybatisplus.annotation.IdType;
// TableField：把 Java 字段显式绑定到数据库列名，避免 camelCase 与 snake_case 对不上
import com.baomidou.mybatisplus.annotation.TableField;
// TableId：标记主键字段，并声明该主键由谁来生成
import com.baomidou.mybatisplus.annotation.TableId;
// TableName：声明实体类与哪张数据库表对应，MyBatis-Plus 的 BaseMapper 靠它拼 SQL
import com.baomidou.mybatisplus.annotation.TableName;
// 导入 Lombok 注解类
// AllArgsConstructor：编译期生成"所有字段"的构造器，便于一行 new 出完整对象
import lombok.AllArgsConstructor;
// Data：编译期生成 getter/setter/toString/equals/hashCode，实体类不用手写样板代码
import lombok.Data;
// NoArgsConstructor：编译期生成无参构造器，MyBatis 反射resultMap 需要它
import lombok.NoArgsConstructor;

// 导入 Java 标准库
// Serializable：标记本类可被序列化，便于放进缓存或跨进程传输
import java.io.Serializable;
// Instant：UTC 时间戳类型，与数据库 timestamp 列一一对应，避免时区歧义
import java.time.Instant;

/**
 * IngestTrack 实体（映射数据库 ingest_track 表）。
 *
 * 每条记录 = 一个上传任务 + 它的当前进度。
 */
// @Data 注解触发 Lombok 生成 getter/setter/toString/equals/hashCode
@Data
// @NoArgsConstructor 注解触发 Lombok 生成无参构造器
@NoArgsConstructor
// @AllArgsConstructor 注解触发 Lombok 生成全字段构造器
@AllArgsConstructor
// @TableName 注解告诉 MyBatis-Plus 本实体映射数据库的 ingest_track 表
@TableName("ingest_track")
// 声明 IngestTrack 类实现 Serializable 接口
public class IngestTrack implements Serializable {

    // 定义序列化版本号
    private static final long serialVersionUID = 1L;

    /** trackId（"trk_<时间戳>_<8位随机>"）。 */
    // @TableId 标记此字段为主键，INPUT 策略由业务代码自己赋值
    @TableId(type = IdType.INPUT)
    // trackId 字段
    private String id;

    /** 上传时所属的主题 id。 */
    // @TableField 显式映射到数据库列名 topic_id
    @TableField("topic_id")
    // 主题 id 字段
    private String topicId;

    /** 原始文件名（UI 显示）。 */
    // @TableField 显式映射到数据库列名 filename
    @TableField("filename")
    // 文件名字段
    private String filename;

    /**
     * 当前阶段。
     *   init / uploading / classifying / uploading_to_lightrag / done / failed
     */
    // @TableField 显式映射到数据库列名 stage
    @TableField("stage")
    // 当前阶段字段
    private String stage;

    /** 进度 0..100。 */
    // @TableField 显式映射到数据库列名 progress
    @TableField("progress")
    // 进度字段
    private Integer progress;

    /** 当前阶段的文字描述。 */
    // @TableField 显式映射到数据库列名 note
    @TableField("note")
    // 描述字段
    private String note;

    /**
     * 事件流 JSON 字符串。
     * 形如 '[{"at":1760000000000,"stage":"uploading","progress":10,"note":"..."}, ...]'
     */
    // @TableField 显式映射到数据库列名 events
    @TableField("events")
    // 事件流 JSON 字段
    private String events;

    /** 创建时间（= 上传任务建立时刻）。 */
    // @TableField 显式映射到数据库列名 created_at
    @TableField("created_at")
    // 创建时间字段
    private Instant createdAt;

    /** 更新时间（每次 stage() 推进都刷新，前端轮询 /api/ingest/{id} 据此取最新进度）。 */
    // @TableField 显式映射到数据库列名 updated_at
    @TableField("updated_at")
    // 更新时间字段
    private Instant updatedAt;
// 类定义的右花括号
}
