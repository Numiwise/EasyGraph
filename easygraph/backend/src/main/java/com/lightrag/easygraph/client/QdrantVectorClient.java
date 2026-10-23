// 包声明：与 LightRagClient 等客户端同包，共享 WebClient 的使用范式
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * QdrantVectorClient —— EasyGraph 与 Qdrant 向量库的 HTTP REST 客户端
 * ============================================================================
 *
 * 一句话：用 HTTP REST 调 easygraph-qdrant（向量库）。
 *
 * 谁调它？
 *   - EasyGraph demo 当前没人直接调；保留给"将文件 chunk 写到向量库"等未来场景。
 *
 * 它依赖谁？
 *   - Spring WebClient
 *
 * 关键概念（给初学者看）
 *
 * (1) 为什么不直接用 Qdrant 官方 Java gRPC 客户端？
 *     Qdrant 的官方 Java SDK 历史只发 GitHub release，没上 Maven Central。
 *     走 HTTP REST 更轻量、依赖少。
 *
 * (2) WebClient.builder().baseUrl(...)   复用 LightRagClient 那种 client
 *     baseUrl = application.yml 里的 lightrag.qdrant.url（默认 http://127.0.0.1:6335）
 *
 * (3) qdrant 端点
 *     - /                     = GET  → {"title":"qdrant","version":"..."}
 *     - /collections/{c}/exists  = GET
 *     - /collections/{c}     = PUT  (size, distance)
 *     - /collections/{c}/points       = PUT  (upsert)
 *     - /collections/{c}/points/search = POST (vector, limit, with_payload)
 *
 * (4) Cosine distance
 *     余弦相似度。最适合 bge-m3 这种"语义向量"：方向对了大小无所谓。
 *
 * (5) "409 Conflict"
 *     启动 ensureCollection 时如果 collection 已存在，会 409。
 *     这其实是"好"的，告诉我们已经有了。catch 后继续走即可。
 *
 * ============================================================================
 */

// ObjectMapper —— Jackson 的 JSON ↔ Java 对象互转工具（构造 Qdrant request payload）
import com.fasterxml.jackson.databind.ObjectMapper;
// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Value —— Spring 注解，从 application.yml 注入字段
import org.springframework.beans.factory.annotation.Value;
// Component —— 标记本类是 @Component
import org.springframework.stereotype.Component;
// WebClient —— Spring WebFlux 的 HTTP 客户端（Qdrant HTTP REST 通信）
import org.springframework.web.reactive.function.client.WebClient;
// Mono —— Reactor 的"0..1 个元素流"（普通请求响应）
import reactor.core.publisher.Mono;

// PostConstruct —— 标记初始化方法（启动时检查 Qdrant collection 是否存在）
import jakarta.annotation.PostConstruct;
// LinkedHashMap —— 保留插入顺序的 HashMap
import java.util.LinkedHashMap;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;

/**
 * Qdrant 向量库客户端（HTTP REST）。
 *
 * EasyGraph demo 当前不直接用；保留给"将文件 chunk 写到向量库"等未来场景。
 */
@Component
// 向量库客户端：壳侧所有"向量写入 / 相似度召回"都从这里进出 Qdrant
public class QdrantVectorClient {

    // 日志句柄：collection 是否就绪、向量读写成败都在这里留痕
    private static final Logger log = LoggerFactory.getLogger(QdrantVectorClient.class);

    // ====== 配置（@Value 注入）======
    // Qdrant 的 REST 地址（lightrag.qdrant.url）：容器内是服务名，本机调试走宿主映射端口
    @Value("${lightrag.qdrant.url:http://127.0.0.1:6335}") private String qdrantUrl;
    // 集合名（lightrag.qdrant.collection）：一个集合绑定一套同维度向量，换 embedding 模型就得新建集合
    @Value("${lightrag.qdrant.collection:lightrag-vectors}") private String collection;
    // 向量维度（lightrag.llm.embedding-dim）：必须与 embedding 模型输出一致，bge-m3 是 1024
    @Value("${lightrag.llm.embedding-dim:1024}") private int dim;

    // WebClient：init() 里按 qdrantUrl 建好，之后所有向量读写都复用它，避免每次请求重新建连
    private WebClient http;
    // Jackson 序列化器（当前链路没用到，请求体由 WebClient 自动序列化，保留给以后手工解析响应）
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Spring 启动完调：建 WebClient + 确认 collection 存在。
     */
    @PostConstruct
    // 启动阶段把客户端准备好并自检集合：晚了集合不存在，第一批向量写入会直接失败
    public void init() {
        // builder().baseUrl(qdrantUrl) 配全局 baseUrl
        this.http = WebClient.builder().baseUrl(qdrantUrl).build();
        // 启动时自动 ensure collection
        ensureCollection();
        // 打印生效的地址/集合/维度：维度配错时写入会被 Qdrant 直接拒绝，这行日志是第一现场
        log.info("[QdrantVectorClient] initialized baseUrl={} collection={} dim={}",
                // 回显地址与集合名，方便对照 compose 里的容器
                qdrantUrl, collection, dim);
    // init 方法结束
    }

    /**
     * 启动时：检查 collection 是否存在；不存在就建。
     * Qdrant 的 distance=Cosine（余弦相似度）—— 最适合 bge-m3 这种语义向量。
     */
    public void ensureCollection() {
        // 自检全程吞异常：向量库没起来不该让整个应用起不来
        try {
            // GET /collections/{c}/exists 返 { "exists": true/false }
            Map exists = http.get()
                    // 存在性探测端点，比拉整个集合信息轻
                    .uri("/collections/{c}/exists", collection)
                    // 4xx/5xx 在这里抛异常
                    .retrieve()
                    // 响应是 {"exists": true/false}
                    .bodyToMono(Map.class)
                    // 任何错误（比如 collection 不存在）→ 当成"不存在"
                    .onErrorResume(e -> Mono.just(Map.of("exists", "error")))
                    // 同步等结果：启动阶段必须确定集合状态后才继续
                    .block();
            // exists 字段：true = 已存在
            Object status = exists == null ? null : exists.get("exists");
            // 已经存在就直接返回，重复创建会被 Qdrant 判冲突
            if (status != null && status.equals(true)) {
                // 已存在：打 debug 日志，不重建
                log.debug("[QdrantVectorClient] collection {} already exists", collection);
                // 集合已就绪，无需再发建集合请求，直接结束自检
                return;
            // 已存在判断结束
            }
            // 不存在：PUT /collections/{c} 建一个
            // body = { vectors: { size: 1024, distance: "Cosine" } }
            Map<String, Object> body = Map.of(
                    // vectors 描述集合里向量的结构：维度 + 距离度量，建好后不能改
                    "vectors", Map.of(
                            // size 必须等于 embedding 输出维度，否则写入时维度校验失败
                            "size", dim,
                            // Cosine：按方向比相似度，向量长度（文本长度）不影响得分
                            "distance", "Cosine"));
            // 发建集合请求
            http.put()
                    // 集合管理端点，PUT 即"创建"
                    .uri("/collections/{c}", collection)
                    // bodyValue 把 Java 对象自动 JSON 序列化
                    .bodyValue(body)
                    // 建失败（如已存在返 409）在这里抛异常
                    .retrieve()
                    // 响应体不关心，Map 接住避免反序列化报错
                    .bodyToMono(Map.class)
                    // 同步等建完：后面写入依赖集合已存在
                    .block();
            // 建成功才打 info，方便确认是"本次启动新建"还是"沿用已有集合"
            log.info("[QdrantVectorClient] created collection={} dim={}", collection, dim);
        // 建集合失败（已存在返 409、网络不通等）统一在这里兜住，继续启动
        } catch (Exception e) {
            // 任何异常（404 / 409 / 网络） → 打 warn，不阻断启动
            log.warn("[QdrantVectorClient] ensureCollection 失败: {}", e.getMessage());
        // catch 块结束
        }
    // ensureCollection 方法结束
    }

    /**
     * 连通性测试。/ 返 {"title":"qdrant","version":"x.y.z",...}。
     */
    public boolean ping() {
        // 探活失败不抛异常，统一返 false 给健康检查
        try {
            // 根路径返回服务版本信息，能拿到就说明 HTTP 层通了
            Map root = http.get().uri("/").retrieve().bodyToMono(Map.class).block();
            // 看有没有 version 字段
            return root != null && root.containsKey("version");
        // 探活失败（超时/连接拒绝/响应异常）都算"向量库不可用"
        } catch (Exception e) {
            // 连不上直接判不健康，调用方据此展示向量库状态
            return false;
        // catch 块结束
        }
    // ping 方法结束
    }

    /**
     * upsert 多个 point（id, vector, payload）。失败返 false。
     * points: List of Map{id, vector, payload}
     */
    public boolean upsertPoints(List<Map<String, Object>> points) {
        // 边界
        if (points == null || points.isEmpty()) return false;
        // 写入失败只返回 false，让上层决定是否重试，避免异常穿到抽取主流程
        try {
            // body = { points: [...] }
            Map<String, Object> body = new LinkedHashMap<>();
            // 批量点集：Qdrant 一条请求可写多条，减少网络往返
            body.put("points", points);
            // 发 upsert 请求：同 id 再写是覆盖，天然幂等
            http.put()
                    // 点写入端点
                    .uri("/collections/{c}/points", collection)
                    // 自动序列化成 JSON
                    .bodyValue(body)
                    // 维度/格式不对会在这里抛异常
                    .retrieve()
                    // 响应体不关心
                    .bodyToMono(Map.class)
                    // 同步等写完，调用方才能拿到真实成败
                    .block();
            // 没抛异常即认为写入成功
            return true;
        // 写入异常（维度不符/集合不存在/网络断）统一走这里，不让失败穿透到抽取主流程
        } catch (Exception e) {
            // 失败只打 debug：向量写入是辅助链路，刷 warn 会淹没有用日志
            log.debug("[QdrantVectorClient] upsert 失败: {}", e.getMessage());
            // 返回 false 让调用方跳过这批向量，不影响文档入库
            return false;
        // catch 块结束
        }
    // upsertPoints 方法结束
    }

    /**
     * 相似度搜索。
     *
     * 请求 body = { vector: List<Float>, limit: int, with_payload: true }
     * 响应 result 数组：[{id, score, payload}]
     */
    public List<Map<String, Object>> search(List<Float> queryVector, int topK) {
        // 检索失败返回空列表：召回为空比抛异常好，问答链路还能走别的通道
        try {
            // body 构造
            Map<String, Object> body = Map.of(
                    // 查询向量：必须与集合内向量同维度，否则 Qdrant 直接报错
                    "vector", queryVector,
                    // 返回条数上限：topK 越大上下文越全，但拼接后越可能超出 LLM 窗口
                    "limit", topK,
                    // 带上 payload：命中的文本/id 存在 payload 里，不带回来就没法还原原文
                    "with_payload", true);
            // 调 /points/search
            Map resp = http.post()
                    // 相似度检索端点（新版本叫 query/points，这里用的是兼容写法）
                    .uri("/collections/{c}/points/search", collection)
                    // 序列化请求体
                    .bodyValue(body)
                    // 集合不存在/维度不符在这里抛异常
                    .retrieve()
                    // 响应是 {"result": [...], "status": "ok"}
                    .bodyToMono(Map.class)
                    // 同步等检索结果
                    .block();
            // 提取 result 字段
            if (resp == null) return List.of();
            // 命中列表在 result 字段里
            Object result = resp.get("result");
            // result 是 List<...> 的话强转
            if (result instanceof List<?> l) {
                // 每条是 {id, score, payload}，上层按 score 排序/截断
                return (List<Map<String, Object>>) l;
            // result 类型判断结束
            }
            // 结构不符（如集合为空返回 null）时给空列表，别让上层 NPE
            return List.of();
        // 检索异常（超时/集合缺失/维度不符）统一降级成空结果
        } catch (Exception e) {
            // 检索失败只打 debug：调用方会降级成关键词/图谱召回
            log.debug("[QdrantVectorClient] search 失败: {}", e.getMessage());
            // 空结果让上层走降级路径，而不是整个问答失败
            return List.of();
        // catch 块结束
        }
    // search 方法结束
    }

    /** 当前使用的 collection 名称（排障/日志用）。 */
    public String collection() { return collection; }
// 类体结束
}
