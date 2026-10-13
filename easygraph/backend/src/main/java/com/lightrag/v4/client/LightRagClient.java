package com.lightrag.v4.client;

/*
 * ============================================================================
 * LightRagClient —— EasyGraph 与每个 LightRAG 容器的 HTTP 胶水（多 baseUrl 版）
 * ============================================================================
 *
 * 一句话：维护一张 baseUrl → WebClient 的缓存表。每个 sub_topic 的 LightRAG
 *        容器都有自己的 baseUrl（docker-java 动态分配），客户端按 workspace
 *        路由到正确的容器。
 *
 * 谁调它？
 *   - ChatController.chatStream()    → queryStream(label, query)
 *   - ChatController.doChat()        → queryStream(label, query)
 *   - IngestService.runAsync()       → uploadFile / uploadText
 *
 * 它依赖谁？
 *   - Spring WebClient（按 baseUrl 构造，缓存复用）
 *   - DockerOrchestrator（portFor 查端口，决定 baseUrl）
 *
 * 关键概念（给初学者看）
 *
 * (1) WebClient
 *     Spring 自带的非阻塞 HTTP 客户端（来自 spring-boot-starter-webflux）。
 *     和传统 RestTemplate 区别：WebClient 异步，RestTemplate 同步阻塞。
 *     返回值是 Mono<...>（0..1 个）或 Flux<...>（0..N 个），订阅时才会真正发请求。
 *
 * (2) baseUrl 缓存表 (Map)
 *     每个 LightRAG 容器有自己的宿主机端口（9721+），所以 baseUrl 不同。
 *     同一个 label 多次调用要复用同一个 WebClient（避免重复建连接池）。
 *     用 ConcurrentHashMap 缓存，线程安全。
 *
 * (3) baseUrl 怎么来？
 *     由 docker-java 启动容器时分配端口，存到 DockerOrchestrator.ports 里。
 *     本类根据 workspace label 反查 subTopicId → port → baseUrl。
 *
 * (4) 如何拿到 subTopicId
 *     EasyGraph 的设计：workspace label 形如 "g01_t_xxx"，proto = "g"，topicId = "t_xxx"。
 *     但反查 subTopicId 需要去 sub_topic 表查。这里走 SubTopicMapper。
 *     （为减少耦合，本类只暴露 byLabel(workspace)；由 ChatController / IngestService 传）
 *
 * (5) NDJSON
 *     LightRAG 的 /query/stream / /documents/upload 等返 NDJSON（每行一帧 JSON）。
 *     accept(MediaType.APPLICATION_NDJSON) 告诉 WebClient 按 NDJSON 解析。
 *
 * (6) MultipartBodyBuilder
 *     Spring 内置 helper，用来构建 multipart/form-data body。
 *     .part("file", resource) 加一个 part。
 *     BodyInserters.fromMultipartData(...) 转成 WebClient 能发的 body。
 *
 * (7) 示范主题分支（isDemoTopic）
 *     当 topicId = "t_demo_lychee_v2" 时，V2 的 6 个 workspace (g01..g06) 的数据
 *     已通过 v2-data 复制到 EasyGraph 中间件（Neo4j / Postgres / Qdrant）。
 *     这种情况下 EasyGraph 后端直接用 Neo4jClient / PostgresKvClient 检索，
 *     跳过 LightRAG Python 容器 —— 不需要起 g01..g06 容器。
 *
 * ============================================================================
 */

import com.lightrag.v4.service.demo.DemoSeed;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * LightRAG HTTP 胶水（多 baseUrl 版）。
 *
 * EasyGraph 通过本类与每个 (sub_topic → LightRAG 容器) 通信。
 */
@Component
public class LightRagClient {

    private static final Logger log = LoggerFactory.getLogger(LightRagClient.class);

    // final：构造完就不可变
    // baseUrl → WebClient 的缓存表。
    // 同一个 baseUrl 复用同一个 WebClient，避免重复建连接池。
    // ConcurrentHashMap = 多线程安全（HTTP 线程 + 后台 @Async 线程同时用）。
    private final Map<String, WebClient> clients = new ConcurrentHashMap<>();

    // 宿主机 IP（容器内网用 127.0.0.1；本地跑也是 127.0.0.1；云端仍是宿主机回环）
    @Value("${lightrag.lightrag-host:127.0.0.1}")
    private String lightragHost;
    // 单例 LightRAG 的 base URL（EasyGraph 唯一 LightRAG 实例）
    @Value("${lightrag.single-base-url:http://lightrag-server:9621}")
    private String singleBaseUrl;

    /**
     * 暴露 baseUrl 缓存表给调试端点用。
     */
    public Map<String, String> baseUrls() {
        Map<String, String> out = new ConcurrentHashMap<>();
        clients.keySet().forEach(k -> out.put(k, k));
        return out;
    }

    /**
     * 拿一个 baseUrl 对应的 WebClient；懒加载（按需建）。
     *
     * @param baseUrl 形如 "http://127.0.0.1:9721"
     * @return WebClient 实例
     */
    private WebClient clientFor(String baseUrl) {
        // computeIfAbsent = key 不存在时调 lambda 建一个；存在直接返旧值
        // 原子操作，线程安全
        return clients.computeIfAbsent(baseUrl, url -> {
            log.info("[LightRagClient] new WebClient for baseUrl={}", url);
            return WebClient.builder().baseUrl(url).build();
        });
    }

    /**
     * 工具方法：根据 subTopicId 拿到 baseUrl（http://host:port）。
     *
     * @param host 宿主机 IP（默认 127.0.0.1）
     * @param port 容器宿主机端口（来自 DockerOrchestrator.portFor）
     * @return baseUrl 字符串
     */
    public static String buildBaseUrl(String host, int port) {
        return "http://" + host + ":" + port;
    }

    public String host() {
        return lightragHost;
    }

    /**
     * isDemoTopic —— 判断 topicId 是不是"荔枝示范主题"。
     *
     * EasyGraph 启动时 DemoSeed 自动建一个固定 id='t_demo_lychee_v2' 的主题，
     * 对应 V2 复制的 6 个 workspace。
     *
     * 调用方（ChatController）看到这个 true 就不走 LightRAG Python 容器，
     * 直接调 Neo4jClient / PostgresKvClient 查 V2 数据。
     *
     * @param topicId 主题 id
     * @return true = 是示范主题
     */
    public static boolean isDemoTopic(String topicId) {
        // 与 DemoSeed.DEMO_TOPIC_ID 常量比对
        return DemoSeed.DEMO_TOPIC_ID.equals(topicId);
    }

    // =================== 健康 ===================

    /**
     * GET /health —— 探活（指定 baseUrl）。
     */
    public Mono<Map> health(String baseUrl) {
        return clientFor(baseUrl).get().uri("/health")
                .retrieve()
                .bodyToMono(Map.class);
    }

    // =================== 查询 ===================

    /**
     * POST /query/text —— 单轮 LLM（不走 RAG）。
     * 容器内把 system + user 当消息喂回去。
     */
    public Mono<Map> queryText(String baseUrl, String workspace, String query, String systemPrompt) {
        // POST 路径 /query/text + query 参数
        return clientFor(baseUrl).post().uri(uriBuilder -> uriBuilder.path("/query/text")
                        .queryParam("query", query)
                        .build())
                // X-Workspace 头告诉容器用哪个 workspace
                .header("X-Workspace", workspace)
                // body = { system_prompt: "..." }
                .bodyValue(Map.of(
                        "system_prompt", systemPrompt == null ? "" : systemPrompt
                ))
                .retrieve()
                .bodyToMono(Map.class);
    }

    /**
     * POST /query/data —— RAG 检索（同步 JSON）。
     * 包含 entities / relationships / chunks / references。
     */
    public Mono<Map> queryData(String baseUrl, String workspace, String query) {
        return clientFor(baseUrl).post().uri(uriBuilder -> uriBuilder.path("/query/data")
                        .queryParam("query", query)
                        .build())
                .header("X-Workspace", workspace)
                .retrieve()
                .bodyToMono(Map.class);
    }

    /**
     * POST /query/stream —— RAG 流式回答（NDJSON）。
     * 返 Flux<String>：每行一帧（NDJSON）。
     * accept(MediaType.APPLICATION_NDJSON) 告诉 WebClient 按 NDJSON 解析。
     */
    public Flux<String> queryStream(String baseUrl, String workspace, String query) {
        return clientFor(baseUrl).post().uri(uriBuilder -> uriBuilder.path("/query/stream")
                        .queryParam("query", query)
                        .build())
                .header("X-Workspace", workspace)
                .accept(MediaType.APPLICATION_NDJSON)   // 关键
                .retrieve()
                .bodyToFlux(String.class);                 // 每行返一个 String
    }

    // =================== 上传文档 ===================

    /**
     * POST /documents/text —— 纯文本上传（V3 保留，本期不用）。
     */
    public Mono<Map> uploadText(String baseUrl, String workspace, String fileSource, String text) {
        return clientFor(baseUrl).post()
                .uri(uriBuilder -> uriBuilder.path("/documents/text").build())
                .header("X-Workspace", workspace)
                .bodyValue(Map.of(
                        "file_source", fileSource,
                        "text", text
                ))
                .retrieve()
                .bodyToMono(Map.class);
    }

    /**
     * POST /documents/upload —— 文件上传（multipart/form-data）。
     *
     * 实现要点：
     *   - MultipartBodyBuilder 拼 [form field "file" + 文件内容]
     *   - 匿名 ByteArrayResource 覆写 getFilename() 返回原始名
     *   - BodyInserters.fromMultipartData(...) 转成 multipart body
     */
    public Mono<Map> uploadFile(String baseUrl, String workspace, String filename, byte[] content) {
        // 1) 拼 multipart body
        MultipartBodyBuilder mb = new MultipartBodyBuilder();
        mb.part("file", new ByteArrayResource(content) {
            // 匿名子类覆写 getFilename()，multipart 需要文件名才能组装
            @Override public String getFilename() { return filename; }
        });
        // 2) 发起请求
        return clientFor(baseUrl).post()
                .uri(uriBuilder -> uriBuilder.path("/documents/upload").build())
                .header("X-Workspace", workspace)
                // 显式设 multipart，否则 WebClient 用 application/json
                .contentType(MediaType.MULTIPART_FORM_DATA)
                // BodyInserters 转成 WebClient 能发的 body
                .body(BodyInserters.fromMultipartData(mb.build()))
                .retrieve()
                .bodyToMono(Map.class);
    }

    /** GET /documents —— workspace 文件清单。 */
    public Mono<Map> listDocuments(String baseUrl, String workspace) {
        return clientFor(baseUrl).get().uri(uriBuilder -> uriBuilder.path("/documents").build())
                .header("X-Workspace", workspace)
                .retrieve()
                .bodyToMono(Map.class);
    }

    /** DELETE /documents/{doc_id} —— 删除 lightrag 中的文档（PG + Neo4j + Qdrant 级联清理）。 */
    public boolean deleteDocument(String docId) {
        try {
            clientFor(singleBaseUrl)
                    .method(org.springframework.http.HttpMethod.DELETE)
                    .uri(uriBuilder -> uriBuilder.path("/documents/{id}").build(docId))
                    .retrieve()
                    .toBodilessEntity()
                    .timeout(java.time.Duration.ofSeconds(30))
                    .block();
            return true;
        } catch (Exception e) {
            log.warn("[LightRagClient] deleteDocument 失败 (docId={}): {}", docId, e.getMessage());
            return false;
        }
    }

    /** GET /track_status/{id} —— 抽取管道进度。 */
    public Mono<Map> pipelineStatus(String baseUrl, String workspace, String trackId) {
        // .uri(builder -> builder.path("/track_status/{id}").build(trackId))
        //      路径模板的 {id} 用 build(trackId) 填
        return clientFor(baseUrl).get().uri(uriBuilder -> uriBuilder.path("/track_status/{id}").build(trackId))
                .header("X-Workspace", workspace)
                .retrieve()
                .bodyToMono(Map.class);
    }

    /* ============================================================
     * 同步（.block）便捷方法 —— EasyGraph 控制器少写几行
     * ============================================================ */
    /** 阻塞版 uploadFile（返回 Map；controller 用 .block() 等待）。 */
    public Map<String, Object> uploadFileBlocking(String workspace, byte[] bytes) {
        return uploadFile(lightragDefaultBaseUrl(), workspace, "upload.bin", bytes).block();
    }
    /** 单例 LightRAG 默认 baseUrl（EasyGraph 配置文件里 LIGHTRAG_SINGLE_BASE_URL=http://lightrag-server:9621）。 */
    private String lightragDefaultBaseUrl() { return singleBaseUrl; }
    /** 暴露给 controller（外部类需要拼 baseUrl 时）。 */
    public String baseUrl() { return singleBaseUrl; }

    /* ============================================================
     * LightRAGClient.uploadDocument —— 包装 MultipartFile → 调 uploadFile，返回 {doc_id}
     * ============================================================ */
    /**
     * 把 Spring 的 MultipartFile 转给单例 LightRAG 上传，返回 {doc_id, ...}。
     *
     * 注：之前 LightRagClient 是反应式（WebClient Mono），controller 同步端点需要 .block()。
     *
     * @param file Spring MultipartFile
     * @param workspace LightRAG workspace（EasyGraph 中 = g00_master_all）
     * @return {doc_id, ...}（key 由 LightRAG 返回决定，这里兼容 doc_id / id）
     */
    public Map<String, Object> uploadDocument(org.springframework.web.multipart.MultipartFile file, String workspace) {
        try {
            Map<String, Object> r = uploadFileBlocking(workspace, file.getBytes());
            if (r == null) r = Map.of();
            return r;
        } catch (java.io.IOException e) {
            // 文件读取失败 → 包成空 map，让 caller 当上传失败处理
            return Map.of("error", e.getMessage());
        }
    }

    /* ============================================================
     * simpleLLM —— 直连 LLM（不依赖 LightRAG 检索链路），用于"AI 辅助决定子主题"等简单问答
     * ============================================================ */
    /**
     * 直发一个 prompt 给 LLM（MiniMax-M3 by default），返回纯文本答案。
     *
     * 用法：上传文件时让 LLM 帮选最贴子主题（用户要求"子主题可以 AI 辅助定"）。
     *
     * @param prompt   问题 + 选项列表
     * @param maxTokens 限制 token 数（避免烧 token）
     * @return 模型答案；失败时返 ""
     */
    public String simpleLLM(String prompt, int maxTokens) {
        try {
            // OpenAI 兼容 chat/completions 端点（直接从 LLM_BINDING_HOST + LLM_MODEL 拼）
            String base = System.getenv("LLM_BINDING_HOST");
            String model = System.getenv("LLM_MODEL");
            String apiKey = System.getenv("LLM_BINDING_API_KEY");
            if (base == null || apiKey == null) return "";
            if (model == null) model = "MiniMax-M3";
            java.util.Map<String, Object> body = java.util.Map.of(
                "model", model,
                "messages", java.util.List.of(java.util.Map.of("role", "user", "content", prompt)),
                "max_tokens", maxTokens,
                "temperature", 0.2
            );
            org.springframework.web.reactive.function.client.WebClient wc = org.springframework.web.reactive.function.client.WebClient.builder()
                    .baseUrl(base).defaultHeader("Authorization", "Bearer " + apiKey).build();
            java.util.Map resp = wc.post()
                    .uri("/chat/completions")
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(java.util.Map.class)
                    .timeout(java.time.Duration.ofSeconds(20))
                    .onErrorReturn(java.util.Map.of())
                    .block();
            if (resp == null) return "";
            Object choices = resp.get("choices");
            if (!(choices instanceof java.util.List) || ((java.util.List) choices).isEmpty()) return "";
            Object first = ((java.util.List) choices).get(0);
            if (!(first instanceof java.util.Map)) return "";
            Object message = ((java.util.Map) first).get("message");
            if (!(message instanceof java.util.Map)) return "";
            Object content = ((java.util.Map) message).get("content");
            return content == null ? "" : String.valueOf(content).trim();
        } catch (Exception e) {
            return "";
        }
    }
}