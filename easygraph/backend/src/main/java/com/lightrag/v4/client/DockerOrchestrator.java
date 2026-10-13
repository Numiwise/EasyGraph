package com.lightrag.v4.client;

/*
 * ============================================================================
 * DockerOrchestrator —— EasyGraph 的"按需拉 LightRAG 容器"大脑
 * ============================================================================
 *
 * 一句话：用 docker-java 调 docker daemon，根据 sub_topic 动态起/停 LightRAG 容器。
 *
 * 谁调它？
 *   - OrchestratorController.provision() / teardown()
 *
 * 它依赖谁？
 *   - docker-java 3.4（构造时建 DockerClient 实例）
 *
 * 关键概念（给初学者看）
 *
 * (1) docker-java
 *     Java 调 Docker daemon 的官方 SDK。两种 API：
 *       - "new" API（命令式 createXxxCmd().exec()）—— 本类用这个
 *       - "low-level" API（流式）—— 性能更好但写起来麻烦
 *
 * (2) DOCKER_HOST
 *     Docker daemon 监听的端点 URI：
 *       - Linux / WSL2 : unix:///var/run/docker.sock
 *       - Windows       : npipe:////./pipe/docker_engine
 *     EasyGraph 用 @Value 注入，application.yml 可改。
 *
 * (3) ApacheDockerHttpClient
 *     docker-java 自带的、基于 Apache HttpClient 5 的传输层。
 *     上面的 import 是 docker-java-transport-httpclient5 模块。
 *     它能正确处理 Windows 的 npipe:// URI。
 *
 * (4) 容器环境变量
 *     LightRAG 容器启动时需要 LLM / PG / Qdrant / Neo4j 等信息。
 *     我们通过 withEnv(...) 把这些"环境变量名 = 值"传进去：
 *       WORKSPACE, KV_STORAGE, VECTOR_STORAGE, GRAPH_STORAGE,
 *       POSTGRES_HOST=v4-postgres, NEO4J_URI=bolt://v4-neo4j:7687, ...
 *     注意 LightRAG 1.5.6 用裸名（不是 LIGHTRAG_X 前缀）。
 *
 * (5) HostConfig + PortBinding
 *     HostConfig 描述"容器怎么跑"（端口映射、network mode...）。
 *     PortBinding.parse("9721:9621") 表示"宿主机 9721 映射到容器 9621"。
 *     Container 内 LightRAG 默认监听 9621。
 *
 * (6) DOCKER_HOST 按平台切换（docker-compose.prod.yml 通过 env 注入）
 *     - 本地 Docker Desktop Windows：npipe:////./pipe/docker_engine
 *         后端容器挂载：//./pipe/docker_engine → //./pipe/docker_engine
 *     - 腾讯云 Linux（Ubuntu/Debian + Docker Engine）：unix:///var/run/docker.sock
 *         后端容器挂载：/var/run/docker.sock → /var/run/docker.sock
 *     两种 URI 由 docker-java 的 ApacheDockerHttpClient 自动适配，
 *     本类代码无需感知差异；只读 @Value("${lightrag.docker-host}")。
 *
 * ============================================================================
 */

// DockerClient —— docker-java SDK 的 Docker 客户端接口（listContainers / createContainer / start / stop）
import com.github.dockerjava.api.DockerClient;
// DockerException —— docker 操作失败时抛的异常
import com.github.dockerjava.api.exception.DockerException;
// Container —— 容器对象（id, names, state, ports...）
import com.github.dockerjava.api.model.Container;
// HostConfig —— 容器创建时的宿主机配置（端口绑定 / 卷 / 网络模式）
import com.github.dockerjava.api.model.HostConfig;
// PortBinding —— 端口绑定对象（hostPort → containerPort）
import com.github.dockerjava.api.model.PortBinding;
// DefaultDockerClientConfig —— docker 客户端配置（默认从 DOCKER_HOST 环境变量读取）
import com.github.dockerjava.core.DefaultDockerClientConfig;
// DockerClientImpl —— DockerClient 接口的实现
import com.github.dockerjava.core.DockerClientImpl;
// ApacheDockerHttpClient —— docker-java 用 Apache HttpClient5 跟 Docker daemon 通信
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Value —— Spring 注解，从 application.yml 注入字段
import org.springframework.beans.factory.annotation.Value;
// Component —— 标记本类是 @Component（启动时 Spring 自动 new 这个类）
import org.springframework.stereotype.Component;

// PostConstruct —— 标记初始化方法（启动时连 Docker daemon）
import jakarta.annotation.PostConstruct;
// PreDestroy —— 标记销毁方法（容器关闭时关连接）
import jakarta.annotation.PreDestroy;
// URI —— 通用资源标识符（DOCKER_HOST 用）
import java.net.URI;
// LinkedHashMap —— 保留插入顺序的 HashMap（构造端口绑定映射）
import java.util.LinkedHashMap;
// Map —— 键值对映射
import java.util.Map;
// ConcurrentHashMap —— 线程安全的哈希表（subTopicId → 端口号 多线程同时操作）
import java.util.concurrent.ConcurrentHashMap;

/**
 * docker-java 客户端 —— EasyGraph 真实实现"按需拉 LightRAG 容器"。
 *
 * 核心数据：
 *   instances : subTopicId → 容器名（"v4-lightrag-<subTopicId>"）
 *   ports     : subTopicId → 宿主机端口（9721+）
 */
@Component
public class DockerOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(DockerOrchestrator.class);

    // ====== LLM 相关配置（@Value 注入）======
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

    // ====== Docker 相关配置 ======
    // dockerHost 由 OS 环境变量 DOCKER_HOST 注入（docker-compose.prod.yml 透传）
    // 默认值 npipe:////./pipe/docker_engine 仍是"本地 Windows Docker Desktop"
    // 兜底；云端 Linux 通过 .env.prod 覆盖成 unix:///var/run/docker.sock
    @Value("${lightrag.docker-host:npipe:////./pipe/docker_engine}")
    private String dockerHost;
    @Value("${lightrag.image:ghcr.1ms.run/hkuds/lightrag:latest}")
    private String image;
    @Value("${lightrag.network-name:lightrag-v4-net}")
    private String networkName;

    // ====== 端口池 ======
    @Value("${lightrag.port-pool.base:9721}")
    private int portPoolBase;
    @Value("${lightrag.port-pool.step:1}")
    private int portPoolStep;

    // ====== 运行时数据 ======
    // ConcurrentHashMap = 线程安全；多 HTTP 线程 + 后台线程并发写不会出事
    private final Map<String, String> instances = new ConcurrentHashMap<>();
    private final Map<String, Integer> ports = new ConcurrentHashMap<>();
    private DockerClient client;

    /**
     * Spring 启动完调一次：建立 DockerClient 实例。
     * DefaultDockerClientConfig 把 application.yml 的 URI 转成 docker-java 内部配置。
     * ApacheDockerHttpClient 是 transport 层（处理 http/npipe/unix 三种 socket）。
     */
    @PostConstruct
    public void init() {
        try {
            // 1) 配置
            DefaultDockerClientConfig cfg = DefaultDockerClientConfig.createDefaultConfigBuilder()
                    .withDockerHost(dockerHost)        // 读 application.yml 的 lightrag.docker-host
                    .build();
            // 2) 通过 httpclient5 传 docker-java 内部
            this.client = DockerClientImpl.getInstance(cfg,
                    new ApacheDockerHttpClient.Builder()
                            .dockerHost(URI.create(dockerHost))
                            .build());
            log.info("[DockerOrchestrator] init done, host={}, image={}", dockerHost, image);
        } catch (Exception e) {
            // 任何异常都不阻断 Spring 启动：让 reachable() 返 false 即可
            log.warn("[DockerOrchestrator] init 失败（不阻断 Spring Boot）: {}", e.getMessage());
            this.client = null;
        }
    }

    /** Spring 关闭时调：Driver.close() 释放连接池。 */
    @PreDestroy
    public void close() {
        try { if (client != null) client.close(); } catch (Exception ignored) {}
    }

    /** 探活：docker daemon 能不能 ping 通？ */
    public boolean reachable() {
        if (client == null) return false;          // 初始化就失败
        try {
            client.pingCmd().exec();               // 阻塞式 ping
            return true;
        } catch (Throwable e) {
            // Windows 上 unix socket 抛 UnsatisfiedLinkError（继承 Error 不是 Exception）
            // 所以 catch Throwable 而不是 Exception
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
     *   5. startContainerCmd(name).exec()
     *   6. 把映射写进 instances / ports
     *
     * @return 分配的宿主机端口（成功），null（失败）
     */
    public Integer provisionLightRagInstance(String subTopicId, String neo4jLabel) {
        // client 没初始化好 → 返 null
        if (client == null) {
            log.warn("[DockerOrchestrator] docker 客户端未初始化，provision 跳过: subTopicId={}", subTopicId);
            return null;
        }
        // 幂等：已存在就返旧端口
        if (instances.containsKey(subTopicId)) {
            return ports.get(subTopicId);
        }
        // 找一个空闲端口
        int hostPort = findFreePort();
        try {
            // 容器名约定：v4-lightrag-<subTopicId>
            String name = "v4-lightrag-" + subTopicId;
            // 1) 同名清理（防 create 失败：同名已存在）
            try {
                // listContainersCmd().withShowAll(true) = 包括 stopped
                client.listContainersCmd().withShowAll(true).exec().stream()
                        // 过滤出"名字匹配 name"的
                        .filter(c -> name.equalsIgnoreCase(safeName(c)))
                        .findFirst()
                        // 找到就 force remove
                        .ifPresent(c -> safeRemove(client, c.getId()));
            } catch (Exception ignored) {}

            // 2) 端口映射 "9721:9621" = 宿主机 9721 映射容器 9621
            //    （容器内 LightRAG 默认监听 9621）
            PortBinding pb = PortBinding.parse(hostPort + ":9621");

            // 3) HostConfig 描述"容器怎么跑"
            HostConfig hc = HostConfig.newHostConfig().withPortBindings(pb);
            // 桥接到 lightrag-v4-net（docker-compose 创建的那个）
            try {
                client.inspectNetworkCmd().withNetworkId(networkName).exec();
                hc.withNetworkMode(networkName);
            } catch (Exception e) {
                // 网络不存在就跳过 network mode
                log.debug("[DockerOrchestrator] network {} 不可用: {}", networkName, e.getMessage());
            }

            // 4) createContainerCmd(...) = 真正创建容器
            //    withEnv(...) 加环境变量（容器内 LightRAG 读这些）
            client.createContainerCmd(image)
                    .withName(name)
                    .withEnv(
                        // === Storage 切到 EasyGraph 自带中间件 ===
                        // 注意：LightRAG 1.5.6 用裸名（不是 LIGHTRAG_*）
                        "KV_STORAGE=PGKVStorage",
                        "DOC_STATUS_STORAGE=PGDocStatusStorage",
                        "VECTOR_STORAGE=QdrantVectorDBStorage",
                        "GRAPH_STORAGE=Neo4JStorage",
                        // === PG (EasyGraph 的 v4-postgres 容器) ===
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
                        "ENTITY_EXTRACTION_USE_JSON=true",
                        // Workspace / LLM / Embedding
                        "WORKSPACE=" + neo4jLabel,        // 容器内只看这个 workspace
                        "STORAGE_WORKSPACES=" + neo4jLabel,
                        "LLM_BINDING=openai",
                        "LLM_BINDING_HOST=" + llmBindingHost,
                        "LLM_BINDING_API_KEY=" + llmApiKey,
                        "LLM_MODEL=" + llmModel,
                        "EMBEDDING_BINDING=openai",
                        "EMBEDDING_BINDING_HOST=" + llmBindingHost,
                        "EMBEDDING_BINDING_API_KEY=" + llmApiKey,
                        "EMBEDDING_MODEL=" + embeddingModel,
                        "EMBEDDING_DIM=" + embeddingDim
                    )
                    .withHostConfig(hc)
                    .exec();
            // 5) startContainerCmd(name) = 真正启动容器
            client.startContainerCmd(name).exec();

            // 6) 写映射到内存
            instances.put(subTopicId, name);
            ports.put(subTopicId, hostPort);
            log.info("[DockerOrchestrator] 起容器 {} 端口 {} 写入 subTopicId={}", name, hostPort, subTopicId);
            return hostPort;
        } catch (Exception e) {
            // 任何异常 → 返 null
            log.error("[DockerOrchestrator] provision 失败 subTopicId={}: {}", subTopicId, e.getMessage());
            return null;
        }
    }

    /**
     * 销毁容器（包括 instances / ports 状态清理）。
     */
    public boolean teardown(String subTopicId) {
        if (client == null) return false;
        // 没记录就返 false
        String name = instances.get(subTopicId);
        if (name == null) return false;
        try {
            // stop → remove 两步
            client.stopContainerCmd(name).exec();
            client.removeContainerCmd(name).exec();
            // 清内存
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
        d.put("instances", instances);   // subTopicId → 容器名
        d.put("ports", ports);           // subTopicId → 端口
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
            // 不可变 lambda 引用要 effectively final
            final int candidate = p;
            // 检查"已分配" + "操作系统层面真的没被占"
            if (ports.values().stream().noneMatch(x -> x != null && x == candidate)
                    && notBound(candidate)) {
                return candidate;
            }
            p += portPoolStep;     // 步进
        }
        throw new IllegalStateException("找不到空闲端口 from " + portPoolBase);
    }

    /**
     * 试 bind 一下看端口真空闲没。失败说明已被别的进程占。
     */
    private boolean notBound(int port) {
        // try-with-resources：ServerSocket 用完自动 close
        try (java.net.ServerSocket s = new java.net.ServerSocket(port)) {
            return true;        // 成功 bind = 没人占
        } catch (Exception e) {
            return false;       // bind 失败 = 被占
        }
    }

    /**
     * 拿容器名（c.getNames()[0] 形如 "/v4-lightrag-xxx" → 去掉前缀 "/"）。
     */
    private static String safeName(Container c) {
        try { return c.getNames()[0].replaceFirst("^/", ""); } catch (Exception e) { return ""; }
    }

    /** 强制删除一个容器（withForce=true 跳过确认）。 */
    private static void safeRemove(DockerClient c, String id) {
        try { c.removeContainerCmd(id).withForce(true).exec(); } catch (Exception ignored) {}
    }
}
