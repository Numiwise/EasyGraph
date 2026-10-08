package com.lightrag.v4.controller;

/*
 * ============================================================================
 * GraphController —— Neo4j 图谱查询端点
 * ============================================================================
 *
 * V4 通过 Neo4jClient 直连 Neo4j Bolt (7687) 协议，**不**经过 LightRAG。
 * 这是为了：
 *   - UI 想看 entity 列表时，不需要先起 LightRAG 容器
 *   - Neo4j 容器始终在跑（不在 docker-java 编排里）
 *   - Spring 后端任何时候都能看图谱
 *
 * ----------------------------------------------------------------------------
 * 接口
 * ----------------------------------------------------------------------------
 *
 *   GET /api/graph/health
 *     Neo4j 是否连得上（ping）。
 *
 *   GET /api/graph/workspaces
 *     列 Neo4j 上所有 "g0X_..." 形态的 label，每个带节点数。
 *     等价于：
 *       CALL db.labels() YIELD label
 *       WHERE label =~ 'g0[0-9]_.+'
 *       RETURN label, count
 *     两步：先取 label，再在同 session 查每个 label 的节点数
 *     （Neo4j 5.x driver 同一个 session 不能并行）
 *
 *   GET /api/graph/entities?label=g01_xxx&limit=10
 *     采样某 workspace 的前 N 个实体（按任意顺序），返回 {name, type}。
 *
 *   GET /api/graph/debug-entities?label=...
 *     调试端点：用 while(hasNext) 替代 .list(Function) 拿到 raw 数据。
 *     当 .list(Function) 返回空时可用这个排查问题。
 *
 * ============================================================================
 */

import com.lightrag.v4.client.Neo4jClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Neo4j 图谱查询 controller。
 *
 * 实际 CRUD 在 Neo4jClient 里 —— 这一层只是 HTTP 路由。
 */
@RestController
@RequestMapping("/api/graph")
public class GraphController {

    private final Neo4jClient neo4j;

    public GraphController(Neo4jClient neo4j) {
        this.neo4j = neo4j;
    }

    /** GET /api/graph/health —— Neo4j 连接探活。 */
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("neo4j_connected", neo4j.ping());
        return r;
    }

    /** GET /api/graph/workspaces —— 列 Neo4j 上所有 sub_topic label + 节点数。 */
    @GetMapping("/workspaces")
    public Map<String, Object> listWorkspaces() {
        List<Map> labels = neo4j.listWorkspaceLabels();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("count", labels.size());
        r.put("workspaces", labels);
        return r;
    }

    /** GET /api/graph/entities?label=...&limit=10 —— 采样前 N 个实体。 */
    @GetMapping("/entities")
    public Map<String, Object> entities(@RequestParam String label,
                                       @RequestParam(defaultValue = "10") int limit) {
        List<Map> sample = neo4j.sampleEntities(label, limit);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("label", label);
        r.put("count", sample.size());
        r.put("entities", sample);
        return r;
    }

    /**
     * GET /api/graph/debug-entities?label=g01_xxx —— 调试端点。
     *
     * 当 sampleEntities 用 .list(Function) 拿到空 list 时，
     * 用这个端点用 while(hasNext) 的方式打印 raw rows，看看到底有没有数据。
     * 排查过是 Neo4j 5.x driver 在 .list(Function) 上有 bug；
     * 后续踩到类似问题再打开。
     */
    @GetMapping("/debug-entities")
    public Map<String, Object> debugEntities(@RequestParam(defaultValue = "g03_varieties") String label) {
        Map<String, Object> r = new LinkedHashMap<>();
        try (org.neo4j.driver.Session s = neo4j.driverSession()) {
            org.neo4j.driver.Result res = s.run(
                "MATCH (n:`" + label + "`) " +
                "RETURN n.entity_id AS name, coalesce(n.entity_type,'其他') AS type " +
                "LIMIT 5"
            );
            List<Map> rows = new java.util.ArrayList<>();
            while (res.hasNext()) {
                var rec = res.next();
                rows.add(Map.of("name", String.valueOf(rec.get("name").asObject()),
                        "type", String.valueOf(rec.get("type").asObject())));
            }
            r.put("ok", true);
            r.put("rows", rows);
        } catch (Exception e) {
            r.put("ok", false);
            r.put("error", e.getClass().getName() + ": " + e.getMessage());
            r.put("stack", java.util.Arrays.stream(e.getStackTrace()).limit(8).map(Object::toString).toList());
        }
        return r;
    }
}
