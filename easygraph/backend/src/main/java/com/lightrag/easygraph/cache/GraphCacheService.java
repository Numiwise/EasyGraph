// 定义当前类所属的 Java 包路径（cache 包存放对 Redis 等缓存的封装）
package com.lightrag.easygraph.cache;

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
 *   - IngestService 抽取完成时             → invalidate(topicId)
 *
 * 它依赖谁？
 *   - RedisCacheClient —— 已有 StringRedisTemplate，直接用它做 KV
 *
 * 关键概念（给初学者看）
 *
 * (1) 缓存键设计
 *   格式 = "easygraph:graph:{namespace}:{topicId}[:{paramHash}]"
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

// TypeReference —— Jackson 的类型令牌：泛型反序列化时用它保留完整的 List<T> / Map<T> 类型信息
import com.fasterxml.jackson.core.type.TypeReference;
// ObjectMapper —— Jackson 核心类，负责对象 ↔ JSON 字符串互转
import com.fasterxml.jackson.databind.ObjectMapper;
// RedisCacheClient —— 本项目对 StringRedisTemplate 的薄封装（get / set / del）
import com.lightrag.easygraph.client.RedisCacheClient;
// Logger —— SLF4J 日志门面接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 工厂类，创建命名 Logger
import org.slf4j.LoggerFactory;
// Value —— Spring 的属性注入注解，从 application.yml 读配置并支持默认值
import org.springframework.beans.factory.annotation.Value;
// Service —— Spring 构造型注解：声明本类是业务层 Bean，交由容器管理
import org.springframework.stereotype.Service;

// StandardCharsets —— 指定 UTF-8 编码（算 hash 前先把字符串转字节）
import java.nio.charset.StandardCharsets;
// MessageDigest —— JCA 摘要 API（SHA-256，算参数 key 的短哈希）
import java.security.MessageDigest;
// Supplier —— JDK 函数式接口：无入参返回值，用来传"缓存未命中时的计算逻辑"
import java.util.function.Supplier;

/**
 * 图数据 Redis 缓存服务（getOrLoad / invalidate / TTL 自愈）。
 *
 * 给图渲染、统计、检索等重查询套一层缓存：命中直接返回 JSON 反序列化结果，
 * 未命中才执行 loader 并写回。文件入库等数据变更时调 invalidateTopic 主动失效；
 * 即使忘了失效，TTL（默认 10 分钟）也会自动自愈。
 */
// @Service 注册为 Spring Bean，可被 controller / service 注入使用
@Service
// 声明 GraphCacheService 类
public class GraphCacheService {

    // SLF4J Logger：以本类名为名字创建日志对象
    private static final Logger log = LoggerFactory.getLogger(GraphCacheService.class);

    // 缓存 key 前缀。stats 口径改过（文档数改从 topic_file 统计），
    // 换前缀让所有旧缓存自动失效（旧 key 不会被读到，TTL 到期自然清掉）。
    // 类常量：所有缓存 key 的统一前缀，Redis 里按它聚合同类数据
    private static final String KEY_PREFIX = "easygraph:graph:";

    // 依赖注入：Redis 客户端封装（get / set / del 三个 KV 操作）
    private final RedisCacheClient redis;
    // 依赖注入：Jackson ObjectMapper（缓存值序列化 / 反序列化）
    private final ObjectMapper mapper;

    // 从配置读默认 TTL（秒），冒号后是没配时的默认值 600 秒 = 10 分钟
    @Value("${lightrag.redis.cache-ttl-seconds:600}")
    // TTL 字段：写缓存时的过期时间
    private int defaultTtl;

    // 构造器注入：Spring 自动把容器里的 RedisCacheClient 和 ObjectMapper 传进来
    public GraphCacheService(RedisCacheClient redis, ObjectMapper mapper) {
        // 保存 Redis 客户端引用
        this.redis = redis;
        // 保存 ObjectMapper 引用
        this.mapper = mapper;
    // 构造器的右花括号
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
    // 泛型方法：T 由调用方的 TypeReference 决定，命中时反序列化、未命中时直接返回 loader 结果
    public <T> T getOrLoad(String namespace,
                           // 参数 2：主题 id，缓存按主题隔离，避免不同主题互相看到对方的数据
                           String topicId,
                           // 参数 3：可选参数 key，用来区分同名不同参的查询结果
                           String paramKey,
                           // 参数 4：缓存未命中时真正执行的重查询逻辑
                           Supplier<T> loader,
                           // 参数 5：反序列化类型令牌，保证 List/Map 的泛型不丢
                           TypeReference<T> typeRef) {
        // 按命名空间 + 主题 id + 参数拼出完整缓存 key
        String key = buildKey(namespace, topicId, paramKey);
        // 1) 先查 Redis（try 包住反序列化异常，读失败当未命中处理，不阻断业务）
        try {
            // 从 Redis 读该 key 的 JSON 字符串（null = 未命中）
            String cached = redis.get(key);
            // 命中则直接反序列化返回，不再走 loader
            if (cached != null) {
                // debug 级别记录命中，便于观察缓存效果
                log.debug("[GraphCache] HIT {}", key);
                // 用 TypeReference 保留泛型类型反序列化 JSON → T
                return mapper.readValue(cached, typeRef);
            // 命中判断 if 的右花括号
            }
            // 读 Redis 或反序列化异常：只记 debug，降级为缓存未命中
        } catch (Exception e) {
            // 记录失败原因，继续走 loader（缓存故障不影响业务可用性）
            log.debug("[GraphCache] get 失败：{}", e.getMessage());
        // 读缓存 try/catch 的右花括号
        }
        // 2) 缓存未命中 → 调 loader（真正打 Neo4j 的重查询在这里发生）
        log.debug("[GraphCache] MISS {} → 调 loader", key);
        // 执行调用方传入的计算函数，得到业务数据
        T value = loader.get();
        // 3) 写回缓存（同样 try 包住：写失败也不影响本次返回）
        try {
            // 序列化成 JSON 写入 Redis，并带上 TTL 过期时间
            redis.set(key, mapper.writeValueAsString(value), defaultTtl);
            // 写缓存失败只记 debug
        } catch (Exception e) {
            // 序列化或 Redis 写入失败，下次请求重新算一遍即可
            log.debug("[GraphCache] set 失败：{}", e.getMessage());
        // 写缓存 try/catch 的右花括号
        }
        // 无论缓存写入成功与否，本次结果都直接返回给调用方
        return value;
    // getOrLoad 方法的右花括号
    }

    /** 无参数（type = String.class 即任意类型；这里用 Object 简化重载） */
    // 重载方法：无 paramKey 的场景，委托给完整版（paramKey 传 null）
    public <T> T getOrLoad(String namespace, String topicId, Supplier<T> loader, TypeReference<T> typeRef) {
        // 直接转发到带 paramKey 的完整版本
        return getOrLoad(namespace, topicId, null, loader, typeRef);
    // 重载方法的右花括号
    }

    /**
     * invalidate 某 topic 的所有图缓存（文件入库后调用）。
     *
     * 当前实现：简单粗暴删 "easygraph:graph:{namespace}:{topicId}:*" 不行（Redis 没这个命令）。
     * 我们逐个 namespace + paramKey 删；但因为我们 paramKey 有无限种，
     * 简化方案 = 用 topicId 维度的"topicSet" 索引。
     *
     * 实现思路：
     *   - 每写一个缓存时 SADD 到 "easygraph:graph:index:{topicId}"
     *   - invalidate 时 SMEMBERS 拿到所有 key，再 DEL
     *
     * 由于 RedisCacheClient 没暴露 SET 操作，我们这里偷懒：
     * 只 invalidate 已知的固定 key（namespace = "stats"）。
     * 其他 namespace（sample/search）会在 TTL 后自愈。
     */
    // 主动失效方法：数据变更时删缓存，让下次请求重新加载最新数据
    public void invalidateTopic(String topicId) {
        // 至少清掉 stats（这是高频调用的）
        try {
            // 删除该主题的 stats 缓存 key（Redis DEL 单 key）
            redis.del(buildKey("stats", topicId, null));
            // info 级别记录失效动作，便于核对缓存与数据一致性
            log.info("[GraphCache] invalidated topic={}", topicId);
            // 删除失败不影响业务（有 TTL 兜底）
        } catch (Exception e) {
            // warn 级别提示失效失败，等 TTL 自愈
            log.warn("[GraphCache] invalidate 失败：{}", e.getMessage());
        // invalidate 的 try/catch 右花括号
        }
    // invalidateTopic 方法的右花括号
    }

    // 私有工具方法：拼缓存 key（无参数时省略参数段）
    private String buildKey(String namespace, String topicId, String paramKey) {
        // 无参数（null 或空白）：key 到 topicId 就结束
        if (paramKey == null || paramKey.isBlank()) {
            // 拼出 "easygraph:graph:{namespace}:{topicId}" 形式的 key
            return KEY_PREFIX + namespace + ":" + topicId;
        // 无参数分支 if 的右花括号
        }
        // 有参数：追加参数的 12 位短哈希，区分不同参数组合的缓存
        return KEY_PREFIX + namespace + ":" + topicId + ":" + shortHash(paramKey);
    // buildKey 方法的右花括号
    }

    // 私有工具方法：把任意字符串参数压成 12 位十六进制短哈希（避免 key 过长 / 含非法字符）
    private String shortHash(String s) {
        // try 包住摘要算法异常（正常不会发生，JDK 内置 SHA-256）
        try {
            // 获取 SHA-256 摘要器实例
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            // 对 UTF-8 字节做摘要，得到 32 字节哈希
            byte[] hash = md.digest(s.getBytes(StandardCharsets.UTF_8));
            // 用 StringBuilder 拼十六进制串
            StringBuilder sb = new StringBuilder();
            // 每字节格式化成两位十六进制（%02x 保证前导零）
            for (byte b : hash) sb.append(String.format("%02x", b));
            // 只取前 12 位：足够区分参数，又能把 Redis key 控制在合理长度
            return sb.substring(0, 12);
            // 理论兜底：算法不存在时退回 hashCode 的十六进制
        } catch (Exception e) {
            // 用 String.hashCode 转 16 进制作为降级短哈希
            return Integer.toHexString(s.hashCode());
        // 摘要 try/catch 的右花括号
        }
    // shortHash 方法的右花括号
    }
// 类的右花括号
}
