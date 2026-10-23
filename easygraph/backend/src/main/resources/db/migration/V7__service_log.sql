-- ============================================================
-- V7__service_log.sql —— 服务日志（llm-service 等外部服务推来的日志）
-- ============================================================
-- 为什么需要这张表？
--   AdminLogController 目前的日志全部是"运行期投影"——把 ingest_track /
--   qa_trace / conversation / topic_file 四张业务表的最近记录拼成统一行结构。
--   这覆盖不了"Python侧的运行日志"（例如 llm-service 每个工作流节点的耗时、
--   报错），而那恰恰是排查问题最需要的信息。
--
--   llm-service 的 log_sink.py 会把它的日志批量 POST 到 /api/admin/log/ingest，
--   由本表落地，再被 AdminLogController 投影出去。
--
-- 字段与投影层的对齐：module / event / level / message / topic_id /
--   request_id / created_at 是投影时要用的，其余为补充信息。

-- 服务日志表：一行 = 外部服务上报的一条结构化日志；写入是批量 INSERT，读取按时间/模块筛
-- IF NOT EXISTS 保证 DDL 幂等，重复执行不会中断迁移
CREATE TABLE IF NOT EXISTS service_log (
    -- 自增 BIGINT：日志量最大且无需外部引用，自增主键写入顺序性好、索引不碎片
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    -- 来源服务名（llm-service / lightrag / …）
    -- VARCHAR(64)：服务名是短标识，NOT NULL 保证每条日志都能追溯到来源
    service     VARCHAR(64)  NOT NULL,
    -- 模块名（例如某个工作流节点）；可空，未知模块不影响日志落库
    module      VARCHAR(64),
    -- 事件名（例如 node_start / node_end）；128 字符容纳较长事件 key
    event       VARCHAR(128),
    -- 日志级别 INFO/WARN/ERROR：16 字符够用，DEFAULT 'INFO' 避免发送方漏传时出现 NULL
    level       VARCHAR(16)  NOT NULL DEFAULT 'INFO',
    -- 日志正文用 TEXT（上限 64KB）：可能带堆栈，但不适合无限长
    message     TEXT,
    -- 关联主题：用于按主题过滤运行日志，可空（与业务无关的日志没有主题）
    topic_id    VARCHAR(64),
    -- 关联文档 id：LightRAG 侧 document_id 格式较长，给 128
    doc_id      VARCHAR(128),
    -- 链路追踪 id：与业务表 requestId 同名，便于跨表串联一次请求
    request_id  VARCHAR(64),
    -- 耗时毫秒 INT：单次节点耗时不会超过 INT 上限（约 24 天），用整型方便做聚合统计
    duration_ms INT,
    -- 该条日志自带的结构化附加信息（JSON 字符串）
    -- 用 TEXT 而非 JSON 类型：发送方格式可能不规范，宽松存储避免整批写入失败
    payload     TEXT,
    -- 日志产生时间（由发送方给，缺失则用入库时间）
    -- NOT NULL 让排序与区间查询稳定；发送方没给时应用侧补当前时间
    created_at  TIMESTAMP    NOT NULL,
    -- 软删除时间：NULL 表示未删除，便于"隐藏"噪声日志而不物理丢失
    deleted_at  TIMESTAMP,
    -- 主键约束：AUTO_INCREMENT 列必须是键
    PRIMARY KEY (id)
-- 未指定 ENGINE/CHARSET 时取 MySQL 默认值（8.0 默认 InnoDB + utf8mb4），与项目其他表一致
);

-- 按时间倒序翻页（日志页主查询）
CREATE INDEX idx_service_log_created ON service_log(created_at);
-- 按模块 + 级别筛选（排障时只看 ERROR）
CREATE INDEX idx_service_log_module ON service_log(module, level);
-- 按 requestId 拉一次请求的全链路日志
CREATE INDEX idx_service_log_request ON service_log(request_id);
-- 按主题过滤该主题相关的运行日志
CREATE INDEX idx_service_log_topic ON service_log(topic_id);
