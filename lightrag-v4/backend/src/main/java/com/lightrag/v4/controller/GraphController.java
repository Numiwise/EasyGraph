package com.lightrag.v4.controller;

import com.lightrag.v4.client.Neo4jClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图谱查询 demo（v1.0）：列出 Neo4 中所有 g0X_ workspace labels
 *                     + 每个 workspace 的实体数 + 采样。
 *
 * 复用 v3-generalize 的 Neo4j display（bolt 17688）—— 已包含完整荔枝数据。
 */
@RestController
@RequestMapping("/api/graph")
public class GraphController {

    private final Neo4jClient neo4j;

    public GraphController(Neo4jClient neo4j) {
        this.neo4j = neo4j;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("neo4j_connected", neo4j.ping());
        return r;
    }

    @GetMapping("/workspaces")
    public Map<String, Object> listWorkspaces() {
        List<Map> labels = neo4j.listWorkspaceLabels();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("count", labels.size());
        r.put("workspaces", labels);
        return r;
    }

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

    /** 调试：返回原始 Cypher + 异常（看 Neo4j 5.x driver 适配）。 */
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