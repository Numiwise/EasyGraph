package com.lightrag.v4.client;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * docker-java 编排器（task F）。
 *
 * 目标：让 v4 后端可以动态为每个 sub_topic 启一个独立 LightRAG 容器。
 *
 * 现状：
 *   - v3 已经把 g01..g06 全部起好了（本机端口 9622..9627 → 容器内 9621）
 *   - 本类为 v4 重构未雨绸缪：保留接口、保留子主题→容器 ID 映射，
 *     并支持 Windows 环境（Docker Desktop 默认不开 unix socket）走 npipe 也可。
 *
 * Windows Docker Desktop 默认用 npipe:////./pipe/docker_engine。
 *   application.yml 里 lightrag.docker-host 默认按 unix 写，实际由使用者覆盖。
 *
 * 失败模式：
 *   - docker daemon 不可达：client 自检返 false；provision 调用返 null + warn 日志
 *   - 不让 Spring Boot 启动失败（V4 后端可以在没有 Docker 的环境跑，只用 V3 在跑的服务）
 */
@Component
public class DockerOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(DockerOrchestrator.class);

    @Value("${lightrag.llm.binding-host:https://api.siliconflow.cn/v1}")
    private String llmBindingHost;

    @Value("${lightrag.llm.api-key:sk-placeholder}")
    private String llmApiKey;

    @Value("${lightrag.llm.model:Qwen/Qwen2.5-7B-Instruct}")
    private String llmModel;

    @Value("${lightrag.llm.embedding-model:BAAI/bge-m3}")
    private String embeddingModel;

    @Value("${lightrag.llm.embedding-dim:1024}")
    private String embeddingDim;

    @Value("${lightrag.docker-host:unix:///var/run/docker.sock}")
    private String dockerHost;

    @Value("${lightrag.image:ghcr.1ms.run/hkuds/lightrag:latest}")
    private String image;

    @Value("${lightrag.network-name:lightrag-deploy_default}")
    private String networkName;

    @Value("${lightrag.port-pool.base:10621}")
    private int portPoolBase;

    @Value("${lightrag.port-pool.step:1}")
    private int portPoolStep;

    /** sub_topic_id -> containerId */
    private final Map<String, String> instances = new ConcurrentHashMap<>();
    /** sub_topic_id -> 宿主端口号 */
    private final Map<String, Integer> ports = new ConcurrentHashMap<>();

    private DockerClient client;

    @PostConstruct
    public void init() {
        try {
            DefaultDockerClientConfig cfg = DefaultDockerClientConfig.createDefaultConfigBuilder()
                    .withDockerHost(dockerHost)
                    .build();
            this.client = DockerClientImpl.getInstance(cfg,
                    new ApacheDockerHttpClient.Builder()
                            .dockerHost(URI.create(dockerHost))
                            .build());
            log.info("[DockerOrchestrator] init done, host={}, image={}", dockerHost, image);
        } catch (Exception e) {
            log.warn("[DockerOrchestrator] init 失败（不阻断 Spring Boot 启动）: {}", e.getMessage());
            this.client = null;
        }
    }

    @PreDestroy
    public void close() {
        try {
            if (client != null) client.close();
        } catch (Exception ignored) {}
    }

    public boolean reachable() {
        if (client == null) return false;
        try {
            client.pingCmd().exec();
            return true;
        } catch (Throwable e) {
            // 捕获 Error（含 UnsatisfiedLinkError Windows 不支持 unix:// 时）+ DockerException
            log.debug("[DockerOrchestrator] ping 失败: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 给 sub_topic 起一个独立 LightRAG 容器（如果还没有）。
     * 返回：分配的宿主端口（成功），或 null（失败）。
     *
     * 流程：
     *   1. 检查 instance 是否已存在
     *   2. 选一个空闲端口（从 portPool.base 起，step 递增）
     *   3. 起容器（image 复用 lightrag.image）
     *   4. 写 mappings
     */
    public Integer provisionLightRagInstance(String subTopicId, String neo4jLabel) {
        if (client == null) {
            log.warn("[DockerOrchestrator] docker 客户端未初始化，provision 跳过: subTopicId={}", subTopicId);
            return null;
        }
        if (instances.containsKey(subTopicId)) {
            return ports.get(subTopicId);
        }
        int hostPort = findFreePort();
        try {
            String name = "v4-lightrag-" + subTopicId;
            // 同名存在就先删
            try {
                client.listContainersCmd().withShowAll(true).exec().stream()
                        .filter(c -> name.equalsIgnoreCase(safeName(c)))
                        .findFirst()
                        .ifPresent(c -> safeRemove(client, c.getId()));
            } catch (Exception ignored) {}

            PortBinding pb = PortBinding.parse(hostPort + ":9621");
            HostConfig hc = HostConfig.newHostConfig()
                    .withPortBindings(pb);
            // 加入现有 network
            try {
                client.inspectNetworkCmd().withNetworkId(networkName).exec();
                hc.withNetworkMode(networkName);
            } catch (Exception e) {
                log.debug("[DockerOrchestrator] network {} 不可用，跳过 networkMode: {}",
                        networkName, e.getMessage());
            }

            client.createContainerCmd(image)
                    .withName(name)
                    .withEnv(
                        // Workspace
                        "WORKSPACE=" + neo4jLabel,
                        "STORAGE_WORKSPACES=" + neo4jLabel,
                        // LLM（用硅基流动 OpenAI 兼容）
                        "LLM_BINDING=openai",
                        "LLM_BINDING_HOST=" + llmBindingHost,
                        "LLM_BINDING_API_KEY=" + llmApiKey,
                        "LLM_MODEL=" + llmModel,
                        "EMBEDDING_BINDING=openai",
                        "EMBEDDING_BINDING_HOST=" + llmBindingHost,
                        "EMBEDDING_BINDING_API_KEY=" + llmApiKey,
                        "EMBEDDING_MODEL=" + embeddingModel,
                        "EMBEDDING_DIM=" + embeddingDim,
                        // === Storage 切换（用 V4 自带中间件）===
                        "KV_STORAGE=PGKVStorage",
                        "DOC_STATUS_STORAGE=PGDocStatusStorage",
                        "VECTOR_STORAGE=QdrantVectorDBStorage",
                        "GRAPH_STORAGE=Neo4JStorage",
                        // === PG (V4 v4-postgres 容器) ===
                        "POSTGRES_HOST=v4-postgres",
                        "POSTGRES_PORT=5432",
                        "POSTGRES_USER=lightrag",
                        "POSTGRES_PASSWORD=LightRAG2026v4pg",
                        "POSTGRES_DATABASE=lightrag_v4",
                        // === Neo4j ===
                        "NEO4J_URI=bolt://v4-neo4j:7687",
                        "NEO4J_USERNAME=neo4j",
                        "NEO4J_PASSWORD=LightRAG2026v4neo4j",
                        "NEO4J_DATABASE=neo4j",
                        // === Qdrant ===
                        "QDRANT_URL=http://v4-qdrant:6333",
                        // === 中文 prompt + JSON 抽取 ===
                        "SUMMARY_LANGUAGE=Chinese",
                        "ENTITY_EXTRACTION_USE_JSON=true"
                    )
                    .withHostConfig(hc)
                    .exec();
            client.startContainerCmd(name).exec();
            instances.put(subTopicId, name);
            ports.put(subTopicId, hostPort);
            log.info("[DockerOrchestrator] 起容器 {} 端口 {} 写入 subTopicId={}", name, hostPort, subTopicId);
            return hostPort;
        } catch (Exception e) {
            log.error("[DockerOrchestrator] provision 失败 subTopicId={}: {}", subTopicId, e.getMessage());
            return null;
        }
    }

    /** 给定 sub_topic 停 + 删容器。 */
    public boolean teardown(String subTopicId) {
        if (client == null) return false;
        String name = instances.get(subTopicId);
        if (name == null) return false;
        try {
            client.stopContainerCmd(name).exec();
            client.removeContainerCmd(name).exec();
            instances.remove(subTopicId);
            ports.remove(subTopicId);
            log.info("[DockerOrchestrator] 销毁容器 {} (subTopicId={})", name, subTopicId);
            return true;
        } catch (Exception e) {
            log.warn("[DockerOrchestrator] 销毁失败: {}", e.getMessage());
            return false;
        }
    }

    public Integer portFor(String subTopicId) {
        return ports.get(subTopicId);
    }

    public Map<String, Object> describe() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("dockerHost", dockerHost);
        d.put("image", image);
        d.put("networkName", networkName);
        d.put("reachable", reachable());
        d.put("instances", instances);
        d.put("ports", ports);
        return d;
    }

    // =================== private ===================

    private int findFreePort() {
        int p = portPoolBase;
        int max = portPoolBase + 1000;
        while (p < max) {
            int candidate = p;
            if (ports.values().stream().noneMatch(x -> x != null && x == candidate)
                    && notBound(candidate)) {
                return candidate;
            }
            p += portPoolStep;
        }
        throw new IllegalStateException("找不到空闲端口 from " + portPoolBase);
    }

    private boolean notBound(int port) {
        try (java.net.ServerSocket s = new java.net.ServerSocket(port)) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String safeName(Container c) {
        try { return c.getNames()[0].replaceFirst("^/", ""); } catch (Exception e) { return ""; }
    }

    private static void safeRemove(DockerClient c, String id) {
        try { c.removeContainerCmd(id).withForce(true).exec(); } catch (Exception ignored) {}
    }
}
