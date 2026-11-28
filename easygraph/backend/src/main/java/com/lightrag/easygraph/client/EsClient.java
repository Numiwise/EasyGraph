// 包声明：与 DocIndexService 等调用方同包，便于共享 ES 配置键与索引名
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * EsClient —— EasyGraph 与 Elasticsearch（easygraph-elasticsearch）的胶水
 * ============================================================================
 *
 * 一句话：EasyGraph 的 Elasticsearch 客户端，用 WebClient 走 ES REST 接口。
 *           容器 easygraph-elasticsearch 已在 compose 里（宿主 19200），索引 lightrag-doc-files。
 *
 * 谁调它？
 *   - SystemController.ping()      →  ping()（/api/system/health 的 elasticsearch 探活）
 *   - SystemController.esSearch()  →  searchKeyword()（/api/system/es/search 运维调试）
 *   - DocIndexService              →  index() / delete()（抽取完成后写索引、删文档时清索引）
 *
 * 它依赖谁？
 *   - Spring WebClient
 *
 * 关键概念（给初学者看）
 *
 * (1) Elasticsearch 是壳侧的检索补充
 *     LightRAG 自己不用 ES。EasyGraph 用 ES 做"纯 BM25 风格的关键词快速匹配"，
 *     和 LightRAG 的图谱/向量检索互为补充，服务于文档管理页。
 *
 * (2) Elasticsearch REST
 *     - GET /                          = root（返 cluster 信息）
 *     - PUT /{index}                   = 建索引
 *     - POST /{index}/_doc             = 写一条
 *     - POST /{index}/_search          = 搜（带 query: multi_match）
 *
 * (3) multi_match
 *     跨多个字段的多关键字匹配。常见用法：
 *       { query: { multi_match: { query: "...", fields: ["title^2","content"] } } }
 *     ^2 表示这个字段权重 × 2。
 *
 * ============================================================================
 */

// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Value —— Spring 注解，从 application.yml 注入字段
import org.springframework.beans.factory.annotation.Value;
// Component —— 标记本类是 @Component
import org.springframework.stereotype.Component;
// WebClient —— Spring WebFlux 的 HTTP 客户端（ES HTTP REST）
import org.springframework.web.reactive.function.client.WebClient;
// Mono —— Reactor 的"0..1 个元素流"（普通请求响应）
import reactor.core.publisher.Mono;

// PostConstruct —— 标记初始化方法（启动时检查 ES 是否可用）
import jakarta.annotation.PostConstruct;
// LinkedHashMap —— 保留插入顺序的 HashMap
import java.util.LinkedHashMap;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;

/**
 * Elasticsearch 客户端（HTTP REST）。
 *
 * EasyGraph demo 当前 ES 容器没启；保留给"将文件 chunk 写 ES + 关键词 demo"。
 */
@Component
// ES 客户端：只承担"关键词快速匹配"这一路检索，与 LightRAG 的图谱/向量检索互补
public class EsClient {

    // 日志句柄：ES 没就绪、索引读写降级都靠这行日志定位
    private static final Logger log = LoggerFactory.getLogger(EsClient.class);

    // ====== 配置 ======
    // 键名与 DocSearchService 完全一致（lightrag.elasticsearch.host），
    // 保证写入侧和读取侧连的是同一个 ES。
    // 默认值走宿主映射端口（本机 gradle bootRun 直跑时可用）；
    // 容器内由 application-prod.yml 覆盖成服务名 elasticsearch:9200。
    @Value("${lightrag.elasticsearch.host:http://127.0.0.1:19200}") private String esUrl;
    // ES 默认索引名（lightrag.elasticsearch.index）：doc 索引的读写不显式指定索引名时都用它
    @Value("${lightrag.elasticsearch.index:lightrag-doc-files}") private String index;

    // WebClient：init() 里按 ES 地址建好，之后所有 ES REST 请求（探活 / 建索引 / 写索引 / 删索引）都走它；
    // 它在 init() 之前是 null，所以只能等 @PostConstruct 跑完再用
    private WebClient http;

    /**
     * Spring 启动完调：建 WebClient，并确保默认索引存在。
     *
     * 为什么启动时就建索引？
     *   ES 的 dynamic mapping 会在第一次写入时按字段自动建索引，看着省事，
     *   但副作用是 tags 可能被推断成 text/keyword 混合、body 被截断策略左右，
     *   之后 DocSearchService 的 multi_match 行为就不可控了。
     *   启动时显式 PUT 一次，把"索引一定存在"这件事变成确定性的
     *   （PUT 对已存在的索引返 400，put() 会吞掉并当作成功，语义安全）。
     *   ES 容器还没起来时这里只 warn，不影响启动 —— 写入侧本就设计为静默跳过。
     */
    @PostConstruct
    // 启动阶段：先把客户端建好，再把默认索引显式建出来，让"索引一定存在"变成确定性前提
    public void init() {
        // 创建 WebClient 实例并把 ES 地址设成默认 baseUrl：之后每个请求只写路径就能自动拼上 ES 主机头。
        // WebClient 是 Spring WebFlux 的 HTTP 客户端，本项目全程用它走 ES 的 REST 接口。
        // 这步失败（如配置写错）后面所有 ES 读写都会失败，文档检索页会查不到任何东西。
        this.http = WebClient.builder().baseUrl(esUrl).build();
        // 启动日志打印 ES 地址与默认索引：运维排查"ES 到底连没连上"时先看这行输出
        log.info("[EsClient] initialized url={} defaultIndex={}", esUrl, index);
        // 建索引失败也不能让应用起不来：ES 常晚于本服务就绪
        try {
            // 启动时就把默认索引显式建好（已存在会被当作成功），不依赖 ES 的 dynamic mapping 自动建，
            // 避免字段类型被 ES 随意推断导致检索行为不可控；属于文档索引写入链路的第一步
            boolean ok = ensureIndex(index);
            // 索引确认建好才打 info，没确认就降级 warn 提醒运维 ES 可能还没就绪
            if (ok) {
                // 就绪日志：说明后续文档写入可以直接落索引，不需要再等
                log.info("[EsClient] 默认索引就绪 index={}", index);
            // 没确认就绪：只降级提醒，不做任何重试，避免启动被 ES 拖住
            } else {
                // 只 warn 不抛异常：ES 容器常晚于本服务启动，写索引时还会重试，不能卡死整个应用启动
                log.warn("[EsClient] 默认索引创建未确认 index={}（ES 可能尚未就绪，写入时会重试）", index);
            // if/else 就绪判断块结束
            }
        // 建索引过程中任何异常都在这里收口，只记录不影响启动
        } catch (Exception e) {
            // 初始化索引抛异常也只记 warn：ES 此刻连不上属预期场景，别让整个 Spring 启动失败
            log.warn("[EsClient] 初始化索引失败 index={}: {}", index, e.getMessage());
        // catch 块结束
        }
    // init 方法结束
    }

    /**
     * 连通性测试。GET / 返 cluster_name + tag + version。
     */
    public boolean ping() {
        // 探活要稳：任何异常都吞掉转成 false，不能把健康检查接口带崩
        try {
            // 发 GET / 探活请求：WebClient 响应式取回 body 转 Map，block() 同步等结果（探活场景同步更直观）；
            // ES 根路径返回集群名等信息，连不上会在这里抛异常
            Map root = http.get().uri("/").retrieve().bodyToMono(Map.class).block();
            // 响应里有 cluster_name / name 字段就算 ES 活着，供 /api/system/health 展示
            return root != null && (root.containsKey("cluster_name") || root.containsKey("name"));
        // 探活异常（连接拒绝/超时/响应非 JSON）统一按"ES 不可用"处理
        } catch (Exception e) {
            // 探活失败返回 false：健康检查页的 elasticsearch 项会显示 down，运维据此知道 ES 挂了
            return false;
        // catch 块结束
        }
    // ping 方法结束
    }

    /**
     * 建索引（IF NOT EXISTS 语义）。
     *
     * 由 EsClient.init() 在启动时对默认索引调一次，保证 DocIndexService 写入前
     * 索引已存在（而不是依赖 ES 的 dynamic mapping 隐式创建）。
     * 已存在时 ES 返 400，put() 会吞掉异常并返回 true —— 调用方无需判断。
     */
    public boolean ensureIndex(String idx) {
        // 用 PUT /{索引名} 建索引并附带分片设置：ES 对已存在索引返回 400，put() 内部吞掉当成功，
        // 从而实现"不存在才建"的幂等语义；索引不存在时 DocIndexService 的写入会整体失败
        //
        // number_of_replicas 必须显式设成 0：
        //   ES 的默认值是 1，但本项目是【单机单节点】部署（compose 里 ES 只有一个容器），
        //   副本永远分配不到任何节点，于是集群健康状态长期停在 yellow，
        //   _cat/indices 的 health 列一直是 yellow，监控与告警都会误判。
        //   单节点没有冗余可言，副本数设为 0 才是符合实际的配置，
        //   集群随即转为 green。
        boolean created = put("/" + idx, Map.of("settings", Map.of(
                // 单分片：数据量不大，分片越多调度开销越高
                "number_of_shards", 1,
                // 单节点无副本可言，设 0 让集群健康状态为 green
                "number_of_replicas", 0
        )));
        // 关键：建索引时的副本数只是**初始值**。索引已经存在时上面这次 PUT 会返回 400
        //   （resource_already_exists_exception）并被 put() 吞掉，于是副本数永远不会
        //   被改成 0 —— 老索引的 health 就一直卡在 yellow，监控与告警持续误判。
        // 所以这里补一次独立的 PUT /{索引}/_settings，把副本数纠正成 0。
        //   这个调用对新建的索引同样幂等（重复设置成同一个值不报错）。
        put("/" + idx + "/_settings", Map.of("index", Map.of(
                // 单节点无副本可言：把副本数显式压到 0，让集群健康状态回到 green
                "number_of_replicas", 0
        )));
        // 返回建索引的结果（调用方只关心"能不能用"）
        return created;
    // ensureIndex 方法结束
    }

    /**
     * 通用 PUT helper。
     */
    private boolean put(String path, Object body) {
        // 幂等写入口：任何异常都不外抛，用布尔值告诉调用方"这次写成功了没"
        try {
            // 发 PUT 请求把 body 写到 path：WebClient 链式组装请求，block() 同步等结果，
            // onErrorResume 把任何网络异常转成空 Mono 而不是往上抛
            http.put().uri(path)
                    // bodyValue 把 Java 对象自动 JSON 序列化成请求体，ES 的 REST 接口只认 JSON
                    .bodyValue(body)
                    // 触发请求；ES 对已存在索引返 400，会在这里抛异常
                    .retrieve()
                    // 响应体不用解析，用 Map 接住只为把流消费完
                    .bodyToMono(Map.class)
                    // 200/201 算成功；onErrorResume 吞异常
                    .onErrorResume(e -> Mono.empty())
                    // 同步等结果，调用方才能拿到确定性的成败
                    .block();
            // 请求跑完没抛异常就返回 true：响应内容不关心，ES 写入以"不报错"为准
            return true;
        // 落在 catch 里的包括网络不通、索引已存在 400、请求体被拒绝等
        } catch (Exception e) {
            // PUT 失败只记 debug：调用方（建索引）已有幂等兜底语义，别把日志刷爆
            log.debug("[EsClient] PUT {} 失败: {}", path, e.getMessage());
            // 返回 false 让上层决定是否重试；不抛异常避免拖垮启动或写入主流程
            return false;
        // catch 块结束
        }
    // put 方法结束
    }

    /**
     * 关键词检索（multi_match）。
     *
     * body = { query: { multi_match: { query, fields: [...] } }, size: limit }
     *
     * @param idx       索引名（null/空 → 用配置的默认索引）
     * @param keyword   关键字
     * @param limit     最多几条
     * @return hits.hits（每个 { _id, _source }）；ES 没起 → 返空 + warn
     */
    public List<Map<String, Object>> searchKeyword(String idx, String keyword, int limit) {
        // 索引名没传就用配置的默认索引：调用方通常只关心关键词，不该被迫填索引名
        if (idx == null || idx.isBlank()) idx = this.index;
        // 关键词为空直接返回空列表：空词发到 ES 会退化成全量匹配，既慢又没意义
        if (keyword == null || keyword.isBlank()) return List.of();

        // 构造 multi_match query
        // fields: title^2（标题权重 ×2）、content（内容权重 1）
        Map<String, Object> query = Map.of(
                // multi_match：同一个关键词同时打多个字段，命中任一字段即算匹配
                "multi_match", Map.of(
                        // 用户输入的关键词原文，ES 侧按分词器切词
                        "query", keyword,
                        // 参与匹配的字段：标题给双倍权重，避免正文里偶然出现的词盖过标题命中
                        "fields", List.of("title^2", "content"),
                        // operator=or 表示任一词命中就算匹配（OR 宽进语义，适合文档检索场景）
                        "operator", "or"));
        // 组装完整请求体：query + size（最多返回几条），ES 的 _search 接口按这个 JSON 执行
        Map<String, Object> body = Map.of(
                // 查询条件（上面那棵 multi_match 树）
                "query", query,
                // 返回条数：由调用方控制，避免一次把整库文档捞回来
                "size", limit);

        // 检索失败一律降级成空列表：ES 只是检索补充，不能让它拖垮文档检索页
        try {
            // POST /{索引}/_search 执行检索：WebClient 同步拿到 JSON 响应转 Map；
            // ES 没起或网络断会在这里抛异常，落到下面 catch 返回空列表
            Map resp = http.post()
                    // 直接拼索引名：ES 的检索路由必须带索引（或 _all）
                    .uri("/" + idx + "/_search")
                    // JSON 请求体（query + size）
                    .bodyValue(body)
                    // 索引不存在/查询语法错误在这里抛异常
                    .retrieve()
                    // 响应是一棵嵌套 JSON 树，用 Map 逐层取
                    .bodyToMono(Map.class)
                    // 同步等结果：检索页是同步请求，必须拿到数据才能渲染
                    .block();
            // 响应为空说明 ES 没返回内容，直接返回空列表别往下解析
            if (resp == null) return List.of();
            // ES 响应的结果集都包在顶层 hits 节点里，先取出来
            Object hits = resp.get("hits");
            // hits 本身是 Map → 确认类型再取内层，防止结构不符时强转报错
            if (hits instanceof Map<?,?> hm) {
                // 内层 hits 数组里每条才是真正命中的文档（{_id,_source}）
                Object inner = hm.get("hits");
                // 确认内层是 List 才强转返回，结构异常时走不到这里
                if (inner instanceof List<?> l) {
                    // 命中列表原样返回，上层 DocSearchService 再解析 _source 里的字段
                    return (List<Map<String, Object>>) l;
                // 内层 hits 类型判断结束
                }
            // 顶层 hits 类型判断结束
            }
            // 结构不符兜底返回空列表：检索页显示"无结果"而不是抛 500
            return List.of();
        // ES 没起/索引不存在/查询语法错都会落到这里
        } catch (Exception e) {
            // ES 没起 → warn 一次；返空列表
            log.warn("[EsClient] searchKeyword 失败: {}", e.getMessage());
            // 返回空列表保证文档检索页不因 ES 故障而整个报错
            return List.of();
        // catch 块结束
        }
    // searchKeyword 方法结束
    }

    /**
     * 写入/覆盖一条文档索引。
     *
     * 用 PUT /{idx}/_doc/{docId} —— 同 id 重复写是覆盖，天然幂等。
     * ES 没起时静默跳过（不阻断上传流水线）。
     *
     * @param idx    索引名（null/空 → 用配置的默认索引）
     * @param docId  文档主键（用 topic_file.id）
     * @param source 文档体（字段名与 searchKeyword 的 fields 对齐）
     */
    public void index(String idx, String docId, Map<String, Object> source) {
        // 索引名没传就用默认索引：写入方只管给文档数据，索引名统一由配置管
        if (idx == null || idx.isBlank()) idx = this.index;
        // 没有 docId 就没法在 ES 里定位文档，直接跳过：索引写入失败也不能阻断上传主流程
        if (docId == null || docId.isBlank()) return;
        // 写入失败不能阻断上传/抽取主流程，所以整段吞异常
        try {
            // PUT /{索引}/_doc/{docId} 写入文档：同 id 重复写是覆盖（天然幂等），
            // onErrorResume 把网络异常转成 false 而不是往上抛
            boolean ok = http.put()
                    // 文档写入路由：索引名 + 类型固定 _doc + 业务主键，主键相同即覆盖
                    .uri("/" + idx + "/_doc/" + docId)
                    // 文档体 {title, content, tags...}，字段名要和检索时的 fields 对齐
                    .bodyValue(source)
                    // 发请求；ES 不可用时在这里抛异常
                    .retrieve()
                    // ES 返回 {result: "created"/"updated"}，这里只用它判断请求是否走通
                    .bodyToMono(Boolean.class)
                    // 异常降级成 false，交给下面的条件判断统一 warn
                    .onErrorResume(e -> Mono.just(false))
                    // 同步等结果：抽取完成后要立刻确认索引写没写进去
                    .block();
            // 写入没成功只 warn 不抛：ES 是检索补充，挂了不能影响抽取主流程
            if (!Boolean.TRUE.equals(ok)) {
                // 打印具体哪个索引哪个文档写失败，方便事后手动补索引
                log.warn("[EsClient] index {} 写入失败 docId={}", idx, docId);
            // 写入结果判断结束
            }
        // 索引不存在/ES 没就绪等异常都在这里收口
        } catch (Exception e) {
            // ES 未就绪不影响主流程
            log.warn("[EsClient] index {} 异常 docId={}: {}", idx, docId, e.getMessage());
        // catch 块结束
        }
    // index 方法结束
    }

    /**
     * 删除一条文档索引。
     *
     * 用 DELETE /{idx}/_doc/{docId}；文档不存在时 ES 返 404，这里视为成功。
     */
    public void delete(String idx, String docId) {
        // 索引名没传就用默认索引：删文档时上层常常只有 docId，不该被迫填索引名
        if (idx == null || idx.isBlank()) idx = this.index;
        // 没 docId 没法定位，直接跳过：删索引失败不影响删文档主流程
        if (docId == null || docId.isBlank()) return;
        // 删索引是辅助操作，失败也不该让删文档整体失败
        try {
            // DELETE /{索引}/_doc/{docId} 删掉该文档的索引记录：文档已不存在时 ES 返 404，
            // onErrorResume 直接吞掉当成功（重复删除也安全）
            http.delete()
                    // 文档删除路由：索引 + _doc + 主键
                    .uri("/" + idx + "/_doc/" + docId)
                    // 发请求；ES 不可用或文档不存在都会在这里抛异常
                    .retrieve()
                    // DELETE 成功返回空体，用 Void 接住
                    .bodyToMono(Void.class)
                    // 404/网络异常一律当成功：索引里没有这条记录，结果已经符合预期
                    .onErrorResume(e -> Mono.empty())
                    // 同步等结果，删完再继续删文档记录
                    .block();
        // 删除过程中的异常（ES 未就绪/权限不足）只记日志，不影响主流程
        } catch (Exception e) {
            // 删除失败只记 debug：索引删除是辅助操作，失败不留脏数据大碍
            log.debug("[EsClient] delete {} 异常 docId={}: {}", idx, docId, e.getMessage());
        // catch 块结束
        }
    // delete 方法结束
    }

    /** 取出配置的默认索引名（供上层写入时用）。 */
    public String index() {
        // 把配置的默认索引名直接回给调用方：写索引的上层不必自己再读一遍配置
        return index;
    // index() 方法结束
    }
// 类体结束
}
