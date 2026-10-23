// 包声明：与 RedisCacheClient 同包，二者共用同一个 StringRedisTemplate 连接
package com.lightrag.easygraph.client;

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
 *   - 我们在 Redis 上放一个 key：`easygraph:lightrag:busy = {op, by, until}`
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

// ObjectMapper：Jackson 的核心类，负责把 Map 序列化成 JSON 写进 Redis、再反序列化回 Map
import com.fasterxml.jackson.databind.ObjectMapper;
// Logger：SLF4J 日志门面，加锁 / 释放 / 被拒时打点，便于事后还原现场
import org.slf4j.Logger;
// LoggerFactory：按类名创建 Logger，日志行自带来源类信息
import org.slf4j.LoggerFactory;
// StringRedisTemplate：Spring Data Redis 的字符串模板，SET NX EX 等命令都从它的 opsForValue() 发出
import org.springframework.data.redis.core.StringRedisTemplate;
// Service：声明为业务层 bean，被 Controller / RuntimeService 注入使用
import org.springframework.stereotype.Service;

// Duration：锁 TTL 的时间类型，setIfAbsent 的第三个参数需要它
import java.time.Duration;
// LinkedHashMap：保持插入顺序的 Map，保证写出的 JSON 字段顺序稳定、便于人工排查
import java.util.LinkedHashMap;
// Map：锁 value 反序列化后的通用容器类型
import java.util.Map;

/**
 * LightRAG 占用锁服务。
 *
 * 用 Redis SET NX EX 实现分布式锁：写入期（改 prompt / 重启 LightRAG / 上传 / 建主题）
 * 独占占用，查询期（Neo4j 读图）不受影响。若进程崩溃，锁 60s TTL 到期自动释放。
 */
@Service
// 占用锁服务：写接口进门前先看它，避免"改 prompt + 重启 LightRAG"期间有人并发上传或建主题
public class LightRagOccupancyService {

    // 日志句柄：加锁/释放/被拒都记一条，出问题时能还原"谁在什么时候占了 LightRAG"
    private static final Logger log = LoggerFactory.getLogger(LightRagOccupancyService.class);

    /** Redis key：LightRAG 占用标记。 */
    public static final String BUSY_KEY = "easygraph:lightrag:busy";

    // Redis 模板（Spring Data Redis 的 String 版）：锁的读写在它上面做，底层走 Lettuce 连接池
    private final StringRedisTemplate redis;
    // Jackson：把锁的附加信息（谁、什么操作、什么时候开始）序列化成 JSON 存进 value
    private final ObjectMapper mapper;

    // 构造器注入：Spring 直接把容器里的 StringRedisTemplate 和 ObjectMapper 传进来，不用自己 new
    public LightRagOccupancyService(StringRedisTemplate redis, ObjectMapper mapper) {
        // 保存模板引用，后面所有 Redis 命令都通过它发
        this.redis = redis;
        // 保存序列化器，锁的 value 需要带业务信息，单存一个 "1" 排查时看不出是谁占的
        this.mapper = mapper;
    // 构造器结束
    }

    /**
     * 当前 LightRAG 是否被占用（任何创建/重启操作）。
     * 写接口（upload / create_topic / graph_ask 写入）必须先查这个。
     */
    public boolean isBusy() {
        // Redis 抖动不该阻断业务：整段异常都吞掉
        try {
            // EXISTS 判断 key 在不在：锁存在即代表有人正在改 LightRAG
            Boolean exists = redis.hasKey(BUSY_KEY);
            // hasKey 返回包装类型 Boolean，null 当"不存在"处理
            return Boolean.TRUE.equals(exists);
        // Redis 不通（连接拒绝/超时）走这里
        } catch (Exception e) {
            // 只 warn 不抛：占用判断失败时宁可放行，也不能让上传接口整体不可用
            log.warn("[LightRagOccupancy] isBusy 失败：{}", e.getMessage());
            // Redis 不通时不阻塞业务
            return false;
        // catch 块结束
        }
    // isBusy 方法结束
    }

    /**
     * 拿当前占用信息（null = 当前空闲）。
     * 读这个拿到的是 Map: {op, by, since, untilMs}。
     */
    public Map<String, Object> currentBusy() {
        // 读锁失败按"空闲"处理，避免前端因为 Redis 抖动一直看到"系统忙"
        try {
            // GET 取锁的 value（JSON 字符串）
            String val = redis.opsForValue().get(BUSY_KEY);
            // key 不存在 = 当前没人占用
            if (val == null) return null;
            // 反序列化成 Map：op 说明在做什么，by 说明是谁，since 是开始时间
            return mapper.readValue(val, Map.class);
        // 反序列化失败（历史脏数据）或 Redis 异常都落这里
        } catch (Exception e) {
            // 解析不出来就当没占用，前端展示"空闲"而不是报错
            return null;
        // catch 块结束
        }
    // currentBusy 方法结束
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
        // 加锁失败要么是被人占了（正常返回 false），要么是 Redis 不可用（降级放行）
        try {
            // 锁的 value 用有序 Map：JSON 字段顺序稳定，人工排查时更好读
            Map<String, Object> payload = new LinkedHashMap<>();
            // 记下这次占用在做哪类操作（建主题 / 改 prompt 重启），后续被拒时能提示具体原因
            payload.put("op", op);
            // 记下占用者，方便定位"是谁把系统锁住了"
            payload.put("by", by);
            // 记下开始时间，用于判断锁是不是卡住了
            payload.put("since", System.currentTimeMillis());
            // 序列化成 JSON 作为 value 存进去
            String json = mapper.writeValueAsString(payload);
            // SETNX + EX 原子；Spring 用 opsForValue().setIfAbsent(key, val, Duration)
            Boolean ok = redis.opsForValue().setIfAbsent(BUSY_KEY, json, Duration.ofSeconds(ttlSec));
            // 转成基本类型：null 说明 Redis 没回执，按"没拿到"处理
            boolean acquired = Boolean.TRUE.equals(ok);
            // 抢到锁才继续改 prompt / 重启，其它请求会被 isBusy 挡住
            if (acquired) {
                // 成功日志：记录操作类型、占用者、TTL，事后追溯"这次重启锁了多久"
                log.info("[LightRagOccupancy] ACQUIRED op={} by={} ttl={}s", op, by, ttlSec);
            // 没抢到：说明已有别的操作在改 LightRAG
            } else {
                // 拒绝日志：调用方据此返回"系统忙，请稍后再试"
                log.info("[LightRagOccupancy] DENIED  op={} by={}（被其它占用）", op, by);
            // 抢锁成功/失败分支结束
            }
            // 把抢锁结果交回调用方，由它决定是继续写还是直接返回忙
            return acquired;
        // Redis 不可达/序列化失败落这里
        } catch (Exception e) {
            // 兼容：Redis 不可达时降级放行（假设空闲），避免主流程被 Lettuce
            // 偶发连接问题卡死。代价：理论上多端同时上传会出现并发，但生产环境
            // Redis 必通；这只为开发/WSL2 环境兜底。
            log.warn("[LightRagOccupancy] tryAcquire 失败，降级放行：{}", e.getMessage());
            // 放行：宁可冒并发风险，也不能因为锁服务挂了导致谁都建不了主题
            return true;
        // catch 块结束
        }
    // tryAcquire 方法结束
    }

    /** 释放占用。 */
    public void release() {
        // 释放失败只记日志：锁还有 TTL 兜底，不会永久卡死
        try {
            // DEL 删锁 key：删成功即代表其它写接口可以进来了
            redis.delete(BUSY_KEY);
            // 成功日志：和 ACQUIRED 成对出现，便于核对是否有"只加不解"的路径
            log.info("[LightRagOccupancy] RELEASED");
        // Redis 不可达/命令失败落这里
        } catch (Exception e) {
            // 释放失败要 warn：锁会一直挂到 TTL 到期，这段时间写接口都会被拒
            log.warn("[LightRagOccupancy] release 失败：{}", e.getMessage());
        // catch 块结束
        }
    // release 方法结束
    }
// 类体结束
}