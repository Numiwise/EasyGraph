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
// ConcurrentHashMap：baseUrl → WebClient 的缓存表需被多线程并发访问
import java.util.concurrent.ConcurrentHashMap;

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

    // =================== 查询 ===================

    /**
     * POST /query/text —— 单轮 LLM（不走 RAG）。
     * 容器内把 system + user 当消息喂回去。
     */
    public Mono<Map> queryText(String baseUrl, String workspace, String query, String systemPrompt) {
        // POST 路径 /query/text + query 参数
        return clientFor(baseUrl).post().uri(uriBuilder -> uriBuilder.path("/query/text")
                        // 问题文本走 URL 参数，WebClient 负责 URL 编码，中文问句不会被拼坏
                        .queryParam("query", query)
                        // 把 path 与参数合成最终 URI
                        .build())
                // LIGHTRAG-WORKSPACE 头告诉容器用哪个 workspace（lightrag 1.5.x 契约）
                .header("LIGHTRAG-WORKSPACE", workspace)
                // body = { system_prompt: "..." }
                .bodyValue(Map.of(
                        // Map.of 不接受 null 值，systemPrompt 为空时先用空串占位
                        "system_prompt", systemPrompt == null ? "" : systemPrompt
                // 请求体组装完毕
                ))
                // 真正发出请求并拿响应
                .retrieve()
                // 解成 Map：该端点返单个 JSON 对象，不用流式
                .bodyToMono(Map.class);
    // queryText 方法结束
    }

    /**
     * POST /query/data —— RAG 检索（同步 JSON）。
     * 包含 entities / relationships / chunks / references。
     */
    public Mono<Map> queryData(String baseUrl, String workspace, String query) {
        // 走 /query/data：只要检索结果（实体/关系/片段），不要 LLM 生成的答案，省 token
        return clientFor(baseUrl).post().uri(uriBuilder -> uriBuilder.path("/query/data")
                        // 问题同样作为 URL 参数传
                        .queryParam("query", query)
                        // 合成最终 URI
                        .build())
                // workspace 决定检索哪个主题的图与向量，漏传就会查到别的主题
                .header("LIGHTRAG-WORKSPACE", workspace)
                // 发请求（非 2xx 抛异常，由调用方的 onError 分支兜底）
                .retrieve()
                // 解成 Map：调用方自己取 entities / relationships / chunks
                .bodyToMono(Map.class);
    // queryData 方法结束
    }

    /**
     * POST /query/stream —— RAG 流式回答（NDJSON）。
     * 返 Flux<String>：每行一帧（NDJSON）。
     * accept(MediaType.APPLICATION_NDJSON) 告诉 WebClient 按 NDJSON 解析。
     */
    public Flux<String> queryStream(String baseUrl, String workspace, String query) {
        // 走 /query/stream：边检索边生成，逐帧把答案推回来，前端不用等整段生成完
        return clientFor(baseUrl).post().uri(uriBuilder -> uriBuilder.path("/query/stream")
                        // 问题作为 URL 参数传给 LightRAG
                        .queryParam("query", query)
                        // 合成最终 URI
                        .build())
                // workspace 是主题隔离开关，必须带，否则会在默认 workspace 上检索
                .header("LIGHTRAG-WORKSPACE", workspace)
                // 声明只接受 NDJSON：不写这行，服务端可能改回整包 JSON，Flux 就只剩一帧
                .accept(MediaType.APPLICATION_NDJSON)
                // 发请求；流式响应在这一步开始接收
                .retrieve()
                // 每个 NDJSON 行解成一个 String，形成逐帧推送的 Flux
                .bodyToFlux(String.class);
    // queryStream 方法结束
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
                .bodyToMono(Map.class);
    // uploadText 方法结束
    }

    /**
     * POST /documents/upload —— 文件上传（multipart/form-data）。
     *
     * 实现要点：
     *   - MultipartBodyBuilder 拼 [form field "file" + 文件内容]
     *   - 匿名 ByteArrayResource 覆写 getFilename() 返回原始名
     *   - BodyInserters.fromMultipartData(...) 转成 multipart body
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
                .bodyToMono(Map.class);
    // uploadFile 方法结束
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

    /* ============================================================
     * simpleLLM —— 直连 LLM（不依赖 LightRAG 检索链路），用于"AI 辅助决定子主题"等简单问答
     * ============================================================ */
    /**
     * 直发一个 prompt 给 LLM（MiniMax-M3 by default），返回纯文本答案。
     *
     * 用法：上传文件时让 LLM 帮选最贴子主题（用户要求"子主题可以 AI 辅助定"）。
     *
     * @param prompt   问题 + 选项列表
     * @param maxTokens 限制 token 数（避免烧 token）
     * @return 模型答案；失败时返 ""
     */
    public String simpleLLM(String prompt, int maxTokens) {
        // 整段包 try：拼参数、发请求、解析响应任何一步出错都返回空串，不让调用方炸
        try {
            // OpenAI 兼容 chat/completions 端点（直接从 LLM_BINDING_HOST + LLM_MODEL 拼）
            String base = System.getenv("LLM_BINDING_HOST");
            // 模型名同样从环境变量取，和 LightRAG / llm-service 共用一套配置
            String model = System.getenv("LLM_MODEL");
            // 鉴权用的 key：没有它请求必然 401
            String apiKey = System.getenv("LLM_BINDING_API_KEY");
            // 缺地址或 key 就直接放弃：这种配置错误重试也没用
            if (base == null || apiKey == null) return "";
            // 没配模型名时用默认模型兜底，避免请求体缺 model 被拒
            if (model == null) model = "MiniMax-M3";
            // 按 OpenAI 协议拼请求体：model + messages + 生成参数
            java.util.Map<String, Object> body = java.util.Map.of(
                // 指定用哪个模型
                "model", model,
                // 单条 user 消息：这个方法的场景就是"问一句，答一句"，不带 system
                "messages", java.util.List.of(java.util.Map.of("role", "user", "content", prompt)),
                // 限制生成 token 数，防止模型长篇大论烧额度
                "max_tokens", maxTokens,
                // 低温 0.2：分类/选型类任务要稳定，不要发散
                "temperature", 0.2
            // 请求体组装完毕
            );
            // 临时建一个 WebClient：只在这一处用，不复用缓存表（避免污染 LightRAG 的 baseUrl 缓存）
            org.springframework.web.reactive.function.client.WebClient wc = org.springframework.web.reactive.function.client.WebClient.builder()
                    // 根地址 + Authorization 头在这里一次性配好，后面只管发请求
                    .baseUrl(base).defaultHeader("Authorization", "Bearer " + apiKey).build();
            // 发 POST /chat/completions 并同步拿响应
            java.util.Map resp = wc.post()
                    // OpenAI 兼容协议的固定路径；base 里若已带 /v1，拼出来就是 /v1/chat/completions
                    .uri("/chat/completions")
                    // 请求体是 JSON
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    // 放入上面拼好的 body
                    .bodyValue(body)
                    // 真正发出请求
                    .retrieve()
                    // 解成 Map：只关心 choices[0].message.content
                    .bodyToMono(java.util.Map.class)
                    // 20s 超时：LLM 慢响应时不能把调用线程无限挂住
                    .timeout(java.time.Duration.ofSeconds(20))
                    // 超时/非 2xx 都转成空 Map，走下面的"返回空串"分支
                    .onErrorReturn(java.util.Map.of())
                    // 阻塞等结果
                    .block();
            // 响应为空（超时或报错）→ 返回空串，调用方按"没答案"处理
            if (resp == null) return "";
            // 取 choices 数组：OpenAI 协议的候选回复列表
            Object choices = resp.get("choices");
            // 不是数组或为空说明服务端没给出候选（可能被限流或返回了错误体）
            if (!(choices instanceof java.util.List) || ((java.util.List) choices).isEmpty()) return "";
            // 只取第一个候选（temperature 已调低，第一个就是想要的）
            Object first = ((java.util.List) choices).get(0);
            // 结构不符合预期就放弃，避免后面强转抛 ClassCastException
            if (!(first instanceof java.util.Map)) return "";
            // 候选里的 message 字段才是真正的回复对象
            Object message = ((java.util.Map) first).get("message");
            // message 不是对象说明返回体格式不对
            if (!(message instanceof java.util.Map)) return "";
            // content 就是模型输出的纯文本
            Object content = ((java.util.Map) message).get("content");
            // 取到内容去首尾空白；null 时返回空串
            return content == null ? "" : String.valueOf(content).trim();
        // 兜底：任何未预料异常都不向上抛，保持本方法"永不失败"的约定
        } catch (Exception e) {
            // 返回空串让调用方（如 AI 辅助选子主题）走本地兜底逻辑
            return "";
        // catch 块结束
        }
    // simpleLLM 方法结束
    }
// 类体结束
}