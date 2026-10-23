-- ============================================================================
-- Flyway 迁移：抽取提示词（extract_prompt）持久化 + 文档抽取台账字段
-- ============================================================================
--
-- 背景（用户需求原文）：
--   "进入主题页要能改抽取提示词、子图/总图描述、子图分类数量；
--    记录每个被抽取的文档所对应的抽取提示词，在文档管理页有反馈；
--    旧文档可以用新提示词重新抽取，不影响已抽取的。"
--
-- 为什么需要这两组列？
--
-- (1) topic.extract_prompt
--     主题级的"抽取提示词正文"。用户在主题页编辑它，点击保存后：
--       - 后端把它写成 LightRAG 读取的 PROMPT_DIR/entity_type/{workspace}.yml
--         （LightRAG 在 operate.py 里按 workspace 热加载该文件，无需重启容器）
--       - 同时把正文快照写回本列，便于前端回显 / 版本追溯
--     为空时 = 用 LightRAG 自带的 _default.yml（通用中英文抽取提示词）。
--
-- (2) topic_file 的抽取台账列
--     doc_id        —— LightRAG 侧的文档 id（document_id）。重抽取要先按它 DELETE。
--     extract_prompt—— 该文档"被抽取那一刻"使用的提示词快照（此后主题再改提示词
--                      也不会污染历史记录；文档管理页据此显示"它用的是哪版提示词"）。
--     entity_count  —— 该文档抽出的实体数（抽取完成后由壳回填）。
--     relation_count—— 该文档抽出的关系数（同上）。
--     extracted_at  —— 抽取完成时间（区分"上传时间"与"抽取时间"）。
--
-- 注意：MySQL 8 / H2 都支持 ADD COLUMN；这里不加 IF NOT EXISTS，
--       因为 Flyway 自己会用 flyway_schema_history 保证只跑一次。
-- ============================================================================

-- ===== topic：主题级抽取提示词正文 =====
-- TEXT 可存 64KB：提示词正文通常几 KB，比 VARCHAR 更省长度声明的维护成本；NULL 表示沿用默认提示词
ALTER TABLE topic ADD COLUMN extract_prompt TEXT NULL;

-- ===== topic_file：抽取台账 =====
-- 记录 LightRAG 侧 document_id：重抽取/删除时必须用它精确定位那一篇文档
ALTER TABLE topic_file ADD COLUMN doc_id VARCHAR(128) NULL;
-- 抽取时的提示词快照：保证历史记录不被主题后续改词污染，便于"这篇用的哪版提示词"追溯
ALTER TABLE topic_file ADD COLUMN extract_prompt TEXT NULL;
-- 实体数量回填列：抽取完成后写入，文档列表可直接展示产出规模
ALTER TABLE topic_file ADD COLUMN entity_count INT NULL;
-- 关系数量回填列：与实体数配对，用于评估抽取质量
ALTER TABLE topic_file ADD COLUMN relation_count INT NULL;
-- 抽取完成时间：可空（未抽取为 NULL），与上传时间区分，用于性能与时效统计
ALTER TABLE topic_file ADD COLUMN extracted_at TIMESTAMP NULL;

-- 按 doc_id 反查（重抽取 / 同步 LightRAG 状态时用）
CREATE INDEX idx_topic_file_doc ON topic_file(doc_id);
