package com.lightrag.v4.controller;

/*
 * ============================================================================
 * HealthController —— "/api/health" 和 "/api/hello" + 组件健康总览
 * ============================================================================
 *
 * 一句话：这是 EasyGraph 后端最简单的一个 controller。专门做"探活"——确认后端还活着。
 *
 * 谁调它？
 *   - 监控脚本（curl /api/health 看 HTTP 状态码）
 *   - 前端启动时调用一下确保后端 OK
 *   - docker healthcheck 之类
 *   - 云端运维查 /api/health/components 看各中间件状态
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

// DockerOrchestrator —— 看 docker daemon 通不通
import com.lightrag.v4.client.DockerOrchestrator;
// LlmClient —— LLM 连通性
import com.lightrag.v4.client.LlmClient;
// Neo4jClient —— Neo4j 连通性
import com.lightrag.v4.client.Neo4jClient;
// PostgresKvClient —— Postgres 连通性
import com.lightrag.v4.client.PostgresKvClient;
// QdrantVectorClient —— Qdrant 连通性
import com.lightrag.v4.client.QdrantVectorClient;
// RedisCacheClient —— Redis 连通性
import com.lightrag.v4.client.RedisCacheClient;
// GetMapping —— 标记方法处理 HTTP GET 请求
//   @GetMapping("/health") 表示 GET /health
import org.springframework.web.bind.annotation.GetMapping;
// RequestMapping —— 标记类的"路径前缀"（@RequestMapping("/api")），所有方法最终路径 = 前缀 + 方法上 GetMapping 的路径
import org.springframework.web.bind.annotation.RequestMapping;
// RestController —— @Controller + @ResponseBody 的组合
//   表示本类所有方法返回值直接序列化成 JSON，而不是去找同名模板
import org.springframework.web.bind.annotation.RestController;

// Instant —— Java 8 时间戳（毫秒精度），用来给 health 响应加个时间字段
import java.time.Instant;
// LinkedHashMap —— 保留插入顺序的 HashMap（保证 JSON 字段顺序稳定，便于调试）
import java.util.LinkedHashMap;
// Map —— 键值对映射（这里用 Map<String,Object> 构造响应体）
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
@RestController
@RequestMapping("/api")
public class HealthController {

    // 6 个依赖：组件健康总览用
    private final DockerOrchestrator docker;
    private final Neo4jClient neo4j;
    private final QdrantVectorClient qdrant;
    private final RedisCacheClient redis;
    private final PostgresKvClient pg;
    private final LlmClient llm;

    public HealthController(DockerOrchestrator docker, Neo4jClient neo4j,
                            QdrantVectorClient qdrant, RedisCacheClient redis,
                            PostgresKvClient pg, LlmClient llm) {
        this.docker = docker;
        this.neo4j = neo4j;
        this.qdrant = qdrant;
        this.redis = redis;
        this.pg = pg;
        this.llm = llm;
    }

    /**
     * GET /api/health —— 健康检查（简化版，只看后端进程）。
     *
     * 用法举例（curl）：
     *   curl http://localhost:11450/api/health
     * 返回 200 + JSON，包含 status / service / version / timestamp。
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        // LinkedHashMap 保留插入顺序；最终 JSON 字段顺序就是稳定的
        //   status / service / version / timestamp（这顺序方便人眼读）
        Map<String, Object> r = new LinkedHashMap<>();
        // 三个字面常量
        r.put("status", "UP");                          // 后端在线 = "UP"
        r.put("service", "v4-lightrag-backend");          // 来自 application.yml: spring.application.name
        r.put("version", "0.1.0");                        // 来自 build.gradle: version = '0.1.0'
        // Instant.now() 拿当前时刻（线程安全）；toString() 转 ISO-8601
        r.put("timestamp", Instant.now().toString());
        // 返回 Map → Spring 自动 JSON 序列化
        return r;
    }

    /**
     * GET /api/health/components —— 各中间件 / docker / LLM 连通性总览。
     *
     * 云端运维快速排查用：
     *   curl http://localhost:11800/api/health/components
     *
     * 响应：
     *   { ok: true, components: { docker: true, neo4j: true, qdrant: true, ... }, timestamp }
     */
    @GetMapping("/health/components")
    public Map<String, Object> components() {
        Map<String, Object> r = new LinkedHashMap<>();
        // 每个组件的 ping 结果
        Map<String, Object> comp = new LinkedHashMap<>();
        comp.put("docker", docker.reachable());         // docker daemon ping
        comp.put("neo4j", neo4j.ping());                // Neo4j Bolt RETURN 1
        comp.put("qdrant", qdrant.ping());              // Qdrant HTTP /healthz
        comp.put("redis", redis.ping());                // Redis PING
        comp.put("postgres", pg.ping());                // Postgres SELECT 1
        comp.put("llm", llm != null && llm.ping());     // LLM 探活（自定义）
        // 任一组件 false → ok=false（让脚本能 grep 判断）
        boolean all = comp.values().stream().allMatch(v -> Boolean.TRUE.equals(v));
        r.put("ok", all);
        r.put("components", comp);
        r.put("timestamp", Instant.now().toString());
        return r;
    }

    /**
     * GET /api/hello —— 最简"我能响应"端点。
     * 一般用于"对照真实业务端点确认网络 / 路由 / 反代都通"。
     */
    @GetMapping("/hello")
    public Map<String, Object> hello() {
        // 同样 Map → JSON
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("message", "Hello from EasyGraph!");   // 对外可见文案：应用名统一为 EasyGraph
        return r;
    }
}
