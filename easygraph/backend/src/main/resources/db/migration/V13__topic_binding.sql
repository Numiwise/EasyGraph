-- ============================================================================
-- V13__topic_binding.sql —— 主题 ↔ 知识对象 映射表（壳侧主题过滤的唯一事实来源）
--
-- 背景（用户明确要求）：
--   LightRAG 是单实例、单 workspace（all_topics）的一张大图，它不认识"主题"。
--   壳在抽取完成后，必须把「这份文档产出的实体 / 关系 / chunk」与主题的对应
--   关系完整记录下来，AI 问答时才能按用户勾选的主题精确过滤召回结果，
--   避免单例大图"串主题"。
--
-- 设计约束：
--   1) 只存"标记"，不存正文/向量/图数据 —— 那些仍由 LightRAG 的依赖库
--      （Neo4j / Qdrant / PG）负责，壳不重复存储。
--   2) 一种对象一行，obj_key 是对象在该类型下的稳定主键：
--        entity   → entity_id（实体名）
--        relation → "<源实体>\u0001<目标实体>"（无序，两个方向归一成同一 key）
--        chunk    → chunk_id（doc-<md5>-chunk-NNN）
--   3) doc_md5 = LightRAG 文档 id 去掉 "doc-" 前缀（即 topic_file.share_key），
--      chunk 过滤直接用它比对，避免把 chunk id 全量塞进 IN 列表。
--   4) 唯一键保证重抽取幂等：同一主题下同一对象只留一行。
--
-- 索引说明：
--   uk_topic_binding      写入去重（重抽取 / 文档换主题时不会产生重复行）
--   idx_binding_type_key  问答时按「对象类型 + 主键」判断是否属于所选主题
--   idx_binding_topic_type 按主题批量取 key（一次问答一条 SQL）
--   idx_binding_doc       重抽取时按文档清理旧映射
-- ============================================================================

-- 映射表：一行 = "某主题（或子主题）拥有某个知识对象"；问答时据此做主题过滤
-- IF NOT EXISTS 让该 DDL 幂等，重复执行不会报"表已存在"
CREATE TABLE IF NOT EXISTS topic_binding (
    -- 自增 BIGINT 主键：本表写入量大、无需对外暴露，自增比 UUID 更省空间且写入更连续
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    -- 主题 id：与 topic.id 同宽 VARCHAR(64)，逻辑外键由应用维护
    topic_id      VARCHAR(64)  NOT NULL                COMMENT '主题 id',
    -- 子主题 id：NULL 表示这条映射只到主题级（不细分到子主题）
    sub_topic_id  VARCHAR(64)  NULL                    COMMENT '子主题 id（NULL=主题级）',
    -- 对象类型 16 字符：枚举 entity / relation / chunk，短类型列利于联合索引体积
    obj_type      VARCHAR(16)  NOT NULL                COMMENT '对象类型：entity / relation / chunk',
    -- 对象稳定主键：实体名或 chunk_id 可能较长，255 覆盖 LightRAG 侧 id 的常规长度
    obj_key       VARCHAR(255) NOT NULL                COMMENT '对象稳定主键（见文件头说明）',
    -- 文档 md5（64 位 hex）：chunk 过滤按 md5 批量比对，避免 IN 列表过长
    doc_md5       VARCHAR(64)  NULL                    COMMENT '来源文档 md5（= topic_file.share_key）',
    -- DATETIME + 默认当前时间：记录映射写入时刻，便于排查"这条映射是哪次抽取写的"
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '写入时间',
    -- 主键约束声明：AUTO_INCREMENT 列必须作为键，显式写出便于阅读
    PRIMARY KEY (id),
    -- 唯一索引（topic_id, obj_type, obj_key）：重抽取/换主题时用 INSERT ... ON DUPLICATE KEY 幂等去重
    UNIQUE KEY uk_topic_binding (topic_id, obj_type, obj_key),
    -- 联合索引（obj_type, obj_key）：问答时按"对象类型 + 主键"反查它归属哪个主题
    KEY idx_binding_type_key (obj_type, obj_key),
    -- 联合索引（topic_id, obj_type）：按主题批量取某类对象的 key，最左前缀命中主题
    KEY idx_binding_topic_type (topic_id, obj_type),
    -- 单列索引 doc_md5：重抽取前按文档清理旧映射，避免全表扫描
    KEY idx_binding_doc (doc_md5)
-- 表注释与字符集：utf8mb4 必须，实体名可能含 emoji；COMMENT 让 DBA 一眼看懂表用途
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='主题 ↔ 实体/关系/chunk 映射（壳侧过滤依据）';
