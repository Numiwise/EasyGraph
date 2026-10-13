package com.lightrag.v4.client;

/*
 * ============================================================================
 * PostgresKvClient —— EasyGraph 与 easygraph-mysql 的胶水（用 mysql-connector-j JDBC）
 * ============================================================================
 *
 * 一句话：用 HikariCP + 原生 JDBC 调 easygraph-mysql；
 *           EasyGraph 用它存 LightRAG 的 KV + DocStatus 备份（容器内 MySQL 分离）。
 *
 * 历史：这个类原来叫 PostgresKvClient（V2 时期连 Postgres），
 *           V4 切 MySQL 后保留类名（避免引用全部改名），但底层换 MySQL driver。
 *
 * 谁调它？
 *   - StatsController.countDocsByWorkspace() —— V2 兼容：查 lightrag_doc_status 表
 *   - 其他需要直接 SQL 的地方
 *
 * 它依赖谁？
 *   - HikariDataSource（构造时建）
 *
 * 关键概念（给初学者看）
 *
 * (1) HikariCP
 *     Java 最快最稳的数据库连接池。Spring Boot 默认用它。
 *     DataSource = 连接池的标准接口（javax.sql.DataSource）。
 *
 * (2) JDBC
 *     Java DataBase Connectivity —— Java 操作数据库的"老底子" API。
 *     Connection / PreparedStatement / ResultSet 三剑客。
 *
 * (3) try-with-resources（JDBC 用法）
 *     Connection / PreparedStatement / ResultSet 都实现 AutoCloseable，
 *     所以都能 try (...) 包起来自动 close。
 *     漏 close = 连接泄漏 → 池子满了炸。
 *
 * (4) MySQL SELECT 1
 *     最简单的探活。
 *
 * (5) INSERT ... ON DUPLICATE KEY UPDATE
 *     MySQL 的"upsert"语法：插入触发主键冲突时改为 UPDATE。
 *     配合一个唯一索引（这里是 UNIQUE (workspace, key)）使用。
 *
 * ============================================================================
 */

// HikariConfig —— HikariCP 连接池配置（最大连接数、超时、JdbcUrl 等）
import com.zaxxer.hikari.HikariConfig;
// HikariDataSource —— HikariCP 连接池实现（Spring Boot JDBC 默认池）
import com.zaxxer.hikari.HikariDataSource;
// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Value —— Spring 注解，从 application.yml 注入字段
import org.springframework.beans.factory.annotation.Value;
// Component —— 标记本类是 @Component
import org.springframework.stereotype.Component;

// PostConstruct —— 标记初始化方法（启动时建 HikariCP 池 + 测活）
import jakarta.annotation.PostConstruct;
// PreDestroy —— 标记销毁方法（容器关闭时关池）
import jakarta.annotation.PreDestroy;
// DataSource —— JDBC 标准数据源接口（HikariDataSource 实现它）
import javax.sql.DataSource;
// Connection —— JDBC 数据库连接（每次查询 acquire，finally release）
import java.sql.Connection;
// PreparedStatement —— 预编译 SQL（参数化查询，防 SQL 注入）
import java.sql.PreparedStatement;
// ResultSet —— JDBC 查询结果集
import java.sql.ResultSet;
// Statement —— 普通 SQL 语句对象（用于建表 DDL）
import java.sql.Statement;
// ArrayList —— 动态数组
import java.util.ArrayList;
// LinkedHashMap —— 保留插入顺序的 HashMap
import java.util.LinkedHashMap;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;

/**
 * MySQL KV / 文档状态客户端（类名保留 PostgresKvClient 以兼容老引用）。
 *
 * V4 切到 MySQL 后：
 *   - URL = jdbc:mysql://host:port/db
 *   - 驱动 = com.mysql.cj.jdbc.Driver
 *   - upsert 语法 = INSERT ... ON DUPLICATE KEY UPDATE
 */
@Component
public class PostgresKvClient {

    private static final Logger log = LoggerFactory.getLogger(PostgresKvClient.class);

    // ====== 配置（V4 已切 MySQL；从 lightrag.mysql.* 读）======
    @Value("${lightrag.mysql.host:127.0.0.1}")
    private String host;
    @Value("${lightrag.mysql.port:33307}")
    private int port;
    @Value("${lightrag.mysql.database:lightrag_v4}")
    private String db;
    @Value("${lightrag.mysql.user:lightrag}")
    private String user;
    @Value("${lightrag.mysql.password:LightRAG2026v4mysql}")
    private String password;

    private HikariDataSource ds;    // DataSource 引用

    /**
     * Spring 启动完调：建 HikariDataSource + 初始化表结构。
     */
    @PostConstruct
    public void init() {
        try {
            // HikariConfig = 连接池参数
            HikariConfig cfg = new HikariConfig();
            // MySQL JDBC URL（含 utf8mb4 + 时区 + 允许公钥）
            cfg.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + db +
                    "?useUnicode=true&characterEncoding=UTF-8" +
                    "&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true");
            cfg.setUsername(user);
            cfg.setPassword(password);
            cfg.setMaximumPoolSize(10);            // 最大 10 连接
            cfg.setMinimumIdle(2);                  // 最小空闲 2
            cfg.setConnectionTimeout(5000);        // 连接超时 5s
            // MySQL 驱动类显式指定（Hikari 默认会 auto-detect）
            cfg.setDriverClassName("com.mysql.cj.jdbc.Driver");
            // 构造 HikariDataSource
            this.ds = new HikariDataSource(cfg);
            // 建表（KV + 兼容 lightrag_doc_status）
            initTables();
            log.info("[PostgresKvClient] initialized jdbc=mysql://{}:{}/{}", host, port, db);
        } catch (Exception e) {
            log.warn("[PostgresKvClient] init 失败：{} — EasyGraph doc_status 兼容 fallback 将不可用", e.getMessage());
        }
    }

    /** Spring 关闭时调：连接池 close。 */
    @PreDestroy
    public void close() {
        try { if (ds != null) ds.close(); } catch (Exception ignored) {}
    }

    /** DataSource getter（供其他 client 复用连接池）。 */
    public DataSource dataSource() { return ds; }

    /**
     * 探活：跑 SELECT 1，拿到 1 就表示通。
     */
    public boolean ping() {
        if (ds == null) return false;
        try (Connection c = ds.getConnection()) {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT 1")) {
                return rs.next() && rs.getInt(1) == 1;
            }
        } catch (Exception e) {
            log.debug("[PostgresKvClient] ping 失败：{}", e.getMessage());
            return false;
        }
    }

    /**
     * 写 KV。MySQL：INSERT ... ON DUPLICATE KEY UPDATE。
     *
     * @param workspace workspace 名（如 sub_topic.neo4jLabel）
     * @param key        key 名
     * @param value      value 字符串
     * @return true=成功；false=抛错
     */
    public boolean putKv(String workspace, String key, String value) {
        if (ds == null) return false;
        // MySQL 的 upsert：依赖 (workspace, key) 唯一索引
        String sql = "INSERT INTO v4_kv (workspace, k, v) VALUES (?, ?, ?) " +
                "ON DUPLICATE KEY UPDATE v = VALUES(v), updated_at = CURRENT_TIMESTAMP";
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, workspace);
            ps.setString(2, key);
            ps.setString(3, value);
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("[PostgresKvClient] putKv 失败：{}", e.getMessage());
            return false;
        }
    }

    /**
     * 读 KV。
     *
     * @param workspace workspace
     * @param key        key
     * @return value（null = 不存在 / 出错）
     */
    public String getKv(String workspace, String key) {
        if (ds == null) return null;
        String sql = "SELECT v FROM v4_kv WHERE workspace = ? AND k = ?";
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, workspace);
            ps.setString(2, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (Exception e) {
            log.debug("[PostgresKvClient] getKv 失败：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 列某 workspace 的所有 KV。
     */
    public List<Map<String, String>> listKv(String workspace) {
        List<Map<String, String>> result = new ArrayList<>();
        if (ds == null) return result;
        String sql = "SELECT k, v FROM v4_kv WHERE workspace = ? ORDER BY k";
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, workspace);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("k", rs.getString(1));
                    m.put("v", rs.getString(2));
                    result.add(m);
                }
            }
        } catch (Exception e) {
            log.debug("[PostgresKvClient] listKv 失败：{}", e.getMessage());
        }
        return result;
    }

    /**
     * V2 兼容：按 workspace 统计 lightrag_doc_status 已抽取的文档数。
     *
     * 因为 EasyGraph 把文件元数据搬到 topic_file 表，V2 数据仍然存在于 easygraph-postgres（已废弃）
     * 或某个外部 PG。此方法保留接口兼容：失败返 -1（caller 当成 0 处理）。
     *
     * @param workspace workspace 名（如 sub_topic.neo4jLabel）
     * @param includeProcessing true=把 processing 也算上
     * @return 文档数（-1 = 出错）
     */
    public long countDocsByWorkspace(String workspace, boolean includeProcessing) {
        if (ds == null) return -1L;
        String sql = "SELECT COUNT(*) FROM lightrag_doc_status WHERE workspace = ? " +
                (includeProcessing ? "" : "AND status IN ('processed', 'completed')");
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, workspace);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (Exception e) {
            // EasyGraph 的 MySQL 没这张表是正常的；返 -1 让 caller 走 fallback
            return -1L;
        }
    }

    /**
     * V2 兼容：列 workspace 下的文档（带 limit），DemoQueryService 用作 references。
     *
     * 注：这张 lightrag_doc_status 表在 EasyGraph 可能不存在（EasyGraph 用 topic_file 替代）。
     *      找不到时返空 list，不抛错。
     *
     * @param workspace workspace 名
     * @param includeProcessing true=把 processing 也算上
     * @param limit 最大条数
     * @return [{doc_id, file_path, chunks_count, status}, ...]
     */
    public List<Map<String, Object>> listDocsByWorkspace(String workspace, boolean includeProcessing, int limit) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (ds == null) return result;
        String sql = "SELECT id AS doc_id, workspace AS file_path, chunks_count, status " +
                "FROM lightrag_doc_status WHERE workspace = ? " +
                (includeProcessing ? "" : "AND status IN ('processed', 'completed') ") +
                "ORDER BY updated_at DESC LIMIT ?";
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, workspace);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("doc_id", rs.getString("doc_id"));
                    m.put("file_path", rs.getString("file_path"));
                    m.put("chunks_count", rs.getObject("chunks_count"));
                    m.put("status", rs.getString("status"));
                    result.add(m);
                }
            }
        } catch (Exception e) {
            log.debug("[PostgresKvClient] listDocsByWorkspace 失败（表可能不存在）：{}", e.getMessage());
        }
        return result;
    }

    /** 启动时建表（建过的 IF NOT EXISTS 不会重建）。 */
    private void initTables() {
        if (ds == null) return;
        // KV 表（MySQL 写法）
        String ddlKv = "CREATE TABLE IF NOT EXISTS v4_kv (" +
                "  workspace VARCHAR(128) NOT NULL," +
                "  k         VARCHAR(128) NOT NULL," +
                "  v         TEXT," +
                "  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                "  PRIMARY KEY (workspace, k)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";
        // LightRAG doc status（V2 兼容表，EasyGraph 不一定用）
        String ddlDoc = "CREATE TABLE IF NOT EXISTS lightrag_doc_status (" +
                "  id          VARCHAR(64) PRIMARY KEY," +
                "  workspace   VARCHAR(128)," +
                "  status      VARCHAR(32)," +
                "  chunks_count INT DEFAULT 0," +
                "  created_at  TIMESTAMP DEFAULT CURRENT_TIMESTAMP," +
                "  updated_at  TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                "  KEY idx_doc_workspace (workspace)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";
        try (Connection c = ds.getConnection();
             Statement st = c.createStatement()) {
            st.execute(ddlKv);
            st.execute(ddlDoc);
        } catch (Exception e) {
            log.warn("[PostgresKvClient] 建表失败：{}", e.getMessage());
        }
    }
}