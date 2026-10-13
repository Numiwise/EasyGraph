-- ============================================================================
-- V4 Flyway V3 迁移：topic_file 升级 —— 子主题归属 + 文档实体共享
-- ============================================================================
--
-- 核心改动：
--   1) topic_file 加 sub_topic_id 列（子主题归属）
--      - 上传时按子主题打标；不指定时归到主题"全部"
--   2) 加 share_key 虚拟列（content_hash 截短）让跨主题 / 子主题共享记录
--      - 同一文件可被多个主题 / 子主题同时引用（MySQL 只存元数据多份，文件本体在 MinIO 只存一份）
--      - 用 (share_key, topic_id, sub_topic_id) 唯一约束保证不重复
--
-- 字段语义：
--   sub_topic_id      —— 归属子主题；NULL 表示"主题全部"（不细分到子主题）
--   share_key         —— = content_hash（前 32 hex 字符），用来跨主题匹配同源文件
--                       文件去重：当 share_key 已存在于某主题时，
--                       可在新主题里再插一行元数据（指向同一文件本体），不必重复抽取。
--
-- 文档管理页 / 主题视图都基于这个表：
--   - 列某主题文件：  WHERE topic_id = ?
--   - 列某子主题文件：WHERE topic_id = ? AND sub_topic_id = ?
--   - 找哪些主题引用了某文件：WHERE share_key = ?  （跨主题共享视图）
--
-- ============================================================================

-- ===== 加 sub_topic_id 列 =====
-- Varchar(64)：和 sub_topic.id 保持一致；允许 NULL（不细分）
ALTER TABLE topic_file ADD COLUMN sub_topic_id VARCHAR(64) NULL AFTER topic_id;

-- ===== 加 share_key 列（content_hash 前 32 hex）=====
-- VARCHAR(64) 留够冗余（content_hash 实际 64 字符，但 32 字符已经足以去重）
ALTER TABLE topic_file ADD COLUMN share_key VARCHAR(64) NULL AFTER content_hash;

-- ===== 索引 =====
-- 按子主题看文件
CREATE INDEX idx_topic_file_subtopic ON topic_file(topic_id, sub_topic_id);
-- 跨主题共享查文件
CREATE INDEX idx_topic_file_share_key ON topic_file(share_key);

-- ===== 回填 share_key =====
-- 已有的历史记录：share_key 取 content_hash 前 32 字符
UPDATE topic_file SET share_key = LEFT(content_hash, 32) WHERE share_key IS NULL AND content_hash IS NOT NULL;

-- ===== 唯一约束：同一主题 + 子主题 + share_key 不重复 =====
-- 一个文件在一个主题/子主题里只可能有一条记录（防止重复上传同主题）
-- 注意 NULL 允许多行（MySQL 唯一约束允许多个 NULL 值），所以已删 / 未算 hash 的兼容
CREATE UNIQUE INDEX uk_topic_file_dedup ON topic_file(topic_id, sub_topic_id, share_key);