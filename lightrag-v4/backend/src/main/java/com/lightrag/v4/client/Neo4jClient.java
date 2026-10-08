package com.lightrag.v4.client;

/*
 * ============================================================================
 * Neo4jClient —— V4 与 Neo4j 5.x 的 Bolt 协议客户端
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

import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    /** bolt://user:pass@host:port，从 application.yml 的 lightrag.neo4j.uri 读 */
    @Value("${lightrag.neo4j.uri:bolt://127.0.0.1:7687}")
    private String uri;
    @Value("${lightrag.neo4j.user:neo4j}")
    private String user;
    @Value("${lightrag.neo4j.password:LightRAG2026v4neo4j}")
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
            var res = s.run(
                "MATCH (n:`" + label + "`) " +
                "RETURN n.entity_id AS name, " +
                "coalesce(n.entity_type,'其他') AS type " +
                "LIMIT $limit",
                java.util.Map.<String, Object>of("limit", limit)
            );
            // 同样用 while(hasNext) 拿
            while (res.hasNext()) {
                var rec = res.next();
                Map<String, Object> m = new LinkedHashMap<>();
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
