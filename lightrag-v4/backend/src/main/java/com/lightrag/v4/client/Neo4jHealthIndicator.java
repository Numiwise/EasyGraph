package com.lightrag.v4.client;

/*
 * ============================================================================
 * Neo4jHealthIndicator —— Neo4j 自定义健康探针（P8）
 * ============================================================================
 *
 * 一句话：Spring Boot Actuator 自动调这个 bean 的 health() 方法，结果聚合到
 *        /actuator/health 端点。Neo4j 不通 → status=DOWN → 容器 readiness=false。
 *
 * 谁调它？
 *   - Spring Boot Actuator（每 10s 一次，aggregator 用）
 *
 * 它依赖谁？
 *   - Neo4jClient.ping() —— 跑一个 RETURN 1 看 driver 能不能连
 *
 * 关键概念（给初学者看）
 *
 * (1) HealthIndicator 接口
 *     Spring Boot 提供 org.springframework.boot.actuate.health.HealthIndicator。
 *     实现 health() 方法返 Health 对象：
 *       Health.up().build()             = 健康
 *       Health.down().withDetail(...).build()  = 不健康 + 详情
 *     bean 名 = 类名前缀"HealthIndicator"去掉后的部分（首字母小写）。
 *     本类叫 Neo4jHealthIndicator → bean 名 neo4j → 对应 actuator key = "neo4j"。
 *
 * (2) readiness vs liveness
 *     - liveness  : 进程活着没（崩了就重启）—— 我们用 Spring 默认 livenessState
 *     - readiness : 能不能接流量（依赖就绪没）—— 我们读 readiness group（含 neo4j）
 *     详情见 application.yml 里 management.endpoint.health.group.readiness 配置。
 *
 * (3) ping 失败兜底
 *     ping() 已经 catch Throwable，不会抛异常；
 *     这里再 try/catch 一次防呆（理论上 ping 不会抛，但写防御性代码不吃亏）。
 *
 * ============================================================================
 */

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Neo4j 自定义健康探针。
 *
 * bean 名 = "neo4j"（去掉 HealthIndicator 后缀首字母小写）。
 * 对应 actuator 端点 /actuator/health 中 components.neo4j 节点。
 */
@Component("neo4j")   // bean 名 = "neo4j"
public class Neo4jHealthIndicator implements HealthIndicator {

    private final Neo4jClient neo4j;

    public Neo4jHealthIndicator(Neo4jClient neo4j) {
        this.neo4j = neo4j;
    }

    /**
     * 探活实现。
     *
     * @return Health.up() 表示 OK；Health.down() 表示挂
     */
    @Override
    public Health health() {
        try {
            // ping() 内部 try/catch Throwable，不会让这边异常
            if (neo4j.ping()) {
                // UP + 附 URI 详情（方便云端 debug）
                return Health.up()
                        .withDetail("uri", neo4j.uri())
                        .build();
            } else {
                // DOWN + reason
                return Health.down()
                        .withDetail("uri", neo4j.uri())
                        .withDetail("reason", "Bolt ping failed")
                        .build();
            }
        } catch (Exception e) {
            // 兜底：理论上 ping 不会抛，这里再 catch 一次
            return Health.down(e)
                    .withDetail("uri", neo4j.uri())
                    .build();
        }
    }
}