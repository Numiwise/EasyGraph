# 后端解读 —— EasyGraph 后端架构

> **目标**：让你打开 `easygraph/backend/` 任何一个文件，
> 都能"知道自己在看什么 / 别的文件大概在做什么 / 一个 HTTP 请求进来会走哪些文件"。

V4 是相对 V2（多 LightRAG 容器方案）的"重构版"：
- **V4-Native 模式**（当前默认）：后端**不依赖 LightRAG Python 容器**，检索/抽取语义由壳自己实现；LLM 调用通过 langchain4j 走 OpenAI 兼容协议
- **单 LightRAG 桥接路径**（[SingleLightragClient](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/backend/src/main/java/com/lightrag/v4/client/SingleLightragClient.java) 保留）：当部署了 `lightrag-server:9621` 时，壳把 `/query/data` 当作"图谱检索器"使用，生成仍由壳侧 LLM 接管
- 关系型 DB 用 MySQL（替 V2 的 Postgres）
- 文档对象存储用 **MinIO**（S3 兼容协议；本地编译的 alpine 镜像）
- 加 Redis 缓存 Neo4j 查询结果
- 加 Redis SETNX EX 占用锁（创建主题 / 改 prompt / 上传 短暂互斥）
- **fork LightRAG 主线**（[lightrag/lightrag](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/lightrag/lightrag)）已 clone 到项目里，补丁目标是"按 workspace 动态读取抽取 prompt 文件"，零重启、按主题动态——见 §6

---

## 一、目录全景

```
easygraph/backend/
├── build.gradle                         # Gradle 依赖 + 插件
├── settings.gradle / gradle.properties
├── gradle-8.10.2/                       # vendored Gradle（容器内离线 build）
├── Dockerfile                           # 多阶段：Gradle build → JRE 运行时
└── src/main/
    ├── java/com/lightrag/v4/
    │   ├── V4LightragApplication.java   # 程序入口（main）
    │   │
    │   ├── cache/                      # V4 新增：图渲染缓存
    │   │   └── GraphCacheService.java   # 把 Neo4j 实体/关系结果写 Redis（TTL）
    │   │
    │   ├── client/                     # 跟外部中间件对话的胶水
    │   │   ├── SingleLightRagManager.java       # V4 重构：单 LightRAG 管理（V4-Native 模式 noop）
    │   │   ├── SingleLightragClient.java        # 单 LightRAG HTTP 客户端（queryData/queryStream）
    │   │   ├── LightRagClient.java              # V2 遗留：多实例路由；当前不主用，注释保留
    │   │   ├── LightRagOccupancyService.java    # V4 新增：Redis SETNX EX 占用锁
    │   │   ├── RedisCacheClient.java            # V4 新增：Lettuce 连接 Redis
    │   │   ├── Neo4jClient.java                 # Bolt 协议直连 Neo4j（剪裁视图数据源）
    │   │   ├── LightRagPgClient.java            # LightRAG Postgres 客户端（块原文 / doc_status）
    │   │   ├── PostgresKvClient.java            # V4 改造：连 MySQL（类名保留）
    │   │   ├── LlmClient.java                   # OpenAI 兼容 LLM（拆子主题 / 提炼 prompt / 答案生成）
    │   │   ├── QdrantVectorClient.java          # 向量检索
    │   │   ├── EsClient.java                    # Elasticsearch（多字段全文检索）
    │   │   ├── DockerOrchestrator.java          # V2 遗留：docker-java SDK；保留作未来族池/容器编排后路
    │   │   ├── LightRagOccupancyService.java    # 占用锁（创建主题 / 上传 / 改 prompt 互斥）
    │   │   └── Neo4jHealthIndicator.java        # Spring Boot 健康检查
    │   │
    │   ├── controller/                 # HTTP 入口
    │   │   ├── HealthController.java
    │   │   ├── TopicController.java             # EasyGraph 主题 CRUD + 占用 + 调 prompt
    │   │   ├── ChatController.java              # EasyGraph 提问：流式 SSE / 子主题过滤 / exact 模式
    │   │   ├── GraphController.java             # Neo4j 剪裁视图 + /api/graph/sample
    │   │   ├── StatsController.java             # EasyGraph 主题统计（Redis 缓存）
    │   │   ├── UploadController.java            # EasyGraph 上传：占用拒绝 + MinIO + 异步抽取
    │   │   ├── DocController.java               # 文档列表 / 详情 / 全文检索（ES 兜底）
    │   │   ├── ChunkController.java             # 块原文展示（复用 DocController.enrich）
    │   │   ├── ConversationController.java      # 问答会话历史
    │   │   ├── OrchestratorController.java      # V2 遗留：子容器编排（备用）
    │   │   └── IngestTrackController.java       # 摄取进度轮询
    │   │
    │   ├── domain/                      # 实体类（MyBatis-Plus @TableName）
    │   │   ├── Topic.java
    │   │   ├── SubTopic.java
    │   │   ├── TopicFile.java                   # V4 新增：文件映射（含 sub_topic_id / share_key）
    │   │   ├── Conversation.java                # V4 新增：问答会话
    │   │   ├── Message.java                     # V4 新增：会话消息
    │   │   └── IngestTrack.java                 # 摄取进度账本
    │   │
    │   ├── repository/mapper/           # MyBatis-Plus BaseMapper
    │   │   ├── TopicMapper.java
    │   │   ├── SubTopicMapper.java
    │   │   ├── TopicFileMapper.java             # V4 新增（含按 share_key / sub_topic_id 查询）
    │   │   ├── IngestTrackMapper.java
    │   │   ├── ConversationMapper.java
    │   │   └── MessageMapper.java
    │   │
    │   ├── service/
    │   │   ├── topic/
    │   │   │   ├── TopicService.java             # 主题 CRUD + LLM 拆子主题
    │   │   │   └── PromptProfileService.java    # EasyGraph prompt 提炼 + 写文件（已不再重启容器，见 §6）
    │   │   ├── ingest/
    │   │   │   ├── IngestService.java            # EasyGraph 上传 → MinIO → 推 LightRAG 流水线
    │   │   │   └── IngestTracker.java            # 进度账本（替换内存 ConcurrentHashMap）
    │   │   ├── conversation/
    │   │   │   └── ConversationService.java      # EasyGraph 会话 CRUD + 历史注入到 LLM
    │   │   ├── demo/
    │   │   │   ├── DemoSeed.java                 # 启动时自动建示范主题（t_demo_lychee_v2）
    │   │   │   └── DemoQueryService.java         # 示范主题 RAG 查询
    │   │   └── search/
    │   │       └── DocSearchService.java         # EasyGraph 文档全文检索（ES 优先 / MySQL 兜底）
    │   │
    │   ├── search/                      # 检索相关
    │   │   └── DocSearchService.java             # 文档检索（多字段全文）
    │   │
    │   └── storage/
    │       └── FileStorageService.java            # V4 重写：S3 兼容对象存储（MinIO）
    │
    └── resources/
        ├── application.yml              # Spring Boot 默认配置（dev 用 H2 + 文件系统）
        ├── application-prod.yml         # EasyGraph prod profile：MySQL + MinIO + Redis
        ├── schema.sql                   # H2 兼容（dev profile 自动跑）
        ├── db/migration/                # Flyway 自动跑
        │   ├── V1__init.sql             # 改 MySQL dialect
        │   ├── V2__topic_file.sql       # 改 MySQL dialect
        │   ├── V3__conversation.sql     # V4 新增：会话 + 消息
        │   └── V4__doc_search.sql       # V4 新增：doc_search 相关
        └── mapper/                      # 复杂 SQL XML（SubTopicMapper 等）
```

> **easygraph-minio 独立编译镜像**：源码在 `easygraph/easygraph-minio/minio-master/`（GitHub 克隆），
> 用本地 Windows 安装的 Go 1.23.4 交叉编译 linux/amd64 静态二进制，
> 封装进 `easygraph-minio:latest` 镜像（alpine:3.20 + minio + 非 root 用户）。
> 详见 `docs/03-config-files-overview.md` 第 2 节。

---

## 二、请求全流程（示例）

### 「用户新建主题」→ `POST /api/topics`

1. **Nginx**（前端容器内）反代 `/api/topics` → `easygraph-backend:11450`
2. **TopicController.create()**
   - 检查 `LightRagOccupancyService.tryAcquire("create_topic", "user", 60)` —— 占用锁
   - 调 `TopicService.create()` 建主题 + 调 LLM 拆子主题 + 写 `topic`/`sub_topic` 表
   - 调 `PromptProfileService.applyAndRestart()`：
     - LLM 提炼"重点实体类型 + 抽取建议"
     - 拼 prompt 文件 → `/var/lightrag-v4/prompts/{topicId}.prompt.txt`
     - **不再调 `SingleLightRagManager.restartContainer()`**（V4-Native 模式该方法是 noop；未来 fork 落地后也不重启，详见 §6）
   - `finally` 调 `occupancy.release()`
3. **TopicService.create()**
   - INSERT topic（`@TableName("topic")`）
   - 调 `LlmClient.splitSubTopics()` → 拿 3-6 个子主题
   - 批量 INSERT sub_topic
   - UPDATE topic.status='ready'

### 「用户上传文件」→ `POST /api/upload?topicId=xxx`

1. **Nginx** 反代 `/api/upload` → `easygraph-backend:11450/api/upload`
2. **UploadController.upload()**
   - `LightRagOccupancyService.tryAcquire("upload_file", user, 60)` —— 占用锁
   - 调 `FileStorageService.putObject(key, bytes, contentType)` —— 写到 MinIO
     - `S3Client` (AWS SDK v2) → `http://easygraph-s3:9000` (SigV4 签名)
     - MinIO bucket 自动创建（如不存在）
   - INSERT topic_file 行（含 status=pending + storagePath + contentHash + sub_topic_id）
   - 调 `IngestService.runAsync()` 异步抽实体
   - `finally` occupancy.release()
3. **IngestService.runAsync()**
   - `IngestTracker.stage(trackId, ...)` —— 更新进度账本
   - 推单 LightRAG（V4-Native 模式下为 noop；非 Native 模式下走 `LightRagClient.uploadFile`）
   - 完成后 `status=extracted`；失败 `status=failed`
   - 调 `GraphCacheService.invalidate(topicId)` —— 失效缓存

### 「用户问 AI」→ `POST /api/chat/stream?topicId=xxx&subTopicId=yyy`（SSE）

1. **Nginx** 流式反代 → `easygraph-backend:11450/api/chat/stream`
2. **ChatController.chatStream()**
   - `LightRagOccupancyService.tryAcquire("chat_stream", user, 30)`
   - 写 SSE 响应头（`Content-Type: text/event-stream`）
   - 解析 topicId / subTopicId / mode / query
   - `ConversationService.getOrCreate()` 拿/建会话（按 topicId+subTopicId 维度）
   - **subTopicId 真正生效**（V4 新增）：按 sub_topic_id 查 docId 集合，作为"回答视角过滤"用
   - 选择模式：
     - `mode=exact` → 走 `streamExact()`：调 LightRAG `/query/data` + `only_need_context=true` + 显式 hl/ll_keywords，零 LLM 检索
     - 其它 mode → 走 `streamFromLightrag()`：调 LightRAG `/query/stream` 或壳自生成
   - 流式 NDJSON 帧 → `data: {...}\n\n` 推给浏览器
   - `finally` occupancy.release()

---

## 三、关键概念（给初学者）

### (1) V4-Native 模式（当前默认）

- `SingleLightRagManager` 的 `@PostConstruct init()` 设置 `ready=false`，表示**不依赖 LightRAG Python 容器**
- 当前 demo 数据来源于之前的真单实例阶段 / DemoSeed 自建
- 后续接入 LightRAG 时：把 `init()` 改为真正起容器 + 探活，PostConstruct 不变
- 提问链路用 `SingleLightragClient` 调部署后的 `lightrag-server:9621`，传 `X-Workspace=topicId` 头

### (2) SingleLightragClient（与 LightRagClient 的关系）

- **SingleLightragClient**：单实例固定 baseUrl，封装 `/query/data` + `/query/stream` + `/health`
  - `queryData(workspace, query, mode, history)` —— 同步拿实体/关系/chunks/references
  - `queryStream(workspace, query, mode, history)` —— 流式 NDJSON
  - `mode=exact` 时走"零 LLM 检索"：mode=local + hl/ll_keywords 显式传 + only_need_context=true
- **LightRagClient**：V2 遗留，每个 sub_topic 一个容器，按 workspace 路由不同 baseUrl；当前**不主用**，保留注释作未来族池/编排后路
- **结论**：当前所有检索式问答走 `SingleLightragClient`（或 V4-Native 模式下走壳自实现）

### (3) Redis 占用锁（V4 新增）

- 创建主题 / 上传 / 改 prompt / AI 问答 这段时间不能让别人同时写
- `LightRagOccupancyService` 用 Redis `SETNX EX 60` 实现原子锁
- TTL=60 秒（防进程卡死锁泄漏）
- 拒绝时返 `busy: true` 让前端提示
- 未来 fork 落地后**整个 occupancy 锁可以删掉**（改 prompt 不重启，没有窗口期）

### (4) Neo4j 缓存（V4 新增）

- `StatsController.stats()` 每主题一次 COUNT(*) 查询多次
- `GraphCacheService` 把结果写 Redis（TTL 10 分钟），文件入库后 invalidate
- 读图卡不会被频繁请求

### (5) 对象存储 MinIO（V4 改造）

- 文件不再存本机磁盘 → `FileStorageService` 用 AWS SDK v2 PutObject 写 MinIO
- MinIO 是自编译镜像（DockerHub 拉不到 → 本地 Go 1.23.4 编译）
- 路径模式：`/{bucket}/{topicId}/{yyyymm}/{uuid}_{filename}`
- 桶名：`lightrag-v4`；凭据：`lightrag` / `LightRAG2026v4s3`
- console UI: http://localhost:9001/（用户 `lightrag`，密码 `LightRAG2026v4s3`）

### (6) MySQL 切换（V4 改造）

- 关系型 DB 切 MySQL（替 V2 Postgres）
- Flyway 自动跑 V1/V2/V3/V4 SQL（MySQL dialect）
- `application-prod.yml` profile 切换

### (7) 示范主题 DemoSeed（V4 特有）

- 每次后端启动，`DemoSeed.run()` 检查 MySQL 里有没有 `t_demo_lychee_v2`
- 没有就 INSERT 1 个 topic + 6 个 sub_topic（对应 V2 的 g01..g06 6 个 workspace）
- 这样前端首页永远有一个"荔枝示范"主题可以看，避免空数据库
- 6 个 sub_topic 的 `neo4jLabel` 直接写 V2 的 label 名（`g01_people_literature` 等），
  查 Neo4j 时直接命中 V2 历史数据

### (8) 子主题是"业务标签"，不是图谱边界

- `topic_file.sub_topic_id` 是**文档归属标签**（用户上传时打）
- `conversation.sub_topic_id` 是**会话归属标签**（提问时打）
- `topic_file.sub_topic_id` 不进 workspace、不进 Neo4j label、不进 LightRAG 任何路由表
- 提问时 `subTopicId` 真起作用：壳按 `sub_topic_id` 查 docId 集合 → 调 `/query/data` → 壳按 docId 集合过滤四类上下文（entity/relation/chunk/reference）→ 再生成
- **子主题永远不参与图谱隔离**——图谱按 topic 隔离，壳做"按子主题过滤"

---

## 四、迁移指南（V2 → V4）

| 维度 | V2 | V4 |
| --- | --- | --- |
| 容器 | 每 sub_topic 一 LightRAG | **V4-Native 模式不依赖容器**；桥接路径单 LightRAG |
| KV/Doc 库 | Postgres | MySQL |
| 文件存储 | 本机磁盘挂载 | MinIO（自编译 S3 兼容） |
| 图缓存 | 每次打 Neo4j | Redis 缓存 + invalidate |
| 创建主题 | 直接调 LLM | 占锁 + LLM + 写 prompt（**不重启**） |
| 占用锁 | 无 | Redis SETNX EX |
| 启动数据 | 手动初始化 | DemoSeed 自动建示范 |
| 外部端口 | Vite 5173 + LightRAG 9621-9627 | **只有 nginx 11800** |
| 子主题隔离 | 独立 workspace + 独立 Neo4j label | **业务标签**（壳层过滤） |
| 提示词配置 | 启动时加载 | **fork 路线**：按 workspace 抽时读（待 §6） |

---

## 五、常用文件跳转

- 想看"创建主题完整链路" → `controller/TopicController.java` + `service/topic/TopicService.java`
- 想看"上传文件到 MinIO" → `controller/UploadController.java` + `storage/FileStorageService.java`
- 想看"流式问答 SSE" → `controller/ChatController.java` + `client/SingleLightragClient.java`
- 想看"占用锁怎么实现" → `client/LightRagOccupancyService.java`
- 想看"自动示范数据" → `service/demo/DemoSeed.java`
- 想看"图缓存" → `cache/GraphCacheService.java`
- 想看"会话与历史注入" → `controller/ChatController.java` + `service/conversation/ConversationService.java`
- 想看"文档全文检索" → `controller/DocController.java` + `search/DocSearchService.java`
- 想看"块原文展示" → `controller/ChunkController.java` + `client/LightRagPgClient.java`

---

## 六、fork 路线：按 workspace 动态 prompt（V4 演进中）

> **本节描述未来状态**——代码尚未落，方案已定。正在 [lightrag/lightrag](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/lightrag/lightrag) 仓库 `feature/dynamic-extraction-prompt` 分支准备中。

### 目标

- 单 LightRAG 实例（保持 V4-Native 单实例理念）
- 每个主题（=workspace）有自己的抽取 prompt
- 改主题描述 = 改该主题的 prompt 文件 = **不重启容器**即时生效
- 不污染文档 chunk 文本

### 核心设计

- LightRAG 容器内**写死一个挂载路径** `/host_prompts/`
- 抽取时按 workspace 解析文件路径：
  ```
  /host_prompts/{workspace}.txt   ← 优先：该主题专属模板
  /host_prompts/_default.txt      ← 兜底：通用模板
  ```
- 每次抽取读文件，**带 mtime 缓存**——文件没改几乎零开销，文件改了下一个 chunk 自动生效
- 壳侧 `PromptProfileService.applyAndRestart()` 改造：
  - 删掉 `singleLightRagManager.restartContainer()` 调用
  - 删掉 `LightRagOccupancyService` 占用锁（不再有重启窗口期）
  - 改成：原子写 `/var/lightrag-v4/prompts/topic_{id}.txt`（写临时文件再 rename 防半截读）
- 镜像版本从 `ghcr.1ms.run/hkuds/lightrag:latest` 钉到具体 tag（fork 前提）

### 预期改动量

- LightRAG 侧：~80 行（主要集中在 `lightrag/prompt.py` + 抽取调用链把 workspace 透传）
- 壳侧：~30 行（PromptProfileService 改造 + 删 occupancy 相关）
- rebase 成本：低（钉版本后上游改这块频率不高）

### 不在本节范围

- "族级" 多实例（族池方案）：上一轮讨论过，作为 fork 上限形态保留，不在本节实现
- 抽取 prompt **替换** LightRAG 内置 prompt：仍走 PROMPT_DIR 加载族级基础 prompt + 主题级 instruction 叠加（前者走 PROMPT_DIR，后者未来按 §6 方案走容器内动态文件）
