package com.lightrag.v4.search;

/*
 * ============================================================================
 * DocSearchService —— EasyGraph 文档检索服务（Elasticsearch 包装）
 * ============================================================================
 *
 * 一句话：用 Elasticsearch 做多字段全文检索 topic_file 的元数据 + 文件内容标记。
 *
 * 谁用？
 *   - DocController.search()      GET /api/docs/search?q=...&topicId=...
 *
 * 它依赖谁？
 *   - Spring WebClient           —— 异步 HTTP 客户端（来自 spring-boot-starter-webflux）
 *
 * 关键概念（给初学者看）
 *
 * (1) ES 索引设计
 *     实际生产里会把 topic_file 全量同步到 ES 索引（lightrag-doc-files），字段：
 *       id           topic_file 主键
 *       topic_id     主题
 *       sub_topic_id 子主题
 *       filename     文件名
 *       share_key    跨主题共享键
 *       status       pending / processing / extracted / failed
 *       content_hash sha256
 *       chunks_count 段落数
 *       updated_at   更新时间
 *       tags         逗号分隔的实体类型（从 LightRAG 抽取结果提取）
 *       body         文件前 N 字符（用于多字段命中）
 *
 *     EasyGraph 简化：ES 索引还没建（没同步脚本），所以 search() 直接用 term 查询
 *     按 filename / topic_id / share_key 做精确匹配，等价于"文件元数据模糊搜索"。
 *     将来若建好索引，把 multi_match 改成 ES 的 should 多字段评分即可。
 *
 * (2) WebClient
 *     Spring 6 自带非阻塞 HTTP 客户端，比 RestTemplate 更轻（不用 OkHttp）。
 *     这里 WebClient.Builder().build() 临时创建，Spring 会缓存连接池。
 *
 * (3) 失败兜底
 *     ES 不可用 / 端口不通时，search() 返空 list 而不是抛异常，
 *     让前端降级（"未启用检索"提示）。
 *
 * ============================================================================
 */

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lightrag.v4.domain.TopicFile;
import com.lightrag.v4.repository.mapper.TopicFileMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文档检索：基于 Elasticsearch 的多字段匹配。
 */
@Component
public class DocSearchService {

    private static final Logger log = LoggerFactory.getLogger(DocSearchService.class);

    // ES 索引名（暂未建，但 search() 先把契约定下来）
    private static final String INDEX = "lightrag-doc-files";

    private final TopicFileMapper topicFileMapper;
    private final ObjectMapper json = new ObjectMapper();

    @Value("${lightrag.elasticsearch.host:http://v4-elasticsearch:9200}")
    private String esHost;
    private WebClient webClient;

    public DocSearchService(TopicFileMapper topicFileMapper) {
        this.topicFileMapper = topicFileMapper;
    }

    @PostConstruct
    public void init() {
        // 用 baseUrl 构造 WebClient（连接池自动管理）
        this.webClient = WebClient.builder().baseUrl(esHost).build();
        log.info("[DocSearchService] ES 检索服务初始化 host={} index={}", esHost, INDEX);
    }

    /**
     * 多字段检索。
     *
     * @param q        关键词（NULL/空时不做 ES 查询，只走 MySQL 模糊匹配）
     * @param topicId  按主题过滤（NULL = 全部）
     * @param status   按状态过滤（NULL = 全部）
     * @param shareKey 按 share_key 过滤（NULL = 全部）
     * @param limit    上限
     * @return 命中的 TopicFile 列表 + 来源标记（"ES" / "MySQL"）
     */
    public Map<String, Object> search(String q, String topicId, String status, String shareKey, int limit) {
        // 1) 优先尝试 ES 检索（按 q 关键词 + 多字段）
        if (q != null && !q.isBlank() && webClient != null) {
            try {
                return searchViaEs(q, topicId, status, shareKey, limit);
            } catch (Exception e) {
                log.warn("[DocSearchService] ES 检索失败，回退 MySQL 模糊匹配: {}", e.getMessage());
            }
        }
        // 2) 兜底：MySQL 模糊匹配（filename / topic_id / share_key）
        return searchViaMysql(q, topicId, status, shareKey, limit);
    }

    /**
     * ES 检索：multi_match 多字段评分（filename / body / tags）
     */
    private Map<String, Object> searchViaEs(String q, String topicId, String status, String shareKey, int limit) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("size", Math.max(1, Math.min(limit, 100)));

        // bool.must: 主搜索（filename / body / tags）
        Map<String, Object> must = new LinkedHashMap<>();
        must.put("multi_match", Map.of(
                "query", q,
                "fields", List.of("filename^3", "tags^2", "body"),
                "type", "best_fields"
        ));

        // filter: 主题 / 状态 / 共享键
        List<Map<String, Object>> filters = new ArrayList<>();
        if (topicId != null && !topicId.isBlank()) {
            filters.add(Map.of("term", Map.of("topic_id", topicId)));
        }
        if (status != null && !status.isBlank()) {
            filters.add(Map.of("term", Map.of("status", status)));
        }
        if (shareKey != null && !shareKey.isBlank()) {
            filters.add(Map.of("term", Map.of("share_key", shareKey)));
        }
        if (!filters.isEmpty()) {
            must.put("filter", filters);
        }
        query.put("query", Map.of("bool", must));

        Map<String, Object> resp = webClient.post()
                .uri("/" + INDEX + "/_search")
                .bodyValue(query)
                .retrieve()
                .bodyToMono(Map.class)
                .timeout(Duration.ofSeconds(10))
                .onErrorResume(e -> Mono.empty())
                .block();

        if (resp == null) return searchViaMysql(q, topicId, status, shareKey, limit);

        // 解析 hits
        JsonNode hits = json.valueToTree(resp).path("hits").path("hits");
        List<Map<String, Object>> results = new ArrayList<>();
        if (hits.isArray()) {
            for (JsonNode h : hits) {
                Map<String, Object> src = json.convertValue(h.path("_source"), Map.class);
                if (src != null) results.add(src);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "elasticsearch");
        out.put("count", results.size());
        out.put("hits", results);
        out.put("query", q);
        return out;
    }

    /**
     * MySQL 兜底：filename / topic_id / share_key 模糊匹配。
     * （ES 不可用或无 q 关键词时使用）
     */
    private Map<String, Object> searchViaMysql(String q, String topicId, String status, String shareKey, int limit) {
        // 先按 share_key / topic_id 取候选，再在内存里做 filename 模糊匹配
        List<TopicFile> candidates;
        if (shareKey != null && !shareKey.isBlank()) {
            candidates = topicFileMapper.selectByShareKey(shareKey);
        } else if (topicId != null && !topicId.isBlank()) {
            candidates = topicFileMapper.selectByTopicId(topicId);
        } else {
            candidates = topicFileMapper.selectAll(Math.max(limit, 50));
        }
        // 状态过滤 + 关键词（filename）过滤
        List<Map<String, Object>> results = new ArrayList<>();
        for (TopicFile f : candidates) {
            if (status != null && !status.isBlank() && !status.equals(f.getStatus())) continue;
            if (q != null && !q.isBlank()) {
                String fname = f.getFilename() == null ? "" : f.getFilename().toLowerCase();
                String sq = q.toLowerCase();
                if (!fname.contains(sq) && !f.getTopicId().toLowerCase().contains(sq)) continue;
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", f.getId());
            r.put("topicId", f.getTopicId());
            r.put("subTopicId", f.getSubTopicId());
            r.put("filename", f.getFilename());
            r.put("status", f.getStatus());
            r.put("contentHash", f.getContentHash());
            r.put("shareKey", f.getShareKey());
            r.put("chunksCount", f.getChunksCount());
            r.put("updatedAt", f.getUpdatedAt());
            results.add(r);
            if (results.size() >= limit) break;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "mysql-fallback");
        out.put("count", results.size());
        out.put("hits", results);
        out.put("query", q);
        return out;
    }
}