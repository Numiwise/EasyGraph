-- =====================================================
-- V4 lightrag schema (H2 dialect + MySQL 兼容模式)
-- =====================================================
-- Spring Boot 启动时会自动执行此文件（spring.sql.init.mode=always）

CREATE TABLE IF NOT EXISTS topic (
    id                    VARCHAR(36)  PRIMARY KEY,
    title                 VARCHAR(255) NOT NULL,
    description           CLOB,
    status                VARCHAR(32)  NOT NULL DEFAULT 'draft',
    sub_topic_strategy    VARCHAR(32)  NOT NULL DEFAULT 'llm_auto',
    sub_topic_count       INT          NOT NULL DEFAULT 0,
    master_merge_enabled  BOOLEAN      NOT NULL DEFAULT TRUE,
    prompt_profile        VARCHAR(64)  NOT NULL DEFAULT 'general_zh',
    review_required      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at            TIMESTAMP    NOT NULL,
    updated_at            TIMESTAMP    NOT NULL,
    deleted_at            TIMESTAMP    NULL
);

CREATE INDEX IF NOT EXISTS idx_topic_status ON topic(status);
CREATE INDEX IF NOT EXISTS idx_topic_created ON topic(created_at);

CREATE TABLE IF NOT EXISTS sub_topic (
    id                    VARCHAR(36)  PRIMARY KEY,
    topic_id              VARCHAR(36)  NOT NULL,
    name                  VARCHAR(255) NOT NULL,
    description           CLOB,
    order_idx             INT          NOT NULL DEFAULT 0,
    lightrag_instance_id  VARCHAR(128),
    neo4j_label           VARCHAR(128),
    status                VARCHAR(32)  NOT NULL DEFAULT 'pending',
    prompt_profile        VARCHAR(64),
    finalized_at          TIMESTAMP    NULL,
    created_at            TIMESTAMP    NOT NULL,
    updated_at            TIMESTAMP    NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_sub_topic_topic ON sub_topic(topic_id);