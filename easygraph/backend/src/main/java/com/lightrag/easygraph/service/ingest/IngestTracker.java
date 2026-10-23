// 声明本类所属的包路径（ingest 子包，负责上传进度的持久化）
package com.lightrag.easygraph.service.ingest;

/*
 * ============================================================================
 * IngestTracker —— "trackId → 进度" 的持久化账本（P6：从内存搬到 Postgres）
 * ============================================================================
 *
 * 一句话：每条上传文件对应一行 ingest_track 表记录。
 *        启动后即便后端重启，进度也不会丢；前端轮询 /api/ingest/{id} 不会突然 404。
 *
 * 谁调它？
 *   - UploadController  → newTrackId() / init() / get()
 *   - IngestService      → stage() / fail()
 *   - 前端                → GET /api/ingest/{trackId}（间接）
 *
 * 它依赖谁？
 *   - IngestTrackMapper（MyBatis-Plus）—— CRUD 数据库
 *
 * 关键概念（给初学者看）
 *
 * (1) 为什么从内存搬到 DB？
 *     - 重启不丢：之前是 ConcurrentHashMap，进程退出清零
 *     - 多副本可扩：将来后端跑 2 个 pod，内存 Map 各管各的会不一致
 *     - 可观测：直接 SQL 查进度；以前得加 debug 端点
 *
 * (2) events 字段 JSON 序列化
 *     数据库 events 列是 TEXT/JSONB；Java 端用 String 存 JSON 文本。
 *     读写时手动 Jackson 序列化（ObjectMapper.writeValueAsString / readValue）。
 *
 * (3) "init 之后只 update"
 *     init() 做 INSERT（带初始 events=[]）；
 *     stage()/fail() 做 UPDATE（覆盖 stage/progress/note/events）。
 *     这样不会留下半截脏记录。
 *
 * (4) trackId 命名规则不变
 *     "trk_<时间戳ms>_<随机>" —— 形如 trk_1760000000000_a3f8
 *
 * (5) stage 字符串约定不变
 *     "init" / "uploading" / "classifying" / "uploading_to_lightrag" / "done" / "failed"
 *
 * ============================================================================
 */

// MyBatis-Plus 的条件构造器：拼 WHERE/ORDER/LIMIT 用
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
// Jackson 的 TypeReference：反序列化泛型 List<Map> 时保留元素类型
import com.fasterxml.jackson.core.type.TypeReference;
// Jackson 的 ObjectMapper：events 列的 JSON 序列化/反序列化
import com.fasterxml.jackson.databind.ObjectMapper;
// 上传进度实体（对应 ingest_track 表一行）
import com.lightrag.easygraph.domain.IngestTrack;
// MyBatis-Plus 生成的 ingest_track 表 DAO
import com.lightrag.easygraph.repository.mapper.IngestTrackMapper;
// SLF4J 日志接口
import org.slf4j.Logger;
// SLF4J 日志工厂
import org.slf4j.LoggerFactory;
// Spring 的 @Component：注册为通用 Bean（非业务层语义）
import org.springframework.stereotype.Component;

// Instant：记录创建/更新时间
import java.time.Instant;
// ArrayList：readEvents 失败时返回的空列表实现
import java.util.ArrayList;
// LinkedHashMap：构造事件/快照 Map 时保持插入顺序（前端展示顺序稳定）
import java.util.LinkedHashMap;
// List：events 反序列化目标类型
import java.util.List;
// Map：单条 event 的结构
import java.util.Map;
// UUID：trackId 随机段来源
import java.util.UUID;

/**
 * 上传 trackId → 进度 的持久化账本。
 *
 * 进程重启后数据保留在 Postgres；前端可放心轮询。
 */
// @Component：交给 Spring 容器，供 UploadController/IngestService 注入
@Component
// 类声明：trackId → 进度的持久化账本
public class IngestTracker {

    // SLF4J 惯例：以类名为 logger 名
    private static final Logger log = LoggerFactory.getLogger(IngestTracker.class);
    // 日志字段声明结束

    // MyBatis-Plus DAO（构造器注入）
    private final IngestTrackMapper mapper;
    // mapper 字段声明结束
    // Jackson ObjectMapper 单例（线程安全）
    private static final ObjectMapper OM = new ObjectMapper();
    // OM 字段声明结束

    // 构造器注入：Spring 按类型传入 IngestTrackMapper
    public IngestTracker(IngestTrackMapper mapper) {
    // 方法体开始
        // 保存 mapper 引用（final 字段必须在构造器赋值）
        this.mapper = mapper;
    // 赋值语句结束
    }
    // 构造器声明结束

    /**
     * 新建 trackId（不写库；由 init() 写）。
     * @return 新 ID
     */
    // 公共方法：生成新 trackId（纯内存，不触库）
    public String newTrackId() {
    // 方法体开始
        // 命名规则：trk_ 前缀 + 毫秒时间戳 + 8 位随机串（可读且唯一）
        return "trk_" + System.currentTimeMillis() + "_" +
        // 返回值换行续写：拼接随机段
                UUID.randomUUID().toString().substring(0, 8);
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 初始化一个 trackId 的骨架（stage='init', progress=0, events=[]）。
     *
     * 行为：
     *   - INSERT 一行到 ingest_track 表
     *   - 写入 topicId（必须传；前端 UploadController 拿得到）
     *
     * @param trackId   新 ID
     * @param topicId   父主题 id
     * @param filename  原始文件名
     */
    // 公共方法：初始化进度记录（INSERT）
    public void init(String trackId, String topicId, String filename) {
    // 方法体开始
        // 兜底：万一 caller 没传 topicId 也不会崩
        if (topicId == null || topicId.isBlank()) {
        // 分支：topicId 缺失
            // 记 warn 方便排查前端漏传
            log.warn("[IngestTracker] init 不带 topicId, trackId={}", trackId);
        // 日志语句结束
        }
        // if 块结束
        // 新建进度实体
        IngestTrack t = new IngestTrack();
        // 实例化语句结束
        // 主键直接用外部传入的 trackId（调用方持有它轮询）
        t.setId(trackId);
        // 主键赋值结束
        // topicId 空值兜底为空串（列非空约束）
        t.setTopicId(topicId == null ? "" : topicId);
        // 主题 id 赋值结束
        // 文件名同样空值兜底
        t.setFilename(filename == null ? "" : filename);
        // 文件名赋值结束
        // 初始阶段固定 init
        t.setStage("init");
        // 阶段赋值结束
        // 初始进度 0
        t.setProgress(0);
        // 进度赋值结束
        // 备注从空串开始
        t.setNote("");
        // 备注赋值结束
        // events 是 JSON 数组文本，初始为空数组
        t.setEvents("[]");
        // events 赋值结束
        // 取当前时刻，创建/更新时间都用它
        Instant now = Instant.now();
        // 局部变量结束
        t.setCreatedAt(now);
        // 创建时间赋值结束
        t.setUpdatedAt(now);
        // 更新时间赋值结束
        // MyBatis-Plus insert = INSERT INTO ingest_track ...
        mapper.insert(t);
        // 插入语句结束
        // debug 级日志：初始化成功的关键字段
        log.debug("[IngestTracker] init trackId={} topicId={} filename={}", trackId, topicId, filename);
    // 日志语句结束
    }
    // 方法体结束

    /**
     * 推进 stage / progress / note，并追加 event 到 events 数组。
     *
     * 行为：
     *   - SELECT 旧行
     *   - 反序列化 events JSON
     *   - 追加新 event
     *   - UPDATE stage/progress/note/events/updated_at
     *
     * 注意：有并发写风险（同 trackId 被两个线程同时 stage）。
     * 实际上抽取队列只有一个消费线程（串行抽取），stage() 永远只有一个调用方，安全。
     */
    // 公共方法：推进进度（读-改-写）
    public void stage(String trackId, String stage, int progress, String note) {
    // 方法体开始
        // 1) SELECT
        IngestTrack t = mapper.selectById(trackId);
        // 按主键查旧行
        if (t == null) {
        // 分支：记录不存在
            // 记 warn 并直接返回（可能是库里被清了）
            log.warn("[IngestTracker] stage 找不到 trackId={}", trackId);
        // 日志语句结束
            return;
        // 提前返回结束
        }
        // if 块结束
        // 2) 反序列化 events
        List<Map<String, Object>> events = readEvents(t.getEvents());
        // events 文本转回 List<Map>
        // 3) 追加新 event
        Map<String, Object> evt = new LinkedHashMap<>();
        // 新建事件（LinkedHashMap 保持字段顺序）
        // 记录事件发生的毫秒时间戳
        evt.put("at", System.currentTimeMillis());
        // 时间字段结束
        // 记录事件所属阶段
        evt.put("stage", stage);
        // 阶段字段结束
        // 记录当时的进度值
        evt.put("progress", progress);
        // 进度字段结束
        // 备注空值兜底为空串
        evt.put("note", note == null ? "" : note);
        // 备注字段结束
        // 追加到事件数组末尾
        events.add(evt);
        // 追加语句结束
        // 4) UPDATE
        t.setStage(stage);
        // 覆盖阶段字段
        t.setProgress(progress);
        // 覆盖进度字段
        t.setNote(note == null ? "" : note);
        // 覆盖备注字段
        t.setEvents(writeEvents(events));
        // events 重新序列化回 JSON
        t.setUpdatedAt(Instant.now());
        // 刷新更新时间
        // MyBatis-Plus 按主键 UPDATE 全部非空字段
        mapper.updateById(t);
        // 更新语句结束
    }
    // 方法体结束

    /**
     * 标记失败（stage='failed'）。
     */
    // 公共方法：标记失败（复用 stage 的读改写逻辑）
    public void fail(String trackId, String note) {
    // 方法体开始
        // 直接以 stage="failed"、progress=0 推进
        stage(trackId, "failed", 0, note);
    // 委托调用结束
    }
    // 方法体结束

    /**
     * 取快照。找不到返 null。
     *
     * 返 Map 给前端；结构与之前内存版 100% 兼容（前端代码不用改）。
     */
    // 公共方法：取某 trackId 的进度快照
    public Map<String, Object> get(String trackId) {
    // 方法体开始
        // 按主键查行
        IngestTrack t = mapper.selectById(trackId);
        // 查询语句结束
        // 不存在返回 null（前端会当成 404 处理）
        if (t == null) return null;
        // 空值判断结束
        // 拼成 LinkedHashMap 保持顺序
        Map<String, Object> snap = new LinkedHashMap<>();
        // 快照容器初始化结束
        snap.put("trackId", t.getId());
        // trackId 字段
        snap.put("topicId", t.getTopicId());
        // topicId 字段
        snap.put("filename", t.getFilename());
        // filename 字段
        snap.put("stage", t.getStage());
        // stage 字段
        snap.put("progress", t.getProgress());
        // progress 字段
        snap.put("note", t.getNote());
        // note 字段
        // events 反序列化回 List<Map> 给前端
        snap.put("events", readEvents(t.getEvents()));
        // events 字段结束
        // 返回快照
        return snap;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 按 topicId 拉最近 N 条（TopicView 上传 tab 用）。
     */
    // 公共方法：按主题列最近的进度记录
    public List<IngestTrack> listByTopic(String topicId, int limit) {
    // 方法体开始
        // 新建条件构造器（泛型限定实体类型）
        QueryWrapper<IngestTrack> qw = new QueryWrapper<>();
        // 构造器初始化结束
        // WHERE topic_id = ?
        qw.eq("topic_id", topicId);
        // 相等条件结束
        // ORDER BY updated_at DESC（最近更新的在前）
        qw.orderByDesc("updated_at");
        // 排序条件结束
        // LIMIT 条数：夹在 1~100 之间，防止恶意大分页
        qw.last("LIMIT " + Math.max(1, Math.min(limit, 100)));
        // limit 条款结束（last 拼接原始 SQL 片段）
        // 执行 SELECT 返回列表
        return mapper.selectList(qw);
    // 返回语句结束
    }
    // 方法体结束

    // =================== private helpers ===================

    /**
     * JSON 字符串 → List<Map>。失败返空 list。
     */
    // 私有工具：events JSON 文本反序列化
    private List<Map<String, Object>> readEvents(String json) {
    // 方法体开始
        // 空文本直接返回空列表
        if (json == null || json.isBlank()) return new ArrayList<>();
        // 空值判断结束
        // 反序列化包 try：坏 JSON 不能让进度接口 500
        try {
        // try 块开始
            // TypeReference 解决泛型擦除问题
            return OM.readValue(json, new TypeReference<List<Map<String, Object>>>() {});
        // 返回语句结束
        } catch (Exception e) {
        // catch 块：解析失败
            // 记 warn 后返回空列表（事件历史丢了但不影响主流程）
            log.warn("[IngestTracker] events 反序列化失败: {}", e.getMessage());
        // 日志语句结束
            return new ArrayList<>();
        // 兜底返回结束
        }
    // try-catch 结束
    }
    // 方法体结束

    /**
     * List<Map> → JSON 字符串。失败返 "[]"。
     */
    // 私有工具：事件列表序列化成 JSON 文本
    private String writeEvents(List<Map<String, Object>> events) {
    // 方法体开始
        // 序列化包 try：失败时返回 "[]" 维持列的合法 JSON 形态
        try {
        // try 块开始
            // 执行序列化
            return OM.writeValueAsString(events);
        // 返回语句结束
        } catch (Exception e) {
        // catch 块：序列化失败
            // 记 warn
            log.warn("[IngestTracker] events 序列化失败: {}", e.getMessage());
        // 日志语句结束
            // 返回空数组字符串兜底
            return "[]";
        // 兜底返回结束
        }
    // try-catch 结束
    }
    // 方法体结束
}
// 类体结束
