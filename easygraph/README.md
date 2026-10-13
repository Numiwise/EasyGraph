# EasyGraph — 全栈本地开发平台

> Vue3 + Spring Boot 3 + 单 LightRAG 实例 + MySQL + Redis + 自制 S3 兼容对象存储

---

## 1. 项目定位

V4 是 V2（多 LightRAG 容器）的"重构版"：

| 维度       | V2 多容器                                  | V4 单容器                                                |
| ---------- | ------------------------------------------ | -------------------------------------------------------- |
| LightRAG   | 每个 sub_topic 一个容器                     | 全后端共用 **1 个** LightRAG 实例                        |
| 隔离方式   | 物理容器隔离                                | workspace=topicId 逻辑隔离                               |
| KV/Doc     | Postgres（g01..g06 workspace）             | MySQL（topic_file 映射）                                 |
| 对象存储   | 本地磁盘挂载到每个容器                      | S3 兼容对象存储（自制 mock / MinIO / AWS S3）            |
| 图渲染缓存 | 每次都打 Neo4j                              | Redis 缓存 + 文件入库 invalidate                         |
| 创建主题   | 直接调 LLM 拆子主题                        | 调 LLM 拆子主题 + **动态改 prompt + 重启 LightRAG**     |
| 写并发     | 不冲突                                      | LightRAG 占用锁（创建/上传/图问答写）                   |

设计目标：**让 LightRAG 当成一个唯一实例的抽取 + 图查询工具**；EasyGraph 后端在它外面做编排 / 缓存 / 持久化 / 权限。

---

## 2. 架构

```
┌──────────────────────────────────────────────────────────────────────────┐
│                          浏览器 (Vue3 + Element Plus)                     │
│   HomeView（主题卡片） / TopicView（子主题网格 + 上传 + 聊天 + 图谱）    │
└──────────────────────────────────────────────────────────────────────────┘
                                    │ nginx :11800
                                    ▼
┌──────────────────────────────────────────────────────────────────────────┐
│                  EasyGraph Spring Boot 后端 :11450                      │
│  ┌──────────────┐ ┌──────────────┐ ┌──────────────┐ ┌──────────────┐    │
│  │ TopicController│ │ UploadController│ │ ChatController│ │ StatsController│   │
│  └──────┬───────┘ └──────┬───────┘ └──────┬───────┘ └──────┬───────┘    │
│         │                │                │                │             │
│  ┌──────▼────────┐ ┌────▼─────────┐ ┌─────▼────────┐ ┌─────▼────────┐    │
│  │ TopicService  │ │ IngestService│ │ LightRagClient│ │ GraphCache   │    │
│  │ PromptProfile │ │ Filesystem→S3│ │ Neo4j Client  │ │ Service      │    │
│  └───────────────┘ └──────────────┘ └──────────────┘ └──────────────┘    │
└──────────────────────────────────────────────────────────────────────────┘
   │            │            │            │            │            │
   ▼            ▼            ▼            ▼            ▼            ▼
┌──────┐  ┌──────────┐  ┌────────┐  ┌──────────┐  ┌────────┐  ┌────────┐
│Neo4j │  │MySQL 8.0 │  │  S3    │  │  Redis   │  │Qdrant  │  │LightRAG│
│:7689 │  │  :33307  │  │ :9000  │  │  :6390   │  │ :6335  │  │ (容器)│
└──────┘  └──────────┘  └────────┘  └──────────┘  └────────┘  └────────┘
```

端口分配（V4 独立段，避开 V2 的 9621-9627 / V3 的 10621）：

| 服务       | 端口                  | 镜像 / 备注                       |
| ---------- | --------------------- | ---------------------------------- |
| Neo4j      | 7476 / 7689           | neo4j:5.26                         |
| Qdrant     | 6335 / 6336           | qdrant/qdrant:latest              |
| MySQL      | 33307                 | mysql:8.0（替 V2 的 Postgres）    |
| S3（mock） | 9000                  | 自制 python:3.11-slim 镜像        |
| Redis      | 6390                  | redis:7-alpine                    |
| EasyGraph 后端 | 11450            | easygraph-lightrag-backend:dev     |
| Vite dev   | 5173                  | 前端开发服务器                     |
| Nginx      | 11800                 | 反代（浏览器唯一入口）             |

---

## 3. 核心模块

### 3.1 单 LightRAG 实例（SingleLightRagManager）

- 整个后端共用一个 LightRAG 容器（`easygraph-lightrag-single`），端口 9721
- workspace 字段 = topicId，LightRAG 自己按 topic 隔离
- V4-Native 模式下容器由后端直接接管（不依赖 docker-java）

### 3.2 对象存储（FileStorageService）

**为什么换 S3？**
- 文件系统：扩容难、迁移难、不能跨实例复用
- S3 接口：业界标准（AWS / MinIO / 阿里 OSS 都兼容）
- 本机用自制 S3 mock（DaoCloud / DockerHub 在当前网络下没法拉 MinIO 镜像）

**object key 格式**：
```
{topicId}/{yyyyMM}/{uuid}_{safeName}
```

**实现**：`software.amazon.awssdk:s3:2.28.16` + path-style endpoint；启动时 `headBucket` + 兜底 `createBucket`。

### 3.3 Redis 缓存（GraphCacheService）

- 键格式：`v4:graph:{namespace}:{topicId}[:{paramHash}]`
- namespace：stats / sample / search
- 默认 TTL 600s（10 分钟），文件入库后 invalidate

**调用方**：
- `StatsController.stats()` → 整个 map 包 getOrLoad("stats", id, ...)
- `IngestService.runAsync()` 完成 → invalidateTopic(topicId)

### 3.4 动态 prompt + 占用锁（PromptProfileService + LightRagOccupancyService）

**创建主题流程**：
1. `TopicController.create()` 调 `LightRagOccupancyService.tryAcquire()` 占用
2. `TopicService.create()` 调 LLM 拆子主题 + 写 MySQL
3. `PromptProfileService.applyAndRestart()`：
   - 调 LLM 提炼"重点实体类型 + 抽取建议"
   - 拼模板写 prompt 文件到 `/var/lightrag-v4/prompts/{topicId}.prompt.txt`
   - 调 `SingleLightRagManager.restartContainer()`（V4-Native 模式 noop）
4. `finally` 块里 `release()` 释放占用

**占用期间拒绝**：
- `POST /api/upload` → 503 + 当前占用详情
- `POST /api/chat` / `/api/chat/stream`（非示范主题）→ 503
- `GET /api/topics/{id}/stats` 不受影响（用 Neo4j + Redis 缓存）
- `GET /api/graph/...` 不受影响（同上）

### 3.5 MySQL 迁移

- Flyway 自动跑 `db/migration/V1__init.sql` + `V2__topic_file.sql`
- DDL 用 MySQL dialect：JSONB→JSON，`ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci`
- Topic / SubTopic / TopicFile / IngestTrack 四张表

### 3.6 自制 S3 mock（easygraph-s3mock）

DockerHub / ghcr / DaoCloud 都拉不到 MinIO / Garage 等 S3 兼容镜像，所以用 `python:3.11-slim`（白名单里有）+ 自写 300 行 Python HTTP server。

实现：
- PUT/GET/HEAD/DELETE on `{bucket}/{key}`
- ListBuckets / ListObjects
- SigV4 签名透传（不强制验证；后端用 AWS SDK v2 直连可过）
- 数据目录 `/data/{bucket}/{key}`（挂载到 docker 卷 `v4_s3_data`）

---

## 4. 启动

```bash
cd e:\Trae_coding\lightRAG_agent\lightrag-deploy\easygraph

# 1) 起所有中间件（Neo4j / Qdrant / MySQL / S3 / Redis / Nginx）
docker compose -f docker-compose.yml up -d easygraph-mysql easygraph-s3 easygraph-redis easygraph-neo4j easygraph-qdrant easygraph-nginx

# 2) 构建并起后端（Dockerfile 多阶段构建，约 17 分钟）
docker build -t easygraph-lightrag-backend:dev ./backend
docker compose -f docker-compose.yml up -d easygraph-backend

# 3) 起前端
cd frontend
npm install
npm run dev

# 4) 浏览器访问
# 直接进前端 dev server：http://localhost:5173
# 或经 nginx：http://localhost:11800
```

### 验证基础设施

```bash
# MySQL
docker exec easygraph-mysql mysql -ulightrag -pLightRAG2026v4mysql -e "SHOW DATABASES;"

# S3 mock（ListBuckets）
curl http://127.0.0.1:9000/

# Redis
docker exec easygraph-redis redis-cli ping
```

---

## 5. 关键 API

| 方法 | 路径 | 说明 |
| ---- | ---- | ---- |
| GET  | `/api/topics`                  | 列全部未删主题 |
| POST | `/api/topics`                  | 创建主题（占用 LightRAG + 写 prompt + 重启） |
| GET  | `/api/topics/{id}`             | 单主题 + sub_topics |
| GET  | `/api/topics/{id}/stats`       | 主题统计（Redis 缓存） |
| GET  | `/api/topics/{id}/sub_topics`  | 子主题列表 |
| POST | `/api/upload?topicId=...`      | 上传文件（占用时拒绝） |
| GET  | `/api/files/{topicId}`         | 列某主题的文件 |
| POST | `/api/chat`                    | 同步问答（占用时拒绝） |
| POST | `/api/chat/stream`             | 流式问答（SSE） |
| GET  | `/api/graph/workspaces`        | 列 Neo4j workspace labels |
| GET  | `/api/graph/sample-entities`   | 采样某 label 的实体 |

---

## 6. 文件清单

```
easygraph/
├── docker-compose.yml         # 7 个服务（mysql/s3/redis/neo4j/qdrant/nginx/backend）
├── easygraph-nginx.conf       # nginx 反代配置
├── easygraph-s3mock/          # 自制 S3 mock
│   ├── server.py              # 300 行 Python HTTP server
│   └── Dockerfile             # 基于 python:3.11-slim
├── backend/                   # Spring Boot 3.3.5 + Java 23
│   ├── build.gradle           # MySQL 驱动 / Flyway / AWS SDK / 全部依赖
│   ├── Dockerfile             # 多阶段 build（Gradle → JRE）
│   └── src/main/
│       ├── java/com/lightrag/v4/
│       │   ├── V4LightragApplication.java
│       │   ├── cache/
│       │   │   └── GraphCacheService.java       ★ 新：Redis 缓存
│       │   ├── client/
│       │   │   ├── SingleLightRagManager.java   ★ 新增 restartContainer()
│       │   │   ├── LightRagOccupancyService.java ★ 新：占用锁
│       │   │   ├── RedisCacheClient.java        # Redis 客户端
│       │   │   ├── Neo4jClient.java             # Bolt 驱动
│       │   │   ├── LightRagClient.java          # HTTP 调 LightRAG
│       │   │   ├── LlmClient.java               ★ 新增 quickChat()
│       │   │   ├── PostgresKvClient.java
│       │   │   └── ... (其余 docker / es / qdrant)
│       │   ├── controller/
│       │   │   ├── TopicController.java         ★ 加占用 + prompt 重启
│       │   │   ├── UploadController.java        ★ 加占用拒绝
│       │   │   ├── ChatController.java          ★ 加占用拒绝
│       │   │   ├── StatsController.java         ★ 接 Redis 缓存
│       │   │   └── ... (其余 graph / health / orchestrator)
│       │   ├── service/
│       │   │   ├── topic/
│       │   │   │   ├── TopicService.java
│       │   │   │   └── PromptProfileService.java ★ 新：动态 prompt + 重启
│       │   │   ├── ingest/
│       │   │   │   ├── IngestService.java       ★ 加 invalidate
│       │   │   │   └── IngestTracker.java
│       │   │   └── demo/                       # 示范主题相关
│       │   ├── domain/                         # Topic / SubTopic / TopicFile / IngestTrack
│       │   ├── repository/mapper/              # MyBatis-Plus mapper
│       │   └── storage/
│       │       └── FileStorageService.java     ★ 重写为 S3 兼容
│       └── resources/
│           ├── application.yml                 ★ 加 s3 / mysql / redis
│           ├── application-prod.yml            ★ prod profile 切 MySQL + S3
│           ├── schema.sql                      # H2 兼容（dev profile）
│           ├── db/migration/
│           │   ├── V1__init.sql                ★ 改 MySQL dialect
│           │   └── V2__topic_file.sql          ★ 改 MySQL dialect
│           └── mapper/                         # MyBatis XML
└── frontend/                  # Vue3 + Element Plus + Vite
    └── src/
        ├── views/
        │   ├── HomeView.vue                    # 主题卡片首页（待重写）
        │   └── TopicView.vue                   ★ 重写：紫色子主题网格 + 返回顶部
        ├── composables/
        │   └── useNeo4j.js                     # Neo4j API
        └── api/
            └── chat.js                          # 流式问答客户端
```

---

## 7. 已知问题 / 待办

- [ ] **后端进程**：用户当前还在跑 PID 14480（旧 jar / H2 / 文件系统）。新代码已经编译成 `easygraph-lightrag-backend:dev` 镜像，但还没切到容器化的 easygraph-backend。需要：
  1. 停 PID 14480（释放 11450）
  2. `docker compose up -d easygraph-backend`（自动用新镜像 + MySQL + S3 + Redis）
- [ ] **前端 HomeView**：示范主题卡片 demo_seed 需要 EasyGraph 后端启动后由 `DemoSeed` 自动跑一遍 INSERT。当前还没法连到 MySQL 看效果。
- [ ] **占位 UI**：列表页新建主题的"对话框"待改成专门的"页面式"弹窗（独立路由或全屏 Drawer）。

---

## 8. 调试速查

```bash
# 看 easygraph-backend 启动日志
docker logs -f easygraph-backend

# 看 prompt 文件是否生成
docker exec easygraph-backend ls -la /var/lightrag-v4/prompts/

# 看 Redis 占用锁
docker exec easygraph-redis redis-cli get "v4:lightrag:busy"

# 看 Redis 缓存键
docker exec easygraph-redis redis-cli keys "v4:graph:*"

# 看 S3 bucket 内容
curl -s http://127.0.0.1:9000/lightrag-v4?list-type=2  # ListObjectsV2
```