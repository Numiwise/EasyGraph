package com.lightrag.v4.controller;

import com.lightrag.v4.client.LlmClient;
import com.lightrag.v4.client.LightRagClient;
import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.repository.mapper.SubTopicMapper;
import com.lightrag.v4.repository.mapper.TopicMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.io.BufferedReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 聊天端点（task G.sse）。
 *
 * 端点：
 *   POST /api/chat                  —— 非流式（拼装所有 NDJSON 后返回）
 *   POST /api/chat/stream (SSE)     —— 流式 SSE，每行 NDJSON 一帧
 *
 * 路径参数：
 *   topicId   —— 主题 id（用来决定默认 subTopic；若不传 subTopicId 就用第 0 个）
 *   subTopicId —— 可选；锁定的子主题
 *
 * 请求体：
 *   {"query":"...", "mode":"rag|llm|hybrid"}
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final LightRagClient lightRagClient;
    private final LlmClient llmClient;
    private final TopicMapper topicMapper;
    private final SubTopicMapper subTopicMapper;

    public ChatController(LightRagClient lightRagClient,
                          LlmClient llmClient,
                          TopicMapper topicMapper,
                          SubTopicMapper subTopicMapper) {
        this.lightRagClient = lightRagClient;
        this.llmClient = llmClient;
        this.topicMapper = topicMapper;
        this.subTopicMapper = subTopicMapper;
    }

    /** 非流式：把 LightRAG /query/stream 拆开再拼回。 */
    @PostMapping
    public Map<String, Object> chat(
            @RequestParam(required = false) String topicId,
            @RequestParam(required = false) String subTopicId,
            @RequestBody Map<String, Object> body) {
        String query = (String) body.getOrDefault("query", "");
        String mode = (String) body.getOrDefault("mode", "rag");
        String system = (String) body.getOrDefault("system", "");
        return doChat(topicId, subTopicId, query, mode, system, false);
    }

    /** 流式 SSE。 */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<Map<String, Object>> chatStream(
            @RequestParam(required = false) String topicId,
            @RequestParam(required = false) String subTopicId,
            @RequestBody Map<String, Object> body) {
        String query = (String) body.getOrDefault("query", "");
        String mode = (String) body.getOrDefault("mode", "rag");
        String system = (String) body.getOrDefault("system", "");

        // 1) 先算 ws + 拿到 query/stream Flux<String>
        ResolvedTarget rt = resolveTarget(topicId, subTopicId);
        if (rt == null) {
            return Flux.just(errorFrame("topic 或 subTopic 不存在"));
        }

        if ("llm".equalsIgnoreCase(mode)) {
            // 纯 LLM：切成"伪 chunk"
            return Flux.create(sink -> {
                try {
                    String full = llmClient.chat(system, query);
                    int chunkSize = 16;
                    for (int i = 0; i < full.length(); i += chunkSize) {
                        int end = Math.min(full.length(), i + chunkSize);
                        Map<String, Object> f = new LinkedHashMap<>();
                        f.put("type", "delta");
                        f.put("delta", full.substring(i, end));
                        sink.next(f);
                    }
                    Map<String, Object> end = new LinkedHashMap<>();
                    end.put("type", "done");
                    end.put("workspace", rt.label);
                    sink.next(end);
                    sink.complete();
                } catch (Exception ex) {
                    sink.next(errorFrame(ex.getMessage()));
                    sink.complete();
                }
            });
        }

        // rag / hybrid：转给 LightRAG /query/stream
        Flux<String> src = lightRagClient.queryStream(rt.label, query);
        return src
                .map(line -> {
                    Map<String, Object> f = new LinkedHashMap<>();
                    f.put("workspace", rt.label);
                    try {
                        // 解析 NDJSON 当作 JSON 透传
                        Object parsed = new com.fasterxml.jackson.databind.ObjectMapper()
                                .readValue(line, Object.class);
                        f.put("payload", parsed);
                    } catch (Exception e) {
                        f.put("raw", line);
                    }
                    return f;
                })
                .onErrorResume(err -> {
                    log.warn("[ChatController] LightRAG stream 失败: {}", err.getMessage());
                    // 退化到 LLM 给一段回答，避免用户看到空屏
                    String fallback = llmClient.chat(system,
                            "你是一个老练的主题助手，下面这段检索失败，请直接用你已有知识尽量回答：\n" + query);
                    return Flux.just(Map.of("type", "fallback", "workspace", rt.label, "answer", fallback));
                })
                .concatWith(Flux.just(Map.of("type", "stream_end", "workspace", rt.label)));
    }

    // ============== helper ==============

    private Map<String, Object> doChat(String topicId, String subTopicId, String query,
                                       String mode, String system, boolean stream) {
        ResolvedTarget rt = resolveTarget(topicId, subTopicId);
        Map<String, Object> resp = new LinkedHashMap<>();
        if (rt == null) {
            resp.put("ok", false);
            resp.put("error", "topic 或 subTopic 不存在");
            return resp;
        }
        resp.put("ok", true);
        resp.put("workspace", rt.label);
        resp.put("topicId", rt.topicId);
        resp.put("subTopicId", rt.subTopicId);
        resp.put("mode", mode);

        try {
            if ("llm".equalsIgnoreCase(mode)) {
                String ans = llmClient.chat(system, query);
                resp.put("answer", ans);
                resp.put("source", "pure-llm");
            } else {
                StringBuilder acc = new StringBuilder();
                lightRagClient.queryStream(rt.label, query)
                        .toStream()
                        .forEach(line -> acc.append(line).append('\n'));
                resp.put("answer", acc.toString().trim());
                resp.put("source", "lightrag-stream");
            }
        } catch (Exception e) {
            log.warn("[ChatController] doChat 异常: {}", e.getMessage());
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }

    private ResolvedTarget resolveTarget(String topicId, String subTopicId) {
        if (subTopicId != null && !subTopicId.isBlank()) {
            SubTopic s = subTopicMapper.selectById(subTopicId);
            if (s != null) return new ResolvedTarget(s.getTopicId(), s.getId(), s.getNeo4jLabel());
        }
        if (topicId != null && !topicId.isBlank()) {
            Topic t = topicMapper.selectById(topicId);
            if (t == null) return null;
            List<SubTopic> subs = subTopicMapper.selectByTopicId(topicId);
            if (subs == null || subs.isEmpty()) return null;
            SubTopic first = subs.get(0);
            return new ResolvedTarget(topicId, first.getId(), first.getNeo4jLabel());
        }
        return null;
    }

    private static Map<String, Object> errorFrame(String msg) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("type", "error");
        f.put("error", msg == null ? "unknown" : msg);
        return f;
    }

    private record ResolvedTarget(String topicId, String subTopicId, String label) {}
}
