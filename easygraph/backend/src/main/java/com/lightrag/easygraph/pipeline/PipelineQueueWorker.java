// 包声明：pipeline 包承载抽取管线的编排、执行与队列消费
package com.lightrag.easygraph.pipeline;

/*
 * ============================================================================
 * PipelineQueueWorker —— 队列消费者
 * ============================================================================
 *
 * 一句话：起一个后台线程，不停地从 RabbitMQ 队列取抽取任务执行，
 *   执行完（无论成功失败）向 broker 确认，队列里不会留下"幽灵任务"。
 *
 * 为什么只有抽取一个 worker？
 *   抽取很慢（30 秒~2 分钟，调大模型），必须在后台串行跑，否则会打爆 LLM 额度。
 *   回答是交互式的（用户等着看字一个个出来），由 AnswerPipeline 在 HTTP
 *   请求线程上同步执行，不进队列 —— 否则几个文档在排队时，用户的一次提问
 *   要等上十分钟。这是本设计最关键的一点。
 *
 * 为什么串行而不是线程池？
 *   抽取并发调 LightRAG 会争抢 LLM 额度、互相拖慢。串行最简单，也最容易在
 *   日志里定位问题。吞吐不够时优先换成"分布式多 worker + 失败重试"，
 *   而不是在本机开线程池。
 *
 * 崩溃恢复（RabbitMQ 方案）：
 *   未确认的消息由 broker 负责重投 —— 进程挂了，连接断开，
 *   broker 会把那条没被 ack 的消息重新投递给下一个消费者。
 *   壳要做的只剩一件事：detectStaleRuns() 把 DB 里的残留 running 判死。
 *   （早期 Redis List 方案里"把处理中列表搬回队列"的那一步，在这里由 broker 代劳。）
 *
 * ============================================================================
 */

// JsonNode —— Jackson 的通用 JSON 树节点（保留方法 parse 的返回类型）
import com.fasterxml.jackson.databind.JsonNode;
// ObjectMapper —— JSON 解析器，本类只用于保留的 parse 方法
import com.fasterxml.jackson.databind.ObjectMapper;
// RabbitPipelineClient —— RabbitMQ 客户端封装：startListening / take / ack 三步走
import com.lightrag.easygraph.client.RabbitPipelineClient;
// PipelineRun —— 运行记录实体，用来从库里补齐 ref_id / mode 等执行参数
import com.lightrag.easygraph.domain.PipelineRun;

// Logger —— SLF4J 日志门面
import org.slf4j.Logger;
// LoggerFactory —— 按类名创建 Logger
import org.slf4j.LoggerFactory;
// Value —— 从配置注入字段，可带缺省值
import org.springframework.beans.factory.annotation.Value;
// ApplicationReadyEvent —— 应用完全就绪后发布的事件，用它作为"起后台线程"的时机
import org.springframework.boot.context.event.ApplicationReadyEvent;
// EventListener —— 标注事件监听方法
import org.springframework.context.event.EventListener;
// Component —— 标记 Spring 组件，注册为单例 Bean
import org.springframework.stereotype.Component;

// List —— 启动自愈时批量查出的 running 记录
import java.util.List;
// Set —— 已被 broker 重投的 id 集合（当前恒为空集，保留扩展点）
import java.util.Set;

/**
 * 管线队列消费者。
 */
@Component
// 队列消费者本体：一个后台线程从 RabbitMQ 拉抽取任务，串行跑完再 ack
public class PipelineQueueWorker {

    // 日志句柄：worker 线程里的异常没有请求上下文，全靠它留痕
    private static final Logger log = LoggerFactory.getLogger(PipelineQueueWorker.class);

    /** 本 worker 消费的队列。 */
    // 队列名固定 extract：回答管线不进队列，所以这里只有抽取一个 KIND
    private static final String KIND = "extract";

    // 队列客户端：take 阻塞取消息，ack 告诉 broker 这条已经消费完
    private final RabbitPipelineClient queue;
    // 进度服务：任务开始/失败/结束时写 pipeline_run，前端轮询才有东西可看
    private final PipelineRunService runService;
    // 抽取编排器：拿到 runId 后由它跑完整条抽取链路
    private final ExtractPipeline extractPipeline;
    // JSON 解析器：留给保留方法 parse（当前队列里只放一个字符串 id）
    private final ObjectMapper json = new ObjectMapper();

    /** 开关：设为 false 可关掉队列消费（调试时用）。 */
    @Value("${easygraph.pipeline.worker-enabled:true}")
    // 配置开关：false 时既不连 broker 也不起线程，避免调试期间把队列任务吃掉
    private boolean workerEnabled;

    // 构造器注入：队列、进度服务、抽取编排器，都由 Spring 提供单例
    public PipelineQueueWorker(RabbitPipelineClient queue,
                               // 进度上报：把 worker 的执行状态写回 pipeline_run
                               PipelineRunService runService,
                               // 抽取编排器：真正执行"读文件 → 调 LightRAG → 打标签 → 建索引"
                               ExtractPipeline extractPipeline) {
        // 三个依赖都只赋值一次，消费循环里反复复用
        this.queue = queue;
        // 进度服务引用
        this.runService = runService;
        // 抽取编排器引用
        this.extractPipeline = extractPipeline;
    // 构造器结束：三个依赖都是无状态的单例，可被消费线程长期复用
    }

    /**
     * Spring 容器就绪后起消费线程。
     */
    @EventListener(ApplicationReadyEvent.class)
    // 启动钩子：ApplicationReadyEvent 触发时 DB 和 broker 连接都已就绪，适合拉起后台消费
    public void start() {
        // 开关关掉就彻底不动：不连 broker、不起线程，队列里的任务保持原样
        if (!workerEnabled) {
            // 打一条 warn 说明后台消费没起来，避免误以为任务丢了
            log.warn("[PipelineWorker] worker-enabled=false，队列消费未启动");
            // 直接结束，后面的监听器和线程都不创建
            return;
        // if 结束：开关打开时才会继续往下连 broker、起线程
        }
        // 打开 RabbitMQ 消费者：broker 会把未确认的消息重新投递过来，
        // 这一步必须在起 worker 线程之前 —— 否则重启后要重跑的任务没人接。
        // 开关关掉时不能开容器，否则消息会被消费掉却不执行。
        queue.startListening(KIND);

        // 壳侧只剩清理：把 DB 里的残留 running 记录判死。
        // （未确认消息的重投由 broker 负责，见 PipelineQueue.recoverInFlight 的说明）
        detectStaleRuns(Set.of());

        // 起一个专用线程跑消费循环：抽取很慢，不能占用启动线程
        Thread extract = new Thread(this::extractLoop, "pipeline-extract-worker");
        // 设为守护线程：JVM 退出时它跟着结束，不会拖住进程关闭
        extract.setDaemon(true);
        // 启动线程，进入 take 阻塞等消息
        extract.start();

        // 启动完成日志：确认 worker 名字，方便在 jstack / 日志里认线程
        log.info("[PipelineWorker] 启动完成：抽取 worker={}", extract.getName());
    // 方法结束：监听器已注册、自愈已跑完、后台线程已在等待消息
    }

    /**
     * 抽取任务消费循环。
     */
    private void extractLoop() {
        // 循环起来先打一条日志，确认消费线程真的在跑
        log.info("[PipelineWorker] 抽取 worker 开始监听队列");
        // 主循环：只要开关还开着就不断取任务，关掉开关后本轮结束自然退出
        while (workerEnabled) {
            // 先声明再赋值：take 可能正常返回也可能抛异常，作用域要覆盖到后面
            String runId;
            // 取消息单独 try：broker 抖动不能把整个消费线程带崩
            try {
                // 阻塞取一条消息（队列里只放 pipeline_run.id），没消息时等超时返回 null
                runId = queue.take(KIND);
            // 连接断开 / 反序列化失败等都在这里兜住
            } catch (Exception e) {
                // 记 warn 带堆栈，方便判断是 broker 不可用还是消息格式有问题
                log.warn("[PipelineWorker] take 异常，休眠 1s", e);
                // 退避 1 秒再重试，避免 broker 挂掉时把 CPU 打满
                sleep(1000);
                // 回到循环开头重新取，不执行任何任务
                continue;
            // catch 结束：take 异常已退避处理，线程继续存活
            }
            // 没有任务（take 超时返回 null）就回到循环继续等；超时不会当成错误处理
            if (runId == null) continue;

            // 执行任务同样单独 try：一条任务炸掉不能让 worker 线程退出
            try {
                // 真正干活：查记录 → 调抽取管线（内部会逐阶段上报进度）
                handleExtract(runId);
            // handleExtract 内部已兜底，这里只是最后一道保险
            } catch (Exception e) {
                // 记完整堆栈：走到这里说明兜底逻辑本身也出问题了
                log.error("[PipelineWorker] 抽取任务异常 runId={}", runId, e);
                // 把失败写进 pipeline_run，前端立刻能看到原因而不是一直转圈
                runService.fail(runId, e.getClass().getSimpleName() + ": " + e.getMessage());
            // finally 保证无论成败都会 ack
            } finally {
                // 无论成败都要 ack：失败已经写进 pipeline_run，留在"处理中"只会被反复重投
                queue.ack(KIND, runId);
            // finally 结束：无论成功、失败还是异常，这条消息都已从队列移除
            }
        // while 结束：workerEnabled 被置 false 后本轮循环退出
        }
        // 循环退出（开关被关掉）时留一条日志，便于确认是正常停机
        log.info("[PipelineWorker] 抽取 worker 退出");
    // 方法结束：消费线程的生命周期到此终结
    }

    /**
     * 执行一个抽取任务。
     *
     * 队列里只放 pipeline_run.id，其余参数从数据库读——
     * 这样队列是纯字符串，不会因为参数结构变化而出现"老任务格式对不上"的问题。
     * 代价是每次消费多一次 DB 查询，对低频抽取完全可以接受。
     */
    private void handleExtract(String runId) {
        // 队列里只有一个 id，ref_id / mode 等执行参数全靠这次查库拿到
        PipelineRun run = runService.get(runId);
        // 记录不存在（被清理 / 老消息）就跳过，不必为一条脏消息判失败
        if (run == null) {
            // 留 warn 便于排查脏消息是从哪来的
            log.warn("[PipelineWorker] runId={} 在 DB 里不存在，跳过", runId);
            // 直接返回，finally 里仍会 ack，这条消息不会反复重投
            return;
        // if 结束：记录存在时继续往下取执行参数
        }
        // topicFileId 存在 ref_id 里；trackId 由 topic_file.id 派生（老进度条用）
        String topicFileId = run.getRefId();
        // ref_id 为空说明入队时参数就错了，没有文件可抽，直接判失败
        if (topicFileId == null || topicFileId.isBlank()) {
            // 写失败原因，前端能看到"记录缺少 ref_id"
            runService.fail(runId, "记录缺少 ref_id（topic_file.id）");
            // 结束本任务，等 finally ack
            return;
        // if 结束：ref_id 合法时才会真正调用抽取编排器
        }
        // 重抽取必须先删旧文档：mode 是入队时写进库的，不能靠标题文案去猜。
        // 历史记录（mode 为空）按首次抽取处理——那时重抽取也确实没走队列。
        boolean deleteOldFirst = PipelineRunService.MODE_REEXTRACT.equals(run.getMode());
        // trackId 用 trk_ + 文件 id 前 16 位：兼容老进度条按 trackId 查进度的接口
        String trackId = "trk_" + topicFileId.substring(0, Math.min(16, topicFileId.length()));
        // 交给编排器同步执行：它逐阶段上报进度，异常由上层兜底
        extractPipeline.execute(runId, topicFileId, trackId, deleteOldFirst);
    // 方法结束：抽取已同步执行完，异常向上抛给消费循环的兜底分支
    }

    /**
     * 启动自愈：把 DB 里残留的 running 记录标成 failed。
     *
     * RabbitMQ 方案下这个方法的语义变了：早期 Redis List 时代它要区分
     * "刚从处理中搬回队列、马上会重跑"和"真的没人管了"两类；
     * 现在 broker 的重投不经过这个方法，所以参数 recovered 永远是空集 ——
     * 所有残留 running 都判死。判死后任务会出现在失败列表里让用户手动重抽，
     * 而重投的那条消息走的是另一条路（重新入队 → 重新消费），互不干扰。
     */
    private void detectStaleRuns(Set<String> recovered) {
        // 自愈失败不能影响启动，整体包一层 try
        try {
            // 一次最多捞 500 条 running：启动阶段够用，也避免大表查询拖慢启动
            List<PipelineRun> running = runService.list(null, "running", null, 500);
            // 计数只用于最后汇总打日志，避免逐条刷屏
            int fixed = 0;
            // 逐条判死：这些记录对应的进程已随重启消失，不可能再有线程推进它们
            for (PipelineRun r : running) {
                // 已被 broker 重投、马上会重跑的记录先放过，不当成僵死任务
                if (recovered.contains(r.getId())) continue;
                // 标成 failed 并写明原因，用户可以在失败列表里手动重抽
                runService.fail(r.getId(), "服务重启导致中断（残留 running 记录，可重新抽取）");
                // 累加已处理条数
                fixed++;
            // for 结束：所有残留 running 记录都已判死
            }
            // 有处理才打日志，0 条时不必刷一条无用 warn
            if (fixed > 0) {
                // 汇总条数便于判断上次是不是异常退出
                log.warn("[PipelineWorker] 启动自愈：{} 条残留 running 记录已标记为 failed", fixed);
            // if 结束：0 条时保持安静，避免每次正常重启都刷告警
            }
        // 自愈整体失败只 warn：服务照常启动，残留记录留给下次重启再清
        } catch (Exception e) {
            // 记录失败原因，排查时能看出是查询失败还是更新失败
            log.warn("[PipelineWorker] 启动自愈失败: {}", e.getMessage());
        // catch 结束：自愈失败不阻断启动
        }
    // 方法结束：残留记录清理完毕（或已降级为告警）
    }

    // sleep 工具：只在 take 异常后用来退避
    private void sleep(long ms) {
        // sleep 可能被中断（容器关闭时会打断该线程），必须单独处理
        try {
            // 阻塞当前 worker 线程指定毫秒
            Thread.sleep(ms);
        // 被中断时恢复中断标记，让上层循环有机会感知停机信号
        } catch (InterruptedException ie) {
            // 重新打上中断标记，避免中断信号被静默吞掉
            Thread.currentThread().interrupt();
        // catch 结束：中断标记已恢复，交由循环条件判断是否退出
        }
    // 方法结束：退避结束（正常或被中断）都会返回
    }

    /** 保留字段：后续若队列要携带更多参数（如优先级），在这里解析 JSON 载荷。 */
    @SuppressWarnings("unused")
    // 保留的 JSON 解析入口：将来队列载荷带优先级等额外字段时从这里读
    private JsonNode parse(String payload) {
        // 解析失败返回 null：调用方按"没有附加参数"处理
        try {
            // 把字符串载荷解析成 JSON 树
            return json.readTree(payload);
        // 非法 JSON 走这里
        } catch (Exception e) {
            // 返回 null 而不抛：保留方法不该给调用方增加异常处理负担
            return null;
        // catch 结束：非法 JSON 已转成 null
        }
    // 方法结束：返回 JSON 树或 null
    }
// 类结束：队列消费（手动 ack + 启动自愈）的全部逻辑到此收束
}
