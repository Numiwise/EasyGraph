package com.lightrag.v4.client;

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
 * Elasticsearch 检索 demo (task E)。
 *
 * - 使用 Elastic 官方 Java Client 8.x
 * - 走 HTTP basic auth (lightrag.elasticsearch.username/password)
 * - 默认 hosts[0] (application.yml)
 *
 * 失败模式：
 *   - ES 不可达 → 不会启动失败；searchKeyword 直接返空 + 日志一条 warn
 *   - index 不存在 → 同样空（catch NotFoundException）
 */
@Component
public class EsClient {

    private static final Logger log = LoggerFactory.getLogger(EsClient.class);

    @Value("${lightrag.elasticsearch.hosts[0]:http://127.0.0.1:19200}")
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
            HttpHost http = HttpHost.create(host);
            RestClientBuilder b = RestClient.builder(http);
            if (username != null && !username.isBlank()) {
                CredentialsProvider cp = new BasicCredentialsProvider();
                cp.setCredentials(AuthScope.ANY,
                        new UsernamePasswordCredentials(username, password));
                b.setHttpClientConfigCallback(httpClientBuilder -> httpClientBuilder.setDefaultCredentialsProvider(cp));
            }
            this.restClient = b.build();
            RestClientTransport transport = new RestClientTransport(restClient, new JacksonJsonpMapper());
            this.es = new ElasticsearchClient(transport);
            log.info("[EsClient] initialized host={}", host);
        } catch (Exception e) {
            log.warn("[EsClient] init 失败：{}", e.getMessage());
        }
    }

    @PreDestroy
    public void close() {
        try {
            if (restClient != null) restClient.close();
        } catch (Exception ignored) {}
    }

    public boolean ping() {
        if (es == null) return false;
        try {
            return es.ping().value();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 简单 keyword 搜（multi_match across title + content）。
     * 命中失败（无 ES / 无 index）返空 List。
     */
    public List<Map<String, Object>> searchKeyword(String index, String keyword, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (es == null || keyword == null || keyword.isBlank()) return out;
        try {
            Query q = Query.of(qb -> qb.multiMatch(mm -> mm
                    .query(keyword)
                    .fields("title^2", "content")));
            SearchResponse<Map> resp = es.search(s -> s
                            .index(index)
                            .size(limit)
                            .query(q),
                    Map.class);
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
