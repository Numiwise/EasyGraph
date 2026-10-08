package com.lightrag.v4.controller;

/*
 * ============================================================================
 * ChatController —— "/api/chat" 和 "/api/chat/stream"
 * ============================================================================
 *
 * 这是 V4 对话的核心入口。
 *
 * 业务背景：
 *   - 前端用户在 TopicView 的"聊天"tab 提问
 *   - 请求进来后，ChatController 决定走哪条路：
 *       a) 同步：直接返回完整 JSON
 *       b) 流式：返回 SSE（Server-Sent Events）格式，每收到一段就 flush
 *   - 同步用于"一次性看结果"，流式用于"打字机效果"（用户体验更好）
 *
 * ----------------------------------------------------------------------------
 * 几个关键概念（给初学者）
 * ----------------------------------------------------------------------------
 *
 * (1) SSE（Server-Sent Events）
 *     HTTP 的一种用法：服务端持续推送"event: data"行，每行结尾用 \n\n 分块。
 *     浏览器端 EventSource API 自动把每段累积成一个 message。
 *     比 WebSocket 简单（单向、单 HTTP 连接、自动重连）。
 *     V4 的 produces = MediaType.TEXT_EVENT_STREAM_VALUE 触发 spring 自动按
 *     text/event-stream 返回。
 *
 * (2) Flux<...>
 *     Project Reactor 的"反应式流"，表示 0..N 个异步元素。
 *     server 端用 Flux.create 慢慢 emit，spring 把它写回 SSE 帧。
 *     前端 async iter 读 chunks 即可做打字机效果。
 *
 * (3) MediaType.TEXT_EVENT_STREAM_VALUE
 *     Spring 的常量 = "text/event-stream"（HTTP 头 Content-Type 的值）。
 *
 * (4) ChatController.resolveTarget(topicId, subTopicId)
 *     工具方法：根据 topicId 找到该 topic 的 sub_topics（= 容器），
 *     选第一个作为兜底（前端不传 subTopicId 时）。
 *
 * (5) LightRagClient.queryData(...) / queryStream(...)
 *     把请求内部转发到对应 LightRAG 容器的 HTTP API（9721-...）。
 *     容器端口由 DockerOrchestrator 维护（key=subTopicId → port）。
 *
 * (6) LightRagClient.queryData 返回结构示例：
 *     {
 *       "entities":       [...],
 *       "relationships":  [...],
 *       "chunks":         [...],
 *       "references":     [...],
 *       "metadata":       {...}
 *     }
 *
 * (7) LightRAG /query/stream 是 NDJSON（每行一帧 {"response": "..."}）。
 *     本控制器把它包成 SSE 帧向外吐，前端仍能拿到 NDJSON 风格字段。
 *
 * ============================================================================
 */

import com.lightrag.v4.client.LightRagClient;
import com.lightrag.v4.client.LlmClient;
import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.repository.mapper.SubTopicMapper;
import com.lightrag.v4.repository.mapper.TopicMapper;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 同步 + 流式 chat 端点。
 *
 * 推荐：前端用 /api/chat/stream；同步版本保留下来用于脚本/简单调用。
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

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

    /**
     * POST /api/chat?topicId=...&subTopicId=...
     * 非流式聊天。一次性返回完整 JSON。
     *
     * mode 字段决定走哪条路径：
     *   "llm"   → 直接调 LLM（不查知识库）
     *   "rag"   → 调 LightRAG 容器 /query/data 拿检索结果，再喂给 LLM
     *
     * 业务：教师或学生提问"日啖荔枝三百颗的典故"，返回完整答案。
     */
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

    /**
     * POST /api/chat/stream?topicId=...&subTopicId=...
     * 流式 SSE。前端用 fetch + ReadableStream 逐 chunk 拼出打字机效果。
     *
     * produces = MediaType.TEXT_EVENT_STREAM_VALUE 是关键 —— 它告诉 Spring：
     *   - 把返回类型当 SSE 处理
     *   - Content-Type: text/event-stream
     *   - 允许 chunked transfer-encoding
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<Map<String, Object>> chatStream(
            @RequestParam(required = false) String topicId,
            @RequestParam(required = false) String subTopicId,
            @RequestBody Map<String, Object> body) {
        String query = (String) body.getOrDefault("query", "");
        String mode = (String) body.getOrDefault("mode", "rag");
        String system = (String) body.getOrDefault("system", "");

        ResolvedTarget rt = resolveTarget(topicId, subTopicId);
        if (rt == null) {
            return Flux.just(errorFrame("topic 或 subTopic 不存在"));
        }

        // 纯 LLM 模式：自己用 Flux 模拟"打字机"，每 chunkSize 字推送一次
        if ("llm".equalsIgnoreCase(mode)) {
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

        // rag / hybrid：把 LightRAG /query/stream 的 NDJSON 透传到 SSE
        Mono<String> streamMono = lightRagClient.queryStream(rt.label, query).collectList().map(list -> String.join("\n", list));
        String joined = streamMono.block();   // 简化：先 join 到内存再 emit（够 demo 用）
        return Flux.just(
                Map.of("type", "delta", "delta", joined, "workspace", rt.label),
                Map.of("type", "stream_end", "workspace", rt.label));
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
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }

    /**
     * 根据 topicId / subTopicId 找出本次请求对应的 LightRAG 工作区。
     * 找不到 topicId → 返 null，Controller 走 404 + 错误。
     */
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

    /** 三个字段：topicId, subTopicId, LightRAG label。 */
    private record ResolvedTarget(String topicId, String subTopicId, String label) {}
}
