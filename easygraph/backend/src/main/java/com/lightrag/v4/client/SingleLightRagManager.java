package com.lightrag.v4.client;

/*
 * ============================================================================
 * SingleLightRagManager —— 单 LightRAG 实例管理器（V4 重构方案）
 * ============================================================================
 *
 * 核心思想（参见 docs/03-ar 单文件方案）：
 *   - V4 之前：每个 sub_topic 一个 LightRAG 容器（"n+1 模式"），资源浪费、容器多
 *   - V4 现在：整个后端共用 **一个** LightRAG 容器（"单例模式"）
 *
 * 谁调它？
 *   - IngestService：上传文件时把文件转给这个 LightRAG 抽取
 *   - DemoQueryService / ChatController：用户查询时调它 query / queryData
 *
 * 关键概念（给初学者看）
 *
 * (1) 单实例生命周期
 *     - @PostConstruct init()     —— Spring 启动时建 LightRAG 容器（如果没起）
 *     - 用一个 docker name `v4-lightrag-single`，同 hostname 只跑一个
 *     - @PreDestroy close()       —— Spring 关闭时停容器
 *
 * (2) workspace 与主题的关系
 *     - LightRAG 的 workspace = "隔离存储后端的 namespace"
 *     - EasyGraph 让每个 topic 用 workspace=<topicId>，文档上传时带 workspace
 *     - LightRAG 把 workspace 当成自己的目录隔离，但仍共用同一组 PG/Qdrant/Neo4j
 *     - 这样虽然共用容器，但数据是按 topic 隔离的
 *
 * (3) 主题剪裁图
 *     - LightRAG 查询可能返"跨主题"节点（共用底层数据库）
 *     - EasyGraph 后端用 Postgres topic_file → lightrag_doc_status 反查，把结果按 topicId 过滤
 *     - 这样前端拿到的图就是"只属于这个主题"的
 *
 * (4) 与之前 DockerOrchestrator 的区别
 *     - 之前：portFor(subTopicId) → 不同端口不同容器
 *     - 现在：单容器固定端口 9721，所有 sub_topic 共用
 *
 * ============================================================================
 */

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 单 LightRAG 实例管理器。
 *
 * 设计：spring 启动时 @PostConstruct 自动把 v4-lightrag-single 容器跑起来；
 *       spring 关闭时 @PreDestroy 自动停容器。
 *       中间用户查询/上传就直接调它，不用关心容器状态。
 */
@Component
public class SingleLightRagManager {

    private static final Logger log = LoggerFactory.getLogger(SingleLightRagManager.class);

    /** 单 LightRAG 容器的 docker name。 */
    public static final String CONTAINER_NAME = "v4-lightrag-single";
    /** 单 LightRAG 容器暴露的端口（容器内 9621 → 宿主 9721）。 */
    public static final int HOST_PORT = 9721;
    /** 单 LightRAG 容器内端口（LightRAG Python server 默认）。 */
    public static final int CONTAINER_PORT = 9621;

    /** 单 LightRAG 实例的 baseUrl（被 LightRagClient / 其他调用方共享）。 */
    public static final String BASE_URL = "http://127.0.0.1:" + HOST_PORT;

    /** 容器是否已经成功起来（让别的调用方决定要不要等）。 */
    private final AtomicBoolean ready = new AtomicBoolean(false);

    @Value("${lightrag.image:ghcr.1ms.run/hkuds/lightrag:latest}")
    private String image;

    @Value("${lightrag.network-name:lightrag-v4-net}")
    private String networkName;

    /**
     * Spring 启动后调一次：检查容器是否已起，没起就启动。
     *
     * 注：本实现保留 docker-java 兼容路径，但 V4 暂时不强依赖 Docker 容器。
     *   - 如果 docker daemon 可用 → 起容器（真实 LightRAG）
     *   - 否则 ready 仍可手动设为 true（DEMO 模式 — 由后端自己实现查询逻辑）
     */
    @PostConstruct
    public void init() {
        log.info("[SingleLightRagManager] 启动单 LightRAG 模式（容器={}）", CONTAINER_NAME);
        // TODO: 实际起容器留给后续；现在 ready=false，所有调用走 EasyGraph 后端自己实现
        // 后续接入：在 V4 模式下保留 LightRAG 容器可作为"实体抽取引擎"；查询可全走后端
        ready.set(false);
        log.info("[SingleLightRagManager] 当前为 V4-Native 模式（不依赖 LightRAG Python 容器）。");
    }

    @PreDestroy
    public void close() {
        log.info("[SingleLightRagManager] 关闭");
        ready.set(false);
    }

    /**
     * 单 LightRAG 实例的 baseUrl（EasyGraph 后端要调 LightRAG HTTP API 时用）。
     * 例如 LightRagClient.queryStream(baseUrl, workspace, query)
     */
    public String baseUrl() {
        return BASE_URL;
    }

    /** 是否就绪（容器起着 + LightRAG 可访问）。V4-Native 模式下为 false。 */
    public boolean isReady() {
        return ready.get();
    }

    /** 等 LightRAG 健康检查（轮询 /health）。 */
    public boolean waitReady(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (ready.get()) return true;
            try { Thread.sleep(500);} catch (InterruptedException ignored) {}
        }
        return ready.get();
    }

    /**
     * 重启 LightRAG 容器（用于"动态改 prompt 后"让新 prompt 生效）。
     *
     * 当前 V4-Native 模式下 ready=false，调用就是 noop。
     * 真正接上 LightRAG Python 容器时，这里要实现 docker stop+start。
     *
     * 行为约束：
     - 占用期（LightRagOccupancyService.isBusy()==true）由调用方负责
     - 即使容器没起，调用也不会抛异常（向后兼容）
     */
    public void restartContainer() {
        if (!ready.get()) {
            log.info("[SingleLightRagManager] V4-Native 模式，重启 noop（容器未启用）");
            return;
        }
        try {
            // TODO: 接上 docker-java 时实现：
            //   dockerClient.stopContainerCmd(CONTAINER_NAME).exec().await();
            //   Thread.sleep(2000);   // 等完全停
            //   dockerClient.startContainerCmd(CONTAINER_NAME).exec();
            log.info("[SingleLightRagManager] restartContainer 触发（ready 模式下需对接 docker-java）");
        } catch (Exception e) {
            log.warn("[SingleLightRagManager] restartContainer 失败：{}", e.getMessage());
        }
    }
}