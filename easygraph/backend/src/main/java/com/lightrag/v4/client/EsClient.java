package com.lightrag.v4.client;

/*
 * ============================================================================
 * EsClient —— EasyGraph 与 Elasticsearch（easygraph-elasticsearch）的胶水
 * ============================================================================
 *
 * 一句话：EasyGraph demo 里 ES 容器还没启，所以本类暂以"读 application.yml 配置"为骨架。
 *           真启了 easygraph-elasticsearch 后，把 WebClient 改一下就立刻能用。
 *
 * 谁调它？
 *   - OrchestratorController.esSearch()  →  searchKeyword()
 *
 * 它依赖谁？
 *   - Spring WebClient
 *
 * 关键概念（给初学者看）
 *
 * (1) Elasticsearch 是可选中间件
 *     LightRAG 自己不用 ES。EasyGraph demo 演示"用 ES 做关键词检索"作为一种
 *     "纯 BM25 风格的快速匹配"——和 LightRAG 的图谱检索互为补充。
 *     EasyGraph 默认不启动 ES 容器，要 demo 启起来要 docker compose up easygraph-elasticsearch。
 *
 * (2) Elasticsearch REST
 *     - GET /                          = root（返 cluster 信息）
 *     - PUT /{index}                   = 建索引
 *     - POST /{index}/_doc             = 写一条
 *     - POST /{index}/_search          = 搜（带 query: multi_match）
 *
 * (3) multi_match
 *     跨多个字段的多关键字匹配。常见用法：
 *       { query: { multi_match: { query: "...", fields: ["title^2","content"] } } }
 *     ^2 表示这个字段权重 × 2。
 *
 * ============================================================================
 */

// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Value —— Spring 注解，从 application.yml 注入字段
import org.springframework.beans.factory.annotation.Value;
// Component —— 标记本类是 @Component
import org.springframework.stereotype.Component;
// WebClient —— Spring WebFlux 的 HTTP 客户端（ES HTTP REST）
import org.springframework.web.reactive.function.client.WebClient;
// Mono —— Reactor 的"0..1 个元素流"（普通请求响应）
import reactor.core.publisher.Mono;

// PostConstruct —— 标记初始化方法（启动时检查 ES 是否可用）
import jakarta.annotation.PostConstruct;
// LinkedHashMap —— 保留插入顺序的 HashMap
import java.util.LinkedHashMap;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;

/**
 * Elasticsearch 客户端（HTTP REST）。
 *
 * EasyGraph demo 当前 ES 容器没启；保留给"将文件 chunk 写 ES + 关键词 demo"。
 */
@Component
public class EsClient {

    private static final Logger log = LoggerFactory.getLogger(EsClient.class);

    // ====== 配置 ======
    @Value("${lightrag.elasticsearch.url:http://127.0.0.1:19200}")
    private String esUrl;
    @Value("${lightrag.elasticsearch.index:lightrag_v4}")
    private String index;

    private WebClient http;        // WebClient 实例

    /**
     * Spring 启动完调：建 WebClient。
     */
    @PostConstruct
    public void init() {
        // builder().baseUrl(esUrl) = 全局 baseUrl
        this.http = WebClient.builder().baseUrl(esUrl).build();
        log.info("[EsClient] initialized url={} defaultIndex={}", esUrl, index);
    }

    /**
     * 连通性测试。GET / 返 cluster_name + tag + version。
     */
    public boolean ping() {
        try {
            // retrieve().bodyToMono(Map.class).block()
            Map root = http.get().uri("/").retrieve().bodyToMono(Map.class).block();
            // 校验有 cluster_name 字段就算通
            return root != null && (root.containsKey("cluster_name") || root.containsKey("name"));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 建索引（IF NOT EXISTS 语义）。
     * EasyGraph demo 暂不需要（让 ES 自动建索引更省事），留作将来用。
     */
    public boolean ensureIndex(String idx) {
        // 用 PUT /{idx}
        return put("/" + idx, Map.of("settings", Map.of("number_of_shards", 1)));
    }

    /**
     * 通用 PUT helper。
     */
    private boolean put(String path, Object body) {
        try {
            http.put().uri(path)
                    .bodyValue(body)            // 自动 JSON 序列化
                    .retrieve()
                    .bodyToMono(Map.class)
                    // 200/201 算成功；onErrorResume 吞异常
                    .onErrorResume(e -> Mono.empty())
                    .block();
            return true;
        } catch (Exception e) {
            log.debug("[EsClient] PUT {} 失败: {}", path, e.getMessage());
            return false;
        }
    }

    /**
     * 关键词检索（multi_match）。
     *
     * body = { query: { multi_match: { query, fields: [...] } }, size: limit }
     *
     * @param idx       索引名
     * @param keyword   关键字
     * @param limit     最多几条
     * @return hits.hits（每个 { _id, _source }）；ES 没起 → 返空 + warn
     */
    public List<Map<String, Object>> searchKeyword(String idx, String keyword, int limit) {
        // 边界
        if (idx == null || idx.isBlank()) idx = this.index;
        if (keyword == null || keyword.isBlank()) return List.of();

        // 构造 multi_match query
        // fields: title^2（标题权重 ×2）、content（内容权重 1）
        Map<String, Object> query = Map.of(
                "multi_match", Map.of(
                        "query", keyword,
                        "fields", List.of("title^2", "content"),
                        "operator", "or"));      // 任一词匹配即可
        Map<String, Object> body = Map.of(
                "query", query,
                "size", limit);

        try {
            // POST /{idx}/_search
            Map resp = http.post()
                    .uri("/" + idx + "/_search")
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
            // 提取 hits.hits
            if (resp == null) return List.of();
            Object hits = resp.get("hits");
            // hits 是 Map → 拿它里面的 hits 子数组
            if (hits instanceof Map<?,?> hm) {
                Object inner = hm.get("hits");
                if (inner instanceof List<?> l) {
                    return (List<Map<String, Object>>) l;
                }
            }
            return List.of();
        } catch (Exception e) {
            // ES 没起 → warn 一次；返空列表
            log.warn("[EsClient] searchKeyword 失败: {}", e.getMessage());
            return List.of();
        }
    }
}
