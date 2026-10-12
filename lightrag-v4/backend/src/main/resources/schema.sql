-- ============================================================================
-- V4 lightrag schema（H2 dialect + MySQL 兼容模式）
-- ============================================================================
-- Spring Boot 启动时会自动执行此文件（application.yml 里 spring.sql.init.mode=always）
--
-- 为什么有这个文件？
--   - 默认 H2 是内存模式（jdbc:h2:mem:lightrag_v4），进程每次重启数据清零
--   - 启动时 Spring Boot 会跑这个 schema.sql，自动建表
--   - 这样 TopicService.insert(t) 才能正常 INSERT INTO topic ...
--
-- 改这张表的字段时，记得同时改：
--   - src/main/java/com/lightrag/v4/domain/Topic.java
--   - src/main/java/com/lightrag/v4/domain/SubTopic.java
--   - mapper/SubTopicMapper.xml（如果用到了 SELECT）
-- ============================================================================

CREATE TABLE IF NOT EXISTS topic (
    id                    VARCHAR(36)  PRIMARY KEY,           -- UUID，由 MP @TableId(ASSIGN_UUID) 生成
    title                 VARCHAR(255) NOT NULL,             -- 主题显示名
    description           CLOB,                               -- 长文本描述
    status                VARCHAR(32)  NOT NULL DEFAULT 'draft',
                                                              -- 当前状态：
                                                              --   draft         刚创建
                                                              --   building      LLM 拆子主题进行中
                                                              --   ready         拆分完成可用
                                                              --   deleted       软删除
    sub_topic_strategy    VARCHAR(32)  NOT NULL DEFAULT 'llm_auto',
                                                              -- 'llm_auto' 或 'user_defined'
    sub_topic_count       INT          NOT NULL DEFAULT 0,   -- 子主题数量（拆完后写入）
    master_merge_enabled  BOOLEAN      NOT NULL DEFAULT TRUE,
    prompt_profile        VARCHAR(64)  NOT NULL DEFAULT 'general_zh',
    review_required      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at            TIMESTAMP    NOT NULL,
    updated_at            TIMESTAMP    NOT NULL,
    deleted_at            TIMESTAMP    NULL                 -- 软删时间，未删为 NULL
);

CREATE INDEX IF NOT EXISTS idx_topic_status ON topic(status);
CREATE INDEX IF NOT EXISTS idx_topic_created ON topic(created_at);

CREATE TABLE IF NOT EXISTS sub_topic (
    id                    VARCHAR(36)  PRIMARY KEY,           -- UUID
    topic_id              VARCHAR(36)  NOT NULL,             -- 父主题 id（逻辑外键）
    name                  VARCHAR(255) NOT NULL,             -- 子主题名
    description           CLOB,
    order_idx             INT          NOT NULL DEFAULT 0,   -- 列表排序位置
    lightrag_instance_id  VARCHAR(128),                      -- 对应 LightRAG 容器名
    neo4j_label           VARCHAR(128),                      -- Neo4j label
    status                VARCHAR(32)  NOT NULL DEFAULT 'pending',
                                                              -- 'pending' / 'extracted'
    prompt_profile        VARCHAR(64),                       -- 抽取模板
    finalized_at          TIMESTAMP    NULL,                -- 锁死时间（V4 未启用，预留）
    -- DEFAULT now() 兜底：实体没映射 createdAt 时让 DB 自动填
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_sub_topic_topic ON sub_topic(topic_id);
