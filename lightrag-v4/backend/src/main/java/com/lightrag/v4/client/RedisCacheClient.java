package com.lightrag.v4.client;

/*
 * ============================================================================
 * RedisCacheClient —— V4 用 Redis 做缓存层
 * ============================================================================
 *
 * 业务用途（V4 暂做最简单的 cache）：
 *   - 缓存 LightRAG 容器查询结果（同一问题同样的 workspace 短时间内返同一答案）
 *   - KV / DocStatus 已经在 LightRAG 容器里走 v4-postgres 了；这里只是补充
 *
 * 关键概念：
 *   - Lettuce 是 Spring Boot 默认的 Redis 客户端（基于 Netty，非阻塞）
 *   - spring-boot-starter-data-redis 自动配 RedisConnectionFactory
 *   - StringRedisTemplate 提供 opsForValue() 操作字符串类型 K/V
 *
 * 失败模式：Redis 不通时，所有方法返 null / false，不抛异常。
 *
 * ============================================================================
 */

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;

/**
 * Redis 客户端（Lettuce + Spring Boot StringRedisTemplate）。
 *
 * 提供的接口：
 *   ping()                  → PING 检查
 *   put/get/del             → 简单 KV（带 TTL）
 *
 * V4 是个"骨架"—— Redis 连接完全是后续扩展用，现在只 ping 确认通畅。
 */
@Component
public class RedisCacheClient {

    private static final Logger log = LoggerFactory.getLogger(RedisCacheClient.class);

    @Value("${lightrag.redis.host:127.0.0.1}")
    private String host;
    @Value("${lightrag.redis.port:6390}")
    private int port;

    private LettuceConnectionFactory factory;
    private StringRedisTemplate template;

    @PostConstruct
    public void init() {
        try {
            // RedisStandaloneConfiguration = 单实例 Redis 配置（host + port）
            RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
            this.factory = new LettuceConnectionFactory(cfg);
            this.factory.afterPropertiesSet();
            this.template = new StringRedisTemplate(factory);
            log.info("[RedisCacheClient] initialized host={} port={}", host, port);
        } catch (Exception e) {
            log.warn("[RedisCacheClient] init 失败（不阻断 Spring Boot）: {}", e.getMessage());
            this.factory = null;
            this.template = null;
        }
    }

    @PreDestroy
    public void close() {
        try { if (factory != null) factory.destroy(); } catch (Exception ignored) {}
    }

    /** 探活。RESP "PONG" → true。 */
    public boolean ping() {
        if (template == null) return false;
        try {
            String pong = template.getConnectionFactory().getConnection().ping();
            return "PONG".equalsIgnoreCase(pong);
        } catch (Exception e) {
            return false;
        }
    }

    /** 写 K/V，ttl 单位秒。 */
    public boolean put(String key, String value, long ttlSeconds) {
        if (template == null) return false;
        try {
            template.opsForValue().set(key, value, Duration.ofSeconds(ttlSeconds));
            return true;
        } catch (Exception e) {
            log.debug("[RedisCacheClient] put 失败: {}", e.getMessage());
            return false;
        }
    }

    /** 读 K/V，缺失/失败返 null。 */
    public String get(String key) {
        if (template == null) return null;
        try {
            return template.opsForValue().get(key);
        } catch (Exception e) {
            return null;
        }
    }

    /** 删 K/V，返 true = 真删了一条。 */
    public boolean del(String key) {
        if (template == null) return false;
        try {
            return Boolean.TRUE.equals(template.delete(key));
        } catch (Exception e) {
            return false;
        }
    }
}
