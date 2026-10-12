package com.lightrag.v4.controller;

/*
 * ============================================================================
 * OrchestratorController —— 编排 + 系统状态（/api/orch/*）
 * ============================================================================
 *
 * 一句话：根据 sub_topic 动态起 LightRAG 容器 + 把所有中间件状态聚成一个端点。
 *
 * 谁调它？
 *   - 前端 TopicView.vue "子主题" tab（"启动" 按钮、"🚀 一次性起所有" 按钮）
 *   - 前端 SettingsView.vue 系统状态页
 *
 * 它调谁？
 *   - DockerOrchestrator —— docker-java 拉/停 LightRAG 容器
 *   - Neo4jClient / PostgresKvClient / RedisCacheClient / QdrantVectorClient / EsClient
 *   - SubTopicMapper —— 查 sub_topic 拿 neo4jLabel
 *
 * ============================================================================
 */

// DockerOrchestrator —— docker-java SDK 包装，负责动态拉起 / 销毁 LightRAG 容器
import com.lightrag.v4.client.DockerOrchestrator;
// EsClient —— Elasticsearch HTTP REST 客户端（关键词检索）
import com.lightrag.v4.client.EsClient;
// PostgresKvClient —— Postgres + HikariCP，用于 LightRAG KV + DocStatus
import com.lightrag.v4.client.PostgresKvClient;
// QdrantVectorClient —— Qdrant 向量库 HTTP REST 客户端
import com.lightrag.v4.client.QdrantVectorClient;
// RedisCacheClient —— Redis 缓存客户端（Spring Data Redis / Lettuce）
import com.lightrag.v4.client.RedisCacheClient;
// SubTopic —— 子主题实体
import com.lightrag.v4.domain.SubTopic;
// SubTopicMapper —— MyBatis-Plus 的子主题 DAO
import com.lightrag.v4.repository.mapper.SubTopicMapper;
// 通配导入 web.bind.annotation 注解（@RestController / @RequestMapping / @RequestParam / @PathVariable）
import org.springframework.web.bind.annotation.*;

// LinkedHashMap —— 保留插入顺序的 HashMap
import java.util.LinkedHashMap;
// Map —— 键值对映射
import java.util.Map;

/**
 * 编排 + 系统状态入口。
 *
 * 编排（provision）让 V4 真正实现了"按需拉容器"，而不是 V3 那种 7 个固定容器。
 */
@RestController
@RequestMapping("/api/orch")
public class OrchestratorController {

    // 6 个依赖。OrchestratorController 几乎完全是个"调度室"：把请求转给对应 client
    private final DockerOrchestrator docker;        // docker-java 拉/停容器
    private final EsClient es;                       // ES 关键词（容器未启，目前 ping=false）
    private final QdrantVectorClient qdrant;         // 向量库
    private final RedisCacheClient redis;            // 缓存
    private final PostgresKvClient pg;              // PG KV/DocStatus
    private final SubTopicMapper subTopicMapper;     // 查 sub_topic

    // 6 个依赖 → 6 个参数构造器。Spring 一次性都帮你 new 进来
    public OrchestratorController(DockerOrchestrator docker, EsClient es,
                                  QdrantVectorClient qdrant, RedisCacheClient redis,
                                  PostgresKvClient pg, SubTopicMapper subTopicMapper) {
        this.docker = docker;
        this.es = es;
        this.qdrant = qdrant;
        this.redis = redis;
        this.pg = pg;
        this.subTopicMapper = subTopicMapper;
    }

    /**
     * GET /api/orch/status —— 系统状态总览。
     *
     * 把 5 个中间件 + docker 一并 ping，结果聚合到一个 Map。
     */
    @GetMapping("/status")
    public Map<String, Object> status() {
        // Map<String, Object> 里再嵌一个 Map
        //   { docker: {...}, elasticsearch: {...}, qdrant: {...}, ... }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        // docker.describe() 返 {dockerHost, image, networkName, reachable, instances, ports}
        r.put("docker", docker.describe());
        // Map.of 不可变 Map
        r.put("elasticsearch", Map.of("ping", es.ping()));
        r.put("qdrant", Map.of("ping", qdrant.ping(), "collection", qdrant.collection()));
        r.put("redis", Map.of("ping", redis.ping()));
        r.put("postgres", Map.of("ping", pg.ping()));
        return r;
    }

    /**
     * POST /api/orch/provision?subTopicId=xxx —— 起一个 LightRAG 容器。
     *
     * @param subTopicId 必传，sub_topic 表的 id
     * @return {ok, subTopicId, workspace, hostPort, baseUrl} 或 404
     */
    @PostMapping("/provision")
    public Map<String, Object> provision(@RequestParam String subTopicId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        // 查 sub_topic
        SubTopic s = subTopicMapper.selectById(subTopicId);
        // 找不到 → 返 ok=false + 错误信息
        if (s == null) {
            resp.put("ok", false);
            resp.put("error", "sub_topic 不存在: " + subTopicId);
            return resp;
        }
        // 调 docker client 起容器（可能返 null = docker 不可达）
        Integer port = docker.provisionLightRagInstance(subTopicId, s.getNeo4jLabel());
        if (port == null) {
            resp.put("ok", false);
            resp.put("error", "docker 不可达 或 provision 失败");
            return resp;
        }
        // 成功
        resp.put("ok", true);
        resp.put("subTopicId", subTopicId);
        resp.put("workspace", s.getNeo4jLabel());
        resp.put("hostPort", port);
        resp.put("baseUrl", "http://127.0.0.1:" + port);
        return resp;
    }

    /**
     * DELETE /api/orch/{subTopicId} —— 销毁容器。
     *
     * @return {ok, subTopicId}
     */
    @DeleteMapping("/{subTopicId}")
    public Map<String, Object> teardown(@PathVariable String subTopicId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        // docker.teardown 返 boolean
        boolean ok = docker.teardown(subTopicId);
        resp.put("ok", ok);
        resp.put("subTopicId", subTopicId);
        return resp;
    }

    /**
     * GET /api/orch/es/search?keyword=xxx&index=yy —— ES 关键词 demo。
     *
     * 暂未启动 ES 容器（默认返 []）。启动后这里会真起作用。
     */
    @GetMapping("/es/search")
    public Map<String, Object> esSearch(
            @RequestParam String keyword,
            @RequestParam(defaultValue = "lychee") String index,
            @RequestParam(defaultValue = "10") int limit) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("keyword", keyword);
        // es.searchKeyword(index, keyword, limit) 返 List<Map>
        resp.put("results", es.searchKeyword(index, keyword, limit));
        return resp;
    }
}
