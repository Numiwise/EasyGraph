// 声明该类所属的包名
package com.lightrag.easygraph.controller;

/**
 * ============================================================================
 * HealthController —— "/api/health" 和 "/api/hello" + 组件健康总览
 * ============================================================================
 *
 * 【业务域】系统监控/探活。这是 EasyGraph 后端最简单的一个 controller，
 * 专门做"探活"——确认后端还活着。
 *
 * 【路由】类级 @RequestMapping("/api") 前缀 + 方法路径。
 *
 * 【端点】共 3 个：GET /api/health、GET /api/health/components、GET /api/hello。
 *
 * 【调用方】
 *   - 监控脚本（curl /api/health 看 HTTP 状态码）
 *   - 前端启动时调用一下确保后端 OK
 *   - docker healthcheck 之类
 *   - 运维查 /api/health/components 看各中间件状态
 *
 * 几个 Spring 概念（给初学者看）
 *
 * (1) @RestController
 *     标这个类是"REST 风格的 controller"。
 *     相当于同时加了 @Controller（让 Spring 接管 HTTP 请求）
 *          + @ResponseBody（返回值直接写到 HTTP body，不再去模板引擎找 .html）。
 *     既然是 REST，返回 JSON 是常见的（Spring 自动把 Map 序列化成 JSON）。
 *
 * (2) @RequestMapping("/api")
 *     标这个类下所有接口都挂在 /api 路径下。
 *     比如下面 @GetMapping("/health") → 完整路径是 /api/health
 *
 * (3) @GetMapping("/xxx")
 *     处理 HTTP GET 请求，路径是 /api/xxx。
 *     同理 @PostMapping / @PutMapping / @DeleteMapping。
 *
 * (4) Map<String, Object> 作返回值
 *     Spring 自动把 Map 序列化成 JSON。
 *     例：Map.of("status", "UP")  → 实际响应体 {"status":"UP"}
 *
 * (5) java.time.Instant.now()
 *     拿到当前时刻（带时区、带纳秒精度）。
 *     Instant 是不可变值对象，线程安全。toString() 出来是 ISO-8601 字符串。
 *
 * (6) 与 actuator 的关系
 *     Spring Boot Actuator 自带 /actuator/health/liveness 和 /actuator/health/readiness，
 *     docker-compose.prod.yml 用前者做 healthcheck。
 *     本类 /api/health 是给前端用的简化版；/api/health/components 给运维看的总览。
 *
 * ============================================================================
 */

// 导入 LlmServiceClient 客户端类，用于 LLM 探活
import com.lightrag.easygraph.client.LlmServiceClient;
// 导入 Neo4jClient 客户端类，用于 Neo4j 探活
import com.lightrag.easygraph.client.Neo4jClient;
// 导入 MySqlKvClient 客户端类，用于 MySQL 探活
import com.lightrag.easygraph.client.MySqlKvClient;
// 导入 QdrantVectorClient 客户端类，用于 Qdrant 探活
import com.lightrag.easygraph.client.QdrantVectorClient;
// 导入 RedisCacheClient 客户端类，用于 Redis 探活
import com.lightrag.easygraph.client.RedisCacheClient;
// 导入 RabbitPipelineClient 客户端类，用于 RabbitMQ 探活
import com.lightrag.easygraph.client.RabbitPipelineClient;
// 导入 Spring Web 的 GetMapping 注解
import org.springframework.web.bind.annotation.GetMapping;
// 导入 Spring Web 的 RequestMapping 注解
import org.springframework.web.bind.annotation.RequestMapping;
// 导入 Spring Web 的 RestController 注解
import org.springframework.web.bind.annotation.RestController;

// 导入 Java 时间 Instant 类，用于获取当前时间戳
import java.time.Instant;
// 导入 LinkedHashMap 类，用于保持插入顺序的 Map
import java.util.LinkedHashMap;
// 导入 Map 接口
import java.util.Map;

/**
 * 健康检查 / Hello 端点。
 *
 * 这是写起来最"快乐"的一个 controller：
 *   - 不读数据库
 *   - 不调 LLM
 *   - 不连任何外部服务
 * 启动后立刻可用，纯粹当 ping 用。
 *
 * /api/health/components 例外：要 ping 所有中间件（云端运维用）。
 */
// 标记该类为 REST 控制器，Spring 会自动处理 HTTP 请求并序列化返回值为 JSON
@RestController
// 设置类级别的请求映射前缀，所有方法路径都会加上 /api 前缀
@RequestMapping("/api")
// 声明 HealthController 类
public class HealthController {

    // 6 个依赖：组件健康总览用（不做容器编排，故无 docker 探针）
    // 声明 Neo4jClient 依赖，使用 final 保证不可变
    private final Neo4jClient neo4j;
    // 声明 QdrantVectorClient 依赖，使用 final 保证不可变
    private final QdrantVectorClient qdrant;
    // 声明 RedisCacheClient 依赖，使用 final 保证不可变
    private final RedisCacheClient redis;
    // 声明 MySqlKvClient 依赖，使用 final 保证不可变
    private final MySqlKvClient mysql;
    // 声明 LlmServiceClient 依赖，使用 final 保证不可变
    private final LlmServiceClient llm;
    // 声明 RabbitPipelineClient 依赖，使用 final 保证不可变
    private final RabbitPipelineClient rabbit;

    // 构造函数，通过依赖注入初始化所有客户端
    public HealthController(Neo4jClient neo4j,
                            // 构造器参数续行：Qdrant 与 Redis 客户端
                            QdrantVectorClient qdrant, RedisCacheClient redis,
                            // 构造器参数续行：MySQL 与 LLM 客户端
                            MySqlKvClient mysql, LlmServiceClient llm,
                            // 构造器参数续行：RabbitMQ 客户端
                            RabbitPipelineClient rabbit) {
        // 将注入的 neo4j 赋值给类字段
        this.neo4j = neo4j;
        // 将注入的 qdrant 赋值给类字段
        this.qdrant = qdrant;
        // 将注入的 redis 赋值给类字段
        this.redis = redis;
        // 将注入的 mysql 赋值给类字段
        this.mysql = mysql;
        // 将注入的 llm 赋值给类字段
        this.llm = llm;
        // 将注入的 rabbit 赋值给类字段
        this.rabbit = rabbit;
    // 构造器结束：6 个客户端依赖注入完成
    }

    /**
     * GET /api/health —— 健康检查（简化版，只看后端进程）。
     *
     * 用法举例（curl）：
     *   curl http:     localhost:11450/api/health
     * 返回 200 + JSON，包含 status / service / version / timestamp。
     */
    // 映射 GET 请求到 /api/health 路径
    @GetMapping("/health")
    // 定义方法返回类型为 Map，Spring 会自动序列化为 JSON
    public Map<String, Object> health() {
        // LinkedHashMap 保留插入顺序；最终 JSON 字段顺序就是稳定的
        //   status / service / version / timestamp（这顺序方便人眼读）
        // 创建 LinkedHashMap 存储响应数据
        Map<String, Object> r = new LinkedHashMap<>();
        // 三个字面常量
        // 后端在线 = "UP"
        // 设置服务状态为 UP
        r.put("status", "UP");
        // 来自 application.yml: spring.application.name
        // 设置服务名称
        r.put("service", "easygraph-backend");
        // 来自 build.gradle: version = '0.1.0'
        // 设置服务版本
        r.put("version", "0.1.0");
        // Instant.now() 拿当前时刻（线程安全）；toString() 转 ISO-8601
        // 设置当前时间戳
        r.put("timestamp", Instant.now().toString());
        // 返回 Map → Spring 自动 JSON 序列化
        return r;
    // health 方法体结束
    }

    /**
     * GET /api/health/components —— 各中间件 / LLM 连通性总览。
     *
     * 云端运维快速排查用：
     *   curl http:     localhost:12800/api/health/components
     *
     * 响应：
     *   { ok: true, components: { neo4j, qdrant, redis, mysql, rabbitmq, llm }, timestamp }
     */
    // 映射 GET 请求到 /api/health/components 路径
    @GetMapping("/health/components")
    // 定义方法返回类型为 Map，Spring 会自动序列化为 JSON
    public Map<String, Object> components() {
        // 创建 LinkedHashMap 存储响应数据
        Map<String, Object> r = new LinkedHashMap<>();
        // 每个组件的 ping 结果
        // 创建 LinkedHashMap 存储各组件健康状态
        Map<String, Object> comp = new LinkedHashMap<>();
        // Neo4j Bolt RETURN 1
        // ping Neo4j 服务
        comp.put("neo4j", neo4j.ping());
        // Qdrant HTTP /healthz
        // ping Qdrant 服务
        comp.put("qdrant", qdrant.ping());
        // Redis PING
        // ping Redis 服务
        comp.put("redis", redis.ping());
        // MySQL SELECT 1
        // ping MySQL 服务
        comp.put("mysql", mysql.ping());
        // AMQP 建 channel
        // ping RabbitMQ 服务（如果不为 null）
        comp.put("rabbitmq", rabbit != null && rabbit.ping());
        // LLM 探活（自定义）
        // ping LLM 服务（如果不为 null）
        comp.put("llm", llm != null && llm.ping());
        // 任一组件 false → ok=false（让脚本能 grep 判断）
        // 判断所有组件是否都正常
        boolean all = comp.values().stream().allMatch(v -> Boolean.TRUE.equals(v));
        // 设置整体状态
        r.put("ok", all);
        // 设置各组件状态
        r.put("components", comp);
        // 设置时间戳
        r.put("timestamp", Instant.now().toString());
        // 返回响应
        return r;
    // components 方法体结束
    }

    /**
     * GET /api/hello —— 最简"我能响应"端点。
     * 一般用于"对照真实业务端点确认网络 / 路由 / 反代都通"。
     */
    // 映射 GET 请求到 /api/hello 路径
    @GetMapping("/hello")
    // 定义方法返回类型为 Map，Spring 会自动序列化为 JSON
    public Map<String, Object> hello() {
        // 同样 Map → JSON
        // 创建 LinkedHashMap 存储响应数据
        Map<String, Object> r = new LinkedHashMap<>();
        // 对外可见文案：应用名统一为 EasyGraph
        // 设置欢迎消息
        r.put("message", "Hello from EasyGraph!");
        // 返回响应
        return r;
    // hello 方法体结束
    }
// HealthController 类声明结束
}
