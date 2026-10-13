package com.lightrag.v4.client;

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
@Component
public class RedisCacheClient {

    private static final Logger log = LoggerFactory.getLogger(RedisCacheClient.class);

    // ====== 配置 ======
    @Value("${lightrag.redis.host:127.0.0.1}")
    private String host;
    @Value("${lightrag.redis.port:6390}")
    private int port;
    @Value("${lightrag.redis.password:}")
    private String password;

    // LettuceConnectionFactory 持有 Lettuce 客户端 + Netty 连接池
    private LettuceConnectionFactory factory;
    // StringRedisTemplate：Spring Data Redis 的"RedisTemplate<String,String>"便利版
    private StringRedisTemplate template;

    /**
     * Spring 启动完调：建 LettuceConnectionFactory + StringRedisTemplate。
     *
     * 为什么手动建而不是用 spring-boot-starter-data-redis 自动装配？
     *   - V4 用自定义端口（6390 避开 V2 的 6379）+ 可选密码；
     *     自动装配要从 spring.redis.* 读，配置分散；手写更可控。
     */
    @PostConstruct
    public void init() {
        // 1) RedisStandaloneConfiguration = 单节点 Redis 配置
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
        // 有密码才 setPassword
        if (password != null && !password.isBlank()) {
            cfg.setPassword(password);
        }
        // 2) LettuceConnectionFactory 是 Spring Data Redis 的 Lettuce 实现
        this.factory = new LettuceConnectionFactory(cfg);
        // afterPropertiesSet 必须调一次（不然 lazy connect 时空指针）
        this.factory.afterPropertiesSet();

        // 3) StringRedisTemplate = key/value 都是 String 的便利模板
        this.template = new StringRedisTemplate();
        this.template.setConnectionFactory(factory);
        this.template.afterPropertiesSet();

        log.info("[RedisCacheClient] initialized host={}:{}", host, port);
    }

    /** Spring 关闭时调：连接工厂 destroy。 */
    @PreDestroy
    public void close() {
        try { if (factory != null) factory.destroy(); } catch (Exception ignored) {}
    }

    /** 暴露 connection factory（给其他 client / 业务代码复用）。 */
    public RedisConnectionFactory factory() { return factory; }

    /**
     * 探活：发 PING 命令，收 PONG。
     */
    public boolean ping() {
        try {
            // getConnection() 拿一个 Redis 连接（用完自动 close）
            // getConnection().ping() 返 "PONG"
            return "PONG".equalsIgnoreCase(factory.getConnection().ping());
        } catch (Exception e) {
            // 任何异常（连接不上 / 超时）返 false
            return false;
        }
    }

    /**
     * 写 key=value。ttlSec=0 表示永不过期。
     * @return 写入是否成功
     */
    public boolean set(String key, String value, int ttlSec) {
        try {
            if (ttlSec > 0) {
                // set(key, value, Duration.ofSeconds(ttl)) = SETEX
                template.opsForValue().set(key, value,
                        java.time.Duration.ofSeconds(ttlSec));
            } else {
                // set(key, value) = SET ...（永不过期）
                template.opsForValue().set(key, value);
            }
            return true;
        } catch (Exception e) {
            log.debug("[RedisCacheClient] set 失败: {}", e.getMessage());
            return false;
        }
    }

    /** 取 value（null = 缓存未命中）。 */
    public String get(String key) {
        try {
            // opsForValue().get(key) = GET
            return template.opsForValue().get(key);
        } catch (Exception e) {
            return null;
        }
    }

    /** 删 key。 */
    public boolean del(String key) {
        try {
            // delete(key) 返 Boolean（true=删了至少一个 key）
            return Boolean.TRUE.equals(template.delete(key));
        } catch (Exception e) {
            return false;
        }
    }
}
