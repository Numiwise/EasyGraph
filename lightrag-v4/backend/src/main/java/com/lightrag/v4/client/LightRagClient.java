package com.lightrag.v4.client;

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
 * LightRAG Python FastAPI 胶水层（v4 重构完成版）。
 *
 * - 暂时所有 sub_topic 共用 v3 在跑的 lightrag-server（端口由 application.yml 控制）。
 * - 后续 task F 接入 docker-java，每个 sub_topic 起独立 LightRAG 容器时，
 *   base-url 改按 sub_topic 动态算（port pool）。
 *
 * 支持端点：
 *   GET    /health
 *   POST   /query/text            —— 单轮 LLM 回答（无 RAG）
 *   POST   /query/data            —— RAG 检索 + 返回 chunks/entities/relations/data
 *   POST   /query/stream          —— NDJSON 流式回答（RAG）
 *   POST   /documents/text        —— 文本上传（按 file_source 区分）
 *   POST   /documents/upload      —— 文件上传（multipart/form-data）
 *   GET    /documents             —— workspace 文档列表
 *   GET    /track_status/{id}     —— 抽取管道进度
 */
@Component
public class LightRagClient {

    private static final Logger log = LoggerFactory.getLogger(LightRagClient.class);

    private final WebClient webClient;
    private final String baseUrl;

    public LightRagClient(@Value("${lightrag.python-base-url:http://127.0.0.1:9621}") String baseUrl) {
        this.baseUrl = baseUrl;
        this.webClient = WebClient.builder().baseUrl(baseUrl).build();
        log.info("[LightRagClient] initialized, baseUrl={}", baseUrl);
    }

    /** 显示 base url 给 controller 用。 */
    public String baseUrl() { return baseUrl; }

    // =================== 健康 ===================

    public Mono<Map> health() {
        return webClient.get().uri("/health")
                .retrieve()
                .bodyToMono(Map.class);
    }

    // =================== 查询 ===================

    /** 单轮 LLM（无 RAG）。 */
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

    /** RAG 检索 + chunks/entities/relations/data 完整返回。 */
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
     * 返回 NDJSON 行流：{"response":"<chunk>","references":...,"completed":false}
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

    /** 文本上传（POST /documents/text）。返回 {status, doc_id, ...}。 */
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

    /** 文件上传（multipart/form-data）。filename + content。返回 {status, doc_id}。 */
    public Mono<Map> uploadFile(String workspace, String filename, byte[] content) {
        MultipartBodyBuilder mb = new MultipartBodyBuilder();
        // multipart part: "file" with original filename
        mb.part("file", new ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return filename;
            }
        });
        return webClient.post()
                .uri(uriBuilder -> uriBuilder.path("/documents/upload").build())
                .header("X-Workspace", workspace)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(mb.build()))
                .retrieve()
                .bodyToMono(Map.class);
    }

    /** workspace 文档列表（GET /documents）。 */
    public Mono<Map> listDocuments(String workspace) {
        return webClient.get().uri(uriBuilder -> uriBuilder.path("/documents").build())
                .header("X-Workspace", workspace)
                .retrieve()
                .bodyToMono(Map.class);
    }

    /** 抽取管道进度轮询（GET /track_status/{track_id}）。 */
    public Mono<Map> pipelineStatus(String workspace, String trackId) {
        return webClient.get().uri(uriBuilder -> uriBuilder.path("/track_status/{id}").build(trackId))
                .header("X-Workspace", workspace)
                .retrieve()
                .bodyToMono(Map.class);
    }
}
