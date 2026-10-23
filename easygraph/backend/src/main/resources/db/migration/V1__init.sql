-- ============================================================================
-- Flyway V1 迁移：建 topic / sub_topic / ingest_track 三张表（MySQL）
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

-- ===== topic 表：主题主表。一行 = 一个用户创建的主题（= LightRAG 的一个 workspace）=====
-- utf8mb4 字符集：中文 + emoji 必需；用 utf8（3 字节）存不下 emoji，插入直接报错
CREATE TABLE IF NOT EXISTS topic (
    -- 主键：UUID 字符串。MP @TableId(ASSIGN_UUID) 生成，不用自增是为了分布式安全 + 不暴露数量
    id                    VARCHAR(64)  PRIMARY KEY,
    -- 标题：Home 卡片 / 主题页头部展示；为空会渲染出无名卡片，故 NOT NULL
    title                 VARCHAR(512) NOT NULL,
    -- 长描述：用户 + LLM 在创建环节共同生成的主题简介；可空 = 允许只填标题先建主题（MySQL TEXT 上限 64KB）
    description           TEXT,
    -- 生命周期状态机：draft → building → ready（→ deleted 软删），合法值 draft/building/ready/deleted
    -- 前端按它过滤；错值会导致主题永远不 ready、图谱入口不出现
    status                VARCHAR(32)  NOT NULL DEFAULT 'draft',
    -- 子主题拆分策略：llm_auto（LLM 自动拆）或 user_defined（用户手定）—— 决定创建流程走哪条分支
    sub_topic_strategy    VARCHAR(32)  NOT NULL DEFAULT 'llm_auto',
    -- 子主题数量：LLM 拆分完成后回填，前端展示用
    sub_topic_count       INTEGER      NOT NULL DEFAULT 0,
    -- 总图合并开关：TRUE 时总图包含全部子主题的实体，FALSE 时各子图独立
    master_merge_enabled  BOOLEAN      NOT NULL DEFAULT TRUE,
    -- 抽取 prompt profile 名：映射到 LightRAG PROMPT_DIR/entity_type/ 下的模板
    prompt_profile        VARCHAR(64)  NOT NULL DEFAULT 'general_zh',
    -- 抽取结果是否需要人工审核（预留开关）
    review_required      BOOLEAN      NOT NULL DEFAULT TRUE,
    -- 创建时间：Home 卡片按它倒序
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 更新时间：任何写操作都会刷新（MP 自动填充）
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 软删时间：未删为 NULL；查询统一 WHERE deleted_at IS NULL
    deleted_at            TIMESTAMP    NULL
-- 表级选项：InnoDB（事务 + 行锁）+ utf8mb4（emoji）+ unicode_ci（中文比较），分号结束 DDL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 状态索引（前端按 ready/draft 过滤）
CREATE INDEX idx_topic_status ON topic(status);
-- 按创建时间倒序索引（Home 卡片按时间排序）
CREATE INDEX idx_topic_created ON topic(created_at);

-- ===== sub_topic 表：子主题表。一行 = 主题下的一个子主题（= Neo4j 里的一个 sub_<id> label）=====
CREATE TABLE IF NOT EXISTS sub_topic (
    -- 主键：UUID 字符串，前缀 st_
    id                    VARCHAR(64)  PRIMARY KEY,
    -- 父主题 id：逻辑外键指向 topic.id；删主题时靠它级联软删子主题
    -- 不能为 NULL：为空的子主题成了孤儿，主题页里任何地方都不会显示它
    topic_id              VARCHAR(64)  NOT NULL,
    -- 子主题名：LLM 拆分结果或用户输入，子主题卡片标题
    name                  VARCHAR(512) NOT NULL,
    -- 子主题描述：LLM 对该子主题范围的说明，用户可改
    description           TEXT,
    -- 排序序号：子主题列表展示顺序（系统「其他」固定 999 沉底）
    order_idx             INTEGER      NOT NULL DEFAULT 0,
    -- 历史字段：多 LightRAG 容器方案的容器名；单实例方案下不再参与调度，仅为兼容保留
    -- 新数据恒为 NULL，不要拿它做路由；否则单实例环境下查不到任何结果
    lightrag_instance_id  VARCHAR(128),
    -- 历史字段：原方案的 Neo4j label；单实例方案下真实切片只看 sub_<subTopicId>
    -- 同样只兼容旧数据用，新数据为 NULL，据此过滤会漏掉新写入的子图
    neo4j_label           VARCHAR(128),
    -- 子主题状态机：pending（待抽取）→ extracted（抽取完成）；错值会让子图视图拿不到数据
    status                VARCHAR(32)  NOT NULL DEFAULT 'pending',
    -- 子主题级 prompt profile 覆盖（NULL = 沿用主题级）
    prompt_profile        VARCHAR(64),
    -- 子主题定型时间（LLM 拆分确认后写，预留）
    finalized_at          TIMESTAMP    NULL,
    -- 创建时间
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 更新时间
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 软删时间：未删为 NULL
    deleted_at            TIMESTAMP    NULL
-- 表级选项同上：InnoDB + utf8mb4；分号结束 sub_topic 建表语句
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 按父主题查（TopicService 经常按 topic_id 拉子主题列表）
CREATE INDEX idx_sub_topic_topic ON sub_topic(topic_id);
-- 按状态过滤（哪些子主题已经 ready / extracted）
CREATE INDEX idx_sub_topic_status ON sub_topic(status);

-- ===== ingest_track 表（P6 新增：把 IngestTracker 从内存搬到数据库）=====
-- 之前 IngestTracker 是 ConcurrentHashMap，重启清零。
-- 改成 DB 后：重启不丢，前端轮询 /api/ingest/{trackId} 不会 404。
CREATE TABLE IF NOT EXISTS ingest_track (
    -- 主键：trackId，"trk_" 前缀 UUID，前端轮询接口用它定位
    -- 不能为空且唯一；重复会让两次上传共用一条进度，前端看到的是别人的进度
    id                    VARCHAR(64)  PRIMARY KEY,
    -- 所属主题：上传时用户选的主题，按主题聚合上传历史
    -- 不能为 NULL，否则该条记录不属于任何主题，主题页上传 tab 里看不到它
    topic_id              VARCHAR(64)  NOT NULL,
    -- 原始文件名：上传历史列表展示
    filename              VARCHAR(512) NOT NULL,
    -- 阶段状态机：init（排队）→ uploading（上传中）→ classifying（分类）→ uploading_to_lightrag（写入图谱）
    -- → done（完成）/ failed（失败）。写成枚举外的值，前端进度条会卡住或直接跳失败。
    -- 默认 init：新建记录天然处于"排队"，前端首帧就有可显示的阶段名。
    stage                 VARCHAR(32)  NOT NULL DEFAULT 'init',
    -- 进度百分比：0-100，前端进度条直接渲染
    progress              INTEGER      NOT NULL DEFAULT 0,
    -- 当前阶段的一句话描述：进度条旁的文案，告诉用户"现在在干什么"
    -- 允许为空（老数据没写），前端兜底直接显示阶段 key
    note                  TEXT,
    -- 事件流（append-only）：形如 [{at, stage, progress, note}, ...]，每次阶段变化追加一条
    -- 用于审计 + 前端"详细过程"展开；JSON 类型自带结构校验，写坏数据会当场报错而不是留给前端炸
    -- 不能为 NULL：没有事件流，前端展开"详细过程"时会因取不到数组而报错
    events                JSON        NOT NULL,
    -- 创建时间
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 更新时间：每次事件追加时刷新
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
-- 表级选项同上；此处没有软删列，因为 ingest_track 是只追加的上传台账
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 按 topic 拉上传历史（TopicView 上传 tab 用）
CREATE INDEX idx_ingest_track_topic ON ingest_track(topic_id);
-- 按更新时间倒序（看最新进度）
CREATE INDEX idx_ingest_track_updated ON ingest_track(updated_at);
