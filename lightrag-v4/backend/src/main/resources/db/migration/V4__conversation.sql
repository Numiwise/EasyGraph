-- ============================================================================
-- V4 Flyway V4 迁移：会话管理（conversation + message）—— 服务端持久化
-- ============================================================================
--
-- 背景：V4 之前前端用 localStorage 存对话。需求升级：
--   - 跨设备可看（服务端）
--   - 支持"记忆轮数"控制：超轮自动摘要（LLM 压缩历史 → 减少 token）
--   - 按 topicId 隔离（不主题的会话互不影响）
--
-- 设计：
--   conversation（会话）     一条 = 一个用户的连续问答
--     id                       前缀 "cv_" + uuid
--     topic_id                 归属主题
--     sub_topic_id             归属子主题（NULL = 主题全部）
--     title                    用户给的会话名（或首问自动取）
--     mode                     最近一次用的模式（mix/local/global/.../llm）
--     source                   最近一次的来源（lightrag/pure-llm）
--     summary_text              自动摘要（超轮时把旧对话压成一段）
--     summary_msg_count        摘要覆盖了几条消息
--     memory_turns             "记忆轮数"：超过这个数就触发摘要
--     status                   active / archived
--     created_at / updated_at
--
--   message（消息）
--     id                       前缀 "msg_" + uuid
--     conversation_id          所属会话
--     role                     user / ai / system
--     content_text              纯文本（最常见的展示形态）
--     content_html              渲染后的 markdown html（前端 v-html）
--     mode                     此条消息用的模式（决定检索通道）
--     source                   lightrag / pure-llm
--     refs_json                此条消息引用的文档元数据（JSON 字符串）
--     position                 0..N，会话内的顺序
--     created_at
--
--   wave_summarization（对话摘要因果追踪，可选）
--     id, conversation_id, from_count, to_count, summary, created_at
--     —— 给前端"查看摘要历史"用；本期先不实现 UI，留表结构以备扩展
--
-- ============================================================================

-- ===== conversation =====
CREATE TABLE IF NOT EXISTS conversation (
    id                    VARCHAR(64)  PRIMARY KEY,
    topic_id              VARCHAR(64)  NOT NULL,
    sub_topic_id          VARCHAR(64)  NULL,
    title                 VARCHAR(512) NOT NULL DEFAULT '新会话',
    mode                  VARCHAR(32)  NOT NULL DEFAULT 'mix',
    source                VARCHAR(32)  NOT NULL DEFAULT 'lightrag',
    summary_text          TEXT         NULL,
    summary_msg_count     INTEGER      NOT NULL DEFAULT 0,
    memory_turns          INTEGER      NOT NULL DEFAULT 12,
    status                VARCHAR(32)  NOT NULL DEFAULT 'active',
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at            TIMESTAMP    NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 按主题列会话（首页"主题卡片"显示会话数）
CREATE INDEX idx_conv_topic ON conversation(topic_id, status);
-- 按更新时间倒序（最近活跃优先）
CREATE INDEX idx_conv_updated ON conversation(updated_at);

-- ===== message =====
CREATE TABLE IF NOT EXISTS message (
    id                    VARCHAR(64)  PRIMARY KEY,
    conversation_id       VARCHAR(64)  NOT NULL,
    role                  VARCHAR(16)  NOT NULL,
    content_text          TEXT         NOT NULL,
    content_html          MEDIUMTEXT   NULL,
    mode                  VARCHAR(32)  NULL,
    source                VARCHAR(32)  NULL,
    refs_json             MEDIUMTEXT   NULL,
    position              INTEGER      NOT NULL,
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at            TIMESTAMP    NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 按会话查消息（按 position 排）
CREATE INDEX idx_msg_conv ON message(conversation_id, position);
-- 单条按 id 查
CREATE INDEX idx_msg_role ON message(role);