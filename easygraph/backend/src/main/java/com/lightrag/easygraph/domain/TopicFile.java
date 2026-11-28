// 定义当前类所属的Java包路径
package com.lightrag.easygraph.domain;

// 文件顶部的多行注释块（说明 TopicFile 实体的设计背景）
/*
 * ============================================================================
 * TopicFile —— topic_file 表的实体类（单 LightRAG 方案）
 * ============================================================================
 *
 * 一句话：文件 → 主题 / 子主题的权威映射。每行 = 一个"文件引用记录"。
 *
 * 谁 new 它？
 *   - UploadController.onUpload() → 写一行（status='pending'）
 *   - IngestService（抽取链路）    → 改 status='extracted' / 'failed'
 *   - FileStorageService.shareToSubTopic() → 给同一文件在另一主题/子主题再插一行
 *
 * 关键字段（升级：加 sub_topic_id + share_key）：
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

// 导入 MyBatis-Plus 注解类
// IdType：主键生成策略枚举，这里用 ASSIGN_UUID 让框架生成 UUID 字符串
import com.baomidou.mybatisplus.annotation.IdType;
// TableField：把 Java 字段显式绑定到数据库列名，避免命名风格差异导致映射失败
import com.baomidou.mybatisplus.annotation.TableField;
// TableId：标记主键字段，并声明主键生成方式
import com.baomidou.mybatisplus.annotation.TableId;
// TableName：声明实体对应的数据库表名，BaseMapper 的增删改查据此拼 SQL
import com.baomidou.mybatisplus.annotation.TableName;
// 导入 Lombok 注解类
// AllArgsConstructor：编译期生成全字段构造器
import lombok.AllArgsConstructor;
// Data：编译期生成 getter/setter/toString/equals/hashCode
import lombok.Data;
// NoArgsConstructor：编译期生成无参构造器，供 MyBatis 反射使用
import lombok.NoArgsConstructor;

// 导入 Java 标准库
// Serializable：标记本类可序列化，便于缓存与传输
import java.io.Serializable;
// Instant：UTC 时间戳，与数据库 timestamp 列对应
import java.time.Instant;

/**
 * TopicFile 实体（与 topic_file 表对应）。
 */
// @Data 注解触发 Lombok 生成 getter/setter/toString/equals/hashCode
@Data
// @NoArgsConstructor 注解触发 Lombok 生成无参构造器
@NoArgsConstructor
// @AllArgsConstructor 注解触发 Lombok 生成全字段构造器
@AllArgsConstructor
// @TableName 注解告诉 MyBatis-Plus 本实体映射数据库的 topic_file 表
@TableName("topic_file")
// 声明 TopicFile 类实现 Serializable 接口
public class TopicFile implements Serializable {

    // 定义序列化版本号
    private static final long serialVersionUID = 1L;

    /** 主键（MP ASSIGN_UUID 生成）。 */
    // @TableId 标记此字段为主键，ASSIGN_UUID 策略自动生成 UUID
    @TableId(type = IdType.ASSIGN_UUID)
    // 主键 id 字段
    private String id;

    /** 所属主题 id（= LightRAG workspace）。 */
    // @TableField 显式映射到数据库列名 topic_id
    @TableField("topic_id")
    // 所属主题 id 字段
    private String topicId;

    /** 所属子主题 id（NULL = 主题全部，不细分）。新增。 */
    // @TableField 显式映射到数据库列名 sub_topic_id
    @TableField("sub_topic_id")
    // 所属子主题 id 字段
    private String subTopicId;

    /** 原始文件名（如 "book1.md"）。 */
    // @TableField 显式映射到数据库列名 filename
    @TableField("filename")
    // 原始文件名字段
    private String filename;

    /** EasyGraph 后端对象存储相对路径（绝对路径 = localBasePath + storagePath）。 */
    // @TableField 显式映射到数据库列名 storage_path
    @TableField("storage_path")
    // 对象存储相对路径字段
    private String storagePath;

    /**
     * 人工订正后的 Markdown 的对象存储 key（F4）。
     *
     * <p>NULL = 本次上传没有人工订正，抽取链路读 {@link #storagePath} 的原始文件。
     * 非空 = 用户在预览弹窗里改了内容，抽取链路改读这一份（按 .md 交给
     * LightRAG，走 native 引擎，是最保真的入队路径）。
     *
     * <p>为什么不覆盖 {@link #storagePath}：那是**用户上传的原件**，是唯一
     * 不可重建的数据（下载原文、文档详情都指它）。原件必须留着。
     */
    // @TableField 显式映射到数据库列名 markdown_path
    // 人工订正 Markdown 的对象存储 key 字段
    private String markdownPath;

    /** 文件 sha256，dedup 用（空字符串 = 未计算）。 */
    // @TableField 显式映射到数据库列名 content_hash
    @TableField("content_hash")
    // 文件内容哈希字段
    private String contentHash;

    /** 跨主题共享键（= content_hash 前 32 字符）。用于按文件找主题引用。 */
    // @TableField 显式映射到数据库列名 share_key
    @TableField("share_key")
    // 跨主题共享键字段
    private String shareKey;

    /** 抽取到的段落数。 */
    // @TableField 显式映射到数据库列名 chunks_count
    @TableField("chunks_count")
    // 抽取到的段落数字段
    private Integer chunksCount;

    /** 状态：pending / processing / extracted / failed。 */
    // @TableField 显式映射到数据库列名 status
    @TableField("status")
    // 状态字段
    private String status;

    /*
     * ---------- 新增：抽取台账（用户需求"记录每个被抽取的文档所对应的抽取提示词"） ----------
     *
     * 为什么要在文件行上留这些？
     *   - doc_id         ：LightRAG 侧 document_id。重抽取前必须先按它 DELETE，
     *                      否则 /documents/upload 遇同名文件会返 HTTP 409。
     *   - extractPrompt  ：这份文档"被抽取那一刻"用的提示词快照（快照语义：
     *                      主题后来改了提示词，也不会篡改历史记录）。
     *   - entityCount    ：该文档抽出的实体数（抽取完成后由壳回填）。
     *   - relationCount  ：该文档抽出的关系数（同上）。
     *   - extractedAt    ：抽取完成时间（与 uploadedAt 区分开）。
     */

    /** LightRAG 侧文档 id（重抽取 / 同步状态用）。 */
    // @TableField 显式映射到数据库列名 doc_id
    @TableField("doc_id")
    // LightRAG 侧文档 id 字段
    private String docId;

    /** 抽取时使用的提示词快照（正文；NULL = 用的 LightRAG 默认提示词）。 */
    // @TableField 显式映射到数据库列名 extract_prompt
    @TableField("extract_prompt")
    // 抽取提示词快照字段
    private String extractPrompt;

    /** 该文档抽出的实体数。 */
    // @TableField 显式映射到数据库列名 entity_count
    @TableField("entity_count")
    // 实体数量字段
    private Integer entityCount;

    /** 该文档抽出的关系数。 */
    // @TableField 显式映射到数据库列名 relation_count
    @TableField("relation_count")
    // 关系数量字段
    private Integer relationCount;

    /** 抽取完成时间。 */
    // @TableField 显式映射到数据库列名 extracted_at
    @TableField("extracted_at")
    // 抽取完成时间字段
    private Instant extractedAt;

    /** 上传时间。 */
    // @TableField 显式映射到数据库列名 uploaded_at
    @TableField("uploaded_at")
    // 上传时间字段
    private Instant uploadedAt;

    /** 更新时间（每次状态改变都会写）。 */
    // @TableField 显式映射到数据库列名 updated_at
    @TableField("updated_at")
    // 更新时间字段
    private Instant updatedAt;

    /** 软删时间（占位字段，未启用）。 */
    // @TableField 显式映射到数据库列名 deleted_at
    @TableField("deleted_at")
    // 软删时间字段
    private Instant deletedAt;
// 类定义的右花括号
}
