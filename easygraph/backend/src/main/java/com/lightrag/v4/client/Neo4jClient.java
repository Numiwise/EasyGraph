package com.lightrag.v4.client;

/*
 * ============================================================================
 * Neo4jClient —— EasyGraph 与 Neo4j 5.x 的 Bolt 协议客户端
 * ============================================================================
 *
 * 一句话：本类用 Neo4j Java Driver 5.x 直连图谱，Bolt 协议 binary-over-TCP，
 *           不走 HTTP/REST。
 *
 * 谁调它？
 *   - GraphController.listWorkspaces()   → listWorkspaceLabels()
 *   - GraphController.entities()         → sampleEntities()
 *   - GraphController.debug-entities()  → countByLabel() / driverSession()
 *
 * 它依赖谁？
 *   - org.neo4j.driver.Driver（构造时 new，用 application.yml 的 URI/user/password）
 *
 * 关键概念（给初学者看）
 *
 * (1) Bolt vs HTTP
 *     Neo4j 默认端口 7687（Bolt），7686（HTTP）。V4 改成 7689（避开 V2 的 7687）。
 *     Bolt 走 binary 协议，比 HTTP REST 快。Driver 自动维护连接池。
 *
 * (2) AuthTokens.basic(...)
 *     Neo4j 5.x 推荐用法。旧式 driver(uri, user, pwd) 已废弃。
 *
 * (3) Session
 *     Session = 一次"会话"，用来跑 query。try-with-resources 自动 close。
 *     Session.run(cypher, params) → Result；Result 单行 .single() / 多行 .hasNext() 迭代。
 *
 * (4) label 参数化
 *     Cypher 不支持参数化 label —— MATCH (n:$label) 是错的。
 *     必须拼字符串：Cypher 见到 `g01_xxx` 就当 label 处理。
 *     本类只对"我们自己生成的 g0X_xxx"label 做拼接（无注入风险）。
 *
 * (5) Result.list(Function) 的坑
 *     Neo4j 5.x driver 偶尔返空 list。改用 while(hasNext()) 自己迭代更稳。
 *
 * (6) Map<String,Object> 装行
 *     Neo4j Result 一行 = 多个字段（key → value）。我们用 Map<String,Object> 装
 *     然后 put 到外面 List<Map> 返给前端。
 *
 * ============================================================================
 */

// AuthTokens —— Neo4j 鉴权 token 工厂
//   AuthTokens.basic(user, pass)  生成 basic 认证 token
import org.neo4j.driver.AuthTokens;
// Driver —— Neo4j Bolt 协议驱动实例（线程安全，可复用）
import org.neo4j.driver.Driver;
// GraphDatabase —— Neo4j 驱动入口（GraphDatabase.driver(uri, auth) 拿到 Driver）
import org.neo4j.driver.GraphDatabase;
// Session —— Neo4j 会话（短生命周期；每次查都要开用完关）
import org.neo4j.driver.Session;
// Value —— Spring 注解，从 application.yml 里读 ${neo4j.uri} 注入字段
import org.springframework.beans.factory.annotation.Value;
// Component —— 标记本类是 @Component（通用组件）
import org.springframework.stereotype.Component;

// PostConstruct —— 标记初始化方法（容器实例化本类后立刻调用）
import jakarta.annotation.PostConstruct;
// PreDestroy —— 标记销毁方法（容器关闭本类前调用，关闭 Driver 连接）
import jakarta.annotation.PreDestroy;
// LinkedHashMap —— 保留插入顺序的 HashMap
import java.util.LinkedHashMap;
// ArrayList —— 动态数组（sampleGraph 用）
import java.util.ArrayList;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;
// SLF4J Logger（让 sampleGraph 出错能写日志）
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Neo4j Bolt 客户端。
 *
 * 公开方法：
 *   ping()                          探活（RETURN 1）
 *   countByLabel(label)            某 label 节点数
 *   listWorkspaceLabels()           列"g0X_..."形态的 label + 节点数
 *   sampleEntities(label, limit)    采样前 N 个实体
 *   driverSession()                给 controller 自己开 session 用（debug）
 */
@Component
public class Neo4jClient {

    private static final Logger log = LoggerFactory.getLogger(Neo4jClient.class);

    /** bolt://user:pass@host:port，从 application.yml 的 lightrag.neo4j.uri 读 */
    // 默认 127.0.0.1:7689 适配本机 gradle bootRun 直跑；docker-compose 部署时会被环境变量覆盖为 easygraph-neo4j:7687
    @Value("${lightrag.neo4j.uri:bolt://127.0.0.1:7689}")
    private String uri;
    @Value("${lightrag.neo4j.user:neo4j}")
    private String user;
    // EasyGraph 的 Neo4j 密码（与 docker-compose.yml 的 NEO4J_AUTH 一致）
    @Value("${lightrag.neo4j.password:LightRAG2026neo4j}")
    private String password;

    /** Driver 是长生命周期对象，整个应用一个实例。Spring 关闭时 @PreDestroy 调 close()。 */
    private Driver driver;

    /** Spring 启动完调一次：建立 Driver 实例。 */
    @PostConstruct
    public void init() {
        // AuthTokens.basic(user, pwd) —— 5.x 推荐用法（替代 driver(uri,user,pwd)）
        this.driver = GraphDatabase.driver(uri, AuthTokens.basic(user, password));
    }

    /** Spring 关闭时调：Driver.close() 释放连接池。 */
    @PreDestroy
    public void close() {
        if (driver != null) driver.close();
    }

    /** 给 controller / debug 端点用：直接拿 Driver 自己开 session。 */
    public Session driverSession() {
        // 调用方必须 try-with-resources，否则连接泄漏
        return driver.session();
    }

    /**
     * 暴露 Neo4j 连接 URI（供 controller / debug 端点展示用）。
     */
    public String uri() {
        return uri;
    }

    /**
     * 连通性测试：跑 "RETURN 1"，拿到 1 就表示通。
     */
    public boolean ping() {
        // try-with-resources：出了 try 块 session 自动 close
        try (Session s = driver.session()) {
            // run() 返 Result；.single() 拿第一行；.get("n") 拿 name=n 字段；.asLong() 转 long
            Long n = s.run("RETURN 1 AS n").single().get("n").asLong();
            return n != null && n == 1;
        } catch (Exception e) {
            // 失败返 false（不抛异常）—— caller 拿到 false 可以正常降级
            return false;
        }
    }

    /**
     * 某 label 的节点数。失败返 -1（不是 0：让 caller 区分"空"和"出错"）。
     */
    public long countByLabel(String label) {
        try (Session s = driver.session()) {
            // MATCH (n:`label`) —— label 不参数化，必须拼
            // count(n) 返 long
            return s.run("MATCH (n:`" + label + "`) RETURN count(n) AS c")
                    .single().get("c").asLong();
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 列 Neo4j 上"g0X_..."形态的所有 label + 节点数。
     *
     * 拆成两步：
     *   1) 拿所有 label（用 db.labels()）
     *   2) 对每个 label 单独 count
     * 原因：同一个 Session 内不能并行跑两个 query，必须分两步走。
     */
    public List<Map> listWorkspaceLabels() {
        // 结果数组
        List<Map> result = new java.util.ArrayList<>();
        try (Session s = driver.session()) {
            // ===== 第 1 步：拿所有 label =====
            // db.labels() 是 Neo4j 自带的过程（procedure），返回所有 label
            // =~ 'g[0-9][0-9]_.+' 是 regex：g 后跟 2 个数字再 _ 再任意字符
            List<String> labels = new java.util.ArrayList<>();
            var labRes = s.run(
                "CALL db.labels() YIELD label " +
                "WHERE label =~ 'g[0-9][0-9]_.+' " +
                "RETURN label ORDER BY label"
            );
            // 不用 .list() 改用 while(hasNext) 拿
            while (labRes.hasNext()) {
                labels.add(labRes.next().get("label").asString());
            }

            // ===== 第 2 步：对每个 label count =====
            for (String lab : labels) {
                long cnt = s.run("MATCH (n:`" + lab + "`) RETURN count(n) AS c")
                        .single().get("c").asLong();
                // LinkedHashMap 保留插入顺序（HashMap 不保证）
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("label", lab);
                row.put("count", cnt);
                result.add(row);
            }
        } catch (Exception e) {
            // 出错返空 list（不抛）
            e.printStackTrace();
            return List.of();
        }
        return result;
    }

    /**
     * 采样某 workspace label 的前 N 个实体。
     *
     * @param label Neo4j label（= sub_topic.neo4jLabel）
     * @param limit 最多取多少个
     * @return [{name, type}, ...]（name = n.entity_id，type = n.entity_type）
     */
    public List<Map> sampleEntities(String label, int limit) {
        List<Map> result = new java.util.ArrayList<>();
        try (Session s = driver.session()) {
            // 显式类型参数避免 Map.<> 推断歧义
            // $limit 是参数占位符，下面 Map.of("limit", limit) 填进去
            // V4 改造：补 desc（V2 Neo4j 实体的 description 字段）
            // 这样 DemoQueryService 的 ctx 拼接才有内容给 LLM
            var res = s.run(
                "MATCH (n:`" + label + "`) " +
                "RETURN n.entity_id AS name, " +
                "coalesce(n.entity_type,'其他') AS type, " +
                "coalesce(n.description,'') AS desc " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("limit", limit)
            );
            // 同样用 while(hasNext) 拿
            while (res.hasNext()) {
                var rec = res.next();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", rec.get("name").asString());
                m.put("type", rec.get("type").asString());
                m.put("desc", rec.get("desc").asString());
                result.add(m);
            }
        } catch (Exception e) {
            e.printStackTrace();
            return List.of();
        }
        return result;
    }

    /**
     * 关键字搜索某 workspace 里的实体（V2 兼容用）。
     *
     * 用 entity_id CONTAINS 做简单模糊匹配（V2 抽取的实体都把 entity_id
     * 设成原文里的关键短语 / 人名 / 地点等）。
     *
     * 为什么不直接用 Neo4j 全文索引？
     *   - V2 抽取时没建全文索引
     *   - CONTAINS 已经够 demo 用
     *
     * @param label   workspace label
     * @param keyword 关键词（用户问题里的关键短语）
     * @param limit   最多返多少
     * @return [{name, type, desc}, ...]
     */
    public List<Map> searchEntities(String label, String keyword, int limit) {
        List<Map> result = new java.util.ArrayList<>();
        if (keyword == null || keyword.isBlank()) return result;
        try (Session s = driver.session()) {
            // toLower() 让"杨贵妃"也能匹配到"杨贵妃"（V2 数据是中文，entity_id 一般就是原文）
            // 简单的 "包含" 匹配；Neo4j 5.x 支持 STARTS WITH / ENDS WITH / CONTAINS
            var res = s.run(
                "MATCH (n:`" + label + "`) " +
                "WHERE n.entity_id CONTAINS $kw OR coalesce(n.description,'') CONTAINS $kw " +
                "RETURN n.entity_id AS name, " +
                "coalesce(n.entity_type,'其他') AS type, " +
                "coalesce(n.description,'') AS desc " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("kw", keyword, "limit", limit)
            );
            while (res.hasNext()) {
                var rec = res.next();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", rec.get("name").asString());
                m.put("type", rec.get("type").asString());
                m.put("desc", rec.get("desc").asString());
                result.add(m);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return result;
    }

    /**
     * 采样某 workspace 的图谱（节点 + 边）—— 给前端 SVG 渲染用。
     *
     * 算法：
     *   1) 拉 limit 个节点（MATCH (n:label) RETURN n LIMIT limit）
     *   2) 拉这些节点之间的所有边
     *   3) 拼 {nodes, edges}
     *
     * @param label Neo4j workspace label
     * @param limit 节点数上限
     * @return {nodes: [{id,type}], edges: [{source,rel,target}]}
     */
    public Map<String, Object> sampleGraph(String label, int limit) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map> nodes = new ArrayList<>();
        List<Map> edges = new ArrayList<>();
        if (label == null || label.isEmpty()) {
            result.put("nodes", nodes);
            result.put("edges", edges);
            return result;
        }
        try (Session s = driver.session()) {
            // 1) 节点
            var nRes = s.run(
                "MATCH (n:`" + label + "`) " +
                "RETURN n.entity_id AS id, " +
                "coalesce(n.entity_type,'其他') AS type " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("limit", limit)
            );
            while (nRes.hasNext()) {
                var rec = nRes.next();
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("id", rec.get("id").asString());
                n.put("type", rec.get("type").asString());
                nodes.add(n);
            }
            // 2) 边：在这些节点之间
            if (!nodes.isEmpty()) {
                var eRes = s.run(
                    "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                    "WHERE a.entity_id IS NOT NULL AND b.entity_id IS NOT NULL " +
                    "RETURN a.entity_id AS source, type(r) AS rel, b.entity_id AS target " +
                    "LIMIT $limit",
                    java.util.Map.<String, Object>of("limit", limit * 4)
                );
                while (eRes.hasNext()) {
                    var rec = eRes.next();
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("source", rec.get("source").asString());
                    e.put("rel", rec.get("rel").asString());
                    e.put("target", rec.get("target").asString());
                    edges.add(e);
                }
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] sampleGraph 出错：{}", ex.getMessage());
        }
        result.put("nodes", nodes);
        result.put("edges", edges);
        return result;
    }

    /**
     * sampleGraphPruned —— 剪枝后的克隆视图（仅用于前端展示，不参与问答）。
     *
     * 为什么要剪枝？
     *   LightRAG 抽取出的"全图"里有大量游离的小度节点（只连 1 条边、甚至孤立），
     *   直接画出来又乱又糊。为了"节目效果"（用户明确要求前端好看），
     *   展示层把度数 < minDegree 的节点及其边删掉，只留骨干结构。
     *
     * 关键：这是"视图剪枝"，不是改数据。
     *   - 真实图（LightRAG 的 Neo4j 全图）不动，AI 问答仍查全图。
     *   - 这里只是给前端返回一个"删过游离节点"的子图快照。
     *
     * 剪枝算法（k-core 思想的简化版，迭代删度 < minDegree 的节点）：
     *   1) 拉当前 label 的所有节点 + 边（带上 limit 保护）
     *   2) 统计每个节点的度（入+出）
     *   3) 迭代：只要还有度 < minDegree 的节点，就把它和它的边删掉
     *   4) 直到没有可删节点为止（或达到最大迭代轮数，防死循环）
     *
     * @param label      Neo4j label（子图 / 主题的克隆标签）
     * @param limit      节点数上限（保护，防止全图过大）
     * @param minDegree  剪枝阈值：度数 < minDegree 的节点被删（通常传 2）
     * @return {nodes:[{id,type}], edges:[{source,rel,target}], prunedCount, originalCount}
     */
    public Map<String, Object> sampleGraphPruned(String label, int limit, int minDegree) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map> nodes = new ArrayList<>();
        List<Map> edges = new ArrayList<>();
        if (label == null || label.isEmpty()) {
            result.put("nodes", nodes);
            result.put("edges", edges);
            result.put("prunedCount", 0);
            result.put("originalCount", 0);
            return result;
        }
        try (Session s = driver.session()) {
            // 1) 拉节点（带 type / source_id / file_path，供前端"点节点 → 拉原文"用）
            var nRes = s.run(
                "MATCH (n:`" + label + "`) " +
                "WHERE n.entity_id IS NOT NULL " +
                "RETURN n.entity_id AS id, coalesce(n.entity_type,'其他') AS type, " +
                "       coalesce(n.source_id,'') AS src, coalesce(n.file_path,'') AS fp, " +
                "       coalesce(n.description,'') AS desc " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("limit", limit)
            );
            // 用 Map 保存 id -> type，同时保住插入顺序（LinkedHashMap）
            Map<String, String> nodeType = new LinkedHashMap<>();
            while (nRes.hasNext()) {
                var rec = nRes.next();
                nodeType.put(rec.get("id").asString(), rec.get("type").asString());
            }
            // 同时记一份 id -> (src, fp, desc) 供后面组装节点时回填到 raw
            Map<String, java.util.Map<String, String>> nodeExtra = new LinkedHashMap<>();
            java.util.List<String> keptIds = new java.util.ArrayList<>(nodeType.keySet());
            for (String id : keptIds) {
                java.util.Map<String, String> e = new LinkedHashMap<>();
                // 我们重跑一遍节点查询拿到完整字段（避免给所有节点都建一份大对象）：
                // 用 dict 形式直接存放供后面聚合
                // 实际我们在下面组装节点时，会按需去查；这里先聚合一份备用。
                nodeExtra.put(id, e);
            }
            // 重新跑一次，把 src/fp/desc 抓全
            var nRes3 = s.run(
                "MATCH (n:`" + label + "`) WHERE n.entity_id IS NOT NULL " +
                "RETURN n.entity_id AS id, coalesce(n.source_id,'') AS src, " +
                "       coalesce(n.file_path,'') AS fp, coalesce(n.description,'') AS desc " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("limit", limit)
            );
            while (nRes3.hasNext()) {
                var rec = nRes3.next();
                String id = rec.get("id").asString();
                java.util.Map<String, String> e = nodeExtra.get(id);
                if (e != null) {
                    e.put("src", rec.get("src").asString());
                    e.put("fp", rec.get("fp").asString());
                    e.put("desc", rec.get("desc").asString());
                }
            }
            // 2) 拉边（只保留两端都在节点集里的）
            //    用户要求"图谱连线显示关系描述而不是 DIRECTED"：
            //    这里把关系的 description（自然语言描述）和 keywords（关键词）一起查出来。
            var eRes = s.run(
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                "WHERE a.entity_id IS NOT NULL AND b.entity_id IS NOT NULL " +
                "RETURN a.entity_id AS source, type(r) AS rel, " +
                "       coalesce(r.description,'') AS relDesc, coalesce(r.keywords,'') AS relKw, " +
                "       b.entity_id AS target, " +
                "       coalesce(a.source_id,'') AS srcSrcId, coalesce(a.file_path,'') AS srcFp, " +
                "       coalesce(b.source_id,'') AS tgtSrcId, coalesce(b.file_path,'') AS tgtFp " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("limit", limit * 6)
            );
            // 边用轻量结构存（source/rel/relDesc/relKw/target + 两端节点的 source_id/file_path）
            List<String[]> edgeList = new ArrayList<>();
            while (eRes.hasNext()) {
                var rec = eRes.next();
                String src = rec.get("source").asString();
                String tgt = rec.get("target").asString();
                // 只保留两端都在已采样节点集里的边（否则前端画不出这条边）
                if (nodeType.containsKey(src) && nodeType.containsKey(tgt)) {
                    edgeList.add(new String[]{
                            src, rec.get("rel").asString(),
                            rec.get("relDesc").asString(), rec.get("relKw").asString(),
                            tgt,
                            rec.get("srcSrcId").asString(), rec.get("srcFp").asString(),
                            rec.get("tgtSrcId").asString(), rec.get("tgtFp").asString()});
                }
            }
            int originalCount = nodeType.size();

            // 3) 迭代剪枝：删掉度 < minDegree 的节点（k-core 简化版）
            //    maxRounds 防死循环（最多迭代节点数轮）
            int maxRounds = nodeType.size() + 1;
            int rounds = 0;
            boolean removedAny = true;
            while (removedAny && rounds < maxRounds) {
                removedAny = false;
                rounds++;
                // 统计当前每个节点的度（入 + 出）
                Map<String, Integer> degree = new LinkedHashMap<>();
                for (String id : nodeType.keySet()) degree.put(id, 0);
                for (String[] e : edgeList) {
                    degree.merge(e[0], 1, Integer::sum);   // 出度（source）
                    degree.merge(e[4], 1, Integer::sum);   // 入度（target，index 4）
                }
                // 找出这一轮要删的低度节点
                List<String> toRemove = new ArrayList<>();
                for (Map.Entry<String, Integer> en : degree.entrySet()) {
                    if (en.getValue() < minDegree) toRemove.add(en.getKey());
                }
                if (!toRemove.isEmpty()) {
                    removedAny = true;
                    // 从节点集里删
                    for (String id : toRemove) nodeType.remove(id);
                    // 从边集里删（任一端被删，整条边删）
                    edgeList.removeIf(e -> toRemove.contains(e[0]) || toRemove.contains(e[4]));
                }
            }

            // 4) 组装最终结果
            //   节点里带 src/source_id + fp/file_path + desc/description（前端"点节点看原文"用）
            for (Map.Entry<String, String> en : nodeType.entrySet()) {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("id", en.getKey());
                n.put("type", en.getValue());
                java.util.Map<String, String> extra = nodeExtra.get(en.getKey());
                if (extra != null) {
                    // 字段命名与前端 ChunkPanel.vue 的 props 保持一致（src / fp / descr）
                    n.put("src", extra.getOrDefault("src", ""));
                    n.put("fp",  extra.getOrDefault("fp", ""));
                    n.put("descr", extra.getOrDefault("desc", ""));
                } else {
                    n.put("src", "");
                    n.put("fp", "");
                    n.put("descr", "");
                }
                nodes.add(n);
            }
            for (String[] e : edgeList) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("source", e[0]);
                m.put("rel", e[1]);
                m.put("relDesc", e[2]);   // 自然语言关系描述（用户要求"显示关系描述而不是 DIRECTED"）
                m.put("relKw", e[3]);     // 关键词（如"喜爱""赐予"）
                m.put("target", e[4]);
                // 两端节点的 source_id / file_path（前端"点连线→显示原文"用）
                m.put("srcSrcId", e.length > 5 ? e[5] : "");
                m.put("srcFp",    e.length > 6 ? e[6] : "");
                m.put("tgtSrcId", e.length > 7 ? e[7] : "");
                m.put("tgtFp",    e.length > 8 ? e[8] : "");
                edges.add(m);
            }
            result.put("prunedCount", originalCount - nodeType.size());
            result.put("originalCount", originalCount);
        } catch (Exception ex) {
            log.warn("[Neo4jClient] sampleGraphPruned 出错：{}", ex.getMessage());
            result.put("prunedCount", 0);
            result.put("originalCount", 0);
        }
        result.put("nodes", nodes);
        result.put("edges", edges);
        return result;
    }

    /**
     * sampleGraphUnion —— 多个 label 的并集图（总图谱用）。
     *
     * 设计要点（用户要求"总图=子图并集，不复制数据"）：
     *   - 总图不往 Neo4j 写任何新节点/边（不复制数据）
     *   - 只在"读"的时候把各子图 label 的节点 + 边查出来，
     *     在 Java 层按 entity_id 去重合并（同名实体可能出现在多个子图，
     *     type 取第一个遇到的），最后跑与单 label 相同的 k-core 剪枝。
     *
     * @param labels     子图 label 列表（如 [g01_people_literature, g02_places_routes, ...]）
     * @param limitPerLabel 每个 label 的节点采样上限
     * @param minDegree  剪枝阈值（度数 < minDegree 的节点删除）
     * @return {nodes, edges, prunedCount, originalCount}
     */
    public Map<String, Object> sampleGraphUnion(List<String> labels, int limitPerLabel, int minDegree) {
        Map<String, Object> result = new LinkedHashMap<>();
        // 合并去重后的节点（entity_id -> type）；用 LinkedHashMap 保序
        Map<String, String> merged = new LinkedHashMap<>();
        // 合并去重后的边（source|rel|target 做去重键）
        List<String[]> edgeList = new ArrayList<>();
        java.util.Set<String> edgeKeys = new java.util.HashSet<>();
        // 节点额外字段缓存（id -> src/fp/desc，前端点节点看原文用）
        Map<String, java.util.Map<String, String>> nodeExtra = new LinkedHashMap<>();
        try (Session s = driver.session()) {
            for (String label : labels) {
                if (label == null || label.isBlank()) continue;
                // 1) 该 label 的节点（带 src/fp/desc，已存在的不覆盖 type）
                var nRes = s.run(
                    "MATCH (n:`" + label + "`) WHERE n.entity_id IS NOT NULL " +
                    "RETURN n.entity_id AS id, coalesce(n.entity_type,'其他') AS type, " +
                    "       coalesce(n.source_id,'') AS src, coalesce(n.file_path,'') AS fp, " +
                    "       coalesce(n.description,'') AS desc LIMIT $limit",
                    java.util.Map.<String, Object>of("limit", limitPerLabel)
                );
                while (nRes.hasNext()) {
                    var rec = nRes.next();
                    String id = rec.get("id").asString();
                    merged.putIfAbsent(id, rec.get("type").asString());   // 去重：同名实体保留首个 type
                    if (!nodeExtra.containsKey(id)) {
                        java.util.Map<String, String> e = new LinkedHashMap<>();
                        e.put("src", rec.get("src").asString());
                        e.put("fp",  rec.get("fp").asString());
                        e.put("desc", rec.get("desc").asString());
                        nodeExtra.put(id, e);
                    }
                }
                // 2) 该 label 内部的边（两端都在已采样节点里）
                //    连带关系描述/关键词一起查出来（用户要求"显示关系描述而不是 DIRECTED"）
                var eRes = s.run(
                    "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                    "WHERE a.entity_id IS NOT NULL AND b.entity_id IS NOT NULL " +
                    "RETURN a.entity_id AS source, type(r) AS rel, " +
                    "       coalesce(r.description,'') AS relDesc, coalesce(r.keywords,'') AS relKw, " +
                    "       b.entity_id AS target, " +
                    "       coalesce(a.source_id,'') AS srcSrcId, coalesce(a.file_path,'') AS srcFp, " +
                    "       coalesce(b.source_id,'') AS tgtSrcId, coalesce(b.file_path,'') AS tgtFp " +
                    "LIMIT $limit",
                    java.util.Map.<String, Object>of("limit", limitPerLabel * 6)
                );
                while (eRes.hasNext()) {
                    var rec = eRes.next();
                    String src = rec.get("source").asString();
                    String tgt = rec.get("target").asString();
                    String rel = rec.get("rel").asString();
                    String relDesc = rec.get("relDesc").asString();
                    String relKw = rec.get("relKw").asString();
                    if (!merged.containsKey(src) || !merged.containsKey(tgt)) continue;
                    String key = src + "|" + rel + "|" + tgt;
                    if (edgeKeys.add(key)) {                          // 去重：同一 (src,rel,tgt) 只留一条
                        edgeList.add(new String[]{src, rel, relDesc, relKw, tgt,
                                rec.get("srcSrcId").asString(), rec.get("srcFp").asString(),
                                rec.get("tgtSrcId").asString(), rec.get("tgtFp").asString()});
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] sampleGraphUnion 出错：{}", ex.getMessage());
        }
        int originalCount = merged.size();
        // 3) 与单 label 相同的 k-core 剪枝（迭代删度 < minDegree 的节点）
        pruneByDegree(merged, edgeList, minDegree);
        // 4) 组装返回
        List<Map> nodes = new ArrayList<>();
        for (Map.Entry<String, String> en : merged.entrySet()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("id", en.getKey());
            n.put("type", en.getValue());
            // 节点额外字段（src/fp/desc）—前端点节点拉原文用
            java.util.Map<String, String> extra = nodeExtra.get(en.getKey());
            if (extra != null) {
                n.put("src",   extra.getOrDefault("src", ""));
                n.put("fp",    extra.getOrDefault("fp", ""));
                n.put("descr", extra.getOrDefault("desc", ""));
            } else {
                n.put("src", ""); n.put("fp", ""); n.put("descr", "");
            }
            nodes.add(n);
        }
        List<Map> edges = new ArrayList<>();
        for (String[] e : edgeList) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("source", e[0]);
            m.put("rel", e[1]);
            m.put("relDesc", e[2]);   // 自然语言关系描述（替代 DIRECTED 显示）
            m.put("relKw", e[3]);     // 关键词（如"喜爱""赐予"）
            m.put("target", e[4]);
            // 两端节点的 source_id / file_path（前端"点连线→显示原文"用）
            m.put("srcSrcId", e.length > 5 ? e[5] : "");
            m.put("srcFp",    e.length > 6 ? e[6] : "");
            m.put("tgtSrcId", e.length > 7 ? e[7] : "");
            m.put("tgtFp",    e.length > 8 ? e[8] : "");
            edges.add(m);
        }
        result.put("nodes", nodes);
        result.put("edges", edges);
        result.put("originalCount", originalCount);
        result.put("prunedCount", originalCount - merged.size());
        return result;
    }

    /**
     * entitiesByDocId —— 按文档 id（doc-xxx）过滤某 label 下的实体。
     *
     * 克隆图节点带 source_id（"<SEP>" 分隔的 chunk id 列表，形如 doc-xxx-chunk-000），
     * 用 CONTAINS 匹配 'doc-{id}' 即可抽出"来自这份文档"的全部实体。
     *
     * @param label  子图 label（哪个子图范围里找）
     * @param docId  LightRAG 文档 id（不带 doc- 前缀也可以，函数自动补）
     * @param limit  上限
     * @return [{name, type, description, filePath}]
     */
    public List<Map> entitiesByDocId(String label, String docId, int limit) {
        List<Map> out = new ArrayList<>();
        if (label == null || docId == null || docId.isBlank()) return out;
        // docId 兼容两种传法：'doc-xxx' 或裸 'xxx'
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (n:`" + label + "`) WHERE n.source_id CONTAINS $needle " +
                "RETURN DISTINCT n.entity_id AS name, coalesce(n.entity_type,'其他') AS type, " +
                "coalesce(n.description,'') AS description, coalesce(n.file_path,'') AS filePath " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("needle", needle, "limit", limit)
            );
            while (res.hasNext()) {
                var rec = res.next();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", rec.get("name").asString());
                m.put("type", rec.get("type").asString());
                m.put("description", rec.get("description").asString());
                m.put("filePath", rec.get("filePath").asString());
                out.add(m);
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] entitiesByDocId 出错：{}", ex.getMessage());
        }
        return out;
    }

    /**
     * docEntityRelCountsByLabel —— 一次查询返回该 label 下"每篇文档的去重实体数 / 关系数"。
     *
     * 算法（用户最新要求"实体/关系是0 排查，感觉不准确"）：
     *   实体侧：用正则 `(^|<SEP>)doc-{md5}-chunk-.*` 在节点的 source_id 里精确切出"该文档的 chunk 段"，
     *     然后按 (entity_id, 该段) 去重计数。这样不会把"别的文档的 chunk 混入"的实体加进来。
     *   关系侧：两端实体的 source_id 都满足上述正则 → 这条边属于该文档。
     *
     * @param label 子图 label
     * @return key = "doc-{md5}"，value = long[]{entityCount, relationCount}
     */
    public Map<String, long[]> docEntityRelCountsByLabel(String label) {
        Map<String, long[]> out = new LinkedHashMap<>();
        if (label == null || label.isBlank()) return out;
        try (Session s = driver.session()) {
            // 1) 实体：扫描所有节点，提取每个节点 source_id 中"属于某 doc"的 chunk 段，
            //    再按 (doc, entity_id) 去重计数。
            //    用正则精确切分，避免跨文档污染。
            var eRes = s.run(
                "MATCH (n:`" + label + "`) WHERE n.source_id IS NOT NULL " +
                "WITH n, split(n.source_id,'<SEP>') AS srcs " +
                "UNWIND srcs AS src " +
                "WITH n, src WHERE src =~ 'doc-[A-Fa-f0-9]{32}-chunk-.*' " +
                "WITH n.entity_id AS ent, split(src,'-chunk-')[0] AS doc " +
                "WITH doc, collect(DISTINCT ent) AS ents " +
                "RETURN doc, size(ents) AS c"
            );
            while (eRes.hasNext()) {
                var rec = eRes.next();
                out.put(rec.get("doc").asString(), new long[]{rec.get("c").asLong(), 0});
            }
            // 2) 关系：a 和 b 的 source_id 中都各自有"doc-{md5}-chunk-"段 → 这条边属于该文档。
            //    先按 a/b 各自分解 source_id，再用 doc 做 JOIN。
            var rRes = s.run(
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                "WHERE a.source_id IS NOT NULL AND b.source_id IS NOT NULL " +
                "WITH a, b, split(a.source_id,'<SEP>') AS asrcs, split(b.source_id,'<SEP>') AS bsrcs " +
                "UNWIND asrcs AS asrc UNWIND bsrcs AS bsrc " +
                "WITH DISTINCT a.entity_id AS sa, b.entity_id AS sb, " +
                "     split(asrc,'-chunk-')[0] AS adoc, split(bsrc,'-chunk-')[0] AS bdoc " +
                "WHERE adoc = bdoc AND adoc =~ 'doc-[A-Fa-f0-9]{32}' " +
                "WITH adoc AS doc, count(*) AS c " +
                "RETURN doc, c"
            );
            while (rRes.hasNext()) {
                var rec = rRes.next();
                String doc = rec.get("doc").asString();
                long[] cur = out.get(doc);
                if (cur == null) { cur = new long[]{0, 0}; out.put(doc, cur); }
                cur[1] = rec.get("c").asLong();
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] docEntityRelCountsByLabel 出错：{}", ex.getMessage());
        }
        return out;
    }

    /**
     * relationsByDocId —— 按文档 id 过滤某 label 下的关系（两端实体都来自该文档）。
     *
     * @param label  子图 label
     * @param docId  LightRAG 文档 id（自动补 doc- 前缀）
     * @param limit  上限
     * @return [{source, rel, target}]
     */
    public List<Map> relationsByDocId(String label, String docId, int limit) {
        List<Map> out = new ArrayList<>();
        if (label == null || docId == null || docId.isBlank()) return out;
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                "WHERE a.source_id CONTAINS $needle AND b.source_id CONTAINS $needle " +
                // r.description：LightRAG 抽取的关系"自然语言描述"（如"杨贵妃喜爱食用"），替代 DIRECTED 占位
                // r.keywords：    LightRAG 抽取的关系关键词（"喜爱""赐予""产自"），作为关系名退化
                "RETURN DISTINCT a.entity_id AS source, " +
                "       type(r) AS rel, b.entity_id AS target, " +
                "       coalesce(r.description,'') AS relDesc, " +
                "       coalesce(r.keywords,'')    AS relKw " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("needle", needle, "limit", limit)
            );
            while (res.hasNext()) {
                var rec = res.next();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("source", rec.get("source").asString());
                m.put("rel", rec.get("rel").asString());
                m.put("target", rec.get("target").asString());
                m.put("relDesc", rec.get("relDesc").asString());
                m.put("relKeywords", rec.get("relKw").asString());
                out.add(m);
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] relationsByDocId 出错：{}", ex.getMessage());
        }
        return out;
    }

    /**
     * filePathOfDocId —— 查某篇文档在克隆图里记录的原文文件名（file_path 属性）。
     *
     * 用途（用户要求"文档格式应该是 Markdown，放进对象存储并建立好管理映射"）：
     *   - topic_file.filename 是 LightRAG 同步时从 content_summary 首行提取的"标题"，
     *     没有 .md 后缀 → 前端格式列显示成 BIN。
     *   - 而克隆图节点的 file_path 属性保留了真实原文件名（如 "01a-妃子笑-xxx.md"）。
     *   - 本方法按 doc-xxx 的 source_id CONTAINS 查出 file_path，供导入原文时改名 + 建映射。
     *
     * @param label 子图 label（可空：空则全图查）
     * @param docId 文档 id（自动补 doc- 前缀）
     * @return 文件名（如 "01a-妃子笑-xxx.md"）；查不到返空串
     */
    public String filePathOfDocId(String label, String docId) {
        if (docId == null || docId.isBlank()) return "";
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        try (Session s = driver.session()) {
            String q = (label == null || label.isBlank())
                ? "MATCH (n) WHERE n.source_id CONTAINS $needle " +
                  "  AND n.file_path IS NOT NULL AND n.file_path <> '' " +
                  "RETURN n.file_path AS fp LIMIT 1"
                : "MATCH (n:`" + label + "`) WHERE n.source_id CONTAINS $needle " +
                  "  AND n.file_path IS NOT NULL AND n.file_path <> '' " +
                  "RETURN n.file_path AS fp LIMIT 1";
            var res = s.run(q, java.util.Map.<String, Object>of("needle", needle));
            if (res.hasNext()) {
                String fp = res.next().get("fp").asString();
                // file_path 可能是 <SEP> 分隔的多值（多来源），取第一段
                int sep = fp.indexOf("<SEP>");
                if (sep > 0) fp = fp.substring(0, sep);
                // 可能带路径前缀（如 "../原始资料/xxx.md"），只取文件名
                int slash = Math.max(fp.lastIndexOf('/'), fp.lastIndexOf('\\'));
                if (slash >= 0) fp = fp.substring(slash + 1);
                return fp.trim();
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] filePathOfDocId 出错：{}", ex.getMessage());
        }
        return "";
    }

    /**
     * chunkTextsByDocId —— 把"chunk id 列表"替换为"块原文文本"列表。
     *
     * 数据链路（用户要求"看的块，只是块名称而不是块具体文本，请修正"）：
     *   1) 克隆图节点的 source_id 是 chunk id 列表（doc-xxx-chunk-NNN）
     *   2) chunk 文本本体在 LightRAG 的 PostgreSQL KV 存储，key = chunk id，value = JSON {content, ...}
     *   3) Neo4j 这边只能确认"哪些 chunk id 属于本文档"；文本需另起一个直连 PG 的查询
     *
     * 设计：
     *   - 本方法只负责从 Neo4j 抽出"哪些 chunk id 属于本文档"，并按 chunk idx 排序
     *   - 实际"id → text"在 PostgresKvClient（或别处）里实现；这里只返回 chunk id + chunk idx
     *
     * @param label 子图 label
     * @param docId 文档 id（自动补 doc- 前缀）
     * @return [{chunkId, chunkIdx}]
     */
    public List<Map> chunkIdsWithIdxByDocId(String label, String docId) {
        List<Map> out = new ArrayList<>();
        if (label == null || docId == null || docId.isBlank()) return out;
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        java.util.TreeSet<Integer> idxs = new java.util.TreeSet<>();
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (n:`" + label + "`) WHERE n.source_id CONTAINS $needle " +
                "RETURN DISTINCT n.source_id AS src LIMIT 500",
                java.util.Map.<String, Object>of("needle", needle)
            );
            while (res.hasNext()) {
                var rec = res.next();
                if (!rec.get("src").isNull()) {
                    for (String part : rec.get("src").asString().split("<SEP>")) {
                        String p2 = part.trim();
                        String prefix = needle + "-chunk-";
                        if (p2.startsWith(prefix)) {
                            try {
                                int idx = Integer.parseInt(p2.substring(prefix.length()));
                                idxs.add(idx);
                            } catch (NumberFormatException ignore) {}
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] chunkIdsWithIdxByDocId 出错：{}", ex.getMessage());
        }
        for (Integer i : idxs) {
            Map<String, Object> m = new LinkedHashMap<>();
            String cid = needle + "-chunk-" + String.format("%03d", i);
            m.put("chunkId", cid);
            m.put("chunkIdx", i);
            out.add(m);
        }
        return out;
    }

    /**
     * subTopicOfDocId —— 在 Neo4j 克隆图里找"这份文档属于哪个子图 label"。
     *
     * 用法（用户要求"壳应该维护所属主题和子主题，而不是都是全部"）：
     *   sync-lightrag 把 LightRAG 文档回填到 topic_file 时，本方法查询 Neo4j 找唯一的
     *   sub-graph label（V2 数据每个文档只在某个具体 label 下被抽取），反查 sub_topic.id 填到
     *   topic_file.sub_topic_id。这样文档管理页能按子主题过滤；详情页也能精确引用一个子图。
     *
     * @param docId LightRAG 文档 id（自动补 doc- 前缀）
     * @return 唯一的子图 label；多个时返回首个；找不到则 0。
     */
    public String subTopicLabelOfDocId(String docId) {
        if (docId == null || docId.isBlank()) return "";
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (n) WHERE n.source_id CONTAINS $needle " +
                "RETURN DISTINCT labels(n) AS l LIMIT 5",
                java.util.Map.<String, Object>of("needle", needle)
            );
            while (res.hasNext()) {
                var labels = res.next().get("l");
                if (labels != null && labels.size() > 0) {
                    // 跳过 g00_master_all（这是克隆库的总图，不是某个子图）
                    for (Object l : labels.asList()) {
                        String ll = String.valueOf(l);
                        if (!"g00_master_all".equals(ll)) return ll;
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] subTopicLabelOfDocId 出错：{}", ex.getMessage());
        }
        return "";
    }

    /* ============================================================
     * insights 页用：按 label 列 实体 / 关系 / 块（不按 docId 过滤）
     * 用户要求："这个主题的实体列表、关系列表、文档列表、chunk 列表"。
     * ============================================================ */

    /**
     * entitiesByLabel —— 列某 label 下的实体（name/type/description）。
     *
     * @param label 子图 label（g01_people_literature / g00_master_all 等）
     * @param limit 上限
     * @return [{name, type, description}]
     */
    public List<Map> entitiesByLabel(String label, int limit) {
        List<Map> out = new ArrayList<>();
        if (label == null || label.isBlank()) return out;
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (n:`" + label + "`) " +
                "RETURN DISTINCT n.entity_id AS name, coalesce(n.entity_type,'其他') AS type, " +
                "       coalesce(n.description,'') AS description " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("limit", limit)
            );
            while (res.hasNext()) {
                var rec = res.next();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", rec.get("name").asString());
                m.put("type", rec.get("type").asString());
                m.put("description", rec.get("description").asString());
                out.add(m);
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] entitiesByLabel 出错：{}", ex.getMessage());
        }
        return out;
    }

    /**
     * relationsByLabel —— 列某 label 下的关系（带 relDesc/relKeywords，供"关系名"展示）。
     *
     * @param label 子图 label
     * @param limit 上限
     * @return [{source, rel, target, relDesc, relKeywords}]
     */
    public List<Map> relationsByLabel(String label, int limit) {
        List<Map> out = new ArrayList<>();
        if (label == null || label.isBlank()) return out;
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (a:`" + label + "`)-[r]->(b:`" + label + "`) " +
                "RETURN DISTINCT a.entity_id AS source, type(r) AS rel, b.entity_id AS target, " +
                "       coalesce(r.description,'') AS relDesc, coalesce(r.keywords,'') AS relKw " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("limit", limit)
            );
            while (res.hasNext()) {
                var rec = res.next();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("source", rec.get("source").asString());
                m.put("rel", rec.get("rel").asString());
                m.put("target", rec.get("target").asString());
                m.put("relDesc", rec.get("relDesc").asString());
                m.put("relKeywords", rec.get("relKw").asString());
                out.add(m);
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] relationsByLabel 出错：{}", ex.getMessage());
        }
        return out;
    }

    /**
     * chunkIdsByLabel —— 列某 label 下出现过的 chunk id（去重 + 排序）。
     *
     * 克隆图节点 source_id 是 "<SEP>" 分隔的 chunk id 列表；本方法抽全量去重，
     * 供 insights 页"块列表"面板（不做全文本，文本在文档详情页看）。
     *
     * @param label 子图 label
     * @param limit 扫描节点上限（返回的是扫描范围内去重后的 chunk 数）
     * @return ["doc-xxx-chunk-000", ...]
     */
    public List<String> chunkIdsByLabel(String label, int limit) {
        List<String> out = new ArrayList<>();
        if (label == null || label.isBlank()) return out;
        java.util.TreeSet<String> seen = new java.util.TreeSet<>();
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (n:`" + label + "`) WHERE n.source_id IS NOT NULL " +
                "RETURN DISTINCT n.source_id AS src LIMIT $limit",
                java.util.Map.<String, Object>of("limit", limit)
            );
            while (res.hasNext()) {
                for (String part : res.next().get("src").asString().split("<SEP>")) {
                    String p = part.trim();
                    if (p.startsWith("doc-") && p.contains("-chunk-")) seen.add(p);
                }
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] chunkIdsByLabel 出错：{}", ex.getMessage());
        }
        out.addAll(seen);
        return out;
    }

    /**
     * sampleNodesOfType —— 按实体类型取样（insights 页"按类型分布"用，可选）。
     *
     * @param label 子图 label
     * @param type  实体类型（entity_type）
     * @param limit 上限
     */
    public List<Map> nodesOfType(String label, String type, int limit) {
        List<Map> out = new ArrayList<>();
        if (label == null || type == null) return out;
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (n:`" + label + "`) WHERE n.entity_type = $type " +
                "RETURN DISTINCT n.entity_id AS name, coalesce(n.description,'') AS description " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("type", type, "limit", limit)
            );
            while (res.hasNext()) {
                var rec = res.next();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", rec.get("name").asString());
                m.put("description", rec.get("description").asString());
                out.add(m);
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] nodesOfType 出错：{}", ex.getMessage());
        }
        return out;
    }

    /* ============================================================
     * 块详情页用：按 chunk id（doc-xxx-chunk-NNN）查 实体 / 关系
     * 用户要求："允许点击块，进入块详情，知道属于哪个文档，有哪些实体和关系"。
     * 块粒度比文档细：一个 chunk 的 source_id 出现在哪些节点上，
     * 那些节点就是"这个块贡献的实体"；两端都含该块的边就是"这个块贡献的关系"。
     * 注意：这里不按 label 过滤（块可能横跨主图/子图），全图查 + Java 层去重。
     * ============================================================ */

    /**
     * entitiesByChunk —— 全图查"引用了该块"的实体（去重）。
     *
     * @param chunkId 形如 doc-xxx-chunk-001
     * @param limit   上限
     * @return [{name, type, description}]
     */
    public List<Map> entitiesByChunk(String chunkId, int limit) {
        List<Map> out = new ArrayList<>();
        if (chunkId == null || chunkId.isBlank()) return out;
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (n) WHERE n.source_id CONTAINS $needle " +
                "RETURN DISTINCT n.entity_id AS name, coalesce(n.entity_type,'其他') AS type, " +
                "       coalesce(n.description,'') AS description " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("needle", chunkId, "limit", limit)
            );
            while (res.hasNext()) {
                var rec = res.next();
                String nm = rec.get("name").asString();
                // 同名实体可能同时挂在主图/子图多个 label 上 → 按 name 去重
                if (!seen.add(nm)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", nm);
                m.put("type", rec.get("type").asString());
                m.put("description", rec.get("description").asString());
                out.add(m);
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] entitiesByChunk 出错：{}", ex.getMessage());
        }
        return out;
    }

    /**
     * relationsByChunk —— 全图查"两端都引用了该块"的关系（去重）。
     *
     * @param chunkId 形如 doc-xxx-chunk-001
     * @param limit   上限
     * @return [{source, rel, target, relDesc, relKeywords}]
     */
    public List<Map> relationsByChunk(String chunkId, int limit) {
        List<Map> out = new ArrayList<>();
        if (chunkId == null || chunkId.isBlank()) return out;
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (a)-[r]->(b) WHERE a.source_id CONTAINS $needle AND b.source_id CONTAINS $needle " +
                "RETURN DISTINCT a.entity_id AS source, type(r) AS rel, b.entity_id AS target, " +
                "       coalesce(r.description,'') AS relDesc, coalesce(r.keywords,'') AS relKw " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("needle", chunkId, "limit", limit)
            );
            while (res.hasNext()) {
                var rec = res.next();
                String k = rec.get("source").asString() + "|" + rec.get("target").asString();
                if (!seen.add(k)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("source", rec.get("source").asString());
                m.put("rel", rec.get("rel").asString());
                m.put("target", rec.get("target").asString());
                m.put("relDesc", rec.get("relDesc").asString());
                m.put("relKeywords", rec.get("relKw").asString());
                out.add(m);
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] relationsByChunk 出错：{}", ex.getMessage());
        }
        return out;
    }

    /**
     * chunkIdsByDocId —— 提取"来自某文档"的全部 chunk id 列表（文档详情页"块"面板用）。
     *
     * 克隆图节点 source_id 是 "<SEP>" 分隔的 chunk id（doc-xxx-chunk-000 形态）。
     * 查出该 label 下所有含此 doc 的节点的 source_id，
     * 在 Java 层拆 <SEP>、过滤 doc 前缀、去重排序，得到该文档的 chunk id 全集。
     *
     * @param label 子图 label
     * @param docId 文档 id（自动补 doc- 前缀）
     * @return ["doc-xxx-chunk-000", "doc-xxx-chunk-001", ...]
     */
    public List<String> chunkIdsByDocId(String label, String docId) {
        List<String> out = new ArrayList<>();
        if (label == null || docId == null || docId.isBlank()) return out;
        String needle = docId.startsWith("doc-") ? docId : "doc-" + docId;
        java.util.Set<String> seen = new java.util.TreeSet<>();   // TreeSet 自动排序去重
        try (Session s = driver.session()) {
            var res = s.run(
                "MATCH (n:`" + label + "`) WHERE n.source_id CONTAINS $needle " +
                "RETURN DISTINCT n.source_id AS src LIMIT 500",
                java.util.Map.<String, Object>of("needle", needle)
            );
            while (res.hasNext()) {
                // 每条 source_id 按 <SEP> 拆开，只留属于本文档的 chunk id
                for (String part : res.next().get("src").asString().split("<SEP>")) {
                    String p = part.trim();
                    if (p.startsWith(needle + "-chunk-")) seen.add(p);
                }
            }
        } catch (Exception ex) {
            log.warn("[Neo4jClient] chunkIdsByDocId 出错：{}", ex.getMessage());
        }
        out.addAll(seen);
        return out;
    }

    /**
     * pruneByDegree —— k-core 简化剪枝（迭代删度 < minDegree 的节点 + 相邻边）。
     *
     * 原地修改入参：
     *   @param nodeType  entity_id -> type（删除的节点从这里移除）
     *   @param edgeList  边数组（任一端被删则整条边删除）
     *   @param minDegree 阈值（度 < 此值的节点被删）
     */
    private static void pruneByDegree(Map<String, String> nodeType, List<String[]> edgeList, int minDegree) {
        int maxRounds = nodeType.size() + 1;   // 防死循环上限
        int rounds = 0;
        boolean removedAny = true;
        while (removedAny && rounds < maxRounds) {
            removedAny = false;
            rounds++;
            // 统计当前每个节点的度（入 + 出）
            // 约定：edgeList 每条 e 的 source = e[0]，target = e[e.length-1]（最后一项）
            //   （兼容 3 元组 [src,rel,tgt] 与 5 元组 [src,rel,relDesc,relKw,tgt]）
            Map<String, Integer> degree = new LinkedHashMap<>();
            for (String id : nodeType.keySet()) degree.put(id, 0);
            for (String[] e : edgeList) {
                degree.merge(e[0], 1, Integer::sum);
                degree.merge(e[e.length - 1], 1, Integer::sum);
            }
            // 找出这一轮要删的低度节点
            List<String> toRemove = new ArrayList<>();
            for (Map.Entry<String, Integer> en : degree.entrySet()) {
                if (en.getValue() < minDegree) toRemove.add(en.getKey());
            }
            if (!toRemove.isEmpty()) {
                removedAny = true;
                for (String id : toRemove) nodeType.remove(id);
                edgeList.removeIf(e -> toRemove.contains(e[0]) || toRemove.contains(e[e.length - 1]));
            }
        }
    }
}
