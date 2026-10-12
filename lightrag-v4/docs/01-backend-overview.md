# 后端解读 —— V4 单 LightRAG 实例架构

> **目标**：让你打开 `lightrag-v4/backend/` 任何一个文件，
> 都能"知道自己在看什么 / 别的文件大概在做什么 / 一个 HTTP 请求进来会走哪些文件"。

V4 是相对 V2（多 LightRAG 容器方案）的"重构版"：
- 整个后端共用 **1 个** LightRAG 实例（`SingleLightRagManager`），而不是每 sub_topic 一容器
- workspace = topicId，LightRAG 自己按 topic 隔离
- 关系型 DB 用 MySQL（替 V2 的 Postgres）
- 文档对象存储用 **MinIO**（S3 兼容协议；本地编译的 alpine 镜像）
- 加 Redis 缓存 Neo4j 查询结果
- 加 Redis SETNX EX 占用锁（创建主题 / 上传 / 改 prompt 时短暂互斥）

---

## 一、目录全景

```
lightrag-v4/backend/
├── build.gradle                         # Gradle 依赖 + 插件
├── settings.gradle / gradle.properties
├── gradle-8.10.2/                      # vendored Gradle（容器内离线 build）
├── Dockerfile                          # 多阶段：Gradle build → JRE 运行时
└── src/main/
    ├── java/com/lightrag/v4/
    │   ├── V4LightragApplication.java   # 程序入口（main）
    │   │
    │   ├── cache/                      # ★ V4 新增：图渲染缓存
    │   │   └── GraphCacheService.java   # 把 Neo4j 实体/关系结果写 Redis（TTL）
    │   │
    │   ├── client/                     # 跟外部中间件对话的胶水
    │   │   ├── SingleLightRagManager.java       # ★ V4 重构：单 LightRAG 管理
    │   │   ├── LightRagOccupancyService.java     # ★ V4 新增：Redis SETNX EX 占用锁
    │   │   ├── RedisCacheClient.java             # ★ V4 新增：Lettuce 连接 Redis
    │   │   ├── Neo4jClient.java                  # Bolt 协议直连 Neo4j
    │   │   ├── LightRagClient.java               # HTTP 调用 LightRAG Python 服务
    │   │   ├── PostgresKvClient.java             # ★ V4 改造：连 MySQL（类名保留）
    │   │   ├── LlmClient.java                    # OpenAI 兼容 LLM（拆子主题 / 提炼 prompt）
    │   │   ├── QdrantVectorClient.java           # 向量检索（LightRAG 用）
    │   │   ├── EsClient.java                     # Elasticsearch（可选）
    │   │   ├── DockerOrchestrator.java           # docker-java SDK（可选起容器）
    │   │   └── Neo4jHealthIndicator.java         # Spring Boot 健康检查
    │   │
    │   ├── controller/                 # HTTP 入口
    │   │   ├── HealthController.java
    │   │   ├── TopicController.java             # ★ V4 加占用 + 调 prompt
    │   │   ├── ChatController.java              # ★ 加占用拒绝逻辑
    │   │   ├── GraphController.java              # ★ 加 /api/graph/sample
    │   │   ├── StatsController.java              # ★ 用 GraphCache 缓存
    │   │   ├── UploadController.java             # ★ 加占用拒绝 + MinIO
    │   │   └── OrchestratorController.java       # 子容器编排（备用）
    │   │
    │   ├── domain/                      # 实体类（MyBatis-Plus @TableName）
    │   │   ├── Topic.java
    │   │   ├── SubTopic.java
    │   │   ├── TopicFile.java                      # ★ V4 新增：文件映射
    │   │   └── IngestTrack.java                   # 抽取进度账本
    │   │
    │   ├── repository/mapper/           # MyBatis-Plus BaseMapper
    │   │   ├── TopicMapper.java
    │   │   ├── SubTopicMapper.java
    │   │   ├── TopicFileMapper.java              # ★ V4 新增
    │   │   └── IngestTrackMapper.java
    │   │
    │   ├── service/
    │   │   ├── topic/
    │   │   │   ├── TopicService.java              # 主题 CRUD + LLM 拆子主题
    │   │   │   └── PromptProfileService.java     # ★ V4 新增：动态 prompt + 重启
    │   │   ├── ingest/
    │   │   │   ├── IngestService.java             # ★ V4 单 LightRAG 流水线
    │   │   │   └── IngestTracker.java             # 进度账本（替换内存 ConcurrentHashMap）
    │   │   └── demo/
    │   │       ├── DemoSeed.java                  # 启动时自动建示范主题（t_demo_lychee_v2）
    │   │       └── DemoQueryService.java          # 示范主题 RAG 查询（绕开 LightRAG）
    │   │
    │   └── storage/
    │       └── FileStorageService.java            # ★ V4 重写：S3 兼容对象存储（MinIO）
    │
    └── resources/
        ├── application.yml              # Spring Boot 默认配置（dev 用 H2 + 文件系统）
        ├── application-prod.yml         # ★ V4 prod profile：MySQL + MinIO + Redis
        ├── schema.sql                   # H2 兼容（dev profile 自动跑）
        ├── db/migration/                # ★ Flyway 自动跑
        │   ├── V1__init.sql             # ★ 改 MySQL dialect
        │   └── V2__topic_file.sql       # ★ 改 MySQL dialect
        └── mapper/                      # 复杂 SQL XML（SubTopicMapper 等）
```

> **V4-minio 独立编译镜像**：源码在 `lightrag-v4/v4-minio/minio-master/`（GitHub 克隆），
> 用本地 Windows 安装的 Go 1.23.4 交叉编译 linux/amd64 静态二进制，
> 封装进 `v4-minio:latest` 镜像（alpine:3.20 + minio + 非 root 用户）。
> 详见 `docs/03-config-files-overview.md` 第 2 节。

---

## 二、请求全流程（示例）

### 「用户新建主题」→ `POST /api/topics`

1. **Nginx**（前端容器内）反代 `/api/topics` → `v4-backend:11450`
2. **TopicController.create()**
   - 检查 `LightRagOccupancyService.tryAcquire("create_topic", "user", 60)` —— 占用锁
   - 调 `TopicService.create()` 建主题 + 调 LLM 拆子主题 + 写 `topic`/`sub_topic` 表
   - 调 `PromptProfileService.applyAndRestart()`：
     - LLM 提炼"重点实体类型 + 抽取建议"
     - 拼 prompt 文件 → `/var/lightrag-v4/prompts/{topicId}.prompt.txt`
     - 调 `SingleLightRagManager.restartContainer()`（V4-Native 模式 noop）
   - `finally` 调 `occupancy.release()`
3. **TopicService.create()**
   - INSERT topic（`@TableName("topic")`）
   - 调 `LlmClient.splitSubTopics()` → 拿 3-6 个子主题
   - 批量 INSERT sub_topic
   - UPDATE topic.status='ready'

### 「用户上传文件」→ `POST /api/upload?topicId=xxx`

1. **Nginx** 反代 `/api/upload` → `v4-backend:11450/api/upload`
2. **UploadController.upload()**
   - `LightRagOccupancyService.tryAcquire("upload_file", user, 60)` —— 占用锁
   - 调 `FileStorageService.putObject(key, bytes, contentType)` —— 写到 MinIO
     - `S3Client` (AWS SDK v2) → `http://v4-s3:9000` (SigV4 签名)
     - MinIO bucket 自动创建（如不存在）
   - INSERT topic_file 行（含 status=pending + storagePath + contentHash）
   - 调 `IngestService.startIngest()` 异步抽实体
   - `finally` occupancy.release()
3. **IngestService.startIngest()**
   - `IngestTracker.updateStage(trackId, "reading")` —— 更新进度账本
   - 调 LightRAG extract / insert 实体到 Neo4j
   - 完成后 `status=extracted`；失败 `status=failed`
   - 调 `GraphCacheService.invalidate(topicId)` —— 失效缓存

### 「用户问 AI」→ `POST /api/chat/stream?topicId=xxx`（SSE）

1. **Nginx** 流式反代 → `v4-backend:11450/api/chat/stream`
2. **ChatController.chatStream()**
   - `LightRagOccupancyService.tryAcquire("chat_stream", user, 30)`
   - 写 SSE 响应头（`Content-Type: text/event-stream`）
   - 调 LightRagClient.streamQuery(topicId, query, mode) → 流式拿 NDJSON
   - 每帧转成 `data: {delta:...}\n\n` 推给浏览器
   - `finally` occupancy.release()

---

## 三、关键概念（给初学者）

### (1) 单 LightRAG 实例（V4 重构）

- V2：每个 sub_topic 一个 LightRAG 容器，按端口路由
- V4：整个后端共用 **1 个** LightRAG，workspace = topicId
- 看 `SingleLightRagManager.java` 顶部注释

### (2) Redis 占用锁（V4 新增）

- 创建主题 / 上传 / 改 prompt / AI 问答 这段时间不能让别人同时写
- `LightRagOccupancyService` 用 Redis `SETNX EX 60` 实现原子锁
- TTL=60 秒（防进程卡死锁泄漏）
- 拒绝时返 `busy: true` 让前端提示

### (3) Neo4j 缓存（V4 新增）

- `StatsController.stats()` 每主题一次 COUNT(*) 查询多次
- `GraphCacheService` 把结果写 Redis（TTL 10 分钟），文件入库后 invalidate
- 读图卡不会被频繁请求

### (4) 对象存储 MinIO（V4 改造）

- 文件不再存本机磁盘 → `FileStorageService` 用 AWS SDK v2 PutObject 写 MinIO
- MinIO 是自编译镜像（DockerHub 拉不到 → 本地 Go 1.23.4 编译）
- 路径模式：`/{bucket}/{topicId}/{yyyymm}/{uuid}_{filename}`
- 桶名：`lightrag-v4`；凭据：`lightrag` / `LightRAG2026v4s3`
- console UI: http://localhost:9001/（用户 `lightrag`，密码 `LightRAG2026v4s3`）

### (5) MySQL 切换（V4 改造）

- 关系型 DB 切 MySQL（替 V2 Postgres）
- Flyway 自动跑 V1/V2 SQL（MySQL dialect）
- `application-prod.yml` profile 切换

### (6) 示范主题 DemoSeed（V4 特有）

- 每次后端启动，`DemoSeed.run()` 检查 MySQL 里有没有 `t_demo_lychee_v2`
- 没有就 INSERT 1 个 topic + 6 个 sub_topic（对应 V2 的 g01..g06 6 个 workspace）
- 这样前端首页永远有一个"荔枝示范"主题可以看，避免空数据库
- 6 个 sub_topic 的 `neo4jLabel` 直接写 V2 的 label 名（`g01_people_literature` 等），
  查 Neo4j 时直接命中 V2 历史数据

---

## 四、迁移指南（V2 → V4）

| 维度 | V2 | V4 |
| --- | --- | --- |
| 容器 | 每 sub_topic 一 LightRAG | 全后端共用 1 个 |
| KV/Doc 库 | Postgres | MySQL |
| 文件存储 | 本机磁盘挂载 | MinIO（自编译 S3 兼容） |
| 图缓存 | 每次打 Neo4j | Redis 缓存 + invalidate |
| 创建主题 | 直接调 LLM | 占锁 + LLM + prompt 重启 |
| 占用锁 | 无 | Redis SETNX EX |
| 启动数据 | 手动初始化 | DemoSeed 自动建示范 |
| 外部端口 | Vite 5173 + LightRAG 9621-9627 | **只有 nginx 11800** |

---

## 五、常用文件跳转

- 想看"创建主题完整链路" → `controller/TopicController.java` + `service/topic/TopicService.java`
- 想看"上传文件到 MinIO" → `controller/UploadController.java` + `storage/FileStorageService.java`
- 想看"流式问答 SSE" → `controller/ChatController.java` + `client/LightRagClient.java`
- 想看"占用锁怎么实现" → `client/LightRagOccupancyService.java`
- 想看"自动示范数据" → `service/demo/DemoSeed.java`
- 想看"图缓存" → `cache/GraphCacheService.java`