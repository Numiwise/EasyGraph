// 包声明：client 包下的 HTTP 客户端层，负责把壳的请求翻译成各个外部服务的协议
package com.lightrag.easygraph.client;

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
 *   - LightRagClient：每个 sub_topic 一个容器，按 workspace 路由不同 baseUrl（遗留）。
 *   - 本类：单实例固定 baseUrl，请求体带 mode，符合 LightRAG 1.5.x /query/* 契约。
 *
 * 关键契约（实测 lightrag-server:9621）：
 *   POST /query/data   body={"query","mode"}  header LIGHTRAG-WORKSPACE
 *        → {"status","message","data":{"entities","relationships","chunks","references"},"metadata"}
 *   POST /query/stream body={"query","mode","stream":true}
 *        → NDJSON：首帧 {"references":[...]}，随后多个 {"response":"增量文本"}
 *
 * 错误归类（与 {@link com.lightrag.easygraph.error.GraphQaErrorCode} 对齐）：
 *   - 超时 / 网断 / 5xx   → SEARCH_TIMEOUT / SEARCH_UPSTREAM
 *   - 实体 / chunks 都空  → SEARCH_NO_HIT
 *   - LightRAG 外层 ok=false → SEARCH_UPSTREAM
 * ============================================================================
 */

// ApiException —— 壳的统一业务异常（携带错误码 + 可读消息），由全局异常处理器渲染成 JSON
import com.lightrag.easygraph.error.ApiException;
// GraphQaErrorCode —— 检索链路的错误码枚举（超时 / 上游故障 / 无命中）
import com.lightrag.easygraph.error.GraphQaErrorCode;
// Logger —— SLF4J 日志门面
import org.slf4j.Logger;
// LoggerFactory —— 按类名创建 Logger 的工厂
import org.slf4j.LoggerFactory;
// Value —— 从 application.yml / 环境变量读取配置并注入字段或参数
import org.springframework.beans.factory.annotation.Value;
// MediaType —— 预置 HTTP Content-Type / Accept 常量（JSON、NDJSON）
import org.springframework.http.MediaType;
// Component —— 标记本类为 Spring 组件，启动时自动扫描并注册为单例 Bean
import org.springframework.stereotype.Component;
// WebClient —— Spring 响应式 HTTP 客户端（非阻塞，天然支持流式响应）
import org.springframework.web.reactive.function.client.WebClient;
// Flux —— Reactor 的 0..N 元素流（流式 NDJSON 每行一个元素就靠它）
import reactor.core.publisher.Flux;
// Mono —— Reactor 的 0..1 元素流（一次同步检索的结果就是一个 Mono）
import reactor.core.publisher.Mono;

// IOException —— IO 类异常的父类型，用于把连接重置 / 断流归为上游故障
import java.io.IOException;
// ConnectException —— 连接被拒绝（端口不通、容器没起）的专用异常
import java.net.ConnectException;
// SocketTimeoutException —— Socket 读超时（连接已建立但对端迟迟不返回数据）
import java.net.SocketTimeoutException;
// TimeoutException —— JDK 通用超时异常，Reactor 超时也会以它或它的子类出现
import java.util.concurrent.TimeoutException;

// ArrayList —— 存放转换后的历史消息列表
import java.util.ArrayList;
// List —— 集合接口，方法签名对外只暴露接口而非实现
import java.util.List;

// Duration —— 给 WebClient 的 timeout() 传超时时长
import java.time.Duration;
// LinkedHashMap —— 保持插入顺序的 Map，让请求体 JSON 字段顺序稳定可读
import java.util.LinkedHashMap;
// Map —— 请求体与响应的通用键值结构
import java.util.Map;

/**
 * 单例 LightRAG HTTP 客户端。
 *
 * 只暴露两个能力：
 *   queryData(...)  —— 同步检索（拿实体 / 关系 / chunks / references）
 *   queryStream(...)—— 流式问答（NDJSON 增量答案）
 */
@Component
// 单例 LightRAG 客户端：全壳只连一个 LightRAG 实例，所有图谱问答都转发给它，路由不再按 workspace 切容器
public class SingleLightragClient {

    // 日志句柄：初始化配置、请求失败、异常归类都从这里输出，排障先看这些行
    private static final Logger log = LoggerFactory.getLogger(SingleLightragClient.class);

    /** 单例 LightRAG 的 base-url（容器内访问：http://lightrag-server:9621）。 */
    private final String baseUrl;

    /** 复用同一个 WebClient（避免每次请求重建连接池）。 */
    private final WebClient webClient;

    /**
     * 单次检索的超时时长，由 lightrag.single-timeout-seconds 决定。
     * 存成字段而不是每次拼 Duration：配置改了才能真正生效，不再是写死的 180s。
     */
    private final Duration timeout;

    /**
     * 构造器注入 base-url。
     *
     * @param baseUrl  单例 LightRAG 的地址（application.yml 的 lightrag.single-base-url）
     * @param timeoutSeconds  同步 /query/data 的超时（秒）
     */
    public SingleLightragClient(
            // LightRAG 单实例地址（lightrag.single-base-url）：所有检索/问诊请求都打到这一个容器，连错就全盘查不到
            @Value("${lightrag.single-base-url:http://lightrag-server:9621}") String baseUrl,
            // 同步检索的超时秒数（lightrag.single-timeout-seconds）：大库检索慢，给短了会把正常请求误判成超时
            @Value("${lightrag.single-timeout-seconds:180}") long timeoutSeconds) {
        // 记下地址：健康检查与启动日志要回显"当前到底连的是哪个 LightRAG"
        this.baseUrl = baseUrl;
        // 复用同一个 WebClient（内部持有 Netty 连接池）：每个请求单独 new 会反复建连，检索高峰期白白多出握手开销
        this.webClient = WebClient.builder().baseUrl(baseUrl).build();
        // 把配置里的秒数转成 Duration 存下来：下面两处 timeout 都用它，改 yml 才能真正改掉超时
        this.timeout = Duration.ofSeconds(timeoutSeconds);
        // 启动即打印生效配置：打包部署后先确认地址与超时是否符合预期，能省掉一轮排查
        log.info("[SingleLightragClient] 初始化 base-url={} timeout={}s", baseUrl, timeoutSeconds);
    // 构造器结束：baseUrl 与 WebClient 都已就绪，后续所有请求复用同一个连接池
    }

    /** 当前实例的 base-url（健康检查 / 日志用）。 */
    public String baseUrl() {
        // 把注入进来的地址原样回给调用方，供健康检查页展示"当前连的是哪个 LightRAG"
        return baseUrl;
    // 方法结束：只是读取 final 字段，不做任何网络调用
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
    // 三参入口：不带历史消息，等价于"本轮是首轮提问"，不需要指代消解
    public Mono<Map<String, Object>> queryData(String workspace, String query, String mode) {
        // 直接转给带历史的重载，history 传 null 就表示不拼 conversation_history
        return queryData(workspace, query, mode, null);
    // 方法结束：三参入口只是四参入口的语法糖，逻辑全部集中在下面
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
    // 四参入口：带多轮历史，供会话式提问使用；请求体契约是 query + mode + conversation_history
    public Mono<Map<String, Object>> queryData(String workspace, String query, String mode,
                                                // 多轮历史（每条 role/content）；null 或空表示首轮，不往请求体里拼
                                                List<Map<String, String>> conversationHistory) {
        // 请求体容器：LinkedHashMap 保持字段插入顺序，抓包/日志里看到的 JSON 字段顺序才稳定
        Map<String, Object> body = new LinkedHashMap<>();
        // 用户原话原样透传，不在 Java 侧改写：抽关键词与改写查询是 LightRAG 的职责
        body.put("query", query);
        // ===== exact = 零 LLM 检索（行业实践：精确匹配不该烧 LLM token）=====
        // 做法：
        //   1) 检索模式用 "local"（实体中心检索，最适合短句命中）
        //   2) 显式传 hl_keywords / ll_keywords —— LightRAG 契约规定：
        //      传了这俩字段就不再调 LLM 生成关键词（RateLimitError 也能工作）
        //   3) only_need_context=true —— 只要上下文，不调 LLM 生成答案
        // 壳自定义的 exact 模式（LightRAG 本身没有这个枚举），命中后下面三条一起改请求体
        boolean exact = "exact".equalsIgnoreCase(mode);
        // exact 分支：把"查原文"和"生成答案"彻底拆开，只留检索这一步
        if (exact) {
            // 用 local（实体中心检索）保证 query 全词命中；global 会走社区摘要，短句反而容易漏
            body.put("mode", "local");
            // 显式给高层关键词 → LightRAG 跳过 LLM 抽关键词（省 token、免限流），这是 exact 能"零 LLM"的关键
            body.put("hl_keywords", List.of(query));
            // 低层关键词同样给全文，两层检索都用用户原话，命中率最高
            body.put("ll_keywords", List.of(query));
            // 只要上下文不要生成答案 → 完全不调 LLM，疑问句也能当关键词查
            body.put("only_need_context", true);
        // 非 exact：恢复成正常图谱检索 + 生成，mode 按 LightRAG 枚举归一化后再写入
        } else {
            // 常规模式：把 "rag"/非法值归一化成 LightRAG 认的枚举，否则它会直接返 422
            body.put("mode", normalizeMode(mode));
        // if/else 结束：exact 与普通模式二选一，请求体的 mode 至此已确定
        }
        // 只有真带了历史才拼这一项：首轮请求体更小，也不会让 LightRAG 拿空历史做无意义的指代消解
        if (conversationHistory != null && !conversationHistory.isEmpty()) {
            // 转换后的历史列表（LightRAG 期望的字段名是 role / content）
            List<Map<String, Object>> hist = new ArrayList<>();
            // 逐条把前端消息改写成 LightRAG 的消息结构
            for (Map<String, String> m : conversationHistory) {
                // 一条历史消息：只有 role 和 content 两个字段
                Map<String, Object> e = new LinkedHashMap<>();
                // 角色缺省按 user 处理：前端字段是 text，且历史里偶尔缺 role，缺了 LightRAG 会解析失败
                e.put("role", m.getOrDefault("role", "user"));
                // 消息正文：前端叫 text，LightRAG 要 content；空串兜底防 NPE
                e.put("content", m.getOrDefault("text", ""));
                // 收进历史列表，保持前端传进来的先后顺序
                hist.add(e);
            // for 结束：所有历史消息都已完成字段改写
            }
            // 多轮记忆：LightRAG 用它把"它/这个"这类指代还原成上一轮的主体
            body.put("conversation_history", hist);
        // if 结束：无历史时请求体不出现该字段，LightRAG 按首轮提问处理
        }

        // 组装并订阅同步检索请求：WebClient 是响应式的，这里返回 Mono，真正发请求发生在调用方订阅时
        return webClient.post()
                // 检索端点：只回结构化上下文（实体/关系/chunks/references），不生成自然语言答案
                .uri("/query/data")
                // workspace 走自定义头，LightRAG 按它选命名空间；传错会查到一个空图，表现为"什么也没检索到"
                .header("LIGHTRAG-WORKSPACE", workspace)
                // 请求体是 JSON：缺这个头 LightRAG 侧会按表单解析直接报错
                .contentType(MediaType.APPLICATION_JSON)
                // 请求体交给 Jackson 自动序列化，body 里已含 query/mode/历史/关键词
                .bodyValue(body)
                // 真正发请求：4xx/5xx 会在这里抛 WebClientResponseException，交给下面 classifyError 翻译
                .retrieve()
                // 响应是 JSON 对象，先用 Map 接住，具体字段由调用方按需取
                .bodyToMono(Map.class)
                // 泛型擦除后只是 Map，这里强转成 Map<String,Object>，上层就不用再强转
                .map(m -> (Map<String, Object>) m)
                // 兜底超时：取配置里的 single-timeout-seconds（默认 180s），避免请求线程被慢查询长期占住
                .timeout(timeout)
                // 把超时/网络/5xx 统一翻译成带错误码的 ApiException，前端才能给出可读提示
                .onErrorMap(this::classifyError)
                // 失败留一条 warn：日志里能立刻定位是 queryData 这条链路挂了，而不是前端自己出问题
                .doOnError(e -> log.warn("[SingleLightragClient] queryData 失败: {}", e.getMessage()));
    // 方法结束：返回的是"冷" Mono，调用方订阅时才真正发起 HTTP 请求
    }

    /**
     * queryContext —— 纯召回（LightRAG 只当检索工具，不生成答案）。
     *
     * 这是新问答链路的唯一召回入口：
     *   - ``only_need_context=true``：LightRAG 不调 LLM，只返回 entities/relationships/chunks；
     *   - ``enable_rerank=false``：内层不重排（分数不透出，重排统一由壳侧做一次）；
     *   - top_k / chunk_top_k：显式放大候选池，给壳侧过滤 + 重排留余量。
     *
     * mode 的语义保持不变：它只决定 LightRAG 的召回方式（naive/local/global/hybrid/mix），
     * 与"是否生成答案"无关。
     *
     * @param workspace   LightRAG workspace（固定 all_topics）
     * @param query       用户问题
     * @param mode        召回模式（exact 会映射成 local + 显式关键词）
     * @param history     多轮历史（用于指代消解），可为空
     * @param topK        图谱侧候选数（实体/关系）
     * @param chunkTopK   向量侧候选数（chunk）
     */
    @SuppressWarnings("unchecked")
    // 纯召回入口：LightRAG 只当检索工具用，只返回实体/关系/chunk，一次都不调 LLM 生成答案
    public Mono<Map<String, Object>> queryContext(String workspace, String query, String mode,
                                                  // 多轮历史：只用于把追问里的"它/这个"还原成前文主体，可为空
                                                  List<Map<String, String>> history,
                                                  // topK = 图谱侧（实体/关系）候选数，chunkTopK = 向量侧 chunk 候选数
                                                  int topK, int chunkTopK) {
        // 请求体容器：与 /query/data 同一套协议，区别只在下面强制"只要上下文"
        Map<String, Object> body = new LinkedHashMap<>();
        // 用户原话原样透传：抽关键词、改写查询都是 LightRAG 内部的事
        body.put("query", query);
        // 壳自定义的 exact 模式（LightRAG 本身没有这个枚举）：命中后改走 local + 显式关键词
        if ("exact".equalsIgnoreCase(mode)) {
            // 用 local（实体中心检索）保证全词命中；global 走社区摘要，短句反而容易漏
            body.put("mode", "local");
            // 显式给高层关键词 → LightRAG 跳过 LLM 抽词，省 token 也免限流
            body.put("hl_keywords", List.of(query));
            // 低层关键词同样给用户原话，两层检索都按这串词去匹配
            body.put("ll_keywords", List.of(query));
        // 普通模式：归一化成 LightRAG 认的枚举，非法值兜底 mix，否则上游直接 422 打断整条问答
        } else {
            // 把 "rag"、大小写、前后空格等写法统一成合法模式后再下发
            body.put("mode", normalizeMode(mode));
        // if/else 结束：这轮用哪种召回方式已经确定
        }
        // 关键开关：只要上下文不生成，确认这一点 LightRAG 才完全不会调用 LLM
        body.put("only_need_context", true);
        // 关掉内层 rerank：壳侧统一重排一次，避免两层排序互相打架、也不重复付费
        body.put("enable_rerank", false);
        // 只有传了正数才下发候选数：0/负数会被上游当成非法参数，宁可沿用它的默认值
        if (topK > 0) body.put("top_k", topK);
        // 向量侧候选数同理，不填就走 LightRAG 默认值
        if (chunkTopK > 0) body.put("chunk_top_k", chunkTopK);
        // 只有真带了历史才拼这一项：首轮请求体更小，也不让上游拿空历史做无意义的指代消解
        if (history != null && !history.isEmpty()) {
            // 转换后的历史列表（LightRAG 期望的字段名是 role / content）
            List<Map<String, Object>> hist = new ArrayList<>();
            // 逐条把前端消息改写成 LightRAG 的消息结构
            for (Map<String, String> m : history) {
                // 一条历史消息：只有 role 和 content 两个字段
                Map<String, Object> e = new LinkedHashMap<>();
                // 角色缺省按 user：前端偶尔缺 role，缺了 LightRAG 会直接解析失败
                e.put("role", m.getOrDefault("role", "user"));
                // 正文取前端 text 字段并空串兜底，避免 null 让上游解析出错
                e.put("content", m.getOrDefault("text", ""));
                // 收进列表，保持前端传进来的先后顺序
                hist.add(e);
            // for 结束：所有历史消息都已完成字段改写
            }
            // 多轮记忆：LightRAG 靠它把追问里的指代还原成上一轮的主体
            body.put("conversation_history", hist);
        // if 结束：无历史时请求体不出现该字段，上游按首轮提问处理
        }

        // 组装召回请求：WebClient 是响应式的，这里只是拼好"配方"，调用方订阅时才真正发 HTTP
        return webClient.post()
                // 复用 /query/data 端点：它靠 only_need_context 就能只召回不生成，不用另找接口
                .uri("/query/data")
                // workspace 走自定义头，LightRAG 按它选命名空间；传错就是对着空图召回
                .header("LIGHTRAG-WORKSPACE", workspace)
                // 请求体是 JSON，缺这个头上游会按表单解析直接报错
                .contentType(MediaType.APPLICATION_JSON)
                // 请求体交给 Jackson 序列化，body 里已含 query/mode/关键词/候选数/历史
                .bodyValue(body)
                // 真正发请求：4xx/5xx 会在这里抛 WebClientResponseException
                .retrieve()
                // 响应是 JSON 对象，先用 Map 接住，具体字段由上层按需取
                .bodyToMono(Map.class)
                // 泛型擦除后只是 Map，这里强转，上层直接当 Map<String,Object> 用
                .map(m -> (Map<String, Object>) m)
                // 兜底超时：同样取配置里的 single-timeout-seconds，召回慢于该值直接判超时
                .timeout(timeout)
                // 超时/网络/5xx 统一翻译成带错误码的 ApiException，前端才能给可读提示
                .onErrorMap(this::classifyError)
                // 失败留一条 warn：日志里能立刻区分是召回链路挂了还是前端自己的问题
                .doOnError(e -> log.warn("[SingleLightragClient] queryContext 失败: {}", e.getMessage()));
    // 方法结束：返回的是冷 Mono，调用方订阅后才真正发起请求
    }

    /**
     * 把异常归类为 {@link GraphQaErrorCode}。
     *   - 超时（Socket / WebClient / Reactor）→ SEARCH_TIMEOUT
     *   - 连接失败 / IO 异常 / 5xx 客户端 / 4xx → SEARCH_UPSTREAM
     *   - 其它 fallback SEARCH_UPSTREAM
     */
    private Throwable classifyError(Throwable e) {
        // 已经被分类过（ApiException）不再处理，避免二次包装后前端拿不到原始错误码
        if (e instanceof ApiException) return e;
        // 从当前异常开始，沿 cause 链逐层往下找根因
        Throwable t = e;
        // 逐层解包 Reactor 的 WrappedException / CompletionException，直到找到真正的网络/超时异常
        while (t != null) {
            // 三类超时一起判：JDK TimeoutException、Socket 读超时、Netty 包装后类名带 TimeoutException 的
            if (t instanceof TimeoutException
                    // Socket 层读超时：连接建上了，但 LightRAG 迟迟不吐数据
                    || t instanceof SocketTimeoutException
                    // 客户端库自造的 TimeoutException 子类，只能靠类名兜住
                    || t.getClass().getSimpleName().contains("TimeoutException")) {
                // 超时意味着"等太久"，不是"没检索到"：单独给 SEARCH_TIMEOUT，前端提示重试而不是换问法
                return new ApiException(GraphQaErrorCode.SEARCH_TIMEOUT, "queryData " + t.getMessage());
            // if 结束：已命中超时并直接返回，不再继续解包 cause 链
            }
            // 连接类问题：端口没开、容器没起来、网络不通，都属于上游不可用
            if (t instanceof ConnectException
                    // IO 异常：连接被重置、响应读到一半断流
                    || t instanceof IOException
                    // WebClient 自身的请求异常（DNS 解析失败、TLS 握手失败等）
                    || t.getClass().getSimpleName().contains("WebClientRequestException")) {
                // 上游故障和"没检索到"要区分开：这种情况重试有意义，前端应提示稍后再试
                return new ApiException(GraphQaErrorCode.SEARCH_UPSTREAM, "queryData " + t.getMessage());
            // if 结束：连接类故障已判定为上游不可用，同样直接返回
            }
            // 继续解包下一层 cause，直到链路走完
            t = t.getCause();
        // while 结束：要么某层命中并已返回，要么 cause 链耗尽
        }
        // 兜底：既不是超时也不是连接问题（如响应 JSON 解析失败），一律算上游故障
        return new ApiException(GraphQaErrorCode.SEARCH_UPSTREAM,
                // 拼上异常类名与消息，前端/日志能直接看出是哪类故障
                "queryData " + e.getClass().getSimpleName() + ":" + e.getMessage());
    // 方法结束：任何异常都会被翻译成带错误码的 ApiException，前端可据此提示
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
        // 三参重载：首轮提问，不带历史消息
        return queryStream(workspace, query, mode, null);
    // 方法结束：与 queryData 一样，三参只是四参的便捷入口
    }

    /**
     * queryStream —— 流式问答 + 历史注入（支持多轮记忆）。
     *
     * @param conversationHistory 历史消息列表；null/空 → 不传（首轮）
     */
    public Flux<String> queryStream(String workspace, String query, String mode,
                                     // 多轮历史（role/content）；null 或空表示首轮，不拼进请求体
                                     List<Map<String, String>> conversationHistory) {
        // 请求体容器：保持字段顺序，便于日志里对照 LightRAG 的入参契约
        Map<String, Object> body = new LinkedHashMap<>();
        // 用户原话原样传：抽关键词、改写查询都由 LightRAG 内部完成
        body.put("query", query);
        // 模式归一化后再传：非法值兜底成 mix，避免 LightRAG 直接 422 打断整条流
        body.put("mode", normalizeMode(mode));
        // 显式开启流式：不开的话 LightRAG 会攒完整答案一次返回，前端就看不到逐字输出
        body.put("stream", true);
        // 只有带历史才拼这一项，首轮保持请求体最小
        if (conversationHistory != null && !conversationHistory.isEmpty()) {
            // 转换后的历史列表（字段名对齐 LightRAG 的 role / content）
            List<Map<String, Object>> hist = new ArrayList<>();
            // 逐条改写前端消息结构
            for (Map<String, String> m : conversationHistory) {
                // 一条历史消息：role + content
                Map<String, Object> e = new LinkedHashMap<>();
                // 角色缺省按 user，避免 LightRAG 因缺字段拒绝整轮请求
                e.put("role", m.getOrDefault("role", "user"));
                // 正文取前端 text 字段，空串兜底防 NPE
                e.put("content", m.getOrDefault("text", ""));
                // 收进列表，顺序与前端一致
                hist.add(e);
            // for 结束：历史消息全部改写完成
            }
            // 多轮记忆：LightRAG 靠它把追问里的指代还原成前文主体
            body.put("conversation_history", hist);
        // if 结束：首轮请求体保持最小，不带 conversation_history
        }

        // 组装流式请求：返回 Flux，调用方订阅后边收边推，不占线程等整段答案
        return webClient.post()
                // 流式端点，LightRAG 以 NDJSON 逐帧返回
                .uri("/query/stream")
                // workspace 头决定查哪套命名空间，传错等于对着空图问问题
                .header("LIGHTRAG-WORKSPACE", workspace)
                // 请求体是 JSON
                .contentType(MediaType.APPLICATION_JSON)
                // 声明能接受 NDJSON，同时保留普通 JSON 兜底，防止上游降级成一次性响应
                .accept(MediaType.APPLICATION_NDJSON, MediaType.APPLICATION_JSON)
                // 请求体交给 Jackson 序列化（含 query/mode/stream/历史）
                .bodyValue(body)
                // 发请求：非 2xx 在这里抛异常
                .retrieve()
                // 拿原始字节流：NDJSON 必须按换行手动切帧，默认 String 解码器会把整个响应当成一个元素
                .bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class)
                // 交给 splitLines 按 \n 切行，跨 chunk 的半行会被缓存到下一帧补齐
                .transform(bufFlux -> splitLines(bufFlux))
                // 超时/连接失败统一翻译成带错误码的异常
                .onErrorMap(this::classifyError)
                // 失败留 warn：能区分是流式中断还是上游直接 5xx
                .doOnError(e -> log.warn("[SingleLightragClient] queryStream 失败: {}", e.getMessage()));
    // 方法结束：返回冷 Flux，订阅后才建立流式连接并逐帧下发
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

        // 在原字节流上挂转换算子：每来一个 DataBuffer 就切一次行，切出来的完整行立刻往下游推
        return bufFlux
                // HTTP 响应流本身就是串行发射的（Reactor 规范保证 onNext 不并发），
                // 所以 lineBuf 不会被并发写，无需额外 serialize()。
                // handle：每个 DataBuffer → 可能 emit 0..N 个"完整行"
                .<String>handle((buf, sink) -> {
                    // 按本次可读字节数分配数组，避免多分配后又被 read 截断
                    byte[] bytes = new byte[buf.readableByteCount()];
                    // 把字节读进数组；读完后 readableByteCount 归零，才能安全释放缓冲区
                    buf.read(bytes);
                    // 释放 buffer（pooled allocator 必须释放，漏了会在高并发长回答时把直接内存吃光）
                    org.springframework.core.io.buffer.DataBufferUtils.release(buf);
                    // 按 UTF-8 解码后追加到行缓冲：一个网络 chunk 可能只是半行，等后续 chunk 补齐
                    lineBuf.append(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));

                    // 2) 从缓冲里切出所有完整行（以 \n 结尾）
                    int nl;
                    // 只要还能找到换行就继续取行：一个 chunk 里可能已经攒了好几帧
                    while ((nl = indexOfNewline(lineBuf)) != -1) {
                        // 取出一行（去掉结尾的 \n 和可能的 \r）
                        String line = lineBuf.substring(0, nl).replace("\r", "").trim();
                        // 删掉已取出的部分（含换行符）
                        lineBuf.delete(0, nl + 1);
                        // 非空行才 emit（空行跳过）
                        if (!line.isEmpty()) sink.next(line);
                    // while 结束：本次 chunk 里的完整行已全部下发
                    }
                // handle 收尾：此刻 lineBuf 里只剩不完整的半行，留给下一个 chunk 或流结束时处理
                })
                // 3) 流结束时 flush 末尾残留（最后可能有一行没换行符）
                .concatWith(Flux.defer(() -> {
                    // 取出缓冲里剩下的最后一行：LightRAG 的末帧常常不带换行符
                    String tail = lineBuf.toString().replace("\r", "").trim();
                    // 清空缓冲，防止同一个 Flux 被重复订阅时把旧数据再吐一遍
                    lineBuf.setLength(0);
                    // 有残留就补发一帧，没有就正常结束；漏发这一帧前端会丢掉答案的最后一段
                    return tail.isEmpty() ? Flux.empty() : Flux.just(tail);
                // defer 包一层：flush 逻辑要等到流真正结束才执行，不能在建流阶段就把缓冲读空
                }));
    // 方法结束：返回的 Flux 已完成"字节流 → 行流"的转换，下游拿到的是纯文本行
    }

    /**
     * indexOfNewline —— 在 StringBuilder 里找第一个 '\n' 的下标（没有返 -1）。
     *
     * 为什么自己写？StringBuilder 没有直接的 indexOf(char)。
     * 用 chars().indexOf()（Java 8+ Stream）逐字符找。
     */
    private static int indexOfNewline(StringBuilder sb) {
        // 从缓冲头部逐字符往后扫，找到第一个换行就停下
        for (int i = 0; i < sb.length(); i++) {
            // 命中换行：下标就是这一行的长度，调用方据此截取并删除
            if (sb.charAt(i) == '\n') return i;
        // for 结束：扫完仍未返回说明没有换行
        }
        // 扫完都没换行：说明这段还凑不成完整的一帧，继续留在缓冲里等下一个 chunk
        return -1;
    // 方法结束：-1 就是"还没有完整行"的信号
    }

    /**
     * health —— 探活（GET /health）。
     *
     * @return Mono<Map>，含 status=healthy 等字段
     */
    @SuppressWarnings("unchecked")
    // 探活：单独走 GET /health，不复用检索链路，LightRAG 检索慢也不会拖垮健康检查
    public Mono<Map<String, Object>> health() {
        // 发一个最轻的 GET 请求，只要 LightRAG 进程活着就应立刻返回
        return webClient.get()
                // LightRAG 自带的健康端点，正常返回 status=healthy
                .uri("/health")
                // 非 2xx 会抛异常，调用方据此把实例判为不可用
                .retrieve()
                // 响应是 JSON 对象，先用 Map 接住
                .bodyToMono(Map.class)
                // 泛型擦除后转成 Map<String,Object>，上层直接读 status
                .map(m -> (Map<String, Object>) m)
                // 探活必须快：10s 不返回就当挂了，避免健康检查线程被一个假死进程长期拖住
                .timeout(Duration.ofSeconds(10));
    // 方法结束：只探活不重试，失败由调用方（健康检查接口）转成"不可用"状态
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
        // 没传模式按 mix 走：图谱+原文综合，最不容易答偏，也不会让请求直接失效
        if (mode == null || mode.isBlank()) return "mix";
        // 统一 trim + 转小写：前端可能传 " Hybrid " 这种带空格、大写的形式
        String m = mode.trim().toLowerCase();
        // 老的 "rag" 语义 = 图谱+原文 → 用 mix
        if (m.equals("rag")) return "mix";
        // 合法集合外的一律兜底 mix（防止 LightRAG 422）
        return switch (m) {
            // 本来就是 LightRAG 认的枚举，原样透传，保留调用方选择的检索策略
            case "local", "global", "hybrid", "naive", "mix", "bypass" -> m;
            // 认识不了的值（含历史遗留的别名）统一退到 mix，保证请求能跑通
            default -> "mix";
        // switch 表达式结束：分号说明这是"表达式"而非语句，返回值直接交给 return
        };
    // 方法结束：任何输入都能得到一个 LightRAG 合法模式
    }
// 类结束：单例 LightRAG 的同步检索、流式问答、探活三条链路到此收束
}
