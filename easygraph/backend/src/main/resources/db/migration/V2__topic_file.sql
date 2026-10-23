-- ============================================================================
-- Flyway 迁移：单 LightRAG 方案下的主题-文件映射表（MySQL）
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
--   - topic_file 由 后端自己维护（每次上传会写）
--   - 两表通过 topic_id 关联（topic_file.topic_id = lightrag_doc_status.workspace）
--
-- ============================================================================

-- ===== topic_file 表（后端权威映射）=====
-- Flyway 文件名 V2__topic_file.sql 中的 V2 只是执行顺序（按版本号升序跑且只跑一次），
-- 不是"业务版本 2"；脚本内容一经执行即锁定，改动会导致 checksum 校验失败
CREATE TABLE IF NOT EXISTS topic_file (
    -- 主键 VARCHAR(64)：f_ 前缀 + UUID，文件 id 会出现在 URL 与日志中，字符串比自增更安全
    id                    VARCHAR(64)  PRIMARY KEY,
    -- 所属主题 = LightRAG workspace：主题过滤的核心字段，NOT NULL 且后续建索引
    topic_id              VARCHAR(64)  NOT NULL,
    -- 原始文件名给 512：中文 + 长文件名常见，太短会被截断导致无法下载
    filename              VARCHAR(512) NOT NULL,
    -- 存储路径给 1024：S3 object key / 本地绝对路径都可能很长，VARCHAR 上限需留足
    storage_path          VARCHAR(1024) NOT NULL,
    -- sha256 是 64 位 hex，这里给 128 留冗余；可空（历史数据可能没算 hash）
    content_hash          VARCHAR(128),
    -- INTEGER 计数：段落数不会超过 INT 上限，DEFAULT 0 让未抽取文件也有确定值
    chunks_count          INTEGER      NOT NULL DEFAULT 0,
    -- 文件状态机字符串：pending/processing/extracted/failed，VARCHAR 便于后续加状态
    -- 写成枚举外的值，前端按状态过滤时看不到该文件，表现为"上传列表里文件消失"
    status                VARCHAR(32)  NOT NULL DEFAULT 'pending',
    -- 上传时间：DEFAULT CURRENT_TIMESTAMP 由 DB 兜底，应用不传也不会插入失败
    uploaded_at           TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 更新时间：抽取进度变化时刷新
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 软删除时间：NULL 表示未删除；保留行便于"回收站/审计"
    -- 查询必须带 deleted_at IS NULL，漏了会把已删文件也列出来
    deleted_at            TIMESTAMP    NULL
-- InnoDB 支持事务；utf8mb4 存中文文件名；unicode_ci 中文比较不区分大小写
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 按 topic 查（TopicView 上传 tab 列出某主题的文件）
CREATE INDEX idx_topic_file_topic ON topic_file(topic_id);
-- 按更新时间倒序（最新上传）
CREATE INDEX idx_topic_file_updated ON topic_file(updated_at);
-- 按 status 过滤（哪些文件已抽取完成）
CREATE INDEX idx_topic_file_status ON topic_file(status);

-- ============================================================================
-- 备注：示范主题的 旧数据
-- ============================================================================
-- 的 lightrag_doc_status 已经存在数据（g01..g06 workspace = 167 条文档）
-- 这些是"已抽取"状态。启动时如果发现 topic_file 没对应行 → 后端 bootstrap 阶段
-- 可以选填映射（让示范主题可见）。当前阶段不强制；前端按 stats 显示"已抽取 N 篇"。
