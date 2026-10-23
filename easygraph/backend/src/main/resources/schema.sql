-- ============================================================================
-- lightrag schema（H2 dialect + MySQL 兼容模式）
-- ============================================================================
-- Spring Boot 启动时会自动执行此文件（application.yml 里 spring.sql.init.mode=always）
--
-- 为什么有这个文件？
--   - 默认 H2 是内存模式（jdbc:h2:mem:easygraph），进程每次重启数据清零
--   - 启动时 Spring Boot 会跑这个 schema.sql，自动建表
--   - 这样 TopicService.insert(t) 才能正常 INSERT INTO topic ...
--
-- 改这张表的字段时，记得同时改：
--   - src/main/java/com/lightrag/easygraph/domain/Topic.java
--   - src/main/java/com/lightrag/easygraph/domain/SubTopic.java
--   - mapper/SubTopicMapper.xml（如果用到了 SELECT）
-- ============================================================================

-- CREATE TABLE IF NOT EXISTS：DDL 幂等写法，表已存在时静默跳过，重启不会因"表已存在"而失败
-- 注意本文件不是 Flyway 迁移脚本（没有 V<n>__ 前缀），它由 spring.sql.init 直接执行；
-- 真正带版本管理的是 db/migration 下的 V1__init.sql 等文件（Flyway 约定：V<版本>__<描述>.sql
-- 按版本号升序执行且每个版本只执行一次，已执行脚本不可再改动）
CREATE TABLE IF NOT EXISTS topic (
    -- 主键用 VARCHAR(36) 存 UUID 文本：分布式环境下不依赖 DB 自增，也不会暴露数据量
    -- 值由 MyBatis-Plus 的 @TableId(ASSIGN_UUID) 生成，长度恰好等于带连字符的 UUID 字符串
    id                    VARCHAR(36)  PRIMARY KEY,
    -- 标题 255：卡片与页面头部展示够用；NOT NULL 避免渲染出无名主题
    -- 这一列就是用户在"新建主题"里填的主题显示名
    title                 VARCHAR(255) NOT NULL,
    -- CLOB 是 H2 的"大文本"类型（对应 MySQL 的 TEXT）；描述可能很长，不适合 VARCHAR
    -- 存主题的长文本描述，前端主题详情页头部直接展示
    description           CLOB,
    -- 状态用 VARCHAR(32) 而非 ENUM：ENUM 增删值要改表结构（DDL），VARCHAR + 代码校验更灵活
    -- 取值：draft 刚创建 / building LLM 拆子主题进行中 / ready 拆分完成可用 / deleted 软删除
    status                VARCHAR(32)  NOT NULL DEFAULT 'draft',
    -- 拆分策略枚举值：DEFAULT 让新建行无需显式赋值，也保证历史 INSERT 不漏字段
    -- 取值只有两种：llm_auto（让模型自动拆）或 user_defined（用户手写子主题）
    sub_topic_strategy    VARCHAR(32)  NOT NULL DEFAULT 'llm_auto',
    -- 计数列用 INT 而非字符串：计数需要排序/统计，数值类型可直接比较且省空间
    -- 语义是"这个主题已拆出多少个子主题"，拆分完成后回写，前端卡片据此显示数量
    sub_topic_count       INT          NOT NULL DEFAULT 0,
    -- BOOLEAN 在 H2/MySQL 底层是 TINYINT(1)：只占 1 字节，DEFAULT TRUE 表示默认开启总图合并
    master_merge_enabled  BOOLEAN      NOT NULL DEFAULT TRUE,
    -- profile 名 64 字符足够；它只是"模板标识"，不是模板正文，所以用 VARCHAR 而非 CLOB
    prompt_profile        VARCHAR(64)  NOT NULL DEFAULT 'general_zh',
    -- ：主题级抽取提示词正文（用户在主题页编辑；落盘到 LightRAG 的 entity_type/{workspace}.yml）
    -- CLOB 存提示词正文：提示词可达数 KB，超过 VARCHAR 的常规长度，用大文本类型更安全
    extract_prompt        CLOB,
    -- 审核开关（预留）：BOOLEAN + DEFAULT，避免历史数据出现 NULL 三态判断
    review_required      BOOLEAN      NOT NULL DEFAULT TRUE,
    -- TIMESTAMP 记录创建时刻；这里没有 DEFAULT，由 MyBatis-Plus 自动填充统一写入
    created_at            TIMESTAMP    NOT NULL,
    -- 更新时间同理由 ORM 自动填充（update 时刷新），便于"最近活跃"排序
    updated_at            TIMESTAMP    NOT NULL,
    -- 软删除：用 deleted_at IS NULL 表达"未删"，比物理 DELETE 可回溯、可恢复
    -- 这一列存软删时间，没删过就是 NULL，列表查询靠它过滤掉已删主题
    deleted_at            TIMESTAMP    NULL
-- 右括号结束字段定义列表，分号结束整条 DDL 语句
);

-- 索引：按状态过滤（draft/building/ready），避免全表扫描；IF NOT EXISTS 保证重复执行幂等
CREATE INDEX IF NOT EXISTS idx_topic_status ON topic(status);
-- 索引：按创建时间倒序取列表，B-Tree 索引天然支持 ORDER BY created_at DESC
CREATE INDEX IF NOT EXISTS idx_topic_created ON topic(created_at);

-- 子主题表：一行 = 某主题下一个子主题，前端按它渲染子图卡片
CREATE TABLE IF NOT EXISTS sub_topic (
    -- 主键同样是 UUID 文本，长度 36 恰好等于带连字符的 UUID 字符串长度，由 ORM 自动生成
    id                    VARCHAR(36)  PRIMARY KEY,
    -- 逻辑外键（不建 FK 约束）：由应用保证一致性，避免 FK 带来的锁与迁移顺序问题
    -- 值指向 topic.id，表示这个子主题归属于哪个主题
    topic_id              VARCHAR(36)  NOT NULL,
    -- 子主题名：与主题标题同样给 255，满足长中文名称；LLM 拆分或用户手填都会写这里
    name                  VARCHAR(255) NOT NULL,
    -- 描述用大文本：LLM 生成的子主题范围说明通常较长
    description           CLOB,
    -- 排序用整数：order_idx 升序即为展示顺序，系统「其他」用 999 沉底
    order_idx             INT          NOT NULL DEFAULT 0,
    -- 历史遗留列：多实例方案下的容器名；单实例方案只作数据形状兼容，允许 NULL
    lightrag_instance_id  VARCHAR(128),
    -- 历史遗留列：Neo4j label 名；真实子图切片现在看 sub_<subTopicId>，此列可空
    neo4j_label           VARCHAR(128),
    -- 子主题状态：pending 待抽取 / extracted 已抽取完成，默认 pending；
    -- 上传抽取完成后由 IngestService 回写为 extracted，前端据此显示"已完成"
    status                VARCHAR(32)  NOT NULL DEFAULT 'pending',
    -- 系统标记列（而不是靠 name='其他' 判断）：改名不会破坏兜底逻辑
    -- TRUE 表示这是每个主题必有的「其他」兜底子主题
    is_system             BOOLEAN      NOT NULL DEFAULT FALSE,
    -- 徽标 16 字符：够放 1 个汉字或 1~2 个 emoji 组合字符
    -- 内容由 LLM 按子主题语义给出，卡片右上角就显示这个字/emoji；NULL 表示还没生成
    icon                  VARCHAR(16),
    -- 子主题级模板覆盖，NULL 表示继承主题级 prompt_profile
    prompt_profile        VARCHAR(64),
    -- 预留列：子主题定型时间；未启用所以允许 NULL
    finalized_at          TIMESTAMP    NULL,
    -- DEFAULT now() 兜底：实体没映射 createdAt 时让 DB 自动填
    -- DEFAULT CURRENT_TIMESTAMP：应用没传值时由数据库兜底，避免 NOT NULL 插入失败
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 更新时间同样给数据库默认值兜底；应用侧更新时会显式覆盖
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
-- 右括号结束字段定义，分号结束 DDL
);

-- 联合查询入口：按 topic_id 拉子主题列表是最热路径，索引避免全表扫描
CREATE INDEX IF NOT EXISTS idx_sub_topic_topic ON sub_topic(topic_id);
