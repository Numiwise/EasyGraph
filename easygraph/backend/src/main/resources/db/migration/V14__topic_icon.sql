-- ============================================================================
-- V14 迁移：topic 加 icon 列（主题卡片徽标）
-- ============================================================================
--
-- 背景（与 V12__sub_topic_icon.sql 同源问题）：
--   V12 给 sub_topic 加了 icon 列，但 topic 表自身的 icon 列漏了。
--   原因：V1__init.sql 是照着当时的 schema.sql 抄的，而 schema.sql 的 topic 表
--   是在 V12 之前写的 —— 里面没有 icon。V12 只补了 sub_topic，忘了 topic。
--
-- 为什么存量环境没暴露这个 bug：
--   本地开发库的 topic 表是早期由 spring.sql.init（schema.sql）建的，
--   那份 schema.sql 里有 icon 列，所以老库一直有。
--   但全新部署（空库 + Flyway 从 V1 跑）走的只有 V1__init.sql，
--   topic 表天生没有 icon —— 而 TopicMapper 的 SELECT 里带了 icon，
--   于是启动后第一个查主题的请求就报：
--     Unknown column 'icon' in 'field list'
--   本迁移把这个缺口补上，让全新部署与存量库结构一致。
--
-- 列长度说明：
--   与本地存量库保持一致（VARCHAR(8)），能放下 1 个汉字或 1-2 个 emoji。
--   V12 给 sub_topic 用的是 VARCHAR(16)，两者不冲突，各自按需。
-- ============================================================================

-- 追加可空列：NULL 表示"尚未生成徽标"，前端走兜底展示
ALTER TABLE topic ADD COLUMN icon VARCHAR(8) NULL;

-- ===== 存量数据回填：取主题名的第 1 个字作为徽标 =====
-- 与 V12 的 sub_topic 回填保持同一套语义，首页卡片风格统一。
-- 只回填"还没有徽标"的行：条件里同时容纳 NULL 和空字符串两种脏值形态
UPDATE topic
-- 用 LEFT(title, 1) 取首字符：Unicode 截断交给 DB 的字符集实现
SET icon = LEFT(title, 1)
WHERE (icon IS NULL OR icon = '')
  -- 标题为 NULL 时 LEFT 会返回 NULL，先排除以免写入无意义的空值
  AND title IS NOT NULL
  -- 标题为空串同样无法取首字，排除
  AND title <> '';
