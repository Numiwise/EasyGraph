// 声明该类所属的包名
package com.lightrag.easygraph.controller;

/**
 * ============================================================================
 * QaController —— 问答路径追踪（/api/qa/trace/*）
 * ============================================================================
 *
 * 【业务域】"问答"流程的溯源环节：每次 AI 回答完，把"回答用到的
 * entity_ids / relation_ids / references / chunks"写进 MySQL qa_trace 表；
 * 前端可以拉这份 trace 画"AI 走过的图"（高亮命中的节点和关系）。
 *
 * 【路由】类级 @RequestMapping("/api/qa/trace") 是所有方法的前缀。
 *
 * 【端点】共 4 个：
 *   POST /api/qa/trace                —— LLM 服务回写 trace（写库）
 *   GET  /api/qa/trace/{qaId}         —— 前端拿单条 trace 详情
 *   GET  /api/qa/trace/list?topicId=X —— 列某主题的全部 trace（历史）
 *   GET  /api/qa/trace/{qaId}/graph   —— trace 的图视图（仅含 trace 里出现的节点 + 关系）
 *
 * 【前端调用方】聊天页回答完成后的"AI 思考路径"图、历史提问列表。
 *
 * 【出错后果】写 trace 失败不影响问答本身（回答已给用户），但"AI 走过的图"
 * 会缺这次记录；graph 端点 404 表示 qaId 无效。
 * ============================================================================
 */

// 导入 QaTraceMapper 接口，用于问答轨迹数据库操作
import com.lightrag.easygraph.repository.mapper.QaTraceMapper;
// 导入 QaTrace 域类，表示问答轨迹记录
import com.lightrag.easygraph.domain.QaTrace;
// 导入 TopicGraphCropService 服务类，用于根据轨迹裁剪图
import com.lightrag.easygraph.service.graph.TopicGraphCropService;
// 导入 TopicService 服务类，用于主题校验
import com.lightrag.easygraph.service.topic.TopicService;
// 导入 Jackson TypeReference 类，用于泛型 JSON 反序列化
import com.fasterxml.jackson.core.type.TypeReference;
// 导入 Jackson ObjectMapper 类，用于 JSON 序列化/反序列化
import com.fasterxml.jackson.databind.ObjectMapper;
// 导入 SLF4J Logger 接口，用于日志记录
import org.slf4j.Logger;
// 导入 SLF4J LoggerFactory 类，用于创建 Logger 实例
import org.slf4j.LoggerFactory;
// 导入 Spring ResponseEntity 类，用于封装 HTTP 响应
import org.springframework.http.ResponseEntity;
// 导入 Spring Web 注解，用于 REST API 路由
import org.springframework.web.bind.annotation.*;

// 导入 Java 时间 Instant 类，用于时间戳
import java.time.Instant;
// 导入 Java 集合类
import java.util.*;

// 标记该类为 REST 控制器，Spring 会自动处理 HTTP 请求并序列化返回值为 JSON
@RestController
// 设置类级别的请求映射前缀，所有方法路径都会加上 /api/qa/trace 前缀
@RequestMapping("/api/qa/trace")
// 声明 QaController 类
public class QaController {

// 声明日志记录器，用于输出日志信息
// 创建 Logger 实例，用于记录日志
    private static final Logger log = LoggerFactory.getLogger(QaController.class);

    // 构造器注入：mapper 读写 qa_trace 表；cropService 从大图裁出 trace 路径子图
    // 声明 QaTraceMapper 依赖，使用 final 保证不可变
    private final QaTraceMapper mapper;
    // 声明 TopicGraphCropService 依赖，使用 final 保证不可变
    private final TopicGraphCropService cropService;
    // 声明 TopicService 依赖，使用 final 保证不可变
    private final TopicService topicService;
    // Jackson 解析器：qa_trace 里的 JSON 列（entity_ids_json 等）与 Java 对象互转
    // 声明 ObjectMapper 依赖，用于 JSON 解析
    private final ObjectMapper jackson = new ObjectMapper();

    // 构造函数，通过依赖注入初始化服务
    public QaController(QaTraceMapper mapper,
                        // 构造器参数续行：TopicGraphCropService 负责按 trace 裁图
                        TopicGraphCropService cropService,
                        // 构造器参数续行：TopicService 负责主题校验
                        TopicService topicService) {
        // 将注入的 mapper 赋值给类字段
        this.mapper = mapper;
        // 将注入的 cropService 赋值给类字段
        this.cropService = cropService;
        // 将注入的 topicService 赋值给类字段
        this.topicService = topicService;
    // 构造器结束：三个依赖注入完成
    }

    /**
     * POST /api/qa/trace —— 写一条 trace。
     *
     * 【业务】问答结束后由 llm-service（Python 侧）回调写入，把这次回答
     * "用到了图中哪些知识"固化下来，供前端回放 AI 思考路径。
     * 【参数（@RequestBody 的 JSON 字段）】
     *   id              可选，缺省自动生成 qa_ 前缀 UUID
     *   conversationId  会话 id
     *   topicId         主题 id
     *   subTopicId      子主题 id（可空）
     *   question        用户问题
     *   answer          AI 回答（可空）
     *   mode            lightrag 模式
     *   entityIds[]     AI 答案中出现的 entity 名
     *   relationIds[]   AI 答案中出现的 relation (source|REL|target)
     *   referenceIds[]  LightRAG references 中的 reference_id
     *   chunks[]        命中的 chunk 列表
     * 【响应】{"ok":true,"qaId":"qa_xxx"}
     * 【出错后果】写库失败只返回 ok=false（HTTP 仍是 200），不影响问答结果。
     */
    // 映射 POST 请求到 /api/qa/trace 路径
    @PostMapping
    // 定义方法返回类型为 ResponseEntity，Spring 会自动序列化为 JSON
    public ResponseEntity<Map<String, Object>> writeTrace(@RequestBody Map<String, Object> body) {
        // 尝试执行写入操作
        try {
            // 创建 QaTrace 实体对象
            QaTrace t = new QaTrace();
            // id 由调用方可选提供；缺省时生成 qa_ 前缀的短 UUID
            // 从请求体中获取 id 字段并转换为字符串
            String id = str(body.get("id"));
            // 如果 id 为空，生成 qa_ 前缀的 UUID；否则使用提供的 id
            t.setId(id.isEmpty() ? "qa_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16) : id);
            // 设置会话 ID
            t.setConversationId(str(body.get("conversationId")));
            // 设置主题 ID
            t.setTopicId(str(body.get("topicId")));
            // 设置子主题 ID
            t.setSubTopicId(str(body.get("subTopicId")));
            // 设置问题
            t.setQuestion(str(body.get("question")));
            // 设置回答
            t.setAnswer(str(body.get("answer")));
            // 设置模式
            t.setMode(str(body.get("mode")));
            // 将实体 ID 列表序列化为 JSON 字符串
            t.setEntityIdsJson(toJson(body.get("entityIds")));
            // 将关系 ID 列表序列化为 JSON 字符串
            t.setRelationIdsJson(toJson(body.get("relationIds")));
            // 将引用 ID 列表序列化为 JSON 字符串
            t.setReferenceIdsJson(toJson(body.get("referenceIds")));
            // 将 chunk 列表序列化为 JSON 字符串
            t.setChunksJson(toJson(body.get("chunks")));
            // 设置创建时间为当前时间
            t.setCreatedAt(Instant.now());
            // 插入轨迹记录到数据库
            mapper.insert(t);
            // 返回成功响应，包含生成的 qaId
            return ResponseEntity.ok(Map.of("ok", true, "qaId", t.getId()));
        // try 结束，catch 兜底：写库失败也不影响问答主流程
        } catch (Exception e) {
            // 捕获异常，记录警告日志
            log.warn("[QaController] writeTrace 失败: {}", e.getMessage());
            // 返回错误响应
            return ResponseEntity.ok(Map.of("ok", false, "error", e.getMessage()));
        // try-catch 块结束：异常统一兜底为 ok=false 响应
        }
    // writeTrace 方法体结束
    }

    /**
     * GET /api/qa/trace/{qaId} —— 单条 trace 详情。
     *
     * 【业务】前端回放一次历史提问时拉取完整 trace（问题/答案/命中的实体关系）。
     * 【出错后果】qaId 不存在返回 404。
     */
    // 映射 GET 请求到 /api/qa/trace/{qaId} 路径
    @GetMapping("/{qaId}")
    // 定义方法返回类型为 ResponseEntity，Spring 会自动序列化为 JSON
    public ResponseEntity<Map<String, Object>> getTrace(@PathVariable("qaId") String qaId) {
        // 尝试执行查询操作
        try {
            // 根据 qaId 查询轨迹记录
            QaTrace t = mapper.selectById(qaId);
            // 如果轨迹不存在，返回 404 错误
            if (t == null) {
                // 返回 404 响应，包含错误信息
                return ResponseEntity.status(404).body(Map.of("ok", false, "error", "trace not found"));
            // if 块结束：qaId 不存在时短路返回
            }
            // 返回轨迹详情
            return ResponseEntity.ok(toDetailMap(t));
        // try 结束，catch 兜底：查询异常转 ok=false 响应
        } catch (Exception e) {
            // 捕获异常，返回错误响应
            return ResponseEntity.ok(Map.of("ok", false, "error", e.getMessage()));
        // try-catch 块结束：异常已兜底
        }
    // getTrace 方法体结束
    }

    /**
     * GET /api/qa/trace/list?topicId=xxx —— 列某主题全部 trace（按时间倒序，最多 200）。
     *
     * 【业务】历史提问列表页的数据源。topicId 不传时查全部（无 limit 保护，
     * 仅限内部调试用）；传了则带 limit（裁剪到 1~500）。
     */
    // 映射 GET 请求到 /api/qa/trace/list 路径
    @GetMapping("/list")
    // 定义方法返回类型为 ResponseEntity，Spring 会自动序列化为 JSON
    public ResponseEntity<Map<String, Object>> listTraces(@RequestParam(value = "topicId", required = false) String topicId,
// 标记参数从查询参数中提取
                                                          @RequestParam(value = "limit", defaultValue = "200") int limit) {
        // 尝试执行查询操作
        try {
            // 声明轨迹列表
            List<QaTrace> list;
            // 如果 topicId 为空或空白，查询所有轨迹
            if (topicId == null || topicId.isBlank()) {
                // 查询所有轨迹记录
                list = mapper.selectList(null);
            // if 结束，else 分支：按 topicId 过滤并裁剪条数
            } else {
                // 否则查询指定主题的轨迹，限制数量在 1~500 之间
                list = mapper.selectByTopicId(topicId, Math.min(Math.max(limit, 1), 500));
            // if-else 块结束：两种查询路径收拢
            }
            // 创建 ArrayList 存储格式化后的轨迹列表
            List<Map<String, Object>> items = new ArrayList<>();
            // 遍历每条轨迹记录
            for (QaTrace t : list) items.add(toDetailMap(t));
            // 返回轨迹列表
            return ResponseEntity.ok(Map.of("ok", true, "count", items.size(), "items", items));
        // catch 分支：SQL 异常、参数异常都在这里统一兜底，避免向前端抛 500
        } catch (Exception e) {
            // 捕获异常，返回错误响应
            return ResponseEntity.ok(Map.of("ok", false, "error", e.getMessage()));
        // catch 块结束
        }
    // listTraces 方法结束：返回统一结构的 { ok, count, items }
    }

    /**
     * GET /api/qa/trace/{qaId}/graph —— trace 的图视图。
     *
     * 【业务】把这次问答命中的 entity/relation 从主题大图里裁出来，
     * 前端渲染"AI 走过的路径"高亮子图，并附上问题/答案/模式。
     * 【原理】返回 Mono&lt;...&gt; 而不是普通 Map——裁图涉及网络调用（Neo4j/
     * LightRAG），用 Reactor 异步非阻塞；Mono 是"0 或 1 个元素"的异步流。
     * 【出错后果】qaId 不存在返回 404；裁图失败返回 ok=false。
     */
    // 映射 GET 请求到 /api/qa/trace/{qaId}/graph 路径
    @GetMapping("/{qaId}/graph")
    // 定义方法返回类型为异步响应式 Mono，Spring 会自动序列化为 JSON
    public reactor.core.publisher.Mono<ResponseEntity<Map<String, Object>>> getTraceGraph(@PathVariable("qaId") String qaId) {
        // 尝试执行查询操作
        try {
            // 根据 qaId 查询轨迹记录
            QaTrace t = mapper.selectById(qaId);
            // 如果轨迹不存在，返回 404 错误
            if (t == null) {
                // 返回 404 响应，包装成 Mono
                return reactor.core.publisher.Mono.just(ResponseEntity.status(404).body(Map.of("ok", false, "error", "trace not found")));
            // if 块结束：qaId 无效时已提前返回 404 Mono
            }
            // 从 trace 的 JSON 列还原三个 id 集合，交给裁图服务
            // 创建 LinkedHashMap 存储轨迹数据
            Map<String, Object> trace = new LinkedHashMap<>();
            // 解析实体 ID JSON 列表
            trace.put("entity_ids", parseJson(t.getEntityIdsJson()));
            // 解析关系 ID JSON 列表
            trace.put("relation_ids", parseJson(t.getRelationIdsJson()));
            // 解析引用 ID JSON 列表
            trace.put("reference_ids", parseJson(t.getReferenceIdsJson()));
            // 调用裁图服务根据轨迹裁剪图数据
            return cropService.cropByQaTrace(t.getTopicId(), trace)
                    // 链式调用续行：map 对异步流里的裁图结果做一次同步转换，返回新的 Mono
                    .map(g -> {
                        // 裁图结果再附上本次问答的上下文，前端一次性渲染
                        // 如果裁图结果为空，创建新的 LinkedHashMap
                        if (g == null) g = new LinkedHashMap<>();
                        // 添加 qaId 到响应
                        g.put("qaId", t.getId());
                        // 添加问题到响应
                        g.put("question", t.getQuestion());
                        // 添加回答到响应
                        g.put("answer", t.getAnswer());
                        // 添加模式到响应
                        g.put("mode", t.getMode());
                        // 返回包装成 ResponseEntity 的响应
                        return ResponseEntity.ok(g);
                    // lambda 体结束：map 回调闭合，得到 Mono<ResponseEntity>
                    });
        // catch 分支：同步异常（如 mapper 查询失败）兜底成 ok=false 的 Mono
        } catch (Exception e) {
            // 捕获异常，返回错误响应，包装成 Mono
            return reactor.core.publisher.Mono.just(ResponseEntity.ok(Map.of("ok", false, "error", e.getMessage())));
        // catch 块结束
        }
    // getTraceGraph 方法结束：返回 Mono，由 Spring WebFlux/MVC 适配器异步写回响应
    }

    // ===== 工具 =====

    /** QaTrace 实体 → 前端友好的 Map（JSON 列解析回数组）。 */
    // 私有方法：将 QaTrace 实体转换为前端友好的 Map
    private Map<String, Object> toDetailMap(QaTrace t) {
        // 创建 LinkedHashMap 存储轨迹详情
        Map<String, Object> m = new LinkedHashMap<>();
        // 添加轨迹 ID
        m.put("id", t.getId());
        // 添加会话 ID
        m.put("conversationId", t.getConversationId());
        // 添加主题 ID
        m.put("topicId", t.getTopicId());
        // 添加子主题 ID
        m.put("subTopicId", t.getSubTopicId());
        // 添加问题
        m.put("question", t.getQuestion());
        // 添加回答
        m.put("answer", t.getAnswer());
        // 添加模式
        m.put("mode", t.getMode());
        // 解析并添加实体 ID 列表
        m.put("entityIds", parseJson(t.getEntityIdsJson()));
        // 解析并添加关系 ID 列表
        m.put("relationIds", parseJson(t.getRelationIdsJson()));
        // 解析并添加引用 ID 列表
        m.put("referenceIds", parseJson(t.getReferenceIdsJson()));
        // 解析并添加 chunk 列表
        m.put("chunks", parseJson(t.getChunksJson()));
        // 添加创建时间（如果不为空）
        m.put("createdAt", t.getCreatedAt() == null ? null : t.getCreatedAt().toString());
        // 返回轨迹详情 Map
        return m;
    // toDetailMap 方法结束：返回可直接 JSON 序列化的展示对象
    }

    // 私有方法：将对象序列化为 JSON 字符串
    private String toJson(Object o) {
        // 如果对象为空，返回 null
        if (o == null) return null;
        // 尝试序列化
        try {
            // 使用 ObjectMapper 将对象序列化为 JSON 字符串
            return jackson.writeValueAsString(o);
        // catch 分支：序列化失败（如循环引用）不抛出，降级为 null 让数据库列存空
        } catch (Exception e) {
            // 序列化失败返回 null
            return null;
        // catch 块结束
        }
    // toJson 方法结束
    }

    // 私有方法：解析 JSON 字符串为对象
    private Object parseJson(String s) {
        // 如果字符串为空或空白，返回空列表
        if (s == null || s.isBlank()) return List.of();
        // 尝试解析
        try {
            // 使用 ObjectMapper 解析 JSON 字符串为 Object
            return jackson.readValue(s, new TypeReference<Object>() {});
        // catch 分支：历史数据可能是非法 JSON，解析失败时返回空列表而不是抛异常
        } catch (Exception e) {
            // 解析失败返回空列表
            return List.of();
        // catch 块结束
        }
    // parseJson 方法结束
    }

    // 私有静态方法：将对象转换为字符串
    private static String str(Object o) {
        // 如果对象为空，返回空字符串；否则转换为字符串
        return o == null ? "" : String.valueOf(o);
    // str 方法结束：空值统一归一为空串，避免下游写入 null 触发非空约束
    }
// 类体结束：QaController 定义完毕
}
