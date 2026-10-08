package com.lightrag.v4.controller;

/*
 * ============================================================================
 * HealthController —— "/api/health" 和 "/api/hello"
 * ============================================================================
 *
 * 一句话：这是 V4 后端最简单的一个 controller。专门做"探活"——确认后端还活着。
 *
 * 谁调它？
 *   - 监控脚本（curl /api/health 看 HTTP 状态码）
 *   - 前端启动时调用一下确保后端 OK
 *   - docker healthcheck 之类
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
 * ============================================================================
 */

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 健康检查 / Hello 端点。
 *
 * 这是写起来最"快乐"的一个 controller：
 *   - 不读数据库
 *   - 不调 LLM
 *   - 不连任何外部服务
 * 启动后立刻可用，纯粹当 ping 用。
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    /**
     * GET /api/health —— 健康检查。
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
     * GET /api/hello —— 最简"我能响应"端点。
     * 一般用于"对照真实业务端点确认网络 / 路由 / 反代都通"。
     */
    @GetMapping("/hello")
    public Map<String, Object> hello() {
        // 同样 Map → JSON
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("message", "Hello from V4!");
        return r;
    }
}
