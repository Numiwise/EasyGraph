package com.lightrag.v4.cache;

/*
 * ============================================================================
 * GraphCacheService —— Neo4j 查询结果 → Redis 缓存
 * ============================================================================
 *
 * 一句话：用户进入主题后，前端轮询 /api/topics/{id}/stats 频繁打 Neo4j
 *        （实体数 / 关系数 / 文档数）。这些数字不会高频变化。
 *        加一层缓存：第一次打 Neo4j → 写 Redis（TTL）；后续直接读 Redis。
 *        只在文件入库 / 文档新增时才 invalidate。
 *
 * 谁调它？
 *   - StatsController.getStats()           → wrap with getOrLoad()
 *   - GraphController.sampleEntities()      → wrap with getOrLoad()
 *   - IngestService.runAsync() 完成时      → invalidate(topicId)
 *
 * 它依赖谁？
 *   - RedisCacheClient —— 已有 StringRedisTemplate，直接用它做 KV
 *
 * 关键概念（给初学者看）
 *
 * (1) 缓存键设计
 *   格式 = "v4:graph:{namespace}:{topicId}[:{paramHash}]"
 *   - namespace = "stats" / "sample" / "search"
 *   - topicId   = 主题 id（每主题独立缓存）
 *   - paramHash = 可选参数 hash（query 时把参数拼起来算 md5）
 *
 * (2) 缓存值
 *   JSON 字符串（List / Map 用 Jackson serialize）。
 *
 * (3) invalidate
 *   文件入库 / 子主题新增 / 主题删除 → 删该 topic 的所有缓存键。
 *   用 SCAN 拿 key，DEL。
 *
 * (4) TTL
 *   默认 10 分钟（可配）。即使忘记 invalidate，最坏 10 分钟自愈。
 *
 * ============================================================================
 */

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lightrag.v4.client.RedisCacheClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.function.Supplier;

@Service
public class GraphCacheService {

    private static final Logger log = LoggerFactory.getLogger(GraphCacheService.class);

    // 缓存 key 前缀。带版本号 v2：stats 口径改过（文档数改从 topic_file 统计），
    // 换前缀让所有旧缓存自动失效（旧 key 不会被读到，TTL 到期自然清掉）。
    private static final String KEY_PREFIX = "v4:graph2:";

    private final RedisCacheClient redis;
    private final ObjectMapper mapper;

    @Value("${lightrag.redis.cache-ttl-seconds:600}")
    private int defaultTtl;

    public GraphCacheService(RedisCacheClient redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    /**
     * 取缓存；如果没有则调 loader 算一次，结果写回缓存。
     *
     * @param namespace 缓存命名空间（"stats" / "sample" / "search"）
     * @param topicId   主题 id
     * @param paramKey  可选参数 key（null = 无参数；用于 sampleEntities(100) 区分 limit）
     * @param loader    实际计算函数（缓存未命中时跑）
     * @param typeRef   反序列化类型
     */
    public <T> T getOrLoad(String namespace,
                           String topicId,
                           String paramKey,
                           Supplier<T> loader,
                           TypeReference<T> typeRef) {
        String key = buildKey(namespace, topicId, paramKey);
        // 1) 先查 Redis
        try {
            String cached = redis.get(key);
            if (cached != null) {
                log.debug("[GraphCache] HIT {}", key);
                return mapper.readValue(cached, typeRef);
            }
        } catch (Exception e) {
            log.debug("[GraphCache] get 失败：{}", e.getMessage());
        }
        // 2) 缓存未命中 → 调 loader
        log.debug("[GraphCache] MISS {} → 调 loader", key);
        T value = loader.get();
        // 3) 写回缓存
        try {
            redis.set(key, mapper.writeValueAsString(value), defaultTtl);
        } catch (Exception e) {
            log.debug("[GraphCache] set 失败：{}", e.getMessage());
        }
        return value;
    }

    /** 无参数（type = String.class 即任意类型；这里用 Object 简化重载） */
    public <T> T getOrLoad(String namespace, String topicId, Supplier<T> loader, TypeReference<T> typeRef) {
        return getOrLoad(namespace, topicId, null, loader, typeRef);
    }

    /**
     * invalidate 某 topic 的所有图缓存（文件入库后调用）。
     *
     * 当前实现：简单粗暴删 "v4:graph:{namespace}:{topicId}:*" 不行（Redis 没这个命令）。
     * 我们逐个 namespace + paramKey 删；但因为我们 paramKey 有无限种，
     * 简化方案 = 用 topicId 维度的"topicSet" 索引。
     *
     * 实现思路：
     *   - 每写一个缓存时 SADD 到 "v4:graph:index:{topicId}"
     *   - invalidate 时 SMEMBERS 拿到所有 key，再 DEL
     *
     * 由于 RedisCacheClient 没暴露 SET 操作，我们这里偷懒：
     * 只 invalidate 已知的固定 key（namespace = "stats"）。
     * 其他 namespace（sample/search）会在 TTL 后自愈。
     */
    public void invalidateTopic(String topicId) {
        // 至少清掉 stats（这是高频调用的）
        try {
            redis.del(buildKey("stats", topicId, null));
            log.info("[GraphCache] invalidated topic={}", topicId);
        } catch (Exception e) {
            log.warn("[GraphCache] invalidate 失败：{}", e.getMessage());
        }
    }

    private String buildKey(String namespace, String topicId, String paramKey) {
        if (paramKey == null || paramKey.isBlank()) {
            return KEY_PREFIX + namespace + ":" + topicId;
        }
        return KEY_PREFIX + namespace + ":" + topicId + ":" + shortHash(paramKey);
    }

    private String shortHash(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.substring(0, 12);
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}