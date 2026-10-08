package com.lightrag.v4.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import javax.sql.DataSource;

/**
 * PostgreSQL 客户端（V4 KV + DocStatus）。
 *
 * - 用 Spring 的 JdbcTemplate 直连
 * - 启动时建 lightrag_kv / lightrag_doc_status 两张表（KV / DocStatus 存储）
 * - 失败模式：连不上 → ping 返 false，不阻断启动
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

    @PreDestroy
    public void close() {
        // DataSource 不需要显式关闭（Spring Boot 自行管理）
    }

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

    public boolean ping() {
        if (jdbc == null) return false;
        try {
            Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
            return one != null && one == 1;
        } catch (Exception e) {
            return false;
        }
    }

    /** 写 KV（覆盖）。失败返 false。 */
    public boolean kvPut(String key, String value) {
        if (jdbc == null) return false;
        try {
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

    /** 读 KV。失败返 null。 */
    public String kvGet(String key) {
        if (jdbc == null) return null;
        try {
            return jdbc.queryForObject("SELECT value FROM v4_kv WHERE key = ?", String.class, key);
        } catch (Exception e) {
            return null;
        }
    }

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
