// 声明本类所属的 Java 包：与同目录下的 Neo4jClient 等客户端类同包，可直接互相引用
package com.lightrag.easygraph.client;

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

// Health：Actuator 的健康状态载体，通过链式 up()/down()/withDetail() 组装 status 与详情
import org.springframework.boot.actuate.health.Health;
// HealthIndicator：健康探针接口，实现 health() 后 Spring Boot 会自动采集该 bean 的状态
import org.springframework.boot.actuate.health.HealthIndicator;
// Component：把本类注册成 Spring bean，让 Actuator 的健康聚合器能发现它
import org.springframework.stereotype.Component;

/**
 * Neo4j 自定义健康探针。
 *
 * bean 名 = "neo4j"（去掉 HealthIndicator 后缀首字母小写）。
 * 对应 actuator 端点 /actuator/health 中 components.neo4j 节点。
 */
// bean 名 = "neo4j"，决定 /actuator/health 里该组件的 key，避免与其他探针重名
@Component("neo4j")
// 实现 HealthIndicator：Actuator 会定时回调 health()，把返回值并入整体健康树
public class Neo4jHealthIndicator implements HealthIndicator {

    // 注入 Neo4j 客户端，仅用它的 ping() 和 uri() 做探活与详情展示
    private final Neo4jClient neo4j;

    // 构造器注入：Spring 启动时把容器里的 Neo4jClient 单例传进来，保证依赖不可变
    public Neo4jHealthIndicator(Neo4jClient neo4j) {
        // 保存引用，后续 health() 每次调用都复用同一个 driver 连接池
        this.neo4j = neo4j;
    // 构造器结束
    }

    /**
     * 探活实现。
     *
     * @return Health.up() 表示 OK；Health.down() 表示挂
     */
    // 覆写接口方法：Actuator 以固定周期调用它，返回 UP/DOWN 决定 readiness 是否放流量
    @Override
    // 返回 Health 对象：status(UP/DOWN) + details Map，Actuator 直接序列化给调用方
    public Health health() {
        // 包一层 try/catch 做防御：即使底层驱动抛运行时异常，也不能让健康端点整体 500
        try {
            // ping() 内部 try/catch Throwable，不会让这边异常
            if (neo4j.ping()) {
                // UP + 附 URI 详情（方便云端 debug）
                return Health.up()
                        // 链式追加 detail：把连接目标写进响应体，排障时无需翻配置
                        .withDetail("uri", neo4j.uri())
                        // 结束链式构建，产出不可变的 Health 实例
                        .build();
            // 探活失败分支：数据库不可用时返回 DOWN
            } else {
                // DOWN + reason
                return Health.down()
                        // 同样附带目标 URI，便于确认连的是哪个实例
                        .withDetail("uri", neo4j.uri())
                        // 给出失败原因文本，方便运维一眼看出是 Bolt ping 失败
                        .withDetail("reason", "Bolt ping failed")
                        // 收尾构建 DOWN 状态对象
                        .build();
            // if 块结束
            }
        // 兜底捕获：任何未预料异常都转成 DOWN，而不是把异常抛给 Actuator
        } catch (Exception e) {
            // 兜底：理论上 ping 不会抛，这里再 catch 一次
            return Health.down(e)
                    // 异常分支也保留 URI 上下文
                    .withDetail("uri", neo4j.uri())
                    // 完成构建，Health.down(e) 会把异常摘要写进 details
                    .build();
        // catch 块结束
        }
    // health 方法结束
    }
// 类体结束
}