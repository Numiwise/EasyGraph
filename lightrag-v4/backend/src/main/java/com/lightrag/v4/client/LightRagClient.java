package com.lightrag.v4.client;

/*
 * ============================================================================
 * LightRagClient —— V4 与每个 LightRAG 容器对话的 HTTP 胶水
 * ============================================================================
 *
 * 业务背景：
 *   - 每个 sub_topic 对应一个独立的 LightRAG 容器（端口由 DockerOrchestrator 分配）
 *   - 容器内 LightRAG 用 FastAPI 暴露 /query/stream /query/data /documents/text
 *     /documents/upload /documents /track_status/{id} 等端点
 *   - 后端通过 WebClient（Spring WebFlux 的非阻塞 HTTP 客户端）转发
 *
 * 与 Neo4jClient 区别：
 *   Neo4jClient  → 直连图谱（Bolt）
 *   LightRagClient → 走 HTTP，每次调一个独立容器（端口不固定）
 *
 * ----------------------------------------------------------------------------
 * 几个关键概念
 * ----------------------------------------------------------------------------
 *
 * (1) WebClient
 *     Spring 自带的非阻塞 HTTP 客户端（来自 spring-boot-starter-webflux）。
 *     和传统的 RestTemplate 区别：WebClient 异步，RestTemplate 同步阻塞。
 *     这里 queryStream() 返 Mono<String> 或 Flux<String>，需要时才 .block()。
 *
 * (2) baseUrl
 *     每个 LightRAG 容器不同 baseUrl，通过 DockerOrchestrator.portFor(subTopicId) 拿端口拼出来。
 *     V4 调本 client 的方法必须拿到 sub_topic 对应的 port 才能 new WebClient。
 *
 * (3) uploadFile
 *     multipart/form-data 上传文件。用 Spring 自带 MultipartBodyBuilder 拼字节。
 *     BodyInserters.fromMultipartData(...) 把 Map<String, HttpEntity> 转成 multipart。
 *
 * ============================================================================
 */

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

/**
 * LightRAG HTTP 胶水。
 *
 * V4 通过本类与每个 (sub_topic → LightRAG 容器) 通信：
 *   - question → /query/stream     （NDJSON 流式返回）
 *   - 检索    → /query/data       （同步 JSON，含 entities / relationships / chunks / references）
 *   - 上传    → /documents/upload  （multipart）
 *   - 文件列表 → /documents        （GET workspace）
 *   - 进度查询 → /track_status/{id}
 */
@Component
public class LightRagClient {

    private static final Logger log = LoggerFactory.getLogger(LightRagClient.class);

    private final WebClient webClient;
    private final String baseUrl;

    public LightRagClient(@Value("${lightrag.python-base-url:http://127.0.0.1:9721}") String baseUrl) {
        this.baseUrl = baseUrl;
        // 每个 LightRagClient 实例绑定一个 baseUrl（一个容器）。
        // 真要在多容器间切换，应当 dynamic new WebClient(baseUrl)；现在用单实例即可
        // 因为调用方会传不同的 workspace，这里主要承担"默认占位 + health check"。
        this.webClient = WebClient.builder().baseUrl(baseUrl).build();
        log.info("[LightRagClient] initialized, baseUrl={}", baseUrl);
    }

    /** 显示当前 baseUrl（debug / 状态面板用）。 */
    public String baseUrl() { return baseUrl; }

    // =================== 健康 ===================

    /**
     * 探活：GET /health。
     * 返 Mono 是异步容器；这里 .block() 是 demo 用，生产可异步链。
     */
    public Mono<Map> health() {
        return webClient.get().uri("/health")
                .retrieve()
                .bodyToMono(Map.class);
    }

    // =================== 查询 ===================

    /**
     * 单轮 LLM（不走 RAG）。
     * 容器内有 /query/text 端点：直接把 system + user 当消息喂回去。
     */
    public Mono<Map> queryText(String workspace, String query, String systemPrompt) {
        return webClient.post().uri(uriBuilder -> uriBuilder.path("/query/text")
                        .queryParam("query", query)
                        .build())
                .header("X-Workspace", workspace)
                .bodyValue(Map.of(
                        "system_prompt", systemPrompt == null ? "" : systemPrompt
                ))
                .retrieve()
                .bodyToMono(Map.class);
    }

    /**
     * RAG 检索 + LLM 同步回答，返回完整 JSON。
     * 注意：V4 ChatController 实际是直接调 queryStream 拼起来，因为
     * /query/data 的 "data" 在 LightRAG 1.x 里只返 entities/relations/chunks，
     * 不带最终回答。
     */
    public Mono<Map> queryData(String workspace, String query) {
        return webClient.post().uri(uriBuilder -> uriBuilder.path("/query/data")
                        .queryParam("query", query)
                        .build())
                .header("X-Workspace", workspace)
                .retrieve()
                .bodyToMono(Map.class);
    }

    /**
     * RAG 流式回答（NDJSON）。
     * 返 Flux<String>：每一段就是一行 NDJSON（LightRAG 自带格式，不是 SSE）。
     * Spring 的 WebClient.bodyToFlux(String.class) 按 chunked transfer-encoding 流式返回。
     */
    public Flux<String> queryStream(String workspace, String query) {
        return webClient.post().uri(uriBuilder -> uriBuilder.path("/query/stream")
                        .queryParam("query", query)
                        .build())
                .header("X-Workspace", workspace)
                .accept(MediaType.APPLICATION_NDJSON)
                .retrieve()
                .bodyToFlux(String.class);
    }

    // =================== 上传文档 ===================

    /**
     * 纯文本上传（POST /documents/text）。V4 主走 uploadFile（multipart），
     * 这个端点用于"粘贴板录入"场景。失败返 false。
     */
    public Mono<Map> uploadText(String workspace, String fileSource, String text) {
        return webClient.post()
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
     * multipart/form-data 上传文件本体（POST /documents/upload）。
     *
     * 实现要点：
     *   - MultipartBodyBuilder 拼 [form field "file" + 文件内容]
     *   - 匿名 ByteArrayResource 覆写 getFilename() 返回原始名
     *   - BodyInserters.fromMultipartData(...) 转成 multipart body
     */
    public Mono<Map> uploadFile(String workspace, String filename, byte[] content) {
        MultipartBodyBuilder mb = new MultipartBodyBuilder();
        mb.part("file", new ByteArrayResource(content) {
            @Override public String getFilename() { return filename; }
        });
        return webClient.post()
                .uri(uriBuilder -> uriBuilder.path("/documents/upload").build())
                .header("X-Workspace", workspace)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(mb.build()))
                .retrieve()
                .bodyToMono(Map.class);
    }

    /** GET /documents —— workspace 文件清单。 */
    public Mono<Map> listDocuments(String workspace) {
        return webClient.get().uri(uriBuilder -> uriBuilder.path("/documents").build())
                .header("X-Workspace", workspace)
                .retrieve()
                .bodyToMono(Map.class);
    }

    /** GET /track_status/{id} —— 抽取管道进度。 */
    public Mono<Map> pipelineStatus(String workspace, String trackId) {
        return webClient.get().uri(uriBuilder -> uriBuilder.path("/track_status/{id}").build(trackId))
                .header("X-Workspace", workspace)
                .retrieve()
                .bodyToMono(Map.class);
    }
}
