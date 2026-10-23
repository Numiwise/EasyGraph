-- ============================================================================
-- Flyway 迁移：会话管理（conversation + message）—— 服务端持久化
-- ============================================================================
--
-- 背景：之前前端用 localStorage 存对话。需求升级：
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
-- Flyway 约定 V<版本>__<描述>.sql：文件名里的 V4 只是执行顺序标识，不是业务版本号风格；
-- 该脚本一经执行就会被记入 flyway_schema_history，内容不可再改（改了 checksum 校验会失败）
-- IF NOT EXISTS 让脚本在空库/重装环境重复执行也不会因"表已存在"中断
CREATE TABLE IF NOT EXISTS conversation (
    -- 主键 VARCHAR(64)：前缀 cv_ + UUID，可读性好且仍保持全局唯一、无需 DB 自增
    id                    VARCHAR(64)  PRIMARY KEY,
    -- 归属主题 id：逻辑外键（不建 FK 约束），应用层保证一致性
    topic_id              VARCHAR(64)  NOT NULL,
    -- 子主题可为空：NULL 表示这条会话覆盖主题下全部子主题
    sub_topic_id          VARCHAR(64)  NULL,
    -- 标题给 512：允许首问直接被截取当标题，中文长度足够；DEFAULT 保证未命名会话有兜底文案
    title                 VARCHAR(512) NOT NULL DEFAULT '新会话',
    -- 检索模式枚举（mix/local/global/naive/llm）：用 VARCHAR(32) 而非 ENUM，新增模式无需改表
    mode                  VARCHAR(32)  NOT NULL DEFAULT 'mix',
    -- 来源枚举（lightrag=走 RAG 检索，pure-llm=直连模型）
    source                VARCHAR(32)  NOT NULL DEFAULT 'lightrag',
    -- 摘要正文用 TEXT：MySQL TEXT 上限 64KB，足够存放压缩后的多轮对话摘要
    summary_text          TEXT         NULL,
    -- 摘要覆盖的消息条数：增量摘要时据此知道从哪里继续压缩
    summary_msg_count     INTEGER      NOT NULL DEFAULT 0,
    -- 记忆轮数阈值：超过则触发 LLM 摘要，默认 12 轮，控制上下文 token 成本
    memory_turns          INTEGER      NOT NULL DEFAULT 12,
    -- 会话状态：active 正常 / archived 归档；默认 active
    status                VARCHAR(32)  NOT NULL DEFAULT 'active',
    -- 创建时间：数据库默认值兜底，应用不传也不会违反 NOT NULL
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 更新时间：用于"最近活跃会话"排序
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 软删除时间：NULL 表示未删除，配合 WHERE deleted_at IS NULL 过滤历史会话
    deleted_at            TIMESTAMP    NULL
-- 表级选项：InnoDB 支持事务与行锁；utf8mb4 才能存 4 字节 emoji；unicode_ci 中文比较不区分大小写
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 按主题列会话（首页"主题卡片"显示会话数）
-- 联合索引 (topic_id, status)：遵循最左前缀，既能单用 topic_id 过滤，也能同时按状态筛选
CREATE INDEX idx_conv_topic ON conversation(topic_id, status);
-- 按更新时间倒序（最近活跃优先）
-- 单列索引支撑 ORDER BY updated_at DESC LIMIT n 的翻页
CREATE INDEX idx_conv_updated ON conversation(updated_at);

-- ===== message =====
-- 消息表：一行 = 会话中的一次发言（user / ai / system）
CREATE TABLE IF NOT EXISTS message (
    -- 主键 msg_ 前缀 + UUID，便于日志里一眼区分消息 id 与会话 id
    id                    VARCHAR(64)  PRIMARY KEY,
    -- 所属会话：消息永远属于某个 conversation，因此 NOT NULL
    conversation_id       VARCHAR(64)  NOT NULL,
    -- 角色枚举 user/ai/system：16 字符足够，避免过长浪费索引空间
    role                  VARCHAR(16)  NOT NULL,
    -- 纯文本正文：问答内容可能较长，用 TEXT 而非 VARCHAR
    content_text          TEXT         NOT NULL,
    -- 渲染后的 HTML 比纯文本更大（带标签），用 MEDIUMTEXT（上限 16MB）防止截断
    content_html          MEDIUMTEXT   NULL,
    -- 本条消息使用的检索模式，可为空（历史消息可能没有记录）
    mode                  VARCHAR(32)  NULL,
    -- 本条消息的来源标识（lightrag / pure-llm）
    source                VARCHAR(32)  NULL,
    -- 引用文档元数据 JSON：体积可能大，用 MEDIUMTEXT；MySQL 侧也可换 JSON 类型做校验
    refs_json             MEDIUMTEXT   NULL,
    -- 会话内顺序号 0..N：前端按它排序，保证同一毫秒内创建的消息顺序稳定
    position              INTEGER      NOT NULL,
    -- 创建时间：由数据库默认值兜底
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 软删除：保留消息便于审计与恢复
    deleted_at            TIMESTAMP    NULL
-- 与 conversation 保持同一字符集与存储引擎，避免 JOIN 时字符集隐式转换导致索引失效
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 按会话查消息（按 position 排）
-- 联合索引 (conversation_id, position)：最左前缀先定位会话，第二列直接满足 ORDER BY position
CREATE INDEX idx_msg_conv ON message(conversation_id, position);
-- 单条按 id 查
-- 按角色过滤（例如后台统计用户提问数），索引避免全表扫描
CREATE INDEX idx_msg_role ON message(role);
