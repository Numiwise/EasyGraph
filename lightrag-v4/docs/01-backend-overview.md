# 后端解读 —— 目录结构 + 请求全流程

> **目标**：让你（不是天天看代码的初始全栈开发者）打开 `lightrag-v4/backend/` 任何一个文件，
> 都能"知道自己在看什么 / 别的文件大概在做什么 / 一个 HTTP 请求进来会走哪些文件"。

---

## 一、目录全景

```
lightrag-v4/backend/
├── build.gradle                 ← Gradle 构建脚本（依赖 + 插件）
├── settings.gradle             ← Gradle 项目名 / 子项目
├── gradle.properties           ← Gradle JVM 参数
├── gradle-8.10.2/              ← vendored Gradle（不提交 .gitignore 忽略）
└── src/main/
    ├── java/com/lightrag/v4/
    │   ├── V4LightragApplication.java       ← 程序入口（main 方法）
    │   │
    │   ├── controller/         ← HTTP 入口：把 URL 路由到 Java 方法
    │   │   ├── HealthController.java
    │   │   ├── TopicController.java
    │   │   ├── ChatController.java
    │   │   ├── GraphController.java
    │   │   ├── UploadController.java
    │   │   └── OrchestratorController.java
    │   │
    │   ├── service/            ← 业务逻辑层
    │   │   ├── topic/TopicService.java     ← 主题/子主题 CRUD + LLM autoSplit
    │   │   └── ingest/                     ← 文件上传后的流水线
    │   │       ├── IngestService.java
    │   │       └── IngestTracker.java
    │   │
    │   ├── client/             ← 外部服务客户端（数据库/中间件/LLM/Docker）
    │   │   ├── LlmClient.java             ← langchain4j 调 OpenAI 兼容 LLM
    │   │   ├── LightRagClient.java        ← HTTP 调每个 LightRAG 容器
    │   │   ├── Neo4jClient.java           ← Bolt 协议连 Neo4j
    │   │   ├── DockerOrchestrator.java    ← docker-java 拉/停容器
    │   │   ├── PostgresKvClient.java      ← JDBC 连 v4-postgres
    │   │   ├── RedisCacheClient.java      ← Lettuce 连 v4-redis
    │   │   ├── QdrantVectorClient.java     ← HTTP 连 v4-qdrant（向量库）
    │   │   └── EsClient.java               ← ES Java Client 连 v4-elasticsearch
    │   │
    │   ├── domain/              ← 数据库表对应的 Java 实体
    │   │   ├── Topic.java
    │   │   └── SubTopic.java
    │   │
    │   └── repository/mapper/   ← MyBatis-Plus Mapper 接口（动态生成 SQL）
    │       ├── TopicMapper.java
    │       └── SubTopicMapper.java
    │
    └── resources/
        ├── application.yml      ← Spring Boot 总配置（端口/数据源/中间件等）
        ├── schema.sql           ← H2 自动建表 SQL
        └── mapper/SubTopicMapper.xml  ← 自定义 SQL（selectByTopicId）
```

---

## 二、每个目录/文件的"作用一句话"

### 1. `V4LightragApplication.java` —— **起点**

- 跑这个 `main()`，Spring Boot 就启动。
- 注解：`@SpringBootApplication`（自动配置 + 组件扫描） + `@EnableAsync`（允许 @Async 方法） + `@MapperScan("com.lightrag.v4.repository.mapper")`（让 MyBatis-Plus 找 mapper）。
- 整个项目 = 一个 IOC 容器：所有标注 `@Component` / `@Service` / `@RestController` 的类会被 Spring 自动 new 出来并按依赖连起来。

### 2. `controller/` —— **HTTP 入口**

每个 controller 是"一组 URL 路径 → 一组 Java 方法"的映射。
**没有业务逻辑**，只做 ① 拿参数 ② 调 service / client ③ 拼 JSON 返回。

| 文件 | 路径前缀 | 主要工作 |
|---|---|---|
| `HealthController` | `/api/health` `/api/hello` | 探活 |
| `TopicController` | `/api/topics` | 主题/子主题 CRUD |
| `ChatController` | `/api/chat` `/api/chat/stream` | 同步/流式问答 |
| `GraphController` | `/api/graph/*` | Neo4j 查询 |
| `UploadController` | `/api/upload` `/api/ingest/{id}` | 文件上传 + 进度轮询 |
| `OrchestratorController` | `/api/orch/*` | 编排（起容器）+ 系统状态 |

### 3. `service/` —— **业务逻辑**

- `TopicService`：insert topic、调 `LlmClient` 拆子主题、update。
- `ingest/IngestService`：被 `@Async` 标的方法 = 后台跑"分类 → 推 LightRAG"。
- `ingest/IngestTracker`：内存里的 ConcurrentHashMap，存 trackId → 进度。

### 4. `client/` —— **外部服务客户端**

- `LlmClient`：langchain4j 的高层 API 调 LLM（用于拆子主题 + 分类）。
- `LightRagClient`：Spring WebClient 调每个 LightRAG 容器的 HTTP 接口。
- `Neo4jClient`：Bolt 协议直连 Neo4j。
- `DockerOrchestrator`：docker-java 拉起/停掉 LightRAG 容器。
- `PostgresKvClient`：JDBC 直连 v4-postgres。
- `RedisCacheClient`：Lettuce 连 v4-redis。
- `QdrantVectorClient`：HTTP REST 调 v4-qdrant。
- `EsClient`：官方 Java Client 调 v4-elasticsearch（暂未启动容器）。

### 5. `domain/` + `repository/mapper/` —— **MyBatis-Plus 持久化**

- `Topic` / `SubTopic` 是 Java 实体，字段对应 H2 表的列。
- Mapper 接口继承 `BaseMapper<T>`，自动获得 insert / selectById / selectList / updateById / deleteById 等通用 SQL。
- `SubTopicMapper.xml` 只放"通用方法做不到"的复杂 SQL（这里就 1 条：按 topicId 查 + 排序）。

### 6. `resources/` —— **配置 + 资源**

- `application.yml`：Spring Boot 全局配置（端口/数据源/中间件地址/LLM key/）。
- `schema.sql`：H2 自动建表 SQL（v1.0 demo 跑内存模式，重启清零）。
- `mapper/SubTopicMapper.xml`：自定义 SQL（见上）。

---

## 三、一个 HTTP 请求进来会经过哪些文件

### 场景 A：`POST /api/topics`（前端点"新建主题"）

```
浏览器 / Vite (5173)
  │  fetch("/api/topics", { method: "POST", body: JSON.stringify({title, description, ...}) })
  ↓
Vite proxy（vite.config.js）
  │  proxy: { "/api": "http://127.0.0.1:11450" }
  │  把请求原封转给 Spring Boot
  ↓
Spring Boot Tomcat (11450)
  │  Spring MVC 解析 URL → 找 @RequestMapping("/api/topics") 的类
  │  → TopicController
  │  → @PostMapping create(@RequestBody body)
  │  → topicService.create(title, description, strategy)         ← file: TopicController.java
  ↓
TopicService
  │  topicMapper.insert(t)  ← MyBatis-Plus 自动 INSERT                  ← file: TopicService.java
  │  autoSplitWithLlm(t)
  │  → llmClient.splitSubTopics(title, desc)                      ← file: TopicService.java
  ↓
LlmClient
  │  chatModel.chat(ChatRequest)  ← langchain4j 阻塞调用             ← file: LlmClient.java
  ↓
硅基流动 / OpenAI 兼容服务
  ↓ 返 JSON 数组
LlmClient
  │  parse → [{name, description}, ...]
  ↓
TopicService
  │  for each segment: new SubTopic; subTopicMapper.insert(st)      ← 写 sub_topic 表
  │  topicMapper.updateById(t)  ← status='ready', subTopicCount=N
  ↓
TopicController
  │  把 topic + sub_topics 拼 JSON 返给前端
  ↓
浏览器 / Vue
  收到 { ok, topic, sub_topics }，HomeView 重新 refresh
```

**关键文件链**：
```
Vite 配置     (vite.config.js)               → 请求入站
Spring 路由   (TopicController.java)          → 拿参数
Service       (TopicService.java)             → 业务编排
LlmClient     (client/LlmClient.java)         → LLM
Mapper        (TopicMapper.java 自动)         → DB
Hikari → H2  (application.yml spring.datasource) → 写表
```

### 场景 B：`POST /api/upload`（前端上传文件）

```
浏览器
  │  el-upload 发 multipart/form-data
  ↓
UploadController (@PostMapping /api/upload)
  │  拿 MultipartFile + topicId
  │  tracker.init(trackId, ...)            ← IngestTracker
  │  ingestService.runAsync(trackId, ...) ← @Async，立刻返（不等后台）
  ↓
UploadController 立刻返 { trackIds: [...] }
  ↓
浏览器  (前端轮询 /api/ingest/{trackId})
  ↓
UploadController (@GetMapping /api/ingest/{id})
  │  tracker.get(trackId) → Map snapshot
  │  ↓ JSON 返
  ↓
浏览器
  ↑ 进度条更新

后台（另开一个线程）：
  IngestService.runAsync 跑这几步：
    1. topicMapper.selectById(topicId)           查 topic
    2. subTopicMapper.selectByTopicId(topicId)   查所有 sub_topics
    3. llmClient.classifySubTopic(...)           LLM 判断文件归哪个子主题
    4. lightRagClient.uploadFile(label, content)  HTTP 推到对应容器
    5. subTopicMapper.updateById(st)            改 sub_topic.status='extracted'
    6. tracker.stage(trackId, "done", 100, ...)   写完成事件
```

### 场景 C：`POST /api/chat/stream`（流式聊天）

```
浏览器
  │  fetch + ReadableStream 接收流
  ↓
ChatController (@PostMapping /api/stream, produces=text/event-stream)
  │  拿 topicId/subTopicId + query
  │  ChatController.resolveTarget(...)         ← 找 LightRAG label
  │  lightRagClient.queryStream(label, query)  ← WebClient 调容器
  ↓
LightRAG 容器 (port 9721+)
  ↓  NDJSON 流
ChatController
  │  .collectList().block()  ← 先 join 内存（V4 demo 简化）
  │  Flux<Map> emit 一帧
  ↓
浏览器 SSE 帧
  收到 { type, delta, workspace }
  Vue 在 chat-bubble 里累加 delta
```

---

## 四、依赖注入（"谁注谁"）

每个 controller / service 的字段都不写 `new`，
而是用构造器参数声明，Spring 自动注入：

```java
@RestController
public class TopicController {
    private final TopicService topicService;

    public TopicController(TopicService topicService) {
        this.topicService = topicService;     // ← Spring 帮你 new
    }
}
```

这意味着：
- 看 controller 第一行就知道它依赖哪些 service
- 改 service 实现不用动 controller
- 单元测试容易（自己 new 一个 mock service 传进去）

---

## 五、几件"放在眼里"的事

1. **H2 是内存模式** — 数据 Spring Boot 进程结束就清零。要持久化就改 `application.yml` 里 `spring.datasource.url`。
2. **@Async 必须 @EnableAsync 开着** — `V4LightragApplication` 已经开了。
3. **异步线程里抛异常不会传给 HTTP 响应** — 所以 `IngestService` 里 try/catch + 写 `tracker.fail()`，前端轮询时能看见。
4. **Neo4j Bolt 端口** — `application.yml` 里 `lightrag.neo4j.uri`（V4 改成 7689，避开 V2 的 7687）。
5. **LightRAG 容器的环境变量** — 看 `DockerOrchestrator.provisionLightRagInstance()` 里 `withEnv(...)` 那一大堆。改 .env.example 时记得同步这里。
