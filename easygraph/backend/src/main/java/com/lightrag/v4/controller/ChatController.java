package com.lightrag.v4.controller;

/*
 * ============================================================================
 * ChatController —— "/api/chat" 与 "/api/chat/stream"（EasyGraph 壳核心问答路由）
 * ============================================================================
 *
 * 一句话：把"用户提问"分成两条互斥通道，并把结果以统一格式回给前端。
 *
 * 两条通道（用户明确要求）：
 *   (A) 纯 LLM —— mode='llm'：不检索，直接问 LLM。这是"壳"自己提供、
 *                LightRAG 没有的能力（用于闲聊 / 让 LLM 帮忙决定主题结构等）。
 *   (B) 检索式 —— mode 属于 LightRAG 的模式集合（local/global/hybrid/naive/mix/bypass）：
 *                全部转发给"单例 LightRAG"（lightrag-server:9621）。
 *                LightRAG 用它自己的知识图谱 + 向量检索 + 大模型生成答案。
 *
 * 关键架构原则（用户反复强调）：
 *   - 图数据库（Neo4j）只给 LightRAG 用；EasyGraph 壳不直接查图做问答。
 *   - LightRAG 的图是"全图"，没有主题 / 子主题概念。所以 AI 问答始终查全图。
 *   - 主题 / 子主题的"小图谱"由壳的克隆剪裁视图（见 GraphController）提供，
 *     仅供前端展示，不参与问答。
 *
 * 谁调它？
 *   - 前端 useLightragApi.js 的 streamRag() → POST /api/chat/stream
 *   - 前端 useLightragApi.js 的 queryData() → POST /api/chat
 *
 * 它调谁？
 *   - SingleLightragClient.queryData / queryStream  →  转发给单例 LightRAG
 *   - LlmClient.chat                                 →  纯 LLM 通道
 *
 * 关键概念（给初学者看）
 *
 * (1) SSE（Server-Sent Events）
 *     Content-Type: text/event-stream；每帧形如 `data: {...}\n\n`。
 *     浏览器端 fetch + ReadableStream 读 chunk，遇 \n\n 解析一帧。
 *
 * (2) Flux<T>（Project Reactor）
 *     "0..N 个元素"的异步流。订阅时才真正发射。WebFlux 把每个元素写回 SSE 帧。
 *
 * (3) NDJSON → SSE 转换
 *     单例 LightRAG /query/stream 返回 NDJSON：
 *       首帧 {"references":[...]}，随后多个 {"response":"增量文本"}。
 *     本控制器逐行解析，转成前端约定的 SSE 帧：
 *       {"type":"references","references":[...]}
 *       {"type":"delta","delta":"..."}
 *       {"type":"stream_end"}
 *
 * ============================================================================
 */

import com.lightrag.v4.client.LlmClient;
// SingleLightragClient —— 单例 LightRAG 客户端（检索式问答的唯一出口）
import com.lightrag.v4.client.SingleLightragClient;
import com.lightrag.v4.domain.Conversation;
import com.lightrag.v4.domain.Message;
import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.repository.mapper.SubTopicMapper;
import com.lightrag.v4.repository.mapper.TopicMapper;
import com.lightrag.v4.service.conversation.ConversationService;
// Jackson —— 解析 LightRAG 返回的 NDJSON 行
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
// MediaType.TEXT_EVENT_STREAM_VALUE = "text/event-stream"
import org.springframework.http.MediaType;
// SLF4J logger（接 ChatController 自己的日志）
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
// @Value —— 从 application.yml 注入配置
import org.springframework.beans.factory.annotation.Value;
// @RestController / @RequestMapping / @RequestParam / @RequestBody
import org.springframework.web.bind.annotation.*;
// Reactor 的 Mono / Flux。Mono 返 0..1 个；Flux 返 0..N 个
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 同步 + 流式 chat 端点（壳的问答路由核心）。
 *
 * 推荐：前端用 /api/chat/stream；同步版 /api/chat 留给脚本 / 调试。
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    // ===== 依赖注入 =====
    private final SingleLightragClient lightrag;   // 单例 LightRAG（检索式问答）
    private final LlmClient llmClient;             // 纯 LLM 通道
    private final TopicMapper topicMapper;         // 查 topic 表
    private final SubTopicMapper subTopicMapper;   // 查 sub_topic 表
    private final ConversationService convService;  // 会话记忆（V4 新增）

    /** Jackson：解析 NDJSON 行。 */
    private final ObjectMapper mapper = new ObjectMapper();

    /** 单例 LightRAG 的 workspace（V2 荔枝数据都在 g00_master_all）。 */
    private final String singleWorkspace;

    /** 纯 LLM 通道的 system prompt（壳自己提供，不检索）。 */
    private static final String PURE_LLM_SYSTEM =
            "你是一个友好的知识助手。你可以自由回答，不需要依据特定知识库。" +
            "回答使用中文，简洁准确。";

    /** 判断 mode 是否属于 LightRAG 的检索模式集合。 */
    private static final List<String> LIGHTRAG_MODES =
            List.of("local", "global", "hybrid", "naive", "mix", "bypass");
    /** 壳模式——精确匹配：调 LightRAG /query/data 后直接拼接原文片段 + references，不调 LLM。 */
    private static final String EXACT_MODE = "exact";

    public ChatController(SingleLightragClient lightrag,
                          LlmClient llmClient,
                          TopicMapper topicMapper,
                          SubTopicMapper subTopicMapper,
                          ConversationService convService,
                          @Value("${lightrag.single-workspace:g00_master_all}") String singleWorkspace) {
        this.lightrag = lightrag;
        this.llmClient = llmClient;
        this.topicMapper = topicMapper;
        this.subTopicMapper = subTopicMapper;
        this.convService = convService;
        this.singleWorkspace = singleWorkspace;
    }

    /**
     * POST /api/chat —— 同步问答。
     *
     * 请求：POST /api/chat?topicId=xxx&subTopicId=yyy
     *       { "query": "...", "mode": "llm|local|global|hybrid|naive|mix|bypass", "system": "..." }
     *
     * 响应：一次性 JSON。检索模式下含 LightRAG 返回的 entities/relationships/references。
     */
    @PostMapping
    public Map<String, Object> chat(
            @RequestParam(required = false) String topicId,
            @RequestParam(required = false) String subTopicId,
            @RequestParam(required = false) String conversationId,
            @RequestBody Map<String, Object> body) {
        // 从 body 取字段（mode 默认 mix；conversationId 允许 query/body 传）
        String query = str(body.get("query"));
        String mode = str(body.getOrDefault("mode", "mix"));
        String system = str(body.get("system"));
        // body 也允许传 conversationId 覆盖 query param
        Object cidObj = body.get("conversationId");
        if (cidObj != null) conversationId = String.valueOf(cidObj);

        // 公共响应头字段
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("topicId", topicId);
        resp.put("subTopicId", subTopicId);
        resp.put("mode", mode);

        // ===== 会话记忆：getOrCreate 一次 =====
        // 没有 topicId 时不创建会话（兼容老调用）
        Conversation conv = null;
        List<Map<String, String>> history = List.of();
        if (topicId != null && !topicId.isBlank()) {
            try {
                String initTitle = query.length() > 20 ? query.substring(0, 20) : query;
                conv = convService.getOrCreate(conversationId, topicId, subTopicId, initTitle, 0);
                resp.put("conversationId", conv.getId());
                // 拉历史（给 LightRAG 注入）
                history = convService.buildMemoryContext(conv.getId());
            } catch (Exception e) {
                log.warn("[ChatController] 会话初始化失败，继续无记忆模式: {}", e.getMessage());
            }
        }

        // ===== 通道 A：纯 LLM（不检索）=====
        if ("llm".equalsIgnoreCase(mode)) {
            try {
                String sys = system == null || system.isBlank() ? PURE_LLM_SYSTEM : system;
                String ans = llmClient.chat(sys, query);
                resp.put("ok", true);
                resp.put("answer", ans);
                resp.put("source", "pure-llm");
                resp.put("workspace", singleWorkspace);
                // 持久化：user 问 + ai 答
                if (conv != null) {
                    persistPair(conv.getId(), mode, "pure-llm", query, ans, null);
                }
            } catch (Exception e) {
                resp.put("ok", false);
                resp.put("error", e.getMessage());
            }
            return resp;
        }

        // ===== 通道 B：检索式（转发给单例 LightRAG + 历史注入）=====
        try {
            // queryData 会阻塞等 LightRAG 返回（.block()）。加超时由 client 内部处理。
            // 注入历史记忆 → LightRAG 在生成答案时会参考前几轮
            Map<String, Object> data = lightrag
                    .queryData(singleWorkspace, query, mode, history)
                    .block();

            resp.put("ok", true);
            resp.put("workspace", singleWorkspace);
            resp.put("source", EXACT_MODE.equalsIgnoreCase(mode) ? "exact" : "lightrag");
            // 把 LightRAG 的检索结果透传给前端（实体 / 关系 / 引用）
            // d = LightRAG 内层 data（含 entities/relationships/chunks/references）
            Map<String, Object> d = null;
            String answerText = "";
            if (data != null) {
                // LightRAG 外层是 {status, message, data:{entities,...}, response?, metadata?}, 取内层 data
                Object inner = data.get("data");
                if (inner instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> innerMap = (Map<String, Object>) inner;
                    d = innerMap;
                    resp.put("entities", innerMap.getOrDefault("entities", List.of()));
                    resp.put("relationships", innerMap.getOrDefault("relationships", List.of()));
                    resp.put("chunks", innerMap.getOrDefault("chunks", List.of()));
                    resp.put("references", innerMap.getOrDefault("references", List.of()));
                }
                // 同步模式下也有 response 字段（非流式就是一段文本）
                Object resp0 = data.get("response");
                if (resp0 instanceof String && !((String) resp0).isBlank()) {
                    answerText = (String) resp0;
                }
            }
            // bypass / exact 模式：LightRAG 只返回上下文，不生成答案。answer 直接用 context。
            if ("bypass".equalsIgnoreCase(mode) || EXACT_MODE.equalsIgnoreCase(mode)) {
                answerText = buildContextOnly(d);
            }
            resp.put("answer", answerText);
            // exact 模式额外返 hits（结构化命中），前端可展示列表
            if (EXACT_MODE.equalsIgnoreCase(mode) && d != null) {
                resp.put("hits", d.getOrDefault("chunks", List.of()));
            }
            // 持久化：user 问 + ai 答
            if (conv != null && !answerText.isEmpty()) {
                Object refs = data != null && data.get("data") instanceof Map
                        ? ((Map<String, Object>) data.get("data")).get("references") : null;
                persistPair(conv.getId(), mode, EXACT_MODE.equalsIgnoreCase(mode) ? "exact" : "lightrag", query, answerText, refs);
            }
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }

    /**
     * POST /api/chat/stream —— 流式问答（SSE）。
     *
     * 请求：POST /api/chat/stream?topicId=xxx
     *       { "query": "...", "mode": "llm|local|...", "system": "..." }
     *
     * 响应：Content-Type: text/event-stream；每个 data: 行是一帧 JSON：
     *       {"type":"references","references":[...]}
     *       {"type":"delta","delta":"..."}
     *       {"type":"stream_end"}
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<Map<String, Object>> chatStream(
            @RequestParam(required = false) String topicId,
            @RequestParam(required = false) String subTopicId,
            @RequestParam(required = false) String conversationId,
            @RequestBody Map<String, Object> body) {
        // 取参（mode 默认 mix）
        String query = str(body.get("query"));
        String mode = str(body.getOrDefault("mode", "mix"));
        String system = str(body.get("system"));
        // body 也可传 conversationId
        Object cidObj = body.get("conversationId");
        if (cidObj != null) conversationId = String.valueOf(cidObj);

        // ===== 会话记忆：getOrCreate =====
        Conversation conv = null;
        List<Map<String, String>> history = List.of();
        if (topicId != null && !topicId.isBlank()) {
            try {
                String initTitle = query.length() > 20 ? query.substring(0, 20) : query;
                conv = convService.getOrCreate(conversationId, topicId, subTopicId, initTitle, 0);
                history = convService.buildMemoryContext(conv.getId());
            } catch (Exception e) {
                log.warn("[ChatController] 会话初始化失败，继续无记忆模式: {}", e.getMessage());
            }
        }
        // 把会话 id 放进响应（前端首次发问后拿到 id，之后复用）
        // 这里先准备好，streamFromLlm / streamFromLightrag 会在 meta 帧回带
        String convId = conv == null ? null : conv.getId();

        // ===== 通道 A：纯 LLM（不检索，按段切分模拟打字机）=====
        if ("llm".equalsIgnoreCase(mode)) {
            return streamFromLlm(query, system, convId);
        }

        // ===== 通道 B：检索式（转发单例 LightRAG 的 NDJSON，逐行转 SSE）=====
        if (EXACT_MODE.equalsIgnoreCase(mode)) {
            return streamExact(query, history, convId, topicId, subTopicId);
        }
        return streamFromLightrag(query, mode, history, convId, topicId, subTopicId);
    }

    // =================== 通道 A：纯 LLM 流式 ===================

    /**
     * 纯 LLM 流式：先阻塞拿到完整答案，再按 8 字/帧切分模拟打字机。
     *
     * @param query        用户问题
     * @param system       自定义 system prompt（NULL 用默认 PURE_LLM_SYSTEM）
     * @param convId       会话 id（NULL = 不持久化；非空 = 流结束自动写库）
     */
    private Flux<Map<String, Object>> streamFromLlm(String query, String system, String convId) {
        return Flux.create(sink -> {
            try {
                String sys = system == null || system.isBlank() ? PURE_LLM_SYSTEM : system;
                // 阻塞调 LLM 拿完整答案
                String full = llmClient.chat(sys, query);
                // 首帧：带回会话 id（前端拿到后保存，下次复用）
                Map<String, Object> meta = frame("meta", null, singleWorkspace, "pure-llm", null);
                if (convId != null) meta.put("conversationId", convId);
                sink.next(meta);
                // 按 8 字/帧切分，模拟打字机
                int chunk = 8;
                StringBuilder acc = new StringBuilder();
                for (int i = 0; i < full.length(); i += chunk) {
                    int end = Math.min(full.length(), i + chunk);
                    String delta = full.substring(i, end);
                    acc.append(delta);
                    sink.next(frame("delta", delta, singleWorkspace, null, null));
                }
                // 收尾帧
                sink.next(frame("stream_end", null, singleWorkspace, null, null));
                sink.complete();
                // 流结束后持久化（同步写库；不影响 SSE）
                if (convId != null) {
                    persistPair(convId, "llm", "pure-llm", query, acc.toString(), null);
                }
            } catch (Exception ex) {
                sink.next(errorFrame(ex.getMessage()));
                sink.complete();
            }
        });
    }

    // =================== 通道 B：单例 LightRAG 流式 ===================

    /**
     * 检索式流式：订阅单例 LightRAG 的 NDJSON 流，逐行转成前端 SSE 帧。
     *
     * LightRAG /query/stream 返回 NDJSON：
     *   {"references":[...]}  →  转成 {"type":"references",...}
     *   {"response":"增量"}    →  转成 {"type":"delta","delta":"增量"}
     * 流结束再补一个 {"type":"stream_end"}。
     */
    /**
     * 检索式流式：订阅单例 LightRAG 的 NDJSON 流，逐行转成前端 SSE 帧。
     * LightRAG /query/stream 返回 NDJSON：
     *   {"references":[...]}  →  转成 {"type":"references",...}
     *   {"response":"增量"}    →  转成 {"type":"delta","delta":"增量"}
     * 流结束再补一个 {"type":"stream_end"}。
     *
     * @param query   用户问题
     * @param mode    LightRAG 模式
     * @param history 历史消息（支持多轮记忆）
     * @param convId  会话 id（NULL = 不持久化；非空 = 流结束自动写库）
     * @param topicId 主题 id（写 ai 消息用，可空）
     * @param subTopicId 子主题 id（可空）
     */
    private Flux<Map<String, Object>> streamFromLightrag(String query, String mode,
                                                       List<Map<String, String>> history,
                                                       String convId, String topicId, String subTopicId) {
        // 先推一帧 meta（告诉前端 workspace + 通道来源 + 模式 + 会话 id），再透传 LightRAG 的流
        Map<String, Object> metaFrame = frame("meta", null, singleWorkspace, "lightrag", null);
        metaFrame.put("mode", mode);
        if (convId != null) metaFrame.put("conversationId", convId);
        Flux<Map<String, Object>> meta = Flux.just(metaFrame);

        // 累加完整答案（流结束持久化用）；用 ConcurrentHashMap 持有
        java.util.concurrent.atomic.AtomicReference<StringBuilder> accRef = new java.util.concurrent.atomic.AtomicReference<>(new StringBuilder());
        java.util.concurrent.atomic.AtomicReference<List<Map>> refsRef = new java.util.concurrent.atomic.AtomicReference<>(null);

        // lightRagFlux：把 client 的 NDJSON 行解析成 SSE 帧
        //   flatMapIterable：一行可能产出多个帧（缓存命中时 references + response 同帧）
        Flux<Map<String, Object>> body = lightrag
                .queryStream(singleWorkspace, query, mode, history)
                .flatMapIterable(line -> {
                    List<Map<String, Object>> frames = ndjsonLineToFrames(line);
                    // 在解析时累加（同步）—— 流是串行的，不并发
                    for (Map<String, Object> f : frames) {
                        if ("delta".equals(f.get("type"))) {
                            accRef.get().append(f.get("delta"));
                        } else if ("references".equals(f.get("type"))) {
                            @SuppressWarnings("unchecked")
                            List<Map> rr = (List<Map>) f.get("references");
                            if (rr != null) refsRef.set(rr);
                        }
                    }
                    return frames;
                })
                // 流结束后补一帧 stream_end
                .concatWith(Flux.defer(() -> {
                    // 流正常结束 → 持久化两条消息（user + ai）+ 自动摘要检查
                    if (convId != null) {
                        try {
                            persistPair(convId, mode, "lightrag", query,
                                    accRef.get().toString(), refsRef.get());
                        } catch (Exception e) {
                            log.warn("[ChatController] 流式持久化失败: {}", e.getMessage());
                        }
                    }
                    return Flux.just(frame("stream_end", null, singleWorkspace, null, null));
                }))
                // 出错时也补一帧 error（不让 SSE 静默断开）
                .onErrorResume(e -> Flux.just(errorFrame(e.getMessage())));

        // meta 帧 + 正文帧拼接
        return meta.concatWith(body);
    }

    /**
     * streamExact —— "精确匹配"模式的流式实现。
     *
     * 区别于 streamFromLightrag：
     *   - 调的是同步端点 /query/data（精确命中块），不调 LLM
     *   - 把每个 chunk 拼成一段带序号的"命中片段"增量输出
     *   - 流结束再发 references + hits 帧
     *   - 整个过程不调 OpenAI —— 用户拿到的就是原文
     *
     * @param query   用户问题
     * @param history 历史消息（注入 LightRAG 用）
     * @param convId  会话 id（流结束自动持久化）
     */
    private Flux<Map<String, Object>> streamExact(String query, List<Map<String, String>> history,
                                                String convId, String topicId, String subTopicId) {
        return Flux.create(sink -> {
            try {
                // 1) meta 帧（前端展示通道 + 来源）
                Map<String, Object> meta = frame("meta", null, singleWorkspace, "exact", null);
                if (convId != null) meta.put("conversationId", convId);
                sink.next(meta);

                // 2) 阻塞调 /query/data（exact 模式：显式关键词 + only_need_context，零 LLM）
                Map<String, Object> data = lightrag
                        .queryData(singleWorkspace, query, "exact", history)
                        .block();
                Object inner = data != null ? data.get("data") : null;
                List<Map<String, Object>> chunks = List.of();
                List<Map<String, Object>> refs = List.of();
                if (inner instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) inner;
                    chunks = (List<Map<String, Object>>) m.getOrDefault("chunks", List.of());
                    refs = (List<Map<String, Object>>) m.getOrDefault("references", List.of());
                }

                // 3) 按 chunk 顺序增量 emit（每段带命中序号，方便前端引用）
                StringBuilder acc = new StringBuilder();
                for (int i = 0; i < chunks.size(); i++) {
                    Map<String, Object> c = chunks.get(i);
                    Object content = c.get("content");
                    if (content == null) content = c.get("text");
                    String text = content == null ? "" : String.valueOf(content);
                    String seg = "\n【命中 " + (i + 1) + "】\n" + text + "\n";
                    acc.append(seg);
                    // 一次 emit 整段（精确模式不需要打字机效果）
                    sink.next(frame("delta", seg, singleWorkspace, null, null));
                }

                // 4) references 帧
                if (!refs.isEmpty()) {
                    sink.next(frame("references", null, singleWorkspace, null, List.of(refs)));
                }
                // 5) 收尾
                sink.next(frame("stream_end", null, singleWorkspace, null, null));
                sink.complete();
                // 6) 持久化 + 自动摘要
                if (convId != null && !acc.toString().isEmpty()) {
                    persistPair(convId, "exact", "exact", query, acc.toString(), refs);
                }
            } catch (Exception ex) {
                sink.next(errorFrame(ex.getMessage()));
                sink.complete();
            }
        });
    }

    /**
     * ndjsonLineToFrames —— 把 LightRAG 的一行 NDJSON 转成 0..N 个前端 SSE 帧。
     *
     * 为什么要返回"多个"帧？
     *   LightRAG 有两种返回形态：
     *     (1) 非缓存：首帧只有 references，随后每帧只有 response（一帧一用途）。
     *     (2) 缓存命中：把 references 和完整的 response 放在"同一个" JSON 对象里。
     *   如果一帧只映射一个 SSE 帧，缓存命中时会因为优先匹配 references 而丢掉答案。
     *   所以这里改成"一行 → 0..N 个帧"：有 references 就出 references 帧，
     *   有 response 就再出一个 delta 帧。
     *
     * @param line 一行 NDJSON（JSON 字符串）
     * @return 前端帧列表（可能 0 个：进度 / 空行 / 解析失败）
     */
    private List<Map<String, Object>> ndjsonLineToFrames(String line) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (line == null || line.isBlank()) return out;
        try {
            JsonNode node = mapper.readTree(line);
            // references：可能是单独一帧，也可能和 response 同帧
            if (node.has("references")) {
                List<Object> refs = new ArrayList<>();
                node.get("references").forEach(r -> refs.add(mapper.convertValue(r, Map.class)));
                out.add(frame("references", null, singleWorkspace, null, refs));
            }
            // response：增量答案（缓存命中时是一整段；非缓存时是 token 增量）
            if (node.has("response") && !node.get("response").isNull()) {
                out.add(frame("delta", node.get("response").asText(), singleWorkspace, null, null));
            }
            // 其它帧（进度 / 元信息）忽略
            return out;
        } catch (Exception e) {
            // 解析失败忽略这一行
            return out;
        }
    }

    // =================== 工具方法 ===================

    /**
     * frame —— 统一的 SSE 帧工厂。
     *
     * @param type      帧类型：meta / references / delta / stream_end
     * @param delta     增量文本（delta 帧用）
     * @param workspace workspace 标签
     * @param source    数据来源：pure-llm / lightrag（meta 帧用）
     * @param references 引用列表（references 帧用）
     */
    private static Map<String, Object> frame(String type, String delta,
                                             String workspace, String source,
                                             List<Object> references) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("type", type);
        if (delta != null) f.put("delta", delta);
        if (workspace != null) f.put("workspace", workspace);
        if (source != null) f.put("source", source);
        if (references != null) f.put("references", references);
        return f;
    }

    /** error 帧工厂。 */
    private static Map<String, Object> errorFrame(String msg) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("type", "error");
        f.put("error", msg == null ? "unknown error" : msg);
        return f;
    }

    /**
     * buildContextOnly —— bypass 模式：把检索到的 chunks 拼成"仅上下文"字符串。
     */
    @SuppressWarnings("unchecked")
    private static String buildContextOnly(Map<String, Object> data) {
        if (data == null) return "";
        Object chunks = data.get("chunks");
        StringBuilder sb = new StringBuilder();
        if (chunks instanceof List) {
            for (Object c : (List<Object>) chunks) {
                if (c instanceof Map) {
                    Object t = ((Map<String, Object>) c).get("content");
                    if (t == null) t = ((Map<String, Object>) c).get("text");
                    if (t != null) sb.append(t).append("\n\n");
                }
            }
        }
        return sb.toString().trim();
    }

    /**
     * persistPair —— 把"用户问 + AI 答"两条消息写入会话记忆 + 自动检查摘要。
     *
     * @param conversationId 会话 id
     * @param mode           本轮的查询模式
     * @param source         通道来源 lightrag / pure-llm
     * @param userText       用户问题文本
     * @param aiText         AI 回答文本
     * @param refs           AI 回答的引用列表（仅检索模式）
     */
    private void persistPair(String conversationId, String mode, String source,
                            String userText, String aiText, Object refs) {
        try {
            // user 消息
            Message u = new Message();
            u.setId("msg_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            u.setRole("user");
            u.setContentText(userText);
            u.setContentHtml(null);
            u.setMode(null);
            u.setSource(null);
            u.setRefsJson(null);
            convService.appendMessage(conversationId, u);
            // ai 消息
            Message a0 = new Message();
            a0.setId("msg_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            a0.setRole("ai");
            a0.setContentText(aiText);
            // HTML 暂不渲染（前端用 markdown 库再渲；后端只存文本）
            a0.setContentHtml(null);
            a0.setMode(mode);
            a0.setSource(source);
            if (refs != null) {
                try {
                    a0.setRefsJson(mapper.writeValueAsString(refs));
                } catch (Exception e) {
                    a0.setRefsJson(null);
                }
            }
            ConversationService.AppendResult r = convService.appendMessage(conversationId, a0);
            if (r.summarized) {
                log.info("[ChatController] 自动摘要触发 conv={} summaryLen={}",
                        conversationId, r.summaryText == null ? 0 : r.summaryText.length());
            }
        } catch (Exception e) {
            // 持久化失败不影响主链路
            log.warn("[ChatController] 持久化会话消息失败: {}", e.getMessage());
        }
    }

    /** str —— null 安全取字符串。 */
    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    // =================== 以下为保留的旧端点辅助（topic/subTopic 解析）====================

    /**
     * 解析 subTopicId → 对应的 topic（保留给未来的多 workspace 扩展）。
     * 单例 LightRAG 下 workspace 固定，此方法仅用于日志 / 未来扩展。
     */
    @SuppressWarnings("unused")
    private SubTopic resolveSubTopic(String subTopicId) {
        if (subTopicId == null || subTopicId.isBlank()) return null;
        return subTopicMapper.selectById(subTopicId);
    }

    @SuppressWarnings("unused")
    private Topic resolveTopic(String topicId) {
        if (topicId == null || topicId.isBlank()) return null;
        return topicMapper.selectById(topicId);
    }
}
