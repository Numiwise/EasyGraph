-- ============================================================================
-- V11 迁移：给每个主题补一个系统内置的「其他」子主题 + 回填孤儿文档归属
-- ============================================================================
--
-- 用户需求（原文）：
--   "要求，每个主题创建时，必须有个其他的子主题（不受用户自定义影响），
--    要求文档上传后，用户选主题后，子主题默认是其他，除非他修改，他也可以让LLM决定归属。
--    因此，文档管理里面，所有记录必须有子主题，而不能是主题总图。
--    实际上是一张图，但是子主题会过滤前端的图谱视图。"
--
-- 为什么要迁移而不是只在代码里兜底？
--   历史 topic_file 里有一批 sub_topic_id IS NULL 的记录（"主题总图"文档）。
--   壳在抽取完成后按 sub_<subTopicId> 额外 label 打标，子主题为空就不打 sub_ label，
--   于是这些文档的实体在任何子图视图里都看不到 —— 它们是"隐身"的。
--   光靠代码兜底只能管住新上传的，存量必须在这里一次性归位。
--
-- 三步：
--   1) sub_topic 加 is_system 列（标记哪个是系统兜底子主题，靠列而不是靠名字）
--   2) 给还没有系统子主题的 topic 各插一条 name='其他' / is_system=TRUE 的记录
--   3) 把 sub_topic_id IS NULL 的 topic_file 挂到该主题的「其他」上
--
-- 为什么第 3 步要放在 Java 里做而不在 SQL 里做？
--   id 必须与 entity 层 @TableId(ASSIGN_UUID) 的风格一致（V1..V10 里所有业务主键
--   都是 'st_'/'tf_' 前缀的 UUID 字符串），SQL 里手拼不出同样格式 + 也不该把
--   生成规则复制一份到 SQL。所以第 3 步改为：SQL 只补 is_system 列和子主题，
--   topic_file 的回填交给一个 ApplicationRunner（见 TopicService.backfillOrphanDocs）
--   —— 它和迁移同一次启动执行，语义等价但主键规则唯一。
-- ============================================================================

-- ===== 1) 加 is_system 列 =====
-- BOOLEAN 存 TINYINT(1)：历史行一律 FALSE（普通子主题）
-- ALTER TABLE ADD COLUMN 是 DDL，MySQL 8 会以 INSTANT/INPLACE 方式加列；此处不加 IF NOT EXISTS，
-- 因为 Flyway 用 flyway_schema_history 保证每个版本只执行一次，重复执行本身不会发生
ALTER TABLE sub_topic ADD COLUMN is_system BOOLEAN NOT NULL DEFAULT FALSE;

-- 按 topic_id 查时经常要挑出系统子主题，补一个索引（配合 idx_sub_topic_topic 用）
-- 联合索引最左前缀是 topic_id，因此单按 topic_id 查询也能复用这个索引
CREATE INDEX idx_sub_topic_system ON sub_topic(topic_id, is_system);

-- ===== 2) 给存量主题补「其他」子主题 =====
-- 只给"一条系统子主题都没有"的主题插；已有系统子主题的主题（新建的）跳过，避免重复。
-- order_idx 取 999：排在所有 LLM 子主题之后，界面上永远在最后一行。
-- lightrag_instance_id / neo4j_label 沿用 g0<idx+1>_<topicId> 约定，
-- 但下标用主题内子主题总数（这里固定 99，保证不与 g01..g12 撞）。
-- 说明：这两个字段在单 LightRAG 方案下已不参与实际调度（真实切片只看 sub_<id>），
--       保留只是为了和历史数据形状一致。
-- INSERT ... SELECT：用查询结果批量造行，"为每个缺兜底子主题的主题插一行"，一条 SQL 搞定
INSERT INTO sub_topic (
    -- 目标列清单：只写需要的列，未列出的列走表定义里的 DEFAULT
    id, topic_id, name, description, order_idx,
    -- 第二组列：历史实例 id / Neo4j label / 初始状态 / 系统标记 / 时间戳
    lightrag_instance_id, neo4j_label, status, is_system,
    -- 时间列由 SELECT 里给 CURRENT_TIMESTAMP，避免依赖列的默认值写法差异
    created_at, updated_at
-- 列清单结束，进入 SELECT 数据源部分
)
-- SELECT 部分必须与上面 11 个目标列一一对应、顺序一致
SELECT
    -- 主键在 SQL 里拼不出来 Java 侧的 UUID 风格时至少保证形状一致：st_ + 去横线 UUID
    CONCAT('st_', REPLACE(UUID(), '-', '')),
    -- 归属主题：取自外层 topic 表的当前行
    t.id,
    -- 固定名称「其他」：系统兜底子主题
    '其他',
    -- 描述说明该子主题的用途，前端卡片会展示
    '系统兜底子主题：用户未指定子主题、或 AI 无法判定归属的文档统一归到这里',
    -- 999：保证在所有 LLM 生成子主题（一般 0..N）之后，界面沉底
    999,
    -- 历史实例名约定 g099_<topicId>，与 g01..g12 不冲突
    CONCAT('g099_', t.id),
    -- Neo4j label 同值，仅为兼容历史数据形状
    CONCAT('g099_', t.id),
    -- 初始状态 pending：与该主题其他子主题一致，等抽取流程推进
    'pending',
    -- TRUE 表示这是系统内置、不受用户自定义影响的兜底子主题
    TRUE,
    -- 创建时间取当前时间
    CURRENT_TIMESTAMP,
    -- 更新时间同创建时间
    CURRENT_TIMESTAMP
-- 数据来源：遍历所有主题
FROM topic t
-- 反连接（anti-join）写法：目标行不存在时才算匹配，保证幂等、可重复执行不产生重复数据
WHERE NOT EXISTS (
    -- 已有系统子主题的主题直接排除（比对的是同一个 topic_id 且 is_system=TRUE）
    SELECT 1 FROM sub_topic s WHERE s.topic_id = t.id AND s.is_system = TRUE
-- 闭合第一个 NOT EXISTS 子查询
)
  -- 第二重保护：即使 is_system 标记没写上，只要已存在同名「其他」也跳过，避免重名兜底子主题
  AND NOT EXISTS (
    -- 同名判断用 name = '其他'，与业务上"每个主题只能有一个其他"的约束呼应
    SELECT 1 FROM sub_topic s2 WHERE s2.topic_id = t.id AND s2.name = '其他'
-- 收尾：闭合 NOT EXISTS 子查询与 INSERT 语句
);

-- ===== 3) 孤儿文档回填见 TopicService#backfillOrphanDocs =====
-- （ApplicationRunner：Spring 启动时跑一次，把 topic_file.sub_topic_id IS NULL
--   的记录挂到该主题的「其他」子主题上，并给 Neo4j 补打 sub_<otherId> label。
--   放 Java 而不是 SQL 的原因见文件头说明。）
