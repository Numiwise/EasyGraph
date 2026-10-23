// 声明该类所属的包名
package com.lightrag.easygraph.controller;

/**
 * ============================================================================
 * GraphController —— 主题/子主题/问答路径图裁剪（GET 入口）
 * ============================================================================
 *
 * 【业务域】"图渲染"流程：把"主题图"、"子主题图"、"问答路径图"三类
 * 视图的 HTTP 入口聚到一个 controller。
 *
 * 【架构背景】本系统只有一个 LightRAG 实例 + 单 workspace（all_topics），
 * 抽取时会给节点打上 topic_<id> / sub_<id> 额外的 Neo4j label；这里
 * 的"裁剪"就是按这些 label/trace 过滤 Neo4j 数据，只切片给前端展示
 * （问答始终查全图，不受影响）。
 *
 * 【调用链】
 *   - TopicService（拿主题 / 子主题对象，校验存在性）
 *   - TopicGraphCropService（从 Neo4j 读图，按 sub_topic_id / trace 过滤）
 *
 * ----------------------------------------------------------------------------
 * 端点对照表（完整）
 * ----------------------------------------------------------------------------
 * 1) GET /api/topics/{topicId}/graph
 *      ?maxDepth=3&maxNodes=300                ← 主题大图（Neo4j label = topicId）
 *      ?subTopicId=<sub_id>                   ← 子主题子图（再加 sub_topic_id 过滤）
 *      ?qaTraceId=<qaId>                      ← 问答路径图（按 qa_trace 过滤）
 *      返回：标准格式 { ok, nodes, edges, stats, topic_title, view_kind, ... }
 *
 * 2) GET /api/topics/{topicId}/sub_topics/{subId}/graph
 *      ← 上面的"软路由"形态（同 #1 改用 path 参数），保留老链接兼容
 *
 * 3) ~~GET /api/topics/{topicId}/stats~~  —— 已移除（修复）
 *      原因：StatsController 也注册了完全相同的路径 `GET /api/topics/{id}/stats`，
 *      Spring 启动时会抛 "Ambiguous mapping" 直接起不来（同一个路径
 *      不允许两个 @RequestMapping 同时注册）；且两份实现返回结构不同，
 *      前端（TopicView / HomeView / SubTopicOverviewView / useNeo4j）读的是
 *      StatsController 那版（带 subTopics 数组 + totalDocs）。
 *      真正的统计入口统一在 StatsController#stats。
 *
 * 【前端调用方】GraphView.vue（端点 1、2，通过 ?subTopicId / ?qaTraceId 切视图）。
 * ============================================================================
 */

// 导入 TopicGraphCropService 服务类，用于 Neo4j 图裁剪
import com.lightrag.easygraph.service.graph.TopicGraphCropService;
// 导入 TopicService 服务类，用于主题校验
import com.lightrag.easygraph.service.topic.TopicService;
// 导入 SubTopic 域类
import com.lightrag.easygraph.domain.SubTopic;
// 导入 Topic 域类
import com.lightrag.easygraph.domain.Topic;
// 导入 Spring 的 ResponseEntity 类，用于封装 HTTP 响应
import org.springframework.http.ResponseEntity;
// 导入 Spring Web 注解，用于 REST API 路由
import org.springframework.web.bind.annotation.*;
// 导入 Reactor 的 Mono 类，用于异步响应式编程
import reactor.core.publisher.Mono;

// 导入 Java 时间 Duration 类，用于超时设置
import java.time.Duration;
// 导入 LinkedHashMap 类，用于保持插入顺序的 Map
import java.util.LinkedHashMap;
// 导入 List 接口
import java.util.List;
// 导入 Map 接口
import java.util.Map;

/**
 * 主题 / 子主题 / 问答路径图裁剪入口。
 *
 * 类级 @RequestMapping("/api") 前缀 + 方法路径拼成完整路由。
 * 返回类型用 Mono（Reactor 的异步流）而非普通 Map：图查询是耗时 IO，
 * 用 WebFlux 的异步非阻塞模型避免占死 Tomcat 线程。
 */
// 标记该类为 REST 控制器，Spring 会自动处理 HTTP 请求并序列化返回值为 JSON
@RestController
// 设置类级别的请求映射前缀，所有方法路径都会加上 /api 前缀
@RequestMapping("/api")
// 声明 GraphController 类
public class GraphController {

    // 构造器注入：cropService 负责 Neo4j 裁图，topicService 负责主题校验
    // 声明 TopicGraphCropService 依赖，使用 final 保证不可变
    private final TopicGraphCropService cropService;
    // 声明 TopicService 依赖，使用 final 保证不可变
    private final TopicService topicService;

    /*
     * 说明：这里原来还注入 Neo4jClient + baseLabel，只为在 controller 里做
     * `/stats` 的 label 计数。那个端点已删除（与 StatsController 冲突），
     * 图数据的 Neo4j 访问全部下沉到 TopicGraphCropService，
     * 所以这两个依赖不再需要。
     */
    // 构造函数，通过依赖注入初始化 cropService 和 topicService
    public GraphController(TopicGraphCropService cropService,
                           // 构造器第二个参数：TopicService 主题服务，用于校验主题存在性
                           TopicService topicService) {
        // 将注入的 cropService 赋值给类字段
        this.cropService = cropService;
        // 将注入的 topicService 赋值给类字段
        this.topicService = topicService;
    // 构造器结束：两个依赖注入完成
    }

    /**
     * GET /api/topics/{id}/graph —— 主题大图（不传 subTopicId）或子主题子图（?subTopicId=xxx）。
     *
     * 【业务】前端图渲染页的主数据接口，三种视图共用一个端点：
     *   - subTopicId 缺省 / ="" → 整主题大图（所有 sub_topic_id 都收）
     *   - subTopicId = "<空值关键字>" → 仅"未归属"片段（sub_topic_id="" 的节点）
     *   - subTopicId = 具体值 → 仅子主题子图
     *   - qaTraceId 非空 → 改走问答路径视图（fetchQaTraceAndStitch）
     * 【原理】Mono 上的 onErrorResume 把异常转成正常响应体（ok=false），
     * timeout(70s) 兜底：裁图再慢也不会把连接挂死。
     * 【出错后果】主题不存在 404；Neo4j 查询失败返回 ok=false + 空图。
     *
     * @param id          主题 id（= Neo4j label；同时是 LightRAG workspace）
     * @param subTopicId  子主题 id（可空 → 大图）
     * @param maxDepth    邻接深度（视图层用 k-core 剪枝；此参数保留兼容）
     * @param maxNodes    节点上限（默认 1000）
     * @param qaTraceId   问答 trace id（可空；非空时切 TraceGraph 视图）
     */
    // 映射 GET 请求到 /api/topics/{id}/graph 路径
    @GetMapping("/topics/{id}/graph")
    // 定义方法返回类型为异步响应式 Mono
    public Mono<ResponseEntity<Map<String, Object>>> getTopicGraph(
            // 从路径变量中提取 id 参数
            @PathVariable("id") String id,
// 标记参数从查询参数中提取
            // 从查询参数中提取 subTopicId，非必填
            @RequestParam(value = "subTopicId", required = false) String subTopicId,
// 标记参数从查询参数中提取
            // 从查询参数中提取 maxDepth，非必填
            @RequestParam(value = "maxDepth", required = false) Integer maxDepth,
// 标记参数从查询参数中提取
            // 从查询参数中提取 maxNodes，非必填
            @RequestParam(value = "maxNodes", required = false) Integer maxNodes,
// 标记参数从查询参数中提取
            // 从查询参数中提取 qaTraceId，非必填
            @RequestParam(value = "qaTraceId", required = false) String qaTraceId) {

        // 根据 id 查询主题是否存在
        Topic t = topicService.findById(id);
        // 如果主题不存在，返回 404 错误响应
        if (t == null) {
            // 返回包含错误信息的 404 响应
            return Mono.just(ResponseEntity.status(404).body(errorBody("topic not found: " + id)));
        // if 块结束：主题不存在时提前返回 404
        }
        // qaTraceId：先尝试去读 trace
        if (qaTraceId != null && !qaTraceId.isBlank()) {
            // TraceView 端点有自己的逻辑，这里做一个重定向转发
            return fetchQaTraceAndStitch(id, qaTraceId, maxNodes);
        // if 块结束：问答路径视图已转发，主流程到此短路
        }

        // 主题大图 / 子图 分支
        Mono<Map<String, Object>> body;
        // 如果 subTopicId 为空或空白，返回主题大图
        if (subTopicId == null || subTopicId.isBlank()) {
            // 主题大图
            // 调用裁图服务获取主题大图
            body = cropService.cropByTopic(id, maxDepth, maxNodes);
        // if 结束，else 分支：按 subTopicId 裁子主题子图
        } else {
            // 否则返回子主题子图
            // 调用裁图服务获取子主题子图
            body = cropService.cropBySubTopic(id, subTopicId, maxDepth, maxNodes);
        // else 块结束：大图/子图两种来源收拢
        }
        // 处理响应：装饰图数据、错误处理、超时控制
        return body
                // 将图数据装饰后包装成 ResponseEntity
                .map(g -> ResponseEntity.ok(decorate(g, t, subTopicId)))
                // 发生异常时返回错误响应体，而不是抛出异常
                .onErrorResume(e -> Mono.just(ResponseEntity.ok(errorBody(e.getMessage()))))
                // 设置 70 秒超时，防止长时间挂起
                .timeout(Duration.ofSeconds(70));
    // getTopicGraph 方法体结束
    }

    /**
     * GET /api/topics/{id}/sub_topics/{subId}/graph —— 子主题子图（保留兼容老链接）。
     *
     * 【业务】实际就是 /api/topics/{id}/graph?subTopicId={subId} 的软路由形态，
     * 参数走 path 而不是 query。逻辑与主端点的子图分支一致。
     * 【出错后果】主题或子主题不存在分别返回 404。
     */
    // 映射 GET 请求到 /api/topics/{id}/sub_topics/{subId}/graph 路径
    @GetMapping("/topics/{id}/sub_topics/{subId}/graph")
    // 定义方法返回类型为异步响应式 Mono
    public Mono<ResponseEntity<Map<String, Object>>> getSubTopicGraph(
            // 从路径变量中提取 id 参数
            @PathVariable("id") String id,
            // 从路径变量中提取 subId 参数
            @PathVariable("subId") String subId,
// 标记参数从查询参数中提取
            // 从查询参数中提取 maxDepth，非必填
            @RequestParam(value = "maxDepth", required = false) Integer maxDepth,
// 标记参数从查询参数中提取
            // 从查询参数中提取 maxNodes，非必填
            @RequestParam(value = "maxNodes", required = false) Integer maxNodes) {

        // 根据 id 查询主题是否存在
        Topic t = topicService.findById(id);
        // 如果主题不存在，返回 404 错误响应
        if (t == null) {
            // 返回包含错误信息的 404 响应
            return Mono.just(ResponseEntity.status(404).body(errorBody("topic not found: " + id)));
        // if 块结束：主题不存在时提前返回 404
        }
        // 根据 subId 查询子主题是否存在
        SubTopic st = topicService.findSubTopicById(subId);
        // 如果子主题不存在，返回 404 错误响应
        if (st == null) {
            // 返回包含错误信息的 404 响应
            return Mono.just(ResponseEntity.status(404).body(errorBody("sub_topic not found: " + subId)));
        // if 块结束：子主题不存在时提前返回 404
        }
        // 调用裁图服务获取子主题子图，并处理响应
        return cropService.cropBySubTopic(id, subId, maxDepth, maxNodes)
                // 将图数据装饰后包装成 ResponseEntity
                .map(g -> ResponseEntity.ok(decorate(g, t, subId)))
                // 发生异常时返回错误响应体
                .onErrorResume(e -> Mono.just(ResponseEntity.ok(errorBody(e.getMessage()))))
                // 设置 70 秒超时
                .timeout(Duration.ofSeconds(70));
    // getSubTopicGraph 方法体结束
    }

    /**
     * fetchQaTraceAndStitch —— qaTraceId 路径：取 trace + 调 cropByQaTrace。
     *
     * 【调用链】
     *   1) GET /api/topics/{id}/graph?qaTraceId=xxx
     *   2) 本方法 → 阻塞查 MySQL qa_trace 表（取 entity_ids / relation_ids）
     *   3) 调 cropService.cropByQaTrace(topicId, trace) → Neo4j 直连
     *   4) 返 {nodes:[trace涉及实体], edges:[trace涉及关系], qa_trace_id, source:"qa_trace"}
     *
     * 【实现要点】
     *   - QaTraceMapper 是 MyBatis-Plus 生成类，运行时从 Spring 容器现取
     *     （避免 Controller 间循环依赖——QaController 也用 QaTraceMapper）。
     *   - Mono.fromCallable 把阻塞读库包成 Mono，让 WebFlux 不阻塞 event loop。
     *   - 找不到 trace 时返 errorBody（ok=false + 空节点/边）而非 404：
     *     让前端统一从 ok 字段判断，不用分 HTTP 状态分支。
     */
    // 私有方法：获取问答轨迹并拼接图数据
    private Mono<ResponseEntity<Map<String, Object>>> fetchQaTraceAndStitch(
            // 方法参数续行：主题 id、问答 trace id 与节点上限
            String topicId, String qaTraceId, Integer maxNodes) {
        // 使用 Mono.fromCallable 将阻塞操作包装成异步流
        return Mono.fromCallable(() -> {
            // 注入思路：避免 controller 间循环引用 + 减少构造函数参数
            // 这里走 SpringContextHolder 模式从 WebApplicationContext 取 Bean。
            // 从 Spring 容器获取 QaTraceMapper Bean
            com.lightrag.easygraph.repository.mapper.QaTraceMapper mapper =
                    // 链式续行：从当前线程拿到 WebApplicationContext（Spring 容器）
                    org.springframework.web.context.ContextLoader.getCurrentWebApplicationContext()
                            // 链式续行：按类型取出 QaTraceMapper Bean（MyBatis-Plus mapper）
                            .getBean(com.lightrag.easygraph.repository.mapper.QaTraceMapper.class);
            // 根据 qaTraceId 查询问答轨迹记录
            com.lightrag.easygraph.domain.QaTrace tr = mapper.selectById(qaTraceId);
            // 如果轨迹不存在，返回错误响应体
            if (tr == null) {
                // 找不到 trace 时返 errorBody（结构与正常返回一致 → 让前端不再需要判分支）
                // 构造错误响应体
                Map<String, Object> err = errorBody("qa_trace not found: " + qaTraceId);
                // 返回错误响应体
                return err;
            // if 块结束：trace 不存在时的兜底返回
            }
            // 创建 trace Map 存储解析后的数据
            Map<String, Object> trace = new LinkedHashMap<>();
            // 创建 Jackson ObjectMapper 用于 JSON 解析
            com.fasterxml.jackson.databind.ObjectMapper jackson = new com.fasterxml.jackson.databind.ObjectMapper();
            // 尝试解析 JSON 字段
            try {
                // 如果 entity_ids_json 不为空，解析为 List
                if (tr.getEntityIdsJson() != null)
                    // 解析实体 ID JSON 列表
                    trace.put("entity_ids", jackson.readValue(tr.getEntityIdsJson(), List.class));
                // 如果 relation_ids_json 不为空，解析为 List
                if (tr.getRelationIdsJson() != null)
                    // 解析关系 ID JSON 列表
                    trace.put("relation_ids", jackson.readValue(tr.getRelationIdsJson(), List.class));
                // 如果 reference_ids_json 不为空，解析为 List
                if (tr.getReferenceIdsJson() != null)
                    // 解析引用 ID JSON 列表
                    trace.put("reference_ids", jackson.readValue(tr.getReferenceIdsJson(), List.class));
            // try 结束：JSON 解析失败就忽略，字段缺失不影响主流程
            } catch (Exception ignore) {}
            // 创建 data Map 存储最终数据
            Map<String, Object> data = new LinkedHashMap<>();
            // 放入实体 ID 列表，默认为空列表
            data.put("entity_ids", trace.getOrDefault("entity_ids", List.of()));
            // 放入关系 ID 列表，默认为空列表
            data.put("relation_ids", trace.getOrDefault("relation_ids", List.of()));
            // 返回数据 Map
            return (Map<String, Object>) data;
        // fromCallable 的 lambda 体结束，结果流转给 flatMap 继续编排
        }).flatMap(trace -> {
            // 404 错误体复用同样的 path 拼接上 qa_trace_id
            // 如果 trace 包含错误标志，返回错误响应
            if (trace != null && Boolean.FALSE.equals(trace.get("ok"))) {
                // 添加 qa_trace_id 到错误响应
                trace.put("qa_trace_id", qaTraceId);
                // 返回错误响应
                return Mono.just(ResponseEntity.ok(trace));
            // if 块结束：ok=false 的错误 trace 直接作为响应体返回
            }
            // 调用裁图服务根据问答轨迹裁剪图数据
            return cropService.cropByQaTrace(topicId, trace)
                    // 链式续行：把裁图结果 map 成附带 qa_trace_id 的响应
                    .map(g -> {
                        // 如果裁图结果为空，创建新的 LinkedHashMap
                        if (g == null) g = new LinkedHashMap<>();
                        // 添加 qa_trace_id 到响应
                        g.put("qa_trace_id", qaTraceId);
                        // 返回包装成 ResponseEntity 的响应
                        return ResponseEntity.ok(g);
                    // map 的 lambda 体结束
                    })
                    // 发生异常时返回错误响应体
                    .onErrorResume(e -> Mono.just(ResponseEntity.ok(errorBody(e.getMessage()))));
        // flatMap 的 lambda 体结束，整个响应式链在此收口
        });
    // fetchQaTraceAndStitch 方法体结束
    }

    /**
     * decorate —— 给图响应附带 topic 标题/子主题标题（前端直接展示用）。
     *
     * 纯装饰：不改 nodes/edges，只补 view_kind / 标题等元信息，
     * 让前端不用再发一次请求查名字。
     */
    // 私有方法：装饰图响应，添加主题和子主题信息
    private Map<String, Object> decorate(Map<String, Object> g, Topic t, String subTopicId) {
        // 如果图数据为空，创建新的 LinkedHashMap
        if (g == null) g = new LinkedHashMap<>();
        // 添加主题 ID 到响应
        g.put("topic_id", t.getId());
        // 添加主题标题到响应
        g.put("topic_title", t.getTitle());
        // 如果 subTopicId 为空或空白，设置视图类型为 topic
        if (subTopicId == null || subTopicId.isBlank()) {
            // 设置视图类型为主题视图
            g.putIfAbsent("view_kind", "topic");
        // if 结束，else 分支：子主题视图补充标题等元信息
        } else {
            // 视图类型：sub_topic:<id>（方便前端 switch）
            // 设置视图类型为子主题视图
            g.put("view_kind", "sub_topic");
            // 顺手把子主题标题也带上：前端可在标题里展示
            // 根据 subTopicId 查询子主题
            SubTopic st = topicService.findSubTopicById(subTopicId);
            // 如果子主题存在，添加子主题信息
            if (st != null) {
                // 添加子主题标题
                g.put("sub_topic_title", st.getName());
                // 添加视图键
                g.put("view_key", subTopicId);
            // if 块结束：子主题信息补充完毕
            }
        // else 块结束：子主题视图分支收尾
        }
        // 让 stats 也带上 topic_title（方便前端面包屑）
        // 获取图数据中的统计信息
        Object stats = g.get("stats");
        // 如果统计信息是 Map 类型
        if (stats instanceof java.util.Map) {
            // 将主题标题添加到统计信息中
            ((java.util.Map) stats).put("topic_title", t.getTitle());
        // if 块结束：stats 内补 topic_title 完成
        }
        // 返回装饰后的图数据
        return g;
    // decorate 方法体结束
    }

    /**
     * errorBody —— 404 / 5xx 错误响应体（不让前端拿空白）。
     *
     * 结构与正常响应完全一致（ok=false + 空节点/边/统计），
     * 前端渲染逻辑不需要为错误写特殊分支。
     */
    // 私有方法：构造错误响应体
    private Map<String, Object> errorBody(String msg) {
        // 创建 LinkedHashMap 存储错误响应
        Map<String, Object> out = new LinkedHashMap<>();
        // 设置 ok 标志为 false
        out.put("ok", false);
        // 添加错误消息
        out.put("error", msg);
        // 设置空节点列表
        out.put("nodes", List.of());
        // 设置空边列表
        out.put("edges", List.of());
        // 设置空统计信息
        out.put("stats", Map.of("node_count", 0, "edge_count", 0));
        // 返回错误响应体
        return out;
    // errorBody 方法体结束
    }
// GraphController 类声明结束
}
