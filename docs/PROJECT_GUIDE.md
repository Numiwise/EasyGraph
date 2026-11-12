# EasyGraph 技术手册

> 一份文档看懂 EasyGraph：它做什么、怎么跑、为什么这样设计、要改哪里。
>
> 适用版本：当前 `dev/v5` 分支代码。文档描述的是**代码实际行为**，不是历史方案。

---

## 0. 怎么读这份文档

三条建议：

1. **第一次接触**：按顺序读 §1 → §2 → §3 → §4，先建立"这个系统由哪些东西组成"的地图。
2. **要跑起来**：直接看 §12 部署与运维、§13 使用手册。
3. **要改代码**：看 §5 核心设计理解约束，再查 §14「按任务找代码」。

读完文档再打开代码，你应该能回答四个问题：

- 这个功能落在哪个容器、哪个类？
- 数据写进了哪个存储、哪张表？
- 为什么不能简单改成另一种写法？
- 改动会连带影响哪些地方？

---

## 1. 项目是什么

### 1.1 一句话

**EasyGraph 是一个面向学科教学的知识图谱增强问答系统（GraphRAG）**：教师上传教材文档，系统用大模型自动抽取实体与关系、构建知识图谱；学生提问时，系统先检索（图谱 / 向量 / 关键词），再让大模型基于证据作答，并给出可回溯的原文引用。

### 1.2 它解决的问题

| 教学场景的痛点 | 系统的做法 |
|---|---|
| 知识点零散，难形成结构化认知 | 上传文档 → LLM 抽取实体/关系 → 可视化图谱 |
| 大模型直接回答容易编造、没有出处 | 答案必须基于召回片段生成，附 `[n]` 引用，可跳原文 |
| 教师跨教材备课工作量大 | 一个主题挂多份文档，统一抽取进同一张主题图 |
| 传统知识图谱依赖人工标注 | LLM 自动抽取 + 主题级提示词约束口径 |
| 单一向量检索召回率低、缺结构关联 | 图检索 / 向量检索 / BM25 关键词多路召回 + 重排 |
| 学科抽取口径差异大（物理重公式、历史重人物） | 每个主题一份抽取提示词，热加载生效 |
| 数据隐私要求 | 全部中间件容器化自部署，不依赖第三方 SaaS |

### 1.3 四个组成角色

| 角色 | 容器 | 职责 | 明确不做什么 |
|---|---|---|---|
| **前端** | `easygraph-frontend` | Vue 3 单页应用，页面、图谱渲染、流式问答展示 | 不直连任何数据库/检索引擎 |
| **业务壳** | `easygraph-backend` | Spring Boot：主题/文档/会话/台账、管道编排、队列、权限边界 | 不持有提示词、不直连大模型 |
| **AI 服务** | `easygraph-llm-service` | FastAPI + langgraph：提示词、生成、重排、BM25、厂商代理 | 不碰业务库，不写 MySQL/Neo4j |
| **检索引擎** | `easygraph-lightrag` | LightRAG fork：实体关系抽取、图谱/向量召回 | 不生成最终答案、不认识"主题" |

一句话分工：**LightRAG 只当"抽取 + 召回"工具；编排、持久化、主题隔离、权限全部在 Java 壳；所有要动脑的事在 llm-service。**

---

## 2. 一分钟架构

浏览器只认识一个地址：`http://localhost:12800`。

```
浏览器
  │  http://localhost:12800
  ▼
frontend（nginx，容器 10200）
  ├─ /             Vue 3 静态站点（gzip + 长缓存）
  └─ /api/*        → http://backend:11450
                          │
                          ▼
                    backend（Spring Boot，仅内网 11450）
                      ├─ 业务：主题 / 子主题 / 文档 / 会话 / 台账
                      ├─ 编排：AnswerPipeline / ExtractPipeline
                      ├─ 队列：RabbitMQ（手动 ack）
                      └─ 客户端：LightRAG / llm-service / Neo4j / MySQL / Redis / MinIO / ES
                          │                         │
                          ▼                         ▼
                    llm-service（8000）        lightrag（9621）
                    FastAPI + langgraph         单实例、单 workspace
                    所有提示词与生成              all_topics + label 切片
                          │                         │
                          ├──── /v1/* 模型代理 ─────┤
                          ▼                         ▼
                    OpenAI 兼容模型           Neo4j / Qdrant / PostgreSQL
```

三条不可动摇的边界：

1. **浏览器永远不直连后端**：`backend` 在 compose 里只 `expose`，不发布宿主端口。绕不过 nginx，也就不存在 CORS。
2. **Java 不直连大模型**：所有 LLM 调用都经 `LlmServiceClient` → llm-service；真实厂商 Key 只存在于 llm-service 容器。
3. **只有 Java 壳写业务库**：MySQL 里的主题、文档、会话、留痕都只有 backend 写。

---

## 3. 仓库目录地图

```
lightrag-deploy/
├── easygraph/                        # 部署与源码主体
│   ├── docker-compose.yml            # 12 个服务，唯一部署入口
│   ├── local-start.ps1               # 一键构建 + 启动 + 自检
│   ├── README.md                     # 子项目速览
│   ├── backend/                      # Spring Boot 业务壳
│   │   ├── Dockerfile                # 多阶段构建（容器内编译，CI/新机器用）
│   │   ├── Dockerfile.fast           # 复用本地 bootJar 产物（日常快建）
│   │   ├── gradle-8.10.2/            # vendored Gradle，离线构建
│   │   └── src/main/
│   │       ├── java/com/lightrag/easygraph/
│   │       └── resources/
│   │           ├── application.yml            # 默认/dev 配置（H2）
│   │           ├── application-prod.yml       # 容器内配置（MySQL）
│   │           └── db/migration/V1~V13.sql    # Flyway 迁移
│   ├── frontend/                     # Vue 3 + Element Plus + Vite + nginx
│   │   ├── src/
│   │   │   ├── views/                # 页面，按领域分目录
│   │   │   ├── components/           # 公共组件，按领域分目录
│   │   │   ├── composables/          # 数据通道（useXxx）
│   │   │   ├── utils/                # 纯函数（模式定义、配色、格式化）
│   │   │   ├── router.js             # hash 路由表
│   │   │   └── main.js               # 应用入口
│   │   ├── nginx.conf                # 静态缓存 + /api 反代
│   │   └── Dockerfile                # node build → nginx serve
│   ├── llm-service/                  # FastAPI AI 网关
│   │   ├── app/
│   │   │   ├── routers/              # HTTP 端点
│   │   │   ├── graphs/               # langgraph 工作流
│   │   │   ├── retrieval/            # 重排 + BM25
│   │   │   ├── prompts/              # 所有提示词
│   │   │   ├── clients/              # 模型客户端 + 错误映射
│   │   │   └── settings.py           # pydantic-settings 配置
│   │   └── Dockerfile
│   ├── lightrag/lightrag/            # upstream LightRAG fork（随仓库提交）
│   ├── minio/minio-master/           # MinIO 源码（离线构建，AGPL-3.0）
│   ├── scripts/                      # 演示数据构建脚本
│   └── data/demo/                    # 演示语料（大学物理 4 篇 Markdown）
├── docs/PROJECT_GUIDE.md             # 本文件
├── .env.example                      # 环境变量模板
├── THIRD_PARTY_NOTICES.md            # 第三方组件许可
├── LICENSE                           # MIT
└── README.md                         # 仓库首页
```

### 3.1 后端包结构（`com.lightrag.easygraph`）

| 包 | 放什么 | 关键类 |
|---|---|---|
| `controller/` | HTTP 端点，13 个 controller、70+ 个 `@*Mapping` | `TopicController`、`DocController`、`ChatController` |
| `service/topic/` | 主题、子主题、提示词 | `TopicService`、`PromptProfileService` |
| `service/ingest/` | 上传与抽取执行 | `IngestService`、`IngestTracker` |
| `service/graph/` | 按 label 切图 | `TopicGraphCropService` |
| `service/conversation/` | 会话语义与记忆裁剪 | `ConversationService` |
| `service/qa/` | 问答留痕 | `QaTraceService` |
| `client/` | 所有中间件访问 | `LlmServiceClient`、`SingleLightragClient`、`Neo4jClient`、`LightRagPgClient`、`RabbitPipelineClient` |
| `pipeline/` | 管道阶段、运行台账、队列消费者 | `PipelineStage`、`PipelineRunService`、`PipelineQueueWorker` |
| `search/` | 文档关键词检索 | `DocIndexService`、`DocSearchService` |
| `domain/` + `repository/` | 9 个实体与 Mapper | `Topic`、`SubTopic`、`TopicFile`、`PipelineRun` |
| `error/` | 统一错误码与异常处理 | `GraphQaErrorCode`、`ApiExceptionHandler` |
| `cache/` | 图统计缓存 | `GraphCacheService` |
| `storage/` | 原始文件对象存储 | `FileStorageService` |

### 3.2 前端目录结构

```
src/
├── views/                    # 页面（一个页面一个 .vue）
│   ├── home/                 # HomeView        主题墙
│   ├── topic/                # TopicView / TopicNewView / TopicInsightsView / SubTopicOverviewView
│   ├── graph/                # GraphView       全量图谱
│   ├── query/                # QueryView（单栏，功能最全）/ QueryViewChat（双栏 + 证据子图）
│   ├── doc/                  # DocView / DocDetailView
│   └── logs/                 # 日志中心 8 个页面
├── components/               # 按领域分，只放可复用组件
│   ├── chat/                 # ChatPane / ChatSettings / CiteHoverBubble / HistoryDrawer / ProgressSteps / SessionMsgList
│   ├── common/               # AttrTable / InsightListView / MarkdownView / SectionHead / TypeLegend / WorkspaceBadge
│   ├── doc/                  # ChunkList / ChunkPanel / DocInfoDialog / DocTable
│   ├── graph/                # EntityList / EvidenceSubgraph / RelationGrid
│   ├── pipeline/             # PipelineSteps
│   ├── topic/                # HeroPanel / TopicCard / TopicSettingsDrawer
│   └── layout/               # LogsLayout
├── composables/              # 数据通道
│   ├── useTopics.js          # 主题/子主题/提示词 CRUD
│   ├── useLightragApi.js     # 问答流解析
│   ├── usePipeline.js        # 管线进度轮询
│   ├── useCurrentTopic.js    # 当前主题（localStorage）
│   ├── useGraphUtils.js      # 图可视化工具
│   └── useNeo4j.js           # 遗留（仅 counts 在用）
├── utils/
│   ├── queryModes.js         # 问答模式唯一定义源
│   ├── markdown.js           # Markdown 渲染与引用角标
│   ├── format.js             # 时间/文件格式化、开页签
│   ├── entityTypePalette.js  # 实体类型配色
│   └── vis-loader.js         # vis-network 唯一入口
├── styles/main.css
├── router.js
└── main.js
```

约定：**views 只放页面，components 只放跨页面复用件，页面私有子组件留在页面文件内**。旧的 `views/components/` 已删除。

---

## 4. 运行拓扑与存储分工

### 4.1 十二个常驻服务 + 一个按需服务

| # | 服务 | 镜像 | 宿主端口 | 容器端口 | 职责 |
|---|---|---|---|---|---|
| 1 | `frontend` | easygraph-frontend | **12800** | 10200 | nginx + 静态站点，唯一对外入口 |
| 2 | `backend` | easygraph-backend | — | 11450 | Spring Boot 业务壳 |
| 3 | `llm-service` | easygraph-llm-service | **18000** | 8000 | LLM 网关、BM25、重排 |
| 4 | `lightrag` | easygraph-lightrag | **19621** | 9621 | 抽取与召回 |
| 5 | `mysql` | mysql:8.0 | **33308** | 3306 | 业务库 `easygraph` |
| 6 | `postgres` | pgvector/pgvector:pg16 | **5433** | 5432 | LightRAG KV + DocStatus + 块原文 |
| 7 | `qdrant` | qdrant/qdrant | **16335 / 16336** | 6333 / 6334 | 向量库 `lightrag-vectors` |
| 8 | `neo4j` | neo4j:5.26 | **17476 / 17689** | 7474 / 7687 | 图谱 |
| 9 | `redis` | redis:7-alpine | **6391** | 6379 | 图缓存 + LightRAG 占用锁 |
| 10 | `rabbitmq` | rabbitmq:3.13-management | **5673 / 15673** | 5672 / 15672 | 抽取任务队列 |
| 11 | `s3` | easygraph-minio | **19000 / 19001** | 9000 / 9001 | 原始文件，bucket `easygraph` |
| 12 | `elasticsearch` | elasticsearch:8.15.0 | **19200** | 9200 | 文档全文检索 `lightrag-doc-files` |
| — | `docling` | docling-serve:latest | 15001（启用时） | 5001 | **按需**：本地版面解析兜底，`--profile docling` 才启动 |

端口全部避开默认值，目的是与宿主机已有服务"零共享"，新旧两套可以并行跑。

PDF 的版面解析默认走**百度 PaddleOCR-VL 在线 API**（不占本机资源，见 §5.6），
因此 `docling` 服务默认**不启动**——它在 compose 里挂在 `profiles: ["docling"]`
下，只有需要离线解析或百度配额用尽时才用
`docker compose --profile docling up -d` 启用。未配置 `BAIDU_API_KEY` +
`BAIDU_SECRET_KEY` 时，PDF 会落到 `legacy`，系统照常工作，只是版面信息丢失。

### 4.2 存储谁写谁读

| 存储 | 写 | 读 | 内容 | 丢了会怎样 |
|---|---|---|---|---|
| MySQL | backend | backend | 主题、子主题、文档台账、会话、消息、管线、日志、留痕 | 业务全丢 |
| PostgreSQL | lightrag | lightrag、`LightRagPgClient`（只读块原文） | KV、DocStatus、`lightrag_doc_chunks` | 可重抽恢复 |
| Qdrant | lightrag | lightrag、llm-service | 实体/关系/块向量 | 语义检索退化，可重建 |
| Neo4j | lightrag 写入，backend 打 label | lightrag、backend | 实体、关系、chunk 映射 | 需全部重抽，成本最高 |
| Elasticsearch | backend（`DocIndexService`） | backend（`DocSearchService`） | 文档全文 + 主题/实体标签 | 退化为 MySQL `LIKE` |
| MinIO | backend | backend | 原始上传文件 | **唯一不可重建的用户数据** |
| Redis | backend、lightrag | 同左 | 图缓存、占用锁 | 变慢，不丢数据 |
| RabbitMQ | backend | backend worker | 抽取任务消息 | 未抽取任务丢失，可重传 |
| 卷 `easygraph_llm_storage` | llm-service | llm-service | BM25 倒排索引 | 自动重建 |

关键区分：**MySQL 与 PostgreSQL 是两个不同实例**。业务数据在 MySQL（`easygraph`），LightRAG 的 KV/DocStatus 在 PostgreSQL（`lightrag`）。排查问题时走错库是最常见的浪费。

PostgreSQL 镜像名虽然带 `pgvector`，但**扩展未启用、不存向量**，向量在 Qdrant。

### 4.3 十个数据卷

| 卷 | 挂载点 | 内容 |
|---|---|---|
| `easygraph_mysql_data` | `/var/lib/mysql` | 业务库（最重要） |
| `easygraph_neo4j_data` | `/data` | 图谱 |
| `easygraph_s3_data` | `/data` | 原始文件 |
| `easygraph_qdrant_data` | `/qdrant/storage` | 向量 |
| `easygraph_postgres_data` | `/var/lib/postgresql/data` | LightRAG KV |
| `easygraph_es_data` | ES 数据目录 | 全文索引 |
| `easygraph_redis_data` | `/data` | 缓存 AOF |
| `easygraph_rabbitmq_data` | `/var/lib/rabbitmq` | 队列消息 |
| `easygraph_prompts` | `/var/lightrag/prompts` | 主题级抽取提示词 YAML |
| `easygraph_llm_storage` | `/var/lightrag` | BM25 索引、llm-service 运行数据 |

`docker compose down -v` 会删除全部卷，等于清空系统。

---

## 5. 五个核心设计

这一节解释"为什么不能随手改成另一种写法"。每一条都对应代码里的硬约束。

### 5.1 单 LightRAG + 一张大图 + label 切片

**做法**：只跑一个 LightRAG 实例，固定 `WORKSPACE=all_topics`。所有主题的实体和关系都写进同一张图。主题不是 LightRAG 的概念，而是 Java 壳事后贴在 Neo4j 节点上的标签：

```cypher
MATCH (n:all_topics) WHERE n.source_id CONTAINS 'doc-<docId>'
SET n:topic_<topicId>, n:sub_<subTopicId>
```

切图时：

```cypher
MATCH (n:topic_<topicId>)-[r]-(m:topic_<topicId>)
```

**为什么**：早期方案是"一个子主题一个 LightRAG 容器"，每个容器约 1.5GB 内存，10 个主题就要 15GB；新增主题要等容器拉起；跨主题检索做不了。现在新增主题是数据库里插一行，秒级可用。

**代价**：

- 隔离从物理隔离降为**逻辑隔离**，依赖"抽取后必须打 label"这一步；
- 同一实体跨主题出现会带多个 label（通常正是想要的知识连通性）；
- 不能物理删除单个主题的图数据（共享实体可能被其他主题引用）。

**label 命名必须清洗**：Neo4j label 只接受有限字符，Java 侧统一 `replaceAll("[^a-zA-Z0-9_\\-]", "_")`，且 `Neo4jClient`、`DocController`、`StatsController` 三处规则必须完全一致，否则 `MATCH` 不到。

**label 不是属性**：写 `WHERE n.topic_id = 'x'` 查不到，必须用 `n:topic_x`。

### 5.2 系统子主题「其他」

**规则**：每个主题有且仅有一个系统兜底子主题「其他」（`sub_topic.is_system = true`，`order_idx = 999`）。文档的子主题归属不允许为空。

**为什么是硬约束**：在"视图即过滤器"的架构下，`subTopicId` 为空就不会打 `sub_` 标签，文档的实体只挂 `topic_`，**在任何子图视图里都查不到**——等于数据隐身。

四个落地位置：

1. 建主题：`TopicService.create()` 收尾调用 `ensureSystemSubTopic(topicId)`；
2. 上传：前端默认选中「其他」，后端 `DocController.upload()` 再兜底一次；
3. 改归属：`PATCH /api/docs/{id}/subtopic` 传空自动落「其他」并回 `notice`；
4. 存量：`TopicService.backfillOrphanDocsOnStartup()` 启动时把 `sub_topic_id IS NULL` 的文档归位并补打 label。

保护规则：「其他」不能改名（传 name 会被忽略）、不能删除、不计入子图数量；描述可以改。

### 5.3 提示词归档 + 激活 + mtime 热加载

LightRAG 抽取需要提示词，不同学科要抽不同实体。系统用两个文件配合：

```
/var/lightrag/prompts/entity_type/
├── {topicId}.yml      # 归档：每个主题一份，永不自动删除
└── all_topics.yml     # 激活：LightRAG 唯一读取的那份
```

流程：

1. 用户保存提示词 → 写 MySQL `topic.extract_prompt` → 写归档 `{topicId}.yml`；
2. 每次上传/重抽前 → `PromptProfileService.activateForTopic(topicId)` 把归档原子复制成 `all_topics.yml`；
3. LightRAG fork 的 `load_workspace_prompt_profile()` 按文件 mtime 判断是否重载，变化才重读；
4. 全程不重启容器。

`writeAtomic` 用临时文件 + `ATOMIC_MOVE`。**不能改成直接写**，否则 LightRAG 可能读到半截 YAML，导致抽取整体失败。

提示词模板里的 `{tuple_delimiter}`、`{completion_delimiter}` 是 LightRAG 的模板变量，**必须原样保留**；llm-service 侧的占位符是双花括号 `{{key}}`，两套不要混。

### 5.4 抽取入队，回答不入队

| 管道 | 是否入队 | 原因 |
|---|---|---|
| 抽取（上传/重抽） | **是** | 后台任务，分钟级，可以排队；单 worker 串行，防止并发打爆 LLM 额度 |
| 回答 | **否** | 交互式请求，让用户排在别人文档后面不可接受；在 HTTP 线程内同步完成 |

队列用 RabbitMQ：

- 交换机 `easygraph.pipeline`（direct、durable），队列 `easygraph.pipeline.{kind}`，routing key = kind，当前 kind 只有 `extract`；
- 消息体只有 `pipeline_run.id`，参数从数据库读，避免老消息格式不兼容；
- 消费端 `acknowledge-mode=manual` + `prefetch=1`，执行完才 `basicAck`；
- 进程崩溃时未确认消息由 broker 重投（at-least-once），抽取按文档覆盖写，重复执行结果一致；
- 队列设 `x-max-length`（默认 1000）+ `reject-publish`，满了 `submit()` 返回 false，接口回 503。

为什么不用 Redis List：AMQP 手动 ack 天生解决"崩溃重投"，Redis 的 `RPOPLPUSH` 要自己实现恢复逻辑，容易漏。Redis 现在只负责图缓存和占用锁。

### 5.5 AI 能力全部收口到 llm-service

Java 侧不允许出现提示词文案、不允许直连模型。所有 AI 能力这样调用：

```
Controller/Service → LlmServiceClient → llm-service → 模型厂商
```

覆盖能力：回答生成、重排、纯 LLM 对话、主题/子主题描述、子主题推荐、实体类型建议、文档归类、会话摘要、抽取模板渲染、BM25 关键词召回、Embedding/Rerank/LLM 厂商代理（`/v1/*`）。

这样做的好处：

- 换模型、调 prompt、改重排策略不碰 Java；
- 真实 API Key 只在 llm-service 容器；
- 提示词版本可以独立演进，Java 只传业务数据。

### 5.6 文档先转结构化，再进图谱

**问题**：LightRAG 的 `legacy` 引擎只做纯文本抽取——标题层级、表格结构、公式
全部被拍平成一段文字。教辅语料里这三样恰恰是知识点本身（知识点对照表、
公式推导、章节层次），拍平等于丢掉一半信息，而且丢掉之后**看不出来**：
图谱里照样有实体，只是归属全乱了。

**做法**：所有文档先经过「准入校验 → 结构化转换 → 保真校验」三道关，才进抽取。

```
上传 ──▶ ① 准入校验（准入闸门）
     │      字节探针（magic vs 后缀）
     │      结构探针（能不能打开 / 有没有文本层 / 几页）
     │      └─ 不合规 → 400 + 中文原因 + 修复建议
     ▼
     ├─▶ ② 结构化转换（按后缀路由，见 LIGHTRAG_PARSER）
     │      docx/md  → native      （合并单元格 / 图片字节 / OMML 公式全保真）
     │      pptx/xlsx/html → mdconv （先转 Markdown，再走 native 的切块器）
     │      pdf     → baidu       （PaddleOCR-VL 在线解析，产出 JSON 与 Markdown 双份）
     │      其它    → legacy      （兜底）
     ▼
     └─▶ ③ 保真校验（保真闸门）
            乱码率（私用区 / U+FFFD / 单字节编码指纹串）
            覆盖率（转换后字符量 vs 原文文本层）
            结构差分（表格 cell 数 / 公式数 / 标题数）
            页完整性（原文页数 vs 产出页集合）
            └─ 不达标 → 按原因分类 FAILED，不进图
```

**为什么 DOCX 不走 Markdown 中间层**：native docx 引擎保留得更多——合并单元格是
结构化数据（不是拍平的 HTML 表）、图片字节在、OMML 公式挂在它所属的段落上。
走一趟 Markdown 往返反而**丢**信息。mdconv 只服务没有原生解析器的格式。

**为什么 PDF 走线上 API 而不是本地模型**：本机显卡只有 4GB 显存、云主机 CPU 也不多，
跑本地版面模型既慢又抢资源。默认用**百度 PaddleOCR-VL 在线 API**——文件传出去，
换回 Markdown + 结构化 JSON，本机与云主机**不跑任何本地模型**。`docling` 容器
保留但默认不启动（`profiles: ["docling"]`），只在需要离线解析或百度配额用尽时
用 `docker compose --profile docling up -d` 启用。

**线上 vs 本地的取舍**：

| 方案 | 优点 | 代价 |
|---|---|---|
| 百度 PaddleOCR-VL（默认） | 不占本机资源；24 类版面 + 跨页表格合并 + 标题分级；0.09~0.18 元/页 | 文件出内网（百度声明境内存储、不用于训练）；个人免费 200 页 / 企业 1000 页 |
| docling 本地容器（兜底） | 文件不出内网 | 要 CPU 跑版面 + OCR 模型；本机 4GB 显存跑不动 CUDA 版 |

**为什么判定用确定性指标而不是让 LLM 打分**：LLM 打分不可复现、阈值无法校准、
成本随文档量线性增长。工业做法是**确定性指标做主门禁**，VLM 只做 5%~10% 抽样
复核（本系统 `DOC_VLM_AUDIT_RATE`），一次抽检失败绝不拒绝某篇文档。

**关键实现位置**：

| 东西 | 在哪 |
|---|---|
| 准入闸门 | `lightrag/parser/validate/gate.py`（`check_admissibility`） |
| 乱码检测 | `lightrag/parser/validate/textquality.py` |
| 保真闸门 | `lightrag/parser/validate/fidelity.py`（`check_fidelity`） |
| Markdown 中间层 | `lightrag/parser/mdconv/`（`converters.py` + `parser.py`） |
| PDF 在线解析引擎 | `lightrag/parser/external/baidu/`（`client.py` 提交+轮询+下载、`ir_builder.py` 转 IR） |
| 双渲染交叉校验 | `lightrag/parser/external/_md_twin.py`（docling 与 baidu 共用） |
| VLM 抽样抽检 | `lightrag/parser/validate/vlm_audit.py`（引擎侧入口 `parser/external/_audit.py`） |
| 格式白名单事实源 | `GET /documents/supported_file_types` → `GET /api/docs/supported-formats` |

**一个曾经真实存在的缺陷**：`IngestService.doUpload` 在 multipart 失败时会降级调
`/documents/text`，而旧代码对**所有**文件都准备了 `new String(content, UTF_8)`
作为降级载荷——PDF 降级后是一堆乱码，照样进图谱。现在降级载荷只对文本类格式
准备，二进制格式上传失败直接判失败。

---

## 6. 四条主流程

### 6.1 建主题

```
TopicNewView
  → POST /api/topics
      → TopicService.create()
          ├─ 写 MySQL topic
          ├─ autoSplitWithLlm()：调 llm-service 推荐 4 个子主题并写 sub_topic
          ├─ ensureSystemSubTopic()：补「其他」
          └─ PromptProfileService.ensurePrompt()：生成主题级抽取提示词
```

提示词编辑链路：

```
TopicView 设置抽屉
  → GET  /api/topics/{id}/extract_prompt       回显 YAML
  → POST /api/topics/{id}/extract_prompt/suggest  AI 提炼引导语
  → PUT  /api/topics/{id}/extract_prompt       保存
      → llm-service /llm/prompt/extraction/render
      → 写 topic.extract_prompt + 归档 {topicId}.yml + 当前激活文件
```

### 6.2 上传 → 入队 → 抽取 → 打 label

```
UploadController / DocController.upload
  ① 算 content_hash 去重
  ② 原文存 MinIO（bucket easygraph）
  ③ 写 MySQL topic_file（doc_id、extract_prompt 快照）
  ④ pipelineRunService.enqueue("extract", ...) 写 pipeline_run
  ⑤ RabbitMQ submit(runId)
  ⑥ 返回 runIds[]

PipelineQueueWorker（单线程 pipeline-extract-worker）
  → IngestService.runPipeline(trackId, topicFile, deleteOldFirst)
       uploading(10)
       cleaning_old(15)        仅重抽
       reading(30)
       activating_prompt(40)   PromptProfileService.activateForTopic
       extracting(80)          LightRAG /documents/upload
       tagging(90)             Neo4jClient.tagDocumentToTopic
       indexing(95)            DocIndexService 写 ES
       done(100)
```

收尾动作（顺序不能乱）：

1. `topic_file` 回填 `doc_id / entity_count / relation_count / extracted_at`；
2. `TopicBindingService.bindDoc(topicId, subTopicId, docId)` 写 `topic_binding`（问答时的主题白名单来源，失败只告警）；
3. `graphCache.invalidateTopic(topicId)` 清图统计缓存；
4. `IngestTracker.stage("done", 100)`；
5. 通知 llm-service 重建 BM25 索引（见 §7.4）；
6. `queue.ack("extract", runId)`。

前端通过 `GET /api/ingest/{trackId}` 或 `GET /api/pipeline/{runId}` 轮询进度。

### 6.3 提问

```
QueryView / QueryViewChat
  → POST /api/chat/stream?topicIds=a,b&mode=mix
      → ChatController.chatStream()
          ├─ mode=llm：直接走 llm-service /llm/chat/free/stream（不检索）
          └─ 其余：streamRagPipeline()
               1. PREPARING        解析主题范围（topic_binding + topic_file）
               2. GRAPH_RETRIEVAL  SingleLightragClient.queryContext()
                                    only_need_context=true, enable_rerank=false
               3. RECALLING        取 entities / relationships / chunks
               4. filtering        llm-service：按主题白名单裁剪
               5. merging          按 chunk_id 去重
               6. reranking        cross-encoder 打分 + 阈值过滤 + topK
               7. building_prompt  渲染 answer_system.txt
               8. generating       流式 delta
               9. PERSISTING       写 conversation / message / qa_trace
```

协议转换：**Java ↔ llm-service 是 NDJSON（一行一帧），Java ↔ 浏览器是 SSE（`data: {...}`）**。前端必须先剥 `data:` 前缀再 `JSON.parse`，否则会静默吞帧，表现为"点发送没反应"。

帧类型：`meta` / `stage` / `references` / `evidence` / `delta` / `error` / `stream_end`。

为什么只做一次重排：

- LightRAG 内层 rerank 的分数不透出到 `/query/data`，壳拿不到；
- 再叠一层 LLM 打分只能"各排各的"，成本翻倍；
- 因此关闭内层 rerank（`enable_rerank=false`），统一在 llm-service 用 cross-encoder 打一次分。

### 6.4 日志与可观测

没有独立日志文件，`AdminLogController` 把 5 张业务表投影成统一视图：

| 来源表 | module |
|---|---|
| `ingest_track` | `ingest` |
| `topic_file` | `extract` |
| `qa_trace` | `qa` |
| `conversation` | `chat` |
| `service_log` | `service` |

统一字段：`id / createdAt / level / module / event / topicId / docId / message / durationMs / requestId / payload`。

llm-service 的 `log_sink.py` 异步 `POST /api/admin/log/ingest` 写入 `service_log`。注意 URL 必须带 `/api`，漏了会命中 SPA 回退拿到 `index.html`。

---

## 7. 问答模式与检索内核

### 7.1 十个模式

模式定义只有一处：`frontend/src/utils/queryModes.js`。UI 下拉、模式说明表、回答气泡标签都从这里读。

| mode | 名称 | 图谱 | 原文召回 | 关键词 | 生成 |
|---|---|---|---|---|---|
| `mix` | 综合（推荐） | 实体+关系 | 图谱+向量 | 否 | 是 |
| `mix_bm25` | 综合+关键词 | 实体+关系 | 图谱+向量+关键词 | **是** | 是 |
| `naive_bm25` | 原文+关键词 | — | 向量+关键词 | **是** | 是 |
| `bm25` | 关键词匹配（BM25） | — | 关键词直查 | **是** | 是 |
| `hybrid` | 图谱混合 | 实体+关系 | 图谱关联 | 否 | 是 |
| `local` | 实体局部 | 实体+1 跳 | 图谱关联 | 否 | 是 |
| `global` | 关系全局 | 关系/主题 | 图谱关联 | 否 | 是 |
| `naive` | 纯原文 | — | 向量直查 | 否 | 是 |
| `exact` | 原文逐段（不生成） | 实体+1 跳 | 图谱关联 | 否 | 同步不生成 / 流式会生成 |
| `llm` | AI 大模型（不检索） | — | — | 否 | 是 |

两类要分清：

- **LightRAG 原生 5 种**：`local / global / hybrid / naive / mix`，语义由 LightRAG 1.5.x 决定；
- **壳自定义 3 种**：`exact`（local + 显式关键词，同步返回原文逐段）、`llm`（完全不检索）、`bm25`（llm-service 关键词检索）。

`mix_bm25` / `naive_bm25` 是"原生模式 + 关键词"的组合：Java 把后缀去掉传给 LightRAG（`mix_bm25` → `mix`），同时让 llm-service 额外跑一路 BM25 召回。

`bypass` 已移除：与 `llm` 语义重复，且 LightRAG `/query/data` 下返回空。

**关于 `exact` 的两条通道**：同步接口 `POST /api/chat` 会走壳的"原文拼接"分支，返回 `answer`（由 chunks 拼成）+ `hits`，不调生成模型；流式接口 `POST /api/chat/stream` 目前与其它模式共用同一条生成链路（LightRAG 侧按 local + 显式关键词召回）。前端标签写"不生成"描述的是同步语义，流式下仍会出现 AI 改写，这是当前实现的已知不一致。

### 7.2 Java 侧如何分流

```java
boolean bm25Only  = "bm25".equalsIgnoreCase(mode);
boolean bm25Mode  = mode != null && mode.toLowerCase().contains("bm25");
String  baseMode  = mode;
if (bm25Mode && !bm25Only && baseMode.toLowerCase().endsWith("_bm25")) {
    baseMode = baseMode.substring(0, baseMode.length() - 5); // mix_bm25 → mix
}
```

- `bm25`：跳过 LightRAG 召回，只发 stage 帧，证据全部来自 llm-service；
- `mix_bm25` / `naive_bm25`：LightRAG 按基础模式召回 + llm-service 追加 BM25 结果；
- 其余：原样走 LightRAG。

`SingleLightragClient.queryContext()` 是召回请求的唯一构造点，固定 `only_need_context=true`、`enable_rerank=false`。

### 7.3 LightRAG 五模式到底差在哪

两套引擎：

| 引擎 | 存什么 | 擅长 |
|---|---|---|
| Qdrant 向量 | 原文块 / 实体 / 关系的 embedding | 语义相近但用词不同 |
| Neo4j 图谱 | 实体节点 + 关系边 | 明确实体、多跳关联、结构化关系 |

| mode | 行为 | 典型问题 |
|---|---|---|
| `naive` | 只做 chunk 向量检索 | "这个概念的定义是什么" |
| `local` | 定位实体 → 取 1 跳邻域 + 关联原文 | "某人具体做过什么" |
| `global` | 以关系为中心，从整图抓主题脉络 | "整体讲了哪几条主线" |
| `hybrid` | local + global | 既要细节又要全貌 |
| `mix` | hybrid + naive | 综合问题，默认推荐 |

### 7.4 BM25 关键词检索（持久化倒排索引）

#### 为什么需要它

向量检索对"专有名词、编号、公式名、代码名"不敏感——语义相近但字面不同的能召回，字面完全一致但语义空间偏远的反而可能漏。BM25 补的就是这一路。

#### 实现选型

| 方案 | 结论 |
|---|---|
| 复用 Elasticsearch | 不合适。ES 只索引了文档级全文（`lightrag-doc-files`），没有块级索引；另建一套 chunk 索引等于维护第二套检索系统 |
| `rank_bm25` | 不合适。每次查询全量扫描算分（O(N)），没有倒排结构，重启还要重建 |
| **`bm25s` + jieba** | 采用。稀疏倒排矩阵，查询只扫命中词；支持 `save/load` 持久化 |

#### 索引长什么样

不是表格文件，也不是数据库，而是 `bm25s` 原生的稀疏矩阵文件，落在 Docker 卷 `easygraph_llm_storage` 的 `/var/lightrag/bm25_index`：

| 文件 | 作用 |
|---|---|
| `data.csc.index.npy` | 倒排矩阵的权重值 |
| `indices.csc.index.npy` | 每个词命中哪些文档号 |
| `indptr.csc.index.npy` | 词的偏移指针（CSC 压缩） |
| `vocab.index.json` | 词表 token → id |
| `params.index.json` | BM25 参数（k1、b、文档数） |
| `docs.json` | 块元数据（chunkId / 正文 / filePath） |

为什么不用数据库：倒排索引本质是压缩整数矩阵，放进 MySQL 既无法做 BM25 打分，又会把几万行拆成行记录拖慢查询；放进 ES 就是再维护一套检索系统。落成 `.npy`、启动时加载，是这类场景的标准做法。

#### 索引生命周期

```
首次 BM25 请求 / 手动重建
  → GET {java}/api/chunks/corpus?limit=20000
      → Java 查 lightrag_doc_chunks + lightrag_doc_status 补 filePath
  → jieba.lcut_for_search 分词
  → bm25s.BM25().index(tokens)
  → 写 .tmp 目录 → os.replace 原子替换
  → 更新内存态 retriever + docs
```

- **重启**：进程启动后第一次用到时从磁盘 `load`，不重建；
- **存量回填**：`POST /llm/bm25/reindex` 全量重建；
- **新增文档**：抽取完成 `IngestService.finishIngest()` 调 `LlmServiceClient.reindexBm25Async()` 异步触发（失败只告警，不影响入库）；
- **并发保护**：重建锁 + `_PENDING_REBUILD` 标记，多篇文档同时抽完只跑一次，多出来的合并成结束后补跑一次；
- **热更新**：不需要重启容器。重建时旧索引继续服务查询，新索引先写临时目录再原子替换，最后换内存态。

#### 主题隔离怎么做

**全库一份索引**，查询时按主题的 md5 白名单过滤命中的块：

```python
if allowed and _md5_of_chunk(chunk_id) not in allowed:
    continue
```

好处是一次建索引服务所有主题，新增主题零成本。代价是候选要多取几倍（`RETRIEVE_FACTOR=5`）再过滤。**不需要为每个主题单独建索引。**

#### 接口

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/llm/bm25/reindex` | 全量重建（存量回填 / 手动修复） |
| GET | `/llm/bm25/status` | 查看是否已加载、块数、落盘路径 |

`status` 会先尝试加载磁盘索引，所以重启后查状态也能直接反映持久化结果。

#### 当前是全量重建，不是增量

`bm25s` 不支持增量插入，每次重建都重新拉全库块。千级块是秒级，问题不大。如果单主题超过几万块且频繁上传，再考虑"按 md5 分片索引 + 合并检索"或切 ES。

### 7.5 模式选择建议

| 问题形态 | 推荐 |
|---|---|
| 综合类、不确定 | `mix` |
| 专有名词、编号、公式名 | `bm25` 或 `mix_bm25` |
| 某实体和谁有关系 | `local` |
| 整体脉络、主线 | `global` |
| 纯定义、纯文本 | `naive` |
| 既要细节又要全貌 | `hybrid` |
| 要逐段核对原话 | `exact` |
| 闲聊、与知识库无关 | `llm` |

排障技巧：先用 `exact` 或 `bm25` 看"到底召回了什么"，确认检索没问题再切 `mix` 让 AI 写答案。`exact` 就没命中，换任何生成模式都不会有。

### 7.6 新增模式要改哪些地方

1. `frontend/src/utils/queryModes.js` 的 `MODES`（文案、图谱/关键词标记、是否生成）；
2. 后端 `ChatController` 的分流逻辑（同步 `chat()` 与流式 `chatStream()` 必须同构）；
3. 若是 LightRAG 不认识的模式，在 `SingleLightragClient` 前拦下；
4. 若涉及 BM25，模式名里带 `bm25` 即可被现有逻辑识别；
5. `QueryViewChat.vue` 的模式列表（两套问答页不同步，容易漏）。

---

## 8. 前端

### 8.1 路由（hash 模式）

用 `createWebHashHistory()`，地址形如 `/#/topic/xxx`。刷新永远请求 `index.html`，nginx 不需要额外回退规则。

功能页 10 条：

| 路径 | 页面 | 说明 |
|---|---|---|
| `/` | HomeView | 主题墙 |
| `/topic/new` | TopicNewView | 新建主题向导 |
| `/topic/:id` | TopicView | 总图 + 子图网格 + 设置抽屉 |
| `/topic/:id/insights` | TopicInsightsView | 实体/关系/文档/块四列表 |
| `/subtopics-overview` | SubTopicOverviewView | 子图总览 |
| `/graph/:ws` | GraphView | 全量图谱（`ws` 填 topicId 或 subTopicId） |
| `/query` | QueryView | 单栏问答，功能最全 |
| `/query/chat` | QueryViewChat | 双栏问答 + 证据子图 |
| `/doc` | DocView | 文档管理 |
| `/doc/:id` | DocDetailView | 文档详情三栏 |

日志中心：`/logs` 父路由 + 8 个子页（`''`、`extract`、`qa`、`pipeline`、`runtime`、`trace`、`stats`、`sessions`）。

兼容重定向：`/admin/logs`、`/admin/stats`、`/admin/pipeline`、`/admin/chunk-trace`、`/sessions`。

### 8.2 数据通道

前端没有 `src/api/` 目录，所有请求集中在 `composables/`：

| 模块 | 职责 | 主要端点 |
|---|---|---|
| `useTopics.js` | 主题/子主题/提示词 CRUD | `/api/topics*` |
| `useLightragApi.js` | 问答流解析、块详情 | `/api/chat/stream`、`/api/chunks/{id}/detail` |
| `usePipeline.js` | 管线进度与队列统计 | `/api/pipeline/*` |
| `useCurrentTopic.js` | 当前主题（localStorage） | — |
| `useGraphUtils.js` | 图布局与交互工具 | — |

`useNeo4j.js` 是遗留：只有 `counts()` 还在用，`types()/graph()/node()` 指向的后端端点已不存在。

### 8.3 两个问答页的区别

| | QueryView（单栏） | QueryViewChat（双栏） |
|---|---|---|
| 布局 | 顶部选主题，中间消息流 | 左对话 + 右证据子图 |
| 模式 | 10 个，下拉 | 子集，单选 |
| 进度条 | 顶部横跨 | 顶部横跨 |
| 全屏 | 对话与子图可互斥全屏 | 同左 |
| 引用 | `[n]` 跳文档原文页签 | 同左 |
| 适用 | 功能最全、调试 | 日常问答、看证据 |

两页都支持多主题选择（`topicIds=a,b,c`）。多选时子图下拉禁用并固定总图——子图从属于单个主题。

### 8.4 图谱渲染

- `GraphView` 用 `vis-network`（npm 依赖、静态 import），不再走 CDN；
- `EvidenceSubgraph` 是纯 `<svg>` 网格布局，零依赖、渲染快，节点多会重叠（有意取舍）；
- 关系名默认隐藏，可切换；
- 拖动分栏后需要 `net.setSize()` + `net.redraw()`，否则画布尺寸不更新。

### 8.5 AI 回答排版与可视化

回答好不好看由三层共同决定，缺一不可：

1. **提示词约束**（`llm-service/app/prompts/answer_system.txt`）：结论先行、`###` 分节、
   简单公式用行内 `$...$`、复杂公式用 `$$...$$` 独立成块、表格只在对比/分类时用、
   Mermaid 只在流程/因果/层级关系时用且单图不超过 12 个节点。
2. **渲染能力**（`utils/markdown.js`）：marked + KaTeX（行内/块级公式）+ Mermaid
   （懒加载，流式结束才出图）+ highlight.js + DOMPurify。
3. **排版样式**（`styles/main.css` + `ChatPane.vue`）：小标题左侧色条、块级公式卡片、
   表格圆角与斑马纹、Mermaid 白底卡片；用户气泡深蓝白字，AI 白卡 + 左侧主色书脊。

原始 `<svg>` 不建议由模型输出（安全策略与尺寸不可控），需要图示统一用 Mermaid。

流式解码：Java 侧先按字节缓冲、按行切分后再整体 UTF-8 解码。若对每个网络 chunk
单独解码，中文字符跨 chunk 时会出现 U+FFFD（界面上的 � 方块）。

### 8.6 构建与缓存

| 路径 | 策略 | 原因 |
|---|---|---|
| `/index.html` | `no-cache, no-store, must-revalidate` | HTML 是入口，必须每次拿新的 |
| `*.js/.css/字体/图片` | `max-age=604800, immutable` | Vite 产物带内容 hash，不变就永不校验 |
| `/api/*` | `no-store` + `proxy_buffering off` | API 不可缓存；SSE 必须立即推送 |

`proxy_buffering off` 必须保留，删了打字机效果会消失。

构建：

```powershell
cd easygraph/frontend
npm install
npm run build                     # 产物 dist/
docker build -t easygraph-frontend:latest .
docker compose -p easygraph up -d frontend
```

---

## 9. llm-service

### 9.1 定位

Java 的 `LlmServiceClient` 是唯一调用方。llm-service 不碰业务库，只接收"业务数据 + 要做什么"，返回文本或 NDJSON。

### 9.2 端点

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/llm` | 健康检查（注意不是 `/llm/health`） |
| POST | `/llm/answer/stream` | 检索问答子管道（NDJSON） |
| POST | `/llm/chat/free` / `/free/stream` | 纯 LLM 对话 |
| POST | `/llm/bm25/reindex` | 重建 BM25 索引 |
| GET | `/llm/bm25/status` | 索引状态 |
| POST | `/llm/prompt/description` | 主题描述 |
| POST | `/llm/prompt/subtopic-description` | 子主题描述 |
| POST | `/llm/prompt/suggest-subtopics` | 子主题推荐 |
| POST | `/llm/prompt/entity-types` | 实体类型建议 |
| POST | `/llm/prompt/classify-document` | 文档归类 |
| POST | `/llm/prompt/summarize` | 会话摘要 |
| POST | `/llm/prompt/extraction/skeleton` | 抽取提示词骨架 |
| POST | `/llm/prompt/extraction/render` | 抽取提示词渲染 |
| POST | `/v1/chat/completions` | OpenAI 兼容代理 |
| POST | `/v1/embeddings` | Embedding 代理 |
| POST | `/v1/rerank` | Rerank 代理 |

### 9.3 问答子图（langgraph）

```
bm25_recall → filter → merge → rerank → build_prompt → generate
```

- `bm25_recall`：模式名含 `bm25` 才执行，否则直接跳过；
- `filter`：按 `allowed_doc_md5s / allowed_entity_keys / allowed_relation_keys` 裁剪；
- `merge`：按 `chunk_id` 去重；
- `rerank`：cross-encoder 打分（默认模型 `Qwen/Qwen3-Reranker-8B`），低于阈值 0.15 丢弃，取 topK；
- `build_prompt`：渲染 `answer_system.txt`，实体/关系最多各 50 行；
- `generate`：流式输出。

失败策略是**不降级**：任一节点抛错 → `error` 帧 + `stream_end`，Java 转成 SSE 错误帧。不会返回半成品。

### 9.4 提示词管理

全部在 `app/prompts/`：

| 文件 | 用途 |
|---|---|
| `answer_system.txt` | 回答模板 |
| `free_chat.txt` | 纯对话 |
| `memory_summary.txt` | 会话摘要注入格式 |
| `extraction_skeleton.yml` | 抽取提示词骨架 |
| `extraction_default_entity_types.txt` | 默认实体类型 |

加载器 `prompt_store.py`：

- `load(name)`：纯系统提示；
- `render(name, **values)`：替换 `{{key}}`；
- 漏填占位符会保留原文并打 warning，不会静默清空。

与主题级提示词的区别：

- `app/prompts/` 打进镜像、有进程缓存，改了要重建镜像；
- `entity_type/{topicId}.yml` 在共享卷里，上传前自动同步，不用重启。

### 9.5 用户可调参数

| 参数 | 默认 | 范围 | 说明 |
|---|---|---|---|
| `historyTurns` | 8 | 0~20 | 0 = 不带历史，只保留摘要 |
| `temperature` | 0.3 | 0~1.5 | 知识问答建议 0.2~0.5 |
| `topK` | 8 | 1~20 | 重排后进入提示词的片段条数 |

参数由 Java 夹紧后透传；温度通过 `ChatOpenAI.bind(temperature=...)` 只作用于本次调用，不修改全局单例。

---

## 10. 抽取提示词体系

### 10.1 两份提示词

| 类型 | 位置 | 谁写 | 生效方式 |
|---|---|---|---|
| 主题级抽取提示词 | 共享卷 `entity_type/{topicId}.yml` | backend | 上传前激活，mtime 热加载 |
| 业务提示词 | llm-service `app/prompts/` | 开发者 | 打进镜像，需重建 |

### 10.2 结构

`extraction_skeleton.yml` 三段，字段名不能改：

1. `entity_types_guidance`：本专题信息 + 实体类型 + 抽取要求；
2. `entity_extraction_examples`：tuple 格式示例；
3. `entity_extraction_json_examples`：JSON 格式示例。

### 10.3 编辑与排障

- 界面改：`PUT /api/topics/{id}/extract_prompt`，自动写库 + 归档 + 激活；
- 直接改激活文件：下次上传会被归档覆盖回来，**不要这么做**；
- 改了没生效：先确认是否重新上传/重抽（提示词只影响后续抽取），再看 `all_topics.yml` 是否更新；
- 抽取质量差：看当前激活的 `all_topics.yml` 实体类型是否贴合学科。

---

## 11. 错误码与降级

### 11.1 统一结构

同步端点：

```json
{"ok": false, "code": "...", "message": "...", "adminHint": "...", "audience": "user"}
```

流式端点：

```json
{"type": "error", "code": "...", "message": "...", "adminHint": "...", "audience": "user", "fallback": "..."}
```

流式多一个 `fallback`，前端拿到即可显示兜底话术，不需要二次请求。

### 11.2 错误码

| code | http | 含义 | audience |
|---|---|---|---|
| `BAD_REQUEST` | 400 | 参数有误 | user |
| `NOT_FOUND` | 404 | 资源不存在 | user |
| `TOPIC_NOT_READY` | 409 | 主题尚未抽取完成 | user |
| `CONFLICT` | 409 | 状态冲突 | user |
| `LLM_NO_HIT` | 2001 | 知识库没有可回答的素材 | user |
| `LLM_TIMEOUT` | 2002 | 生成超时 | user |
| `LLM_UPSTREAM` | 2003 | 上游模型不可用 | user |
| `LLM_INVALID_OUTPUT` | 2004 | 模型输出格式异常 | user |
| `LLM_RATE_LIMITED` | 2005 | 上游限流 | user |
| `SEARCH_NO_HIT` | 3001 | 图谱无匹配 | user |
| `SEARCH_TIMEOUT` | 3002 | 检索超时 | user |
| `SEARCH_UPSTREAM` | 3003 | 检索后端不可用 | user |
| `FILE_TOO_LARGE` | 4001 | 文件超限 | user |
| `EXTRACT_BUSY` | 4002 | 抽取任务进行中 | user |
| `EXTRACT_FAILED` | 4003 | 抽取失败，可重抽 | **admin** |
| `SERVICE_BUSY` | 5001 | 服务忙（占用锁） | user |
| `UNKNOWN` | 5000 | 未知错误 | user |

注意：`LLM_*` / `SEARCH_*` 的 `http` 值是业务码（2001/3002），会原样作为 HTTP 状态返回。**前端不能只判 `res.ok`，必须读 body 的 `ok` 字段。**

### 11.3 分级降级

| 场景 | 行为 |
|---|---|
| 主题提示词缺失 | LightRAG 回落 `_default.yml`，不报 500 |
| ES 不可用 | 文档搜索回退 MySQL `LIKE` |
| 大模型失败 | 发 `error` 帧 + 兜底话术，不伪造答案 |
| 抽取失败 | 文件标记 `failed`，可 `POST /api/docs/{id}/reextract` |
| 并发冲突 | `EXTRACT_BUSY` / `SERVICE_BUSY` 拒绝，不排队堆积 |
| 队列满 | `submit()` 返回 false → HTTP 503 |

兜底话术分三池（`NO_HIT` / `TIMEOUT` / `UPSTREAM`），每池 3 条轮换，并明确标记 `source=fallback`，统计时要与真实答案区分。

---

## 12. 部署与运维

### 12.1 前置条件

- Docker Desktop（WSL2 引擎），建议 4C/8G 以上，磁盘 ≥ 20GB；
- JDK 23（仅本地改后端时需要）；
- Node.js 18+（仅本地改前端时需要）；
- 一个 OpenAI 兼容的模型服务（对话 + Embedding + Rerank）。

**关于 Gradle**：`backend/gradle-8.10.2/` 是约 145MB 的本地发行版，**不入仓库**（`.gitignore` 已排除）。新 clone 后有两种做法：

1. 把 Gradle 8.10.2 发行版放到 `easygraph/backend/gradle-8.10.2/`（保持离线构建）；
2. 或把 `backend/Dockerfile` 的基础镜像换成官方 `gradle:8.10.2-jdk23`，删掉 `COPY gradle-8.10.2`，改用 `gradle bootJar`。

`Dockerfile.fast` 需要宿主机先产出 `build/libs/*.jar`，同样依赖本地 Gradle。

### 12.2 首次部署

```powershell
copy .env.example .env
notepad .env          # 填 LLM/Embedding/Rerank Key 与各数据库密码

cd easygraph
docker compose -f docker-compose.yml up -d
docker compose -f docker-compose.yml ps      # 应为 12 个容器
```

`backend` / `frontend` / `lightrag` / `llm-service` 四个镜像需要先构建：

```powershell
cd easygraph
.\local-start.ps1      # 构建镜像 → 启动 → 自检
```

首次启动要等健康检查通过（1~2 分钟），然后访问 `http://localhost:12800`。

数据库表不用手工建，Flyway 在 `prod` profile 启动时自动执行 V1~V13。

### 12.3 环境变量三层优先级

```
1. compose 的 environment:     最高，硬覆盖
2. env_file: ../.env           次之
3. 应用内默认值                 最低
```

最容易踩的坑：**改 `.env` 里的 LightRAG 存储后端无效**，因为 compose 的 `environment` 硬覆盖了；要改只能改 `docker-compose.yml`。另外 `env_file` 变化不会触发容器重建，必须 `--force-recreate`。

真正生效的关键变量：

| 变量 | 作用 |
|---|---|
| `LLM_BINDING_HOST` / `LLM_BINDING_API_KEY` / `LLM_MODEL` | LightRAG 抽取用模型 |
| `EMBEDDING_BINDING_HOST` / `EMBEDDING_MODEL` / `EMBEDDING_DIM` | 向量模型（默认 `BAAI/bge-m3`，1024 维） |
| `RERANK_MODEL` / `RERANK_BINDING_HOST` | 重排模型 |
| `WORKSPACE=all_topics` | 唯一 workspace |
| `PROMPT_DIR=/var/lightrag/prompts` | 提示词共享卷 |
| `RABBITMQ_*` | 队列连接（backend 读取） |

`.env` 已被 `.gitignore` 排除；`.env.example` 可提交。

### 12.4 改了什么怎么生效

| 改动 | 命令 |
|---|---|
| compose 端口/环境变量 | `docker compose up -d` |
| `.env` 的模型 Key | `docker compose up -d --force-recreate lightrag llm-service` |
| backend `.java` / `application*.yml` / `V*.sql` | 重建 `easygraph-backend:latest` → `up -d backend` |
| frontend `.vue` / `.js` / `nginx.conf` | 重建 `easygraph-frontend:latest` → `up -d frontend` |
| llm-service `app/*.py` | 重建 `easygraph-llm-service:latest` → `up -d llm-service` |
| lightrag Python 源码 | 重建 `easygraph-lightrag:latest` → `up -d lightrag` |
| 主题级抽取提示词 | 不用重启，上传前自动激活 |
| BM25 语料 | 抽取完成自动重建，或 `POST /llm/bm25/reindex` |

后端本地构建（无 wrapper，用 vendored Gradle）：

```powershell
cd easygraph/backend
.\gradle-8.10.2\bin\gradle.bat bootJar --no-daemon -x test
docker build -f Dockerfile.fast -t easygraph-backend:latest .
```

### 12.5 验证清单

```powershell
docker ps --filter "name=easygraph-" --format "{{.Names}}`t{{.Status}}"   # 12 个 Up
curl http://localhost:12800/healthz                                      # ok
curl http://localhost:19621/health                                       # LightRAG healthy
curl http://localhost:18000/llm                                          # llm_ready
curl http://localhost:12800/api/health/components                        # 各组件健康
curl http://localhost:18000/llm/bm25/status                              # loaded + docs
```

功能验证：

1. 建主题 → 有 4 个普通子主题 + 1 个「其他」；
2. 上传 `easygraph/data/demo/university-physics/mechanics.md` → 进度到 `done`；
3. `GET /api/topics/{id}/stats` 实体数 > 0；
4. `GET /api/topics/{id}/graph` 有节点和边；
5. 提问 `mode=bm25` 与 `mode=mix` 都能返回 `delta` 和 `stream_end`；
6. `GET /api/admin/log?limit=5` 返回 JSON 行数组（不是 HTML）。

### 12.6 排障速查

| 症状 | 先查 | 常见原因 |
|---|---|---|
| 页面 502 | `docker ps` / `docker logs easygraph-backend` | backend 未起或健康检查未过 |
| 接口返回 HTML | URL 是否少了 `/api` | 命中 SPA 回退 |
| 上传一直排队 | `GET /api/pipeline/queue` | worker 未启动（`worker-enabled=false`） |
| 上传卡 `extracting` | `docker logs easygraph-lightrag` | 模型 Key 错、额度耗尽 |
| 实体数为 0 | 卷内 `all_topics.yml` | 提示词缺失/为空，LightRAG 回落默认 |
| 主题有图、子图空 | Neo4j label | 只打了 `topic_` 没打 `sub_` |
| 证据子图空 | Network 里的 `evidence` 帧 | 证据被主题白名单全部裁掉 |
| 回答串主题 | `topic_binding` | 主题映射缺失或前端没选对 |
| BM25 无结果 | `/llm/bm25/status` | 索引未建（`docs=0`），调 reindex |
| 改了提示词无效 | 是否重新上传 | 提示词只影响后续抽取 |
| 白屏 | nginx 缓存 | `index.html` 必须 no-cache |

---

## 13. 使用手册

### 13.1 四步跑通

**Step 1 建主题**：`/#/topic/new` → 填标题和描述 → 可点「AI 改写」→ 保存。系统自动拆 4 个子主题并生成抽取提示词，末尾多一个 🔒「其他」兜底。

**Step 2 传文档**：进主题详情或 `/#/doc` → 上传 `.pdf/.docx/.md/.txt`。子主题默认「其他」，可改或让 AI 判定。第一个文件通常 30 秒~2 分钟。

**Step 3 看图**：主题页看总图，点子图卡片进子图；也可在 `/#/graph/:ws` 直接看。

**Step 4 提问**：进 `/#/query/chat` → 勾主题（可多选）→ 选模式 → 提问。回答流式出现，下方有模式标签和「看 AI 走过的图」。

### 13.2 参数怎么调

顶部「⚙ 参数」：历史轮数 8、温度 0.3、Top-K 8。知识问答保持温度 0.2~0.5；要更多证据把 Top-K 调大。

### 13.3 常见问题

- **回答没有引用/证据**：检查是否选了主题、该主题是否有抽取完成的文档、模式是否用了 `llm`。
- **某个子图看不到文档**：文档子主题归属可能为空，去文档管理改归属，或调 `POST /api/docs/fix-mapping`。
- **「其他」里文档太多**：在子图管理里逐个改归属；「其他」只是兜底桶，不做语义分类。
- **日志页 token 数永远为空**：当前没有 token 来源，不编造数据。
- **想对比不同检索效果**：固定同一个问题，依次用 `bm25` → `naive` → `local` → `mix`，看引用片段差异。

---

## 14. 按任务找代码

| 要改什么 | 去哪 |
|---|---|
| 新增/修改 HTTP 接口 | `backend/.../controller/`（注意 `/api` 前缀） |
| 主题、子主题规则 | `service/topic/TopicService.java` |
| 「其他」兜底逻辑 | `ensureSystemSubTopic()` / `backfillOrphanDocsOnStartup()` |
| 抽取提示词 | `service/topic/PromptProfileService.java` + `llm-service/app/prompts/extraction_skeleton.yml` |
| 上传抽取顺序 | `service/ingest/IngestService.java` 的 `runPipeline` |
| 抽取进度阶段 | `pipeline/PipelineStage.java` + `IngestTracker` |
| 问答分流、模式 | `controller/ChatController.java` + `frontend/src/utils/queryModes.js` |
| 召回请求构造 | `client/SingleLightragClient.java` |
| 主题范围过滤 | `llm-service/app/graphs/answer.py` 的 `filter_node` |
| BM25 | `llm-service/app/retrieval/bm25.py` + `routers/bm25.py` |
| 图切片、label | `service/graph/TopicGraphCropService.java` + `client/Neo4jClient.java` |
| 队列 | `client/RabbitPipelineClient.java` + `RabbitPipelineConfig.java` + `pipeline/PipelineQueueWorker.java` |
| 文档搜索 | `search/DocIndexService.java` / `DocSearchService.java` |
| **上传格式白名单** | `service/ingest/SupportedFormatsService.java`（事实源是 LightRAG 的 `supported_file_types`） |
| **准入校验 / 保真闸门** | `lightrag/lightrag/lightrag/parser/validate/`（`gate.py` / `fidelity.py` / `textquality.py`） |
| **Markdown 中间层** | `lightrag/lightrag/lightrag/parser/mdconv/`（`converters.py` 转换、`parser.py` 引擎） |
| **PDF 在线解析引擎** | `lightrag/lightrag/lightrag/parser/external/baidu/`（`client.py` 提交+轮询+下载、`ir_builder.py` 转 IR） |
| **双渲染交叉校验** | `lightrag/lightrag/lightrag/parser/external/_md_twin.py`（docling 与 baidu 共用） |
| **解析路由配置** | `LIGHTRAG_PARSER`（compose `environment`，分号分隔规则） |
| 表结构 | `resources/db/migration/V*.sql`（新增用 V14，不要改旧文件） |
| 前端页面 | `frontend/src/views/{领域}/` |
| 前端路由 | `frontend/src/router.js` |
| 前端请求 | `frontend/src/composables/` |
| 回答排版、引用 | `frontend/src/utils/markdown.js` |
| 错误码 | `error/GraphQaErrorCode.java` |
| 部署配置 | `easygraph/docker-compose.yml` |

### 14.1 动手前的检查清单

1. 这个改动属于哪个角色（前端 / Java 壳 / llm-service / LightRAG）？跨角色就要同时改两边契约。
2. 数据写哪个存储？会不会破坏"只有 Java 写业务库"的边界？
3. 会不会影响 label 打标？影响就意味着图里看不到。
4. 新增模式是否两套问答页都改了？
5. 表结构变更是否新建了 V14？

---

## 15. 已知限制

### 15.1 设计边界

- **主题隔离是逻辑隔离**：靠 label，未做数据库级隔离；打标失败会导致数据不可见。
- **不能物理删除单个主题的图数据**：共享实体可能被其他主题引用。
- **BM25 是全量重建**：没有增量索引，数据量大时重建会变慢。
- **子主题视角的检索过滤不完整**：问答链路按主题过滤，但没有按子主题过滤。
- **单 worker 串行抽取**：吞吐有限，这是为了保护 LLM 额度；要提速应部署多实例 worker，而不是本机线程池。
- **`exact` 的流式通道仍会生成回答**，与前端标签"不生成"不一致（同步接口符合标签语义）。
- **准入校验按后缀而非按内容类型判定支持**：`.txt`/`.json` 等纯文本格式在白名单里，但
  它们没有结构可保真，走的是 `legacy` 纯文本抽取。
- **保真闸门是统计性的，不是逐字对照**：覆盖率、乱码率、结构差分能发现"少了东西"，
  发现不了"每个字都对但归属错了"——那属于语义层，由抽检与人工复核兜底。
- **VLM 抽检只覆盖 PDF**：其它格式没有"渲染后的原页面"可比。抽检比例
  `DOC_VLM_AUDIT_RATE` 默认 5%，且不阻塞入库。

### 15.2 已知未完成

- `log_sink.py` 的模块级单例在并发下可能串 `requestId`。
- 日志里的 `tokensIn` / `tokensOut` 恒为空，没有真实 token 计量。
- `useNeo4j.js` 的 `types()/graph()/node()` 是死代码，指向不存在的端点。
- `utils/lightrag-config.js` 的旧端口映射已无用。
- 准入校验的阈值（覆盖率 60%/35%、乱码 5%/20%、结构差分 20%/40%）取自通用实践，
  **尚未按本项目的中文学科教辅语料校准**；校准方法是标注一批样本 + 人审，
  再用下游答对率增量验证闸门真的有用。
- mdconv 目前只服务 pptx/xlsx/html；DOCX 走 native（保真更高），未做 Markdown 往返。

### 15.3 不适合写进文档的说法

以下说法与代码不符，不要沿用：

- "向量存在 pgvector"——向量在 Qdrant，pgvector 扩展未启用；
- "每个主题一个 LightRAG 容器/workspace"——只有一个 `all_topics`；
- "Java 直连大模型"——已全部收口到 llm-service；
- "提示词创建后锁定"——没有锁定机制，随时可改；
- "Elasticsearch 未使用"——文档搜索在用，失败才回退 MySQL。

---

## 附录 A：端口速查

| 服务 | 宿主 | 容器 |
|---|---|---|
| 前端 | 12800 | 10200 |
| backend | 不发布 | 11450 |
| llm-service | 18000 | 8000 |
| lightrag | 19621 | 9621 |
| mysql | 33308 | 3306 |
| postgres | 5433 | 5432 |
| qdrant | 16335 / 16336 | 6333 / 6334 |
| neo4j | 17476 / 17689 | 7474 / 7687 |
| redis | 6391 | 6379 |
| rabbitmq | 5673 / 15673 | 5672 / 15672 |
| minio | 19000 / 19001 | 9000 / 9001 |
| elasticsearch | 19200 | 9200 |

## 附录 B：MySQL 表

| 表 | 内容 |
|---|---|
| `topic` | 主题：标题、描述、状态、抽取提示词、模板、实体类型 |
| `sub_topic` | 子主题：名称、描述、排序、`is_system`、图标 |
| `topic_file` | 文档台账：归属、存储路径、doc_id、抽取快照、实体/关系数 |
| `ingest_track` | 抽取进度：阶段、百分比、事件 |
| `pipeline_run` | 管道运行：kind、mode、status、stages、error |
| `conversation` | 会话 |
| `message` | 消息：文本、HTML、引用 |
| `qa_trace` | 问答留痕：实体/关系/块、模式 |
| `service_log` | 服务日志：级别、模块、事件、requestId |
| `topic_binding` | 主题与实体/关系/块的映射（V13） |

## 附录 C：术语

| 术语 | 含义 |
|---|---|
| 主题 / Topic | 一个知识领域，如"大学物理" |
| 子主题 / 子图 | 主题下的分组，图谱上是一个 label 视图 |
| 大图 / all_topics | 所有主题共用的唯一 LightRAG workspace |
| 归档 / 激活 | 主题提示词的两份文件，后者是 LightRAG 实际读取的 |
| 召回 | 找证据，不生成 |
| 重排 / rerank | 对召回结果重新打分排序 |
| NDJSON | 一行一个 JSON，Java 与 llm-service 之间的流协议 |
| SSE | Server-Sent Events，Java 与浏览器之间的流协议 |
