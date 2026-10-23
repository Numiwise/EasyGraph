// 包声明：与 RabbitPipelineConfig 同包，二者共享交换机/队列名常量
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * RabbitPipelineClient —— 与 RabbitMQ（easygraph-rabbitmq）对话的胶水
 * ============================================================================
 *
 * 一句话：把待执行的管线任务交给 RabbitMQ，worker 手动确认后才算完成；
 *   worker 进程崩溃时未确认的消息由 broker 重新投递，任务不会丢。
 *
 * 为什么放在 client/ 层？
 *   这一层是"所有对外部中间件的访问"的唯一入口 —— MySQL / Neo4j / Qdrant /
 *   Redis / ES / LightRAG / LLM 各有一个 Client，RabbitMQ 作为壳引入的队列
 *   中间件，也该有同一个入口，而不是把连接代码塞进 pipeline 包里。
 *
 * 为什么用 RabbitMQ？
 *   抽取是"慢且贵"的任务（30 秒~2 分钟，吃 LLM 额度），要的核心性质是
 *   **可靠投递**：worker 中途挂了，正在跑的那个任务不能凭空消失。
 *   - 早期用 Redis List（LPUSH + RPOPLPUSH）要壳自己实现"处理中列表"和
 *     "启动时把处理中搬回队列"，中间还有一段"取走了但没记账"的窗口，
 *     壳自己写的重投逻辑很难做到严谨。
 *   - AMQP 的手动 ack 让 broker 天然保证"未确认的消息会被重新投递"，
 *     崩溃恢复是协议内建能力，不是壳的应用层代码。
 *   代价是引入一个中间件，所以用 RabbitMQ（任务分发语义）而不是
 *   Kafka（事件流语义）：这里的消息是一次性任务，不是要被多次消费的事件流。
 *   Redis 本身保留：图缓存 + 占用锁，与队列职责解耦。
 *
 * 队列拓扑（每个 kind 一个队列，durable + 消息持久化）：
 *   exchange    easygraph.pipeline（direct，durable）
 *   queue       easygraph.pipeline.{kind}     —— 如 easygraph.pipeline.extract
 *   routing key kind
 *   消息体      pipeline_run.id（纯字符串；参数从 DB 读，避免老任务格式不兼容）
 *   （拓扑的 @Bean 定义见 RabbitPipelineConfig）
 *
 * 可靠性（at-least-once）：
 *   消费者容器开 MANUAL ack 模式。消息交给壳处理之前不算确认，
 *   壳调 ack() 才向 broker 确认；进程若在执行中崩溃，broker 发现连接断开
 *   且消息未确认，会重新投递给其它消费者。
 *   代价是极端情况下同一任务可能被执行两次，抽取本身按 doc 覆盖写，
 *   重复执行结果一致（幂等）。
 *
 * 背压：
 *   队列声明带 x-max-length + overflow: reject-publish，达到上限后 broker
 *   拒绝新消息，submit() 捕获并返回 false，调用方据此回"队列已满"（HTTP 503）。
 *
 * ============================================================================
 */

// Channel：AMQP 的信道抽象，basicAck 必须发在和消费时同一个 Channel 上
import com.rabbitmq.client.Channel;
// Logger：SLF4J 日志门面，入队/ack/启停都按类名打点
import org.slf4j.Logger;
// LoggerFactory：按类名创建日志句柄
import org.slf4j.LoggerFactory;
// AmqpException：Spring AMQP 的统一异常，队列满（reject-publish）等 broker 拒绝都抛它
import org.springframework.amqp.AmqpException;
// Message：AMQP 消息本体，包含 body 与 deliveryTag 等属性
import org.springframework.amqp.core.Message;
// MessageDeliveryMode：消息投递模式枚举，PERSISTENT 让消息落盘、broker 重启后仍存在
import org.springframework.amqp.core.MessageDeliveryMode;
// MessagePostProcessor：发送前的消息加工回调，用来设置持久化标记与 messageId
// 注意：该类在 spring-amqp 的 core 包（不是 rabbit.core），写错包编译期会找不到符号
import org.springframework.amqp.core.MessagePostProcessor;
// RabbitListener：声明式消费者注解，容器按配置把消息回调到被标注的方法
import org.springframework.amqp.rabbit.annotation.RabbitListener;
// ConnectionFactory：底层连接工厂，ping() 用它开连接探活
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
// RabbitAdmin：broker 管理操作入口（查队列属性、purge 队列），不走业务收发
import org.springframework.amqp.rabbit.core.RabbitAdmin;
// RabbitTemplate：生产者模板，convertAndSend 把消息发到交换机
import org.springframework.amqp.rabbit.core.RabbitTemplate;
// RabbitListenerEndpointRegistry：监听容器注册表，按 id 找到容器并显式启停
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
// Value：从配置注入队列上限
import org.springframework.beans.factory.annotation.Value;
// Component：注册为 Spring 单例 bean
import org.springframework.stereotype.Component;

// IOException：basicAck 走网络，连接断开时抛它
import java.io.IOException;
// StandardCharsets：显式指定 UTF-8，避免平台默认编码导致中文 runId 乱码
import java.nio.charset.StandardCharsets;
// LinkedHashMap：保持 KINDS 声明顺序，前端表格顺序才稳定
import java.util.LinkedHashMap;
// List：KINDS 常量与接口参数使用
import java.util.List;
// Map：inFlight 表与 sizes() 返回值类型
import java.util.Map;
// Properties：RabbitAdmin 查询队列属性返回的对象
import java.util.Properties;
// Set：recoverInFlight 返回值类型
import java.util.Set;
// ConcurrentHashMap：inFlight 需被消费者线程与 HTTP 线程并发读写
import java.util.concurrent.ConcurrentHashMap;
// Condition：配合 ReentrantLock 做"等待新消息"的条件变量
import java.util.concurrent.locks.Condition;
// ReentrantLock：take() 中"检查 inFlight + 等待"的互斥锁
import java.util.concurrent.locks.ReentrantLock;

/**
 * 抽取管线任务队列（RabbitMQ）。
 *
 * 同时承担两个角色，因为调用方（PipelineController / UploadController /
 * DocController / PipelineQueueWorker）只想面对一个队列抽象：
 *   1. 生产者侧 —— submit() 投递任务（被 HTTP 线程调）
 *   2. 消费者侧 —— take() / ack() 手动确认消费（被 worker 线程调）
 * 生产者用 RabbitTemplate，消费者用 @RabbitListener 容器，
 * 这样"手动 ack"和"崩溃重投"都在壳的掌控之内。
 */
@Component
// 注册成 Spring 单例 Bean：生产者和消费者必须共用同一份 inFlight 表，才能按 runId 找回 ack 凭据
public class RabbitPipelineClient {

    // 本类日志句柄：入队、被拒、ack 失败、启停都从这里输出，排障时按类名过滤
    private static final Logger log = LoggerFactory.getLogger(RabbitPipelineClient.class);

    /** 真实存在消费者的队列。目前只有抽取（回答走 HTTP 线程同步执行，见 AnswerPipeline）。 */
    public static final List<String> KINDS = List.of("extract");

    /** 交换机名（direct）。 */
    static final String EXCHANGE = "easygraph.pipeline";

    /** 队列名前缀。 */
    static final String QUEUE_PREFIX = "easygraph.pipeline.";

    /** 消费者在注册表里的 id（用于按 id 找到容器并显式启停）。 */
    static final String LISTENER_ID = "pipelineExtractListener";

    // 生产者用的模板：封装连接、序列化、confirm 回调，submit() 靠它把消息发到交换机
    private final RabbitTemplate rabbit;
    // 运维工具：查队列消息数、purge 队列，都是对 broker 的管理操作而不是业务收发
    private final RabbitAdmin rabbitAdmin;
    // 监听容器注册表：按 LISTENER_ID 找到消费者容器，用于显式 start/stop
    private final RabbitListenerEndpointRegistry listenerRegistry;
    // 连接工厂：ping() 直接开连接探活，也是监听容器的底层连接来源
    private final ConnectionFactory connectionFactory;

    /**
     * 队列最大长度。达到上限后 broker 拒绝新消息，submit() 返回 false。
     * 与 RabbitPipelineConfig 读的是同一个配置键。
     */
    @Value("${easygraph.pipeline.max-queue-size:1000}")
    // 注入的队列上限：配置缺失时用 1000 兜底，实际生效的仍是 Config 里声明队列时的那个值
    private int maxQueueSize;

    /**
     * 已取出但尚未 ack 的任务：runId → Delivery（含 Channel 和 deliveryTag）。
     *
     * 为什么需要这张表：worker 是"take 取走 → 干活 → ack"两段式，
     * ack 时手里只有 runId，必须能反查到 Channel 和 deliveryTag。
     * prefetch=1 决定它最多只有 1 条，用并发表是为了让 /api/pipeline/queue
     * 的读数不会与消费者线程打架。
     */
    private final Map<String, Delivery> inFlight = new ConcurrentHashMap<>();

    /**
     * 取任务时的互斥锁。
     * take() 由 worker 单线程调用，这里做"取出与等待"的互斥；
     * ack() 不抢这把锁（它只需要 Channel，不需要阻塞等待）。
     */
    private final ReentrantLock takeLock = new ReentrantLock();

    /** 等待新消息的条件（配合 takeLock）。 */
    private final Condition hasMessage = takeLock.newCondition();

    /**
     * 构造器注入：四个依赖都由 Spring 提前建好（连接工厂、模板、Admin、注册表）。
     * 其中模板与连接工厂必须来自同一套 Rabbit 配置，否则主机会对不上。
     */
    public RabbitPipelineClient(RabbitTemplate rabbit,
                                // 生产者模板：submit() 发消息唯一入口
                                RabbitAdmin rabbitAdmin,
                                // 管理端：size()/clear() 用它访问 broker 的管理接口
                                RabbitListenerEndpointRegistry listenerRegistry,
                                // 监听注册表：startListening()/stopListening() 按 id 取容器
                                ConnectionFactory connectionFactory) {
        // 存起来供 submit() 发送使用，final 保证之后不会被替换
        this.rabbit = rabbit;
        // 存起来供 size()/clear() 查询与清空队列
        this.rabbitAdmin = rabbitAdmin;
        // 存起来供启停消费者容器（worker 开关控制）
        this.listenerRegistry = listenerRegistry;
        // 存起来供 ping() 探活，也用于确认 broker 地址
        this.connectionFactory = connectionFactory;
    // 构造器结束
    }

    // ========================================================================
    // 一、拓扑说明（交换机/队列/绑定/监听容器见 RabbitPipelineConfig）
    // ========================================================================

    /**
     * 本类只管"队列的用法"；交换机/队列/绑定/监听容器这些拓扑定义在
     * {@link RabbitPipelineConfig} 里。两边共用同一组名字常量：
     *   交换机 easygraph.pipeline，队列 easygraph.pipeline.{kind}，
     *   routing key = kind，消费者容器 id = pipelineExtractListener。
     */

    // ========================================================================
    // 二、生产者侧：submit
    // ========================================================================

    /**
     * 投递一个任务。
     *
     * @param kind  管线类型
     * @param runId pipeline_run.id
     * @return true = 已入队；false = 队列已满或 RabbitMQ 不可用
     */
    public boolean submit(String kind, String runId) {
        // 没有 runId 就不知道要跑哪条任务，直接按入队失败返回
        if (runId == null) return false;
        // 消息后处理器：发送前最后一次加工消息，这里用来打持久化标记和消息 id
        MessagePostProcessor pmp = m -> {
            // 持久化消息：broker 重启后队列里的任务还在（配 durable 队列才有意义）
            m.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            // 把 runId 也写进消息 id：排查积压时能直接对上是哪条 pipeline_run
            m.getMessageProperties().setMessageId(runId);
            // 返回加工后的消息，RabbitTemplate 用它真正发送
            return m;
        // lambda 体结束，MessagePostProcessor 实例组装完成
        };
        // 发送可能因 broker 不可用或队列满而失败，用 try 包住转成 boolean 结果
        try {
            // 发到 direct 交换机：routing key 用 kind，broker 据此路由到 easygraph.pipeline.{kind} 队列
            rabbit.convertAndSend(EXCHANGE, kind, runId, pmp);
            // 入队成功打一条 info，便于把 HTTP 请求与后续抽取日志串起来
            log.info("[RabbitPipelineClient] 入队 kind={} runId={}", kind, runId);
            // true = 消息已交给 broker（不代表已被消费）
            return true;
        // broker 主动拒绝（队列超长、交换机不存在等）抛 AmqpException
        } catch (AmqpException e) {
            // 队列满（x-max-length + reject-publish）会走到这里
            log.warn("[RabbitPipelineClient] submit 被拒 kind={} runId={}: {}", kind, runId, e.getMessage());
            // 返回 false，调用方据此给前端回"队列已满"
            return false;
        // 其余异常（连接断开、序列化失败等）也按失败处理，不让 HTTP 线程抛 500
        } catch (Exception e) {
            // 打 warn 留证据：这类失败通常是 broker 临时不可用
            log.warn("[RabbitPipelineClient] submit 失败 kind={} runId={}: {}", kind, runId, e.getMessage());
            // 统一返回 false，由调用方决定要不要重试
            return false;
        // catch 块结束
        }
    // submit 方法结束
    }

    // ========================================================================
    // 三、消费者侧：take / ack
    // ========================================================================

    /**
     * RabbitMQ 推来消息的入口（由监听容器线程调用）。
     *
     * 与 Redis 版最大的区别：那边是 worker 主动 BRPOPLPUSH 去"取"，
     * 这里是 broker 把消息推进来，壳再转交 worker。
     * 为了不改变调用方（PipelineQueueWorker）的写法，
     * 这里把消息挂到 inFlight，然后唤醒正在 take() 等待的线程。
     *
     * autoStartup=false：容器由 {@link #startListening} 显式启动，
     * 这样 worker 关掉时消息会安静躺在队列里，而不是被悄悄消费掉却不执行。
     */
    @RabbitListener(id = LISTENER_ID,
            // 队列用 SpEL 取 Bean 名：跟 Config 里声明的队列是同一个对象，改名不会和监听脱节
            queues = "#{pipelineQueueExtract.name}",
            // 用专门配置的容器工厂：里面开了手动 ack、prefetch=1，普通工厂不满足这两个前提
            containerFactory = "pipelineListenerContainerFactory",
            // 启动时不自动拉起监听：由 startListening() 按 worker 开关决定何时开始消费
            autoStartup = "false")
    // broker 推来一条抽取任务时由容器线程回调：这里只做转交，不做真正的抽取
    public void receiveExtract(Message message, Channel channel) {
        // 消息体就是 pipeline_run.id 纯字符串，按 UTF-8 还原，编码不一致会拿到乱码 id
        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        // 取 deliveryTag：ack 时必须原样带回，否则会确认错消息
        long tag = message.getMessageProperties().getDeliveryTag();
        // 把消息挂进 inFlight 并唤醒 take() 等着的 worker 线程
        offer(payload, channel, tag);
    // receiveExtract 方法结束
    }

    /**
     * 阻塞取一个任务（直到有消息或线程被中断）。
     *
     * 取出后**不 ack**，任务挂在 inFlight 里等 worker 调 {@link #ack} 确认。
     *
     * @param kind 管线类型（当前只有 extract；保留参数是为兼容调用方）
     * @return pipeline_run.id；线程被中断返回 null
     */
    public String take(String kind) {
        // 先拿锁：inFlight 的检查与等待必须和 offer() 的写入互斥，否则会漏掉唤醒
        takeLock.lock();
        // try/finally 保证异常时也解锁，否则 worker 线程以后再也拿不到任务
        try {
            // 没有待处理消息就一直等：worker 是常驻线程，空转会空耗 CPU
            while (inFlight.isEmpty()) {
                // 等待可能被中断（应用停机），所以要单独接 InterruptedException
                try {
                    // await() 释放锁并挂起，直到 offer() 调 signalAll() 或线程被中断
                    hasMessage.await();
                // 线程被中断：说明应用要停了，不能再阻塞下去
                } catch (InterruptedException ie) {
                    // 重新打上中断标记，让上层循环也能看到"该退出了"
                    Thread.currentThread().interrupt();
                    // 返回 null 表示"这轮没取到任务"，worker 据此退出循环
                    return null;
                // catch 块结束
                }
            // while 等待循环结束：此时 inFlight 里至少有一条消息
            }
            // prefetch=1 保证同一时刻只有一条未确认消息，直接取队首
            return inFlight.keySet().iterator().next();
        // 无论正常返回还是抛异常都要解锁
        } finally {
            // 释放锁：否则下一次 take() 会永久阻塞
            takeLock.unlock();
        // finally 块结束
        }
    // take 方法结束
    }

    /**
     * 确认任务已完成，通知 broker 删除这条消息。
     *
     * @return true = 确认成功；false = 没有这条记录（已确认或从未取出）
     */
    public boolean ack(String kind, String runId) {
        // 没有 runId 就找不到对应的 deliveryTag，只能按失败返回
        if (runId == null) return false;
        // 从 inFlight 里摘掉这条：remove 同时完成"查凭据"和"标记已确认"两件事
        Delivery d = inFlight.remove(runId);
        // 摘不到说明之前已经 ack 过（或压根没 take 过），重复 ack 是无意义的
        if (d == null) {
            // 打 warn 而不是抛异常：重复确认属于可容忍的边界情况
            log.warn("[RabbitPipelineClient] ack 时找不到 runId={}（可能已确认）", runId);
            // 返回 false 让调用方知道这次确认没生效
            return false;
        // 找不到记录的分支结束
        }
        // ack 走网络，连接断开会抛 IOException
        try {
            // 向 broker 确认：第二个参数 false 表示只确认这一条，不是批量确认
            d.channel().basicAck(d.tag(), false);
            // 确认成功，broker 才会真正删除这条消息
            return true;
        // 连接断了：消息仍在 broker 手里，会被重新投递
        } catch (IOException e) {
            // ack 失败意味着连接已断：broker 会重投这条消息，
            // 这正是 at-least-once 想要的（重复执行对抽取是幂等的）
            log.warn("[RabbitPipelineClient] ack 失败 runId={}（broker 将会重投）: {}", runId, e.getMessage());
            // 返回 false：这条任务会在别的消费者或重连后重新跑一遍
            return false;
        // catch 块结束
        }
    // ack 方法结束
    }

    /** 把 broker 推来的消息挂起来并唤醒等待的 worker。 */
    private void offer(String payload, Channel channel, long tag) {
        // 空消息（或只有空白）说明发送端有问题：它跑不了任何任务，不能交给 worker
        if (payload == null || payload.isBlank()) {
            // 空消息直接确认掉，别让它卡在队列里
            try {
                // 立刻 ack：这条消息永远等不到 worker 处理，留在 broker 里只会被反复投递
                channel.basicAck(tag, false);
            // ack 也可能因连接断开而失败
            } catch (IOException ignored) {
                // 连接断了就断了，broker 会重投
            // catch 块结束
            }
            // 不做后续登记，直接结束（这条消息的使命到此为止）
            return;
        // 空消息分支结束
        }
        // 加锁：后面要改 inFlight 并唤醒等待者，必须和 take() 的检查互斥
        takeLock.lock();
        // try/finally 保证任何情况下都解锁
        try {
            // 记下 runId → (Channel, deliveryTag)：ack 时只有 runId，靠这张表反查凭据
            inFlight.put(payload, new Delivery(channel, tag));
            // 唤醒所有在 await() 上挂着的 take() 线程：有新任务了，别睡了
            hasMessage.signalAll();
        // 无论成功与否都解锁，避免 worker 永久阻塞
        } finally {
            // 释放锁
            takeLock.unlock();
        // finally 块结束
        }
    // offer 方法结束
    }

    // ========================================================================
    // 四、启动恢复（RabbitMQ 下由 broker 负责）
    // ========================================================================

    /**
     * 启动自愈：RabbitMQ 方案下**不需要壳自己重投**。
     *
     * 原因：未确认的消息在连接断开时会被 broker 自动重新投递，
     * 崩溃恢复是 AMQP 的内建行为。早期 Redis List 方案里那个"把处理中列表
     * 搬回队列"的逻辑在这里是多余的。
     *
     * 保留这个方法（返回空集合）是为了不改调用方 PipelineQueueWorker 的写法；
     * 它拿这个返回值去判断"哪些任务马上会重跑"，空集意味着"没有"，
     * 于是 DB 里的 running 残留全部按僵尸处理 —— 这与 RabbitMQ 的语义一致：
     * 重启后重投的任务走"重新入队 → 重新消费"，不是"原地继续"。
     *
     * @return 永远是空集合（无历史遗留任务需要壳插手）
     */
    public Set<String> recoverInFlight(String kind) {
        // 留一条日志说明"这一版没有壳侧恢复动作"，免得运维以为是漏实现
        log.info("[RabbitPipelineClient] {} 依赖 broker 重投未确认消息，壳不做额外恢复", kind);
        // 返回空集：调用方据此把所有 running 残留当僵尸任务处理
        return Set.of();
    // recoverInFlight 方法结束
    }

    // ========================================================================
    // 五、启停
    // ========================================================================

    /**
     * 启动消费者（幂等）。
     *
     * worker 开关关掉时不要调它 —— 那样消息会被消费掉却不执行。
     */
    public synchronized void startListening(String kind) {
        // 按固定 id 从注册表找容器：容器是 Config 里用 @Bean 声明的，Spring 启动时已注册
        var container = listenerRegistry.getListenerContainer(LISTENER_ID);
        // 找不到说明 Config 没生效（或 id 改过），这时启动无从谈起
        if (container == null) {
            // 打 warn 提醒：worker 会一直取不到任务，看起来像"消息不消费"
            log.warn("[RabbitPipelineClient] 找不到消费者容器 {}，跳过启动", LISTENER_ID);
            // 直接返回，不抛异常（幂等方法不能因重复调用炸掉）
            return;
        // 容器缺失分支结束
        }
        // 已经在跑就不重复 start：容器内部状态机对重复 start 不友好
        if (!container.isRunning()) {
            // 真正启动：容器开始向 broker 拉消息，收到后回调 receiveExtract()
            container.start();
            // 记录启动成功，带上 kind 与队列名，方便确认监听的是哪个队列
            log.info("[RabbitPipelineClient] 消费者已启动 kind={} queue={}", kind, queueName(kind));
        // 未运行判断结束
        }
    // startListening 方法结束
    }

    /** 停止消费者（幂等）。已取出未 ack 的消息会随连接断开被 broker 重投。 */
    public synchronized void stopListening() {
        // 同样按 id 找容器：找不到或已停都说明无事可做
        var container = listenerRegistry.getListenerContainer(LISTENER_ID);
        // 只有容器存在且正在跑时才需要停
        if (container != null && container.isRunning()) {
            // 停容器会关闭消费通道：未 ack 的消息随之回到 ready 状态
            container.stop();
            // 记录一句，提醒此时可能有任务已被重新投递
            log.info("[RabbitPipelineClient] 消费者已停止（未确认消息将由 broker 重投）");
        // 运行状态判断结束
        }
    // stopListening 方法结束
    }

    // ========================================================================
    // 六、观测 / 运维
    // ========================================================================

    /**
     * 探活：开一个 channel 跟 broker 打个照面。
     *
     * 与 Neo4jHealthIndicator 同款职责 —— 让 /api/health/components
     * 能一眼看出"队列中间件挂了"，而不是等上传文档时才发现 submit 一直返回 false。
     */
    public boolean ping() {
        // 探活可能因网络/鉴权失败抛异常，用 try 包住转成 boolean
        try {
            // 开一条连接再开一个 channel：能走通说明 broker 可达且账号可用
            connectionFactory.createConnection().createChannel(true);
            // 没有抛出异常即视为健康
            return true;
        // 连不上 / 认证失败都会落到这里
        } catch (Exception e) {
            // 只在 debug 级别打：健康检查会被频繁调用，warn 会刷屏
            log.debug("[RabbitPipelineClient] ping 失败: {}", e.getMessage());
            // 返回 false，让健康面板显示"队列中间件异常"
            return false;
        // catch 块结束
        }
    // ping 方法结束
    }

    /**
     * 待执行队列长度（积压多少个任务）。
     *
     * RabbitMQ 没有 Redis 那种 O(1) 的 LLEN。这里用 RabbitAdmin 的 passive
     * declare：只向 broker 查询、不创建队列，结果里带消息条数。
     * 查询失败（队列不存在 / broker 未就绪）返回 0，不影响页面展示。
     */
    public long size(String kind) {
        // 查询 broker 可能失败（队列不存在、broker 未起），失败按 0 处理不影响页面
        try {
            // passive 查询队列属性：只读不建，返回的 Properties 里带消息条数
            Properties props = rabbitAdmin.getQueueProperties(queueName(kind));
            // 队列不存在时可能拿到 null，此时没有积压可报
            if (props == null) return 0L;
            // 取消息条数字段，底层实际是 Long/Integer，统一按 Number 处理
            Object count = props.get("QUEUE_MESSAGE_COUNT");
            // 是数字就转 long，不是就按 0（例如 broker 没返回该字段）
            return count instanceof Number n ? n.longValue() : 0L;
        // broker 抛错（队列不存在、连接断开）都走这里
        } catch (AmqpException e) {
            // 队列不存在时 passive declare 会抛 404；broker 未起来也会连不上
            log.debug("[RabbitPipelineClient] size 查询失败 kind={}: {}", kind, e.getMessage());
            // 返 0 让前端显示"无积压"，而不是整页报错
            return 0L;
        // catch 块结束
        }
    // size 方法结束
    }

    /**
     * "处理中"任务数。
     *
     * 语义与 Redis 版不同：那边是"处理中列表的长度"，这边是"本进程已取出
     * 但还没 ack 的数量"。正常应为 0 或 1（prefetch=1 + 单 worker）；
     * 长期大于 0 说明 worker 卡住了。
     */
    public long processingSize(String kind) {
        // 只统计本进程"已取出未 ack"的条数：broker 侧的未确认数这里看不到
        return inFlight.size();
    // processingSize 方法结束
    }

    /**
     * 各管线的队列长度，供 /api/pipeline/queue 返回。
     */
    public Map<String, Long> sizes() {
        // LinkedHashMap 保持 KINDS 的声明顺序，前端表格顺序才稳定
        Map<String, Long> m = new LinkedHashMap<>();
        // 逐个管线查一次队列长度（每个 kind 一个队列）
        for (String kind : KINDS) {
            // 单个管线查询失败会在 size() 内部吞掉并返回 0，不会中断整个循环
            m.put(kind, size(kind));
        // 管线遍历结束
        }
        // 返回 {kind: 积压数}，交给 /api/pipeline/queue 直接序列化
        return m;
    // sizes 方法结束
    }

    /**
     * 各管线"处理中"任务数。
     */
    public Map<String, Long> processingSizes() {
        // 同样用 LinkedHashMap 保证返回顺序与 KINDS 一致
        Map<String, Long> m = new LinkedHashMap<>();
        // 逐个管线统计本进程未 ack 的任务数
        for (String kind : KINDS) {
            // 当前实现各 kind 共用同一张 inFlight，数值会相同
            m.put(kind, processingSize(kind));
        // 管线遍历结束
        }
        // 返回 {kind: 处理中条数}
        return m;
    // processingSizes 方法结束
    }

    /**
     * 清空某条管线的待执行任务（运维用：卡住了要重置）。
     *
     * 只 purge 待执行消息；正在跑的（未确认）仍会走完并 ack。
     */
    public void clear(String kind) {
        // purge 是破坏性操作，失败也不能让运维接口 500，所以整段兜住
        try {
            // 第二个参数 false = 不等待 broker 回执，直接发命令清空 ready 消息
            rabbitAdmin.purgeQueue(queueName(kind), false);
            // 用 warn 级别记录：清队列属于人为干预，需要留痕
            log.warn("[RabbitPipelineClient] 已清空 {} 队列", queueName(kind));
        // broker 不可达或队列不存在时抛异常
        } catch (Exception e) {
            // 打 warn 但不向上抛：调用方只关心"尽力清空"的结果
            log.warn("[RabbitPipelineClient] clear {} 失败: {}", kind, e.getMessage());
        // catch 块结束
        }
    // clear 方法结束
    }

    // ========================================================================
    // 七、兼容旧调用方的只读访问器
    // ========================================================================

    /** 队列名（kind → easygraph.pipeline.{kind}）。 */
    public String key(String kind) {
        // 旧调用方把"队列 key"当参数传：这里直接给真实队列名，语义等价
        return queueName(kind);
    // key 方法结束
    }

    /**
     * "处理中"列表 key。
     *
     * RabbitMQ 没有独立的处理中列表（未确认消息由 broker 持有），
     * 这个方法保留只为兼容旧调用方，返回一个可读的标识而非真实 key。
     */
    public String processingKey(String kind) {
        // 拼一个带 :unacked 后缀的可读标识，只为兼容旧调用方（不存在对应实体 key）
        return queueName(kind) + ":unacked";
    // processingKey 方法结束
    }

    /**
     * 内部使用的队列名：kind 传进来，返回 broker 上真实存在的队列名。
     */
    private String queueName(String kind) {
        // 统一走 queueNameOf，保证只在一处拼前缀
        return queueNameOf(kind);
    // queueName 方法结束
    }

    /** 队列名拼接（同包内 RabbitPipelineConfig 声明队列时要用）。 */
    static String queueNameOf(String kind) {
        // 常量前缀 + kind：Config 声明队列与这里查队列用同一套拼法，才能对上同一个队列
        return QUEUE_PREFIX + kind;
    // queueNameOf 方法结束
    }

    /**
     * 一条待确认的消息。
     *
     * @param channel 取它出来时的 Channel（ack 必须用同一个）
     * @param tag     deliveryTag
     */
    private record Delivery(Channel channel, long tag) {
    // record 体结束（只承载 channel 与 tag 两个字段）
    }
// 类体结束
}