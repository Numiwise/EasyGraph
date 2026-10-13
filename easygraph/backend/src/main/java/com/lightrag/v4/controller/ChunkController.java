package com.lightrag.v4.controller;

/*
 * ============================================================================
 * ChunkController —— 块（chunk）详情 API
 * ============================================================================
 *
 * 一句话：给"块详情页"提供数据 —— 一个块的原文 + 它属于哪个文档 +
 *         它贡献了哪些实体和关系。
 *
 * 业务（用户要求）：
 *   "块列表那里，允许点击块，进入块详情，知道属于哪个文档，有哪些实体和关系。"
 *
 * 数据链路：
 *   chunkId 形如 doc-{32位md5}-chunk-001（LightRAG 抽取时给每个原文片段的编号）
 *     1) 解析 md5 → topic_file.share_key 反查所属文档（多条记录可共享同一文件实体）
 *     2) LightRAG PG（lightrag_doc_chunks 表）按 id 取块原文文本
 *     3) Neo4j 克隆图查"引用了该块"的实体 / 关系（source_id CONTAINS chunkId）
 *
 * 端点：
 *   GET /api/chunks/{chunkId}/detail
 *
 * ============================================================================
 */

import com.lightrag.v4.client.LightRagPgClient;
import com.lightrag.v4.client.Neo4jClient;
import com.lightrag.v4.domain.TopicFile;
import com.lightrag.v4.repository.mapper.TopicFileMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 块详情端点（/api/chunks/*）。
 * 依赖：
 *   - TopicFileMapper：按 share_key 反查文档记录
 *   - LightRagPgClient：直连 LightRAG PG 取块原文
 *   - Neo4jClient：全图查该块贡献的实体 / 关系
 *   - DocController.enrich：文档行补充 topicTitle/subTopicName（跨 Controller 复用）
 */
@RestController
@RequestMapping("/api/chunks")
public class ChunkController {

    private final TopicFileMapper topicFileMapper;
    private final LightRagPgClient lightragPg;
    private final Neo4jClient neo4j;
    private final DocController docController;

    public ChunkController(TopicFileMapper topicFileMapper,
                           LightRagPgClient lightragPg,
                           Neo4jClient neo4j,
                           DocController docController) {
        this.topicFileMapper = topicFileMapper;
        this.lightragPg = lightragPg;
        this.neo4j = neo4j;
        this.docController = docController;
    }

    /**
     * GET /api/chunks/{chunkId}/detail —— 块详情。
     *
     * 响应：{
     *   ok, chunkId, docMd5,
     *   content        块原文文本（LightRAG PG）,
     *   docs           该块所属文档记录数组（topic_file；可能多条共享同一文件）,
     *   entities       该块贡献的实体（name/type/description）,
     *   relations      该块贡献的关系（source/rel/target/relDesc/relKeywords）
     * }
     */
    @GetMapping("/{chunkId}/detail")
    public Map<String, Object> detail(@PathVariable String chunkId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            // 1) 解析 chunkId：doc-{md5}-chunk-{NNN}
            String cid = chunkId.trim();
            String md5 = "";
            int p2 = cid.lastIndexOf("-chunk-");
            if (cid.startsWith("doc-") && p2 > 4) md5 = cid.substring(4, p2);
            resp.put("ok", true);
            resp.put("chunkId", cid);
            resp.put("docMd5", md5);

            // 2) 块原文文本（LightRAG PG；查不到则空串，前端显示"暂无文本"）
            String content = "";
            for (Map<String, String> c : lightragPg.getChunkTexts(List.of(cid))) {
                content = c.getOrDefault("content", "");
            }
            resp.put("content", content);

            // 3) 所属文档（topic_file 按 share_key 反查；enrich 补 topicTitle/subTopicName）
            List<Map<String, Object>> docRows = new ArrayList<>();
            if (!md5.isBlank()) {
                List<TopicFile> tfs = topicFileMapper.selectByShareKey(md5);
                docRows.addAll(docController.enrichPublic(tfs));
            }
            resp.put("docs", docRows);

            // 4) 该块贡献的实体 / 关系（Neo4j 全图查 + 去重）
            resp.put("entities", neo4j.entitiesByChunk(cid, 100));
            resp.put("relations", neo4j.relationsByChunk(cid, 100));
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }
}
