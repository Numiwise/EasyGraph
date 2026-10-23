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
 * 只暴露一个能力：
 *   queryContext(...) —— 纯召回（实体 / 关系 / chunks / references，不生成答案）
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
                return new ApiException(GraphQaErrorCode.SEARCH_TIMEOUT, "召回超时 " + t.getMessage());
            // if 结束：已命中超时并直接返回，不再继续解包 cause 链
            }
            // 连接类问题：端口没开、容器没起来、网络不通，都属于上游不可用
            if (t instanceof ConnectException
                    // IO 异常：连接被重置、响应读到一半断流
                    || t instanceof IOException
                    // WebClient 自身的请求异常（DNS 解析失败、TLS 握手失败等）
                    || t.getClass().getSimpleName().contains("WebClientRequestException")) {
                // 上游故障和"没检索到"要区分开：这种情况重试有意义，前端应提示稍后再试
                return new ApiException(GraphQaErrorCode.SEARCH_UPSTREAM, "召回失败 " + t.getMessage());
            // if 结束：连接类故障已判定为上游不可用，同样直接返回
            }
            // 继续解包下一层 cause，直到链路走完
            t = t.getCause();
        // while 结束：要么某层命中并已返回，要么 cause 链耗尽
        }
        // 兜底：既不是超时也不是连接问题（如响应 JSON 解析失败），一律算上游故障
        return new ApiException(GraphQaErrorCode.SEARCH_UPSTREAM,
                // 拼上异常类名与消息，前端/日志能直接看出是哪类故障
                "召回失败 " + e.getClass().getSimpleName() + ":" + e.getMessage());
    // 方法结束：任何异常都会被翻译成带错误码的 ApiException，前端可据此提示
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
