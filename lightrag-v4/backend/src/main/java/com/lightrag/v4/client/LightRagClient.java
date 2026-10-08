package com.lightrag.v4.client;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * LightRAG Python FastAPI HTTP 胶水层（v4 调 v3 lightrag-server 用）。
 *
 * 现在 v1：先把 demo 接上 v3 在跑的 lightrag-server（端口 9621），
 *       后续按 sub_topic_id 起独立 LightRAG 容器。
 */
@Component
public class LightRagClient {

    private final WebClient webClient = WebClient.builder()
            .baseUrl("http://127.0.0.1:9621")
            .build();

    public Mono<Map> health() {
        return webClient.get().uri("/health")
                .retrieve()
                .bodyToMono(Map.class);
    }

    /** 列出已注册的 workspaces（轻量探测）。 */
    public Mono<Map> queryData(String workspace, String query) {
        return webClient.post()
                .uri(uriBuilder -> uriBuilder.path("/query/data")
                        .queryParam("query", query)
                        .build())
                .header("X-Workspace", workspace)
                .retrieve()
                .bodyToMono(Map.class);
    }
}