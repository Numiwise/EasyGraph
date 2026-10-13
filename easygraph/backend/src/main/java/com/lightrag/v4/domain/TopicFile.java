package com.lightrag.v4.domain;

/*
 * ============================================================================
 * TopicFile —— topic_file 表的实体类（V4 单 LightRAG 方案）
 * ============================================================================
 *
 * 一句话：文件 → 主题 / 子主题的权威映射。每行 = 一个"文件引用记录"。
 *
 * 谁 new 它？
 *   - UploadController.onUpload() → 写一行（status='pending'）
 *   - IngestService.runAsync()     → 改 status='extracted' / 'failed'
 *   - FileStorageService.shareToSubTopic() → 给同一文件在另一主题/子主题再插一行
 *
 * 关键字段（V4 升级：加 sub_topic_id + share_key）：
 *   topicId         - 归属主题 id（= LightRAG workspace）
 *   subTopicId      - 归属子主题 id（NULL = 主题全部，不细分）
 *   storagePath     - 对象存储 key（MinIO object key）
 *   contentHash     - sha256，跨主题去重的关键
 *   shareKey        - = content_hash 前 32 字符。跨主题找同一文件用
 *   chunksCount     - 抽取到的段落数（来自 LightRAG 上传响应）
 *   status          - pending / processing / extracted / failed
 *
 * 跨主题共享（核心能力）：
 *   用户上传一份文件 → topic_file 插一行
 *   之后用户想把这份文件放到另一主题 / 子主题 → shareToSubTopic()
 *     - 不再抽取（MinIO 只存一份字节，Neo4j+LightRAG里也只一份）
 *     - 只在 topic_file 插一条新行，指向同一 storagePath + shareKey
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
 * TopicFile 实体（与 topic_file 表对应）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("topic_file")
public class TopicFile implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键（MP ASSIGN_UUID 生成）。 */
    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    /** 所属主题 id（= LightRAG workspace）。 */
    @TableField("topic_id")
    private String topicId;

    /** 所属子主题 id（NULL = 主题全部，不细分）。V4 新增。 */
    @TableField("sub_topic_id")
    private String subTopicId;

    /** 原始文件名（如 "book1.md"）。 */
    @TableField("filename")
    private String filename;

    /** EasyGraph 后端对象存储相对路径（绝对路径 = localBasePath + storagePath）。 */
    @TableField("storage_path")
    private String storagePath;

    /** 文件 sha256，dedup 用（空字符串 = 未计算）。 */
    @TableField("content_hash")
    private String contentHash;

    /** 跨主题共享键（= content_hash 前 32 字符）。用于按文件找主题引用。 */
    @TableField("share_key")
    private String shareKey;

    /** 抽取到的段落数。 */
    @TableField("chunks_count")
    private Integer chunksCount;

    /** 状态：pending / processing / extracted / failed。 */
    @TableField("status")
    private String status;

    /** 上传时间。 */
    @TableField("uploaded_at")
    private Instant uploadedAt;

    /** 更新时间（每次状态改变都会写）。 */
    @TableField("updated_at")
    private Instant updatedAt;

    /** 软删时间（占位字段，未启用）。 */
    @TableField("deleted_at")
    private Instant deletedAt;
}