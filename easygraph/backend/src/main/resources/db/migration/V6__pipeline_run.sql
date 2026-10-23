-- ============================================================
-- V6__pipeline_run.sql —— 壳侧管线运行记录
-- ============================================================
-- 为什么需要这张表？
--   LightRAG 内部有自己的处理管线，但那是它内部的事，前端看不到进度。
--   壳现在把"抽取"和"回答"两条流程都显式建模成管线，每一步都落一行记录，
--   前端据此渲染进度条，运营日志也据此展示。
--
-- 与 ingest_track 的区别：
--   ingest_track —— 只管"文件上传抽取"这一条老链路（进度百分比 + 事件流）
--   pipeline_run —— 壳的统一管线抽象，抽取和回答都往这里写，可查队列积压
--
-- 命名说明：V1~V5 是历史迁移，不改名（Flyway 已发布的脚本不可变更，
--   改名会导致 checksum 校验失败）。V6 是本次新增。

-- 管线运行表：一行 = 一次抽取/回答任务的运行状态快照，前端进度条与队列监控都读它
-- IF NOT EXISTS 保证 DDL 幂等
CREATE TABLE IF NOT EXISTS pipeline_run (
    -- 主键 VARCHAR(64)：应用生成（带前缀的 UUID），与业务 id 风格统一
    id            VARCHAR(64)  NOT NULL,
    -- 管线类型：extract（抽取）/ answer（回答）
    -- 16 字符足够区分两种枚举，NOT NULL 便于按 kind 建联合索引
    kind          VARCHAR(16)  NOT NULL,
    -- 运行状态：queued（排队中）/ running（执行中）/ done / failed
    -- DEFAULT 'queued'：落库即入队，无需调用方显式指定初始状态
    status        VARCHAR(16)  NOT NULL DEFAULT 'queued',
    -- 当前阶段 key（与代码里的阶段枚举对应）
    -- 可空：任务尚未开始执行时没有阶段
    stage         VARCHAR(32),
    -- 0-100 整数进度
    -- 用 INT 存百分比而非 varchar：可直接比较大小、画进度条，NOT NULL DEFAULT 0 保证初始值
    progress      INT          NOT NULL DEFAULT 0,
    -- 关联业务 id
    -- 主题 id：按主题筛管线的入口，可空（系统级任务无主题）
    topic_id      VARCHAR(64),
    -- 子主题 id：可空，NULL 表示主题级任务
    sub_topic_id  VARCHAR(64),
    -- 抽取管线 = topic_file.id；回答管线 = qa_trace.qa_id
    -- 用 128 长度冗余，因为来源表主键宽度可能变化
    ref_id        VARCHAR(128),
    -- 冗余存一份标题/问题，方便列表直接展示（不 join 业务表）
    -- 512 字符覆盖长标题；这是典型的"读多写多但可接受冗余"的反范式设计
    title         VARCHAR(512),
    -- 链路追踪 id（与日志面板的 requestId 同一个）
    -- 64 字符与 service_log.request_id 同宽，便于跨表 join 出一条链路
    request_id    VARCHAR(64),
    -- 阶段快照 JSON：[{key,label,progress,status,note,at}, ...]
    -- 用 TEXT 存整段 JSON：结构随阶段增减而变化，不适合拆成固定列
    stages_json   TEXT,
    -- 失败原因（status=failed 时有值）
    -- VARCHAR(1024)：错误信息通常较短，给 1KB 足够且不占用大字段存储
    error         VARCHAR(1024),
    -- 队列序号（Redis LPUSH 的位置信息，用于看积压）
    -- BIGINT：队列序号可能持续增长，用大整数避免溢出
    queue_seq     BIGINT,
    -- 开始执行时间：可空，排队中尚未开始
    started_at    TIMESTAMP,
    -- 结束时间：可空，运行中尚未结束；与 started_at 相减可算耗时
    finished_at   TIMESTAMP,
    -- 创建时间：NOT NULL，队列按它排序判断先后
    created_at    TIMESTAMP    NOT NULL,
    -- 更新时间：状态每次推进都刷新，前端轮询据此判断有无变化
    updated_at    TIMESTAMP    NOT NULL,
    -- 软删除时间：NULL 表示未删，历史运行记录可保留待查
    deleted_at    TIMESTAMP
-- 右括号结束字段定义列表；未写 ENGINE 时使用 MySQL 默认 InnoDB
);

-- 按管线类型 + 状态筛（"还有多少抽取任务在排队/运行"）
CREATE INDEX idx_pipeline_kind_status ON pipeline_run(kind, status);
-- 按主题看该主题的所有运行记录
CREATE INDEX idx_pipeline_topic ON pipeline_run(topic_id);
-- 按业务 id 反查（从文档/问答详情跳转到管线进度）
CREATE INDEX idx_pipeline_ref ON pipeline_run(ref_id);
-- 按 requestId 串起链路日志
CREATE INDEX idx_pipeline_request ON pipeline_run(request_id);
-- 按创建时间倒序展示最近运行
CREATE INDEX idx_pipeline_created ON pipeline_run(created_at);
