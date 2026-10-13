package com.lightrag.v4.client;

/*
 * ============================================================================
 * LightRagOccupancyService —— LightRAG 占用状态（写入期 vs 查询期）
 * ============================================================================
 *
 * 一句话：在"用户创建主题 → 动态改 prompt → 重启 LightRAG"这段时间里，
 *           锁住 LightRAG 不让其他人跑新建主题 / 新增文档 / 图问答；
 *           但读图（Neo4j 查实体 / 关系）可以照常。
 *
 * 为什么需要？
 *   - LightRAG Python 服务加载 prompt 文件 + 加载模型需要时间；
 *     这段时间内如果有人也在上传/查询，可能拿到一半状态。
 *   - 我们在 Redis 上放一个 key：`v4:lightrag:busy = {op, by, until}`
 *           - 写接口（upload, create new topic）看到这个 key 存在 → 拒绝
 *           - 读接口（Neo4j 查询）不查这个 key → 不受影响
 *
 * 谁调它？
 *   - TopicController.create() —— 主题创建前 acquire；完成后 release
 *   - UploadController.upload() —— 拒绝 if isBusy()
 *   - LightRagRuntimeService.applyPromptAndRestart() —— 占着时设置 busy
 *
 * 设计：
 *   - 用 Redis SET NX EX 实现原子加锁
 *   - 锁的 value = JSON {op: "create_topic", by: "<userId>", until: <epochMs>}
 *   - 锁 TTL = 60s（超时自动释放；防止进程崩了锁不释放）
 *
 * ============================================================================
 */

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class LightRagOccupancyService {

    private static final Logger log = LoggerFactory.getLogger(LightRagOccupancyService.class);

    /** Redis key：LightRAG 占用标记。 */
    public static final String BUSY_KEY = "v4:lightrag:busy";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public LightRagOccupancyService(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    /**
     * 当前 LightRAG 是否被占用（任何创建/重启操作）。
     * 写接口（upload / create_topic / graph_ask 写入）必须先查这个。
     */
    public boolean isBusy() {
        try {
            Boolean exists = redis.hasKey(BUSY_KEY);
            return Boolean.TRUE.equals(exists);
        } catch (Exception e) {
            log.warn("[LightRagOccupancy] isBusy 失败：{}", e.getMessage());
            return false;   // Redis 不通时不阻塞业务
        }
    }

    /**
     * 拿当前占用信息（null = 当前空闲）。
     * 读这个拿到的是 Map: {op, by, since, untilMs}。
     */
    public Map<String, Object> currentBusy() {
        try {
            String val = redis.opsForValue().get(BUSY_KEY);
            if (val == null) return null;
            return mapper.readValue(val, Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 尝试占用 LightRAG（原子操作：SET NX EX）。
     *
     * @param op     当前操作（"create_topic" / "restart_prompt"）
     * @param by     谁占的（user id / "system"）
     * @param ttlSec 占用超时（防止锁泄漏）
     * @return true=占用成功；false=被其它进程占着
     */
    public boolean tryAcquire(String op, String by, int ttlSec) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("op", op);
            payload.put("by", by);
            payload.put("since", System.currentTimeMillis());
            String json = mapper.writeValueAsString(payload);
            // SETNX + EX 原子；Spring 用 opsForValue().setIfAbsent(key, val, Duration)
            Boolean ok = redis.opsForValue().setIfAbsent(BUSY_KEY, json, Duration.ofSeconds(ttlSec));
            boolean acquired = Boolean.TRUE.equals(ok);
            if (acquired) {
                log.info("[LightRagOccupancy] ACQUIRED op={} by={} ttl={}s", op, by, ttlSec);
            } else {
                log.info("[LightRagOccupancy] DENIED  op={} by={}（被其它占用）", op, by);
            }
            return acquired;
        } catch (Exception e) {
            log.warn("[LightRagOccupancy] tryAcquire 失败：{}", e.getMessage());
            return false;
        }
    }

    /** 释放占用。 */
    public void release() {
        try {
            redis.delete(BUSY_KEY);
            log.info("[LightRagOccupancy] RELEASED");
        } catch (Exception e) {
            log.warn("[LightRagOccupancy] release 失败：{}", e.getMessage());
        }
    }
}