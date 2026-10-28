// 定义当前类所属的 Java 包路径（search 包存放文档索引与检索逻辑）
package com.lightrag.easygraph.search;

/*
 * ============================================================================
 * DocSearchService —— EasyGraph 文档检索服务（Elasticsearch 包装）
 * ============================================================================
 *
 * 一句话：用 Elasticsearch 做多字段全文检索 topic_file 的元数据 + 文件内容标记。
 *
 * 谁用？
 *   - DocController.search()      GET /api/docs/search?q=...&topicId=...
 *
 * 它依赖谁？
 *   - Spring WebClient           —— 异步 HTTP 客户端（来自 spring-boot-starter-webflux）
 *
 * 关键概念（给初学者看）
 *
 * (1) ES 索引设计
 *     实际生产里会把 topic_file 全量同步到 ES 索引（lightrag-doc-files），字段：
 *       id           topic_file 主键
 *       topic_id     主题
 *       sub_topic_id 子主题
 *       filename     文件名
 *       share_key    跨主题共享键
 *       status       pending / processing / extracted / failed
 *       content_hash sha256
 *       chunks_count 段落数
 *       updated_at   更新时间
 *       tags         逗号分隔的实体类型（从 LightRAG 抽取结果提取）
 *       body         文件前 N 字符（用于多字段命中）
 *
 *     EasyGraph 简化：索引由 DocIndexService 在抽取成功后写入（`index()`），
 *     字段为 filename / tags / body；本类用 multi_match 对这 3 个字段评分检索。
 *     索引缺失或未命中时，search() 回退 MySQL 模糊匹配（见 (3)）。
 *
 * (2) WebClient
 *     Spring 6 自带非阻塞 HTTP 客户端，比 RestTemplate 更轻（不用 OkHttp）。
 *     这里 WebClient.Builder().build() 临时创建，Spring 会缓存连接池。
 *
 * (3) 失败兜底
 *     ES 不可用 / 端口不通时，search() 返空 list 而不是抛异常，
 *     让前端降级（"未启用检索"提示）。
 *
 * ============================================================================
 */

// JsonNode —— Jackson 的 JSON 树节点（解析 ES 响应的 hits 结构用）
import com.fasterxml.jackson.databind.JsonNode;
// ObjectMapper —— Jackson 核心类（Map ↔ JSON 转换）
import com.fasterxml.jackson.databind.ObjectMapper;
// TopicFile —— 文档实体（MySQL 兜底查询返回的数据类型）
import com.lightrag.easygraph.domain.TopicFile;
// TopicFileMapper —— 文档表 DAO（MySQL 兜底检索用）
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// PostConstruct —— JSR-250 注解：Bean 依赖注入完成后自动执行标注的初始化方法
import jakarta.annotation.PostConstruct;
// Logger —— SLF4J 日志门面接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 工厂类
import org.slf4j.LoggerFactory;
// Value —— Spring 属性注入注解（ES 主机地址配置）
import org.springframework.beans.factory.annotation.Value;
// Component —— Spring 泛型构造型注解：注册为容器 Bean
import org.springframework.stereotype.Component;
// WebClient —— Spring WebFlux 的非阻塞 HTTP 客户端（调 ES REST API 用）
import org.springframework.web.reactive.function.client.WebClient;
// Mono —— Reactor 响应式发布者（0..1 个元素），WebClient 返回值类型
import reactor.core.publisher.Mono;

// Duration —— 时间长度类型（WebClient 超时设置）
import java.time.Duration;
// ArrayList —— 可变列表
import java.util.ArrayList;
// LinkedHashMap —— 保持插入顺序的 Map（响应 JSON 字段顺序稳定）
import java.util.LinkedHashMap;
// List —— 列表接口
import java.util.List;
// Map —— 查询体与响应体容器
import java.util.Map;

/**
 * 文档检索：基于 Elasticsearch 的多字段匹配。
 */
// @Component 注册为 Spring Bean，供 DocController 注入使用
@Component
// 声明 DocSearchService 类
public class DocSearchService {

    // SLF4J Logger：以本类名为名字创建日志对象
    private static final Logger log = LoggerFactory.getLogger(DocSearchService.class);

    // ES 索引名。必须与 DocIndexService 的 index 保持一致
    // 类常量：读侧固定的 ES 索引名，与写入侧配置保持一致
    private static final String INDEX = "lightrag-doc-files";

    // 依赖注入：MySQL 文档表 DAO（ES 不可用时的兜底检索）
    private final TopicFileMapper topicFileMapper;
    // 私有 ObjectMapper：本类专用的 JSON 工具（构造时 new，非容器 Bean）
    private final ObjectMapper json = new ObjectMapper();

    // 从配置读 ES 主机地址，冒号后是未配置时的默认值
    @Value("${lightrag.elasticsearch.host:http://elasticsearch:9200}")
    // ES 主机地址字段：WebClient 的 baseUrl
    private String esHost;
    // WebClient 字段：init() 里构造完成前为 null（调 search 时判空走 MySQL 兜底）
    private WebClient webClient;

    // 构造器注入：Spring 自动传入 TopicFileMapper Bean
    public DocSearchService(TopicFileMapper topicFileMapper) {
        // 保存 MySQL DAO 引用
        this.topicFileMapper = topicFileMapper;
    // 构造器的右花括号
    }

    // @PostConstruct：依赖注入完成后执行一次，比构造器更适合拿 @Value 注入的配置
    @PostConstruct
    // 初始化方法：构造 WebClient
    public void init() {
        // 用 baseUrl 构造 WebClient（连接池自动管理）
        // builder 模式：设好 baseUrl，后续请求只写相对路径（如 /index/_search）
        this.webClient = WebClient.builder().baseUrl(esHost).build();
        // info 级别记录初始化结果，便于确认 ES 配置生效
        log.info("[DocSearchService] ES 检索服务初始化 host={} index={}", esHost, INDEX);
    // init 方法的右花括号
    }

    /**
     * 多字段检索。
     *
     * @param q        关键词（NULL/空时不做 ES 查询，只走 MySQL 模糊匹配）
     * @param topicId  按主题过滤（NULL = 全部）
     * @param status   按状态过滤（NULL = 全部）
     * @param shareKey 按 share_key 过滤（NULL = 全部）
     * @param limit    上限
     * @return 命中的 TopicFile 列表 + 来源标记（"ES" / "MySQL"）
     */
    // 对外检索入口：优先 ES，失败/无关键词时回退 MySQL
    public Map<String, Object> search(String q, String topicId, String status, String shareKey, int limit) {
        // 1) 优先尝试 ES 检索（按 q 关键词 + 多字段）
        // 有关键词且 WebClient 已初始化才走 ES
        if (q != null && !q.isBlank() && webClient != null) {
            // try 包住整个 ES 调用：任何异常都降级到 MySQL，不让检索接口 500
            try {
                // 走 ES 多字段检索主路径
                return searchViaEs(q, topicId, status, shareKey, limit);
                // ES 调用异常：记录 warn 后落兜底
            } catch (Exception e) {
                // warn 级别记录失败原因，保留排障线索
                log.warn("[DocSearchService] ES 检索失败，回退 MySQL 模糊匹配: {}", e.getMessage());
            // ES 调用 try/catch 的右花括号
            }
        // 有关键词分支 if 的右花括号
        }
        // 2) 兜底：MySQL 模糊匹配（filename / topic_id / share_key）
        // 无关键词 / ES 不可用 / ES 返回空，全部落 MySQL 兜底
        return searchViaMysql(q, topicId, status, shareKey, limit);
    // search 方法的右花括号
    }

    /**
     * ES 检索：multi_match 多字段评分（filename / body / tags）
     */
    // ES 主路径：拼 DSL 查询体 → POST _search → 解析 hits
    private Map<String, Object> searchViaEs(String q, String topicId, String status, String shareKey, int limit) {
        // 顶层查询体 Map（size + query 两个字段）
        Map<String, Object> query = new LinkedHashMap<>();
        // size：返回条数，夹在 1..100 之间（ES 默认上限保护）
        query.put("size", Math.max(1, Math.min(limit, 100)));

        // bool 查询体：ES 的 bool 只接受 must / should / filter / must_not 作为子句键，
        // 而且每个子句的值必须是【数组】。
        // 曾经的写法是把 multi_match 直接塞进 bool 里（当成一个键），
        // ES 会返回 400 "[bool] unknown field [multi_match]"，
        // 异常被下面的 onErrorResume 吞掉 → resp == null → 静默降级到 MySQL 兜底。
        // 后果：ES 明明有数据，检索却恒定走 mysql-fallback，
        //       而 MySQL 兜底只对 filename / topic_id 做整串子串匹配，
        //       查正文里的中文词永远 0 条。
        Map<String, Object> boolQuery = new LinkedHashMap<>();

        // must 子句数组：主搜索（filename / body / tags）
        // multi_match：对多个字段分别评分取最优（best_fields 模式）
        boolQuery.put("must", List.of(Map.of(
                "multi_match", Map.of(
                        // 用户关键词
                        "query", q,
                        // 字段权重：文件名^3 > 标签^2 > 正文，标题命中排前
                        "fields", List.of("filename^3", "tags^2", "body"),
                        // best_fields：取评分最高的那个字段的得分作为文档得分
                        "type", "best_fields"
                // multi_match 子句组装完毕
        ))));

        // filter: 主题 / 状态 / 共享键
        // filter 子句列表：term 精确过滤，不参与评分且可被 ES 缓存
        List<Map<String, Object>> filters = new ArrayList<>();
        // 有 topicId 参数才加主题过滤
        if (topicId != null && !topicId.isBlank()) {
            // term 过滤：topic_id 精确等于入参
            filters.add(Map.of("term", Map.of("topic_id", topicId)));
        // 主题过滤 if 的右花括号
        }
        // 有 status 参数才加状态过滤
        if (status != null && !status.isBlank()) {
            // term 过滤：status 精确等于入参
            filters.add(Map.of("term", Map.of("status", status)));
        // 状态过滤 if 的右花括号
        }
        // 有 shareKey 参数才加共享键过滤
        if (shareKey != null && !shareKey.isBlank()) {
            // term 过滤：share_key 精确等于入参
            filters.add(Map.of("term", Map.of("share_key", shareKey)));
        // 共享键过滤 if 的右花括号
        }
        // 至少有一个过滤条件才写入 filter（空 filter 会被 ES 拒绝）
        if (!filters.isEmpty()) {
            // filter 子句挂到 bool 查询上（值必须是数组）
            boolQuery.put("filter", filters);
        // 非空过滤判断 if 的右花括号
        }
        // 把 bool 查询挂到顶层 query 字段
        query.put("query", Map.of("bool", boolQuery));

        // 发 POST /{index}/_search：bodyValue 写请求体，retrieve 触发执行
        Map<String, Object> resp = webClient.post()
                // 相对路径：baseUrl + /索引名/_search
                .uri("/" + INDEX + "/_search")
                // 请求体（Java Map 会被自动序列化成 JSON）
                .bodyValue(query)
                // 声明接收响应
                .retrieve()
                // 把响应体反序列化成 Map 的响应式流
                .bodyToMono(Map.class)
                // 10 秒超时：ES 卡死时不无限等
                .timeout(Duration.ofSeconds(10))
                // 出错转空 Mono（下游 null 判断处理），不往上抛
                .onErrorResume(e -> Mono.empty())
                // block()：非阻塞流转同步阻塞获取（Servlet 环境下简化编程模型）
                .block();

        // ES 无响应（超时/出错转空）：落 MySQL 兜底
        if (resp == null) return searchViaMysql(q, topicId, status, shareKey, limit);

        // 解析 hits
        // 把响应 Map 转 JSON 树再按路径取 hits.hits 数组（嵌套取值方便）
        JsonNode hits = json.valueToTree(resp).path("hits").path("hits");
        // 结果容器：每个元素是一条文档的 _source
        List<Map<String, Object>> results = new ArrayList<>();
        // hits 是数组才遍历（索引为空时可能不是数组）
        if (hits.isArray()) {
            // 逐条取出命中文档
            for (JsonNode h : hits) {
                // 把 _source 节点转回 Map（就是写入侧 indexDocument 组装的字段）
                Map<String, Object> src = json.convertValue(h.path("_source"), Map.class);
                // 转换成功才收进结果
                if (src != null) results.add(src);
            // 逐条遍历 for 的右花括号
            }
        // hits 是否为数组判断 if 的右花括号
        }
        // 组装对外响应：来源标记 + 条数 + 命中列表 + 原始关键词
        Map<String, Object> out = new LinkedHashMap<>();
        // source 标记为 elasticsearch，前端可区分数据来源
        out.put("source", "elasticsearch");
        // count：命中条数
        out.put("count", results.size());
        // hits：命中文档列表
        out.put("hits", results);
        // query：回显关键词
        out.put("query", q);
        // 返回响应
        return out;
    // searchViaEs 方法的右花括号
    }

    /**
     * MySQL 兜底：filename / topic_id / share_key 模糊匹配。
     * （ES 不可用或无 q 关键词时使用）
     */
    // MySQL 兜底路径：DAO 取候选集，再在内存里做过滤
    private Map<String, Object> searchViaMysql(String q, String topicId, String status, String shareKey, int limit) {
        // 先按 share_key / topic_id 取候选，再在内存里做 filename 模糊匹配
        // 候选集变量：三个查询分支的公共容器
        List<TopicFile> candidates;
        // 优先按 share_key 查（跨主题引用场景最精确）
        if (shareKey != null && !shareKey.isBlank()) {
            // 按 share_key 查所有引用行
            candidates = topicFileMapper.selectByShareKey(shareKey);
            // 其次按 topic_id 查（主题范围内搜）
        } else if (topicId != null && !topicId.isBlank()) {
            // 按主题 id 查该主题全部文件
            candidates = topicFileMapper.selectByTopicId(topicId);
            // 都没有：全表限量扫（文档量不大时可行）
        } else {
            // 全表查询，limit 下限保护到 50
            candidates = topicFileMapper.selectAll(Math.max(limit, 50));
        // if / else if / else 取候选集分支的右花括号
        }
        // 状态过滤 + 关键词（filename）过滤
        // 结果容器
        List<Map<String, Object>> results = new ArrayList<>();
        // 遍历候选集逐条过滤
        for (TopicFile f : candidates) {
            // 有 status 过滤条件且不匹配：跳过
            if (status != null && !status.isBlank() && !status.equals(f.getStatus())) continue;
            // 有关键词时做文件名 / 主题 id 的包含匹配（统一转小写忽略大小写）
            if (q != null && !q.isBlank()) {
                // 文件名转小写（null 兜底为空串）
                String fname = f.getFilename() == null ? "" : f.getFilename().toLowerCase();
                // 关键词转小写
                String sq = q.toLowerCase();
                // 文件名和主题 id 都不含关键词：跳过
                if (!fname.contains(sq) && !f.getTopicId().toLowerCase().contains(sq)) continue;
            // 关键词匹配 if 的右花括号
            }
            // 组装单条结果 Map（字段名驼峰，与前端约定一致）
            Map<String, Object> r = new LinkedHashMap<>();
            // 文件记录 id
            r.put("id", f.getId());
            // 主题 id
            r.put("topicId", f.getTopicId());
            // 子主题 id
            r.put("subTopicId", f.getSubTopicId());
            // 文件名
            r.put("filename", f.getFilename());
            // 状态
            r.put("status", f.getStatus());
            // 内容哈希
            r.put("contentHash", f.getContentHash());
            // 共享键
            r.put("shareKey", f.getShareKey());
            // 段落数
            r.put("chunksCount", f.getChunksCount());
            // 更新时间
            r.put("updatedAt", f.getUpdatedAt());
            // 收进结果集
            results.add(r);
            // 达到 limit 上限提前结束（避免白扫剩余候选）
            if (results.size() >= limit) break;
        // 遍历候选集 for 的右花括号
        }
        // 组装兜底响应：来源标记 mysql-fallback
        Map<String, Object> out = new LinkedHashMap<>();
        // source 标记为 mysql-fallback，前端知道这是降级结果
        out.put("source", "mysql-fallback");
        // count：命中条数
        out.put("count", results.size());
        // hits：命中列表
        out.put("hits", results);
        // query：回显关键词
        out.put("query", q);
        // 返回响应
        return out;
    // searchViaMysql 方法的右花括号
    }
// 类的右花括号
}
