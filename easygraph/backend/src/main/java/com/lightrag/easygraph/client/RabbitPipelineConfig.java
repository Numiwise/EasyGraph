// 包声明：与 RabbitPipelineClient 同包，方便直接引用其队列名/交换机名常量，保证拓扑与投递方一致
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * RabbitPipelineConfig —— 抽取管线的 RabbitMQ 拓扑（交换机/队列/绑定/监听容器）
 * ============================================================================
 *
 * 为什么单独一个配置类，不写在 RabbitPipelineClient 里？
 *   RabbitPipelineClient 是"队列的用法"（submit/take/ack），这些 @Bean 是
 *   "队列的拓扑"。混在一起，读代码时分不清哪个方法是给调用方用的、
 *   哪个是给 Spring 装配用的。
 *   而且拓扑里的队列名要和 RabbitPipelineClient 里的常量对得上，
 *   分开后那份对应关系就由本类直接引用那边的常量，不必靠注释维持。
 *
 * 拓扑（每个 kind 一个队列）：
 *   exchange    easygraph.pipeline（direct，durable）
 *   queue       easygraph.pipeline.extract
 *   routing key extract
 *
 * 可靠性靠两件事：
 *   1. 队列 durable + 消息 PERSISTENT —— broker 重启后任务还在
 *   2. 监听容器 MANUAL ack + prefetch=1 —— 未确认的消息会被 broker 重投
 *
 * ============================================================================
 */

// Logger：SLF4J 日志门面，本类只用它打印拓扑就绪信息
import org.slf4j.Logger;
// LoggerFactory：按类名创建日志句柄，启动时输出拓扑声明结果
import org.slf4j.LoggerFactory;
// AcknowledgeMode：监听容器的 ack 模式枚举，MANUAL 表示由业务代码显式 basicAck，不 ack 就会被重投
import org.springframework.amqp.core.AcknowledgeMode;
// Binding：交换机与队列之间的绑定关系对象，决定 routing key 如何路由消息
import org.springframework.amqp.core.Binding;
// BindingBuilder：Binding 的链式构造器，bind(queue).to(exchange).with(routingKey) 一行写完
import org.springframework.amqp.core.BindingBuilder;
// DirectExchange：direct 类型交换机，按 routing key 精确匹配投递，适合"一类任务一个队列"
import org.springframework.amqp.core.DirectExchange;
// Queue：队列声明对象，携带名字、durable、x-max-length 等参数交给 broker 建队列
import org.springframework.amqp.core.Queue;
// QueueBuilder：Queue 的链式构造器，durable() 起步再 withArgument() 追加参数
import org.springframework.amqp.core.QueueBuilder;
// SimpleRabbitListenerContainerFactory：为 @RabbitListener 批量生产监听容器的工厂，ack 模式/prefetch 在这里统一配置
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
// ConnectionFactory：Spring AMQP 的连接工厂（底层是 RabbitMQ 的 Connection/Channel 池），所有声明与消费都靠它连 broker
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
// Value：把 application.yml 的配置项注入字段，队列上限走配置便于按环境调整
import org.springframework.beans.factory.annotation.Value;
// Bean：标记方法返回值注册成 Spring 容器里的 bean，启动时由 RabbitAdmin 拿来声明拓扑
import org.springframework.context.annotation.Bean;
// Configuration：声明这是配置类，Spring 会解析其中所有 @Bean 方法
import org.springframework.context.annotation.Configuration;

/**
 * 抽取管线的 RabbitMQ 拓扑声明。
 *
 * 与 {@link RabbitPipelineClient} 同在 client 包：交换机/队列这些"与外部
 * 中间件打交道"的定义也属于这一层，业务包（pipeline / service / controller）
 * 只该看见 RabbitPipelineClient。
 */
@Configuration
// 只声明"中间件长什么样"，不做任何业务：队列名/交换机名都引用 RabbitPipelineClient 的常量，避免两处各写一份
class RabbitPipelineConfig {

    // 日志句柄：队列声明结果在这里输出，启动时能确认拓扑到底建没建
    private static final Logger log = LoggerFactory.getLogger(RabbitPipelineConfig.class);

    /**
     * 队列长度上限。达到上限后 broker 拒绝新投递，submit() 捕获后返回 false，
     * 调用方据此回"队列已满"（HTTP 503）。
     * 与 RabbitPipelineClient 读的是同一个配置键，这里只用于声明队列参数。
     */
    @Value("${easygraph.pipeline.max-queue-size:1000}")
    // 队列容量上限：任务堆积超过这个数就拒绝新投递，防止内存和磁盘被无限增长的积压拖垮
    private int maxQueueSize;

    /** 声明 direct 交换机（durable）。 */
    @Bean
    // 交换机名取自 RabbitPipelineClient 常量，保证"声明方"与"投递方"永远指同一个交换机
    public DirectExchange pipelineExchange() {
        // direct 类型：按 routing key 精确投递；durable=true 让 broker 重启后交换机还在，false 表示不自动删除
        return new DirectExchange(RabbitPipelineClient.EXCHANGE, true, false);
    // pipelineExchange 方法结束
    }

    /**
     * 声明抽取队列（durable + 长度上限）。
     *
     * x-max-length + overflow: reject-publish 就是背压：队列满时 broker 直接
     * 拒绝 publish，submit() 捕获后返回 false，与调用方的"队列已满"处理一致。
     * 不设 TTL：抽取任务没有"过期"概念，宁可重跑也不该静默丢弃。
     */
    @Bean
    // 建队列 Bean：Spring 启动时把它交给 RabbitAdmin 去 broker 上真正声明（已存在则只校验参数）
    public Queue pipelineQueueExtract() {
        // 从 durable 开始构建：Broker 重启后队列仍在，里面的任务不会凭空消失
        Queue q = QueueBuilder.durable(RabbitPipelineClient.queueNameOf("extract"))
                // 长度上限：配合下面的 overflow 策略形成背压
                .withArgument("x-max-length", maxQueueSize)
                // 满了之后 reject-publish：直接拒收新消息，而不是丢弃队列头部的旧任务
                .withArgument("x-overflow", "reject-publish")
                // 参数装配完成，生成不可变的 Queue 对象
                .build();
        // 打印队列名与上限：启动日志能直接看到背压阈值，压测时不用翻配置
        log.info("[RabbitPipelineConfig] 队列就绪 {}（上限 {} 条，满时拒绝新投递）",
                // 回显实际队列名，确认和 RabbitPipelineClient 用的是同一个
                q.getName(), maxQueueSize);
        // 交给 Spring 管理，RabbitAdmin 会据此在 broker 上声明队列
        return q;
    // pipelineQueueExtract 方法结束
    }

    /** 把队列绑到交换机（routing key = kind）。 */
    @Bean
    // 绑定关系：交换机收到 routing key=extract 的消息，就投到这个队列
    public Binding pipelineBindingExtract(Queue pipelineQueueExtract, DirectExchange pipelineExchange) {
        // 队列绑交换机 + 指定 routing key，投递时 key 对不上就会被交换机丢弃
        return BindingBuilder.bind(pipelineQueueExtract).to(pipelineExchange).with("extract");
    // pipelineBindingExtract 方法结束
    }

    /**
     * 显式装配 RabbitAdmin。
     *
     * 为什么要手动装：
     *   Spring Boot 的 RabbitAutoConfiguration 会自动装配 RabbitAdmin，
     *   但条件链里卡了 `@ConditionalOnSingleCandidate(ConnectionFactory.class)` 等条件。
     *   在某些 docker compose 启停顺序下（rabbit 健康检查刚绿的那一刻 SpringBoot 立刻装配，
     *   连接池还没准备稳）Spring 偶尔会把 ConnectionFactory 标成"非单候选"，
     *   导致 RabbitAdmin 没被自动装。
     *   RabbitPipelineClient 构造器又要 RabbitAdmin，启动直接 UnsatisfiedDependencyException
     *   → "No qualifying bean of type 'org.springframework.amqp.rabbit.core.RabbitAdmin'"。
     *
     *   显式 @Bean 用构造器注入 ConnectionFactory，不依赖 @ConditionalOnSingleCandidate，
     *   是最稳的兜底。RabbitAdmin 本身很轻，只用来声明 topology 与被动查队列长度，
     *   不持有长连接（每次调用借 ConnectionFactory 的连接，用完归还）。
     */
    @Bean
    // 兜底装配 RabbitAdmin：不走自动配置的单候选判断，避免启动顺序抖动导致这个 Bean 缺失
    public org.springframework.amqp.rabbit.core.RabbitAdmin rabbitAdmin(
            // 直接用容器里的连接工厂构造，不依赖 @ConditionalOnSingleCandidate 那套条件链
            org.springframework.amqp.rabbit.connection.ConnectionFactory connectionFactory) {
        // RabbitAdmin 很轻：只用来声明拓扑、被动查队列长度，每次调用借连接后立即归还
        return new org.springframework.amqp.rabbit.core.RabbitAdmin(connectionFactory);
    // rabbitAdmin 方法结束
    }

    /**
     * 监听容器：手动 ack + prefetch=1。
     *
     * acknowledge-mode = MANUAL 是关键：消息交给壳处理之前不算确认，
     * 壳调 basicAck 才从队列消失；壳崩溃则 broker 重投。
     * prefetch = 1：一次只给一条未确认消息，天然串行，
     * 不会出现"取了 10 条却只能跑 1 条"的假并发。
     * defaultRequeueRejected = false：消费异常时不自动重投。
     *   重投会导致同一条消息在本进程内反复失败刷屏；
     *   worker 内部已把失败写进 pipeline_run，这里 ack 掉即可
     *   （见 PipelineQueueWorker.handleExtract 的 finally）。
     */
    @Bean
    // 监听容器工厂：@RabbitListener 拿它建容器，ack 模式与并发度都在这里定死，业务侧不用操心
    public SimpleRabbitListenerContainerFactory pipelineListenerContainerFactory(
            // 容器靠它连 broker，直接用 Spring Boot 装配好的那个
            ConnectionFactory connectionFactory) {
        // 新建容器工厂，逐项设置可靠性参数
        SimpleRabbitListenerContainerFactory f = new SimpleRabbitListenerContainerFactory();
        // 绑定连接工厂，监听容器才连得上 broker
        f.setConnectionFactory(connectionFactory);
        // 手动 ack：消费成功才 basicAck，进程崩溃时消息会回到队列重投，不会凭空丢任务
        f.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        // 一次只预取一条：天然串行，避免"取了一堆却只能跑一个"造成的假并发和任务饿死
        f.setPrefetchCount(1);
        // 消费异常不自动重投：worker 已把失败写进 pipeline_run，反复重投只会刷屏
        f.setDefaultRequeueRejected(false);
        // 配好参数交回给 Spring，@RabbitListener 声明式监听就能直接用
        return f;
    // pipelineListenerContainerFactory 方法结束
    }
// 配置类结束
}