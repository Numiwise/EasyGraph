-- ============================================================================
-- Flyway 迁移：补建 qa_trace 表（问答图路径快照）
-- ============================================================================
--
-- 背景：
--   QaTrace 实体 / QaTraceMapper / QaTraceService 早在 V4 前后就已存在，
--   ChatController 每次问答都会 qaTraceService.record(...) 写这张表，
--   但迁移脚本里一直漏了 CREATE TABLE —— 导致：
--     · 写：record() 静默失败（被 catch 包住），问答本身不受影响；
--     · 读：/api/admin/log/qa 与 /api/admin/log/overview 报
--           "Table 'easygraph.qa_trace' doesn't exist"。
--
--   本迁移只做"补建"，不改任何既有表。
--
-- 与 V7 service_log 的关系：
--   V7 的台账是把 qa_trace / topic_file / ingest_track 拼成统一行结构，
--   本表是提问日志页（/logs/qa）的主数据源。
-- ============================================================================

-- 提问轨迹表：一行 = 一次问答的"检索证据快照"（问了什么、走了哪些实体/关系/chunk）
-- IF NOT EXISTS 保证在已手工建过该表的环境里也能安全执行，避免迁移直接失败
CREATE TABLE IF NOT EXISTS qa_trace (
    -- 主键：形如 "qa_xxx" 的问答追踪 id，由后端生成（qa_ 前缀 + UUID）。
    -- 用字符串而非自增数字：日志里直接串得起来，也不依赖数据库序列、不暴露数据量。
    -- 不能为空也不能重复，否则前端按 id 打不开单条详情、翻页时会串行。
    id                  VARCHAR(64)   NOT NULL PRIMARY KEY,
    -- 所属会话 id：从会话详情跳进日志页时，按它筛出这段会话的全部问答。
    -- 允许为空：有些问答直接在首页发起、没有会话上下文；若误加 NOT NULL，
    -- 这类提问会写入失败（record 被 catch 吞掉），表现为"日志里查不到这次问答"。
    conversation_id     VARCHAR(64)   NULL,
    -- 所属（主）主题 id：首页"各主题问答量"统计就是按它分组算的。
    -- 允许为空以兼容早期不带主题的调用；为空的行不计入任何主题的统计。
    topic_id            VARCHAR(64)   NULL,
    -- 已废弃的子主题 id：单主题方案下不再写入，仅为兼容旧数据保留（新数据恒为 NULL）。
    -- 留着它是为了让历史行能正常读出；做过滤时不要依赖它，否则新数据全查不到。
    sub_topic_id        VARCHAR(64)   NULL,
    -- 原始问题文本：用户可能直接粘长文进来，故用 TEXT（上限 64KB）。
    -- 允许为空；超过 64KB 的部分会被 MySQL 截断，日志页会显示半截问题。
    question            TEXT          NULL,
    -- 回答正文：同样用 TEXT（上限 64KB）。很长的回答会被 MySQL 截断，
    -- 所以这张表只用于排查/复盘，不能当成完整答案的备份。
    answer              TEXT          NULL,
    -- 检索模式：本次问答走了哪条检索通道（mix / local / global / naive ...）。
    -- 用来横向对比不同模式的召回质量；允许为空以兼容早期没记录模式的旧行。
    mode                VARCHAR(32)   NULL,
    -- 命中的实体名：JSON 数组文本（TEXT 列，不做 JSON 结构校验），
    -- 复盘"这次答对/答错靠了哪些实体"。非法 JSON 会让日志页解析该字段时报错，
    -- 故写入方必须保证是序列化好的合法数组。
    entity_ids          TEXT          NULL,
    -- 命中的关系：JSON 数组文本，元素形如 source|REL|target，一眼能看出"谁和谁什么关系"。
    -- 用于核对图谱召回是否走对边；同样必须是合法 JSON，否则日志页解析失败。
    relation_ids        TEXT          NULL,
    -- 命中的原始文档引用 id：JSON 数组文本，点日志里的引用可回链到上传的原文档。
    -- 为空表示这次检索没带出文档出处，前端"来源"区会显示为空。
    reference_ids       TEXT          NULL,
    -- 命中 chunk 的详情：JSON 数组文本，含正文片段，体积远大于纯 id 列表，
    -- 故用 MEDIUMTEXT（上限 16MB）而不是 TEXT —— 用 TEXT 会在大文档上被截断成非法 JSON。
    chunks              MEDIUMTEXT    NULL,
    -- 创建时间：写入时不传就由数据库填当前时间（DEFAULT CURRENT_TIMESTAMP），
    -- 日志页按它倒序翻页、按时间范围筛选；不能为 NULL，否则排序与分页会错乱。
    created_at          TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
-- InnoDB 提供事务；utf8mb4 支持 emoji 与生僻字；unicode_ci 中文排序/比较友好
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 提问日志页按时间倒序翻页
CREATE INDEX idx_qa_trace_created ON qa_trace(created_at);
-- 按主题筛（首页"各主题问答量"分组）
CREATE INDEX idx_qa_trace_topic ON qa_trace(topic_id);
-- 按会话筛（从会话详情跳进日志）
CREATE INDEX idx_qa_trace_conversation ON qa_trace(conversation_id);
