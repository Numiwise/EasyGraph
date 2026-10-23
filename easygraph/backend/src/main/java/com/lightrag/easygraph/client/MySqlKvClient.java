// 包声明：client 包负责一切外部存储/服务的访问，这里是 MySQL 裸 JDBC 通道
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * MySqlKvClient —— EasyGraph 与 MySQL 的胶水（用 mysql-connector-j JDBC）
 * ============================================================================
 *
 * 一句话：用 HikariCP + 原生 JDBC 调 MySQL。
 *
 * 定位：MySQL 是【壳的业务库】，与 LightRAG 无关，存主题/子主题/文档/会话等
 *       关系型数据。本类负责其中需要裸 JDBC 的那部分：KV 表与 lightrag_doc_status
 *       兼容表。LightRAG 自己的 KV/DocStatus 存在 PostgreSQL，由 LightRAG 进程直连，
 *       壳不参与。
 *
 * 命名说明：早期版本曾叫 PostgresKvClient（那时连的是 PostgreSQL），
 *           切换到 MySQL 后类名与实现保持一致，改名为 MySqlKvClient。
 *
 * 谁调它？
 *   - HealthController —— MySQL 连通性探活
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
 * MySQL KV / 文档状态客户端。
 *
 * 一句话：EasyGraph 用它读写 MySQL 里的 KV 与 lightrag_doc_status 兼容表。
 *
 * 命名说明：早期版本曾叫 PostgresKvClient（那时连的是 PostgreSQL），
 *           切换到 MySQL 后类名与实现保持一致，改名为 MySqlKvClient。
 *
 * 存储分工（当前架构）：
 *   - MySQL   —— 壳的业务库（主题/子主题/文档/会话），与 LightRAG 无关
 *   - Neo4j   —— 实体与关系图
 *   - Qdrant  —— 向量
 *   - PG      —— LightRAG 自己的 KV / DocStatus（由 LightRAG 进程直连，壳不碰）
 *
 * 连接方式：
 *   - URL = jdbc:mysql://host:port/db
 *   - 驱动 = com.mysql.cj.jdbc.Driver
 *   - upsert 语法 = INSERT ... ON DUPLICATE KEY UPDATE
 */
@Component
// 注册成 Spring 单例 Bean：连接池只建一份，全应用共享借还连接
public class MySqlKvClient {

    // 本类日志句柄：初始化、建表、SQL 失败都从这里输出，排障时按类名过滤
    private static final Logger log = LoggerFactory.getLogger(MySqlKvClient.class);

    // ====== 配置（从 lightrag.mysql.* 读）======
    // 配置键 lightrag.mysql.host，缺省 127.0.0.1
    @Value("${lightrag.mysql.host:127.0.0.1}")
    // MySQL 主机字段：拼 JDBC URL 时用，容器部署时要换成 compose 里的服务名
    private String host;
    // 配置键 lightrag.mysql.port，缺省 33308（本项目的 MySQL 映射端口）
    @Value("${lightrag.mysql.port:33308}")
    // MySQL 端口字段：拼 JDBC URL 时用
    private int port;
    // 配置键 lightrag.mysql.database，缺省 easygraph（壳的业务库）
    @Value("${lightrag.mysql.database:easygraph}")
    // 库名字段：KV 表与兼容表都建在这个库里
    private String db;
    // 配置键 lightrag.mysql.user，缺省 lightrag
    @Value("${lightrag.mysql.user:lightrag}")
    // 登录用户字段：连接池借连接时用它认证
    private String user;
    // 配置键 lightrag.mysql.password，缺省值供本地/演示环境直接跑起来
    @Value("${lightrag.mysql.password:LightRAG2026mysql}")
    // 登录密码字段：与 user 一起构成连接凭据，不要出现在日志里
    private String password;

    // DataSource 引用：Hikari 连接池对象，整个应用复用它借还连接
    private HikariDataSource ds;

    /**
     * Spring 启动完调：建 HikariDataSource + 初始化表结构。
     */
    @PostConstruct
    // Spring 依赖注入完成后自动调用：建连接池 + 建表；失败只告警，不阻塞应用启动
    public void init() {
        // 建池过程可能因网络/账号问题抛异常，整段兜住保证应用还能起来（后续查询会判 ds == null）
        try {
            // HikariConfig = 连接池参数
            HikariConfig cfg = new HikariConfig();
            // MySQL JDBC URL（含 utf8mb4 + 时区 + 允许公钥）
            cfg.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + db +
                    // 续上一行：强制 UTF-8，中文主题名/描述才不会变问号
                    "?useUnicode=true&characterEncoding=UTF-8" +
                    // 续上一行：指定时区避免时间字段偏移 8 小时；本地容器用非 SSL 连接，并允许取服务端公钥
                    "&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true");
            // 连接账号：交给连接池，借连接时用它登录 MySQL
            cfg.setUsername(user);
            // 连接密码：同上，连接池内部持有
            cfg.setPassword(password);
            // 最大 10 连接：池上限，防止把 MySQL 连接数占满
            cfg.setMaximumPoolSize(10);
            // 最小空闲 2：平时保温 2 条连接，避免高峰期现建
            cfg.setMinimumIdle(2);
            // 连接超时 5s：拿不到连接 5s 抛 SQLTransientConnectionException
            cfg.setConnectionTimeout(5000);
            // MySQL 驱动类显式指定（Hikari 默认会 auto-detect）
            cfg.setDriverClassName("com.mysql.cj.jdbc.Driver");
            // 构造 HikariDataSource
            this.ds = new HikariDataSource(cfg);
            // 建表（KV + 兼容 lightrag_doc_status）
            initTables();
            // 初始化成功回显最终生效的连接信息（不含密码），便于确认连的是哪个库
            log.info("[MySqlKvClient] initialized jdbc=mysql://{}:{}/{}", host, port, db);
        // 建池失败（端口不通/账号错/库不存在）都会落到这里
        } catch (Exception e) {
            // 只告警不抛出：MySQL 不可用时读接口应退化成"无数据"，而不是整个应用起不来
            log.warn("[MySqlKvClient] init 失败：{} — EasyGraph doc_status 兼容 fallback 将不可用", e.getMessage());
        // catch 结束：初始化失败已被降级为告警，ds 保持 null，后续方法都会先判空
        }
    // 方法结束：容器启动到此完成"建池 + 建表"两步
    }

    /** Spring 关闭时调：连接池 close。 */
    @PreDestroy
    // 容器关闭时调用：不关池会让连接泄漏在 MySQL 侧，直到服务端超时回收
    public void close() {
        // 单行包 try：关闭阶段抛异常只会污染停机日志，没有补救价值，吞掉即可
        try { if (ds != null) ds.close(); } catch (Exception ignored) {}
    // 方法结束：停机时只做一件事 —— 关闭连接池，释放全部物理连接
    }

    /** DataSource getter（供其他 client 复用连接池）。 */
    public DataSource dataSource() { return ds; }

    /**
     * 探活：跑 SELECT 1，拿到 1 就表示通。
     */
    public boolean ping() {
        // 池没建成功（init 抛过异常）直接判不通，避免对 null 取连接
        if (ds == null) return false;
        // try-with-resources：查询结束连接自动归还池子，漏还几次池就满了
        try (Connection c = ds.getConnection()) {
            // 再开一个 Statement：SELECT 1 是最便宜的探活，不碰任何业务表
            try (Statement st = c.createStatement();
                 // 执行并拿到结果集，同样靠 try-with-resources 自动关闭
                 ResultSet rs = st.executeQuery("SELECT 1")) {
                // 有行且第一列等于 1 才算通；超时/权限问题会直接抛异常而不是走到这里
                return rs.next() && rs.getInt(1) == 1;
            // 内层 try 结束：ResultSet 与 Statement 已被 try-with-resources 自动关闭
            }
        // 连接超时、驱动异常、SQL 错误都归到这里
        } catch (Exception e) {
            // debug 级别：健康检查会被定时轮询，warn 会刷满日志
            log.debug("[MySqlKvClient] ping 失败：{}", e.getMessage());
            // 返回 false 让健康面板显示 MySQL 不可用
            return false;
        // catch 结束：异常已降级成 false，探活永不抛出
        }
    // 方法结束：true=池可用且 MySQL 应答正常，false=任一步失败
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
        // 池没建成功就没法写库，直接返回失败（调用方按"没写进去"处理）
        if (ds == null) return false;
        // MySQL 的 upsert：依赖 (workspace, key) 唯一索引
        String sql = "INSERT INTO easygraph_kv (workspace, k, v) VALUES (?, ?, ?) " +
                // 主键冲突时改为更新 v 与时间戳：同一 key 反复写不会报错，也不会产生重复行
                "ON DUPLICATE KEY UPDATE v = VALUES(v), updated_at = CURRENT_TIMESTAMP";
        // try-with-resources 借连接 + 预编译 SQL：结束自动关闭，异常也不会泄漏连接
        try (Connection c = ds.getConnection();
             // 预编译后参数用 setXxx 绑定：值不会拼进 SQL 文本，天然防 SQL 注入
             PreparedStatement ps = c.prepareStatement(sql)) {
            // 绑定第 1 个 ?（防注入：值永远走参数，不走字符串拼接）
            ps.setString(1, workspace);
            // 绑定第 2 个 ?
            ps.setString(2, key);
            // 绑定第 3 个 ?
            ps.setString(3, value);
            // upsert 无论插入还是更新都返回受影响行数 ≥1，0 视为异常
            return ps.executeUpdate() > 0;
        // 连接失败或 SQL 执行失败
        } catch (Exception e) {
            // 打 warn 记录失败原因：写 KV 失败通常意味着 MySQL 抖动或表结构不对
            log.warn("[MySqlKvClient] putKv 失败：{}", e.getMessage());
            // 返回 false 让调用方知道这次没写成功
            return false;
        // catch 结束：写失败已记录日志并转成 false，不向上抛
        }
    // 方法结束：true=真正写入/更新了至少一行
    }

    /**
     * 读 KV。
     *
     * @param workspace workspace
     * @param key        key
     * @return value（null = 不存在 / 出错）
     */
    public String getKv(String workspace, String key) {
        // 池没建成功（init 失败）→ 直接判失败
        if (ds == null) return null;
        // 按 (workspace, key) 精确查一条：两个条件都走占位符，因为 workspace 来自用户主题 id
        String sql = "SELECT v FROM easygraph_kv WHERE workspace = ? AND k = ?";
        // 借连接 + 预编译：查询结束自动归还，不依赖调用方手动 close
        try (Connection c = ds.getConnection();
             // 参数化 SQL：workspace/key 都走占位符，用户输入拼不进 SQL 文本
             PreparedStatement ps = c.prepareStatement(sql)) {
            // 绑定 workspace 条件
            ps.setString(1, workspace);
            // 绑定 key 条件
            ps.setString(2, key);
            // 结果集也要包在 try 里：否则异常时会一直占着连接直到超时
            try (ResultSet rs = ps.executeQuery()) {
                // 有行取第 1 列；无行返 null
                return rs.next() ? rs.getString(1) : null;
            // 内层 try 结束：结果集用完即归还，不占用连接
            }
        // 表不存在 / 连接失败都归为"读不到"
        } catch (Exception e) {
            // debug 级别：KV 读不到是允许的（首次访问时 key 本来就不存在）
            log.debug("[MySqlKvClient] getKv 失败：{}", e.getMessage());
            // 返回 null 表示"没有这个 key"，调用方按缺省值处理
            return null;
        // catch 结束：读失败也按"无数据"返回，读接口不做异常传播
        }
    // 方法结束：要么拿到值，要么 null（不存在 / 出错）
    }

    /**
     * 列某 workspace 的所有 KV。
     */
    public List<Map<String, String>> listKv(String workspace) {
        // 先建空列表：无论后面查询成功还是失败，都至少能返回一个可迭代的结果
        List<Map<String, String>> result = new ArrayList<>();
        // 池不可用时返回空列表，让调用方看到"没有 KV"而不是异常
        if (ds == null) return result;
        // 按 k 排序查全部 KV：排序放在数据库做，避免 Java 侧再排一遍
        String sql = "SELECT k, v FROM easygraph_kv WHERE workspace = ? ORDER BY k";
        // 借连接 + 预编译，资源自动释放
        try (Connection c = ds.getConnection();
             // 参数化查询：workspace 走占位符，防止拼接注入
             PreparedStatement ps = c.prepareStatement(sql)) {
            // 绑定 workspace
            ps.setString(1, workspace);
            // 结果集同样自动关闭
            try (ResultSet rs = ps.executeQuery()) {
                // 逐行遍历结果集（游标式）
                while (rs.next()) {
                    // 每行装一个 Map，LinkedHashMap 保证序列化后字段顺序稳定
                    Map<String, String> m = new LinkedHashMap<>();
                    // 第 1 列 = k
                    m.put("k", rs.getString(1));
                    // 第 2 列 = v
                    m.put("v", rs.getString(2));
                    // 收进结果列表
                    result.add(m);
                // while 结束：结果集游标已走完
                }
            // 内层 try 结束：结果集自动关闭，连接随外层 try 一起归还
            }
        // 表不存在或连接失败：返回已经收集到的部分（通常为空）
        } catch (Exception e) {
            // debug 级别：列表类接口允许降级成空结果
            log.debug("[MySqlKvClient] listKv 失败：{}", e.getMessage());
        // catch 结束：异常被吞掉，result 里保留已收集到的行（通常为空）
        }
        // 返回结果（出错时是空列表）
        return result;
    // 方法结束：调用方永远拿到一个可迭代的列表，无需判空
    }

    /**
     * 兼容：按 workspace 统计 lightrag_doc_status 已抽取的文档数。
     *
     * 因为 EasyGraph 把文件元数据搬到 topic_file 表，数据仍然存在于 easygraph-postgres（已废弃）
     * 或某个外部 PG。此方法保留接口兼容：失败返 -1（caller 当成 0 处理）。
     *
     * @param workspace workspace 名（如 sub_topic.neo4jLabel）
     * @param includeProcessing true=把 processing 也算上
     * @return 文档数（-1 = 出错）
     */
    public long countDocsByWorkspace(String workspace, boolean includeProcessing) {
        // 池不可用直接返回 -1（约定 -1 = 查询出错，调用方据此走兜底）
        if (ds == null) return -1L;
        // 拼统计 SQL：where 里只放 workspace，状态过滤条件按参数追加
        String sql = "SELECT COUNT(*) FROM lightrag_doc_status WHERE workspace = ? " +
                // includeProcessing=true 时不过滤状态（连处理中的一起算），false 时只统计已完成的
                (includeProcessing ? "" : "AND status IN ('processed', 'completed')");
        // 借连接 + 预编译：COUNT 也走参数绑定，防止 workspace 被注入
        try (Connection c = ds.getConnection();
             // 预编译后的语句对象，占位符由 setString 填值
             PreparedStatement ps = c.prepareStatement(sql)) {
            // 绑定 workspace：即 sub_topic 的 neo4jLabel，用来圈定主题范围
            ps.setString(1, workspace);
            // 结果集自动关闭，避免长时间占用连接
            try (ResultSet rs = ps.executeQuery()) {
                // COUNT(*) 一定有一行；取不到就按 0 计
                return rs.next() ? rs.getLong(1) : 0L;
            // 内层 try 结束：结果集用完即释放
            }
        // 表不存在或连接失败
        } catch (Exception e) {
            // EasyGraph 的 MySQL 没这张表是正常的；返 -1 让 caller 走 fallback
            return -1L;
        // catch 结束：失败统一用 -1 表达，调用方据此区分"0 篇"和"查不到"
        }
    // 方法结束：返回已抽取文档数，-1 代表查询失败
    }

    /**
     * 兼容：列 workspace 下的文档（带 limit），DemoQueryService 用作 references。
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
        // 先建空列表：查不到（含表不存在）时返回空，调用方按"没有文档"处理
        List<Map<String, Object>> result = new ArrayList<>();
        // 池不可用直接返回空列表，不抛异常
        if (ds == null) return result;
        // 拼查询 SQL：SELECT 列表固定，随后的 where 条件按参数变化
        String sql = "SELECT id AS doc_id, workspace AS file_path, chunks_count, status " +
                // 续上一行：限定主题范围
                "FROM lightrag_doc_status WHERE workspace = ? " +
                // 续上一行：false 时只取已完成状态，true 时连处理中的一起取
                (includeProcessing ? "" : "AND status IN ('processed', 'completed') ") +
                // 续上一行：按更新时间倒序，limit 控制返回条数（DemoQueryService 只要前 N 条引用）
                "ORDER BY updated_at DESC LIMIT ?";
        // 借连接 + 预编译，两个占位符分别是 workspace 和 limit
        try (Connection c = ds.getConnection();
             // 预编译 SQL：条件值全部走参数，避免 workspace 拼接注入
             PreparedStatement ps = c.prepareStatement(sql)) {
            // 绑定第 1 个 ?：workspace
            ps.setString(1, workspace);
            // 绑定第 2 个 ?：LIMIT 也走参数，防止把非法值拼进 SQL
            ps.setInt(2, limit);
            // 结果集包 try：查完自动关闭
            try (ResultSet rs = ps.executeQuery()) {
                // 逐行搬运成 Map 列表
                while (rs.next()) {
                    // 每行一个 Map，值为 Object（chunks_count 可能是 Integer 也可能 null）
                    Map<String, Object> m = new LinkedHashMap<>();
                    // 文档 id：来自 lightrag_doc_status.id
                    m.put("doc_id", rs.getString("doc_id"));
                    // 文件路径：这里用 workspace 顶替（兼容表没有真实 file_path 列）
                    m.put("file_path", rs.getString("file_path"));
                    // 切片数：getObject 保留原始类型，避免 null 被转成 0
                    m.put("chunks_count", rs.getObject("chunks_count"));
                    // 抽取状态：processed / completed / processing 等
                    m.put("status", rs.getString("status"));
                    // 收进结果列表
                    result.add(m);
                // while 结束：全部文档行已搬运完毕
                }
            // 内层 try 结束：结果集自动关闭
            }
        // 表不存在（EasyGraph 用 topic_file 替代）或连接失败
        } catch (Exception e) {
            // 打 debug：这条兼容查询失败是预期内的，不应该打扰运维
            log.debug("[MySqlKvClient] listDocsByWorkspace 失败（表可能不存在）：{}", e.getMessage());
        // catch 结束：兼容表缺失属于预期情况，不打断调用方
        }
        // 返回已收集到的文档（出错时为空列表）
        return result;
    // 方法结束：DemoQueryService 拿到空列表就当作"暂无引用"
    }

    /** 启动时建表（建过的 IF NOT EXISTS 不会重建）。 */
    private void initTables() {
        // 池没建起来就别建表：拿不到连接只会再抛一次异常
        if (ds == null) return;
        // KV 表（MySQL 写法）
        String ddlKv = "CREATE TABLE IF NOT EXISTS easygraph_kv (" +
                // 续上一行：workspace 维度，与主题/子主题一一对应
                "  workspace VARCHAR(128) NOT NULL," +
                // 续上一行：k 是 key 名，与 workspace 一起做主键（保证 upsert 能命中）
                "  k         VARCHAR(128) NOT NULL," +
                // 续上一行：v 存任意字符串，用 TEXT 避免长度不够
                "  v         TEXT," +
                // 续上一行：updated_at 自动维护，插入/更新时由 MySQL 填时间
                "  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                // 续上一行：复合主键 = upsert 依赖的唯一索引
                "  PRIMARY KEY (workspace, k)" +
                // 续上一行：InnoDB 支持事务与行锁；utf8mb4 才能存 emoji 徽标
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";
        // LightRAG doc status（兼容表，EasyGraph 不一定用）
        String ddlDoc = "CREATE TABLE IF NOT EXISTS lightrag_doc_status (" +
                // 续上一行：doc_id 直接用 LightRAG 侧的 id，便于跨系统对齐
                "  id          VARCHAR(64) PRIMARY KEY," +
                // 续上一行：所属主题，统计时按它过滤
                "  workspace   VARCHAR(128)," +
                // 续上一行：抽取状态（processing / processed / failed 等）
                "  status      VARCHAR(32)," +
                // 续上一行：切片数，默认 0
                "  chunks_count INT DEFAULT 0," +
                // 续上一行：创建时间
                "  created_at  TIMESTAMP DEFAULT CURRENT_TIMESTAMP," +
                // 续上一行：更新时间，排序取最新文档时用
                "  updated_at  TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                // 续上一行：workspace 上的普通索引，按主题过滤才走得快
                "  KEY idx_doc_workspace (workspace)" +
                // 续上一行：同上，InnoDB + utf8mb4
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";
        // DDL 不需要参数绑定，用普通 Statement；try-with-resources 自动归还连接
        try (Connection c = ds.getConnection();
             // Statement 同样自动关闭
             Statement st = c.createStatement()) {
            // 先建 KV 表：putKv/getKv 都依赖它
            st.execute(ddlKv);
            // 再建兼容表：统计/引用查询依赖它（真不存在时查询会退化为空/ -1）
            st.execute(ddlDoc);
        // 建表失败通常是没有 DDL 权限或库不存在
        } catch (Exception e) {
            // 只告警不中断启动：表可能在别处已建好，或这条链路根本不用
            log.warn("[MySqlKvClient] 建表失败：{}", e.getMessage());
        // catch 结束：建表失败只影响 KV/兼容查询，业务表由 MyBatis-Plus 另外管理
        }
    // 方法结束：DDL 全部执行完（或已降级为告警）
    }
// 类结束：MySQL 通道的建池、探活、KV 读写、兼容查询到此收束
}