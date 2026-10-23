// 包声明：与 LightRagOccupancyService、GraphCacheService 等调用方同包，便于直接引用
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * RedisCacheClient —— EasyGraph 与 Redis（easygraph-redis）的胶水（用 Spring Data Redis / Lettuce）
 * ============================================================================
 *
 * 一句话：用 Spring Data Redis（底层 Lettuce 异步客户端）调 easygraph-redis；
 *           EasyGraph 用 Redis 存"业务缓存 / 计数"。
 *
 * 谁调它？
 *   - EasyGraph demo 当前没人直接调；保留给"将 LLM 答复做 Redis 缓存"等未来场景。
 *
 * 它依赖谁？
 *   - spring-boot-starter-data-redis（构造时建 RedisConnectionFactory）
 *
 * 关键概念（给初学者看）
 *
 * (1) Lettuce vs Jedis vs Redisson
 *     - Lettuce   = Netty-based 异步 / Spring Boot 默认 / 本类用
 *     - Jedis     = 老牌 / 同步 / 社区最熟
 *     - Redisson  = 分布式锁 + 集合型 API
 *
 * (2) RedisConnectionFactory
 *     Spring Data Redis 的"连接工厂"。拿到 factory 后可以：
 *       - getConnection().ping()   → 探活
 *       - template.opsForValue().set(k, v)   → String 读写
 *
 * (3) ping
 *     Redis PING 返 "PONG" → 表示连接通。
 *
 * (4) DEL / EXISTS
 *     标准 Redis 命令，不解释。
 *
 * ============================================================================
 */

// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Value —— Spring 注解，从 application.yml 注入字段
import org.springframework.beans.factory.annotation.Value;
// RedisConnectionFactory —— Spring Data Redis 的连接工厂接口
import org.springframework.data.redis.connection.RedisConnectionFactory;
// RedisStandaloneConfiguration —— 单点 Redis 配置（host + port + password）
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
// LettuceConnectionFactory —— Lettuce 客户端的连接工厂（非阻塞、线程安全）
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
// StringRedisTemplate —— 字符串键值对模板（比 RedisTemplate<String,String> 更轻）
import org.springframework.data.redis.core.StringRedisTemplate;
// Component —— 标记本类是 @Component
import org.springframework.stereotype.Component;

// PostConstruct —— 标记初始化方法（启动时建 Lettuce 工厂）
import jakarta.annotation.PostConstruct;
// PreDestroy —— 标记销毁方法（容器关闭时释放 Lettuce 连接）
import jakarta.annotation.PreDestroy;

// Duration —— Java 8 时间段（SETEX 时用）
import java.time.Duration;

/**
 * Redis 客户端（Spring Data Redis / Lettuce）。
 *
 * 一句话：与 easygraph-redis 容器（端口 6390）对话的胶水；
 *           EasyGraph 用它做两件事：
 *           1. 图渲染结果缓存（GraphCacheService 把 stats / sample / search 算完写这里）
 *           2. LightRAG 占用锁（LightRagOccupancyService 用 SETNX EX 占着期间锁写）
 *
 * 谁调它？
 *   - GraphCacheService —— 写图缓存 / 读图缓存 / 失效
 *   - LightRagOccupancyService —— isBusy / tryAcquire / release / currentBusy
 *
 * 设计要点：
 *   - 用 Lettuce 而非 Jedis（Spring Boot 默认；非阻塞；线程安全）
 *   - 手动构造 RedisStandaloneConfiguration（不走 spring.redis.* 自动装配）
 *     好处：端口/密码可走 lightrag.redis.* 单独配（EasyGraph 默认 6390）
 *
 */
// @Component：交给 Spring 容器管理生命周期，启动时执行 @PostConstruct、关闭时执行 @PreDestroy
@Component
// 业务侧统一通过本类访问 Redis：缓存图数据 + 抢占 LightRAG 占用锁，避免各服务各自建连接
public class RedisCacheClient {

    // SLF4J 日志门面，具体实现由 Spring Boot 绑定的 Logback 提供，输出带类名的结构化日志
    private static final Logger log = LoggerFactory.getLogger(RedisCacheClient.class);

    // ====== 配置 ======
    // @Value 从 application.yml 的 lightrag.redis.host 读取主机，缺省回落到本机 127.0.0.1
    @Value("${lightrag.redis.host:127.0.0.1}")
    // Redis 服务地址字段，@PostConstruct 时用于组装单点配置
    private String host;
    // 端口同样可配：默认 6390 是为了避开宿主机常见的 6379，防止连错实例
    @Value("${lightrag.redis.port:6390}")
    // Redis 端口字段，参与构造 RedisStandaloneConfiguration
    private int port;
    // 密码允许留空（冒号后无默认值即空串），开发环境通常不设密码
    @Value("${lightrag.redis.password:}")
    // Redis 认证密码字段，非空时才真正下发 AUTH 命令
    private String password;

    // LettuceConnectionFactory 持有 Lettuce 客户端 + Netty 连接池
    private LettuceConnectionFactory factory;
    // StringRedisTemplate：Spring Data Redis 的"RedisTemplate<String,String>"便利版
    private StringRedisTemplate template;

    /**
     * Spring 启动完调：建 LettuceConnectionFactory + StringRedisTemplate。
     *
     * 为什么手动建而不是用 spring-boot-starter-data-redis 自动装配？
     *   - 用自定义端口（6390 避开宿主机默认的 6379）+ 可选密码；
     *     自动装配要从 spring.redis.* 读，配置分散；手写更可控。
     */
    @PostConstruct
    // 容器注入依赖后执行一次：手动搭好连接工厂与操作模板，后续业务方法直接用
    public void init() {
        // 1) RedisStandaloneConfiguration = 单节点 Redis 配置
        // 把注入的主机和端口装进单点配置对象，Lettuce 依据它建立 TCP 连接
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
        // 有密码才 setPassword
        if (password != null && !password.isBlank()) {
            // 仅在配置了非空白密码时下发 AUTH，避免无密码实例因空 AUTH 报错
            cfg.setPassword(password);
        // 密码判断块结束
        }
        // 2) LettuceConnectionFactory 是 Spring Data Redis 的 Lettuce 实现
        this.factory = new LettuceConnectionFactory(cfg);
        // afterPropertiesSet 必须调一次（不然 lazy connect 时空指针）
        this.factory.afterPropertiesSet();

        // 3) StringRedisTemplate = key/value 都是 String 的便利模板
        this.template = new StringRedisTemplate();
        // 把上面的 Lettuce 连接工厂挂到模板上：之后模板发的每条 Redis 命令都从这条工厂借连接
        this.template.setConnectionFactory(factory);
        // 模板同样要 afterPropertiesSet 初始化一次，否则第一次用会报"connectionFactory 未设置"
        this.template.afterPropertiesSet();

        // 打印生效的 Redis 地址，启动日志里确认连的是不是预期的实例（EasyGraph 默认走 6390 端口）
        log.info("[RedisCacheClient] initialized host={}:{}", host, port);
    // 初始化方法结束
    }

    /** Spring 关闭时调：连接工厂 destroy。 */
    @PreDestroy
    // 容器关闭阶段回调：主动释放 Lettuce 的 Netty 线程与连接，避免进程退出时资源泄漏
    public void close() {
        // 单行 try/catch：destroy 失败也不影响关闭流程，异常直接吞掉只做最佳努力清理
        try { if (factory != null) factory.destroy(); } catch (Exception ignored) {}
    // 销毁方法结束
    }

    /** 暴露 connection factory（给其他 client / 业务代码复用）。 */
    public RedisConnectionFactory factory() { return factory; }

    /**
     * 探活：发 PING 命令，收 PONG。
     */
    public boolean ping() {
        // 探活不能把异常抛给 Actuator：失败统一降级为 false
        try {
            // getConnection() 借一条连接；ping() 发 PING 命令；Lettuce 连接不手动 close 也安全（线程安全共享）
            // 不等于 "PONG"（忽略大小写）视为不通 → 健康探针报 DOWN
            return "PONG".equalsIgnoreCase(factory.getConnection().ping());
        // 捕获连接超时、认证失败等一切异常，视为不健康
        } catch (Exception e) {
            // 任何异常（连接不上 / 超时）返 false
            return false;
        // catch 块结束
        }
    // ping 方法结束
    }

    /**
     * 写 key=value。ttlSec=0 表示永不过期。
     * @return 写入是否成功
     */
    public boolean set(String key, String value, int ttlSec) {
        // 缓存写入失败不应影响主流程：异常时只记 debug 日志并返回 false
        try {
            // 带 TTL 分支：调用方要求 key 自动过期（比如图缓存需要定时失效）
            if (ttlSec > 0) {
                // set(key, value, Duration.ofSeconds(ttl)) = SETEX
                // StringRedisTemplate 底层发送 SET key value PX/EX 组合命令，原子地写入并设置存活时间
                template.opsForValue().set(key, value,
                        // 秒级 TTL 转成 Duration，Spring Data Redis 会翻译成 Redis 的 EX 参数
                        java.time.Duration.ofSeconds(ttlSec));
            // 不带 TTL 分支：永久缓存，需要调用方显式 del 才消失
            } else {
                // set(key, value) = SET ...（永不过期）
                template.opsForValue().set(key, value);
            // TTL 分支判断结束
            }
            // 命令未抛异常即视为写入成功
            return true;
        // 网络抖动或 Redis 拒绝命令时走这里，避免缓存故障放大成业务 500
        } catch (Exception e) {
            // 只打 debug：缓存是可选依赖，刷屏 warn 会淹没真正的错误日志
            log.debug("[RedisCacheClient] set 失败: {}", e.getMessage());
            // 告知调用方本次缓存写入未生效
            return false;
        // catch 块结束
        }
    // set 方法结束
    }

    /** 取 value（null = 缓存未命中）。 */
    public String get(String key) {
        // 读缓存同样吞异常：读不到就当作未命中，让调用方回源计算
        try {
            // opsForValue().get(key) = GET
            return template.opsForValue().get(key);
        // Redis 不可用时也走未命中语义，保证接口可用
        } catch (Exception e) {
            // 返回 null 表示缓存未命中
            return null;
        // catch 块结束
        }
    // get 方法结束
    }

    /** 删 key。 */
    public boolean del(String key) {
        // 删除失败按 false 处理，调用方据此决定是否重试或忽略
        try {
            // delete(key) 返 Boolean（true=删了至少一个 key）
            return Boolean.TRUE.equals(template.delete(key));
        // 连接异常时同样返回 false，不向上抛
        } catch (Exception e) {
            // 视为未删除成功
            return false;
        // catch 块结束
        }
    // del 方法结束
    }
// 类体结束
}
