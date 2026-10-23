// 包声明：pipeline 包承载"异步抽取管线"的编排、执行与进度记账
package com.lightrag.easygraph.pipeline;

/*
 * ============================================================================
 * PipelineRunService —— 管线运行记录读写 + 进度上报
 * ============================================================================
 *
 * 一句话：管线的"记账员"。每一步调stage()，它就写一行/更新一行，
 *   前端轮询就能看到进度，运营日志也能展示。
 *
 * 为什么不让管线直接写日志？
 *   日志是给人看的、随时会滚；进度是给前端轮询的、需要可查询历史。
 *   两者诉求不同，所以分成"日志（AdminLogController 投影业务表）"和
 *   "管线记录（本表）"两条线。本表是给进度可视化用的。
 *
 * 并发注意：
 *   同一份文档可能被多个 worker 同时推进（极端情况），所以 stage() 用
 *   "读-改-写"且只在内存里拼 JSON，不做行锁。当前 worker 池是单消费者
 *   串行消费，暂不需要乐观锁；真要并发消费时再加 version 字段。
 *
 * ============================================================================
 */

// ObjectMapper —— Jackson 的 JSON 编解码器，负责 stages_json 列的读写
import com.fasterxml.jackson.databind.ObjectMapper;
// PipelineRun —— pipeline_run 表对应的实体（MyBatis-Plus 用它做列映射）
import com.lightrag.easygraph.domain.PipelineRun;
// PipelineRunMapper —— MyBatis-Plus 的 Mapper，提供 insert / selectById / updateById 等基础方法
import com.lightrag.easygraph.repository.mapper.PipelineRunMapper;

// QueryWrapper —— MyBatis-Plus 的条件构造器，用链式 API 拼 where / order by
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
// Logger —— SLF4J 日志门面
import org.slf4j.Logger;
// LoggerFactory —— 按类名创建 Logger
import org.slf4j.LoggerFactory;
// Service —— 标记本类为 Spring 的服务层组件（单例 Bean + 语义标注）
import org.springframework.stereotype.Service;

// Instant —— 不可变时间戳，对应库里的 datetime 列，比 Date 更安全
import java.time.Instant;
// ArrayList —— readStages 兜底返回的可变空列表
import java.util.ArrayList;
// LinkedHashMap —— 固定快照字段顺序，前端读到的 JSON 字段顺序稳定
import java.util.LinkedHashMap;
// List —— 阶段快照集合的类型
import java.util.List;
// Map —— 单条阶段快照 / 队列统计的键值结构
import java.util.Map;
// UUID —— 生成 32 位无连字符主键，避免自增 id 跨环境冲突
import java.util.UUID;

/**
 * 管线运行记录服务。
 */
@Service
// 全链路记账员：入队时插一行，阶段推进时改这行，结束时落终态，前端只认这一张表
public class PipelineRunService {

    // 日志句柄：记账失败不阻断业务，只靠它留下 warn 痕迹
    private static final Logger log = LoggerFactory.getLogger(PipelineRunService.class);

    // pipeline_run 表的读写入口（MyBatis-Plus），由构造器注入的单例
    private final PipelineRunMapper mapper;
    // JSON 编解码器：stages_json 列存的是"阶段快照数组"，读写都要在这里转换
    private final ObjectMapper json = new ObjectMapper();

    /** 首次抽取：库里没有旧文档，直接跑。 */
    public static final String MODE_NEW = "new";

    /** 重抽取：先删掉 LightRAG 里的旧文档，再按当前提示词重跑。 */
    public static final String MODE_REEXTRACT = "reextract";

    /** 单次查询返回多少条（列表页上限）。 */
    private static final int LIST_LIMIT = 200;

    // 构造器注入 mapper：service 无状态，所有数据都在库里
    public PipelineRunService(PipelineRunMapper mapper) {
        // 存进 final 字段，后续 insert / select / update 全部复用它
        this.mapper = mapper;
    // 构造器结束：Service 本身无状态，所有状态都在数据库表里
    }

    /**
     * 入队：建一条 queued 状态的记录。
     *
     * @param kind  管线类型 extract / answer
     * @param topicId 主题 id（可空）
     * @param subTopicId 子主题 id（可空）
     * @param refId 业务 id：抽取=topic_file.id，回答=qa_id
     * @param title 列表里展示的标题
     * @param requestId 链路追踪 id
     * @return 新建的记录 id
     */
    public String enqueue(String kind, String topicId, String subTopicId,
                          // 业务 id、展示标题、追踪 id：三者都由调用方按自己的语境填
                          String refId, String title, String requestId) {
        // 不带 mode 的简版：回答管线和历史调用方走这里，mode 留空（worker 按首次抽取处理）
        return enqueue(kind, topicId, subTopicId, refId, title, requestId, null);
    // 方法结束：六参入口只是七参入口的便捷包装
    }

    /**
     * 入队（带执行模式）。
     *
     * mode 是 worker 的执行依据，不能省：
     *   队列元素只有 id，worker 拿到 id 后靠 mode 判断"要不要先删旧文档"。
     *
     * @param mode MODE_NEW / MODE_REEXTRACT（回答管线传 null）
     */
    public String enqueue(String kind, String topicId, String subTopicId,
                          // 同上三个业务字段，末尾多一个决定"删不删旧文档"的 mode
                          String refId, String title, String requestId, String mode) {
        // 先在内存里把整行凑齐，再一次性 insert，避免多次写库
        PipelineRun run = new PipelineRun();
        // 32 位无连字符 UUID 当主键（无自增，跨环境不冲突）
        run.setId(UUID.randomUUID().toString().replace("-", ""));
        // 管线类型：extract 抽取 / answer 回答，列表页按它分类展示
        run.setKind(kind);
        // 初始状态 queued：worker 消费到后 stage() 会把它推成 running
        run.setStatus("queued");
        // 初始阶段同样是 queued，前端一进页面就能渲染出"排队中"这一格
        run.setStage(PipelineStage.QUEUED.key());
        // 进度归零：真正的百分比由后续 stage() 按枚举里的 progress 覆盖
        run.setProgress(0);
        // 所属主题：列表页按主题筛选，也方便回溯这批任务属于哪个知识域
        run.setTopicId(topicId);
        // 所属子主题（可空）：回答管线一般不带，落库就是 null
        run.setSubTopicId(subTopicId);
        // 业务 id：抽取=topic_file.id，回答=qa_id，worker 靠它回查真实数据
        run.setRefId(refId);
        // title/error 有列长上限，超长截断防 MySQL 报 Data too long
        run.setTitle(truncate(title, 500));
        // 链路追踪 id：从 HTTP 请求一路带到后台线程，日志里能串起同一次操作
        run.setRequestId(requestId);
        // 执行模式 new / reextract：worker 靠它判断要不要先删 LightRAG 旧文档
        run.setMode(mode);
        // 阶段快照从空数组起步，stage() 逐条追加
        run.setStagesJson("[]");
        // 创建时间：任务进入队列的时刻
        run.setCreatedAt(Instant.now());
        // 更新时间的初值，后续每次 stage()/finish() 都会覆盖它
        run.setUpdatedAt(Instant.now());
        // 落库：insert 成功才算入队成功
        try {
            // 单条 insert，主键用上面手写的 UUID，不需要数据库回填
            mapper.insert(run);
            // 把主键返回给调用方：它会被放进消息队列，worker 消费时按 id 回查本行
            return run.getId();
        // 写库失败（表缺失 / 连接断开 / 字段超长）在这里收口
        } catch (Exception e) {
            // 记账失败不能阻断主流程（管线照跑，只是前端看不到进度）
            log.warn("[PipelineRunService] enqueue 失败（不阻断管线）: {}", e.getMessage());
            // 返回 null 而不是抛出：调用方拿到 null 后所有 stage() 都会静默跳过
            return null;
        // catch 结束：记账失败已降级为 null，管线继续跑
        }
    // 方法结束：返回新记录 id（记账失败时为 null）
    }

    /**
     * 推进到一个阶段。管线的每一步都调它。
     *
     * 内部会：改 stage/progress、往 stages_json 追加一条快照、
     * 首次进入时写 started_at。
     *
     * @param runId 记录 id（enqueue 返回的）
     * @param stage 目标阶段
     * @param note 备注（展示在进度条下方，如"共 12 个实体"）
     */
    public void stage(String runId, PipelineStage stage, String note) {
        // runId 为空说明入队时记账就失败了，没有行可更新，直接跳过
        if (runId == null) return;
        // 整个上报包在 try 里：进度写失败绝不能让抽取/回答流程跟着挂掉
        try {
            // 先读当前行：后面要靠旧状态判断是不是"第一次离开 queued"
            PipelineRun cur = mapper.selectById(runId);
            // 记录被删或 id 写错时静默返回，不制造新的错误
            if (cur == null) return;

            // 统一取一次当前时间：状态、更新时间、快照时间用同一时刻，避免前后差几毫秒
            Instant now = Instant.now();
            // 只 new 一个空对象并填要改的字段，配合 updateById 做局部更新，不动其他列
            PipelineRun upd = new PipelineRun();
            // 主键是 update 的 where 条件，必须带
            upd.setId(runId);
            // 阶段 key 落库：前端拿它和 PipelineStage 对照，决定哪个步骤格高亮
            upd.setStage(stage.key());
            // 进度百分比同样取自枚举，前端进度条直接用，不用自己推算
            upd.setProgress(stage.progress());
            // 每次上报都刷新 updated_at，前端可据此判断任务是否还在动
            upd.setUpdatedAt(now);
            // queued → running 时打开始时间
            if ("queued".equals(cur.getStatus()) && cur.getStartedAt() == null) {
                // 只有第一次真正开跑才把状态推成 running，之后重复上报不再动状态
                upd.setStatus("running");
                // 记录开跑时刻，结束后可以算耗时
                upd.setStartedAt(now);
            // if 结束：只有首次开跑才改状态与开始时间，之后重复上报不动这两列
            }

            // 追加阶段快照
            // 把库里存的 JSON 字符串还原成列表；老数据或坏 JSON 会得到空列表
            List<Map<String, Object>> stages = readStages(cur.getStagesJson());
            // 用 LinkedHashMap 固定字段顺序（key/label/progress/note/at），前端读起来稳定
            Map<String, Object> snap = new LinkedHashMap<>();
            // 阶段标识：前端按它匹配步骤格
            snap.put("key", stage.key());
            // 阶段中文名：直接展示，避免前端再查表
            snap.put("label", stage.label());
            // 到达该阶段时的百分比
            snap.put("progress", stage.progress());
            // 备注：如"共 12 个实体"，可空
            snap.put("note", note);
            // 时刻：前端可以显示"几点几分走到的这一步"
            snap.put("at", now.toString());
            // 同一阶段重复上报时覆盖最后一条，避免快照里出现重复项
            stages.removeIf(s -> stage.key().equals(s.get("key")));
            // 追加新快照：stages_json 就是"这条任务走过的步骤"时间线
            stages.add(snap);
            // 序列化回 JSON 写进列里；序列化失败会退化成 "[]"，不抛异常
            upd.setStagesJson(writeStages(stages));

            // 局部更新落库：只更新上面赋过值的字段
            mapper.updateById(upd);
        // 任何异常（DB 抖动 / JSON 结构异常）都在这里吞掉，只留一条 warn
        } catch (Exception e) {
            // 进度丢了最多是前端不动，绝不能反过来打断正在跑的抽取
            log.warn("[PipelineRunService] stage {} 写入失败（不阻断管线）: {}", stage.key(), e.getMessage());
        // catch 结束：进度写失败只留痕迹，抽取/回答流程照常继续
        }
    // 方法结束：stage 上报是"尽力而为"，永不抛异常
    }

    /** 管线正常结束（无错误信息，状态置 done、写 finished_at）。 */
    public void finish(String runId) {
        // 成功结束：error 传 null，finishWith 据此把状态写成 done
        finishWith(runId, null);
    // 方法结束：正常结束只是"错误为 null"的特例
    }

    /** 管线异常结束：状态置 failed、error 字段存原因（截断 1000 字符）。 */
    public void fail(String runId, String error) {
        // 原因兜底成 unknown error：不能让 failed 记录带着空白原因让用户无从排查
        finishWith(runId, error == null ? "unknown error" : error);
    // 方法结束：失败原因必定非空，避免前端只看到"失败"却不知道原因
    }

    /** finish / fail 的公共实现；记账失败只 warn，不向上抛。 */
    private void finishWith(String runId, String error) {
        // 没有记录 id 就没什么可写，直接返回
        if (runId == null) return;
        // 结束态写入同样包 try：记账失败不能反过来抛给已经出错的管线
        try {
            // 结束时刻，finished_at 和 updated_at 用同一个值
            Instant now = Instant.now();
            // 同样走 partial update：只回填结束态字段，stages_json 快照保持不动
            PipelineRun upd = new PipelineRun();
            // 主键作为更新条件
            upd.setId(runId);
            // error 为空即正常结束（done），否则是失败（failed）
            upd.setStatus(error == null ? "done" : "failed");
            // 写结束时间，前端可据此算总耗时
            upd.setFinishedAt(now);
            // 同步刷新更新时间，列表页按它排序/判断活跃度
            upd.setUpdatedAt(now);
            // 只有失败才写 error 和 FAILED 阶段，成功时不动这两列
            if (error != null) {
                // error 列有长度上限，异常堆栈拼接后可能很长，先截到 1000 字符
                upd.setError(truncate(error, 1000));
                // 阶段也跟着落到 FAILED，前端进度条停在"失败"格
                upd.setStage(PipelineStage.FAILED.key());
            // if 结束：成功结束时 error 列与 stage 列都保持原样
            }
            // 真正写库
            mapper.updateById(upd);
        // 写库异常只 warn：任务本身已经结束，进度记不上就记不上
        } catch (Exception e) {
            // 记录失败原因，便于排查"任务跑完了但列表里一直 running"的问题
            log.warn("[PipelineRunService] 结束写入失败: {}", e.getMessage());
        // catch 结束：结束态写不进去只影响展示，任务本身已经跑完
        }
    // 方法结束：finish / fail 的公共收尾完成
    }

    /**
     * 查单条。前端轮询进度时用。
     */
    public PipelineRun get(String runId) {
        // 空 id 不必查库，直接当作"没有这条记录"
        if (runId == null) return null;
        // 查询异常（DB 抖动）也按"查不到"处理
        try {
            // 按主键查一行：worker 靠它拿到 ref_id / mode 等执行参数
            return mapper.selectById(runId);
        // 数据库异常在这里收口
        } catch (Exception e) {
            // 留 warn，具体 id 和原因都打出来
            log.warn("[PipelineRunService] get {} 失败: {}", runId, e.getMessage());
            // 返回 null：由调用方决定是跳过这条任务还是判失败
            return null;
        // catch 结束：查询异常已转成"查不到"
        }
    // 方法结束：返回整行记录（前端轮询渲染用），出错返回 null
    }

    /**
     * 列表查询。
     *
     * @param kind      类型过滤（null = 全部）
     * @param status    状态过滤（null = 全部）
     * @param topicId   主题过滤（null = 全部）
     * @param limit     上限
     */
    public List<PipelineRun> list(String kind, String status, String topicId, int limit) {
        // 查询失败返回空列表：前端宁可看到空页，也不该整页报错
        try {
            // 条件构造器：满足哪个条件才拼哪个 where，不传就是不过滤
            QueryWrapper<PipelineRun> w = new QueryWrapper<>();
            // 类型过滤（extract / answer），空白串视为不过滤
            if (kind != null && !kind.isBlank()) w.eq("kind", kind);
            // 状态过滤（queued / running / done / failed）
            if (status != null && !status.isBlank()) w.eq("status", status);
            // 主题过滤：只看某个知识域下的任务
            if (topicId != null && !topicId.isBlank()) w.eq("topic_id", topicId);
            // 按创建时间倒序，最新的任务排最前面
            w.orderByDesc("created_at");
            // limit 夹在 1..LIST_LIMIT 之间：防止前端传 0 或超大值把库拖垮
            w.last("LIMIT " + Math.max(1, Math.min(limit, LIST_LIMIT)));
            // 执行查询，返回当前页数据
            return mapper.selectList(w);
        // 查询异常在这里收口
        } catch (Exception e) {
            // 只留 warn，不向上抛，列表页不至于白屏
            log.warn("[PipelineRunService] list 失败: {}", e.getMessage());
            // 空列表代表"这次没查到"，前端展示空态即可
            return List.of();
        // catch 结束：查询异常已转成空列表，列表页不会白屏
        }
    // 方法结束：返回一批运行记录，最多 LIST_LIMIT 条
    }

    /**
     * 队列概览：各状态各有多少条。运维看积压用。
     */
    public Map<String, Object> queueStats() {
        // 用 LinkedHashMap 固定键顺序，前端/运维看到的顺序稳定
        Map<String, Object> out = new LinkedHashMap<>();
        // 统计过程整体 try：某一个状态查失败不该让整个接口失败
        try {
            // 四种状态逐个 count：queued 多说明积压，failed 多说明链路有问题
            for (String st : new String[]{"queued", "running", "done", "failed"}) {
                // 每个状态一条独立 count 查询
                QueryWrapper<PipelineRun> w = new QueryWrapper<>();
                // 等值条件：status = 当前状态
                w.eq("status", st);
                // selectCount 只返回数字，不捞行数据，压力很小
                out.put(st, mapper.selectCount(w));
            // for 结束：四种状态都统计了一遍
            }
        // 任意一次 count 失败都走这里，已统计到的状态保留
        } catch (Exception e) {
            // 记 warn 便于发现 DB 异常
            log.warn("[PipelineRunService] queueStats 失败: {}", e.getMessage());
        // catch 结束：统计失败也返回已有部分，运维至少能看到前面几个状态
        }
        // 返回已拿到的统计结果（可能不完整）
        return out;
    // 方法结束：键为状态名、值为数量的概览
    }

    // ====== 内部工具 ======

    /** stages_json 列（JSON 字符串）反序列化成阶段快照列表；坏 JSON 当空列表处理。 */
    @SuppressWarnings("unchecked")
    // 反序列化入口：把列里的 JSON 字符串还原成可增删的列表
    private List<Map<String, Object>> readStages(String jsonText) {
        // 空值或空白串直接给空列表：新记录的初始值虽然是 "[]"，但老数据可能为 null
        if (jsonText == null || jsonText.isBlank()) return new ArrayList<>();
        // 解析 JSON；历史格式不对时不能让整个进度查询崩掉
        try {
            // 按 List 反序列化，每个元素是一条阶段快照（Map）
            return json.readValue(jsonText, List.class);
        // 坏 JSON（手工改库 / 老版本格式）在这里兜住
        } catch (Exception e) {
            // 退化成空列表：前端最多少显示几步，业务不受影响
            return new ArrayList<>();
        // catch 结束：坏 JSON 已被兜住
        }
    // 方法结束：返回的一定是可增删的 List，调用方可直接 add/removeIf
    }

    /** 阶段快照列表序列化回 JSON 字符串；序列化失败返回 "[]" 保住主流程。 */
    // 序列化入口：把快照列表写回 JSON 字符串，供 stages_json 列存储
    private String writeStages(List<Map<String, Object>> stages) {
        // 序列化极少失败，失败也只丢快照，不该影响状态更新
        try {
            // 转成 JSON 字符串
            return json.writeValueAsString(stages);
        // 序列化异常（理论上只有循环引用之类会触发）走这里
        } catch (Exception e) {
            // 退化成一个空数组，至少保证列值仍是合法 JSON
            return "[]";
        // catch 结束：序列化失败也只丢快照，不影响状态列更新
        }
    // 方法结束：返回一段可直接写入 stages_json 列的 JSON 文本
    }

    /** 截断超长字符串（title / error 等列有长度上限，防止 MySQL 报错）。 */
    // 字符串裁剪工具：MySQL 的 varchar 超长会直接抛错，入库前先在这里拦住
    private String truncate(String s, int max) {
        // null 原样返回：调用方本来就没传标题/错误时不该凭空造出空串
        if (s == null) return null;
        // 没超长就原样返回，超长才切到 max 个字符
        return s.length() <= max ? s : s.substring(0, max);
    // 方法结束：返回长度不超过 max 的字符串（null 仍为 null）
    }
// 类结束：管线运行记录的入队、阶段推进、结束、查询与统计到此收束
}
