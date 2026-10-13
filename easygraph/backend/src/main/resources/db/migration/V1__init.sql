-- ============================================================================
-- V4 Flyway V1 迁移：建 topic / sub_topic / ingest_track 三张表（MySQL）
-- ============================================================================
-- 一句话：把 schema.sql 里的 H2 dialect 改成 MySQL dialect 8.0+。
--
-- 谁跑它？
--   - Flyway 自动（Spring Boot 启动时检测到 Flyway bean 就跑）
--   - 仅在 profile=prod 时启用（H2 模式仍走 schema.sql）
--
-- 关键概念（给初学者看）
--
-- (1) Flyway 命名约定
--     V<version>__<desc>.sql = V1__init.sql / V2__add_xxx.sql
--     版本号顺序执行；已执行过的 version 不会重跑。
--     命名错了 Flyway 直接报错，强制规范化。
--
-- (2) MySQL vs Postgres vs H2 dialect 差异
--     - BOOLEAN         MySQL 用 TINYINT(1) 或直接 BOOLEAN（MySQL 8 关键字兼容）；这里用 BOOLEAN
--     - TEXT            MySQL / Postgres 都有；H2 用 CLOB
--     - TIMESTAMP       三家都有
--     - JSON            MySQL 5.7+ / Postgres 都有（Postgres 还叫 JSONB）
--     - VARCHAR N       兼容
--
-- (3) ingest_track.events JSON
--     events 是数组 [{at, stage, progress, note}, ...]。
--     MySQL 用 JSON 类型，比 TEXT + JSON.parse 强（带 JSON 校验）。
--
-- ============================================================================

-- ===== topic 表 =====
CREATE TABLE IF NOT EXISTS topic (
    id                    VARCHAR(64)  PRIMARY KEY,            -- UUID 字符串（MP @TableId ASSIGN_UUID）
    title                 VARCHAR(512) NOT NULL,                -- 主题标题
    description           TEXT,                                -- 长描述（MySQL TEXT = 64KB）
    status                VARCHAR(32)  NOT NULL DEFAULT 'draft',-- draft/building/ready/deleted
    sub_topic_strategy    VARCHAR(32)  NOT NULL DEFAULT 'llm_auto',
    sub_topic_count       INTEGER      NOT NULL DEFAULT 0,
    master_merge_enabled  BOOLEAN      NOT NULL DEFAULT TRUE,
    prompt_profile        VARCHAR(64)  NOT NULL DEFAULT 'general_zh',
    review_required      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at            TIMESTAMP    NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 状态索引（前端按 ready/draft 过滤）
CREATE INDEX idx_topic_status ON topic(status);
-- 按创建时间倒序索引（Home 卡片按时间排序）
CREATE INDEX idx_topic_created ON topic(created_at);

-- ===== sub_topic 表 =====
CREATE TABLE IF NOT EXISTS sub_topic (
    id                    VARCHAR(64)  PRIMARY KEY,
    topic_id              VARCHAR(64)  NOT NULL,                -- 父主题 id
    name                  VARCHAR(512) NOT NULL,
    description           TEXT,
    order_idx             INTEGER      NOT NULL DEFAULT 0,
    lightrag_instance_id  VARCHAR(128),                      -- 对应 LightRAG 容器名
    neo4j_label           VARCHAR(128),                      -- Neo4j label
    status                VARCHAR(32)  NOT NULL DEFAULT 'pending',
    prompt_profile        VARCHAR(64),
    finalized_at          TIMESTAMP    NULL,
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at            TIMESTAMP    NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 按父主题查（TopicService 经常按 topic_id 拉子主题列表）
CREATE INDEX idx_sub_topic_topic ON sub_topic(topic_id);
-- 按状态过滤（哪些子主题已经 ready / extracted）
CREATE INDEX idx_sub_topic_status ON sub_topic(status);

-- ===== ingest_track 表（P6 新增：把 IngestTracker 从内存搬到数据库）=====
-- 之前 IngestTracker 是 ConcurrentHashMap，重启清零。
-- 改成 DB 后：重启不丢，前端轮询 /api/ingest/{trackId} 不会 404。
CREATE TABLE IF NOT EXISTS ingest_track (
    id                    VARCHAR(64)  PRIMARY KEY,           -- trackId（"trk_xxx"）
    topic_id              VARCHAR(64)  NOT NULL,             -- 上传时所属主题
    filename              VARCHAR(512) NOT NULL,
    stage                 VARCHAR(32)  NOT NULL DEFAULT 'init',
                                                                -- init / uploading / classifying
                                                                -- / uploading_to_lightrag / done / failed
    progress              INTEGER      NOT NULL DEFAULT 0,
    note                  TEXT,                                -- 当前阶段描述
    events                JSON        NOT NULL,
                                                                -- 事件流 [{at, stage, progress, note}, ...]
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 按 topic 拉上传历史（TopicView 上传 tab 用）
CREATE INDEX idx_ingest_track_topic ON ingest_track(topic_id);
-- 按更新时间倒序（看最新进度）
CREATE INDEX idx_ingest_track_updated ON ingest_track(updated_at);