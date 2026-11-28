// 包声明：放 client 层，业务层只依赖本类的语义方法，不关心 HTTP 细节
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * LlmServiceClient —— Java 壳与 llm-service（FastAPI）的唯一 HTTP 入口
 * ============================================================================
 *
 * 职责边界（用户确认的架构）：
 *   Java 壳 = 编排者：鉴权、会话、数据读写、LightRAG 召回、主题范围、落库、可观测；
 *   llm-service = 所有"要 LLM 动脑"的事情：提示词、生成、重排、抽取模板渲染。
 *
 * 因此本类只做两件事：
 *   1. 把业务数据（标题、描述、候选列表、主题素材、召回结果）原样发过去；
 *   2. 把 llm-service 的返回（文本 / JSON / NDJSON 流）取回来。
 * 提示词文案一个字都不在 Java 侧，全部由 llm-service 的 app/prompts/ 管理。
 *
 * 端点清单（llm-service）：
 *   GET  /llm                                  健康检查
 *   POST /llm/chat/free                        纯 LLM 对话（同步）
 *   POST /llm/chat/free/stream                 纯 LLM 对话（NDJSON 流）
 *   POST /llm/answer/stream                    检索问答子管道（NDJSON 流）
 *   POST /llm/prompt/description               主题描述生成
 *   POST /llm/prompt/subtopic-description      子主题描述生成
 *   POST /llm/prompt/suggest-subtopics         子主题推荐 / 补充子主题
 *   POST /llm/prompt/entity-types              实体类型清单建议
 *   POST /llm/prompt/classify-document         文档归到哪个子主题
 *   POST /llm/prompt/summarize                 会话摘要
 *   POST /llm/prompt/extraction/skeleton       抽取提示词骨架
 *   POST /llm/prompt/extraction/render         抽取提示词渲染
 *
 * 失败策略：所有方法都抛 ApiException（带错误码），不静默降级。
 *   401/403 → LLM_AUTH_FAILED（Key 失效，需管理员改 .env）
 *   429     → LLM_QUOTA_EXCEEDED（额度/限流）
 *   其它    → LLM_UPSTREAM（上游故障）
 * ============================================================================
 */

// HealthResponse：/llm 健康检查的响应 DTO（status 字段标识 ok / degraded）
import com.lightrag.easygraph.client.llm.HealthResponse;
// SuggestSubTopicsResponse：子主题推荐响应（sub_topics + topic_icon）
import com.lightrag.easygraph.client.llm.SuggestSubTopicsResponse;
// 错误码：失败要抛带错误码的 ApiException（不降级）
import com.lightrag.easygraph.error.ApiException;
// GraphQaErrorCode：问答链路的错误码枚举
import com.lightrag.easygraph.error.GraphQaErrorCode;

// Logger：SLF4J 日志门面，所有调用失败都按统一前缀记录，便于检索
import org.slf4j.Logger;
// LoggerFactory：按类名创建 Logger
import org.slf4j.LoggerFactory;
// Value：把 lightrag.llm-service.* 配置注入构造器参数
import org.springframework.beans.factory.annotation.Value;
// MediaType：HTTP 媒体类型常量，声明请求发 JSON、响应收 NDJSON
import org.springframework.http.MediaType;
// Component：把本类注册成 Spring bean
import org.springframework.stereotype.Component;
// WebClient：Spring WebFlux 的响应式 HTTP 客户端
import org.springframework.web.reactive.function.client.WebClient;
// Flux：流式响应（NDJSON 行流）
import reactor.core.publisher.Flux;

// PostConstruct：标记容器装配完成后的初始化回调
import jakarta.annotation.PostConstruct;
// Duration：超时参数的时间类型
import java.time.Duration;
// List：候选列表、历史消息等集合类型
import java.util.List;
// Map：请求体与宽松响应的通用容器类型
import java.util.Map;

/**
 * llm-service 客户端。
 */
@Component
// 壳里所有"要 LLM 动脑"的调用都从这里出去，Java 侧不持有任何提示词
public class LlmServiceClient {

    // 日志句柄：请求失败、启动配置都打在这里
    private static final Logger log = LoggerFactory.getLogger(LlmServiceClient.class);

    // llm-service 地址（lightrag.llm-service.base-url，默认 http://llm-service:8000）
    private final String baseUrl;
    // 单次请求超时秒数（LLM 推理慢，给短了容易误杀正常请求）
    private final int timeoutSeconds;
    // WebClient 实例：构造器里按 baseUrl 建好，后续所有请求复用它
    private final WebClient http;

    // 构造器注入：@Value 从配置解析 baseUrl 与超时
    public LlmServiceClient(@Value("${lightrag.llm-service.base-url:http://llm-service:8000}") String baseUrl,
                            // 超时秒数：拆子主题/生成描述等任务耗时较长
                            @Value("${lightrag.llm-service.timeout-seconds:120}") int timeoutSeconds) {
        // 保存服务地址与超时配置
        this.baseUrl = baseUrl;
        this.timeoutSeconds = timeoutSeconds;
        // 按 baseUrl 建 WebClient：后续请求只写相对路径
        this.http = WebClient.builder()
                // 统一前缀：所有端点（/llm、/llm/prompt/*）都相对它拼接
                .baseUrl(baseUrl)
                // 构建出可复用的客户端，内部复用连接池
                .build();
    }

    // 容器装配完成的回调：只回显配置，不连远端
    @PostConstruct
    public void init() {
        // 启动日志里能确认连的是哪个 llm-service、超时多少
        log.info("[LlmServiceClient] 初始化 baseUrl={} timeout={}s", baseUrl, timeoutSeconds);
    }

    // ======================= 健康检查 =======================

    /**
     * 健康检查（GET /llm）。
     *
     * @return null 表示服务不可达或返回异常（探活失败不应打崩调用方）
     */
    public HealthResponse health() {
        try {
            return http.get()
                    .uri("/llm")
                    .retrieve()
                    .bodyToMono(HealthResponse.class)
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .block();
        } catch (Exception e) {
            log.warn("[LlmServiceClient] health 失败: {}", e.getMessage());
            return null;
        }
    }

    /** 连通性判断（HealthController 用）。 */
    public boolean ping() {
        try {
            Map<?, ?> root = http.get().uri("/llm").retrieve().bodyToMono(Map.class).block();
            return root != null && root.get("status") != null;
        } catch (Exception e) {
            // 健康检查会被频繁调用，失败不打日志
            return false;
        }
    }

    /** 取出 baseUrl（诊断端点用）。 */
    public String baseUrl() {
        return baseUrl;
    }

    // ======================= 纯 LLM 对话 =======================

    /**
     * 纯 LLM 一次性回答（POST /llm/chat/free）。
     *
     * @param system      自定义 system；为空则用 llm-service 的 prompts/free_chat.txt
     * @param temperature 采样温度（用户可调），为空时用服务端默认
     */
    public String freeChat(String system, String question, Double temperature) {
        // 请求体：问题 + 历史 + 可选 system + 温度
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("question", question == null ? "" : question);
        body.put("history", List.of());
        body.put("system", system == null ? "" : system);
        // 温度只在用户显式设置时传，null 让 Python 用 settings 默认值
        if (temperature != null) body.put("temperature", temperature);
        // 同步取完整答案
        return str(postJson("/llm/chat/free", body), "answer", "纯 LLM 对话失败");
    }

    /**
     * 纯 LLM 流式回答（POST /llm/chat/free/stream）。
     *
     * @return NDJSON 行流（delta / error / stream_end）
     */
    public Flux<String> freeChatStream(String system, String question,
                                       List<Map<String, String>> history,
                                       Double temperature) {
        // 请求体：问题 + 历史 + 可选 system + 温度
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("question", question == null ? "" : question);
        body.put("history", toHistory(history));
        body.put("system", system == null ? "" : system);
        if (temperature != null) body.put("temperature", temperature);
        // 复用统一的 NDJSON 流式请求
        return streamNdjson("/llm/chat/free/stream", body, "纯 LLM 对话服务不可用");
    }

    // ======================= 问答子管道 =======================

    /**
     * 问答子管道（POST /llm/answer/stream）—— llm-service 的 langgraph 工作流。
     *
     * @param topics 用户所选主题的元数据（id/title/description），提示词由 Python 渲染
     * @return 逐行 NDJSON；失败抛 ApiException，不降级
     */
    public Flux<String> answerStream(String question,
                                     // 主题元数据：Java 只传数据，不传提示词
                                     List<Map<String, Object>> topics,
                                     // 历史轮次（role + text）
                                     List<Map<String, String>> history,
                                     // 主题过滤后的候选片段
                                     List<Map<String, Object>> chunks,
                                     // 主题过滤后的实体
                                     List<Map<String, Object>> entities,
                                     // 主题过滤后的关系
                                     List<Map<String, Object>> relations,
                                     // 是否处于"主题范围"模式
                                     boolean scoped,
                                     // 允许引用的文档 md5 白名单
                                     java.util.Set<String> allowedDocMd5s,
                                     // 允许引用的实体键白名单
                                     java.util.Set<String> allowedEntityKeys,
                                     // 允许引用的关系键白名单
                                     java.util.Set<String> allowedRelationKeys,
                                     // 采样温度（用户可调）：null 用服务端默认值
                                     Double temperature,
                                     // 最终进入提示词的片段条数（用户可调）：null 用服务端默认值
                                     Integer topK,
                                     // 本次检索模式：子管道据此决定是否追加 BM25 关键词召回
                                     String mode,
                                     // LightRAG workspace：BM25 拉语料时按主题范围使用
                                     String workspace,
                                     // 本次生效的子主题 id（空 = 只做主题级过滤）：
                                     // 子管道据此在阶段帧上标注"子主题过滤"，并对 BM25 命中做子主题收窄
                                     String subTopicId) {
        // 请求体：字段名与 FastAPI 模型对齐
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("question", question == null ? "" : question);
        body.put("topics", topics == null ? List.of() : topics);
        body.put("history", toHistory(history));
        body.put("chunks", chunks == null ? List.of() : chunks);
        body.put("entities", entities == null ? List.of() : entities);
        body.put("relations", relations == null ? List.of() : relations);
        body.put("scoped", scoped);
        body.put("mode", mode == null ? "mix" : mode);
        body.put("workspace", workspace == null ? "all_topics" : workspace);
        body.put("allowed_doc_md5s", allowedDocMd5s == null ? List.of() : allowedDocMd5s);
        body.put("allowed_entity_keys", allowedEntityKeys == null ? List.of() : allowedEntityKeys);
        body.put("allowed_relation_keys", allowedRelationKeys == null ? List.of() : allowedRelationKeys);
        // 子主题 id：空串 = 本次不按子主题收窄（白名单已经是主题级的）
        body.put("sub_topic_id", subTopicId == null ? "" : subTopicId);
        // 用户可调参数：null 不传，Python 侧走默认值
        if (temperature != null) body.put("temperature", temperature);
        if (topK != null) body.put("top_k", topK);
        // 子管道要跑重排 + 生成，空闲超时下限给到 180 秒
        return streamNdjson("/llm/answer/stream", body, "问答子管道不可用", Math.max(timeoutSeconds, 180));
    }

    /**
     * 通知 llm-service 重建 BM25 倒排索引（POST /llm/bm25/reindex）。
     *
     * 触发时机：文档抽取成功后（新块已落 PG），异步重建一次，保证关键词模式能检索到新文档。
     * 为什么是异步：重建要拉语料 + 建索引，不能阻塞抽取主流程；失败也只记日志。
     */
    public void reindexBm25Async() {
        // 不订阅结果也照样发请求；成功/失败只打日志
        http.post()
                .uri("/llm/bm25/reindex")
                .retrieve()
                .bodyToMono(String.class)
                .subscribe(
                        // 成功：记录返回的索引统计，便于在日志里确认块数
                        r -> log.info("[LlmServiceClient] BM25 索引重建完成：{}", r),
                        // 失败：不影响抽取结果，只告警；下次抽取或手动重建会再触发
                        e -> log.warn("[LlmServiceClient] BM25 索引重建触发失败：{}", e.getMessage()));
    }

    // ======================= 提示词能力（文本类） =======================
    /** 按标题生成主题描述（POST /llm/prompt/description）。 */
    public String generateTopicDescription(String title, String hint) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("title", title == null ? "" : title);
        body.put("hint", hint == null ? "" : hint);
        return str(postJson("/llm/prompt/description", body), "description", "主题描述生成失败");
    }

    /** 按主题 + 子主题名生成子主题描述（POST /llm/prompt/subtopic-description）。 */
    public String generateSubTopicDescription(String topicTitle, String subtopicName, String hint) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("topic_title", topicTitle == null ? "" : topicTitle);
        body.put("subtopic_name", subtopicName == null ? "" : subtopicName);
        body.put("hint", hint == null ? "" : hint);
        return str(postJson("/llm/prompt/subtopic-description", body), "description", "子主题描述生成失败");
    }

    /**
     * 提问润色（POST /llm/prompt/rewrite-question）。
     *
     * 把口语化 / 含指代的提问改写成更适合检索的标准问句。
     * 只改措辞不回答问题——返回文本回填输入框，由用户确认后再发起检索。
     */
    public String rewriteQuestion(String question) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("question", question == null ? "" : question);
        return str(postJson("/llm/prompt/rewrite-question", body), "rewritten", "提问润色失败");
    }

    /** 实体类型清单建议（POST /llm/prompt/entity-types）。 */
    public String suggestEntityTypes(String title, String description) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("title", title == null ? "" : title);
        body.put("description", description == null ? "" : description);
        return str(postJson("/llm/prompt/entity-types", body), "guidance", "实体类型建议失败");
    }

    /**
     * 会话摘要（POST /llm/prompt/summarize）。
     *
     * @param historyText    本次要压缩的增量消息（"- role: content" 逐行）
     * @param previousSummary 上一版摘要（可空），Python 侧模板负责"合并"措辞
     */
    public String summarize(String historyText, String previousSummary) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("history", historyText == null ? "" : historyText);
        body.put("previous_summary", previousSummary == null ? "" : previousSummary);
        return str(postJson("/llm/prompt/summarize", body), "summary", "会话摘要失败");
    }

    /** 抽取提示词骨架（POST /llm/prompt/extraction/skeleton）。 */
    public String extractionSkeleton() {
        // 无请求体参数的端点：传空对象即可
        return str(postJson("/llm/prompt/extraction/skeleton", Map.of()), "template", "抽取提示词骨架获取失败");
    }

    /**
     * 渲染抽取提示词成品（POST /llm/prompt/extraction/render）。
     *
     * @param template     用户自定义模板（可空 → 用官方骨架）
     * @param title        主题名
     * @param description  主题描述
     * @param subTopics    子主题名列表
     * @param entityTypes  实体类型清单正文（可空 → 默认清单）
     * @param relationTypes 关系类型偏好（可空 → 默认）
     * @param style        抽取风格（可空 → 默认）
     * @param language     输出语言（空 → 中文）
     * @return LightRAG 可直接读取的 YAML 全文
     */
    public String renderExtraction(String template, String title, String description,
                                   List<String> subTopics, String entityTypes,
                                   String relationTypes, String style, String language) {
        // 请求体：模板 + 主题素材，全部是数据，提示词填充在 Python 侧完成
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("template", template == null ? "" : template);
        body.put("title", title == null ? "" : title);
        body.put("description", description == null ? "" : description);
        body.put("sub_topics", subTopics == null ? List.of() : subTopics);
        body.put("entity_types", entityTypes == null ? "" : entityTypes);
        body.put("relation_types", relationTypes == null ? "" : relationTypes);
        body.put("extraction_style", style == null ? "" : style);
        body.put("language", language == null ? "" : language);
        return str(postJson("/llm/prompt/extraction/render", body), "yml", "抽取提示词渲染失败");
    }

    // ======================= 提示词能力（结构化类） =======================

    /**
     * 推荐 / 补充子主题（POST /llm/prompt/suggest-subtopics）。
     *
     * @param existing 已有子主题名；非空表示"只补新增且不重叠的"
     * @param hint     用户额外提示（可空）
     */
    public SuggestSubTopicsResponse suggestSubTopics(String title, String description, int count,
                                                     List<String> existing, String hint) {
        // 请求体：主题信息 + 已有名单 + 条数 + 额外提示
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("title", title == null ? "" : title);
        body.put("description", description == null ? "" : description);
        body.put("count", count);
        body.put("existing", existing == null ? List.of() : existing);
        body.put("hint", hint == null ? "" : hint);
        try {
            // 结构化响应：Jackson 按字段名直接反序列化
            SuggestSubTopicsResponse r = http.post()
                    .uri("/llm/prompt/suggest-subtopics")
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(SuggestSubTopicsResponse.class)
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .block();
            if (r == null || r.sub_topics == null) {
                throw new ApiException(GraphQaErrorCode.LLM_UPSTREAM, "子主题推荐返回结构异常");
            }
            return r;
        } catch (ApiException e) {
            // 已带错误码，原样上抛
            throw e;
        } catch (Exception e) {
            log.error("[LlmServiceClient] suggestSubTopics 失败 title={}: {}", title, e.getMessage());
            throw classifyFailure(e, "子主题推荐失败");
        }
    }

    /**
     * 文档归到最匹配的子主题（POST /llm/prompt/classify-document）。
     *
     * @param options [{id, name, description}]，由 Java 从数据库取
     * @return 子主题 id；模型没给出有效答案时返回空串
     */
    public String classifyDocument(String filename, String content, List<Map<String, String>> options) {
        // 请求体：文档名 + 正文片段 + 候选列表
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("filename", filename == null ? "" : filename);
        body.put("content", content == null ? "" : content);
        body.put("options", options == null ? List.of() : options);
        // 空 id 是合法结果（模型没给出有效建议），所以这里不能用 str() 的"空即报错"语义
        Object v = postJson("/llm/prompt/classify-document", body).get("id");
        return v == null ? "" : String.valueOf(v).trim();
    }

    // ======================= 内部工具 =======================

    /**
     * 发一个 JSON POST 并取回 Map 响应。
     *
     * 失败不降级：把 WebClient/Reactor 异常统一翻译成 ApiException。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> postJson(String uri, Object body) {
        try {
            Map<String, Object> r = http.post()
                    .uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .block();
            // 空响应视为上游故障：不能拿 null 当"成功但没内容"
            if (r == null) {
                throw new ApiException(GraphQaErrorCode.LLM_UPSTREAM, "llm-service 返回空响应: " + uri);
            }
            return r;
        } catch (ApiException e) {
            // 已带错误码，原样上抛
            throw e;
        } catch (Exception e) {
            // 记原始异常便于回查上游到底回了什么
            log.error("[LlmServiceClient] 请求 {} 失败: {}", uri, e.getMessage());
            // 401/403 → Key 失效；429 → 额度限流；其余 → 上游不可用
            throw classifyFailure(e, "AI 服务不可用");
        }
    }

    /**
     * 发一个 JSON POST 并取回 NDJSON 行流。
     *
     * @param idleSeconds 空闲超时（两行数据之间最长等待）
     */
    private Flux<String> streamNdjson(String uri, Object body, String prefix) {
        return streamNdjson(uri, body, prefix, timeoutSeconds);
    }

    private Flux<String> streamNdjson(String uri, Object body, String prefix, int idleSeconds) {
        return http.post()
                .uri(uri)
                // 显式声明请求体是 JSON：不写 Content-Type 时 FastAPI 可能按表单解析而直接 422
                .contentType(MediaType.APPLICATION_JSON)
                // 声明可接收 NDJSON（同时接受普通 JSON）
                .accept(MediaType.APPLICATION_NDJSON, MediaType.APPLICATION_JSON)
                .bodyValue(body)
                // 发出请求并切到响应阶段；4xx/5xx 在这里抛 WebClientResponseException
                .retrieve()
                // 取原始字节流：用 String 解码器会等响应结束才吐出，流式效果会消失
                .bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class)
                // 按换行切出完整 NDJSON 行，被网络拆开的半行留到下一帧拼接
                .transform(LlmServiceClient::splitLines)
                // 空闲超时：超过该时长一行数据都没来就判失败
                .timeout(Duration.ofSeconds(idleSeconds))
                // 统一错误映射：401/403 → Key 失效，429 → 额度限流，其余 → 上游不可用
                .onErrorMap(e -> classifyFailure(e, prefix));
    }

    /** 从宽松 Map 里取字符串字段；缺失/空白时抛错。 */
    private String str(Map<String, Object> m, String key, String what) {
        Object v = m == null ? null : m.get(key);
        String s = v == null ? "" : String.valueOf(v);
        // 空值说明上游没按契约返回，属于故障而不是"没有内容"
        if (s.isBlank()) {
            throw new ApiException(GraphQaErrorCode.LLM_UPSTREAM, what + "：响应缺少 " + key);
        }
        return s;
    }

    /** 把前端历史（role + text）转成 llm-service 的 role + content。 */
    private List<Map<String, Object>> toHistory(List<Map<String, String>> history) {
        List<Map<String, Object>> hist = new java.util.ArrayList<>();
        if (history == null) return hist;
        for (Map<String, String> m : history) {
            // 前端字段名是 text，Python 侧统一用 content
            String text = m.getOrDefault("text", "");
            if (text == null || text.isBlank()) continue;
            Map<String, Object> e = new java.util.LinkedHashMap<>();
            e.put("role", m.getOrDefault("role", "user"));
            e.put("content", text);
            hist.add(e);
        }
        return hist;
    }

    /**
     * 把 WebClient / Reactor 异常翻译成可指导用户的错误码。
     */
    private ApiException classifyFailure(Throwable e, String prefix) {
        // 已经是业务异常：不再二次包装
        if (e instanceof ApiException) return (ApiException) e;
        // 从最外层异常开始逐层往里挖状态码，Reactor 常把真正的 HTTP 异常包 2~3 层
        int status = 0;
        Throwable t = e;
        while (t != null) {
            if (t instanceof org.springframework.web.reactive.function.client.WebClientResponseException) {
                status = ((org.springframework.web.reactive.function.client.WebClientResponseException) t)
                        .getStatusCode().value();
                break;
            }
            t = t.getCause();
        }
        // 401/403 说明密钥问题：重试没有意义，必须管理员改配置
        if (status == 401 || status == 403) {
            return new ApiException(GraphQaErrorCode.LLM_AUTH_FAILED, prefix + "：上游 401/403");
        }
        // 429 说明被限流或额度耗尽：稍后重试可能恢复
        if (status == 429) {
            return new ApiException(GraphQaErrorCode.LLM_QUOTA_EXCEEDED, prefix + "：上游 429");
        }
        // 其它情况（超时、连接失败、5xx）统一归为上游故障
        return new ApiException(GraphQaErrorCode.LLM_UPSTREAM,
                prefix + ": " + (e.getMessage() == null ? "unknown" : e.getMessage()));
    }

    /**
     * NDJSON 行切分：跨网络 chunk 的半行会缓存到下一帧补齐。
     */
    private static Flux<String> splitLines(Flux<org.springframework.core.io.buffer.DataBuffer> bufFlux) {
        // 跨帧字节缓冲区：必须先按字节拼，再按行解码。
        // 如果对每个 DataBuffer 单独 new String(bytes, UTF_8)，一个 3 字节的中文字符
        // 被网络拆到两个 chunk 时，两半都会解码成 U+FFFD（界面上的 � 方块）。
        final java.io.ByteArrayOutputStream pending = new java.io.ByteArrayOutputStream();
        return bufFlux.<String>handle((buf, sink) -> {
            byte[] bytes = new byte[buf.readableByteCount()];
            buf.read(bytes);
            // pooled allocator 必须显式释放，否则长回答会把直接内存吃光
            org.springframework.core.io.buffer.DataBufferUtils.release(buf);
            // 先累积字节，保证多字节字符完整后再解码
            pending.write(bytes, 0, bytes.length);

            byte[] all = pending.toByteArray();
            int start = 0;
            for (int i = 0; i < all.length; i++) {
                // 只按 ASCII 换行符切分：\n 不会出现在 UTF-8 多字节序列内部
                if (all[i] != '\n') continue;
                // 到这里才把一整行字节解码成字符串，跨帧的中文不会再被截断
                String line = new String(all, start, i - start, java.nio.charset.StandardCharsets.UTF_8)
                        .replace("\r", "").trim();
                start = i + 1;
                // 空行不向下游发事件
                if (!line.isEmpty()) sink.next(line);
            }
            // 把没凑成整行的尾部字节留到下一帧
            pending.reset();
            if (start < all.length) pending.write(all, start, all.length - start);
        }).concatWith(Flux.defer(() -> {
            // 末帧可能不带换行符：流结束时把残留补齐
            String rest = new String(pending.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).trim();
            pending.reset();
            return rest.isEmpty() ? Flux.empty() : Flux.just(rest);
        }));
    }
}
