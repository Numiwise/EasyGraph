package com.lightrag.v4.client;

/*
 * ============================================================================
 * PostgresKvClient —— V4 直接连 v4-postgres（KV/DocStatus 的早期本地版）
 * ============================================================================
 *
 * 业务用途：
 *   LightRAG 容器自带 PGKVStorage，但 V4 后端也想直接读写这两个表做 backend 级别的
 *   元数据查询（比如查某 doc 的 status）。这个类就是给那条路径用的。
 *
 * 实现细节：
 *   - 用 Spring 的 JdbcTemplate（spring-boot-starter-jdbc 已加）
 *   - 启动时 ensureTables() 创建 v4_kv / v4_doc_status 两张表
 *
 * 关键概念：
 *   - DataSourceBuilder 用 builder 模式 new 出 DataSource，参数从 @Value 读
 *   - JdbcTemplate.update(sql, args...) / queryForObject(sql, RowMapper, args...) 是
 *     Spring 封装的轻量"不需要写 Connection/Statement" 的 SQL 工具
 *
 * ============================================================================
 */

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;

/**
 * 直接连 PostgreSQL 的客户端（用 JdbcTemplate）。
 *
 * 提供：
 *   ping()                  跑 SELECT 1 看通不通
 *   kvPut / kvGet           key-value 写入 / 读取
 *   docStatusPut            写一份 doc 状态记录
 *
 * 表结构（启动时自动建）：
 *   v4_kv         (key VARCHAR PRIMARY, value TEXT, updated_at TIMESTAMP)
 *   v4_doc_status (doc_id VARCHAR PRIMARY, workspace VARCHAR, status VARCHAR,
 *                   track_id VARCHAR, updated_at TIMESTAMP)
 */
@Component
public class PostgresKvClient {

    private static final Logger log = LoggerFactory.getLogger(PostgresKvClient.class);

    @Value("${lightrag.postgres.host:127.0.0.1}")
    private String host;
    @Value("${lightrag.postgres.port:5439}")
    private int port;
    @Value("${lightrag.postgres.user:lightrag}")
    private String user;
    @Value("${lightrag.postgres.password:LightRAG2026v4pg}")
    private String password;
    @Value("${lightrag.postgres.database:lightrag_v4}")
    private String database;

    private DataSource ds;
    private JdbcTemplate jdbc;

    @PostConstruct
    public void init() {
        try {
            // DataSourceBuilder 是 Spring 自动装配时常用的小工具
            this.ds = DataSourceBuilder.create()
                    .driverClassName("org.postgresql.Driver")
                    .url("jdbc:postgresql://" + host + ":" + port + "/" + database)
                    .username(user)
                    .password(password)
                    .build();
            this.jdbc = new JdbcTemplate(ds);
            ensureTables();
            log.info("[PostgresKvClient] initialized host={}:{}/{}", host, port, database);
        } catch (Exception e) {
            log.warn("[PostgresKvClient] init 失败（不阻断 Spring Boot）: {}", e.getMessage());
            this.ds = null;
            this.jdbc = null;
        }
    }

    /**
     * CREATE TABLE IF NOT EXISTS —— 启动时确保表存在。
     * IF NOT EXISTS 让多次启动也安全（不会因表已存在而抛错）。
     */
    private void ensureTables() {
        if (jdbc == null) return;
        try {
            jdbc.execute("CREATE TABLE IF NOT EXISTS v4_kv (" +
                    "key VARCHAR(255) PRIMARY KEY, " +
                    "value TEXT, " +
                    "updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
            jdbc.execute("CREATE TABLE IF NOT EXISTS v4_doc_status (" +
                    "doc_id VARCHAR(128) PRIMARY KEY, " +
                    "workspace VARCHAR(128), " +
                    "status VARCHAR(32), " +
                    "track_id VARCHAR(128), " +
                    "updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
            log.info("[PostgresKvClient] v4_kv + v4_doc_status 表已就绪");
        } catch (Exception e) {
            log.warn("[PostgresKvClient] ensureTables 失败: {}", e.getMessage());
        }
    }

    /** SELECT 1 —— 连通性测试。 */
    public boolean ping() {
        if (jdbc == null) return false;
        try {
            Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
            return one != null && one == 1;
        } catch (Exception e) {
            return false;
        }
    }

    /** v4_kv 表写入。失败返 false。 */
    public boolean kvPut(String key, String value) {
        if (jdbc == null) return false;
        try {
            // ON CONFLICT 走 "upsert" 语义（同 key 覆盖）
            jdbc.update(
                "INSERT INTO v4_kv (key, value, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP) " +
                "ON CONFLICT (key) DO UPDATE SET value=EXCLUDED.value, updated_at=CURRENT_TIMESTAMP",
                key, value);
            return true;
        } catch (Exception e) {
            log.debug("[PostgresKvClient] kvPut 失败: {}", e.getMessage());
            return false;
        }
    }

    /** v4_kv 读：缺失返 null。 */
    public String kvGet(String key) {
        if (jdbc == null) return null;
        try {
            return jdbc.queryForObject("SELECT value FROM v4_kv WHERE key = ?", String.class, key);
        } catch (Exception e) {
            return null;
        }
    }

    /** v4_doc_status 写入（upsert）。失败返 false。 */
    public boolean docStatusPut(String docId, String workspace, String status, String trackId) {
        if (jdbc == null) return false;
        try {
            jdbc.update(
                "INSERT INTO v4_doc_status (doc_id, workspace, status, track_id, updated_at) " +
                "VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP) " +
                "ON CONFLICT (doc_id) DO UPDATE SET workspace=EXCLUDED.workspace, status=EXCLUDED.status, " +
                "track_id=EXCLUDED.track_id, updated_at=CURRENT_TIMESTAMP",
                docId, workspace, status, trackId);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
