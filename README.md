# EasyGraph —— 图谱增强检索生成（GraphRAG）平台

> 一个把"教师/资料员维护主题 + 文档"与"学生/其他用户用聊天机器人提问"打通的 SaaS 雏形。
>
> **Vue 3 + Element Plus** 前端，**Spring Boot 3 + MyBatis-Plus + Flyway** 业务壳，
> **LightRAG** 单实例检索引擎，**FastAPI + langgraph** LLM 网关，
> **MySQL / PostgreSQL / Qdrant / Neo4j / Redis / MinIO / Elasticsearch / RabbitMQ** 全部由一份
> `docker compose` 编排。

项目全部制品、容器、数据卷、包名均**不带版本号**，统一个人前缀 `easygraph`。

---

## 目录

- [架构总览](#架构总览)
- [存储分工](#存储分工)
- [端口分配](#端口分配)
- [快速启动](#快速启动)
- [目录结构](#目录结构)
- [关键设计决策](#关键设计决策)
- [文档索引](#文档索引)
- [开源许可与致谢](#开源许可与致谢)
- [FAQ](#faq)

---

## 架构总览

四个层次，浏览器只与最外层 nginx 打交道：

```
                             ┌────────────────────────────┐
                             │  浏览器                      │
                             └──────────────┬─────────────┘
                                            │ http://localhost:12800
                                            ▼
              ┌───────────────────────────────────────────────────────┐
              │  frontend（nginx，容器内 10200 / 宿主 12800）           │
              │  ├─ /             Vue3 静态站点（gzip + 长缓存）        │
              │  └─ /api/*        → upstream backend:11450            │
              └───────────────────────────┬───────────────────────────┘
                                          │ easygraph-net
                                          ▼
              ┌───────────────────────────────────────────────────────┐
              │  backend（Spring Boot，11450，不对外发布）              │
              │  ├─ 业务壳：主题 / 子主题 / 文档 / 会话 / 台账          │
              │  ├─ 管线：ExtractPipeline / AnswerPipeline + 进度       │
              │  ├─ 队列：RabbitMQ（手动 ack）+ 单 worker 线程          │
              │  └─ 客户端：LlmClient（优先 llm-service，失败回退直连） │
              └───────┬───────────────────────────┬───────────────────┘
                      │                           │
                      ▼                           ▼
        ┌──────────────────────────┐   ┌──────────────────────────┐
        │  llm-service (18000)      │   │  lightrag (19621)         │
        │  FastAPI + langgraph      │   │  单实例 / 单 workspace    │
        │  OpenAI 兼容统一网关       │   │  all_topics + label 切片  │
        └──────────────────────────┘   └──────────────────────────┘
```

一句话分工：**LightRAG 只当"抽取 + 图检索"工具；编排、缓存、持久化、权限、
主题隔离全部在 Java 壳外面做。**

---

## 存储分工

严格隔离，互不复用：

| 存储 | 归属 | 内容 |
|---|---|---|
| **MySQL**（库 `easygraph`） | 壳专用 | `topic` / `sub_topic` / `topic_file` / `conversation` / `message` / `ingest_track` / `qa_trace` / `pipeline_run` / `service_log` |
| **PostgreSQL**（库 `lightrag`） | LightRAG 专用 | `PGKVStorage` + `PGDocStatusStorage`（**不存向量**） |
| **Qdrant**（collection `lightrag-vectors`） | LightRAG 专用 | `QdrantVectorDBStorage` |
| **Neo4j** | LightRAG 专用 | `Neo4JStorage`，真图谱 |
| **Elasticsearch**（索引 `lightrag-doc-files`） | 壳 | 文档关键词检索 |
| **MinIO / S3**（bucket `easygraph`） | 壳 | 原始文件 |
| **Redis** | 壳 | 图 stats / 实体搜索缓存 + 抽取占用锁（**不再承担队列**） |
| **RabbitMQ**（交换机 `easygraph.pipeline`） | 壳 | 抽取管线任务队列（手动 ack + 崩溃重投） |

壳的业务元数据全在 MySQL 关系型表里，当前规模无需额外引入文档数据库。

---

## 端口分配

| 服务 | 宿主端口 | 容器内 | 说明 |
|---|---|---|---|
| `frontend` | **12800** | 10200 | nginx + 静态站点，唯一对外入口 |
| `backend` | — | 11450 | 仅 `expose`，经 nginx 反代 |
| `llm-service` | **18000** | 8000 | LLM 统一网关 |
| `lightrag` | **19621** | 9621 | 检索引擎 |
| `neo4j` | **17476** / **17689** | 7474 / 7687 | HTTP / Bolt |
| `qdrant` | **16335** / **16336** | 6333 / 6334 | HTTP / gRPC |
| `mysql` | **33308** | 3306 | 壳业务库 |
| `postgres` | **5433** | 5432 | LightRAG KV |
| `redis` | **6391** | 6379 | 图缓存 / 占用锁 |
| `rabbitmq` | **5673** / **15673** | 5672 / 15672 | AMQP / 管理 UI |
| `s3` | **19000** / **19001** | 9000 / 9001 | MinIO API / 控制台 |
| `elasticsearch` | **19200** | 9200 | 文档关键词检索 |

---

## 快速启动

### 前置依赖

- Docker Desktop（Windows / Mac / Linux，WSL2 后端）
- JDK 23
- Node.js 18+
- Go 1.24+（仅构建 MinIO 镜像时需要）

### 全部容器化（推荐）

```powershell
cd easygraph
.\local-start.ps1
```

该脚本会依次做：检查 docker / `.env` / 端口占用 → 构建 4 个本地镜像
（lightrag、llm-service、backend、frontend）→ `docker compose up -d` → 自检。

首次启动要等各服务健康检查通过（1~2 分钟），然后访问
<http://localhost:12800>。

> **MinIO 需先自行准备**：`s3` 服务用的 `easygraph-minio:latest` 是本地构建的镜像，
> 其源码不入仓库（上游 MinIO 已归档、官方镜像已撤下，没有现成镜像可拉）。
> 新机器上先跑一次：
>
> ```powershell
> cd easygraph\minio
> .\fetch-minio-src.ps1                        # 拉上游源码（约 36MB）
> .\build-linux.ps1                            # 编译 linux/amd64 静态二进制
> docker build -t easygraph-minio:latest .
> ```
>
> 没有 Go 1.24+ 时可用容器编译：`docker run --rm -v "${PWD}:/src" -w /src golang:1.24-alpine go build -o minio-master/minio-linux -tags=kqueue,dev .`
> 细节见 [`easygraph/minio/README.md`](easygraph/minio/README.md)。

> 为什么 backend 要单独构建？因为它的 `build:` 段没有写进 compose（镜像里已经
> 是编译好的 jar），`docker compose --build` 不会替你编译 Java。想手动分步：

```powershell
cd easygraph\backend
.\gradle-8.10.2\bin\gradle.bat bootJar --no-daemon
docker build -f Dockerfile.fast -t easygraph-backend:latest .
```

> 全新机器/CI 没有本地 gradle 缓存时，用多阶段镜像 `Dockerfile`（容器内自己编译）：
> `docker build -t easygraph-backend:latest .`

### 本地开发（前端热更新）

```powershell
# 1) 起中间件（不含 backend / frontend）
cd easygraph
docker compose -p easygraph -f docker-compose.yml up -d neo4j qdrant mysql redis s3 elasticsearch rabbitmq postgres lightrag llm-service

# 2) 起后端（vendored gradle）
cd backend
.\gradle-8.10.2\bin\gradle.bat bootRun

# 3) 起前端（新终端）
cd ..\frontend
npm install
npm run dev
```

### 停止

```powershell
cd easygraph
docker compose -p easygraph -f docker-compose.yml down   # 保留数据卷
```

---

## 目录结构

```
lightrag-deploy/
├── easygraph/                     # 部署与源码主体
│   ├── docker-compose.yml         # 12 个服务，唯一部署入口
│   ├── local-start.ps1            # 一键：构建 4 个镜像 → 起栈 → 自检
│   ├── backend/                   # Spring Boot 业务壳（com.lightrag.easygraph）
│   │   ├── Dockerfile             # 多阶段构建（容器内跑 Gradle，全新机器/CI 用）
│   │   ├── Dockerfile.fast        # 复用本地已打的 jar（日常快速重建）
│   │   └── src/main/resources/db/migration/   # Flyway V1 ~ V13
│   ├── frontend/                  # Vue3 + Element Plus + Vite + nginx
│   ├── llm-service/               # FastAPI + langgraph LLM 网关
│   ├── lightrag/                  # upstream LightRAG fork（prompt 热加载改造，随仓库提交）
│   ├── minio/                     # MinIO 本地构建（源码不入库，fetch-minio-src.ps1 自行获取，AGPL-3.0）
│   ├── scripts/                   # demo 数据构建脚本
│   ├── data/demo/                 # 演示语料（大学物理 4 篇 Markdown）
│   └── README.md                  # 子项目速览
├── docs/PROJECT_GUIDE.md          # 完整技术手册（架构 / 目录 / 设计 / 流程 / 排障）
├── .env.example                   # 环境变量模板（复制成 .env 使用）
├── THIRD_PARTY_NOTICES.md         # 第三方组件清单与开源许可说明
├── LICENSE                        # 本项目 MIT 许可
└── README.md                      # 本文件
```

---

## 关键设计决策

### 单例 LightRAG + `all_topics` 一张大图 + label 切片

不给每个子主题起独立容器（旧方案要 docker-java 动态拉起实例，运维复杂、
跨主题检索做不到）。现在只有一个 workspace `all_topics`，主题与子主题通过
Neo4j 标签 `topic_<id>` / `sub_<id>` 切片，前端按标签取子图。

### 抽取入队，回答不入队

| 管线 | 是否入队 | 原因 |
|---|---|---|
| 抽取（上传 / 重抽） | **是** | 后台任务，分钟级，可以排队；一个 worker 串行防打爆 LLM |
| 回答 | **否** | 交互式请求，让用户排在别人文档后面不可接受，走 HTTP 线程同步 |

队列用 **RabbitMQ**（`RabbitPipelineClient` + `RabbitPipelineConfig`）：
交换机 `easygraph.pipeline` 直连队列 `easygraph.pipeline.extract`，消息体只有
`pipeline_run.id`。消费者 `acknowledge-mode=manual` + `prefetch=1`，处理完才
`basicAck`；壳进程崩溃时未确认消息由 broker 自动重投，壳不再自己维护
`processing` 列表。队列设 `x-max-length`，满时拒绝投递，接口返回 503。
Redis 只保留图缓存与抽取占用锁。

### 所有 AI 能力收口到 llm-service

Java 壳不持有提示词、不直连模型，所有生成、重排、描述、归类、摘要、关键词检索
都经 `LlmServiceClient` 调 `llm-service`（18000）；真实模型 Key 只存在于该容器。
LightRAG 的 LLM / Embedding / Rerank 也指向它的 `/v1/*` 代理。

### 多路召回：图谱 + 向量 + BM25 关键词

`llm-service` 用 `bm25s` 建持久化倒排索引（`jieba` 中文分词），索引落
`easygraph_llm_storage` 卷，重启直接加载；语料由 Java 的 `/api/chunks/corpus`
提供，文档抽取完成自动重建。问答支持 `mix` / `mix_bm25` / `naive_bm25` /
`bm25` / `hybrid` / `local` / `global` / `naive` / `exact` / `llm` 十种模式。

### 提示词归档 + 热加载

每个主题的自定义抽取提示词以 YAML 归档在卷 `easygraph_prompts`，
抽取前原子复制成激活文件 `{PROMPT_DIR}/entity_type/all_topics.yml`，
LightRAG 侧热加载，无需重启容器。

---

## 文档索引

| 文档 | 内容 |
|---|---|
| [docs/PROJECT_GUIDE.md](docs/PROJECT_GUIDE.md) | **完整技术手册**：项目定位、目录地图、存储分工、核心设计、四条主流程、十种问答模式与 BM25、前端、llm-service、错误码、部署运维、使用手册、改代码索引、已知限制 |
| [USER_GUIDE.md](USER_GUIDE.md) | **用户使用说明书**（V2.3–V4 界面，保留旧链接可访问；V5 差异见技术手册） |
| [easygraph/README.md](easygraph/README.md) | 子项目速览：启动命令、命名约定、关键 API |
| [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) | 第三方组件与开源许可 |

先读技术手册；要动手时直接查手册第 14 节「按任务找代码」。

---

## 开源许可与致谢

本项目自有代码以 **MIT** 发布（见 [LICENSE](LICENSE)），但站在大量开源项目肩上：

| 类别 | 代表组件 | 许可证 |
|---|---|---|
| 检索引擎 | LightRAG（含本项目 prompt 热加载改造） | MIT |
| 图 / 向量 / KV | Neo4j Community、Qdrant、PostgreSQL + pgvector | GPL-3.0、Apache-2.0、PostgreSQL License |
| 业务库 / 缓存 / 队列 | MySQL、Redis、RabbitMQ | GPL-2.0+FOSS、RSALv2/SSPLv1、MPL-2.0 |
| 检索 / 对象存储 | Elasticsearch、MinIO | SSPL/ELv2、AGPL-3.0 |
| 应用框架 | Spring Boot、MyBatis-Plus、FastAPI + langgraph、Vue 3 + Element Plus | Apache-2.0、Apache-2.0、MIT、MIT |

完整清单（含每个依赖的许可证与义务）见 **[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)**。

三条需要留意的：

- **MinIO 是 AGPL-3.0**：若把本系统作为公网服务对外提供，需向用户提供 MinIO 对应源码
  （本项目未修改它，给出上游地址即可）。
- **Elasticsearch 是 SSPL / Elastic License 2.0**：不能把 ES 本身作为托管服务转售。
- **Redis 7.4+ 改为 RSALv2 / SSPLv1**：本项目的用法（缓存 + 锁）内部部署无义务；
  需要完全宽松许可时把镜像固定为 `redis:7.2-alpine`。

新增依赖或升级镜像 tag 时，请同步更新 `THIRD_PARTY_NOTICES.md`。

---

## FAQ

### Q1. 重启后主题数据丢了？

生产部署走 `prod` profile，业务表在 MySQL 容器里，数据卷持久，重启不丢。
只有本地 `bootRun` 不带 profile 时才会用内存模式——那是调试用的。

### Q2. 页面打开是白屏 / 502？

先看容器健康：`docker ps --filter name=easygraph`。`backend` 不对外发布端口，
必须经 nginx；直接访问 `11450` 在宿主机上是打不通的。

### Q3. 上传文档后一直停在排队？

说明抽取 worker 没在消费。按顺序查三处：

1. `docker exec easygraph-rabbitmq rabbitmqctl list_queues name messages` 看
   `easygraph.pipeline.extract` 的堆积数是否只增不减；
2. 管理 UI <http://localhost:15673>（账号见 `.env` 的 `RABBITMQ_USER`）看 consumer 是否在线；
3. `docker logs easygraph-backend --tail=100` 看 `pipeline-extract-worker` 是否报错。

若 worker 开关被关掉（`easygraph.pipeline.worker-enabled=false`），队列不会启动消费者，
消息会一直留在 broker 里——这是设计行为，不是故障。

### Q4. Qdrant / Neo4j / PostgreSQL 各管什么？

Qdrant 存向量，Neo4j 存图，PostgreSQL 存 LightRAG 的 KV 与文档状态。
PostgreSQL **不存向量**。壳的业务数据一律不进这三者（见[存储分工](#存储分工)）。

### Q5. Elasticsearch 起不来？

ES 内存占用较大，单机部署时确认 Docker Desktop 已分配足够内存
（建议 8 GB 以上）。索引由后端按需创建，无需手工初始化。

### Q6. 为什么用 RabbitMQ 而不是 Kafka？

因为这里的语义是**任务分发**，不是事件流：

- 一条抽取任务只需被**一个** worker 执行一次 → 队列（RabbitMQ）天生如此；
- 需要"处理中崩溃就重投" → AMQP 手动 ack 直接提供，壳不用自己写；
- 需要"队列满就拒绝新任务" → `x-max-length` + `reject-publish` 一条参数搞定。

Kafka 的强项是分区顺序、多订阅者回放、海量事件留存，本场景一条都用不上，
只会多出 ZooKeeper/KRaft 运维成本。等将来要做"抽取过程事件流审计"再考虑。
