package com.lightrag.v4.client;

/*
 * ============================================================================
 * QdrantVectorClient —— EasyGraph 与 Qdrant 向量库的 HTTP REST 客户端
 * ============================================================================
 *
 * 一句话：用 HTTP REST 调 easygraph-qdrant（向量库）。
 *
 * 谁调它？
 *   - EasyGraph demo 当前没人直接调；保留给"将文件 chunk 写到向量库"等未来场景。
 *
 * 它依赖谁？
 *   - Spring WebClient
 *
 * 关键概念（给初学者看）
 *
 * (1) 为什么不直接用 Qdrant 官方 Java gRPC 客户端？
 *     Qdrant 的官方 Java SDK 历史只发 GitHub release，没上 Maven Central。
 *     走 HTTP REST 更轻量、依赖少。
 *
 * (2) WebClient.builder().baseUrl(...)   复用 LightRagClient 那种 client
 *     baseUrl = application.yml 里的 lightrag.qdrant.url（默认 http://127.0.0.1:6335）
 *
 * (3) qdrant 端点
 *     - /                     = GET  → {"title":"qdrant","version":"..."}
 *     - /collections/{c}/exists  = GET
 *     - /collections/{c}     = PUT  (size, distance)
 *     - /collections/{c}/points       = PUT  (upsert)
 *     - /collections/{c}/points/search = POST (vector, limit, with_payload)
 *
 * (4) Cosine distance
 *     余弦相似度。最适合 bge-m3 这种"语义向量"：方向对了大小无所谓。
 *
 * (5) "409 Conflict"
 *     启动 ensureCollection 时如果 collection 已存在，会 409。
 *     这其实是"好"的，告诉我们已经有了。catch 后继续走即可。
 *
 * ============================================================================
 */

// ObjectMapper —— Jackson 的 JSON ↔ Java 对象互转工具（构造 Qdrant request payload）
import com.fasterxml.jackson.databind.ObjectMapper;
// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Value —— Spring 注解，从 application.yml 注入字段
import org.springframework.beans.factory.annotation.Value;
// Component —— 标记本类是 @Component
import org.springframework.stereotype.Component;
// WebClient —— Spring WebFlux 的 HTTP 客户端（Qdrant HTTP REST 通信）
import org.springframework.web.reactive.function.client.WebClient;
// Mono —— Reactor 的"0..1 个元素流"（普通请求响应）
import reactor.core.publisher.Mono;

// PostConstruct —— 标记初始化方法（启动时检查 Qdrant collection 是否存在）
import jakarta.annotation.PostConstruct;
// LinkedHashMap —— 保留插入顺序的 HashMap
import java.util.LinkedHashMap;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;

/**
 * Qdrant 向量库客户端（HTTP REST）。
 *
 * EasyGraph demo 当前不直接用；保留给"将文件 chunk 写到向量库"等未来场景。
 */
@Component
public class QdrantVectorClient {

    private static final Logger log = LoggerFactory.getLogger(QdrantVectorClient.class);

    // ====== 配置（@Value 注入）======
    @Value("${lightrag.qdrant.url:http://127.0.0.1:6335}")
    private String qdrantUrl;
    @Value("${lightrag.qdrant.collection:lightrag_v4}")
    private String collection;
    @Value("${lightrag.llm.embedding-dim:1024}")
    private int dim;        // 向量维度（bge-m3 = 1024）

    private WebClient http;          // WebClient 实例
    private final ObjectMapper mapper = new ObjectMapper();   // Jackson（这里没用到，但保留）

    /**
     * Spring 启动完调：建 WebClient + 确认 collection 存在。
     */
    @PostConstruct
    public void init() {
        // builder().baseUrl(qdrantUrl) 配全局 baseUrl
        this.http = WebClient.builder().baseUrl(qdrantUrl).build();
        // 启动时自动 ensure collection
        ensureCollection();
        log.info("[QdrantVectorClient] initialized baseUrl={} collection={} dim={}",
                qdrantUrl, collection, dim);
    }

    /**
     * 启动时：检查 collection 是否存在；不存在就建。
     * Qdrant 的 distance=Cosine（余弦相似度）—— 最适合 bge-m3 这种语义向量。
     */
    public void ensureCollection() {
        try {
            // GET /collections/{c}/exists 返 { "exists": true/false }
            Map exists = http.get()
                    .uri("/collections/{c}/exists", collection)
                    .retrieve()
                    .bodyToMono(Map.class)
                    // 任何错误（比如 collection 不存在）→ 当成"不存在"
                    .onErrorResume(e -> Mono.just(Map.of("exists", "error")))
                    .block();
            // exists 字段：true = 已存在
            Object status = exists == null ? null : exists.get("exists");
            if (status != null && status.equals(true)) {
                // 已存在：打 debug 日志，不重建
                log.debug("[QdrantVectorClient] collection {} already exists", collection);
                return;
            }
            // 不存在：PUT /collections/{c} 建一个
            // body = { vectors: { size: 1024, distance: "Cosine" } }
            Map<String, Object> body = Map.of(
                    "vectors", Map.of(
                            "size", dim,
                            "distance", "Cosine"));
            http.put()
                    .uri("/collections/{c}", collection)
                    .bodyValue(body)              // 自动 JSON 序列化
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
            log.info("[QdrantVectorClient] created collection={} dim={}", collection, dim);
        } catch (Exception e) {
            // 任何异常（404 / 409 / 网络） → 打 warn，不阻断启动
            log.warn("[QdrantVectorClient] ensureCollection 失败: {}", e.getMessage());
        }
    }

    /**
     * 连通性测试。/ 返 {"title":"qdrant","version":"x.y.z",...}。
     */
    public boolean ping() {
        try {
            Map root = http.get().uri("/").retrieve().bodyToMono(Map.class).block();
            // 看有没有 version 字段
            return root != null && root.containsKey("version");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * upsert 多个 point（id, vector, payload）。失败返 false。
     * points: List of Map{id, vector, payload}
     */
    public boolean upsertPoints(List<Map<String, Object>> points) {
        // 边界
        if (points == null || points.isEmpty()) return false;
        try {
            // body = { points: [...] }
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
     *
     * 请求 body = { vector: List<Float>, limit: int, with_payload: true }
     * 响应 result 数组：[{id, score, payload}]
     */
    public List<Map<String, Object>> search(List<Float> queryVector, int topK) {
        try {
            // body 构造
            Map<String, Object> body = Map.of(
                    "vector", queryVector,
                    "limit", topK,
                    "with_payload", true);
            // 调 /points/search
            Map resp = http.post()
                    .uri("/collections/{c}/points/search", collection)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
            // 提取 result 字段
            if (resp == null) return List.of();
            Object result = resp.get("result");
            // result 是 List<...> 的话强转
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
