package com.lightrag.v4.client;

/*
 * ============================================================================
 * EsClient —— V4 与 Elasticsearch 关键词检索接口
 * ============================================================================
 *
 * 业务背景：
 *   - V4 默认不强制启 ES 容器（启动慢、内存大）
 *   - 但客户端代码已经写好，将来加容器 + 改 application.yml 即可立刻用
 *   - 关键概念：基础认证 + 关键字 multi_match 搜索 + 健康检查
 *
 * 关键概念：
 *   - ES 8.x 必须 basic auth（apiKey 或 basic）
 *   - 我们用 basic（user:password 走 Authorization: Basic base64）
 *   - RestClientBuilder.setHttpClientConfigCallback 设 CredentialsProvider
 *   - ElasticsearchClient 是 8.x 强类型客户端
 *
 * 失败模式：连不上 / index 不存在 → search 返 []
 *
 * ============================================================================
 */

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Elasticsearch 8.x 客户端（co.elastic.clients:elasticsearch-java）。
 *
 * V4 demo 当前不启动 ES 容器，所以本类大多情况下 ping=false、search 返 []。
 * 等真要 ES 时：docker compose 起来 + 改 application.yml → 即可。
 */
@Component
public class EsClient {

    private static final Logger log = LoggerFactory.getLogger(EsClient.class);

    @Value("${lightrag.elasticsearch.hosts[0]:http://127.0.0.1:9210}")
    private String host;
    @Value("${lightrag.elasticsearch.username:}")
    private String username;
    @Value("${lightrag.elasticsearch.password:}")
    private String password;

    private RestClient restClient;
    private ElasticsearchClient es;

    @PostConstruct
    public void init() {
        try {
            // HttpHost 是 Apache HttpComponent 的 URI 封装
            HttpHost http = HttpHost.create(host);
            RestClientBuilder b = RestClient.builder(http);
            // basic auth：把所有请求都加上 Authorization: Basic base64(user:password)
            if (username != null && !username.isBlank()) {
                CredentialsProvider cp = new BasicCredentialsProvider();
                cp.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(username, password));
                b.setHttpClientConfigCallback(httpClientBuilder -> httpClientBuilder.setDefaultCredentialsProvider(cp));
            }
            this.restClient = b.build();
            // RestClientTransport 是 8.x 的传输层，JacksonJsonpMapper 处理 JSON 序列化
            RestClientTransport transport = new RestClientTransport(restClient, new JacksonJsonpMapper());
            this.es = new ElasticsearchClient(transport);
            log.info("[EsClient] initialized host={}", host);
        } catch (Exception e) {
            log.warn("[EsClient] init 失败：{}", e.getMessage());
        }
    }

    @PreDestroy
    public void close() {
        try { if (restClient != null) restClient.close(); } catch (Exception ignored) {}
    }

    /** 探活：es.ping() 返 boolean（不发 HTTP 头 authorization 时可能失败）。 */
    public boolean ping() {
        if (es == null) return false;
        try {
            return es.ping().value();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 关键词搜索。
     *
     *   query = { multi_match { query: keyword, fields: ["title^2", "content"] } }
     *
     * 命中：返回 [{id, score, source}]。
     */
    public List<Map<String, Object>> searchKeyword(String index, String keyword, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (es == null || keyword == null || keyword.isBlank()) return out;
        try {
            // Query.of DSL 构造 multi_match
            Query q = Query.of(qb -> qb.multiMatch(mm -> mm
                    .query(keyword)
                    .fields("title^2", "content")));
            SearchResponse<Map> resp = es.search(s -> s
                            .index(index)
                            .size(limit)
                            .query(q),
                    Map.class);
            // 累加每条 hit 的分数 + 源数据
            for (Hit<Map> h : resp.hits().hits()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", h.id());
                row.put("score", h.score());
                row.put("source", h.source());
                out.add(row);
            }
        } catch (Exception e) {
            log.debug("[EsClient] search 失败/无结果: {}", e.getMessage());
        }
        return out;
    }
}
