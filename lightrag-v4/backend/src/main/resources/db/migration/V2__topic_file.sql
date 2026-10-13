-- ============================================================================
-- V4 Flyway V2 迁移：单 LightRAG 方案下的主题-文件映射表（MySQL）
-- ============================================================================
--
-- 设计思路（单 LightRAG 方案）：
--   - 整个后端共用 1 个 LightRAG 实例（SingleLightRagManager）
--   - LightRAG 的 workspace 字段 = topic_id，实现"按主题隔离"
--   - topic_file 是"文件→主题"的权威映射表；用户上传文件时记录一行
--   - 查询时按 topic_file 过滤 Neo4j / Postgres 的结果，得到"主题专属图"
--
-- 与 lightrag_doc_status 的关系：
--   - lightrag_doc_status 由 LightRAG 自己维护（每次抽取都会写）
--   - topic_file 由 V4 后端自己维护（每次上传会写）
--   - 两表通过 topic_id 关联（topic_file.topic_id = lightrag_doc_status.workspace）
--
-- ============================================================================

-- ===== topic_file 表（V4 后端权威映射）=====
CREATE TABLE IF NOT EXISTS topic_file (
    id                    VARCHAR(64)  PRIMARY KEY,           -- file id（"f_xxx"）
    topic_id              VARCHAR(64)  NOT NULL,             -- 所属主题（= LightRAG workspace）
    filename              VARCHAR(512) NOT NULL,             -- 原始文件名
    storage_path          VARCHAR(1024) NOT NULL,            -- 对象存储 key（S3 object key 或本地路径）
    content_hash          VARCHAR(128),                       -- 文件 sha256，dedup 用
    chunks_count          INTEGER      NOT NULL DEFAULT 0,    -- 抽取到的段落数
    status                VARCHAR(32)  NOT NULL DEFAULT 'pending',
                                                                -- pending / processing / extracted / failed
    uploaded_at           TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at            TIMESTAMP    NULL                  -- 软删（占位）
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 按 topic 查（TopicView 上传 tab 列出某主题的文件）
CREATE INDEX idx_topic_file_topic ON topic_file(topic_id);
-- 按更新时间倒序（最新上传）
CREATE INDEX idx_topic_file_updated ON topic_file(updated_at);
-- 按 status 过滤（哪些文件已抽取完成）
CREATE INDEX idx_topic_file_status ON topic_file(status);

-- ============================================================================
-- 备注：示范主题的 V2 旧数据
-- ============================================================================
-- V2 的 lightrag_doc_status 已经存在数据（g01..g06 workspace = 167 条文档）
-- 这些是"已抽取"状态。V4 启动时如果发现 topic_file 没对应行 → 后端 bootstrap 阶段
-- 可以选填映射（让示范主题可见）。当前阶段不强制；前端按 stats 显示"已抽取 N 篇"。