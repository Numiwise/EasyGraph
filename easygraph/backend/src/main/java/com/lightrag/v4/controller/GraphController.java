package com.lightrag.v4.controller;

/*
 * ============================================================================
 * GraphController —— "/api/graph/*" Neo4j 图谱查询端点
 * ============================================================================
 *
 * 一句话：把 Neo4j 上的 workspace 列表 + 实体采样暴露成 HTTP。
 *
 * 谁调它？
 *   - 前端 GraphView.vue / TopicView.vue 的"图谱" tab
 *
 * 它调谁？
 *   - Neo4jClient（直连 Neo4j Bolt）
 *
 * 接口一览：
 *   GET /api/graph/health              Neo4j 是否连得上
 *   GET /api/graph/workspaces          列 Neo4j 上 g0X_... 形态的 label + 节点数
 *   GET /api/graph/entities?label=...  采样某 workspace 的前 N 个实体
 *   GET /api/graph/debug-entities?label=...  调试端点（看 raw rows）
 *
 * ============================================================================
 */

// Neo4jClient —— 跟 Neo4j 图数据库通信的 Bolt 协议包装
import com.lightrag.v4.client.Neo4jClient;
// GetMapping —— 标记方法处理 HTTP GET 请求
import org.springframework.web.bind.annotation.GetMapping;
// RequestMapping —— 类级路径前缀（这里 "/api/graph"）
import org.springframework.web.bind.annotation.RequestMapping;
// RequestParam —— 把 URL ?key=value 形式的参数绑定到方法参数
import org.springframework.web.bind.annotation.RequestParam;
// RestController —— 标记本类是 REST 控制器（自动 JSON 序列化）
import org.springframework.web.bind.annotation.RestController;
// SubTopicMapper —— 查该主题下所有子图的 neo4jLabel（总图并集模式用）
import com.lightrag.v4.repository.mapper.SubTopicMapper;

// LinkedHashMap —— 保留插入顺序的 HashMap
import java.util.LinkedHashMap;
// ArrayList —— 可变数组 List 实现（并集模式收集子图 label 用）
import java.util.ArrayList;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;

/**
 * Neo4j 图谱查询 controller。
 *
 * 实际 CRUD 在 Neo4jClient 里 —— 这一层只是 HTTP 路由。
 */
@RestController
@RequestMapping("/api/graph")
public class GraphController {

    // Neo4j 客户端（构造器注入）
    private final Neo4jClient neo4j;
    // 子主题 mapper：总图（g00_master_all）走"并集模式"时，
    //   需要查该主题下所有子图的 neo4jLabel（并集 = 各子图节点/边的合并去重）
    private final SubTopicMapper subTopicMapper;

    public GraphController(Neo4jClient neo4j, SubTopicMapper subTopicMapper) {
        this.neo4j = neo4j;
        this.subTopicMapper = subTopicMapper;
    }

    /**
     * GET /api/graph/health —— Neo4j 连接是否活着。
     *
     * 响应：{ "neo4j_connected": true | false }
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("neo4j_connected", neo4j.ping());
        return r;
    }

    /**
     * GET /api/graph/workspaces —— 列 Neo4j 上"g0X_..."形态的所有 label + 节点数。
     *
     * 响应：{
     *   "ok": true,
     *   "count": 5,
     *   "workspaces": [ {label, count}, ... ]
     * }
     */
    @GetMapping("/workspaces")
    public Map<String, Object> listWorkspaces() {
        // Neo4jClient.listWorkspaceLabels() 返 [{label, count}]
        List<Map> labels = neo4j.listWorkspaceLabels();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("count", labels.size());
        r.put("workspaces", labels);
        return r;
    }

    /**
     * GET /api/graph/entities?label=...&limit=10 —— 采样前 N 个实体。
     *
     * @param label Neo4j label（= sub_topic.neo4jLabel）
     * @param limit 最多取几个（默认 10）
     * @return { ok, label, count, entities: [{name, type}] }
     */
    @GetMapping("/entities")
    public Map<String, Object> entities(
            @RequestParam String label,
            // required=false + defaultValue 让 limit 可选
            @RequestParam(defaultValue = "10") int limit) {
        // Neo4jClient.sampleEntities(label, limit) 返 [{name, type}]
        List<Map> sample = neo4j.sampleEntities(label, limit);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("label", label);
        r.put("count", sample.size());
        r.put("entities", sample);
        return r;
    }

    /**
     * GET /api/graph/debug-entities?label=... —— 调试端点。
     *
     * 用 while(hasNext) 直接读 raw rows（不经过 .list(Function)）。
     * 当 sampleEntities 拿空 list 时可用这个排查是否 driver 抽风。
     *
     * 响应：{ ok, rows: [{name, type}], error?, stack? }
     */
    @GetMapping("/debug-entities")
    public Map<String, Object> debugEntities(
            @RequestParam(defaultValue = "g03_varieties") String label) {
        // 返 Map 给前端
        Map<String, Object> r = new LinkedHashMap<>();
        // try-with-resources：用完自动 close session
        try (org.neo4j.driver.Session s = neo4j.driverSession()) {
            // 跑 Cypher：取 n.entity_id 和 n.entity_type，最多 5 条
            org.neo4j.driver.Result res = s.run(
                "MATCH (n:`" + label + "`) " +
                "RETURN n.entity_id AS name, coalesce(n.entity_type,'其他') AS type " +
                "LIMIT 5"
            );
            // rows 数组
            List<Map> rows = new java.util.ArrayList<>();
            // while(hasNext) 拿每一行（不用 .list() 避免 driver 抽风）
            while (res.hasNext()) {
                // next() 拿这一行
                var rec = res.next();
                // rec.get("name") 拿 n.entity_id 字段；asObject() 返 Object；String.valueOf 转 String
                rows.add(Map.of("name", String.valueOf(rec.get("name").asObject()),
                        "type", String.valueOf(rec.get("type").asObject())));
            }
            // 成功
            r.put("ok", true);
            r.put("rows", rows);
        } catch (Exception e) {
            // 失败也返 Map，但 ok=false 带错误信息（便于排查）
            r.put("ok", false);
            r.put("error", e.getClass().getName() + ": " + e.getMessage());
            // 前 8 帧栈帧
            r.put("stack", java.util.Arrays.stream(e.getStackTrace())
                    .limit(8).map(Object::toString).toList());
        }
        return r;
    }

    /**
     * GET /api/graph/debug-node?label=...&name=... —— 调试：看单个节点的全部属性名。
     *
     * 用途：确认 V2 复制过来的节点用的属性键到底是什么
     *       （比如描述是存成 description 还是 summary / text / content）。
     * 只用于排查，确认后可以删。
     *
     * 响应：{ ok, props: { ...全部属性 }, keys: [属性名数组] }
     */
    @GetMapping("/debug-node")
    public Map<String, Object> debugNode(
            @RequestParam String label,
            @RequestParam String name) {
        Map<String, Object> r = new java.util.LinkedHashMap<>();
        try (org.neo4j.driver.Session s = neo4j.driverSession()) {
            org.neo4j.driver.Result res = s.run(
                "MATCH (n:`" + label + "`) WHERE n.entity_id = $name " +
                "RETURN properties(n) AS props LIMIT 1",
                java.util.Map.<String, Object>of("name", name)
            );
            if (res.hasNext()) {
                Object props = res.next().get("props").asObject();
                r.put("ok", true);
                r.put("props", props);
                if (props instanceof java.util.Map<?, ?> m) {
                    r.put("keys", new java.util.ArrayList<>(m.keySet()));
                }
            } else {
                r.put("ok", false);
                r.put("error", "未找到该实体");
            }
        } catch (Exception e) {
            r.put("ok", false);
            r.put("error", e.getClass().getName() + ": " + e.getMessage());
        }
        return r;
    }

    /**
     * GET /api/graph/sample?label=...&limit=120 —— 采样整个子图（节点+边）给前端 SVG 渲染。
     *
     * 响应：{ ok, label, count: 节点数, edges: 边数, nodes: [{id, type}], edges: [{source, rel, target}] }
     */
    @GetMapping("/sample")
    public Map<String, Object> sampleGraph(
            @RequestParam String label,
            @RequestParam(defaultValue = "120") int limit) {
        // 上限 500 防止拖垮 Neo4j
        int realLimit = Math.min(Math.max(limit, 10), 500);
        // Neo4jClient.sampleGraph(label, realLimit) 返 {nodes, edges}
        Map<String, Object> raw = neo4j.sampleGraph(label, realLimit);
        // 拆出来方便前端用
        @SuppressWarnings("unchecked")
        List<Map> nodes = (List<Map>) raw.getOrDefault("nodes", java.util.Collections.emptyList());
        @SuppressWarnings("unchecked")
        List<Map> edges = (List<Map>) raw.getOrDefault("edges", java.util.Collections.emptyList());
        // 响应包装
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("label", label);
        r.put("limit", realLimit);
        r.put("count", nodes.size());
        r.put("edgeCount", edges.size());
        r.put("nodes", nodes);
        r.put("edges", edges);
        return r;
    }

    /**
     * GET /api/graph/sample_pruned?label=...&limit=400&min_degree=2
     * —— 剪枝后的克隆视图（仅供前端展示，不参与问答）。
     *
     * 这是 EasyGraph 壳的核心展示能力之一：
     *   - LightRAG 的"全图"由它自己持有（问答用）。
     *   - 前端展示用这个"剪过游离节点"的克隆视图，视觉上更干净。
     *   - min_degree=2 会删掉所有度 < 2 的节点（只连 1 条边或孤立的）。
     *
     * V4 升级：
     *   - 上限提到 2000（g00 总图实测 904 实体，全展示才不截断）
     *   - min_degree 默认按 label 自动决定：
     *       label == "g00_master_all" → min_degree=2（删游离节点）
     *       其他子图 → min_degree=1（保留 1-度节点，避免子图被砍空）
     *
     * 响应：{ ok, label, count, edgeCount, prunedCount, originalCount, nodes, edges }
     */
    @GetMapping("/sample_pruned")
    public Map<String, Object> sampleGraphPruned(
            @RequestParam String label,
            @RequestParam(defaultValue = "2000") int limit,
            @RequestParam(defaultValue = "0") int minDegree) {
        // 上限 2000（覆盖 g00 全图 ~904 实体 + 余量）
        int realLimit = Math.min(Math.max(limit, 10), 2000);
        // minDegree 自动：传 0 时按 label 决定
        int realMinDegree = minDegree > 0
                ? Math.min(Math.max(minDegree, 1), 5)
                : ("g00_master_all".equalsIgnoreCase(label) ? 2 : 1);

        Map<String, Object> raw;
        // ===== 总图（g00_master_all）走"并集模式" =====
        // 用户定义：总图 = 各子图的并集（不复制数据；读的时候合并去重）。
        // 查该主题下所有子图的 neo4jLabel，交给 sampleGraphUnion 在 Java 层合并。
        if ("g00_master_all".equalsIgnoreCase(label)) {
            List<com.lightrag.v4.domain.SubTopic> subs = subTopicMapper.selectByTopicId("t_demo_lychee_v2");
            List<String> labels = new ArrayList<>();
            for (com.lightrag.v4.domain.SubTopic st : subs) {
                if (st.getNeo4jLabel() != null && !st.getNeo4jLabel().isBlank()) {
                    labels.add(st.getNeo4jLabel());
                }
            }
            raw = neo4j.sampleGraphUnion(labels, realLimit, realMinDegree);
        } else {
            // 子图：走单 label 剪枝采样
            raw = neo4j.sampleGraphPruned(label, realLimit, realMinDegree);
        }
        @SuppressWarnings("unchecked")
        List<Map> nodes = (List<Map>) raw.getOrDefault("nodes", java.util.Collections.emptyList());
        @SuppressWarnings("unchecked")
        List<Map> edges = (List<Map>) raw.getOrDefault("edges", java.util.Collections.emptyList());
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("label", label);
        r.put("limit", realLimit);
        r.put("minDegree", realMinDegree);
        r.put("count", nodes.size());
        r.put("edgeCount", edges.size());
        // 剪掉了多少 / 原本多少（前端可显示"已剪枝 N 个游离节点"）
        r.put("prunedCount", raw.getOrDefault("prunedCount", 0));
        r.put("originalCount", raw.getOrDefault("originalCount", 0));
        r.put("nodes", nodes);
        r.put("edges", edges);
        return r;
    }
}
