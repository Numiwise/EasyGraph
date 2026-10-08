package com.lightrag.v4.client;

import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.Map;

/**
 * Neo4j Bolt Driver 封装（直连 Neo4j 5.x）。
 *
 * v1：复用 v3-generalize 的 Neo4j display 实例（bolt 17688），
 *     这是"展示库"，已被 V3 清理过（前缀 g00_/g01_/...）。
 *
 * 后期：每个 topic 一个独立 label，跨 topic 用 Neo4j 切换 session 的 database 实现。
 */
@Component
public class Neo4jClient {

    @Value("${lightrag.neo4j.uri:bolt://127.0.0.1:7687}")
    private String uri;

    @Value("${lightrag.neo4j.user}")
    private String user;

    @Value("${lightrag.neo4j.password}")
    private String password;

    private Driver driver;

    @PostConstruct
    public void init() {
        this.driver = GraphDatabase.driver(uri, AuthTokens.basic(user, password));
    }

    @PreDestroy
    public void close() {
        if (driver != null) driver.close();
    }

    /** 暴露给 controller 用于调试。 */
    public Session driverSession() {
        return driver.session();
    }

    /** 跑一次 RETURN 1 验证连接。 */
    public boolean ping() {
        try (Session s = driver.session()) {
            Long n = s.run("RETURN 1 AS n").single().get("n").asLong();
            return n != null && n == 1;
        } catch (Exception e) {
            return false;
        }
    }

    /** 取指定 workspace label 下的节点数（每个 workspace 一组）。 */
    public long countByLabel(String label) {
        try (Session s = driver.session()) {
            return s.run("MATCH (n:`" + label + "`) RETURN count(n) AS c")
                    .single().get("c").asLong();
        } catch (Exception e) {
            return -1;
        }
    }

    /** 列出所有 workspace labels（前缀 g0X_...）+ 各自节点数。用 while(hasNext) 模式避免 .list(Function) 不返回的坑。*/
    public List<Map> listWorkspaceLabels() {
        List<Map> result = new java.util.ArrayList<>();
        try (Session s = driver.session()) {
            // 第一步：取所有 label
            List<String> labels = new java.util.ArrayList<>();
            var labRes = s.run(
                "CALL db.labels() YIELD label " +
                "WHERE label =~ 'g[0-9][0-9]_.+' " +
                "RETURN label ORDER BY label"
            );
            while (labRes.hasNext()) {
                labels.add(labRes.next().get("label").asString());
            }

            // 第二步：每个 label 单独 count（同样在同一个 session 内）
            for (String lab : labels) {
                long cnt = s.run("MATCH (n:`" + lab + "`) RETURN count(n) AS c")
                        .single().get("c").asLong();
                Map<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("label", lab);
                row.put("count", cnt);
                result.add(row);
            }
        } catch (Exception e) {
            e.printStackTrace();
            return List.of();
        }
        return result;
    }

    /** 取指定 workspace 前 N 个实体。session + while(hasNext) 模式（Neo4j 5.x 兼容）。*/
    public List<Map> sampleEntities(String label, int limit) {
        List<Map> result = new java.util.ArrayList<>();
        try (Session s = driver.session()) {
            // Cypher 不允许参数化 label，所以直接字符串拼接（label 是我们自己控制的工作区名，无注入风险）。
            // limit 用 Neo4j 5.x Map 参数化形式（直接传入）。
            var res = s.run(
                "MATCH (n:`" + label + "`) " +
                "RETURN n.entity_id AS name, " +
                "coalesce(n.entity_type,'其他') AS type " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("limit", limit)
            );
            while (res.hasNext()) {
                var rec = res.next();
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("name", rec.get("name").asString());
                m.put("type", rec.get("type").asString());
                result.add(m);
            }
        } catch (Exception e) {
            e.printStackTrace();
            return List.of();
        }
        return result;
    }
}