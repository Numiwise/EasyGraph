package com.lightrag.v4.client;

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

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 直连 LightRAG PostgreSQL（容器 lightrag-postgres）—— 仅用于按 chunk id 取文本。
 */
@Component
public class LightRagPgClient {

    private static final Logger log = LoggerFactory.getLogger(LightRagPgClient.class);

    // ====== 配置 ======
    @Value("${lightrag.pg.host:lightrag-postgres}")
    private String host;
    @Value("${lightrag.pg.port:5432}")
    private int port;
    @Value("${lightrag.pg.user:lightrag}")
    private String user;
    @Value("${lightrag.pg.password:LightRAG2026pg}")
    private String password;
    @Value("${lightrag.pg.database:lightrag}")
    private String db;

    private HikariDataSource ds;

    @PostConstruct
    public void init() {
        try {
            HikariConfig cfg = new HikariConfig();
            cfg.setJdbcUrl("jdbc:postgresql://" + host + ":" + port + "/" + db);
            cfg.setUsername(user);
            cfg.setPassword(password);
            cfg.setMaximumPoolSize(5);
            cfg.setMinimumIdle(1);
            cfg.setConnectionTimeout(5000);
            cfg.setDriverClassName("org.postgresql.Driver");
            this.ds = new HikariDataSource(cfg);
            log.info("[LightRagPgClient] initialized jdbc=postgresql://{}:{}/{}", host, port, db);
        } catch (Exception e) {
            log.warn("[LightRagPgClient] init 失败：{} — 详情页『块文本』将降级为空", e.getMessage());
        }
    }

    @PreDestroy
    public void close() {
        try { if (ds != null) ds.close(); } catch (Exception ignored) {}
    }

    /**
     * 按 chunk id 列表批量取原文文本。
     *
     * @param chunkIds chunk id 列表（doc-xxx-chunk-NNN）
     * @return [{chunkId, content}] 列表
     */
    public List<Map<String, String>> getChunkTexts(List<String> chunkIds) {
        List<Map<String, String>> out = new ArrayList<>();
        if (ds == null || chunkIds == null || chunkIds.isEmpty()) return out;
        // 用 ANY(?) 一次性 IN 查询，避免 N+1
        String sql = "SELECT id, content FROM lightrag_doc_chunks WHERE id = ANY(?)";
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            // PG 数组字面量：{id1,id2,id3}  —— 直接用 setArray 转 String[]
            String[] arr = chunkIds.toArray(new String[0]);
            ps.setArray(1, conn.createArrayOf("text", arr));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("chunkId", rs.getString("id"));
                    m.put("content", rs.getString("content"));
                    out.add(m);
                }
            }
        } catch (Exception e) {
            log.warn("[LightRagPgClient] getChunkTexts 失败：{}", e.getMessage());
        }
        return out;
    }

    /**
     * docFilePath —— 按文档 id 查该文档的"原始文件名"（lightrag_doc_status.file_path）。
     *
     * 用途（用户最新要求"文档格式应该是 Markdown；放进对象存储并建立好管理映射"）：
     *   - topic_file.filename 是 LightRAG 同步时从 content_summary 首行提的"标题"（没有 .md 后缀）；
     *   - 而 LightRAG 自己的 doc_status 表里记录了每篇文档真实的原始文件名（带 .md 后缀），
     *     这是权威映射源——比按 Neo4j file_path（多文件 <SEP> 列表）反猜可靠得多。
     *
     * @param docId 形如 "doc-{md5}"（完整 id）
     * @return 原始文件名（如 "01a-妃子笑-xxx.md"）；查不到返空串
     */
    public String docFilePath(String docId) {
        if (ds == null || docId == null || docId.isBlank()) return "";
        String sql = "SELECT file_path FROM lightrag_doc_status WHERE id = ? AND file_path IS NOT NULL AND file_path <> '' LIMIT 1";
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, docId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String fp = rs.getString("file_path");
                    return fp == null ? "" : fp.trim();
                }
            }
        } catch (Exception e) {
            log.warn("[LightRagPgClient] docFilePath 失败：{}", e.getMessage());
        }
        return "";
    }
}