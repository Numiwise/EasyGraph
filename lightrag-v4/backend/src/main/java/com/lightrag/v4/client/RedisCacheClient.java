package com.lightrag.v4.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/**
 * Redis 客户端（V4 缓存层）。
 *
 * - 用 Lettuce 连接 Spring Boot 默认 RedisTemplate
 * - 失败模式：连不上不阻断启动；ping 返 false，get/put 走空 + warn
 *
 * V4 用法：LightRag 查询结果缓存、Neo4j 查询缓存。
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

    public boolean ping() {
        if (template == null) return false;
        try {
            String pong = template.getConnectionFactory().getConnection().ping();
            return "PONG".equalsIgnoreCase(pong);
        } catch (Exception e) {
            return false;
        }
    }

    /** 简单 KV：写。失败返 false。 */
    public boolean put(String key, String value, long ttlSeconds) {
        if (template == null) return false;
        try {
            template.opsForValue().set(key, value, java.time.Duration.ofSeconds(ttlSeconds));
            return true;
        } catch (Exception e) {
            log.debug("[RedisCacheClient] put 失败: {}", e.getMessage());
            return false;
        }
    }

    /** 简单 KV：读。失败返 null。 */
    public String get(String key) {
        if (template == null) return null;
        try {
            return template.opsForValue().get(key);
        } catch (Exception e) {
            return null;
        }
    }

    /** 简单 KV：删。 */
    public boolean del(String key) {
        if (template == null) return false;
        try {
            return Boolean.TRUE.equals(template.delete(key));
        } catch (Exception e) {
            return false;
        }
    }
}
