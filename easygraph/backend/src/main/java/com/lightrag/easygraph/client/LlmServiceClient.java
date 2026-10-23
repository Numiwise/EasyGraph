// 包声明：放 client 层，业务层只依赖本类的语义方法，不关心 HTTP 细节
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * LlmServiceClient —— Java 壳与 llm-service（FastAPI）的 HTTP 胶水
 * ============================================================================
 *
 * 一句话：壳通过它把"需要 LLM 的事"交给 Python 服务去做，壳自己不直连模型。
 *
 * 为什么要这样分层？
 *   直连模型（原来的 LlmClient → langchain4j）有两个问题：
 *     1. 逻辑分裂—— "润色描述""拆子主题""生成提示词""重排""生成答案"
 *        这些都是 LLM 编排，散在Java 里会让编排逻辑到处蔓延；
 *     2. 不可观测 —— Python 侧的耗时与报错看不到，排查只能翻容器日志。
 *   交给 llm-service 之后：
 *     - 编排集中在 Python（langgraph 工作流），壳只负责业务与数据；
 *     - Python 侧的日志能通过 /admin/log/ingest 回流到运营日志面板。
 *
 * 端点清单（llm-service）：
 *   GET  /llm                      健康检查（壳启动探活用）
 *   POST /llm/prompt/polish        润色主题/子主题描述
 *   POST /llm/prompt/suggest-subtopics  推荐子主题
 *   POST /llm/prompt/preview       预览抽取提示词 yml
 *   POST /llm/chat/stream          问答（NDJSON 流）
 *   POST /llm/extract              抽取（同步）
 *
 * 失败策略：所有方法都不抛异常给调用方，而是返回 null / 空结果并记 warn。
 *   理由：LLM 挂了不应该让"上传文档"这种关键路径整体失败——
 *   抽取用的是 LightRAG 内部的 LLM 调用，与本client 无关。
 *
 * 超时：默认 120 秒。LLM 推理本来就慢，尤其是拆子主题要生成较长 JSON。
 *
 * ============================================================================
 */

// ObjectMapper：Jackson 的核心类，当前作为预留的手工 JSON 解析工具
import com.fasterxml.jackson.databind.ObjectMapper;
// HealthResponse：/llm 健康检查的响应 DTO（status 字段标识 ok / degraded）
import com.lightrag.easygraph.client.llm.HealthResponse;
// PolishRequest：润色接口的请求体 DTO，字段名必须与 FastAPI 的模型对齐
import com.lightrag.easygraph.client.llm.PolishRequest;
// PolishResponse：润色接口的响应 DTO，只有一个 description 字段
import com.lightrag.easygraph.client.llm.PolishResponse;
// PromptPreviewRequest：提示词预览请求体，字段为 public 的 snake_case，靠 Jackson 直接序列化
import com.lightrag.easygraph.client.llm.PromptPreviewRequest;
// PromptPreviewResponse：提示词预览响应，含 yml 文本与摘要
import com.lightrag.easygraph.client.llm.PromptPreviewResponse;
// SuggestSubTopicsRequest：子主题推荐请求体（标题/描述/期望条数）
import com.lightrag.easygraph.client.llm.SuggestSubTopicsRequest;
// SuggestSubTopicsResponse：子主题推荐响应，含 sub_topics 列表与主题徽标
import com.lightrag.easygraph.client.llm.SuggestSubTopicsResponse;
// 错误码：重排/生成失败要抛带错误码的 ApiException（不降级）
import com.lightrag.easygraph.error.ApiException;
// GraphQaErrorCode：问答链路的错误码枚举，LLM_UPSTREAM 表示上游 AI 服务不可用
import com.lightrag.easygraph.error.GraphQaErrorCode;

// Logger：SLF4J 日志门面，所有调用失败都按统一前缀记录，便于检索
import org.slf4j.Logger;
// LoggerFactory：按类名创建 Logger，日志自带来源定位
import org.slf4j.LoggerFactory;
// Value：把 lightrag.llm-service.* 配置注入构造器参数，无需额外配置文件
import org.springframework.beans.factory.annotation.Value;
// MediaType：HTTP 媒体类型常量，声明请求发 JSON、响应收 NDJSON
import org.springframework.http.MediaType;
// Component：把本类注册成 Spring bean，供 Controller / Service 注入
import org.springframework.stereotype.Component;
// WebClient：Spring WebFlux 的响应式 HTTP 客户端，用声明式链式 API 发请求
import org.springframework.web.reactive.function.client.WebClient;
// Flux：流式生成返回行流（NDJSON）
import reactor.core.publisher.Flux;

// PostConstruct：标记容器装配完成后的初始化回调
import jakarta.annotation.PostConstruct;
// Duration：超时参数的时间类型，timeout() 需要它
import java.time.Duration;
// List：子主题名列表、候选 chunk 列表等集合参数类型
import java.util.List;
// Map：抽取结果与问答请求体的通用容器类型
import java.util.Map;

/**
 * llm-service 客户端。
 */
@Component
// llm-service 客户端：壳里所有"要 LLM 动脑"的编排（润色/推荐/预览/流式问答）都转发给 Python 服务
public class LlmServiceClient {

    // 日志句柄：请求失败、启动配置都打在这里；LLM 链路出问题先搜这个前缀
    private static final Logger log = LoggerFactory.getLogger(LlmServiceClient.class);

    // llm-service 的地址（lightrag.llm-service.base-url，默认 http://llm-service:8000）：所有 HTTP 请求都拼在它后面
    private final String baseUrl;
    // 单次请求超时秒数（lightrag.llm-service.timeout-seconds，默认 120）：LLM 推理慢，给短了容易误杀正常请求
    private final int timeoutSeconds;
    // WebClient 实例：构造器里按 baseUrl 建好，之后 health/润色/拆子主题等所有请求都复用它
    private final WebClient http;
    // Jackson 工具（预留：后续若要手动解析 llm-service 返回的 JSON 再用，目前反序列化由 WebClient 内部完成）
    private final ObjectMapper mapper = new ObjectMapper();

    // 构造器注入：@Value 直接从配置解析 baseUrl 与超时，bean 创建后所有依赖即就绪
    public LlmServiceClient(@Value("${lightrag.llm-service.base-url:http://llm-service:8000}") String baseUrl,
                            // 超时秒数（lightrag.llm-service.timeout-seconds）：拆子主题要生成较长 JSON，给短了会半路断开
                            @Value("${lightrag.llm-service.timeout-seconds:120}") int timeoutSeconds) {
        // 记下服务地址与超时配置，供每个请求方法复用
        this.baseUrl = baseUrl;
        // 保存超时值：后面每个请求都按它设 timeout，避免各方法各写一个魔数
        this.timeoutSeconds = timeoutSeconds;
        // 按 baseUrl 建 WebClient：builder 先设默认地址再 build，后续请求只写相对路径即可
        this.http = WebClient.builder()
                // 统一前缀：所有端点（/llm、/llm/prompt/*）都相对它拼接
                .baseUrl(baseUrl)
                // 构建出可复用的客户端，内部复用连接池
                .build();
    // 构造器结束
    }

    // 容器装配完成的回调：不连远端，只做配置回显，避免启动被 llm-service 拖慢
    @PostConstruct
    // 启动时打一行配置日志：连错地址或超时给错，是这类客户端最常见的线上问题
    public void init() {
        // Bean 装配完成后打印生效配置，启动日志里能确认连的是哪个 llm-service、超时多少
        log.info("[LlmServiceClient] 初始化 baseUrl={} timeout={}s", baseUrl, timeoutSeconds);
    // init 方法结束
    }

    /**
     * 健康检查。llm-service 的健康路由是 GET /llm（prefix=/llm + 空路径）。
     *
     * status="ok" 当且仅当它自己的 LLM 与 LightRAG 都就绪，否则返回 "degraded"。
     *
     * @return null 表示服务不可达或返回异常
     */
    public HealthResponse health() {
        // 健康检查失败必须返回 null 而不是抛异常：否则一个探针就能把调用方打崩
        try {
            // WebFlux 声明式请求链：GET → 绑定 URI（相对路径拼到 baseUrl 后）
            HealthResponse r = http.get()
                    // llm-service 健康路由（prefix=/llm + 空路径）
                    .uri("/llm")
                    // 拿到响应体提取器；4xx/5xx 会在此抛 WebClientResponseException
                    .retrieve()
                    // Jackson 把 JSON body 反序列化为 HealthResponse
                    .bodyToMono(HealthResponse.class)
                    // 超时保护：超时抛 TimeoutException（llm-service 冷启动可能很慢）
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    // 阻塞等待结果——本壳是 Spring MVC 线程模型，block() 安全
                    .block();
            // 正常返回：status 字段可能是 "ok" 或 "degraded"
            return r;
        // 连接拒绝/超时/反序列化失败都落到这里
        } catch (Exception e) {
            // 连接拒绝/超时/反序列化失败都落这里：只 warn 不抛，探活失败不应打崩调用方
            log.warn("[LlmServiceClient] health 失败: {}", e.getMessage());
            // null 约定为"服务不可达"
            return null;
        // catch 块结束
        }
    // health 方法结束
    }

    /** 连通性判断（HealthController 用）。 */
    public boolean ping() {
        // ping 会被健康检查频繁调用：失败不打日志、不抛异常，只回 false
        try {
            // 与 health() 同一路由，但反序列化成宽松的 Map，避免 DTO 结构变动导致 ping 误报失败
            Map<?, ?> root = http.get().uri("/llm").retrieve().bodyToMono(Map.class).block();
            // 只要能拿到非空响应且带 status 字段就算通；拿不到（null）则视为不通
            return root != null && root.get("status") != null;
        // 连接拒绝/超时都按"不通"处理
        } catch (Exception e) {
            // 任何异常（连接拒绝/超时）→ 直接判不通，ping 不打日志（会被健康检查频繁调用）
            return false;
        // catch 块结束
        }
    // ping 方法结束
    }

    /**
     * 润色描述（POST /llm/prompt/polish）。
     *
     * @param title    主题/子主题标题
     * @param userDesc 用户原始描述
     * @return 润色后的描述；失败返回 null
     */
    public String polishDescription(String title, String userDesc) {
        // 润色是可选增强：失败只能返回 null 让前端回退原文，绝不能中断建主题流程
        try {
            // POST 链：先绑定端点 URI，bodyValue() 用 Jackson 序列化 PolishRequest 为 JSON 请求体
            PolishResponse r = http.post()
                    // 润色端点，Python 侧跑 LLM 编排
                    .uri("/llm/prompt/polish")
                    // title/userDesc 打包为请求体（字段名需与 FastAPI 模型一致）
                    .bodyValue(new PolishRequest(title, userDesc))
                    // 4xx/5xx 在此抛异常（如 Python 侧 500）
                    .retrieve()
                    // JSON → PolishResponse（只有 description 一个字段）
                    .bodyToMono(PolishResponse.class)
                    // LLM 推理慢，给足 120s 默认值
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    // 同步等待
                    .block();
            // 返回值兜底：null / 空描述都统一返回 null，调用方用它决定是否保留用户原描述
            return (r == null || r.description == null || r.description.isBlank())
                    // 有内容才返回，空白描述对前端没有意义
                    ? null : r.description;
        // Python 侧 5xx / 超时 / 网络故障都落这里
        } catch (Exception e) {
            // 失败策略：润色属于锦上添花，失败不抛异常，返回 null 让前端回退显示原文
            log.warn("[LlmServiceClient] polishDescription 失败 title={}: {}", title, e.getMessage());
            // null = 没润色成功，调用方沿用用户原始输入
            return null;
        // catch 块结束
        }
    // polishDescription 方法结束
    }

    /**
     * 推荐子主题（POST /llm/prompt/suggest-subtopics）。
     *
     * @return 完整响应（sub_topics 列表 + topic_icon 主题徽标）；失败返回 null，
     *         调用方用 null 判断"llm-service 这条路没走通"，切直连回退
     */
    public SuggestSubTopicsResponse suggestSubTopics(String title, String description, int count) {
        // 推荐失败返回 null：调用方据此切到直连 LLM 的回退通道，而不是给用户报错
        try {
            // POST 链：把 title/description/期望数量交给 Python 侧让 LLM 生成推荐
            SuggestSubTopicsResponse r = http.post()
                    // 子主题推荐端点，Python 侧会约束返回 JSON 结构
                    .uri("/llm/prompt/suggest-subtopics")
                    // 请求体：主题标题、描述、期望条数（字段名需与 FastAPI 模型一致）
                    .bodyValue(new SuggestSubTopicsRequest(title, description, count))
                    // 非 2xx 抛 WebClientResponseException
                    .retrieve()
                    // JSON → 响应 DTO（含 sub_topics + topic_icon）
                    .bodyToMono(SuggestSubTopicsResponse.class)
                    // 生成较长 JSON 耗时最长，超时上限取全局配置
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    // 同步等待整份推荐结果：前端一次要渲染全部子主题
                    .block();
            // 兜底：响应为空或 sub_topics 缺字段时视为失败（返回 null 让上层走回退）
            return (r == null || r.sub_topics == null) ? null : r;
        // LLM 超时/限流/Python 侧异常都落这里
        } catch (Exception e) {
            // 失败策略：推荐子主题是辅助功能，失败返回 null，上层切直连回退通道
            log.warn("[LlmServiceClient] suggestSubTopics 失败 title={}: {}", title, e.getMessage());
            // null = 这条路没走通，上层改用兜底推荐
            return null;
        // catch 块结束
        }
    // suggestSubTopics 方法结束
    }

    /**
     * 预览抽取提示词（POST /llm/prompt/preview）。
     *
     * @param subTopicNames 子主题名列表，用来生成更贴合的实体类型
     * @return {yml 文本, 摘要}；失败时 yml 为空串
     */
    public PromptPreviewResponse previewPrompt(String title, String description, List<String> subTopicNames) {
        // 预览失败返回 null：控制器转成友好提示，而不是把 Python 侧堆栈抛给前端
        try {
            // 手动装配请求体（此 DTO 字段是 public 的 snake_case，直接赋值而非构造器）
            PromptPreviewRequest req = new PromptPreviewRequest();
            // 主题标题：提示词里作为 graph 视角
            req.title = title;
            // 主题描述：限定抽取范围
            req.description = description;
            // null 兜底为空列表，避免 JSON 序列化 NPE
            req.sub_topic_names = subTopicNames == null ? List.of() : subTopicNames;
            // POST 预览端点：只生成 yml 文本不落库，同步拿结果（前端预览是同步请求）
            return http.post()
                    // 提示词预览端点：Python 侧拼好 prompt yml 直接回文本
                    .uri("/llm/prompt/preview")
                    // 序列化为 JSON 请求体
                    .bodyValue(req)
                    // 非 2xx 在这里抛异常
                    .retrieve()
                    // JSON → {yml, summary}
                    .bodyToMono(PromptPreviewResponse.class)
                    // 超时保护
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    // 同步等结果：预览按钮点下去要马上看到 yml
                    .block();
        // 超时/Python 侧 500/返回结构不符都落这里
        } catch (Exception e) {
            // 失败策略：预览失败返回 null，控制器应转成 502/友好提示而非 500 堆栈
            log.warn("[LlmServiceClient] previewPrompt 失败 title={}: {}", title, e.getMessage());
            // null 由控制器翻译成"提示词生成失败，请稍后重试"
            return null;
        // catch 块结束
        }
    // previewPrompt 方法结束
    }

    /**
     * 抽取（POST /llm/extract）—— 同步版。
     *
     * 注意：当前壳的抽取链路走的是LightRAG 自己的 /documents/upload
     *（由 LightRAG 内部调 LLM），还没有切到这条端点。
     * 保留本方法是为了后续把抽取也收归 llm-service 时有现成入口。
     *
     * @return 抽取结果 map（entities/relations/chunks）；失败返回 null
     */
    public Map<String, Object> extract(String topicId, String text, String filename) {
        // 预留入口：当前主链路不走这里，失败只能返回 null，绝不能影响上传/抽取
        try {
            // 请求体：三个入参都做 null 兜底为空串（Map.of 不允许 null 值，会直接 NPE）
            Map<String, Object> body = Map.of(
                    // 归属主题，Python 侧用于打标/隔离
                    "topic_id", topicId == null ? "" : topicId,
                    // 待抽取原文
                    "text", text == null ? "" : text,
                    // 文件名：辅助 Python 侧溯源
                    "filename", filename == null ? "" : filename);
            // POST 同步抽取端点（当前链路未启用，预留）
            return http.post()
                    // 同步抽取端点：Python 侧跑实体/关系抽取后一次性返回结果
                    .uri("/llm/extract")
                    // 请求体（topic_id / text / filename）
                    .bodyValue(body)
                    // 非 2xx 在这里抛异常
                    .retrieve()
                    // 响应结构宽松（entities/relations/chunks），用 Map 接
                    .bodyToMono(Map.class)
                    // 长文本抽取耗时可能极大
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    // 同步等完整结果：抽取没有流式需求
                    .block();
        // 超时/上游报错/返回结构异常都落这里
        } catch (Exception e) {
            // 失败策略：当前主链路走 LightRAG 抽取，此入口失败返回 null 不影响主流程
            log.warn("[LlmServiceClient] extract 失败: {}", e.getMessage());
            // null 让调用方跳过这条预留通道
            return null;
        // catch 块结束
        }
    // extract 方法结束
    }

    /** 取出 baseUrl（诊断端点用）。 */
    public String baseUrl() {
        // 把注入的地址回给诊断端点，界面上直接显示"当前连的是哪个 llm-service"
        return baseUrl;
    // baseUrl 方法结束
    }

    // =================== 问答编排：重排 + 生成（壳主控，llm-service 只做能力） ===================

    /**
     * 重排（POST /llm/rerank）。
     *
     * 与旧降级策略的关键区别：**失败直接抛 ApiException，不降级**。
     * 用户明确要求 llm-service 不可用时前后端一起报错，而不是悄悄用原序答案。
     *
     * @param query  用户问题
     * @param chunks 已做主题过滤的候选（字段兼容 chunk_id/id、content/text）
     * @param topK   最终保留条数；<=0 表示用 llm-service 的配置默认值
     * @return 重排后的 chunk（保留 llm-service 回填的 score / rerank_score）
     */
    @SuppressWarnings("unchecked")
    // 重排入口：把候选 chunk 交给 llm-service 重新打分排序，返回按相关性排好的列表
    public List<Map<String, Object>> rerank(String query, List<Map<String, Object>> chunks, int topK) {
        // 空候选无需调用：直接返回，避免一次无意义的网络往返
        if (chunks == null || chunks.isEmpty()) return List.of();
        // 只传 rerank 需要的两个字段，减少请求体（正文可能很长）
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        // 逐条精简候选：只保留标识与正文，长文档不必整包发给 Python 侧
        for (Map<String, Object> c : chunks) {
            // 单条候选的请求结构，用 LinkedHashMap 保持字段顺序稳定
            Map<String, Object> it = new java.util.LinkedHashMap<>();
            // 兼容两种主键字段名：优先 chunk_id，取不到再退回 id
            it.put("chunk_id", strOf(c, "chunk_id", "id"));
            // 兼容两种正文字段名：优先 content，取不到再退回 text
            it.put("content", strOf(c, "content", "text"));
            // 加入批量列表，组成 chunks 数组
            items.add(it);
        // 候选精简循环结束
        }
        // 请求体容器：query + chunks + 可选 top_k
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        // 用户原始问题：重排模型据此判断哪段内容更相关
        body.put("query", query);
        // 待排序的候选数组
        body.put("chunks", items);
        // top_k 只在调用方显式给出正数时才传，否则用服务端默认值
        if (topK > 0) body.put("top_k", topK);

        // 与其它方法不同：失败要抛错而不是降级，用户要求前后端一起暴露 AI 服务故障
        try {
            // POST /llm/rerank 同步调用：block() 拿完整重排结果
            Map resp = http.post()
                    // 重排端点，Python 侧加载 rerank 模型做精排
                    .uri("/llm/rerank")
                    // JSON 请求体（query/chunks/top_k）
                    .bodyValue(body)
                    // 非 2xx 抛异常
                    .retrieve()
                    // 响应结构宽松，用 Map 逐层取
                    .bodyToMono(Map.class)
                    // 精排模型耗时较长，超时取全局配置
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    // 阻塞等待结果，问答链路是同步控制器
                    .block();
            // 重排结果放在 chunks 字段里，取不到就当作结构异常
            Object list = resp == null ? null : resp.get("chunks");
            // 结构不符视为上游故障：不能拿空列表当"没有证据"糊弄过去
            if (!(list instanceof List)) {
                // 抛带错误码的异常，控制器统一转成"AI 服务不可用"
                throw new ApiException(GraphQaErrorCode.LLM_UPSTREAM, "rerank 返回结构异常");
            // 结构校验结束
            }
            // 结果容器：逐条转成 Map 后返回，保持原有 score 字段
            List<Map<String, Object>> out = new java.util.ArrayList<>();
            // 遍历上游返回的数组，逐条做类型收敛
            for (Object o : (List<Object>) list) {
                // 只接受 Map 形态的条目，其它类型直接丢弃，避免后续强转崩溃
                if (o instanceof Map) out.add((Map<String, Object>) o);
            // 结果收敛循环结束
            }
            // 把重排后的列表交给问答编排继续拼上下文
            return out;
        // 先单独捕获业务异常：错误码已经明确，原样向上抛
        } catch (ApiException e) {
            // 已带错误码，原样上抛
            throw e;
        // 其它异常（超时/连接失败/5xx/401）统一按状态码分类
        } catch (Exception e) {
            // 先把原始异常打到服务端日志，便于回查上游到底回了什么
            log.error("[LlmServiceClient] rerank 失败: {}", e.getMessage());
            // 401/403 → Key 失效；429 → 额度限流；其余 → 上游不可用
            throw classifyFailure(e, "重排服务不可用");
        // catch 块结束
        }
    // rerank 方法结束
    }

    /**
     * 流式生成（POST /llm/generate/stream）。
     *
     * 返回 NDJSON 行流，由 ChatController 解析成 SSE delta 帧。
     * 失败同样直接抛错（不降级为"壳自己生成"），与用户要求一致。
     *
     * @param system   壳渲染好的完整 system prompt
     * @param question 用户问题
     * @param history  多轮历史（role + text，字段名与 ConversationService 一致）
     */
    // 流式生成入口：返回 Flux 行流，调用方订阅后逐行转发给前端，无需等整段回答生成完
    public Flux<String> generateStream(String system, String question, List<Map<String, String>> history) {
        // 请求体容器：system / question / history 三段
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        // 系统提示词：null 兜底成空串，避免 JSON 里出现 null
        body.put("system", system == null ? "" : system);
        // 用户问题：同样做 null 兜底
        body.put("question", question == null ? "" : question);
        // 历史转成 llm-service 认识的 role/content
        List<Map<String, Object>> hist = new java.util.ArrayList<>();
        // 没有历史就直接跳过转换，保持请求体最小
        if (history != null) {
            // 逐轮搬运历史消息，兼容前端字段名 role + text
            for (Map<String, String> m : history) {
                // 取本轮正文，缺失时用空串兜底
                String text = m.getOrDefault("text", "");
                // 空正文的轮次直接跳过，避免污染上下文
                if (text == null || text.isBlank()) continue;
                // 单轮历史的结构：role + content
                Map<String, Object> e = new java.util.LinkedHashMap<>();
                // 角色默认 user，保证上游能正确区分对话双方
                e.put("role", m.getOrDefault("role", "user"));
                // 本轮正文内容
                e.put("content", text);
                // 加入历史数组
                hist.add(e);
            // 历史遍历结束
            }
        // 历史存在性判断结束
        }
        // 把整理好的历史挂到请求体
        body.put("history", hist);

        // 发起流式请求：返回的 Flux 在订阅时才真正建立连接并逐帧拉取数据
        return http.post()
                // 生成端点，Python 侧以 NDJSON 逐行推送 token
                .uri("/llm/generate/stream")
                // 请求体是 JSON，必须显式声明 Content-Type
                .contentType(MediaType.APPLICATION_JSON)
                // 声明接收 NDJSON：响应是逐行 JSON
                .accept(MediaType.APPLICATION_NDJSON, MediaType.APPLICATION_JSON)
                // 序列化请求体（system/question/history）
                .bodyValue(body)
                // 非 2xx 在这里抛异常
                .retrieve()
                // 拿原始字节流，按换行切帧（String 解码器会把整个响应当成一个元素）
                .bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class)
                // 交给 splitLines 做跨帧缓冲的行切分，输出干净的 JSON 行
                .transform(LlmServiceClient::splitLines)
                // 整条流的空闲超时：超过该时长没有任何数据即判失败
                .timeout(Duration.ofSeconds(timeoutSeconds))
                // 错误映射：401/403 → Key 失效，429 → 额度限流，其余 → 上游不可用
                .onErrorMap(e -> classifyFailure(e, "生成服务不可用"));
    // generateStream 方法结束
    }

    /**
     * 问答子管道（POST /llm/answer/stream）—— llm-service 的 langgraph 工作流。
     *
     * 职责边界（与用户确认）：
     *   - Java（总管道）：LightRAG 召回 + 主题范围解析 + 会话/落库/可观测；
     *   - llm-service（子管道）：过滤 → 合并 → 重排 → 拼提示词 → 流式生成。
     *
     * 帧协议（NDJSON）：stage / references / evidence / delta / error / stream_end。
     *
     * @return 逐行 NDJSON；失败抛 ApiException(LLM_UPSTREAM)，不降级
     */
    public Flux<String> answerStream(String question, String systemTemplate,
                                     // 历史轮次（role + text）：由会话服务整理后传入，null 表示首轮提问
                                     List<Map<String, String>> history,
                                     // 主题过滤后的候选片段：Java 只粗筛，精排与合并交给 Python 子管道
                                     List<Map<String, Object>> chunks,
                                     // 主题过滤后的实体：Python 侧据白名单再校验一次，防止串主题
                                     List<Map<String, Object>> entities,
                                     // 主题过滤后的关系：同上，作为图证据送进提示词
                                     List<Map<String, Object>> relations,
                                     // 是否处于"主题范围"模式：true 时 Python 侧只认白名单里的证据
                                     boolean scoped,
                                     // 允许引用的文档 md5 白名单：null 由下面兜底成空列表
                                     java.util.Set<String> allowedDocMd5s,
                                     // 允许引用的实体键白名单：主题过滤的最终依据
                                     java.util.Set<String> allowedEntityKeys,
                                     // 允许引用的关系键白名单：主题过滤的最终依据
                                     java.util.Set<String> allowedRelationKeys) {
        // 请求体容器：字段名必须与 FastAPI 模型对齐；LinkedHashMap 保证顺序，排查抓包时更好读
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        // 用户问题：null 兜底成空串，否则 JSON 里会出现 null，Python 侧拼提示词时会变成字符串 "None"
        body.put("question", question == null ? "" : question);
        // 系统提示词模板：已注入主题与问题的骨架，证据占位符留给 Python 子管道重排后再填
        body.put("system_template", systemTemplate == null ? "" : systemTemplate);
        // 历史转换结果的容器：统一成 llm-service 认识的 role / content 结构
        List<Map<String, Object>> hist = new java.util.ArrayList<>();
        // 只有调用方真的带历史才做转换，保持请求体最小、也省一次遍历
        if (history != null) {
            // 逐轮搬运历史消息；前端的字段名是 text，这里要改成 Python 侧的 content
            for (Map<String, String> m : history) {
                // 取本轮正文，缺字段时用空串兜底，避免 NPE
                String text = m.getOrDefault("text", "");
                // 空正文的轮次直接跳过：空白消息进了上下文会让模型抓不到重点
                if (text == null || text.isBlank()) continue;
                // 单轮历史的结构容器，用 LinkedHashMap 保证 role 在 content 之前
                Map<String, Object> e = new java.util.LinkedHashMap<>();
                // 角色默认 user：前端偶尔不传 role，默认成提问方最安全
                e.put("role", m.getOrDefault("role", "user"));
                // 本轮正文内容，顺序与对话时间一致
                e.put("content", text);
                // 加入历史数组，最终整体挂到请求体的 history 字段
                hist.add(e);
            // for (逐条历史) 结束：历史数组已装满
            }
        // if (history 非空) 结束：无历史时 hist 保持空列表
        }
        // 挂上历史：没有历史时是空数组而不是 null，Python 侧可以无脑遍历
        body.put("history", hist);
        // 候选片段：null 兜底成空列表，避免序列化出 null 让 Python 侧判空逻辑走偏
        body.put("chunks", chunks == null ? List.of() : chunks);
        // 实体：同上；空列表表示这次没有可用的图证据
        body.put("entities", entities == null ? List.of() : entities);
        // 关系：同上；空列表表示图结构关系不参与本次回答
        body.put("relations", relations == null ? List.of() : relations);
        // 是否主题范围模式：Python 侧据此决定"白名单外的证据一律丢弃"
        body.put("scoped", scoped);
        // 文档白名单：null 兜底空列表；scoped=false 时 Python 侧会忽略它
        body.put("allowed_doc_md5s", allowedDocMd5s == null ? List.of() : allowedDocMd5s);
        // 实体白名单：只允许这些实体进入证据表，是"不串主题"的关键约束
        body.put("allowed_entity_keys", allowedEntityKeys == null ? List.of() : allowedEntityKeys);
        // 关系白名单：只允许这些关系进入证据表，同样用于隔离主题
        body.put("allowed_relation_keys", allowedRelationKeys == null ? List.of() : allowedRelationKeys);

        // 发起流式请求：整条链只是"声明"，真正建连与逐帧拉取发生在上游订阅时
        return http.post()
                // 子管道端点：Python 侧 langgraph 依次做过滤 → 合并 → 重排 → 拼提示词 → 流式生成
                .uri("/llm/answer/stream")
                // 显式声明请求体是 JSON：不写 Content-Type 时 FastAPI 可能按表单解析而直接 422
                .contentType(MediaType.APPLICATION_JSON)
                // 声明可接收 NDJSON（同时接受 JSON）：响应是一行一个 JSON 事件帧
                .accept(MediaType.APPLICATION_NDJSON, MediaType.APPLICATION_JSON)
                // 用 Jackson 把整个请求体序列化成 JSON 字节
                .bodyValue(body)
                // 发出请求并切到响应阶段；4xx/5xx 在这里抛 WebClientResponseException
                .retrieve()
                // 取原始字节流：若用 String 解码器会等响应结束才吐出，流式效果会彻底消失
                .bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class)
                // 按换行切出完整 NDJSON 行，被网络拆开的半行由内部缓冲留到下一帧拼接
                .transform(LlmServiceClient::splitLines)
                // 空闲超时：超过该时长一行数据都没来就判失败；子管道要跑重排 + 生成，下限给到 180 秒
                .timeout(Duration.ofSeconds(Math.max(timeoutSeconds, 180)))
                // 统一错误映射：401/403 → Key 失效，429 → 额度限流，其余 → 上游不可用
                .onErrorMap(e -> classifyFailure(e, "问答子管道不可用"));
    // answerStream 方法结束
    }

    /**
     * 把 WebClient / Reactor 异常翻译成可指导用户的错误码。
     *
     * 401/403 → LLM_AUTH_FAILED（Key 失效，重试无用，必须改 .env）
     * 429     → LLM_QUOTA_EXCEEDED（额度/限流）
     * 其余    → LLM_UPSTREAM
     */
    private ApiException classifyFailure(Throwable e, String prefix) {
        // 已经是业务异常：不再二次包装
        if (e instanceof ApiException) return (ApiException) e;
        // 沿 cause 链找 WebClientResponseException（Reactor 会包一层）
        int status = 0;
        // 从最外层异常开始逐层往里挖，Reactor 常把真正的 HTTP 异常包 2~3 层
        Throwable t = e;
        // 只要还有 cause 就继续找，直到链尾
        while (t != null) {
            // 命中 WebClient 的响应异常：它身上带着上游真实状态码
            if (t instanceof org.springframework.web.reactive.function.client.WebClientResponseException) {
                // 取出 HTTP 状态码数字（如 401 / 429），后面据此分类
                status = ((org.springframework.web.reactive.function.client.WebClientResponseException) t)
                        // 续行：getStatusCode() 返回 HttpStatusCode 枚举，再取数值
                        .getStatusCode().value();
                // 找到就不再往下挖，直接跳出循环
                break;
            // if (命中 WebClientResponseException) 结束
            }
            // 本层不是目标异常，继续看它的 cause
            t = t.getCause();
        // while (沿 cause 链上溯) 结束：要么找到状态码，要么挖到最底层
        }
        // 401/403 说明密钥问题：重试没有意义，必须管理员改配置
        if (status == 401 || status == 403) {
            // 包装成"密钥无效"错误码，前端据此提示联系管理员
            return new ApiException(GraphQaErrorCode.LLM_AUTH_FAILED, prefix + "：上游 401/403");
        // if (401/403) 结束：密钥类错误不重试，直接抛给调用方
        }
        // 429 说明被限流或额度耗尽：稍后重试可能恢复
        if (status == 429) {
            // 包装成"额度/限流"错误码，前端提示稍后再试
            return new ApiException(GraphQaErrorCode.LLM_QUOTA_EXCEEDED, prefix + "：上游 429");
        // if (429) 结束：限流类错误走上面的返回，不再往下拼兜底信息
        }
        // 其它情况（超时、连接失败、5xx）统一归为上游故障，
        // 异常信息为空时补 "unknown"，避免拼出 "前缀: null"
        return new ApiException(GraphQaErrorCode.LLM_UPSTREAM,
                // 续行：拼成"前缀: 原始异常信息"，缺信息时用 unknown 占位
                prefix + ": " + (e.getMessage() == null ? "unknown" : e.getMessage()));
    // wrapError 方法结束：三种错误码已按状态码分类完毕
    }

    /** 取第一个非空字段值。 */
    private String strOf(Map<String, Object> m, String... keys) {
        // 按调用方给的字段优先级依次尝试，命中第一个非空值就返回
        for (String k : keys) {
            // 取当前候选字段的值，可能为 null
            Object v = m.get(k);
            // 只有取到值才继续判断是否为空串
            if (v != null) {
                // 统一转成字符串，兼容上游返回数字/对象等类型
                String s = String.valueOf(v);
                // 非空白即认为是有效值，立即返回
                if (!s.isBlank()) return s;
            // 非空判断结束
            }
        // 字段遍历结束
        }
        // 所有候选字段都没值，返回空串而不是 null，调用方无需再做判空
        return "";
    // strOf 方法结束
    }

    /**
     * NDJSON 行切分：跨网络 chunk 的半行会缓存到下一帧补齐。
     * 与 SingleLightragClient.splitLines 同一套实现（两处都消费 NDJSON）。
     */
    private static Flux<String> splitLines(Flux<org.springframework.core.io.buffer.DataBuffer> bufFlux) {
        // 跨帧缓冲区：一个 NDJSON 行可能被网络拆成多个 chunk，残留必须留到下一帧拼接
        final StringBuilder lineBuf = new StringBuilder();
        // handle 逐帧处理：每收到一个 DataBuffer 就尝试切出所有完整行并向下游发事件
        return bufFlux.<String>handle((buf, sink) -> {
            // 按可读字节数分配数组，避免多读或少读
            byte[] bytes = new byte[buf.readableByteCount()];
            // 把 DataBuffer 里的字节拷进数组，buf 的读指针随之前移
            buf.read(bytes);
            // pooled allocator 必须显式释放，否则长回答会把直接内存吃光
            org.springframework.core.io.buffer.DataBufferUtils.release(buf);
            // 按 UTF-8 解码并追加到缓冲区：中文字符跨帧时也不会被截断成乱码
            lineBuf.append(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            // 记录换行符位置，-1 表示当前缓冲还没有完整行
            int nl;
            // 循环切行：缓冲区里每有一个换行符就产出一条完整记录
            while ((nl = lineBuf.indexOf("\n")) != -1) {
                // 截出换行前的内容，去掉可能存在的回车并修剪首尾空白
                String line = lineBuf.substring(0, nl).replace("\r", "").trim();
                // 从缓冲区删除已消费的部分（含换行符），剩余留给下一轮
                lineBuf.delete(0, nl + 1);
                // 空行不向下游发事件，避免调用方解析到空串
                if (!line.isEmpty()) sink.next(line);
            // 切行循环结束
            }
        // concatWith 在原始流结束后追加一段收尾逻辑：把不带换行的残留发出去
        }).concatWith(Flux.defer(() -> {
            // 末帧可能不带换行符：流结束时把残留补齐
            String rest = lineBuf.toString().trim();
            // 清空缓冲，防止后续重复订阅时拿到旧数据
            lineBuf.setLength(0);
            // 有残留就补发一帧，没有则直接结束流
            return rest.isEmpty() ? Flux.empty() : Flux.just(rest);
        // 收尾逻辑 lambda 结束
        }));
    // splitLines 方法结束
    }


    /** Jackson（预留：后续若要把 llm-service 的 DTO 直接反序列化成实体类）。 */
    ObjectMapper mapper() {
        // 暴露内部 ObjectMapper 给同包调用方复用，避免各自 new 一份
        return mapper;
    // mapper 方法结束
    }
// 类体结束
}