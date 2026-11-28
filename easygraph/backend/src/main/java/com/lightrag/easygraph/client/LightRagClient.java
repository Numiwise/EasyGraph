// 包声明：LightRAG 访问层，业务层通过本类发起的 HTTP 请求与 workspace 主题隔离
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * LightRagClient —— EasyGraph 与 LightRAG 的 HTTP 胶水
 * ============================================================================
 *
 * 一句话：维护一张 baseUrl → WebClient 的缓存表。当前只对接一个 LightRAG
 *        实例（单实例方案，workspace 参数隔离主题），表里通常只有一条。
 *
 * 谁调它？
 *   - ChatController.chatStream()    → queryStream(label, query)
 *   - ChatController.doChat()        → queryStream(label, query)
 *   - IngestService（抽取链路）      → uploadFile / uploadText
 *
 * 它依赖谁？
 *   - Spring WebClient（按 baseUrl 构造，缓存复用）
 *
 * 关键概念（给初学者看）
 *
 * (1) WebClient
 *     Spring 自带的非阻塞 HTTP 客户端（来自 spring-boot-starter-webflux）。
 *     和传统 RestTemplate 区别：WebClient 异步，RestTemplate 同步阻塞。
 *     返回值是 Mono<...>（0..1 个）或 Flux<...>（0..N 个），订阅时才会真正发请求。
 *
 * (2) baseUrl 缓存表 (Map)
 *     同一个 baseUrl 多次调用要复用同一个 WebClient（避免重复建连接池）。
 *     用 ConcurrentHashMap 缓存，线程安全。
 *
 * (3) baseUrl 怎么来？
 *     由配置项 lightrag.single-base-url 决定（容器内默认 http://lightrag:9621），
 *     见 buildBaseUrl(host, port)。
 *
 * (4) 主题隔离
 *     LightRAG 侧不再按容器隔离，而是按 workspace 参数隔离；
 *     壳把 topicId 作为 workspace 传下去。
 *
 * (5) NDJSON
 *     LightRAG 的 /query/stream / /documents/upload 等返 NDJSON（每行一帧 JSON）。
 *     accept(MediaType.APPLICATION_NDJSON) 告诉 WebClient 按 NDJSON 解析。
 *
 * (6) MultipartBodyBuilder
 *     Spring 内置 helper，用来构建 multipart/form-data body。
 *     .part("file", resource) 加一个 part。
 *     BodyInserters.fromMultipartData(...) 转成 WebClient 能发的 body。
 *
 * ============================================================================
 */

// Logger：SLF4J 日志门面，建连/受理/失败都按类名打点
import org.slf4j.Logger;
// LoggerFactory：按类名创建日志句柄，排障时按类名过滤
import org.slf4j.LoggerFactory;
// Value：把 lightrag.lightrag-host / lightrag.single-base-url 注入字段
import org.springframework.beans.factory.annotation.Value;
// ByteArrayResource：把内存里的字节包装成 Resource，供 multipart 上传使用
import org.springframework.core.io.ByteArrayResource;
// MediaType：HTTP 媒体类型常量（JSON / NDJSON / multipart）
import org.springframework.http.MediaType;
// MultipartBodyBuilder：Spring 提供的 multipart 表单构造器，把文件与字段组装成 form-data
import org.springframework.http.client.MultipartBodyBuilder;
// Component：注册为 Spring 单例 bean，全进程共享 WebClient 缓存表
import org.springframework.stereotype.Component;
// BodyInserters：把 multipart 数据转成 WebClient 可发送的请求体
import org.springframework.web.reactive.function.BodyInserters;
// WebClient：Spring WebFlux 的非阻塞 HTTP 客户端，调用 LightRAG 的 REST 接口
import org.springframework.web.reactive.function.client.WebClient;
// Flux：流式接口返回 0..N 帧，逐帧把答案推给前端
import reactor.core.publisher.Flux;
// Mono：普通接口返回 0..1 个结果，订阅时才真正发请求
import reactor.core.publisher.Mono;

// Map：响应体统一用 Map 承接，避免为每个端点写 DTO
import java.util.Map;

// LinkedHashMap：保持字段插入顺序，让序列化后的 JSON 字段顺序稳定
import java.util.LinkedHashMap;
// ConcurrentHashMap：baseUrl → WebClient 的缓存表需被多线程并发访问
import java.util.concurrent.ConcurrentHashMap;
// Duration：超时时长（10 秒）
import java.time.Duration;
// WebClientResponseException：非 2xx 响应时 WebClient 抛出的异常，响应体里带着上游的中文 detail
import org.springframework.web.reactive.function.client.WebClientResponseException;

/**
 * LightRAG HTTP 胶水。
 *
 * EasyGraph 通过本类与 LightRAG 实例通信（主题由 workspace 参数隔离）。
 */
@Component
// 注册成 Spring 单例 Bean：全进程共用这一份 WebClient 缓存表与配置字段，连接池才不会重复建
public class LightRagClient {

    // 本类日志句柄：建连、删除受理、轮询失败等信息都从这里输出，排障时按类名过滤
    private static final Logger log = LoggerFactory.getLogger(LightRagClient.class);

    // final：构造完就不可变
    // baseUrl → WebClient 的缓存表。
    // 同一个 baseUrl 复用同一个 WebClient，避免重复建连接池。
    // ConcurrentHashMap = 多线程安全（HTTP 请求线程 + 抽取队列 worker 线程同时用）。
    private final Map<String, WebClient> clients = new ConcurrentHashMap<>();

    // 宿主机 IP（容器内网用 127.0.0.1；本地跑也是 127.0.0.1；云端仍是宿主机回环）
    @Value("${lightrag.lightrag-host:127.0.0.1}")
    // 注入进来的宿主机地址：配置缺失时 Spring 用冒号后的 127.0.0.1 兜底
    private String lightragHost;
    // 单例 LightRAG 的 base URL（EasyGraph 唯一 LightRAG 实例）
    @Value("${lightrag.single-base-url:http://lightrag-server:9621}")
    // 注入进来的 LightRAG 根地址：建 WebClient、拼完整 URL 都以它为前缀
    private String singleBaseUrl;
    // 单例 LightRAG 的 workspace 名（与 LightRAG 容器的 WORKSPACE 一致）
    @Value("${lightrag.single-workspace:all_topics}")
    // 注入进来的 workspace：只读文档类端点要带上它，否则可能落到默认 workspace 去查
    private String singleWorkspace;

    /**
     * 暴露 baseUrl 缓存表给调试端点用。
     */
    public Map<String, String> baseUrls() {
        // 先建一个临时 Map 当"只读快照"：直接把 clients 交出去等于暴露内部缓存表的可变引用
        Map<String, String> out = new ConcurrentHashMap<>();
        // 缓存表里存的是 baseUrl → WebClient，这里只关心有哪些 baseUrl，于是 key/value 填同一个字符串
        clients.keySet().forEach(k -> out.put(k, k));
        // 返回快照，JSON 序列化时不会再碰到共享的 clients
        return out;
    // baseUrls 方法结束
    }

    /**
     * 查询 LightRAG 内部抽取管道的实时状态（套壳可观测）。
     *
     * LightRAG 有 GET /documents/pipeline_status，返回 busy / job_name / progress 等字段。
     * 壳把它代理出来，前端日志中心就能看到"LightRAG 自己那条管道"在干什么，
     * 而不是只能看到 Java 侧的 pipeline_run。
     *
     * @return 上游 JSON；不可达时返回 {error: "..."}（不抛异常，前端按提示渲染）
     */
    @SuppressWarnings("unchecked")
    // 代理 LightRAG 自身的管道状态：前端日志中心据此展示"LightRAG 正在做什么"
    public Map<String, Object> pipelineStatus() {
        // 探活类接口不能抛异常：异常统一转成带 error 字段的 Map 交给前端渲染
        try {
            // 发 GET /documents/pipeline_status，同步取回状态 JSON（busy/job_name/progress）
            Map<String, Object> r = clientFor(singleBaseUrl).get()
                    // LightRAG 内置的管道状态端点
                    .uri("/documents/pipeline_status")
                    // 非 2xx 在此抛异常，落到下面的 catch
                    .retrieve()
                    // 解成 Map，字段由前端按需读取
                    .bodyToMono(Map.class)
                    // 10s 超时：状态查询不该长时间占住请求线程
                    .timeout(java.time.Duration.ofSeconds(10))
                    // 阻塞等待结果（控制器是同步模型）
                    .block();
            // 响应体为空时给空 Map，前端渲染"暂无数据"而不是报错
            return r == null ? Map.of() : r;
        // 网络不可达/超时/反序列化失败都归到这里
        } catch (Exception e) {
            // 探活失败也是一种可展示状态：不让日志中心整体 500
            return Map.of("error", e.getMessage() == null ? "lightrag unreachable" : e.getMessage());
        // catch 块结束
        }
    // pipelineStatus 方法结束
    }

    /**
     * 拿一个 baseUrl 对应的 WebClient；懒加载（按需建）。
     *
     * @param baseUrl 形如 "http://127.0.0.1:9721"
     * @return WebClient 实例
     */
    private WebClient clientFor(String baseUrl) {
        // computeIfAbsent = key 不存在时调 lambda 建一个；存在直接返旧值
        // 原子操作，线程安全
        return clients.computeIfAbsent(baseUrl, url -> {
            // 只有这个 baseUrl 第一次出现才会进到 lambda：留条日志，方便确认没有重复建池
            log.info("[LightRagClient] new WebClient for baseUrl={}", url);
            // 用 baseUrl 做根路径建 WebClient：后面各处只写 "/health" 这类相对路径，拼接交给它
            return WebClient.builder().baseUrl(url).build();
        // lambda 结束：返回值被原子写进缓存表，其它线程同时进来也只会看到同一个实例
        });
    // clientFor 方法结束
    }

    /**
     * 工具方法：根据 subTopicId 拿到 baseUrl（http://host:port）。
     *
     * @param host 宿主机 IP（默认 127.0.0.1）
     * @param port 容器内服务端口（LightRAG 默认 9621）
     * @return baseUrl 字符串
     */
    public static String buildBaseUrl(String host, int port) {
        // 拼成 http://host:port：WebClient 的 baseUrl 必须是带协议的绝对地址，缺协议会直接抛异常
        return "http://" + host + ":" + port;
    // buildBaseUrl 方法结束
    }

    /**
     * 返回配置里的宿主机 IP，供需要自己拼地址的调用方使用。
     */
    public String host() {
        // 直接回配置字段：Spring 启动时已把 lightrag.lightrag-host 注入好
        return lightragHost;
    // host 方法结束
    }

    // =================== 健康 ===================

    /**
     * GET /health —— 探活（指定 baseUrl）。
     */
    public Mono<Map> health(String baseUrl) {
        // 发 GET /health：LightRAG 的探活端点，能返回 JSON 就说明服务活着
        return clientFor(baseUrl).get().uri("/health")
                // retrieve() 这一步才真正发请求，非 2xx 响应会转成 WebClientResponseException
                .retrieve()
                // 把响应体 JSON 解成 Map；Mono 只是"配方"，调用方 .block() 或订阅时才走网络
                .bodyToMono(Map.class);
    // health 方法结束（返回 Mono 配方，调用方订阅后才真正发请求）
    }


    // =================== 上传文档 ===================

    /**
     * POST /documents/text —— 纯文本上传（保留，本期不用）。
     */
    public Mono<Map> uploadText(String baseUrl, String workspace, String fileSource, String text) {
        // 准备一个 POST 请求（body 稍后填），路径 /documents/text 表示直接交文本给 LightRAG 抽取
        return clientFor(baseUrl).post()
                // 该端点没有 URL 参数，只需要固定 path
                .uri(uriBuilder -> uriBuilder.path("/documents/text").build())
                // workspace 决定这份文档抽出来的实体进哪个主题的图
                .header("LIGHTRAG-WORKSPACE", workspace)
                // body = { file_source: 文件名, text: 正文 }
                .bodyValue(Map.of(
                        // file_source 相当于文档 id 的前缀来源，同一 workspace 内重名会被判重复
                        "file_source", fileSource,
                        // 真正要抽取的正文
                        "text", text
                // 请求体组装完毕
                ))
                // 发请求：这个端点是同步受理，返回体里通常只有状态与 track_id
                .retrieve()
                // 解成 Map 交给调用方取 track_id
                .bodyToMono(Map.class)
                // 上游拒绝时把中文 detail 抢救出来（与 uploadFile 同一套错误翻译）
                .onErrorMap(this::mapUpstreamError);
    // uploadText 方法结束
    }

    /**
     * POST /documents/upload —— 文件上传（multipart/form-data）。
     *
     * 实现要点：
     *   - MultipartBodyBuilder 拼 [form field "file" + 文件内容]
     *   - 匿名 ByteArrayResource 覆写 getFilename() 返回原始名
     *   - BodyInserters.fromMultipartData(...) 转成 multipart body
     *   - onErrorMap 把上游的中文 detail 捞出来（否则只剩 "400 Bad Request"）
     */
    public Mono<Map> uploadFile(String baseUrl, String workspace, String filename, byte[] content) {
        // 1) 拼 multipart body
        MultipartBodyBuilder mb = new MultipartBodyBuilder();
        // 加一个名为 file 的 part：LightRAG 的 /documents/upload 按这个字段名取文件，改名就会 422
        mb.part("file", new ByteArrayResource(content) {
            // 匿名子类覆写 getFilename()，multipart 需要文件名才能组装
            @Override public String getFilename() { return filename; }
        // 匿名子类与 part(...) 调用到此结束
        });
        // 2) 发起请求
        return clientFor(baseUrl).post()
                // 固定路径 /documents/upload（不带 URL 参数）
                .uri(uriBuilder -> uriBuilder.path("/documents/upload").build())
                // 文件落到哪个主题的 workspace 由这个头决定
                .header("LIGHTRAG-WORKSPACE", workspace)
                // 显式设 multipart，否则 WebClient 用 application/json
                .contentType(MediaType.MULTIPART_FORM_DATA)
                // BodyInserters 转成 WebClient 能发的 body
                .body(BodyInserters.fromMultipartData(mb.build()))
                // 发请求：文件大时这里会等上传完，超时未配会一直挂着占线程
                .retrieve()
                // 解成 Map：返回体里的 track_id 是后续查 doc_id 的唯一线索
                .bodyToMono(Map.class)
                // 把上游拒绝时的中文 detail 抢救出来：
                // 准入校验被拒、文件过大、同名冲突……这些 LightRAG 都写在 detail 里，
                // 而 retrieve() 默认抛的异常只带 "400 Bad Request" 一句干话。
                .onErrorMap(this::mapUpstreamError);
    // uploadFile 方法结束
    }

    /**
     * POST /documents/preview —— 只转换、不抽取的解析预览（F4）。
     *
     * <p>LightRAG 侧跑的是与抽取链路**同一套**转换器与两道闸门，但停在
     * 转换结束的位置：不跑 LLM 抽取、不写图谱、不写 doc_status、不落 sidecar。
     * 返回转换后的 Markdown（供人工订正）+ 准入 / 保真两份报告 + 转换指标。
     *
     * <p>失败语义：
     *   - 上游 400（文件本身不合格 / 转换失败）→ {@link LightRagUpstreamException}，
     *     上层据此返回"这份文件不能上传"；
     *   - 上游 503（本部署缺百度密钥等能力）→ 同样是 {@link LightRagUpstreamException}，
     *     但状态码不同，前端据此提示"可以跳过预览直接上传"。
     *
     * @param baseUrl  LightRAG 根地址
     * @param filename 原始文件名（后缀与 hint 决定用哪个转换器）
     * @param content  文件字节
     * @return Mono&lt;Map&gt;，订阅后拿到上游 JSON
     */
    public Mono<Map> previewFile(String baseUrl, String filename, byte[] content) {
        // 1) 拼 multipart body（与 uploadFile 同一套写法）
        MultipartBodyBuilder mb = new MultipartBodyBuilder();
        // part 名必须是 "file"：上游按这个字段名取文件，改名会 422
        mb.part("file", new ByteArrayResource(content) {
            // 匿名子类覆写 getFilename()：multipart 需要文件名才能组装
            @Override public String getFilename() { return filename; }
        });
        // 2) 发起请求
        return clientFor(baseUrl).post()
                // 固定路径 /documents/preview
                .uri(uriBuilder -> uriBuilder.path("/documents/preview").build())
                // 显式设 multipart，否则 WebClient 用 application/json
                .contentType(MediaType.MULTIPART_FORM_DATA)
                // BodyInserters 转成 WebClient 能发的 body
                .body(BodyInserters.fromMultipartData(mb.build()))
                // 发请求：PDF 在线解析可能耗时，放宽超时
                .retrieve()
                // 解成 Map：markdown / admission / fidelity / metrics 都在里面
                .bodyToMono(Map.class)
                // 30s 超时：PDF 走百度在线解析可能较慢，但也不能无限占线程。
                // 超时后前端会提示"预览不可用，是否仍直接上传？"，不阻断上传。
                .timeout(Duration.ofSeconds(30))
                // 上游拒绝时把中文 detail 抢救出来（保留 400/503 的状态码）
                .onErrorMap(this::mapUpstreamError);
    // previewFile 方法结束
    }

    /**
     * GET /documents/{doc_id}/validation —— 读取文档的校验报告（准入 / 保真）。
     *
     * <p>LightRAG 侧这两份报告落在 {@code doc_status.metadata["validation_reports"]}
     * 下（键为 {@code "admission"} / {@code "fidelity"}），由这个端点原样吐出。
     *
     * <p>失败语义：
     *   - 上游 404（LightRAG 里没有这篇文档）→ 抛 {@link LightRagUpstreamException}，
     *     上层据此返回"没有报告"，而不是 500；
     *   - 网络不可达 / 超时 → 同样抛异常，上层据此走降级态。
     *
     * @param baseUrl LightRAG 根地址
     * @param docId   LightRAG 侧文档 id（形如 {@code doc-<md5>}）
     * @return Mono<Map>，订阅后拿到上游 JSON
     */
    public Mono<Map> validationReport(String baseUrl, String docId) {
        // docId 为空就没必要发请求：直接给一个空 Mono（调用方订阅后拿到 null）
        if (docId == null || docId.isBlank()) return Mono.empty();
        // 发 GET /documents/{doc_id}/validation
        return clientFor(baseUrl).get()
                // 路径模板里的 {doc_id} 由 build(docId) 填成真实值
                .uri(uriBuilder -> uriBuilder.path("/documents/{doc_id}/validation").build(docId))
                // 带上 workspace：LightRAG 按它选数据分区，不带会落到默认分区去查
                .header("LIGHTRAG-WORKSPACE", singleWorkspace)
                // 发请求
                .retrieve()
                // 解成 Map：admission / fidelity 两份报告都在里面
                .bodyToMono(Map.class)
                // 10s 超时：校验报告是低频查询，卡住时不该占住请求线程
                .timeout(Duration.ofSeconds(10))
                // 上游 404 / 5xx 都转成结构化异常，保留中文 detail
                .onErrorMap(this::mapUpstreamError);
    // validationReport 方法结束
    }

    /**
     * GET /documents/{doc_id}/diagnosis —— 读取文档的失败诊断包。
     *
     * <p>与 {@link #validationReport(String, String)} 的分工：validation 端点回答
     * "两道闸门**发现了什么**"（准入 / 保真报告）；本端点回答"这次**为什么失败、
     * 该怎么办**"——失败阶段（admission / conversion / fidelity / parse /
     * analyze / extract / merge）、原因码、可读说明与**修复建议**。
     *
     * <p>失败语义与 validationReport 一致：
     *   - 上游 404 → 抛 {@link LightRagUpstreamException}，上层据此按"没有诊断"处理；
     *   - 网络不可达 / 超时 → 同样抛异常，上层据此走降级态。
     *
     * @param baseUrl LightRAG 根地址
     * @param docId   LightRAG 侧文档 id（形如 {@code doc-<md5>}）
     * @return Mono<Map>，订阅后拿到上游 JSON
     */
    public Mono<Map> diagnosisReport(String baseUrl, String docId) {
        // docId 为空就没必要发请求：直接给一个空 Mono（调用方订阅后拿到 null）
        if (docId == null || docId.isBlank()) return Mono.empty();
        // 发 GET /documents/{doc_id}/diagnosis
        return clientFor(baseUrl).get()
                // 路径模板里的 {doc_id} 由 build(docId) 填成真实值
                .uri(uriBuilder -> uriBuilder.path("/documents/{doc_id}/diagnosis").build(docId))
                // 带上 workspace：LightRAG 按它选数据分区，不带会落到默认分区去查
                .header("LIGHTRAG-WORKSPACE", singleWorkspace)
                // 发请求
                .retrieve()
                // 解成 Map：stage / stageLabel / reason / suggestions 都在里面
                .bodyToMono(Map.class)
                // 10s 超时：诊断是低频查询，卡住时不该占住请求线程
                .timeout(Duration.ofSeconds(10))
                // 上游 404 / 5xx 都转成结构化异常，保留中文 detail
                .onErrorMap(this::mapUpstreamError);
    // diagnosisReport 方法结束
    }

    /**
     * mapUpstreamError —— 把 WebClient 的异常翻译成 {@link LightRagUpstreamException}。
     *
     * <p>为什么不能直接抛原始异常：{@code WebClientResponseException.getMessage()}
     * 只有 "400 Bad Request from POST http://..." 这种干话，LightRAG 写在响应体
     * 里的中文 detail（"文件校验未通过：……（EMPTY_FILE）"）就丢了，
     * 用户只看到一句没头没尾的英文。
     *
     * <p>这里做三件事：
     *   1) 取出原始响应体；
     *   2) 从 JSON 里抽 {@code detail} 字段（LightRAG 的 FastAPI 错误约定）；
     *   3) 包装成 {@link LightRagUpstreamException} 抛出去。
     *
     * <p>非 HTTP 异常（超时 / 连接失败）原样透传：它们没有"上游说辞"可捞，
     * 包一层只会丢掉原有的异常类型信息。
     */
    // 私有方法：上游错误翻译
    private Throwable mapUpstreamError(Throwable e) {
        // 只处理"上游明确拒绝"这一类：其它异常（超时、连接失败）原样抛
        if (!(e instanceof WebClientResponseException)) return e;
        // 取出响应异常
        WebClientResponseException wce = (WebClientResponseException) e;
        // 原始响应体（可能是空串）
        String body = wce.getResponseBodyAsString();
        // 从响应体里抽 detail：FastAPI 的错误约定是 {"detail": "..."}
        String detail = extractDetail(body);
        // 包成结构化异常：状态码 + 原始响应体 + detail 全部留住
        return new LightRagUpstreamException(wce.getStatusCode().value(), body, detail, wce.getMessage());
    // mapUpstreamError 方法结束
    }

    /**
     * extractDetail —— 从 FastAPI 风格的错误 JSON 里抽 {@code detail} 字段。
     *
     * <p>LightRAG 的所有 HTTPException 都是 {@code {"detail": "中文说明"}}；
     * 但也有端点会返回别的形状（数组、嵌套对象），所以这里抽不到就返回 null，
     * 由调用方退回原始异常消息，绝不因为解析失败而丢响应体。
     */
    // 私有静态方法：从 JSON 文本里取 detail 字段
    @SuppressWarnings("unchecked")
    private static String extractDetail(String body) {
        // 空响应体没什么可抽的
        if (body == null || body.isBlank()) return null;
        // try 包住解析：非 JSON 响应（HTML 错误页、纯文本）不应让流程崩掉
        try {
            // 用 Jackson 把响应体解成 Map
            Map<String, Object> m = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(body, Map.class);
            // detail 必须是字符串才是可读说明
            Object d = m.get("detail");
            // 是字符串就返回它
            return d instanceof String ? (String) d : null;
        // 解析失败：返回 null，调用方会用原始响应体兜底
        } catch (Exception ignored) {
            return null;
        // catch 结束
        }
    // extractDetail 方法结束
    }

    /** GET /documents —— workspace 文件清单。 */
    public Mono<Map> listDocuments(String baseUrl, String workspace) {
        // 发 GET /documents：列出该 workspace 下 LightRAG 已登记的文档（含状态与 chunks 数）
        return clientFor(baseUrl).get().uri(uriBuilder -> uriBuilder.path("/documents").build())
                // 只列指定 workspace 的文档，不带这个头会拿到默认 workspace 的清单
                .header("LIGHTRAG-WORKSPACE", workspace)
                // 发请求
                .retrieve()
                // 解成 Map（通常里面有 documents 数组与 status_summary）
                .bodyToMono(Map.class);
    // listDocuments 方法结束
    }

    /**
     * GET /documents/supported_file_types —— 服务端实际支持的上传格式白名单。
     *
     * <p>这是**格式白名单的唯一事实源**：后缀由 LightRAG 的解析注册表 +
     * {@code LIGHTRAG_PARSER} 路由规则实时推导，因此装了哪个解析引擎、
     * 配了什么路由，支持的格式就跟着变。壳与前端都读它，不再各自维护一份
     * 硬编码后缀列表（那三份列表必然会漂移）。
     *
     * <p>返回体形如 {@code {"supported_extensions":[".docx",".md"], "engines":{...}}}。
     */
    public Mono<Map> supportedFileTypes(String baseUrl, String workspace) {
        // 发 GET：走 LightRAG 的只读能力查询端点
        return clientFor(baseUrl).get()
                .uri(uriBuilder -> uriBuilder.path("/documents/supported_file_types").build())
                // 带 workspace 头：不同工作区可能有不同的路由规则
                .header("LIGHTRAG-WORKSPACE", workspace)
                // 发请求
                .retrieve()
                // 解成 Map（supported_extensions 数组 + engines 映射）
                .bodyToMono(Map.class);
    // supportedFileTypes 方法结束
    }

    /**
     * DELETE /documents/delete_document —— 删除 lightrag 中的一篇文档。
     *
     * 契约（从 lightrag/api/routers/document_routes.py 的 delete_document 端点抄下来的）：
     *   - 路径固定为 /documents/delete_document，**不是** RESTful 的 /documents/{doc_id}；
     *     后者在这个 LightRAG 版本里不存在，实测返回 404 {"detail":"Not Found"}。
     *   - doc_ids 放在 JSON body 里（原来是 query 参数，新版改成了 body 模型）。
     *   - 它**是异步的**：立刻返回 {"status":"deletion_started", ...}，
     *     真正的 PG/Neo4j/Qdrant/物理文件清理在 BackgroundTasks 里慢慢跑。
     *     所以"删完马上传"仍可能撞 409，调用方需要自己等或重试。
     *
     * @return true 表示"删除任务已被受理"（不代表已经删干净）
     */
    public boolean deleteDocument(String docId) {
        // docId 为空就没必要发请求：删不了任何东西，直接按失败返回
        if (docId == null || docId.isBlank()) return false;
        // 整段包 try：HTTP 失败/超时会抛异常，本方法用 boolean 表达结果而不向上抛
        try {
            // 用单例 baseUrl 发请求，并把响应体反序列化成 Map 只用于打日志
            Map<String, Object> resp = clientFor(singleBaseUrl)
                    // 该端点只接受 DELETE 方法（不是 POST）
                    .method(org.springframework.http.HttpMethod.DELETE)
                    // 注意是固定路径，不是 RESTful 的 /documents/{doc_id}，写成后者会 404
                    .uri(uriBuilder -> uriBuilder.path("/documents/delete_document").build())
                    // body 是 JSON，必须显式声明，否则 DELETE 带 body 时服务端可能不解析
                    .contentType(MediaType.APPLICATION_JSON)
                    // 请求体：要删的 doc_ids 列表 + 两个删除开关
                    .bodyValue(Map.of(
                            // 一次只删一篇，但接口契约要求数组，所以包成单元素 List
                            "doc_ids", java.util.List.of(docId),
                            // 连 INPUT 目录里的物理文件一起删，否则同名上传仍 409
                            "delete_file", true,
                            // 保留 LLM 缓存，重抽取可复用（省钱）
                            "delete_llm_cache", false
                    // 请求体组装完毕
                    ))
                    // 发请求（业务上这里只拿到"删除任务已受理"，不代表删完）
                    .retrieve()
                    // 读响应体；这一步不读的话连接不会被释放
                    .bodyToMono(Map.class)
                    // 30s 超时兜底：不设的话 LightRAG 卡住时调用线程会一直阻塞
                    .timeout(java.time.Duration.ofSeconds(30))
                    // block() 把异步 Mono 拉回同步：本方法是给同步删文档流程用的
                    .block();
            // 走到这里说明请求成功：只代表任务已进后台队列，不代表物理清理已完成
            log.info("[LightRagClient] deleteDocument docId={} 已受理 → {}", docId, resp);
            // 告诉调用方"已受理"，调用方要自己等或重试才能确认真的删干净
            return true;
        // 任何异常（超时、404、连接失败）都归到这里
        } catch (Exception e) {
            // 打 warn 带上 docId，便于排查是哪个文档删除失败
            log.warn("[LightRagClient] deleteDocument 失败 (docId={}): {}", docId, e.getMessage());
            // 返回 false 让调用方决定是否重试
            return false;
        // catch 块结束
        }
    // deleteDocument 方法结束
    }

    /**
     * GET /documents/track_status/{track_id} —— 按上传批次查询抽取进度与文档 id。
     *
     * 注意路径必须带 /documents 前缀：
     *   真实端点是 lightrag/api/routers/document_routes.py 里的
     *     @router.get("/documents/track_status/{track_id}")
     *   早期这里写成 "/track_status/{id}"，请求恒定 404，
     *   而 404 又被 onErrorReturn 吞成空 Map，于是 docId 永远拿不到 ——
     *   这是"实体/关系数恒为 0"的直接原因之一。
     */
    public Mono<Map> pipelineStatus(String baseUrl, String workspace, String trackId) {
        // .uri(builder -> builder.path(...).build(trackId))
        //      路径模板的 {track_id} 用 build(trackId) 填
        return clientFor(baseUrl).get()
                // 路径模板里的 {track_id} 由 build(trackId) 填成真实值，少 /documents 前缀就会 404
                .uri(uriBuilder -> uriBuilder.path("/documents/track_status/{track_id}").build(trackId))
                // 进度是 workspace 维度的，带上头才能查到本主题的批次
                .header("LIGHTRAG-WORKSPACE", workspace)
                // 发请求
                .retrieve()
                // 解成 Map：里面有 documents[]（含 id/status）与 status_summary
                .bodyToMono(Map.class);
    // pipelineStatus(重载) 方法结束
    }

    /**
     * GET /documents/{doc_id}/validation —— 取这篇文档的校验报告 + 失败诊断。
     *
     * <p>与 {@link #validationReport(String, String)} 的区别：这里额外把上游
     * {@code diagnostic} 字段（失败诊断包，F7）单独取出来，供抽取失败时落
     * service_log 用。诊断包里带着"失败在哪一层 / 为什么 / 怎么办"，是运维
     * 事后复盘唯一能直接读的东西。
     *
     * @param baseUrl LightRAG 根地址
     * @param docId   LightRAG 文档 id（doc-<md5>）
     * @return 诊断包（Map）；文档没有诊断 / 上游不可达时返回 null
     */
    public Map<String, Object> failureDiagnostic(String baseUrl, String docId) {
        // docId 为空就没必要发请求
        if (docId == null || docId.isBlank()) return null;
        // try 包住整条链路：取诊断失败不该让抽取流程反过来失败
        try {
            // 复用校验报告端点：一次请求既拿报告又拿诊断
            Map<String, Object> raw = validationReport(baseUrl, docId)
                    // 10s 超时：诊断是低频查询，卡住时不该占住 worker 线程
                    .timeout(Duration.ofSeconds(10))
                    // 阻塞拿结果
                    .block();
            // 上游没给文档 / 没给诊断：没有诊断包
            if (raw == null || raw.isEmpty()) return null;
            // diagnostic 字段：结构化诊断包
            Object diagnostic = raw.get("diagnostic");
            // 不是 Map 就当没有（上游契约外的形状不硬猜）
            if (!(diagnostic instanceof Map)) return null;
            // 转成 Map<String, Object> 返回
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) diagnostic;
            return typed;
        // catch 分支：取诊断失败只留痕，不影响抽取主流程
        } catch (Exception e) {
            log.warn("[LightRagClient] 取失败诊断失败 (docId={}): {}", docId, e.getMessage());
            return null;
        // catch 结束
        }
    // failureDiagnostic 方法结束
    }

    /**
     * 阻塞轮询 track_status 直到状态到达终态，返回该文档的 id 与终态状态。
 *
 * <p>为什么需要它：{@link #awaitDocIdByTrackId(String, String, int)} 只回 doc_id，
 * 成功和失败拿到的是同一个值——壳因此无从判断"这篇文档到底抽成了没有"，
 * 失败也会一路走到 finishIngest 把状态置成 extracted。
 *
 * <p>本方法把终态一并带回来（{@code processed} / {@code failed}），调用方据此
 * 决定是走成功路径还是走失败路径（失败路径要落诊断到 service_log）。
 *
 * @param workspace  LIGHTRAG-WORKSPACE header
 * @param trackId    上传时返回的 track_id
 * @param maxPolls   最大轮询次数（每次间隔 2s）
 * @return Map：{@code {id, status}}；拿不到时 {@code id} 为空串
 */
    public Map<String, Object> awaitDocTerminalState(String workspace, String trackId, int maxPolls) {
        // 结果容器（保持字段顺序）
        Map<String, Object> out = new LinkedHashMap<>();
        // 默认：没查到任何东西
        out.put("id", "");
        // 默认状态：未知（调用方按"没到终态"处理）
        out.put("status", "");
        // 没有 track_id 就无从查询
        if (trackId == null || trackId.isBlank()) return out;
        // 轮询次数下限保 1
        int polls = Math.max(1, maxPolls);
        // 固定间隔轮询：每次查一帧状态，没到终态就睡 2s 再来
        for (int i = 0; i < polls; i++) {
            // try 包住单轮查询：网络抖动不该让整轮轮询直接失败退出
            try {
                // 查这一批次的状态，并立刻拉回同步结果
                Map<String, Object> body = pipelineStatus(singleBaseUrl, workspace, trackId)
                        // 单次查询 10s 超时：避免 LightRAG 卡住时把 worker 线程挂死
                        .timeout(java.time.Duration.ofSeconds(10))
                        // 查询失败（404/超时）返回空 Map，走下面的"还没解析完"分支继续下一轮
                        .onErrorReturn(java.util.Map.of())
                        // 阻塞拿结果
                        .block();
                // 响应体非空才有必要解析
                if (body != null) {
                    // 取出 documents 数组：每个元素是一篇文档的状态记录
                    Object docs = body.get("documents");
                    // 确实是非空数组才继续
                    if (docs instanceof java.util.List && !((java.util.List<?>) docs).isEmpty()) {
                        // 取第一条（上传批次默认一篇文档）
                        Object first = ((java.util.List<?>) docs).get(0);
                        // 元素必须是 Map 才谈得上有 id/status 字段
                        if (first instanceof Map) {
                            // 转成通配 Map 读取字段（值是 Object，不做强类型绑定）
                            Map<?, ?> doc = (Map<?, ?>) first;
                            // 取文档 id：这就是 LightRAG 侧的 doc_id
                            Object id = doc.get("id");
                            // id 缺失或空白时说明还没分配，继续等下一轮
                            if (id != null && !String.valueOf(id).isBlank()) {
                                // 取终态状态
                                String status = String.valueOf(doc.get("status"));
                                // 记下 id 与状态（即使还没到终态也记，超时后至少能给出值）
                                out.put("id", String.valueOf(id));
                                out.put("status", status);
                                // 终态判定：processed=抽取成功，failed=抽取失败，两者都不会再变
                                boolean terminal = "processed".equalsIgnoreCase(status)
                                        // 失败也算终态：状态不会再变成 processed，早点返回别白等两分钟
                                        || "failed".equalsIgnoreCase(status);
                                // 到终态就立刻返回，让调用方继续走成功 / 失败分支
                                if (terminal) return out;
                            // id 判断结束
                            }
                        // first 类型判断结束
                        }
                    // documents 数组判断结束
                    }
                // body 非空判断结束
                }
            // 单轮查询的异常全部吞掉：轮询本来就是"多试几次"的语义
            } catch (Exception ignore) { }
            // 睡 2 秒再查下一轮：间隔太短会打满 LightRAG，太长会让上传接口等太久
            try { Thread.sleep(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        // 轮询循环结束
        }
        // 轮询用完还没到终态：返回最后见到的状态
        return out;
    // awaitDocTerminalState 方法结束
    }

    /**
     * 阻塞轮询 track_status 直到状态到达终态（processed / failed），返回该文档的 doc_id。
     *
     * 为什么必须轮询?
     *   - lightrag 容器 /documents/upload 同步响应体只含 track_id，没有 doc_id
     *     （doc_id 是后台异步处理时生成并写到 doc_status）。
     *   - 但壳后面要给 Neo4j 节点打 topic_/sub_topic 额外 label，需要按 doc_id 过滤。
     *   - 通过 GET /track_status/{track_id} 拿到 documents[].id（=doc_id）。
     *
     * @param workspace  LIGHTRAG-WORKSPACE header
     * @param trackId    上传时返回的 track_id
     * @param maxPolls   最大轮询次数（默认 60 次 × 2s = 120s）
     * @return doc_id；超时或失败返回 ""
     */
    public String awaitDocIdByTrackId(String workspace, String trackId, int maxPolls) {
        // 没有 track_id 就无从查询：返空串表示"拿不到 doc_id"，调用方走兜底
        if (trackId == null || trackId.isBlank()) return "";
        // 轮询次数下限保 1：调用方传 0 或负数时也要至少查一次，否则必然返回空
        int polls = Math.max(1, maxPolls);
        // 超时兜底：即使没等到终态，也把最后见到的 docId 带回去
        String lastDocId = "";
        // 固定间隔轮询：每次查一帧状态，没到终态就睡 2 秒再来
        for (int i = 0; i < polls; i++) {
            // 单次查询用 try 包住：网络抖动不该让整轮轮询直接失败退出
            try {
                // 查这一批次的状态，并立刻拉回同步结果
                Map<String, Object> body = pipelineStatus(singleBaseUrl, workspace, trackId)
                        // 单次查询 10s 超时：避免 LightRAG 卡住时把 worker 线程挂死
                        .timeout(java.time.Duration.ofSeconds(10))
                        // 查询失败（404/超时）返回空 Map，走下面的"还没解析完"分支继续下一轮
                        .onErrorReturn(java.util.Map.of())
                        // 阻塞拿结果
                        .block();
                // 响应体非空才有必要解析
                if (body != null) {
                    // 取出 documents 数组：每个元素是一篇文档的状态记录
                    Object docs = body.get("documents");
                    // 只有确实是数组且至少一条记录时才解析，空数组说明这批还没入库
                    if (docs instanceof java.util.List && !((java.util.List<?>) docs).isEmpty()) {
                        // 上传批次默认一篇文档，取第一条就是本次上传的那篇
                        Object first = ((java.util.List<?>) docs).get(0);
                        // 元素必须是 Map 才谈得上有 id/status 字段
                        if (first instanceof Map) {
                            // 转成通配 Map 读取字段（值是 Object，不做强类型绑定）
                            Map<?, ?> doc = (Map<?, ?>) first;
                            // 取文档 id：这就是抽取完成后 Neo4j 节点上挂的 doc_id
                            Object id = doc.get("id");
                            // id 缺失或空白时说明还没分配，继续等下一轮
                            if (id != null && !String.valueOf(id).isBlank()) {
                                // 关键：不能拿到 id 就立刻返回。documents[].id 在 doc_status
                                // 入库时（还是 PENDING）就有了，此时抽取远未开始，Neo4j 里
                                // 一个节点都没有 —— 立即返回会让后面的打 label / 统计全部
                                // 落空（实体/关系数恒为 0 的元凶）。必须等到终态。
                                String status = String.valueOf(doc.get("status"));
                                // 终态判定：processed=抽取成功，failed=抽取失败，两者都不会再变
                                boolean terminal = "processed".equalsIgnoreCase(status)
                                        // 失败也算终态：状态不会再变成 processed，早点返回别白等两分钟
                                        || "failed".equalsIgnoreCase(status);
                                // 到终态就立刻返回 doc_id，让调用方继续打 label / 统计
                                if (terminal) return String.valueOf(id);
                                // 没到终态先记住这个 id：万一轮询耗尽，至少能还给调用方一个值
                                lastDocId = String.valueOf(id);
                            // id 判断结束
                            }
                        // first 类型判断结束
                        }
                    // documents 数组判断结束
                    }
                    // status_summary 为 null / documents 为空都属于正常现象（还没解析完），
                    // 继续轮询直到终态或超时。
                // body 非空判断结束
                }
            // 单轮查询的异常全部吞掉：轮询本来就是"多试几次"的语义
            } catch (Exception ignore) { }
            // 睡 2 秒再查下一轮：间隔太短会打满 LightRAG，太长会让上传接口等太久
            try { Thread.sleep(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        // 轮询循环结束
        }
        // 轮询用完还没到终态：返回最后见到的 doc_id（可能为空串）
        return lastDocId;
    // awaitDocIdByTrackId 方法结束
    }

    /* ============================================================
     * 同步（.block）便捷方法 —— EasyGraph 控制器少写几行
     * ============================================================ */
    /** 阻塞版 uploadFile（返回 Map；controller 用 .block() 等待）。 */
    public Map<String, Object> uploadFileBlocking(String workspace, byte[] bytes) {
        // 直接发单例 LightRAG 并 block 等结果：控制器线程同步拿返回体，省掉自己拼 baseUrl
        return uploadFile(lightragDefaultBaseUrl(), workspace, "upload.bin", bytes).block();
    // uploadFileBlocking 方法结束
    }
    /** 单例 LightRAG 默认 baseUrl（EasyGraph 配置文件里 LIGHTRAG_SINGLE_BASE_URL=http://lightrag-server:9621）。 */
    private String lightragDefaultBaseUrl() { return singleBaseUrl; }
    /** 暴露给 controller（外部类需要拼 baseUrl 时）。 */
    public String baseUrl() { return singleBaseUrl; }

    /* ============================================================
     * LightRAGClient.uploadDocument —— 包装 MultipartFile → 调 uploadFile，返回 {doc_id}
     * ============================================================ */
    /**
     * 把 Spring 的 MultipartFile 转给单例 LightRAG 上传，返回 {doc_id, ...}。
     *
     * 注：之前 LightRagClient 是反应式（WebClient Mono），controller 同步端点需要 .block()。
     *
     * @param file Spring MultipartFile
     * @param workspace LightRAG workspace（EasyGraph 中 = g00_master_all）
     * @return {doc_id, ...}（key 由 LightRAG 返回决定，这里兼容 doc_id / id）
     */
    public Map<String, Object> uploadDocument(org.springframework.web.multipart.MultipartFile file, String workspace) {
        // try 包住整个上传：读文件、发 HTTP 都可能出错，本方法统一用返回 Map 表达结果
        try {
            // 先读文件字节再走阻塞上传；文件名这里没传下去，LightRAG 侧统一记成 upload.bin
            Map<String, Object> r = uploadFileBlocking(workspace, file.getBytes());
            // 上游返回 null（如请求被中断）时兜一个空 Map，避免调用方 NPE
            if (r == null) r = Map.of();
            // 把 LightRAG 的原始返回交给调用方（含 track_id 等字段，由它自己取）
            return r;
        // 只有读文件阶段会抛 IOException（HTTP 阶段异常已在 uploadFileBlocking 内抛出运行时异常）
        } catch (java.io.IOException e) {
            // 文件读取失败 → 包成空 map，让 caller 当上传失败处理
            return Map.of("error", e.getMessage());
        // catch 块结束
        }
    // uploadDocument 方法结束
    }

// 类体结束
}
