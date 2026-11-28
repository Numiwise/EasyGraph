// 包声明：client 包承担外部存储访问，本例是 LightRAG 自己的 PostgreSQL
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * LightRagPgClient —— 直连单例 LightRAG 用的 PostgreSQL（容器 lightrag-postgres）
 * ============================================================================
 *
 * 一句话：从 LightRAG 的 PG 里按 chunk id 拉原文片段，给"文档详情页"展示用。
 *
 * 为什么单独建一个 client（不复用 PostgresKvClient）？
 *   - EasyGraph 的壳库用 MySQL（easygraph-mysql）；
 *   - LightRAG 的 PG 在另一个容器 lightrag-postgres；
 *   - 两套 URL + 驱动 + 凭据都不一样，不能混用 Hikari pool。
 *
 * 谁调它？
 *   - DocController.chunkTextsByDocId()：把 Neo4j 拿到的 chunk id 列表转成"块文本"列表
 *
 * 表 schema（lightrag-doc-chunks-table）：
 *   id VARCHAR(128)    —— 形如 doc-{md5}-chunk-{NNN}
 *   content TEXT        —— 块的原文文本
 *   workspace VARCHAR   —— 形如 g00_master_all
 *   chunk_order_index INT —— 备用
 *
 * 连接（来自 application.yml）：
 *   lightrag.pg.host   = lightrag-postgres
 *   lightrag.pg.port   = 5432
 *   lightrag.pg.user   = lightrag
 *   lightrag.pg.pass   = LightRAG2026pg
 *   lightrag.pg.db     = lightrag
 *
 * 容错：连不上 / 表不存在 → 返空 list，调用方降级（详情页块面板显示"暂无文本"）。
 * ============================================================================
 */

// HikariConfig —— 连接池参数对象（URL / 账号 / 池大小 / 超时）
import com.zaxxer.hikari.HikariConfig;
// HikariDataSource —— HikariCP 的连接池实现，本类自己持有一个（与壳的业务池隔离）
import com.zaxxer.hikari.HikariDataSource;
// PostConstruct —— 标注"依赖注入完成后要执行的初始化方法"
import jakarta.annotation.PostConstruct;
// PreDestroy —— 标注"容器关闭前要执行的清理方法"
import jakarta.annotation.PreDestroy;
// Logger —— SLF4J 日志门面
import org.slf4j.Logger;
// LoggerFactory —— 按类名创建 Logger
import org.slf4j.LoggerFactory;
// Value —— 从配置中心/yml 注入字段值，支持 ${key:default} 缺省写法
import org.springframework.beans.factory.annotation.Value;
// Component —— 标记 Spring 组件，启动时扫描成单例 Bean
import org.springframework.stereotype.Component;

// Connection —— JDBC 连接，代表一次到 PG 的会话
import java.sql.Connection;
// PreparedStatement —— 预编译语句，用占位符绑定参数防注入
import java.sql.PreparedStatement;
// ResultSet —— 查询结果集，游标式逐行读取
import java.sql.ResultSet;
// ArrayList —— 结果列表的底层实现
import java.util.ArrayList;
// LinkedHashMap —— 保持字段插入顺序的 Map，序列化后字段顺序稳定
import java.util.LinkedHashMap;
// List —— 集合接口，对外只暴露接口
import java.util.List;
// Map —— 单条 chunk 结果用键值对承载（chunkId / content）
import java.util.Map;

/**
 * 直连 LightRAG PostgreSQL（容器 lightrag-postgres）—— 仅用于按 chunk id 取文本。
 */
@Component
// LightRAG 库直连客户端：只在"要把 chunk id 还原成原文"时用到，查询低频但要求数据准确
public class LightRagPgClient {

    // 日志句柄：建池结果、每次查询失败都从这里输出；连不上库时调用方会降级展示
    private static final Logger log = LoggerFactory.getLogger(LightRagPgClient.class);

    // ====== 配置 ======
    // PG 主机（lightrag.pg.host）：容器内填服务名 lightrag-postgres，本机调试改成 127.0.0.1
    @Value("${lightrag.pg.host:lightrag-postgres}") private String host;
    // PG 端口（lightrag.pg.port）：容器内 5432，走宿主映射时按 compose 的实际端口改
    @Value("${lightrag.pg.port:5432}") private int port;
    // 数据库账号（lightrag.pg.user）：LightRAG 服务自己也在用同一个库，权限别随意扩大
    @Value("${lightrag.pg.user:lightrag}") private String user;
    // 数据库密码（lightrag.pg.password）：生产环境应从环境变量/secret 注入，别写死在配置里
    @Value("${lightrag.pg.password:LightRAG2026pg}") private String password;
    // 库名（lightrag.pg.database）：LightRAG 的文档/块/状态表都在这个库里
    @Value("${lightrag.pg.database:lightrag}") private String db;

    // HikariCP 连接池：复用连接，避免每次查 chunk 都重新握手；为 null 表示初始化失败，所有查询降级返空
    private HikariDataSource ds;

    // Bean 装配完成后建池：池建不起来时 ds 保持 null，所有查询走降级分支
    @PostConstruct
    // 启动阶段只装配池参数，真正建连留到第一次 getConnection，启动更快
    public void init() {
        // 建池失败不能拖垮整个应用，所以整段包 try/catch
        try {
            // HikariConfig 收集连接池参数（HikariCP 以"借连接像取线程池里的线程一样快"著称）
            HikariConfig cfg = new HikariConfig();
            // PG 的 JDBC URL 前缀是 jdbc:postgresql://，与 MySQL 的 jdbc:mysql:// 不能混用
            cfg.setJdbcUrl("jdbc:postgresql://" + host + ":" + port + "/" + db);
            // 数据库账号
            cfg.setUsername(user);
            // 数据库密码（生产环境应走环境变量/secret）
            cfg.setPassword(password);
            // 上限 5：详情页按 chunk 取文本是低频路径，池子开大只会占用 LightRAG 侧 PG 的连接配额
            cfg.setMaximumPoolSize(5);
            // 空闲保底 1 条：避免冷启动后第一个请求现建连，页面首开明显变慢
            cfg.setMinimumIdle(1);
            // 借连接最多等 5s：超时抛 SQLTransientConnectionException，页面快速降级而不是长时间转圈
            cfg.setConnectionTimeout(5000);
            // 显式指定 PG 驱动类（不走 jdbcUrl 自动探测），避免 classpath 里同时有别的驱动时探测错
            cfg.setDriverClassName("org.postgresql.Driver");
            // 建池；此时还没真正建连，首次 getConnection 才连库
            this.ds = new HikariDataSource(cfg);
            // 打印生效的库地址（不打密码）：排查"连的是不是 LightRAG 那个库"时看这行
            log.info("[LightRagPgClient] initialized jdbc=postgresql://{}:{}/{}", host, port, db);
        // 建池异常（驱动缺失/URL 错/参数非法）在这里收口，只降级不阻断启动
        } catch (Exception e) {
            // 建池失败（驱动缺失/配置错）：不阻断启动，所有查询方法靠 ds==null 兜底返空
            log.warn("[LightRagPgClient] init 失败：{} — 详情页『块文本』将降级为空", e.getMessage());
        // catch 结束：建池失败已被降级，ds 保持 null，所有查询方法都会先判空
        }
    // 方法结束：初始化只负责建池，不主动建连（HikariCP 懒建连）
    }

    /** 容器关闭时调：HikariCP 连接池必须显式关闭，否则泄漏 JDBC 连接。 */
    @PreDestroy
    // 优雅停机：不关池的话 PG 侧会留下一批挂着的连接，重启频繁时很快打满 max_connections
    public void close() {
        // 逐个兜住异常：停机阶段任何异常都不该阻止容器退出
        try { if (ds != null) ds.close(); } catch (Exception ignored) {}
    // 方法结束：与 MySqlKvClient 一样，停机动作只有"关池"这一件
    }

    /**
     * 按 chunk id 列表批量取原文文本。
     *
     * @param chunkIds chunk id 列表（doc-xxx-chunk-NNN）
     * @return [{chunkId, content}] 列表
     */
    public List<Map<String, String>> getChunkTexts(List<String> chunkIds) {
        // 结果容器：查不到的 id 直接缺席，调用方按返回的实际条数展示
        List<Map<String, String>> out = new ArrayList<>();
        // 池没建起来或没有 id 要查：直接返回空，别去借连接白等超时
        if (ds == null || chunkIds == null || chunkIds.isEmpty()) return out;
        // 用 ANY(?) 一次性 IN 查询，避免 N+1
        String sql = "SELECT id, content FROM lightrag_doc_chunks WHERE id = ANY(?)";
        // try-with-resources：连接与语句用完自动归还/关闭，异常路径也不会漏还连接导致池耗尽
        try (Connection conn = ds.getConnection();
             // 预编译一次 SQL，参数走占位符，天然防注入
             PreparedStatement ps = conn.prepareStatement(sql)) {
            // PG 数组字面量：{id1,id2,id3}  —— 直接用 setArray 转 String[]
            String[] arr = chunkIds.toArray(new String[0]);
            // 绑定 text[] 数组参数：一个占位符带整批 id，避免拼 SQL 或循环查
            ps.setArray(1, conn.createArrayOf("text", arr));
            // 执行查询并遍历结果集，用完自动关
            try (ResultSet rs = ps.executeQuery()) {
                // 逐行遍历结果集（可能不足 chunkIds 全量：脏 id 查不到）
                while (rs.next()) {
                    // LinkedHashMap 保持插入序，前端按 chunk 顺序展示
                    Map<String, String> m = new LinkedHashMap<>();
                    // 列读取出 chunk id
                    m.put("chunkId", rs.getString("id"));
                    // 列读取出块原文
                    m.put("content", rs.getString("content"));
                    // 收进结果列表，顺序与结果集一致
                    out.add(m);
                // while 结束：结果集游标走完（可能少于请求的 id 数）
                }
            // 内层 try 结束：ResultSet 自动关闭，释放服务端游标
            }
        // 表不存在/连接断/数组超长等统一走这里
        } catch (Exception e) {
            // 只 warn，返回已收集的部分，调用方降级展示
            log.warn("[LightRagPgClient] getChunkTexts 失败：{}", e.getMessage());
        // catch 结束：异常已被吞掉，out 里保留已读到的部分
        }
        // 返回已经拿到的块文本（可能为空列表），详情页据此决定显示内容还是"暂无文本"
        return out;
    // 方法结束：调用方永远拿到列表，无需判空
    }

    /**
     * listChunkCorpus —— 取"块级语料"，供 llm-service 的 BM25 关键词检索使用。
     *
     * 为什么需要：
     *   BM25 需要整个语料的词频/文档频率，不能只拿当前召回的几条算分。
     *   这里把块正文 + 所属文件的 file_path 一次性返回，Python 侧缓存后建倒排索引。
     *
     * @param docIds 只取这些文档（形如 doc-<md5>）的块；空/null = 全库
     * @param limit  最多返回多少块（防止全库过大把内存打满）
     * @return [{chunkId, content, filePath}]，查不到/连不上返回空列表
     */
    public List<Map<String, String>> listChunkCorpus(List<String> docIds, int limit) {
        // 结果列表：字段顺序固定，Python 侧按 chunkId/content/filePath 读取
        List<Map<String, String>> out = new ArrayList<>();
        // 池没建起来就没有语料可用，直接返回空让 BM25 自动降级
        if (ds == null) return out;
        // 限制在 1~20000：太小检索不全，太大占内存
        int cap = Math.min(Math.max(limit, 1), 20000);
        // 是否按文档过滤
        boolean filtered = docIds != null && !docIds.isEmpty();
        // 过滤时按 "docId-chunk-%" 前缀批量匹配，走主键索引前缀扫描
        String sql = filtered
                ? "SELECT id, content FROM lightrag_doc_chunks WHERE id LIKE ANY(?) LIMIT ?"
                : "SELECT id, content FROM lightrag_doc_chunks LIMIT ?";
        // 文档 id → file_path 映射：块表本身不存路径，要再查一次 doc_status
        Map<String, String> pathByDoc = new LinkedHashMap<>();
        // 块原文先收在这里，拿到路径后再组装最终结果
        List<String[]> raw = new ArrayList<>();
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            // 参数位：过滤时第 1 位是前缀数组，第 2 位是 limit；不过滤时只有 limit
            int i = 1;
            if (filtered) {
                // doc-<md5> → doc-<md5>-chunk-%
                String[] patterns = new String[docIds.size()];
                for (int k = 0; k < docIds.size(); k++) patterns[k] = docIds.get(k) + "-chunk-%";
                ps.setArray(i++, conn.createArrayOf("text", patterns));
            }
            ps.setInt(i, cap);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String cid = rs.getString("id");
                    String content = rs.getString("content");
                    if (cid == null || cid.isBlank()) continue;
                    // 从块 id 反推文档 id：doc-<md5>-chunk-<NNN> → doc-<md5>
                    int p = cid.lastIndexOf("-chunk-");
                    String docId = p > 0 ? cid.substring(0, p) : "";
                    if (docId.isBlank()) continue;
                    raw.add(new String[]{cid, content == null ? "" : content, docId});
                    pathByDoc.put(docId, "");
                }
            }
        } catch (Exception e) {
            log.warn("[LightRagPgClient] listChunkCorpus 查询块失败：{}", e.getMessage());
            return out;
        }
        // 再查一次 doc_status 拿 file_path：BM25 命中后要能给前端生成引用角标
        if (!pathByDoc.isEmpty()) {
            String pathSql = "SELECT id, file_path FROM lightrag_doc_status WHERE id = ANY(?)";
            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement(pathSql)) {
                ps.setArray(1, conn.createArrayOf("text", pathByDoc.keySet().toArray(new String[0])));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String id = rs.getString("id");
                        String fp = rs.getString("file_path");
                        if (id != null) pathByDoc.put(id, fp == null ? "" : fp);
                    }
                }
            } catch (Exception e) {
                // 路径查询失败不阻断检索：没有 file_path 的块不会生成引用，但答案仍可生成
                log.warn("[LightRagPgClient] listChunkCorpus 查询 file_path 失败：{}", e.getMessage());
            }
        }
        // 组装最终结果
        for (String[] r : raw) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("chunkId", r[0]);
            m.put("content", r[1]);
            m.put("filePath", pathByDoc.getOrDefault(r[2], ""));
            out.add(m);
        }
        return out;
    }

    /**
     * countChunksByDocId —— 统计某篇文档在 LightRAG 里切了多少个块（段落数）。
     *
     * 为什么需要：topic_file.chunks_count 是文档管理页"段落"列的数据源，
     * 但抽取流水线此前从未回填过它（一直停在建表默认值 0），
     * 导致前端把已抽取的文档显示成"0 段"，还连带让上层计数逻辑误判为"未抽取"。
     *
     * 数据源选 lightrag_doc_chunks 而不是 doc_status 的 chunk_count 列：
     *   块表是 LightRAG 真正落原文的地方，数它的行数就是"这篇文档实际的段落数"，
     *   不依赖任何缓存/汇总字段，也不会因为汇总列没刷新而少算。
     *
     * 匹配方式：块 id 形如 doc-{md5}-chunk-{NNN}，用前缀 + '-chunk-%' 通配，
     * 不用正则或 substring，避免 md5 里出现意外字符时漏匹配。
     *
     * @param docId 完整文档 id（形如 "doc-{md5}"）
     * @return 块数量；连不上库 / 查不到返 0
     */
    public int countChunksByDocId(String docId) {
        // 池没建起来或 docId 为空：直接返 0，避免为一次无效查询去等连接超时
        if (ds == null || docId == null || docId.isBlank()) return 0;
        // 数行数就是数段落：直接落在块表上，不依赖任何汇总字段
        String sql = "SELECT COUNT(*) FROM lightrag_doc_chunks WHERE id LIKE ?";
        // 连接与语句用完自动归还，抽取高峰期也不会把池占满
        try (Connection conn = ds.getConnection();
             // 预编译并按占位符绑定前缀，防注入
             PreparedStatement ps = conn.prepareStatement(sql)) {
            // 转义 LIKE 元字符：docId 理论上只含 [a-z0-9-]，但 LIKE 里的 % 和 _ 仍需防御
            String safe = docId.trim().replace("%", "").replace("_", "");
            // 前缀匹配：doc-xxx-chunk-000 / -001 / ...，只算这篇文档自己的块
            ps.setString(1, safe + "-chunk-%");
            // 执行查询，COUNT 只会返回一行
            try (ResultSet rs = ps.executeQuery()) {
                // 有结果行就取第一列（COUNT 值）直接返回
                if (rs.next()) return rs.getInt(1);
            // 内层 try 结束：ResultSet 自动关闭
            }
        // 库连不上/表缺失都落这里，计数缺失不影响抽取
        } catch (Exception e) {
            // 计数失败不阻断抽取主流程：段落数缺失只是展示问题，实体/关系照常回填
            log.warn("[LightRagPgClient] countChunksByDocId 失败 docId={}：{}", docId, e.getMessage());
        // catch 结束：计数失败只降级为 0，不影响抽取主流程
        }
        // 查不到就返 0：文档管理页会显示 0 段，宁可显示 0 也不要抛异常打断列表刷新
        return 0;
    // 方法结束：返回块数量，查不到或出错统一返回 0
    }

    /**
     * getFullDocMarkdown —— 取这篇文档"转换后的 Markdown 正文"。
     *
     * <p>为什么读 PG 而不是 LightRAG 的 sidecar 目录？
     *   LightRAG 解析后的产物分两处：
     *   - sidecar 目录（{@code *.parsed/} 下的 blocks.jsonl / meta）——
     *     在 LightRAG 容器自己的文件系统里，壳（backend 容器）没有挂载它，读不到；
     *   - full_docs（PG 的 lightrag_doc_full 表）——
     *     存的是 sidecar writer 合并出来的同一份正文（merged_text），
     *     带 {@code {{LRdoc}}} 标记前缀，是块切分的实际来源。
     *   所以壳这一侧能拿到的、且与 sidecar 等价的"转换后 Markdown"就是 full_docs.content。
     *
     * @param docId LightRAG 文档 id（形如 doc-{md5}）
     * @return {content, parseFormat, sidecarLocation}；查不到时 content 为 null
     */
    public Map<String, String> getFullDocMarkdown(String docId) {
        // 结果容器：查不到就返回 content=null，调用方据此展示"暂不可用"
        Map<String, String> out = new LinkedHashMap<>();
        // 池不可用或 docId 为空：直接返回空结果，避免为一次无效查询去等连接超时
        if (ds == null || docId == null || docId.isBlank()) return out;
        // 只取三列：正文、解析格式、sidecar 位置
        String sql = "SELECT content, parse_format, sidecar_location FROM lightrag_doc_full WHERE id = ? LIMIT 1";
        // try-with-resources：连接与语句用完自动归还/关闭，异常路径也不会漏还连接
        try (Connection conn = ds.getConnection();
             // 预编译一次 SQL，参数走占位符，天然防注入
             PreparedStatement ps = conn.prepareStatement(sql)) {
            // 绑定参数（docId 来自台账，仍不信任）
            ps.setString(1, docId.trim());
            // 执行查询，至多一行
            try (ResultSet rs = ps.executeQuery()) {
                // 有结果行才继续
                if (rs.next()) {
                    // 取出原始正文（可能是 null）
                    String raw = rs.getString("content");
                    // 取出解析格式（raw / lightrag）
                    String fmt = rs.getString("parse_format");
                    // 取出 sidecar 位置（供前端展示溯源信息）
                    String sidecar = rs.getString("sidecar_location");
                    // 剥掉 lightrag 格式的 {{LRdoc}} 标记前缀，还原成裸正文
                    out.put("content", stripLightragPrefix(raw, fmt));
                    // 解析格式
                    out.put("parseFormat", fmt == null ? "" : fmt);
                    // sidecar 位置
                    out.put("sidecarLocation", sidecar == null ? "" : sidecar);
                // if 结束：查不到就保持空结果
                }
            // 内层 try 结束：ResultSet 自动关闭，释放服务端游标
            }
        // 表不存在/连接断等统一走这里
        } catch (Exception e) {
            // 只 warn，返回空结果：详情页据此降级展示"暂不可用"，不影响其它区块
            log.warn("[LightRagPgClient] getFullDocMarkdown 失败 docId={}：{}", docId, e.getMessage());
        // catch 结束
        }
        // 返回读到的正文（可能只有 content 一项为空）
        return out;
    // 方法结束
    }

    /**
     * stripLightragPrefix —— 剥掉 lightrag 格式的 {@code {{LRdoc}}} 标记前缀。
     *
     * <p>与 LightRAG 侧 {@code strip_lightrag_doc_prefix} 的语义一致：
     * 只有 parse_format 明确是 "lightrag" 时才剥，其它格式原样返回，
     * 避免一份恰好以 "{{LRdoc}}" 开头的 raw 文档被误截断。
     */
    // 私有静态方法：剥标记前缀
    private static String stripLightragPrefix(String content, String parseFormat) {
        // 空正文
        if (content == null) return null;
        // 不是 lightrag 格式：原样返回
        if (!"lightrag".equals(parseFormat)) return content;
        // 标记前缀常量（与 LightRAG constants.LIGHTRAG_DOC_CONTENT_PREFIX 一致）
        String prefix = "{{LRdoc}}";
        // 以标记开头才剥
        if (content.startsWith(prefix)) return content.substring(prefix.length());
        // 不以标记开头：原样返回
        return content;
    // 方法结束
    }

    /**
     * docIdByFilePath —— 按"原始文件名"反查 LightRAG 的 doc_id。
     *
     * 用途（重抽取前置删除）：
     *   - 重抽取要先把 LightRAG 里的旧文档删掉，否则同名同内容再次上传必然 409；
     *   - 但壳自己的 topic_file.doc_id 可能是 NULL（历史脏数据），
     *     而 topic_file.share_key 存的是"内容 sha256 前 32 位"，和 LightRAG 的
     *     doc_id（= doc- + md5(规范化 file_path)）完全不是一个东西，不能拿来拼；
     *   - LightRAG 的 lightrag_doc_status 表里 file_path 就是上传时的文件名，
     *     按它反查 id 是最可靠的一手信息。
     *
     * @param filePath 上传时的原始文件名（如 "mechanics.md"）
     * @return 形如 "doc-{md5}" 的 id；查不到返空串
     */
    public String docIdByFilePath(String filePath) {
        // 池不可用或文件名为空：返空串，调用方跳过重抽取前置删除
        if (ds == null || filePath == null || filePath.isBlank()) return "";
        // 按文件名查 doc_status，同名多条时取 id 最小的一条，保证每次结果一致
        String sql = "SELECT id FROM lightrag_doc_status WHERE file_path = ? ORDER BY id LIMIT 1";
        // 连接/语句自动归还，查完立刻释放
        try (Connection conn = ds.getConnection();
             // 预编译并绑定参数，防止文件名里的引号破坏 SQL
             PreparedStatement ps = conn.prepareStatement(sql)) {
            // 参数绑定防注入；trim 掉上传时可能带的空白
            ps.setString(1, filePath.trim());
            // 执行查询，命中至多一行
            try (ResultSet rs = ps.executeQuery()) {
                // LIMIT 1 保证至多一行；命中就走下面的读取
                if (rs.next()) {
                    // 取出 LightRAG 生成的 doc-{md5} 主键
                    String id = rs.getString("id");
                    // 空串约定 = 查不到；这里再兜一次 null，避免上层拿到 null 拼字符串
                    return id == null ? "" : id.trim();
                // if 结束：本行有记录时已在上面 return
                }
            // 内层 try 结束：结果集自动关闭
            }
        // 库连不上/SQL 字段缺失都落这里
        } catch (Exception e) {
            // 查不到一手 doc_id 的后果：重抽取前置删除跳过 → 同名同内容再上传会 409
            log.warn("[LightRagPgClient] docIdByFilePath 失败：{}", e.getMessage());
        // catch 结束：异常被降级成"没有对应记录"
        }
        // 没查到就返空串：调用方据此判断"这篇文档在 LightRAG 里没有对应记录"
        return "";
    // 方法结束：命中返回 doc-{md5}，未命中返回空串
    }

    /**
     * docFilePath —— 按文档 id 查该文档的"原始文件名"（lightrag_doc_status.file_path）。
     *
     * 用途（文档格式规范为 Markdown；对象存储里的文件需要管理映射）：
     *   - topic_file.filename 是 LightRAG 同步时从 content_summary 首行提的"标题"（没有 .md 后缀）；
     *   - 而 LightRAG 自己的 doc_status 表里记录了每篇文档真实的原始文件名（带 .md 后缀），
     *     这是权威映射源——比按 Neo4j file_path（多文件 <SEP> 列表）反猜可靠得多。
     *
     * @param docId 形如 "doc-{md5}"（完整 id）
     * @return 原始文件名（如 "01a-妃子笑-xxx.md"）；查不到返空串
     */
    public String docFilePath(String docId) {
        // 池不可用或 docId 为空：返空串，管理端显示"未知文件名"
        if (ds == null || docId == null || docId.isBlank()) return "";
        // 按主键查文件名，SQL 里已排除 NULL 和空串，避免拿到"看起来有值其实没意义"的结果
        String sql = "SELECT file_path FROM lightrag_doc_status WHERE id = ? AND file_path IS NOT NULL AND file_path <> '' LIMIT 1";
        // 连接/语句用完自动归还，避免详情页高频访问时占满池子
        try (Connection conn = ds.getConnection();
             // 预编译 + 占位符，防止 docId 里夹带 SQL 片段
             PreparedStatement ps = conn.prepareStatement(sql)) {
            // 参数绑定防注入（docId 来自 Neo4j 查询结果，仍不信任）
            ps.setString(1, docId);
            // 执行查询，至多一行
            try (ResultSet rs = ps.executeQuery()) {
                // SQL 里已过滤 file_path 非空 + LIMIT 1，至多一行
                if (rs.next()) {
                    // 取出 LightRAG 记录的原始文件名（带后缀）
                    String fp = rs.getString("file_path");
                    // 空串约定 = 查不到（前端展示"未知文件名"）
                    return fp == null ? "" : fp.trim();
                // if 结束：命中记录时已在上面 return
                }
            // 内层 try 结束：结果集自动关闭
            }
        // 库连不上/表缺失都落这里
        } catch (Exception e) {
            // 失败后果：对象存储里的文件失去与文档的映射，管理端只能按 doc_id 展示
            log.warn("[LightRagPgClient] docFilePath 失败：{}", e.getMessage());
        // catch 结束：异常被降级成"未知文件名"
        }
        // 没查到返空串：调用方据此回退到按 doc_id 展示
        return "";
    // 方法结束：命中返回真实文件名，未命中返回空串
    }
// 类结束：LightRAG PG 的四类只读查询（块文本、块计数、id 反查、文件名反查）到此收束
}