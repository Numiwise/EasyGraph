package com.lightrag.v4.client;

/*
 * ============================================================================
 * SingleLightragClient —— 单例 LightRAG 实例的 HTTP 客户端（EasyGraph 壳核心）
 * ============================================================================
 *
 * 一句话：EasyGraph 壳只对接"一个" LightRAG 实例（lightrag-server:9621）。
 *        所有"检索式问答"都转发给它，用 LightRAG 自己的模式
 *        （local / global / hybrid / naive / mix）生成答案。
 *
 * 设计原则（用户明确要求）：
 *   - 图数据库（Neo4j）只给 LightRAG 用；EasyGraph 壳不直接查图做问答。
 *   - LightRAG 的图是"全图"，没有主题 / 子主题概念。
 *   - 主题 / 子主题的"小图谱"由壳的克隆剪裁视图（Neo4jClient）提供，仅用于前端展示。
 *   - 壳额外提供一条"纯 LLM"通道（不检索，直接问 LLM），那是 LightRAG 没有的能力。
 *
 * 与 LightRagClient（老的多容器池）的区别：
 *   - LightRagClient：每个 sub_topic 一个容器，按 workspace 路由不同 baseUrl（V2 遗留）。
 *   - 本类：单实例固定 baseUrl，请求体带 mode，符合 LightRAG 1.5.x /query/* 契约。
 *
 * 关键契约（实测 lightrag-server:9621）：
 *   POST /query/data   body={"query","mode"}  header X-Workspace
 *        → {"status","message","data":{"entities","relationships","chunks","references"},"metadata"}
 *   POST /query/stream body={"query","mode","stream":true}
 *        → NDJSON：首帧 {"references":[...]}，随后多个 {"response":"增量文本"}
 *
 * ============================================================================
 */

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单例 LightRAG HTTP 客户端。
 *
 * 只暴露两个能力：
 *   queryData(...)  —— 同步检索（拿实体 / 关系 / chunks / references）
 *   queryStream(...)—— 流式问答（NDJSON 增量答案）
 */
@Component
public class SingleLightragClient {

    private static final Logger log = LoggerFactory.getLogger(SingleLightragClient.class);

    /** 单例 LightRAG 的 base-url（容器内访问：http://lightrag-server:9621）。 */
    private final String baseUrl;

    /** 复用同一个 WebClient（避免每次请求重建连接池）。 */
    private final WebClient webClient;

    /**
     * 构造器注入 base-url。
     *
     * @param baseUrl  单例 LightRAG 的地址（application.yml 的 lightrag.single-base-url）
     * @param timeoutSeconds  同步 /query/data 的超时（秒）
     */
    public SingleLightragClient(
            @Value("${lightrag.single-base-url:http://lightrag-server:9621}") String baseUrl,
            @Value("${lightrag.single-timeout-seconds:180}") long timeoutSeconds) {
        this.baseUrl = baseUrl;
        // WebClient.builder().baseUrl(...).build()：所有请求都以这个地址为前缀
        this.webClient = WebClient.builder().baseUrl(baseUrl).build();
        log.info("[SingleLightragClient] 初始化 base-url={} timeout={}s", baseUrl, timeoutSeconds);
    }

    /** 当前实例的 base-url（健康检查 / 日志用）。 */
    public String baseUrl() {
        return baseUrl;
    }

    /**
     * queryData —— 同步检索（不生成答案，只拿结构化上下文）。
     *
     * 用于：
     *   - 克隆剪裁视图的数据源（实体 + 关系 + 文件归属）
     *   - "只检索不生成"（bypass）模式
     *
     * @param workspace  LightRAG workspace（单例下固定 g00_master_all；保留参数便于多 workspace 扩展）
     * @param query      用户问题
     * @param mode       LightRAG 模式（local/global/hybrid/naive/mix）
     * @return LightRAG /query/data 的完整响应 Map
     */
    @SuppressWarnings("unchecked")
    public Mono<Map<String, Object>> queryData(String workspace, String query, String mode) {
        return queryData(workspace, query, mode, null);
    }

    /**
     * queryData —— 同步检索 + 历史注入（支持多轮记忆）。
     *
     * @param workspace           LightRAG workspace
     * @param query               用户问题
     * @param mode                LightRAG 模式；"exact" = 壳的精确匹配（零 LLM 检索）
     * @param conversationHistory 历史消息列表（每条 {role, content}）；
     *                            null/空 → 不传 history（首轮）
     */
    @SuppressWarnings("unchecked")
    public Mono<Map<String, Object>> queryData(String workspace, String query, String mode,
                                                List<Map<String, String>> conversationHistory) {
        // 请求体：query + mode + conversation_history（LightRAG 1.5.x 契约）
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        // ===== exact = 零 LLM 检索（行业实践：精确匹配不该烧 LLM token）=====
        // 做法：
        //   1) 检索模式用 "local"（实体中心检索，最适合短句命中）
        //   2) 显式传 hl_keywords / ll_keywords —— LightRAG 契约规定：
        //      传了这俩字段就不再调 LLM 生成关键词（RateLimitError 也能工作）
        //   3) only_need_context=true —— 只要上下文，不调 LLM 生成答案
        boolean exact = "exact".equalsIgnoreCase(mode);
        if (exact) {
            body.put("mode", "local");
            body.put("hl_keywords", List.of(query));
            body.put("ll_keywords", List.of(query));
            body.put("only_need_context", true);
        } else {
            body.put("mode", normalizeMode(mode));
        }
        if (conversationHistory != null && !conversationHistory.isEmpty()) {
            // 转 LightRAG 期望的字段名：role / content
            List<Map<String, Object>> hist = new ArrayList<>();
            for (Map<String, String> m : conversationHistory) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("role", m.getOrDefault("role", "user"));
                e.put("content", m.getOrDefault("text", ""));
                hist.add(e);
            }
            body.put("conversation_history", hist);
        }

        return webClient.post()
                .uri("/query/data")
                .header("X-Workspace", workspace)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .bodyToMono(Map.class)
                .map(m -> (Map<String, Object>) m)
                .timeout(Duration.ofSeconds(180))
                .doOnError(e -> log.warn("[SingleLightragClient] queryData 失败: {}", e.getMessage()));
    }

    /**
     * queryStream —— 流式问答（NDJSON 增量答案）。
     *
     * LightRAG /query/stream 返回 NDJSON：
     *   首帧 {"references":[{"reference_id","file_path"},...]}
     *   随后多个 {"response":"增量文本"}
     *
     * 这里返回 Flux<String>：每个元素是一行 NDJSON（JSON 字符串），
     * 由 ChatController 解析成 SSE 帧推给前端。
     *
     * @param workspace  LightRAG workspace
     * @param query      用户问题
     * @param mode       LightRAG 模式
     * @return Flux<String>，每个元素一行 NDJSON
     */
    public Flux<String> queryStream(String workspace, String query, String mode) {
        return queryStream(workspace, query, mode, null);
    }

    /**
     * queryStream —— 流式问答 + 历史注入（支持多轮记忆）。
     *
     * @param conversationHistory 历史消息列表；null/空 → 不传（首轮）
     */
    public Flux<String> queryStream(String workspace, String query, String mode,
                                     List<Map<String, String>> conversationHistory) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        body.put("mode", normalizeMode(mode));
        body.put("stream", true);           // 显式开启流式
        if (conversationHistory != null && !conversationHistory.isEmpty()) {
            // 转 LightRAG 期望字段：role / content
            List<Map<String, Object>> hist = new ArrayList<>();
            for (Map<String, String> m : conversationHistory) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("role", m.getOrDefault("role", "user"));
                e.put("content", m.getOrDefault("text", ""));
                hist.add(e);
            }
            body.put("conversation_history", hist);
        }

        return webClient.post()
                .uri("/query/stream")
                .header("X-Workspace", workspace)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_NDJSON, MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class)
                .transform(bufFlux -> splitLines(bufFlux))
                .doOnError(e -> log.warn("[SingleLightragClient] queryStream 失败: {}", e.getMessage()));
    }

    /**
     * splitLines —— 把 DataBuffer 流按换行切分成"每行一个字符串"的 Flux。
     *
     * 实现要点：
     *   1) 用一个跨 chunk 的行缓冲 StringBuilder 收集不完整的行。
     *   2) 每个 DataBuffer 解码成 UTF-8 片段，追加进缓冲。
     *   3) 用 handle() 把缓冲里所有"完整行"（以 \n 结尾）逐个 emit 出去，
     *      剩下的半行留在缓冲等下一个 chunk。
     *   4) doFinally 时 flush 掉末尾残留（最后一行可能没换行符）。
     *
     * 为什么不用 bodyToFlux(String.class)？
     *   Spring 的默认 String 解码器对 application/x-ndjson 不按 \n 切分，
     *   会把整个响应当一个元素，导致只能解析出第一帧。这里手动切行才是流式的。
     *
     * @param bufFlux 原始 DataBuffer 流
     * @return 每个元素是一行（不含换行符）的 Flux<String>
     */
    private static Flux<String> splitLines(Flux<org.springframework.core.io.buffer.DataBuffer> bufFlux) {
        // 行缓冲：收集跨 chunk 的半行；用 StringBuilder（上游已串行化）
        final StringBuilder lineBuf = new StringBuilder();

        return bufFlux
                // HTTP 响应流本身就是串行发射的（Reactor 规范保证 onNext 不并发），
                // 所以 lineBuf 不会被并发写，无需额外 serialize()。
                // handle：每个 DataBuffer → 可能 emit 0..N 个"完整行"
                .<String>handle((buf, sink) -> {
                    // 1) 把 DataBuffer 读成 UTF-8 字符串片段
                    byte[] bytes = new byte[buf.readableByteCount()];
                    buf.read(bytes);
                    // 释放 buffer（pooled allocator 必须释放，防内存泄漏）
                    org.springframework.core.io.buffer.DataBufferUtils.release(buf);
                    lineBuf.append(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));

                    // 2) 从缓冲里切出所有完整行（以 \n 结尾）
                    int nl;
                    while ((nl = indexOfNewline(lineBuf)) != -1) {
                        // 取出一行（去掉结尾的 \n 和可能的 \r）
                        String line = lineBuf.substring(0, nl).replace("\r", "").trim();
                        // 删掉已取出的部分（含换行符）
                        lineBuf.delete(0, nl + 1);
                        // 非空行才 emit（空行跳过）
                        if (!line.isEmpty()) sink.next(line);
                    }
                })
                // 3) 流结束时 flush 末尾残留（最后可能有一行没换行符）
                .concatWith(Flux.defer(() -> {
                    String tail = lineBuf.toString().replace("\r", "").trim();
                    lineBuf.setLength(0);   // 清空缓冲
                    return tail.isEmpty() ? Flux.empty() : Flux.just(tail);
                }));
    }

    /**
     * indexOfNewline —— 在 StringBuilder 里找第一个 '\n' 的下标（没有返 -1）。
     *
     * 为什么自己写？StringBuilder 没有直接的 indexOf(char)。
     * 用 chars().indexOf()（Java 8+ Stream）逐字符找。
     */
    private static int indexOfNewline(StringBuilder sb) {
        for (int i = 0; i < sb.length(); i++) {
            if (sb.charAt(i) == '\n') return i;
        }
        return -1;
    }

    /**
     * health —— 探活（GET /health）。
     *
     * @return Mono<Map>，含 status=healthy 等字段
     */
    @SuppressWarnings("unchecked")
    public Mono<Map<String, Object>> health() {
        return webClient.get()
                .uri("/health")
                .retrieve()
                .bodyToMono(Map.class)
                .map(m -> (Map<String, Object>) m)
                .timeout(Duration.ofSeconds(10));
    }

    /**
     * normalizeMode —— 归一化模式字符串。
     *
     * LightRAG 只认 local/global/hybrid/naive/mix/bypass。
     * 前端 / 老代码可能传 "rag"，这里映射到 "mix"（图谱+原文综合，效果最稳）。
     * 空值也兜底成 mix。
     *
     * @param mode 原始模式
     * @return LightRAG 合法模式
     */
    private static String normalizeMode(String mode) {
        if (mode == null || mode.isBlank()) return "mix";
        String m = mode.trim().toLowerCase();
        // 老的 "rag" 语义 = 图谱+原文 → 用 mix
        if (m.equals("rag")) return "mix";
        // 合法集合外的一律兜底 mix（防止 LightRAG 422）
        return switch (m) {
            case "local", "global", "hybrid", "naive", "mix", "bypass" -> m;
            default -> "mix";
        };
    }
}
