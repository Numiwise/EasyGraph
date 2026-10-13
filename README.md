# LightRAG V4 — 通用主题聊天机器人

> 一个把"教师/资料员维护主题+文档"和"学生/其他用户用聊天机器人"打通的 SaaS 雏形。
>
> **Spring Boot 3 + MyBatis-Plus** 总后端，**Vue 3 + Element Plus** 前端，**LightRAG** 作为按需拉起的
> 知识库子实例，**Neo4j / Qdrant / PostgreSQL / Redis** 全部 docker compose 编排。
>
> 旧 V2 教学示范板（`lightrag-deploy` 上云）已独立运行，与本版本零耦合。

---

## 目录

- [核心特性](#核心特性)
- [架构总览](#架构总览)
- [一键启动](#一键启动)
- [端口分配](#端口分配)
- [开发工作流](#开发工作流)
- [关键设计决策](#关键设计决策)
- [V4 vs V2/V3 区别](#v4-vs-v2v3-区别)
- [FAQ](#faq)

---

## 核心特性

| 能力 | 实现 |
|---|---|
| **多主题 + 自动拆分子主题** | `POST /api/topics` → `langchain4j` OpenAI 兼容 LLM 拆 3-6 个子主题（可手动覆写） |
| **每个子主题独立 LightRAG 容器** | `docker-java` 3.4 + `ApacheDockerHttpClient`，端口从 `lightrag.port-pool.base` 起按需分配 |
| **文件自动归类 + 摄取** | 上传文件 → LLM 判断属哪个子主题 → 推到对应 LightRAG 容器；进度用 `/api/ingest/{trackId}` 轮询 |
| **多模式查询** | `pure-llm` / `rag`（LightRAG `/query/stream` 透传）/ `hybrid`（默认 rag） |
| **SSE 流式回答** | `POST /api/chat/stream` 返回 `text/event-stream`，前端 NDJSON 解码 |
| **持久化** | 业务表（Topic / SubTopic / TopicFile / Conversation 等）写 MySQL（prod profile；dev 调试用 H2 内存），KV/DocStatus 走 PostgreSQL，向量走 Qdrant，图谱走 Neo4j |
| **图谱可视化** | Neo4j 5.x Bolt 协议直连，按 workspace label 采样实体 |
| **缓存层** | Redis（查询结果缓存 + workspace 配置缓存） |

---

## 架构总览

```
                                ┌─────────────────────────────┐
                                │   浏览器                     │
                                │   http://localhost:5173      │
                                └─────────┬───────────────────┘
                                          │ Vite proxy /api/* → 11450
                                          ▼
            ┌──────────────────────────────────────────────────────────┐
            │  Spring Boot V4 (11450)                                    │
            │  ├─ /api/topics         CRUD + LLM autoSplit              │
            │  ├─ /api/upload         multipart 摄取管道                │
            │  ├─ /api/ingest/{tid}   管道进度轮询                      │
            │  ├─ /api/chat           同步 RAG / LLM 回答                │
            │  ├─ /api/chat/stream    SSE 流式回答                      │
            │  ├─ /api/graph/*        Neo4j workspace/entities 查询     │
            │  ├─ /api/orch/*         docker / es 编排端点             │
            │  └─ LlmClient           langchain4j OpenAI 兼容           │
            └──────────┬──────────────────────┬────────────────────────┘
                       │                      │
              ┌────────▼──────────┐   ┌────────▼─────────┐
              │ docker-java       │   │ Neo4jClient      │ ─ bolt://v4-neo4j:7687
              │ provision 起容器  │   │ EsClient         │ ─ http://v4-es:9200
              │                   │   │ QdrantVectorClient│ ─ http://v4-qdrant:6335
              │                   │   │ RedisCacheClient │ ─ v4-redis:6379
              │                   │   │ PostgresKvClient │ ─ jdbc:v4-postgres:5432
              └────────┬──────────┘   └──────────────────┘
                       │ docker.sock (npipe)
                       ▼
   ┌──────────────────────────────────────────────────────┐
   │  docker compose -f docker-compose.v4.yml up -d      │
   │  ├─ v4-neo4j    bolt 7689                            │
   │  ├─ v4-qdrant   grpc 6336                            │
   │  ├─ v4-postgres pg   5439                            │
   │  ├─ v4-redis    redis 6390                           │
   │  ├─ v4-nginx    reverse proxy 11800                  │
   │  └─ v4-lightrag-* (动态) 每个 sub_topic 一个实例       │
   │     ├─ g01_xxx  port 9721→9621                       │
   │     ├─ g02_xxx  port 9722→9621                       │
   │     └─ ...                                            │
   └──────────────────────────────────────────────────────┘
```

---

## 一键启动

### 前置依赖

- **Docker Desktop**（Windows / Mac / Linux，WSL2 后端）
- **JDK 23**（项目 toolchain 写死 23）
- **Node.js 18+**（前端）
- **Gradle 8.10.2**（项目自带 vendored，无需安装）

### 步骤

```powershell
# 1. 启动中间件（Neo4j / Qdrant / Postgres / Redis / Nginx）
cd lightrag-v4
docker compose -f docker-compose.v4.yml up -d

# 2. 启动后端（端口 11450）
cd backend
.\gradle-8.10.2\bin\gradle.bat bootRun

# 3. 启动前端（新开一个终端，端口 5173）
cd lightrag-v4\frontend
npm install    # 第一次需要
npm run dev
```

打开浏览器：

| URL | 用途 |
|---|---|
| http://localhost:5173 | **主入口**（Vite dev，前端 + proxy /api → 11450） |
| http://localhost:11800 | 备用入口（nginx 反代） |
| http://localhost:11450/api/health | 后端健康检查 |
| http://localhost:7476 | Neo4j 浏览器 |
| http://localhost:6335/dashboard | Qdrant 仪表板 |

### 一键停

```powershell
# 中间件
cd lightrag-v4
docker compose -f docker-compose.v4.yml down   # 不删 volume

# 杀掉所有 v4-lightrag-* 子实例
docker rm -f $(docker ps -q --filter name=v4-lightrag-)

# 后端：Ctrl+C 即可
```

---

## 端口分配（V4 独立段）

| 服务 | 端口 | 备注 |
|---|---|---|
| Spring Boot V4 | **11450** | 后端 |
| Vite dev | **5173** | 前端 |
| Nginx 反代 | **11800** | 备用入口 |
| Neo4j HTTP / Bolt | **7476 / 7689** | V4 独立 |
| Qdrant HTTP / gRPC | **6335 / 6336** | V4 独立 |
| PostgreSQL | **5439** | V4 独立 |
| Redis | **6390** | V4 独立 |
| LightRAG 子实例池 | **9721-** | docker-java 动态分配 |

**与其它版本隔离**：

| 系统 | V2 云端 | V3（已弃） | V4 |
|---|---|---|---|
| Neo4j bolt | 7687 | 17687（+10000 偏移）| **7689**（避开 V2 的 7687） |
| LightRAG 实例 | 9621-9627 | 10621+ | **9721+** |
| 后端 | 5806 反代 | 10086（+10000 偏移）| **11450** |

---

## 开发工作流

### 1. 创建一个主题

```bash
curl -X POST http://localhost:11450/api/topics \
  -H 'Content-Type: application/json' \
  -d '{"title":"苏轼《惠州一绝》与荔枝文化","description":"通过苏轼诗文理解荔枝文化","sub_topic_strategy":"llm_auto"}'
```

返回：

```json
{
  "ok": true,
  "topic": { "id": "t_xxx", "subTopicCount": 5, "status": "ready" },
  "sub_topics": [
    { "id": "st_001", "name": "苏轼贬谪惠州", "neo4jLabel": "g01_t_xxx", ... },
    ...
  ]
}
```

LLM 自动拆出 3-6 个子主题，每个分到独立 Neo4j label（`g01_xxx`, `g02_xxx`, ...）。

### 2. 给子主题起 LightRAG 容器

```bash
curl -X POST "http://localhost:11450/api/orch/provision?subTopicId=st_001"
# → {"ok":true, "hostPort":9721, "baseUrl":"http://127.0.0.1:9721"}
```

容器 `v4-lightrag-st_001` 启动，监听宿主机 9721 → 容器内 9621。

### 3. 上传文件

```bash
curl -X POST -F "files=@lychee.txt" \
  "http://localhost:11450/api/upload?topicId=t_xxx"
# → {"trackIds":["trk_xxxx"], ...}
```

LLM 自动分类 → 推到对应子主题容器 → 进度可轮询：

```bash
curl "http://localhost:11450/api/ingest/trk_xxxx"
# → {"stage":"uploading_to_lightrag","progress":60,...}
```

### 4. 聊天

```bash
# 同步
curl -X POST "http://localhost:11450/api/chat?topicId=t_xxx" \
  -H 'Content-Type: application/json' \
  -d '{"query":"日啖荔枝三百颗的典故？","mode":"rag"}'

# 流式 SSE
curl -N -X POST "http://localhost:11450/api/chat/stream?topicId=t_xxx" \
  -H 'Content-Type: application/json' \
  -d '{"query":"...","mode":"rag"}'
```

### 5. 查看图谱

```bash
# 列出所有 workspace
curl http://localhost:11450/api/graph/workspaces
# 采样某 workspace 的前 10 个实体
curl "http://localhost:11450/api/graph/entities?label=g01_t_xxx&limit=10"
```

---

## 关键设计决策

### 子主题 = 独立 LightRAG 实例

| 选项 | 原因 |
|---|---|
| ✅ **每个 sub_topic 一个容器** | 资源隔离；上传文件后只需重启单实例；故障爆炸半径小 |
| ❌ 全部塞同一 LightRAG | workspace 之间互相污染；并发摄取会卡 |
| ❌ 子主题 = Neo4j label | 抽取/检索的代码路径仍共享，无法做资源配额 |

### Master 是虚拟视图

V4 没有"master 容器"。所有查询结果 = 多个 sub_topic 容器的 union，前端在 `queryData` 时合并。
（这是 V3 的设计沿用，避免 master 抽取冗余 6 倍数据。）

### 文件归类 = LLM 自动

| 选项 | 原因 |
|---|---|
| ✅ **LLM classify** | 上传前 800 字给 LLM 看哪种子主题最匹配；接受 fallback（取第一个） |
| ❌ 让教师手动选 | 体验差，每个文件都要选一次 |
| ❌ 按文件路径/正则 | 不通用 |

### MyBatis-Plus 持久化 Topic / SubTopic

业务表（Topic / SubTopic 等）走 MyBatis-Plus + MySQL（prod profile，Flyway 管 schema；dev 调试才用 H2 内存）。
LightRAG 自己的 KV / DocStatus 走 PostgreSQL 容器。
Neo4j 图谱走专用 Neo4j 容器。
向量走 Qdrant 容器。

四层存储各管各的，**不互相替代**。

---

## V4 vs V2/V3 区别

| 维度 | V2（云端运行） | V3（已弃用） | V4（本版本） |
|---|---|---|---|
| 主题模型 | 7 个固定 workspace | 1 master + 6 固定 | **N 个动态 sub_topic** |
| 后端框架 | FastAPI Python | FastAPI Python | **Spring Boot 3 + Java 23** |
| 持久化 | Postgres + Neo4j | Postgres + Neo4j | **MyBatis-Plus + MySQL + Neo4j + PG + Qdrant + Redis** |
| 前端 | Vue 3 SPA | Vue 3 SPA | **Vue 3 + Element Plus + Vite** |
| 编排 | docker compose | docker compose | **docker compose 中间件 + docker-java 动态 LightRAG** |
| LLM | Python `openai` SDK | Python `openai` SDK | **langchain4j 0.36 Java SDK** |
| 上传管道 | Python 后台线程 | Python 后台线程 | **Spring `@Async` + IngestTracker 进度** |
| 流式回答 | FastAPI NDJSON | FastAPI NDJSON | **Spring SSE (`text/event-stream`)** |
| 图谱查询 | Bolt 协议直连 | Bolt 协议直连 | **Bolt 协议直连** |
| 多租户 | ❌ | ❌ | **预留（Topic 字段）** |

**V4 与 V2 严格独立**：端口不重叠、数据卷不共享、Neo4j 实例独立。

---

## 项目结构

```
lightrag-deploy/
├── lightrag-v4/
│   ├── backend/                          Spring Boot 主项目
│   │   ├── build.gradle                  Gradle 构建脚本
│   │   ├── gradle-8.10.2/                Vendored Gradle（不提交）
│   │   └── src/main/
│   │       ├── java/com/lightrag/v4/
│   │       │   ├── V4LightragApplication.java
│   │       │   ├── client/               外部服务客户端
│   │       │   │   ├── Neo4jClient.java         Neo4j Bolt 封装
│   │       │   │   ├── LlmClient.java           langchain4j ChatModel
│   │       │   │   ├── LightRagClient.java      LightRAG HTTP 胶水
│   │       │   │   ├── DockerOrchestrator.java  docker-java 起容器
│   │       │   │   ├── QdrantVectorClient.java  向量库 (HTTP REST)
│   │       │   │   ├── PostgresKvClient.java    KV / DocStatus (JDBC)
│   │       │   │   ├── RedisCacheClient.java    缓存 (Lettuce)
│   │       │   │   └── EsClient.java            ES 关键词 (Java Client 8.x)
│   │       │   ├── controller/           REST 端点
│   │       │   │   ├── HealthController.java    /api/health, /api/hello
│   │       │   │   ├── TopicController.java     /api/topics/*
│   │       │   │   ├── GraphController.java     /api/graph/*
│   │       │   │   ├── ChatController.java      /api/chat + /api/chat/stream
│   │       │   │   ├── UploadController.java    /api/upload + /api/ingest/{id}
│   │       │   │   └── OrchestratorController.java /api/orch/*
│   │       │   ├── domain/               实体
│   │       │   │   ├── Topic.java              @TableName("topic")
│   │       │   │   └── SubTopic.java           @TableName("sub_topic")
│   │       │   ├── repository/mapper/    MyBatis-Plus Mapper
│   │       │   └── service/
│   │       │       ├── topic/TopicService.java        主题 CRUD + LLM autoSplit
│   │       │       └── ingest/IngestService.java      上传管道 (@Async)
│   │       └── resources/
│   │           ├── application.yml        配置
│   │           ├── schema.sql             H2 表结构
│   │           └── mapper/SubTopicMapper.xml
│   ├── frontend/                         Vue 3 + Element Plus
│   │   ├── package.json
│   │   ├── vite.config.js                 dev server + /api proxy
│   │   └── src/
│   │       ├── main.js
│   │       └── App.vue                    单文件版 UI（主题/上传/聊天/图谱/状态）
│   ├── docker-compose.v4.yml              中间件编排
│   └── v4-nginx.conf                      11800 反代配置
├── 知识图谱/                              荔枝文化原始资料 + Markdown 转写（V4 demo 数据）
├── .gitignore
├── .env                                   V2 凭据（仅参考）
├── .env.example
└── README.md                              本文件
```

---

## FAQ

### Q1. 重启 V4 后 Topic 数据丢了？
**A**：先确认跑的是哪个 profile。**生产部署（docker compose）走 prod profile = MySQL**（`v4-mysql:33307`），数据持久，重启不丢。只有 `gradle bootRun` 直跑（默认 dev profile）才用 H2 内存（`jdbc:h2:mem:lightrag_v4`），重启清空——那是本地调试设计。若 dev 下也想保留数据，改 `application.yml` 用 `jdbc:h2:file:./data/lightrag_v4`（文件模式）。

### Q2. 提示 "docker.sock 无法连接"？
**A**：Windows Docker Desktop 默认走 `npipe:////./pipe/docker_engine`。
Linux / WSL2 走 `unix:///var/run/docker.sock`。`DockerOrchestrator.reachable()` 检查连通性。

### Q3. 上传文件 LLM classify 错了？
**A**：当前 fallback 是"取第一个 sub_topic"。要看 LLM 给了什么编号，把文件 sample 加长到 > 800 字。

### Q4. LightRAG 容器内的 storage 没切到 V4 的 PG / Qdrant？
**A**：每个 LightRAG 实例启动时环境变量已传 `POSTGRES_HOST=v4-postgres` 等，
但需要 LightRAG 容器内的 .env 模板正确接收（LightRAG 0.x→1.x 的环境变量名有变化）。
当前 demo 容器内仍用默认 JsonKVStorage / NanoVectorDBStorage。要切需查具体版本的 README。

### Q5. 怎么连到 V2 云端看它还活着？
**A**：腾讯云 IP `1.14.192.68`，通过本地 SSH key 登录 root（已配置）。
云端 lightrag-server / neo4j / qdrant / postgres 与 V4 完全独立。

### Q6. ES (Elasticsearch) 容器没起？
**A**：默认 `docker-compose.v4.yml` 不含 ES（镜像下载慢、内存吃紧）。
ES 客户端代码就绪（`EsClient.java`），需要时单独起：
```powershell
docker run -d --name v4-es -p 9210:9200 -e discovery.type=single-node \
  -e xpack.security.enabled=true -e ELASTIC_PASSWORD=LightRAG2026v4es \
  docker.elastic.co/elasticsearch/elasticsearch:8.15.0
```

### Q7. 怎么让 V4 真正承载生产流量？
**A**：当前是开发框架，缺口：
- 鉴权 / 用户体系（v1.1 接入）
- 多租户隔离（topic → user_id FK）
- ~~H2 换 MySQL~~（已完成：prod profile 走 MySQL + Flyway）
- LightRAG 容器 storage 切到 V4 PG/Qdrant（环境变量确认）
- ES 容器（关键词搜索）
- 真实部署：`docker compose up -d` 拉后端镜像（bootJar 产物），nginx 在前面。
