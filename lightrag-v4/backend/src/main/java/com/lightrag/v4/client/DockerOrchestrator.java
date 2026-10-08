package com.lightrag.v4.client;

/*
 * ============================================================================
 * DockerOrchestrator —— V4 的"按需拉 LightRAG 容器"大脑
 * ============================================================================
 *
 * 业务背景：
 *   - V3 把 7 个 LightRAG 容器（g01..g06 + master）一启动就跑着，端口写死。
 *   - V4 改成"按需拉"：
 *       1. 用户在 UI 上点击"给这个 sub_topic 起容器"（POST /api/orch/provision）
 *       2. Orchestrator.provisionLightRagInstance(...) 拉起容器
 *       3. 把容器和 sub_topicId 绑定，下次请求来了转发到这个端口
 *
 * 这是 V4 比 V3 更"按需"的体现——小项目只跑 1 个容器，大项目才上百个。
 *
 * ----------------------------------------------------------------------------
 * 几个关键概念
 * ----------------------------------------------------------------------------
 *
 * (1) docker-java 3.x
 *     Java 调 Docker daemon 的官方 SDK。有两种 API：
 *       - "new"  API（命令式，createXxxCmd().exec()）—— V4 用这个
 *       - "low-level" API（更原始的流式）—— 性能更好，但写起来麻烦
 *
 * (2) DOCKER_HOST
 *     Docker daemon 监听的端点 URI：
 *       - Linux / WSL2 : unix:///var/run/docker.sock
 *       - Windows       : npipe:////./pipe/docker_engine
 *     V4 用 @Value 注入，application.yml 可改。
 *
 * (3) ApacheDockerHttpClient
 *     docker-java 自带的、基于 Apache HttpClient 5 的传输层。
 *     上面 import 是 docker-java-transport-httpclient5 模块。
 *     它能正确处理 Windows 的 npipe:// URI。
 *
 * (4) Container.create() 之前的工作
 *     - 先 listContainers 找同名旧容器并强制删除（避免重名 conflict）
 *     - 找一个空闲端口（findFreePort）
 *     - 装好 HostConfig（端口绑定 + network 桥接 + 环境变量）
 *     - createContainerCmd(image).withEnv(...).withHostConfig(...).exec()
 *     - startContainerCmd(name).exec()
 *
 * (5) LightRAG 容器的环境变量
 *     WORKSPACE          = neo4jLabel（"g01_xxx"），让容器只查这个 workspace
 *     KV_STORAGE         = PGKVStorage       （让容器用 v4-postgres 存 KV/DocStatus）
 *     VECTOR_STORAGE     = QdrantVectorDBStorage（同上，用 v4-qdrant）
 *     GRAPH_STORAGE      = Neo4JStorage      （用 v4-neo4j）
 *     POSTGRES_HOST 等                            （容器间网络名 "v4-postgres"）
 *     NEO4J_URI 等                                （"v4-neo4j:7687"）
 *     LLM_BINDING_HOST 等                         （硅基流动 OpenAI 兼容）
 *
 * ============================================================================
 */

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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * docker-java 客户端 —— V4 真实实现"按需拉 LightRAG 容器"。
 *
 * 核心数据：
 *   instances : subTopicId → 容器名（"v4-lightrag-<subTopicId>"）
 *   ports     : subTopicId → 宿主机端口（9721+）
 *
 * @author V4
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

    @Value("${lightrag.docker-host:npipe:////./pipe/docker_engine}")
    private String dockerHost;
    @Value("${lightrag.image:ghcr.1ms.run/hkuds/lightrag:latest}")
    private String image;
    @Value("${lightrag.network-name:lightrag-v4-net}")
    private String networkName;

    @Value("${lightrag.port-pool.base:9721}")
    private int portPoolBase;
    @Value("${lightrag.port-pool.step:1}")
    private int portPoolStep;

    private final Map<String, String> instances = new ConcurrentHashMap<>();
    private final Map<String, Integer> ports = new ConcurrentHashMap<>();
    private DockerClient client;

    @PostConstruct
    public void init() {
        try {
            // DefaultDockerClientConfig 把 lightrag.docker-host 转成 URI
            DefaultDockerClientConfig cfg = DefaultDockerClientConfig.createDefaultConfigBuilder()
                    .withDockerHost(dockerHost)
                    .build();
            // ApacheDockerHttpClient 选 httpclient5 传输，能处理 npipe
            this.client = DockerClientImpl.getInstance(cfg,
                    new ApacheDockerHttpClient.Builder()
                            .dockerHost(URI.create(dockerHost))
                            .build());
            log.info("[DockerOrchestrator] init done, host={}, image={}", dockerHost, image);
        } catch (Exception e) {
            log.warn("[DockerOrchestrator] init 失败（不阻断 Spring Boot）: {}", e.getMessage());
            this.client = null;
        }
    }

    @PreDestroy
    public void close() {
        try { if (client != null) client.close(); } catch (Exception ignored) {}
    }

    /** 健康检查。失败返 false，不抛异常。 */
    public boolean reachable() {
        if (client == null) return false;
        try {
            client.pingCmd().exec();
            return true;
        } catch (Throwable e) {
            // Windows unix socket 抛 UnsatisfiedLinkError，所以 catch Throwable
            log.debug("[DockerOrchestrator] ping 失败: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 起一个 LightRAG 容器并绑定到指定 sub_topic。
     *
     * 流程：
     *   1. 如果已经存在（同 subTopicId）—— 返已有端口（幂等）
     *   2. 删同名旧容器（防 create conflict）
     *   3. findFreePort 找一个空闲端口（从 portPool.base 起）
     *   4. createContainerCmd(image).withEnv(...).withHostConfig(...).exec()
     *   5. startContainerCmd().exec()
     *   6. 把映射写进 instances / ports
     *
     * @return 分配的宿主机端口（成功），null（失败）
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
            // 同名清理
            try {
                client.listContainersCmd().withShowAll(true).exec().stream()
                        .filter(c -> name.equalsIgnoreCase(safeName(c)))
                        .findFirst()
                        .ifPresent(c -> safeRemove(client, c.getId()));
            } catch (Exception ignored) {}

            // 端口映射 "hostPort:9621"（容器内 LightRAG 默认监听 9621）
            PortBinding pb = PortBinding.parse(hostPort + ":9621");

            // 桥接到 lightrag-v4-net（docker-compose 创建的那个）
            HostConfig hc = HostConfig.newHostConfig().withPortBindings(pb);
            try {
                client.inspectNetworkCmd().withNetworkId(networkName).exec();
                hc.withNetworkMode(networkName);
            } catch (Exception e) {
                log.debug("[DockerOrchestrator] network {} 不可用: {}", networkName, e.getMessage());
            }

            // 真正起容器
            client.createContainerCmd(image)
                    .withName(name)
                    // === Storage 切到 V4 自带中间件 ===
                    // 注意：LightRAG 1.5.6 用裸名（不是 LIGHTRAG_*）
                    .withEnv(
                        "WORKSPACE=" + neo4jLabel,
                        "STORAGE_WORKSPACES=" + neo4jLabel,
                        "LLM_BINDING=openai",
                        "LLM_BINDING_HOST=" + llmBindingHost,
                        "LLM_BINDING_API_KEY=" + llmApiKey,
                        "LLM_MODEL=" + llmModel,
                        "EMBEDDING_BINDING=openai",
                        "EMBEDDING_BINDING_HOST=" + llmBindingHost,
                        "EMBEDDING_BINDING_API_KEY=" + llmApiKey,
                        "EMBEDDING_MODEL=" + embeddingModel,
                        "EMBEDDING_DIM=" + embeddingDim,
                        "KV_STORAGE=PGKVStorage",
                        "DOC_STATUS_STORAGE=PGDocStatusStorage",
                        "VECTOR_STORAGE=QdrantVectorDBStorage",
                        "GRAPH_STORAGE=Neo4JStorage",
                        // docker-compose 内部服务名
                        "POSTGRES_HOST=v4-postgres",
                        "POSTGRES_PORT=5432",
                        "POSTGRES_USER=lightrag",
                        "POSTGRES_PASSWORD=LightRAG2026v4pg",
                        "POSTGRES_DATABASE=lightrag_v4",
                        "NEO4J_URI=bolt://v4-neo4j:7687",
                        "NEO4J_USERNAME=neo4j",
                        "NEO4J_PASSWORD=LightRAG2026v4neo4j",
                        "NEO4J_DATABASE=neo4j",
                        "QDRANT_URL=http://v4-qdrant:6333",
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

    /** 销毁容器（包括 instances / ports 状态清理）。 */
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

    /** 给定 sub_topic 找端口（供 ChatController / 其他 client 用）。 */
    public Integer portFor(String subTopicId) {
        return ports.get(subTopicId);
    }

    /** 状态汇总（给 orch/status 用）。 */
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

    /**
     * 找一个空闲端口：从 portPool.base 起，避开已被分配的，到 1000 步为止。
     * 用 ServerSocket 试能不能 bind 来确认。
     */
    private int findFreePort() {
        int p = portPoolBase;
        int max = portPoolBase + 1000;
        while (p < max) {
            final int candidate = p;
            // 跳过已被 orchestrator 占用的端口
            if (ports.values().stream().noneMatch(x -> x != null && x == candidate)
                    && notBound(candidate)) {
                return candidate;
            }
            p += portPoolStep;
        }
        throw new IllegalStateException("找不到空闲端口 from " + portPoolBase);
    }

    /** 试 bind 一下看端口真空闲没。失败说明已被别的进程占。 */
    private boolean notBound(int port) {
        try (java.net.ServerSocket s = new java.net.ServerSocket(port)) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 拿容器名（c.getNames()[0] 形如 "/v4-lightrag-xxx" → 去掉前缀）。 */
    private static String safeName(Container c) {
        try { return c.getNames()[0].replaceFirst("^/", ""); } catch (Exception e) { return ""; }
    }

    /** 强制删除一个容器（withForce=true）。 */
    private static void safeRemove(DockerClient c, String id) {
        try { c.removeContainerCmd(id).withForce(true).exec(); } catch (Exception ignored) {}
    }
}
