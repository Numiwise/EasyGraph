package com.lightrag.v4.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import jakarta.annotation.PostConstruct;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Qdrant 客户端（V4 向量库）—— 走 HTTP REST API。
 *
 * Qdrant 的官方 Java 客户端（io.qdrant）只发布在 GitHub，未上 Maven Central；
 * 用 HTTP REST 更轻量，依赖只有 Spring WebClient。
 *
 * 端点：
 *   GET    /collections/{name}/exists
 *   PUT    /collections/{name}                  （创建）
 *   POST   /collections/{name}/points           （upsert）
 *   POST   /collections/{name}/points/search    （搜索）
 *
 * 失败模式：连不上 → ping 返 false；启动不阻断。
 */
@Component
public class QdrantVectorClient {

    private static final Logger log = LoggerFactory.getLogger(QdrantVectorClient.class);

    @Value("${lightrag.qdrant.url:http://127.0.0.1:6335}")
    private String qdrantUrl;

    @Value("${lightrag.qdrant.collection:lightrag_v4}")
    private String collection;

    @Value("${lightrag.llm.embedding-dim:1024}")
    private int dim;

    private WebClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    @PostConstruct
    public void init() {
        this.http = WebClient.builder().baseUrl(qdrantUrl).build();
        ensureCollection();
        log.info("[QdrantVectorClient] initialized baseUrl={} collection={} dim={}",
                qdrantUrl, collection, dim);
    }

    /** 集合是否存在；不存在则按 dim 建一个。 */
    public void ensureCollection() {
        try {
            Map exists = http.get()
                    .uri("/collections/{c}/exists", collection)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .onErrorResume(e -> Mono.just(Map.of("exists", "error")))
                    .block();
            Object status = exists == null ? null : exists.get("exists");
            if (status != null && status.equals(true)) {
                log.debug("[QdrantVectorClient] collection {} already exists", collection);
                return;
            }
            Map<String, Object> body = Map.of(
                    "vectors", Map.of(
                            "size", dim,
                            "distance", "Cosine"));
            http.put()
                    .uri("/collections/{c}", collection)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
            log.info("[QdrantVectorClient] created collection={} dim={}", collection, dim);
        } catch (Exception e) {
            log.warn("[QdrantVectorClient] ensureCollection 失败: {}", e.getMessage());
        }
    }

    public boolean ping() {
        try {
            Map root = http.get().uri("/").retrieve().bodyToMono(Map.class).block();
            // Qdrant / 返回 {"title":"qdrant","version":"x.y.z",...}
            return root != null && root.containsKey("version");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 写入/更新若干点（upsert）。
     * points: List of Map{id, vector: float[], payload: Map}
     */
    public boolean upsertPoints(List<Map<String, Object>> points) {
        if (points == null || points.isEmpty()) return false;
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("points", points);
            http.put()
                    .uri("/collections/{c}/points", collection)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
            return true;
        } catch (Exception e) {
            log.debug("[QdrantVectorClient] upsert 失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 相似度搜索。
     * @param queryVector  query 向量（bge-m3 dim=1024）
     * @param topK         返回多少
     */
    public List<Map<String, Object>> search(List<Float> queryVector, int topK) {
        try {
            Map<String, Object> body = Map.of(
                    "vector", queryVector,
                    "limit", topK,
                    "with_payload", true);
            Map resp = http.post()
                    .uri("/collections/{c}/points/search", collection)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
            if (resp == null) return List.of();
            Object result = resp.get("result");
            if (result instanceof List<?> l) {
                return (List<Map<String, Object>>) l;
            }
            return List.of();
        } catch (Exception e) {
            log.debug("[QdrantVectorClient] search 失败: {}", e.getMessage());
            return List.of();
        }
    }

    public String collection() { return collection; }
}
