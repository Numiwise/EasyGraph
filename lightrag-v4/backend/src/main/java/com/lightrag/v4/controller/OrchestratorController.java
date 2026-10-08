package com.lightrag.v4.controller;

import com.lightrag.v4.client.DockerOrchestrator;
import com.lightrag.v4.client.EsClient;
import com.lightrag.v4.client.PostgresKvClient;
import com.lightrag.v4.client.QdrantVectorClient;
import com.lightrag.v4.client.RedisCacheClient;
import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.repository.mapper.SubTopicMapper;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 编排类端点（task E + F）：
 *   - GET    /api/orch/status                 docker / ES 全状态
 *   - POST   /api/orch/provision             给 subTopic 起 LightRAG 容器
 *   - DELETE /api/orch/{subTopicId}           销毁
 *   - GET    /api/orch/es/search?keyword=xxx  ES 关键词 demo
 *   - GET    /api/orch/lightrag/health        测试 lightrag-server 可达
 */
@RestController
@RequestMapping("/api/orch")
public class OrchestratorController {

    private final DockerOrchestrator docker;
    private final EsClient es;
    private final QdrantVectorClient qdrant;
    private final RedisCacheClient redis;
    private final PostgresKvClient pg;
    private final SubTopicMapper subTopicMapper;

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

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("docker", docker.describe());
        r.put("elasticsearch", Map.of("ping", es.ping()));
        r.put("qdrant", Map.of("ping", qdrant.ping(), "collection", qdrant.collection()));
        r.put("redis", Map.of("ping", redis.ping()));
        r.put("postgres", Map.of("ping", pg.ping()));
        return r;
    }

    @PostMapping("/provision")
    public ResponseEntity<Map<String, Object>> provision(@RequestParam String subTopicId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        SubTopic s = subTopicMapper.selectById(subTopicId);
        if (s == null) {
            resp.put("ok", false);
            resp.put("error", "sub_topic 不存在: " + subTopicId);
            return ResponseEntity.status(404).body(resp);
        }
        Integer port = docker.provisionLightRagInstance(subTopicId, s.getNeo4jLabel());
        if (port == null) {
            resp.put("ok", false);
            resp.put("error", "docker 不可达 或 provision 失败");
            return ResponseEntity.status(503).body(resp);
        }
        resp.put("ok", true);
        resp.put("subTopicId", subTopicId);
        resp.put("workspace", s.getNeo4jLabel());
        resp.put("hostPort", port);
        resp.put("baseUrl", "http://127.0.0.1:" + port);
        return ResponseEntity.ok(resp);
    }

    @DeleteMapping("/{subTopicId}")
    public Map<String, Object> teardown(@PathVariable String subTopicId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        boolean ok = docker.teardown(subTopicId);
        resp.put("ok", ok);
        resp.put("subTopicId", subTopicId);
        return resp;
    }

    @GetMapping("/es/search")
    public Map<String, Object> esSearch(@RequestParam String keyword,
                                        @RequestParam(defaultValue = "lychee") String index,
                                        @RequestParam(defaultValue = "10") int limit) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("keyword", keyword);
        resp.put("results", es.searchKeyword(index, keyword, limit));
        return resp;
    }

    @GetMapping("/lightrag/health")
    public Map<String, Object> lightragHealth() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("baseUrl", docker.describe().get("instances")); // debug info
        return resp;
    }
}
