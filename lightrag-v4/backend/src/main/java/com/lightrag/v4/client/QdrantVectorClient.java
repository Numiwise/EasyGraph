package com.lightrag.v4.client;

/*
 * ============================================================================
 * QdrantVectorClient —— V4 与 Qdrant 向量库 HTTP 接口对话
 * ============================================================================
 *
 * 业务用途：
 *   - 启动时检查 collection（bge-m3 1024 维）是否存在，没有就建
 *   - 上传点向量 / 搜索相似向量
 *
 * 为什么用 HTTP 而不用官方 Java gRPC 客户端？
 *   - Qdrant 官方 Java SDK 历史上只发 GitHub releases，没上 Maven Central；
 *   - 所以走 HTTP REST 更简单且依赖少
 *
 * 关键概念：
 *   - WebClient.builder().baseUrl(...)   复用 LightRagClient 那种 client
 *   - qdrant /collections/{name}/exists  GET
 *   - qdrant /collections/{name}         PUT (size, distance)
 *   - qdrant /collections/{name}/points  PUT (upsert)
 *   - qdrant /collections/{name}/points/search  POST (vector, limit)
 *
 * 失败模式：qdrant 容器没起 → init() 不会抛错，ping() 返 false，search 返回 []
 *
 * ============================================================================
 */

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
 * Qdrant 向量库客户端（HTTP REST）。
 *
 * 公开方法：
 *   ensureCollection()                  启动时确认 collection 存在
 *   ping()                              连通性测试
 *   upsertPoints(points)                写若干条 point（[{id, vector, payload}]）
 *   search(vector, topK)                相似度搜索，返回 [{id, score, payload}]
 *   collection()                        当前 collection 名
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

    /**
     * 启动时：检查 collection 是否存在；不存在就建。
     * Qdrant 的"distance=Cosine"——余弦相似度，最适合 bge-m3 这种语义向量。
     */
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
            // size = 向量维度；distance = Cosine（余弦相似度）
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

    /** 连通性测试。/ 一般会返 {"title":"qdrant","version":"x.y.z",...} */
    public boolean ping() {
        try {
            Map root = http.get().uri("/").retrieve().bodyToMono(Map.class).block();
            return root != null && root.containsKey("version");
        } catch (Exception e) {
            return false;
        }
    }

    /** upsert 多个 point。失败返 false。 */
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
     * request body: { vector: List<Float>, limit: int, with_payload: true }
     * 响应 result 数组：[{id, score, payload}]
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
