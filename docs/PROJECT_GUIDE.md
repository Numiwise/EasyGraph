# EasyGraph 技术手册

> 一份文档看懂 EasyGraph：它做什么、怎么跑、为什么这样设计、要改哪里。
>
> 适用版本：当前 `feature/doc-markdown-pipeline` 分支代码。文档描述的是**代码实际行为**，不是历史方案。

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
│   │           └── db/migration/V1~V15.sql    # Flyway 迁移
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
│   │   └── lightrag/parser/          # 解析层：validate（两道闸门）/ mdconv / external / docx
│   ├── minio/                        # MinIO 本地构建（源码不入库，见 minio/README.md）
│   │   ├── fetch-minio-src.ps1       # 拉取上游 MinIO 源码
│   │   ├── build-linux.ps1           # 编译 linux/amd64 静态二进制
│   │   └── minio-master/             # ← 由上面的脚本生成，AGPL-3.0，不入库
│   ├── scripts/                      # 离线脚本（闸门阈值校准 / 解析引擎对照 / 演示数据 / 导入导出）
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
| `controller/` | HTTP 端点，13 个 controller、100+ 个 `@*Mapping` | `TopicController`、`DocController`、`ChatController` |
| `service/topic/` | 主题、子主题、提示词、范围解析 | `TopicService`、`PromptProfileService`、`TopicScopeService` |
| `service/ingest/` | 上传与抽取执行、格式白名单、失败诊断 | `IngestService`、`IngestTracker`、`SupportedFormatsService`、`UploadDiagnosticService` |
| `service/graph/` | 按 label 切图 | `TopicGraphCropService` |
| `service/conversation/` | 会话语义与记忆裁剪 | `ConversationService` |
| `service/qa/` | 问答留痕 | `QaTraceService` |
| `client/` | 所有中间件访问 | `LlmServiceClient`、`SingleLightragClient`、`Neo4jClient`、`LightRagPgClient`、`RabbitPipelineClient`、`LightRagUpstreamException` |
| `pipeline/` | 管道阶段、运行台账、队列消费者 | `PipelineStage`、`PipelineRunService`、`PipelineQueueWorker` |
| `search/` | 文档关键词检索 | `DocIndexService`、`DocSearchService` |
| `domain/` + `repository/` | 9 个实体与 Mapper | `Topic`、`SubTopic`、`TopicFile`、`PipelineRun` |
| `error/` | 统一错误码与异常处理 | `GraphQaErrorCode`、`ApiExceptionHandler` |
| `cache/` | 图统计缓存 | `GraphCacheService` |
| `storage/` | 原始文件对象存储 | `FileStorageService`（含 `storeCorrectedMarkdown`） |

### 3.2 前端目录结构

```
src/
├── views/                    # 页面（一个页面一个 .vue）
│   ├── home/                 # HomeView        主题墙
│   ├── topic/                # TopicView / TopicNewView / TopicInsightsView / SubTopicOverviewView
│   ├── graph/                # GraphView       全量图谱
│   ├── query/                # QueryView（单栏，功能最全；唯一问答页）
│   ├── doc/                  # DocView / DocDetailView / ParserCapabilityView
│   └── logs/                 # 日志中心 8 个页面
├── components/               # 按领域分，只放可复用组件
│   ├── chat/                 # ChatPane / ChatSettings / CiteHoverBubble / HistoryDrawer / ProgressSteps / SessionMsgList
│   ├── common/               # AttrTable / InsightListView / MarkdownView / SectionHead / TypeLegend / WorkspaceBadge
│   ├── doc/                  # ChunkList / ChunkPanel / DocInfoDialog / DocTable / DocPreviewDialog
│   ├── graph/                # EntityList / RelationGrid
│   ├── pipeline/             # PipelineSteps
│   ├── topic/                # HeroPanel / TopicCard / TopicSettingsDrawer
│   └── layout/               # LogsLayout
├── composables/              # 数据通道
│   ├── useTopics.js          # 主题/子主题/提示词 CRUD
│   ├── useLightragApi.js     # 问答流解析、提问润色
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

已删除的孤儿件（不要重新引用）：

| 文件 | 为什么删 |
|---|---|
| `views/query/QueryViewChat.vue` | 双栏问答页，与用户要的「下拉选主体 + 左侧历史抽屉」设计不符；`/query/chat` 现在只是重定向到 `/query` |
| `components/graph/EvidenceSubgraph.vue` | 纯 `<svg>` 证据子图，只被 `QueryViewChat` 用；问答页右侧子图已改用 `vis-network`（`QueryView.buildGraph`） |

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
| 11 | `s3` | easygraph-minio（本地构建，源码不入库） | **19000 / 19001** | 9000 / 9001 | 原始文件，bucket `easygraph` |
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
| PostgreSQL | lightrag | lightrag、`LightRagPgClient`（只读块原文与转换后正文） | KV、DocStatus、`lightrag_doc_chunks`、`lightrag_doc_full`（转换后 Markdown 正文） | 可重抽恢复 |
| Qdrant | lightrag | lightrag、llm-service | 实体/关系/块向量 | 语义检索退化，可重建 |
| Neo4j | lightrag 写入，backend 打 label | lightrag、backend | 实体、关系、chunk 映射 | 需全部重抽，成本最高 |
| Elasticsearch | backend（`DocIndexService`） | backend（`DocSearchService`） | 文档全文 + 主题/实体标签 | 退化为 MySQL `LIKE` |
| MinIO | backend | backend | 原始上传文件 | **唯一不可重建的用户数据** |
| Redis | backend、lightrag | 同左 | 图缓存、占用锁 | 变慢，不丢数据 |
| RabbitMQ | backend | backend worker | 抽取任务消息 | 未抽取任务丢失，可重传 |
| 卷 `easygraph_llm_storage` | llm-service | llm-service | BM25 倒排索引 | 自动重建 |

关键区分：**MySQL 与 PostgreSQL 是两个不同实例**。业务数据在 MySQL（`easygraph`），LightRAG 的 KV/DocStatus 在 PostgreSQL（`lightrag`）。排查问题时走错库是最常见的浪费。

PostgreSQL 镜像名虽然带 `pgvector`，但**扩展未启用、不存向量**，向量在 Qdrant。

#### `doc_status.metadata` 里的四个保留键

LightRAG 把"这份文档经历了什么"写进 PostgreSQL 的 `doc_status.metadata`。四个键各有分工，**不要混用**（常量在 `lightrag/lightrag/lightrag/constants.py`）：

| 键 | 常量 | 内容 | 生命周期 |
|---|---|---|---|
| `validation_reports` | `VALIDATION_REPORTS_METADATA_KEY` | 两道闸门的报告：`{"admission": {...}, "fidelity": {...}}` | **每次尝试**都覆盖（重抽写新报告） |
| `failure_diagnostic` | `FAILURE_DIAGNOSTIC_METADATA_KEY` | F7 结构化诊断包：`stage / stageLabel / reason / message / hint / codes / details` | 整值 carry-over，重试重置时整值丢弃 |
| `parser_fallback` | `PARSER_FALLBACK_METADATA_KEY` | F9 降级事件：`from / to / category / notice` | 同上 |
| `parse_warnings` | — | 引擎的非致命告警（DOCX `w14:paraId` 缺失、智能标题降级等） | 随状态跃迁 carry-over |

`validation_reports` 之所以**不在** carry-over 白名单里：它是"本次尝试"的结论，重抽必须用新的报告盖掉旧的；而 `failure_diagnostic` / `parser_fallback` 是"整次文档生命周期"的事实，作为整值被 carry。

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

## 5. 七个核心设计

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

### 5.6 文档三道关：准入 → 转换 → 保真

**问题**：LightRAG 的 `legacy` 引擎只做纯文本抽取——标题层级、表格结构、公式
全部被拍平成一段文字。教辅语料里这三样恰恰是知识点本身（知识点对照表、
公式推导、章节层次），拍平等于丢掉一半信息，而且丢掉之后**看不出来**：
图谱里照样有实体，只是归属全乱了。

**做法**：所有文档先经过「准入校验 → 结构化转换 → 保真校验」三道关，才进抽取。

```
上传 ──▶ ① 准入校验（准入闸门，gate.py）
     │      G0 字节探针（magic vs 声明后缀）
     │      G1 结构探针（能不能打开 / 有没有文本层 / 几页）
     │      └─ 不合规 → 400 + 中文原因 + 修复建议（+ 原因码），不写 doc_status
     ▼
     ├─▶ ② 结构化转换（按后缀路由，见 LIGHTRAG_PARSER）
     │      docx/md  → native      （合并单元格 / 图片字节 / OMML 公式全保真）
     │      pptx/xlsx/html → mdconv （先转 Markdown，再走 native 的切块器）
     │      pdf     → baidu       （PaddleOCR-VL 在线解析，产出 JSON 与 Markdown 双份）
     │      其它    → legacy      （兜底）
     │      └─ 转换失败 → ParseFailure(stage=conversion)，不进图
     ▼
     └─▶ ③ 保真校验（保真闸门，fidelity.py）
            乱码率（私用区 / U+FFFD / 单字节编码指纹串）
            覆盖率（转换后字符量 vs 源文件文本层）
            结构差分（表格 cell 数 / 公式数 / 标题数）
            页完整性（原文页数 vs 产出页集合）
            └─ 致命项 → ParseFailure(stage=fidelity)，不进图
```

#### 5.6.1 两道闸门各管什么

| | 准入闸门 | 保真闸门 |
|---|---|---|
| 入口函数 | `validate/gate.py::check_admissibility(data, filename)` | `validate/fidelity.py::check_fidelity(markdown, source, product=..., min_output_chars=...)` |
| 回答的问题 | 这份文件**允许进**流水线吗？ | 转换过程**丢信息**了吗？ |
| 输入 | 文件字节 + 文件名 | 转换后的正文 + 源侧事实 + 产物侧事实 |
| 输出 | `AdmissibilityReport` | `FidelityResult`（含 `report` + `metrics`） |
| 时机 | 写盘之后、入队之前 | 转换完成之后、抽取之前 |
| 拒绝的后果 | 400 + 删除临时文件，**不产生 doc_status** | 文档转 FAILED，`doc_status` 里有报告可查 |

闸门是**只判不修**的：它从不修改文件、从不转换文件，只给结论和证据。

#### 5.6.2 源侧事实必须独立（最关键的设计决策）

保真闸门要比对"源文件有什么"和"产物里剩什么"。**源侧数字必须来自源文件本身，
不能来自转换器自己的统计**——两个数如果来自同一次测量，它们永远相等，差分恒等，
永远测不出丢失。

所以源侧事实有三条独立来源：

| 引擎 | 源侧事实怎么来 | 代码 |
|---|---|---|
| native docx | 直接读 OOXML 包 `word/document.xml`：统计 `w:t` 字符、`w:tc` 单元格、`m:oMath` 公式、带 `w:outlineLvl` 的标题段 | `parser/docx/source_facts.py::collect_docx_source_facts` |
| mdconv（pptx/xlsx/html） | 转换器在 `ConversionResult.metrics` 里产出 `source_*` 指标——它们量的是**源文件**（幻灯片文本、单元格文本、HTML 标签），不是转换产物 | `parser/mdconv/converters.py` |
| 外部引擎 / Markdown 直传 | 拿不到独立源侧事实 → **跳过结构差分**，只做文本质量检查（源即产物，比自己没意义） | `validate/gate_runner.py::markdown_only_fidelity` |

产物侧则由 IR 或 Markdown 统计得出：native 与外部引擎走 `gate_runner.py::product_facts_from_ir(ir)`（表格 cell 数、公式数、标题数、可读正文字符数）；mdconv 直接由 `check_fidelity` 扫 Markdown。

**可比性（`comparable`）是一道额外的保险**：源侧单位与产物侧单位不同的事实不能相减。
例如 mdconv 的源侧公式数是「`<math>` 元素数」，产物侧是「`$$…$$` 块数」——两者相减
会报出根本不存在的"公式丢失"。这类事实被标成 `comparable: False`，闸门**跳过**它，
并在 `metrics` 里记 `<name>_comparable: False`，即"没测"而不是"测出丢了"。

#### 5.6.3 阈值可外部配置

所有闸门阈值都从环境变量读，**实时生效**（每次调用都重读，不做模块级缓存），
运维改完 compose 只需 `docker compose up -d lightrag`：

| 环境变量 | 默认 | 作用 | 读取处 |
|---|---|---|---|
| `DOC_GATE_ENABLED` | `true` | 总开关；关掉后准入闸门完全不跑（闸门是质量控制，不是安全控制） | `api/routers/document_routes.py::_doc_gate_enabled` |
| `DOC_GATE_MAX_BYTES` | `104857600`（100MB） | 准入闸门自己的大小上限（与上传层的 `MAX_UPLOAD_SIZE` 独立，两道都挡） | `validate/gate.py::_limits_from_env` |
| `DOC_GATE_MIN_CHARS_PER_PAGE` | `200` | 每页低于该字符数判"抽取过薄"（`LOW_YIELD`） | 同上 |
| `DOC_FIDELITY_COVERAGE_WARN` | `0.60` | 覆盖率（产物字符 / 源字符）低于它 → WARN | `validate/fidelity.py::fidelity_thresholds` |
| `DOC_FIDELITY_COVERAGE_FAIL` | `0.35` | 低于它 → 拒绝入库 | 同上 |
| `DOC_FIDELITY_STRUCTURE_WARN` | `0.20` | 表格 cell / 公式 / 标题 丢失比例上限（warn） | 同上 |
| `DOC_FIDELITY_STRUCTURE_FAIL` | `0.40` | 同上（fail） | 同上 |
| `DOC_MOJIBAKE_WARN` | `0.05` | 损坏字符（私用区 / 编码指纹 / 控制字符）占比上限（warn） | `validate/textquality.py::mojibake_thresholds` |
| `DOC_MOJIBAKE_FAIL` | `0.20` | 同上（fail） | 同上 |
| `DOC_PARSER_FALLBACK` | `docling` | 解析失败降级目标引擎（见 §5.7） | `parser/fallback.py::fallback_target_engine` |
| `DOC_VLM_AUDIT_RATE` | `0.05` | VLM 抽样抽检比例 | `validate/vlm_audit.py::audit_sample_rate` |

非法值一律回落到模块默认值，不抛异常——阈值配错不该让服务起不来。

#### 5.6.4 失败分层与诊断包

闸门的每次拒绝都带**阶段**，用户据此判断该换文件还是该换引擎。失败分层定义在
`validate/failure.py::FailureStage`：

`admission`（文件本身不合格）/ `conversion`（转换器坏了）/ `fidelity`（转换成功了但信息丢了）/
`parse`（引擎解析失败）/ `analyze`（VLM 分析失败）/ `extract`（实体抽取失败）/ `merge`（入图失败）。

`ParseFailure` 携带 `stage` / `reason`（中文说明）/ `codes`（机器可读原因码，取自
`validate/report.py::Reason`）/ `engine` / `hint`（修复建议）/ `details`（量化证据）。
`build_failure_diagnostic(error, ...)` 把它转成写进 `doc_status.metadata["failure_diagnostic"]`
的诊断包；`repair_suggestions(stage, ...)` 按"越具体越靠前"的顺序产出可执行的中文建议
（异常自带的 hint → 原因码对应的建议 → 阶段 + 报告内容推出的建议 → 阶段兜底）。

#### 5.6.5 为什么 DOCX 不走 Markdown 中间层

native docx 引擎保留得更多——合并单元格是结构化数据（不是拍平的 HTML 表）、
图片字节在、OMML 公式挂在它所属的段落上。走一趟 Markdown 往返反而**丢**信息。
mdconv 只服务没有原生解析器的格式。

#### 5.6.6 为什么 PDF 走线上 API 而不是本地模型

本机显卡只有 4GB 显存、云主机 CPU 也不多，跑本地版面模型既慢又抢资源。
默认用**百度 PaddleOCR-VL 在线 API**——文件传出去，换回 Markdown + 结构化 JSON，
本机与云主机**不跑任何本地模型**。`docling` 容器保留但默认不启动
（`profiles: ["docling"]`），只在需要离线解析或百度配额用尽时用
`docker compose --profile docling up -d` 启用。

**线上 vs 本地的取舍**：

| 方案 | 优点 | 代价 |
|---|---|---|
| 百度 PaddleOCR-VL（默认） | 不占本机资源；24 类版面 + 跨页表格合并 + 标题分级；0.09~0.18 元/页 | 文件出内网（百度声明境内存储、不用于训练）；个人免费 200 页 / 企业 1000 页 |
| docling 本地容器（兜底） | 文件不出内网 | 要 CPU 跑版面 + OCR 模型；本机 4GB 显存跑不动 CUDA 版 |

#### 5.6.7 为什么判定用确定性指标而不是让 LLM 打分

LLM 打分不可复现、阈值无法校准、成本随文档量线性增长。工业做法是
**确定性指标做主门禁**，VLM 只做 5%~10% 抽样复核（本系统 `DOC_VLM_AUDIT_RATE`），
一次抽检失败绝不拒绝某篇文档。

#### 5.6.8 只转换不抽取：预览端点

`POST /documents/preview`（`parser/preview.py::build_preview`）跑**同一套**准入闸门、
同一个转换器、同一个保真闸门，但**停在转换结束的位置**：不跑 LLM、不写图谱、
不写 `doc_status`、不落 sidecar。它是抽取链路的**只读探针**，让教师在消耗抽取额度之前
先看（并订正）解析结果。

| 后缀 | 预览怎么转 |
|---|---|
| `.pptx/.xlsx/.html` | mdconv 转换器 `convert_to_markdown` |
| `.docx` | native DOCX 解析器 `extract_docx_blocks` → 渲染成 Markdown（表格转 HTML 表、公式转 `$$…$$`、图片转占位） |
| `.md/.txt` | 原样（源即产物） |
| `.pdf` | 百度 PaddleOCR-VL 在线解析（缺密钥 → 抛 `PreviewUnavailableError` → API 回 **503**） |
| 其它 | legacy 纯文本抽取 |

**"能力不可用"与"转换失败"要分开**：缺百度密钥 / docling 端点是**部署**的问题 → 503
（前端据此提示"可以跳过预览直接上传"）；文件损坏 / 格式不支持是**文件**的问题 → 400。

#### 5.6.9 关键实现位置

| 东西 | 在哪 |
|---|---|
| 准入闸门 | `lightrag/parser/validate/gate.py`（`check_admissibility`） |
| 字节探针 / 结构探针 | `lightrag/parser/validate/sniff.py` / `structure.py` |
| 乱码检测 | `lightrag/parser/validate/textquality.py`（`measure_text_quality`） |
| 保真闸门 | `lightrag/parser/validate/fidelity.py`（`check_fidelity`、`SourceFacts`、`ProductFacts`） |
| 闸门接入层 | `lightrag/parser/validate/gate_runner.py`（`run_fidelity_gate`、`product_facts_from_ir`、`source_facts_from_metadata`） |
| 失败分层与诊断 | `lightrag/parser/validate/failure.py`（`FailureStage`、`ParseFailure`、`build_failure_diagnostic`） |
| DOCX 源侧事实 | `lightrag/parser/docx/source_facts.py`（`collect_docx_source_facts`） |
| Markdown 中间层 | `lightrag/parser/mdconv/`（`converters.py` 转换 + `source_*` 指标、`parser.py` 引擎） |
| PDF 在线解析引擎 | `lightrag/parser/external/baidu/`（`client.py` 提交+轮询+下载、`ir_builder.py` 转 IR） |
| 双渲染交叉校验 | `lightrag/parser/external/_md_twin.py`（docling 与 baidu 共用） |
| VLM 抽样抽检 | `lightrag/parser/validate/vlm_audit.py`（引擎侧入口 `parser/external/_audit.py`） |
| 预览（只转换） | `lightrag/parser/preview.py`（`build_preview`、`PreviewUnavailableError`） |
| 格式白名单事实源 | `GET /documents/supported_file_types` → `GET /api/docs/supported-formats` |
| 阈值校准工具 | `easygraph/scripts/calibrate_gate_thresholds.py`（见 §15.2） |

**一个曾经真实存在的缺陷**：`IngestService.doUpload` 在 multipart 失败时会降级调
`/documents/text`，而旧代码对**所有**文件都准备了 `new String(content, UTF_8)`
作为降级载荷——PDF 降级后是一堆乱码，照样进图谱。现在降级载荷只对文本类格式
准备，二进制格式上传失败直接判失败。

### 5.7 解析失败自动降级（在线 → 本地）

**问题**：PDF 默认走百度在线 API。百度会因配额耗尽、限流、网络超时、服务端 5xx、
连接失败而失败——这些**都不是文件本身的问题**，换成本地 docling 往往就能救回这一篇。
旧行为是整篇失败，用户只能等配额恢复后重传。

**做法**：`parser/fallback.py` 判定"这次失败能不能靠换引擎挽回"，
`parser/external/_base.py::ExternalParserBase._fallback_parse` 执行**单次重试**。

判定逻辑（`classify_fallback_error`）只认引擎侧的可用性问题，分五类：
`quota`（配额耗尽）/ `rate_limit`（限流）/ `timeout`（超时）/ `server_error`（5xx）/
`connection`（连接失败）。

**一律不降级**的情况：

- 文件本身有问题（保真未过、内容损坏、格式不支持、加密）——换引擎也是同样结果；
- 上游明确拒绝（4xx 鉴权 / 参数错误）——那是配置问题，换引擎只会掩盖它。

降级是**单次重试**，且**不改变用户请求的引擎偏好**：路由规则与文件名 hint 一律不动，
下次重抽仍先试原来的引擎。降级目标不可用（引擎未注册 / 不支持该后缀 / 端点未配置）时，
抛出的异常会带上"已尝试降级但本地引擎不可用"的说明。

降级事件写进两处：`doc_status.metadata["parse_warnings"]["parser_fallback"]`
（引擎侧杂项警告）与 `doc_status.metadata["parser_fallback"]`（结构化事实，
`from` / `to` / `category` / `notice`，API 与前端直接读）。

> 降级要真正生效，docling 容器必须启动：`docker compose --profile docling up -d`。
> 开关 `DOC_PARSER_FALLBACK=docling`（默认）；设成 `off` / `none` / `false` 关闭。

### 5.8 本分支新增的端点一览

| 侧 | 方法 | 路径 | 用途 |
|---|---|---|---|
| LightRAG | GET | `/documents/{doc_id}/validation` | 返回准入 + 保真两份报告，外加 `diagnostic`（结构化失败诊断）与 `fallback`（降级记录） |
| LightRAG | GET | `/documents/{doc_id}/diagnosis` | 返回失败诊断：阶段 / 原因码 / 中文说明 / **修复建议**（`suggestions`） |
| LightRAG | POST | `/documents/preview` | 只转换不抽取，返回转换后的 Markdown + 两份报告 + 转换指标 |
| LightRAG | GET | `/documents/supported_file_types` | 解析注册表 + 路由规则实时推导的后缀白名单与引擎矩阵（原有） |
| Java | GET | `/api/docs/{id}/validation` | 透传上游校验报告（camelCase）；上游不可达时降级返回 `degraded:true`，不抛 500 |
| Java | GET | `/api/docs/{id}/diagnosis` | 透传上游诊断包 + 生成中文修复建议 |
| Java | GET | `/api/docs/{id}/markdown` | 取**转换后**的 Markdown 正文（读 PG `lightrag_doc_full`，不是原件） |
| Java | POST | `/api/docs/preview` | 调上游预览端点；上游 503 时回 `skipAllowed:true`（前端提示可跳过预览） |
| Java | POST | `/api/docs/upload` | 新增可选参数 `markdownOverride`（人工订正后的 Markdown） |
| Java | GET | `/api/docs/supported-formats` | 格式白名单 + 引擎能力矩阵（带 10s 超时保护 + 兜底缓存 + 兜底清单） |
| Java | POST | `/api/chat/rewrite` | 提问润色（转发 llm-service `/llm/prompt/rewrite-question`） |

**端点语义的两条硬约定**：

1. **LightRAG 的两个 `{doc_id}` 端点必须注册在 `/documents/track_status/{track_id}` 之后**。
   FastAPI 按注册顺序匹配路由，`{doc_id}` 通配段会抢先吃掉两段路径
   （如 `/documents/track_status/xxx`）。
2. **Java 侧读报告时永远不抛 500**：LightRAG 不可达 / 超时 → 返回
   `{ok:true, degraded:true, hasReports:false, message:"暂无法获取校验报告…"}`；
   上游 404 → 按"没有报告"处理（`degraded:false`），因为那是"还没抽完"而不是"服务挂了"。
   只有文档 id 在 MySQL 台账里都不存在时，才回"文档不存在或已被删除"。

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
QueryView
  → POST /api/chat/stream?topicIds=a,b&subTopicId=c&mode=mix
      → ChatController.chatStream()
          ├─ mode=llm：直接走 llm-service /llm/chat/free/stream（不检索）
          └─ 其余：streamRagPipeline()
               1. PREPARING        解析主题范围（topic_binding + topic_file）
                                 （选了子主题则再收窄到「主题 ∩ 子主题」）
               2. GRAPH_RETRIEVAL  SingleLightragClient.queryContext()
                                    only_need_context=true, enable_rerank=false
               3. RECALLING        取 entities / relationships / chunks
               4. filtering        llm-service：按白名单裁剪（子主题过滤时阶段名变「子主题过滤」）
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

### 7.2.1 子主题维度检索过滤

**做什么**：提问时选了某个子图（`?subTopicId=xxx`），本次检索范围就收窄到
「该主题 ∩ 该子主题」，答案里不会混入同一主题下其它子图的内容。

**为什么必须做收窄而不是替代**：子主题从属于单个主题。选了子主题就意味着同时选了
它所属的主题；范围永远是主题范围的**子集**，不是并列的另一套。

**两路口径取并集**（`TopicScopeService.resolve(topicIds, subTopicId)`）：

| 路口 | 数据源 | 覆盖什么 |
|---|---|---|
| ① 映射表口径 | `topic_binding` 里 `sub_topic_id` = 该子主题的行（`TopicBindingMapper.selectKeysByTopicsAndSubTopic` / `selectDocMd5ByTopicsAndSubTopic`） | 文档级归属，最准 |
| ② 图侧口径 | Neo4j 上同时带 `topic_<id>` 与 `sub_<id>` 两个 label 的节点（`Neo4jClient.entityKeysByTopicSubLabel` / `relationKeysByTopicSubLabel`） | 能覆盖"跨主题共享进来的实体"——这类实体没有自己的 `topic_binding` 行 |
| ③ 台账口径 | `topic_file` 里该主题 + 该子主题的行（`TopicFileMapper.selectByTopicAndSubTopic`） | 共享文档没有映射行，只在台账里留了一条归属记录 |

收窄算法：**主题白名单 ∩ 映射表口径，再并上图侧口径**。图侧那部分本身已经是
「主题 ∩ 子主题」（查询同时限定了两个 label），所以**不能**再与主题白名单求交集——
交集会把"映射表没记、但图上有"的实体误裁掉。

**块（chunk）**按该子主题下文档的 md5 白名单裁剪，与主题级过滤同一机制，只是粒度更细。

**下游怎么用这份收窄后的白名单**：

- llm-service `answer.py::filter_node` 按 `allowed_doc_md5s / allowed_entity_keys /
  allowed_relation_keys` 裁剪；阶段名在有子主题时显示为「子主题过滤」；
- BM25 那一路（`retrieval/bm25.py::bm25_retrieve`）收到的 `md5s` 已经是收窄后的，
  白名单越窄被裁掉的候选越多，所以候选池按白名单规模放大
  （`need = max(top_n * RETRIEVE_FACTOR, top_n * len(allowed))`）；
- Java 把 `scope.subTopicId` 一并传给 llm-service，只用于阶段标注与 BM25 口径对齐。

**退化条件**：`ChatController.effectiveSubTopicId(topicIds, subTopicId)` 决定子主题过滤
是否生效——**跨主题提问（`topicIds.size() > 1`）时子主题过滤退化**为只做主题级过滤，
因为子主题归属不明确。前端也在跨主题时禁用子图下拉。

**失败即严格**：子主题收窄的任何一步出错（查库失败、图查询失败）都退化为
"严格空范围"（三类白名单全清空）——宁可答不出，也绝不把别的主题/子主题的知识泄漏出来。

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

选了子主题时，白名单已经被 Java 侧收窄成「主题 ∩ 子主题」，这里按同一口径过滤；
白名单越窄被裁掉的候选越多，所以候选池按白名单规模放大
（`need = max(top_n * RETRIEVE_FACTOR, top_n * len(allowed))`）。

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
5. `QueryView.vue` 的模式下拉（**只有一个问答页**，改这里就够了）。

---

## 8. 前端

### 8.1 路由（hash 模式）

用 `createWebHashHistory()`，地址形如 `/#/topic/xxx`。刷新永远请求 `index.html`，nginx 不需要额外回退规则。

功能页 11 条：

| 路径 | 页面 | 说明 |
|---|---|---|
| `/` | HomeView | 主题墙 |
| `/topic/new` | TopicNewView | 新建主题向导 |
| `/topic/:id` | TopicView | 总图 + 子图网格 + 设置抽屉 |
| `/topic/:id/insights` | TopicInsightsView | 实体/关系/文档/块四列表 |
| `/subtopics-overview` | SubTopicOverviewView | 子图总览 |
| `/graph/:ws` | GraphView | 全量图谱（`ws` 填 topicId 或 subTopicId） |
| `/query` | QueryView | **唯一**问答页（顶部蓝 bar + 左侧历史抽屉 + 右侧子图分栏） |
| `/doc` | DocView | 文档管理 |
| `/doc/:id` | DocDetailView | 文档详情（5 个页签：原文 / 块 / 实体 / 关系 / 解析与校验） |
| `/parser/capability` | ParserCapabilityView | 解析引擎能力矩阵（后缀白名单 + 引擎矩阵） |
| `/query/chat` | — | **重定向到 `/query`**（旧书签兼容，`QueryViewChat.vue` 已删除） |

日志中心：`/logs` 父路由 + 8 个子页（`''`、`extract`、`qa`、`pipeline`、`runtime`、`trace`、`stats`、`sessions`）。

兼容重定向：`/admin/logs`、`/admin/stats`、`/admin/pipeline`、`/admin/chunk-trace`、`/sessions`。

### 8.2 数据通道

前端没有 `src/api/` 目录，所有请求集中在 `composables/`：

| 模块 | 职责 | 主要端点 |
|---|---|---|
| `useTopics.js` | 主题/子主题/提示词 CRUD | `/api/topics*` |
| `useLightragApi.js` | 问答流解析、提问润色、块详情 | `/api/chat/stream`、`/api/chat/rewrite`、`/api/chunks/{id}/detail` |
| `usePipeline.js` | 管线进度与队列统计 | `/api/pipeline/*` |
| `useCurrentTopic.js` | 当前主题（localStorage） | — |
| `useGraphUtils.js` | 图布局与交互工具 | — |

`useNeo4j.js` 是遗留：只有 `counts()` 还在用，`types()/graph()/node()` 指向的后端端点已不存在。

### 8.3 只有一个问答页

`QueryView` 是**唯一**的问答页（原 `QueryViewChat.vue` 已删除，`/query/chat` 只是重定向）。
它的布局：

| 区域 | 内容 |
|---|---|
| 顶部蓝 bar | 品牌 / 首页 / 图谱视图 / 新建对话 / 历史按钮 / 主题下拉 / 图谱（子图）下拉 / 模式选择 / 生成参数 |
| 左侧抽屉 | 历史对话（`HistoryDrawer`，汉堡按钮开合） |
| 中间 | 消息流 + 进度条（`ProgressSteps`）+ 证据子图分栏（`el-splitter`） |
| 右侧 | "走过的子图"（vis-network 渲染本次问答涉及的实体与关系），可与对话区互斥全屏 |

支持多主题选择（`topicIds=a,b,c`）。多选时子图下拉禁用并固定总图——子图从属于单个主题。
选中某个子图 = 本次提问按「该主题 ∩ 该子主题」收窄检索范围（后端 `subTopicId` 过滤，见 §7.2.1）。

**提问润色**：输入框旁的 ✦ 按钮调 `POST /api/chat/rewrite`，成功后弹对比框把
「原问题」与「改写后的问题」并排摆出来，**由用户拍板**才回填输入框。润色只改措辞，
不替用户做提问决策，也不消耗检索预算。

### 8.4 图谱渲染

- `GraphView` 与 `QueryView` 右侧子图都用 `vis-network`（npm 依赖、静态 import），
  加载统一收敛到 `utils/vis-loader.js`；
- 问答页右侧子图的构建在 `QueryView.buildGraph`；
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

**来源追踪**：引用气泡（`CiteHoverBubble.vue`）顶部会显示这段证据是被哪几路召回的
（`bm25` 关键词 / `lightrag` 图谱检索 / `vector` 向量 / `entity` 图实体 /
`relationship` 图关系）。多路共同命中时全部展示——这本身就是"多路共识"信号的可视化。
数据来自 LightRAG 的 `convert_to_user_format` 透出的 `sources` / `source_type`。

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
| POST | `/llm/prompt/rewrite-question` | 提问润色（口语化 → 可检索问句） |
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
- `filter`：按 `allowed_doc_md5s / allowed_entity_keys / allowed_relation_keys` 裁剪
  （有子主题时阶段名显示为「子主题过滤」，白名单已被 Java 侧收窄到「主题 ∩ 子主题」）；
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
| `question_rewrite.txt` | 提问润色（改写规则全在模板里，`graphs/prompt_simple.py::rewrite_question` 只注入原问题） |
| `memory_summary.txt` | 会话摘要注入格式 |
| `topic_description.txt` / `subtopic_description.txt` | 主题 / 子主题描述 |
| `suggest_sub_topics.txt` / `suggest_entity_types.txt` | 子主题推荐 / 实体类型建议 |
| `classify_document.txt` | 文档归类 |
| `summarize_conversation.txt` | 会话摘要 |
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
| `LLM_AUTH_FAILED` | 2006 | 上游 401/403：Key 无效或过期 | both |
| `LLM_QUOTA_EXCEEDED` | 2007 | 余额不足 / 配额耗尽 / 429 | user |
| `SEARCH_NO_HIT` | 3001 | 图谱无匹配 | user |
| `SEARCH_TIMEOUT` | 3002 | 检索超时 | user |
| `SEARCH_UPSTREAM` | 3003 | 检索后端不可用 | user |
| `FILE_TOO_LARGE` | 4001 | 文件超限 | user |
| `EXTRACT_BUSY` | 4002 | 抽取任务进行中 | user |
| `EXTRACT_FAILED` | 4003 | 抽取失败，可重抽 | **admin** |
| `SERVICE_BUSY` | 5001 | 服务忙（占用锁） | user |
| `UNKNOWN` | 5000 | 未知错误 | user |

注意：`LLM_*` / `SEARCH_*` 的 `http` 值是业务码（2001/3002），会原样作为 HTTP 状态返回。**前端不能只判 `res.ok`，必须读 body 的 `ok` 字段。**

### 11.2.1 解析诊断用的原因码（与上面的 HTTP 错误码是两套）

**不要把这两套混起来**。`GraphQaErrorCode` 是**壳侧 HTTP 响应**的错误码；
下面是**文档级**的原因码——回答"这份文档为什么没进图谱"，码表来自
`lightrag/parser/validate/report.py::Reason`，同一套码在 LightRAG、Java 壳、前端三处共用。

| 阶段（`FailureStage`） | 原因码 | 含义 |
|---|---|---|
| `admission` | `UNSUPPORTED_FORMAT` | 后缀不在准入白名单 |
| | `EXTENSION_MISMATCH` | 文件内容与扩展名不符 |
| | `EMPTY_FILE` / `TOO_LARGE` | 空文件 / 超大 |
| | `CORRUPT_UNREADABLE` / `ENCRYPTED` | 损坏 / 加密 |
| | `SCAN_NO_TEXT_LAYER` / `IMAGE_ONLY` | 无文本层（走 OCR 分支，不算失败） |
| | `LOW_YIELD` | 每页字符数过少，抽取可能偏薄 |
| `conversion` | `ZERO_OUTPUT` | 转换后没有任何文字 |
| `fidelity` | `MOJIBAKE_PUA` / `MOJIBAKE_FFFD` / `ENCODING_MOIBAKE` / `CONTROL_CHARS` | 乱码 / 编码错乱 / 控制字符 |
| | `TABLE_DEGRADATION` / `FORMULA_LOSS` / `HEADING_HIERARCHY` | 表格 / 公式 / 标题丢失 |
| | `PAGE_MISSING` | 有页面没进转换结果 |
| `parse` / `analyze` / `extract` / `merge` | — | 引擎解析 / VLM 分析 / 实体抽取 / 入图失败 |

Java 壳侧的上传失败诊断包（`service/ingest/UploadDiagnosticService.java`）另有一套
**兜底原因码**（上游没给原因码时按状态码兜）：

| 原因码 | 什么时候出现 |
|---|---|
| `ADMISSION_REJECTED` | 上游 400 / 422（准入拒绝） |
| `TOO_LARGE` | 上游 413 |
| `DUPLICATE_DOCUMENT` | 上游 409 |
| `UPSTREAM_ERROR` | 上游 5xx |
| `UPSTREAM_UNREACHABLE` | 网络不可达 / 超时（压根没拿到 HTTP 响应） |

诊断包写进 `service_log`（`module=ingest`、`event=upload_diagnostic`、`level=ERROR`），
日志中心可直接按这个 event 筛"上传失败诊断"。

### 11.3 分级降级

| 场景 | 行为 |
|---|---|
| 主题提示词缺失 | LightRAG 回落 `_default.yml`，不报 500 |
| ES 不可用 | 文档搜索回退 MySQL `LIKE` |
| 大模型失败 | 发 `error` 帧 + 兜底话术，不伪造答案 |
| 抽取失败 | 文件标记 `failed`，可 `POST /api/docs/{id}/reextract` |
| 校验报告端点不可达 | `GET /api/docs/{id}/validation` / `/diagnosis` 返回 `{ok:true, degraded:true, hasReports:false}`，**不抛 500** |
| 解析引擎配额/限流/超时/5xx | 自动降级到本地 docling 重试一次（§5.7） |
| 并发冲突 | `EXTRACT_BUSY` / `SERVICE_BUSY` 拒绝，不排队堆积 |
| 队列满 | `submit()` 返回 false → HTTP 503 |

兜底话术分三池（`NO_HIT` / `TIMEOUT` / `UPSTREAM`），每池 3 条轮换，并明确标记 `source=fallback`，统计时要与真实答案区分。

---

## 12. 部署与运维

### 12.1 前置条件

- Docker Desktop（WSL2 引擎），建议 4C/8G 以上，磁盘 ≥ 20GB；
- JDK 23（仅本地改后端时需要）；
- Node.js 18+（仅本地改前端时需要）；
- Go 1.24+（仅构建 MinIO 镜像时需要，见下方「关于 MinIO」）；
- 一个 OpenAI 兼容的模型服务（对话 + Embedding + Rerank）。

**关于 Gradle**：`backend/gradle-8.10.2/` 是约 145MB 的本地发行版，**不入仓库**（`.gitignore` 已排除）。新 clone 后有两种做法：

1. 把 Gradle 8.10.2 发行版放到 `easygraph/backend/gradle-8.10.2/`（保持离线构建）；
2. 或把 `backend/Dockerfile` 的基础镜像换成官方 `gradle:8.10.2-jdk23`，删掉 `COPY gradle-8.10.2`，改用 `gradle bootJar`。

`Dockerfile.fast` 需要宿主机先产出 `build/libs/*.jar`，同样依赖本地 Gradle。

**关于 MinIO**：`s3` 服务用的是本地构建的 `easygraph-minio:latest`，其源码**不入仓库**——上游 MinIO 开源项目已归档，官方镜像也一并从 Docker Hub / GHCR 撤下（`dl.min.io` 返回 `410 Gone`），没有现成镜像可拉。因此固定走「自行拉源码 + 本地编译」：

```powershell
cd easygraph/minio
.\fetch-minio-src.ps1      # 拉上游源码（约 36MB，浅克隆）
.\build-linux.ps1          # 编译 linux/amd64 静态二进制（需 Go 1.24+）
docker build -t easygraph-minio:latest .
```

没有 Go 时可用容器编译：`docker run --rm -v "${PWD}:/src" -w /src golang:1.24-alpine go build -o minio-master/minio-linux -tags=kqueue,dev .`
细节见 `easygraph/minio/README.md`。

### 12.2 首次部署

```powershell
copy .env.example .env
notepad .env          # 填 LLM/Embedding/Rerank Key 与各数据库密码

cd easygraph/minio
.\fetch-minio-src.ps1                              # 拉 MinIO 源码（不入仓库）
.\build-linux.ps1                                  # 编译 linux/amd64 静态二进制
docker build -t easygraph-minio:latest .           # 构建 s3 镜像

cd ..
docker compose -f docker-compose.yml up -d
docker compose -f docker-compose.yml ps      # 应为 12 个容器
```

`backend` / `frontend` / `lightrag` / `llm-service` 四个镜像需要先构建：

```powershell
cd easygraph
.\local-start.ps1      # 构建镜像 → 启动 → 自检
```

首次启动要等健康检查通过（1~2 分钟），然后访问 `http://localhost:12800`。

数据库表不用手工建，Flyway 在 `prod` profile 启动时自动执行 V1~V15。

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
| `LLM_BINDING_HOST` / `LLM_BINDING_API_KEY` / `LLM_MODEL` | 生成用模型（llm-service 侧，Compose 覆盖为指向 llm-service 的内网地址）；**生成侧用大模型**：小模型会漏引用，大模型关思考后首字仍可接受 |
| `LLM_REASONING_EFFORT` | 生成侧推理强度（`none` 关闭思考）。用纯字符串而非 `extra_body`：Compose 的 env_file 会剥掉 JSON 双引号，`extra_body` 变字符串后 SDK 报错 |
| `EXTRACT_LLM_MODEL` / `EXTRACT_LLM_TIMEOUT` | 建库抽取用模型与超时（lightrag 容器读）；**建库用大模型**：离线任务不敏感于延迟，用大模型换准确率 |
| `EXTRACT_OPENAI_LLM_REASONING_EFFORT` / `EXTRACT_OPENAI_LLM_MAX_TOKENS` | 抽取角色关思考与输出上限；开思考会让单块从 15s 变 90s 且吃光 token 预算导致 JSON 截断 |
| `KEYWORD_LLM_MODEL` | 提问抽词用模型（lightrag 容器读）；**低层词是实体检索锚点**，选抽得全的那个（实测 V4.1-Flash 抽 4 个，V3 只抽 2 个） |
| `KEYWORD_OPENAI_LLM_REASONING_EFFORT` / `KEYWORD_OPENAI_LLM_MAX_TOKENS` | 抽词角色关思考与输出上限 |
| `EMBEDDING_BINDING_HOST` / `EMBEDDING_MODEL` / `EMBEDDING_DIM` | 向量模型（默认 `BAAI/bge-m3`，1024 维） |
| `RERANK_MODEL` / `RERANK_BINDING_HOST` | 重排模型 |
| `WORKSPACE=all_topics` | 唯一 workspace |
| `PROMPT_DIR=/var/lightrag/prompts` | 提示词共享卷 |
| `RABBITMQ_*` | 队列连接（backend 读取） |
| `LIGHTRAG_PARSER` | 解析路由规则（分号分隔，见 §5.6）；**格式白名单由它推导**，改了前端上传支持范围立刻跟着变 |
| `BAIDU_API_KEY` / `BAIDU_SECRET_KEY` | 百度 PaddleOCR-VL 在线解析；缺任一项 `pdf:baidu` 规则不生效，PDF 落 legacy |
| `DOCLING_ENDPOINT` | 本地版面解析服务地址（docling 容器默认不启动） |
| `DOC_GATE_*` / `DOC_FIDELITY_*` / `DOC_MOJIBAKE_*` / `DOC_VLM_AUDIT_RATE` | 闸门阈值与抽检比例（明细见 §5.6.3） |
| `DOC_PARSER_FALLBACK` | 解析失败降级目标引擎（默认 `docling`，见 §5.7） |
| `QDRANT_HNSW_M` / `QDRANT_HNSW_EF_CONSTRUCT` / `QDRANT_HNSW_FULL_SCAN_THRESHOLD` | Qdrant HNSW 索引参数（默认 16 / 100 / 10000）；改参数不需要改代码，但**已建的 collection 不会自动重建** |
| `LIGHTRAG_SUPPORTED_FORMATS_CACHE_SECONDS` / `LIGHTRAG_SUPPORTED_FORMATS_FALLBACK_CACHE_SECONDS` | 格式白名单缓存 / 兜底缓存 TTL（默认 60s / 15s，backend 读取） |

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
| 闸门阈值（`DOC_*`） | 不用重启，`docker compose up -d lightrag` 即可（每次调用实时读环境变量） |
| 格式白名单（`LIGHTRAG_PARSER` 改了） | 不用重启；缓存 TTL 60s 内自动生效 |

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
curl http://localhost:12800/api/docs/supported-formats                   # extensions + engines
```

功能验证：

1. 建主题 → 有 4 个普通子主题 + 1 个「其他」；
2. 上传 `easygraph/data/demo/university-physics/mechanics.md` → 进度到 `done`；
3. `GET /api/topics/{id}/stats` 实体数 > 0；
4. `GET /api/topics/{id}/graph` 有节点和边；
5. 提问 `mode=bm25` 与 `mode=mix` 都能返回 `delta` 和 `stream_end`；
6. `GET /api/admin/log?limit=5` 返回 JSON 行数组（不是 HTML）；
7. 文档详情页「解析与校验」页签能看到准入 + 保真两份报告；
8. `POST /api/docs/preview` 能返回转换后的 Markdown（不产生任何抽取记录）。

### 12.6 排障速查

| 症状 | 先查 | 常见原因 |
|---|---|---|
| 页面 502 | `docker ps` / `docker logs easygraph-backend` | backend 未起或健康检查未过 |
| 接口返回 HTML | URL 是否少了 `/api` | 命中 SPA 回退 |
| 上传一直排队 | `GET /api/pipeline/queue` | worker 未启动（`worker-enabled=false`） |
| 上传卡 `extracting` | `docker logs easygraph-lightrag` | 模型 Key 错、额度耗尽 |
| 上传被拒（400） | 文档详情页「解析与校验」页签 | 准入闸门拒绝：格式 / 大小 / 加密 / 内容与后缀不符 |
| 抽取失败想知道原因 | `GET /api/docs/{id}/diagnosis` | 返回失败阶段 + 原因码 + 修复建议 |
| PDF 解析报"已尝试降级但本地引擎不可用" | `docker compose --profile docling ps` | docling 容器没启动（默认不启动） |
| 实体数为 0 | 卷内 `all_topics.yml` | 提示词缺失/为空，LightRAG 回落默认 |
| 主题有图、子图空 | Neo4j label | 只打了 `topic_` 没打 `sub_` |
| 选了子图但回答还是本主题其它子图的内容 | 是不是跨主题提问 | 跨主题时子主题过滤退化（§7.2.1） |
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

**Step 4 提问**：进 `/#/query` → 勾主题（可多选）→ 选模式 → 提问。回答流式出现，下方有模式标签和「看 AI 走过的图」。

### 13.2 上传前先预览（人工订正）

文档管理页 `/#/doc` 选好文件后，**先预览再入库**：

1. 选文件 → 点预览 → 前端调 `POST /api/docs/preview`（只转换、不抽取）；
2. 弹窗（`DocPreviewDialog.vue`）显示转换后的 Markdown + 两份校验报告（准入 / 保真）+ 转换指标；
3. 直接在弹窗里改掉明显的 OCR 错字；
4. 点确认 → 前端把订正后的全文作为 `markdownOverride` 随 `POST /api/docs/upload` 提交。

后端把订正稿单独存成一个 `.md` 对象（`FileStorageService.storeCorrectedMarkdown`），
指针写进 `topic_file.markdown_path`；抽取链路（`IngestService`）在 `markdown_path` 非空时
**改读这一份**（`.md` 走 native 引擎，是最保真的入队路径）。**原件仍完整保留在
`storage_path`**——"下载原文"和文档详情页看到的始终是用户上传的那份。

预览服务不可用（比如 PDF 缺百度密钥）时后端回 `skipAllowed=true`，前端提示
"可以跳过预览直接上传"。

### 13.3 看解析与校验结果

`/#/doc/:id` 有 5 个页签：原文 / 块 / 实体 / 关系 / **解析与校验**。

「解析与校验」页签在**第一次切到时**才去拉 `GET /api/docs/{id}/validation`：

- 有报告 → 展示准入结论（格式 / 大小 / 加密 / 每页字符数）与保真结论
  （覆盖率 / 乱码率 / 表格·公式·标题丢失比例）；
- 文档失败时额外拉 `GET /api/docs/{id}/diagnosis`，展示**失败在哪一层**
  （admission / conversion / fidelity / parse / analyze / extract / merge）、
  原因码、中文说明与**修复建议**；
- 文档走过降级路径时（`fallback` 字段非空）会提示"已自动改用本地引擎"。

### 13.4 看当前支持哪些格式

`/#/parser/capability` 是**解析引擎能力矩阵**页：

- 上半部分按后缀列（哪些格式能上传）；
- 下半部分按引擎列（哪个引擎认领哪些后缀），并标出"多引擎认领"的高风险格式——
  这些格式的归属由 `LIGHTRAG_PARSER` 路由规则决定，规则一改链路就变。

数据来自 `GET /api/docs/supported-formats`，后端从 LightRAG 的
`GET /documents/supported_file_types` 实时推导并缓存（60s），LightRAG 不可达时退回
一份与解析注册表对齐的兜底清单（TTL 15s）。

### 13.5 按子图提问

在 `/#/query` 顶部的**图谱下拉**里选某个子图 = 本次提问只检索该子主题的内容
（后端 `subTopicId` 过滤）。**跨主题提问（勾选多个主题）时子图下拉禁用**，因为子主题
从属于单个主题，此时子主题过滤退化为只做主题级过滤。

### 13.6 提问润色

`/#/query` 输入框旁的 ✦ 按钮 → 调 `POST /api/chat/rewrite` → 弹对比框把
「原问题」与「改写后的问题」并排摆出 → 选"用改写后的"或"保留原问题"。
润色只调整措辞、不改变问题语义，也不代表检索结果一定更好——所以由用户拍板。

### 13.7 参数怎么调

顶部「⚙ 参数」：历史轮数 8、温度 0.3、Top-K 8。知识问答保持温度 0.2~0.5；要更多证据把 Top-K 调大。

### 13.8 常见问题

- **回答没有引用/证据**：检查是否选了主题、该主题是否有抽取完成的文档、模式是否用了 `llm`。
- **某个子图看不到文档**：文档子主题归属可能为空，去文档管理改归属，或调 `POST /api/docs/fix-mapping`。
- **「其他」里文档太多**：在子图管理里逐个改归属；「其他」只是兜底桶，不做语义分类。
- **日志页 token 数永远为空**：当前没有 token 来源，不编造数据。
- **想对比不同检索效果**：固定同一个问题，依次用 `bm25` → `naive` → `local` → `mix`，看引用片段差异。
- **上传被拒 / 抽取失败**：先看文档详情页的「解析与校验」页签（失败阶段 + 原因码 + 修复建议），
  再看 `GET /api/admin/log?event=upload_diagnostic` 里的上传失败诊断包。
- **PDF 抽取失败但百度没报错**：可能走了降级路径（`fallback` 非空），版面质量与在线解析不同。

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
| **提问润色** | `llm-service/app/routers/prompt.py::rewrite` + `app/graphs/prompt_simple.py::rewrite_question` + `app/prompts/question_rewrite.txt`；Java 侧 `ChatController.rewrite` |
| 召回请求构造 | `client/SingleLightragClient.java` |
| **主题范围过滤** | `service/topic/TopicScopeService.java`（`resolve` / `filterChunks` / `filterEntities` / `filterRelations`） |
| **子主题范围收窄** | `TopicScopeService.resolve(topicIds, subTopicId)` + `TopicBindingMapper.selectKeysByTopicsAndSubTopic` + `Neo4jClient.entityKeysByTopicSubLabel` / `relationKeysByTopicSubLabel` |
| **主题/子主题过滤执行** | `llm-service/app/graphs/answer.py` 的 `filter_node`（+ `retrieval/bm25.py` 的白名单收窄） |
| BM25 | `llm-service/app/retrieval/bm25.py` + `routers/bm25.py` |
| 图切片、label | `service/graph/TopicGraphCropService.java` + `client/Neo4jClient.java` |
| 队列 | `client/RabbitPipelineClient.java` + `RabbitPipelineConfig.java` + `pipeline/PipelineQueueWorker.java` |
| 文档搜索 | `search/DocIndexService.java` / `DocSearchService.java` |
| **上传格式白名单** | `service/ingest/SupportedFormatsService.java`（事实源是 LightRAG 的 `supported_file_types`） |
| **准入校验 / 保真闸门** | `lightrag/lightrag/lightrag/parser/validate/`（`gate.py` / `fidelity.py` / `textquality.py`） |
| **闸门接入层（源侧 vs 产物侧）** | `lightrag/lightrag/lightrag/parser/validate/gate_runner.py`（`run_fidelity_gate` / `product_facts_from_ir` / `source_facts_from_metadata`） |
| **失败分层与诊断包** | `lightrag/lightrag/lightrag/parser/validate/failure.py`（`FailureStage` / `ParseFailure` / `build_failure_diagnostic` / `repair_suggestions`） |
| **DOCX 源侧事实** | `lightrag/lightrag/lightrag/parser/docx/source_facts.py`（`collect_docx_source_facts`） |
| **Markdown 中间层** | `lightrag/lightrag/lightrag/parser/mdconv/`（`converters.py` 转换 + `source_*` 指标、`parser.py` 引擎） |
| **PDF 在线解析引擎** | `lightrag/lightrag/lightrag/parser/external/baidu/`（`client.py` 提交+轮询+下载、`ir_builder.py` 转 IR） |
| **双渲染交叉校验** | `lightrag/lightrag/lightrag/parser/external/_md_twin.py`（docling 与 baidu 共用） |
| **解析失败降级** | `lightrag/lightrag/lightrag/parser/fallback.py`（判定）+ `parser/external/_base.py::_fallback_parse`（执行） |
| **预览（只转换不抽取）** | `lightrag/lightrag/lightrag/parser/preview.py`（`build_preview`）；Java 侧 `DocController.preview` |
| **人工订正稿入库** | `DocController.upload` 的 `markdownOverride` 参数 + `FileStorageService.storeCorrectedMarkdown` + `IngestService` 读 `markdown_path` |
| **上传失败诊断包** | `service/ingest/UploadDiagnosticService.java` + `client/LightRagUpstreamException.java` |
| **校验报告 / 诊断端点** | `client/LightRagClient.java`（`validationReport` / `diagnosisReport` / `previewFile`）+ `controller/DocController.java`（`validation` / `diagnosis` / `preview`） |
| **解析路由配置** | `LIGHTRAG_PARSER`（compose `environment`，分号分隔规则） |
| **闸门阈值校准** | `easygraph/scripts/calibrate_gate_thresholds.py`（离线，扫候选阈值 + 混淆矩阵 + F1） |
| **解析引擎对照实验** | `easygraph/scripts/compare_parse_engines.py`（离线，baidu vs docling） |
| 表结构 | `resources/db/migration/V*.sql`（新增用 V16，不要改旧文件） |
| 前端页面 | `frontend/src/views/{领域}/` |
| 前端路由 | `frontend/src/router.js` |
| 前端请求 | `frontend/src/composables/` |
| 回答排版、引用 | `frontend/src/utils/markdown.js` |
| **引用来源标签** | `frontend/src/components/chat/CiteHoverBubble.vue` + LightRAG `utils.py::convert_to_user_format` |
| 错误码 | `error/GraphQaErrorCode.java`（HTTP 层）/ `parser/validate/report.py::Reason`（文档层） |
| 部署配置 | `easygraph/docker-compose.yml` |

### 14.1 动手前的检查清单

1. 这个改动属于哪个角色（前端 / Java 壳 / llm-service / LightRAG）？跨角色就要同时改两边契约。
2. 数据写哪个存储？会不会破坏"只有 Java 写业务库"的边界？
3. 会不会影响 label 打标？影响就意味着图里看不到。
4. 新增模式是否在 `queryModes.js` 与 `ChatController` 两处都改了？
5. 表结构变更是否新建了 V16？
6. 改闸门阈值时，**源侧事实是否仍然独立于产物侧**？（同源差分恒等，永远测不出丢失）

---

## 15. 已知限制

### 15.1 设计边界

- **主题隔离是逻辑隔离**：靠 label，未做数据库级隔离；打标失败会导致数据不可见。
- **不能物理删除单个主题的图数据**：共享实体可能被其他主题引用。
- **BM25 是全量重建**：没有增量索引，数据量大时重建会变慢。
- **子主题维度检索过滤已支持，但跨主题提问时会退化**：选了子主题时，检索范围收窄到
  「该主题 ∩ 该子主题」（映射表口径 + Neo4j `sub_` label 口径 + `topic_file` 台账口径，
  见 §7.2.1）；但**多选主题（`topicIds.size() > 1`）时子主题过滤自动退化为只做主题级过滤**
  ——子主题从属于单个主题，跨主题时归属不明确。
- **单 worker 串行抽取**：吞吐有限，这是为了保护 LLM 额度；要提速应部署多实例 worker，而不是本机线程池。
- **`exact` 的流式通道仍会生成回答**，与前端标签"不生成"不一致（同步接口符合标签语义）。
- **准入校验按后缀而非按内容类型判定支持**：`.txt`/`.json` 等纯文本格式在白名单里，但
  它们没有结构可保真，走的是 `legacy` 纯文本抽取。
- **保真闸门是统计性的，不是逐字对照**：覆盖率、乱码率、结构差分能发现"少了东西"，
  发现不了"每个字都对但归属错了"——那属于语义层，由抽检与人工复核兜底。
- **保真闸门的单位不可比处直接跳过**：源侧公式数（`<math>` 元素）与产物侧公式数
  （`$$…$$` 块）单位不同，这类差分被标 `comparable: False` **跳过**，
  即"没测"而不是"测出丢了"。所以公式/标题的丢失率并非对所有格式都有效。
- **VLM 抽检只覆盖 PDF**：其它格式没有"渲染后的原页面"可比。抽检比例
  `DOC_VLM_AUDIT_RATE` 默认 5%，且不阻塞入库。
- **降级是单次重试，且不改变路由偏好**：百度配额/限流/超时/5xx/连接失败时改用 docling
  重试一次，但下次重抽仍先试百度；文件本身的问题一律不降级。

### 15.2 已知未完成

- `log_sink.py` 的模块级单例在并发下可能串 `requestId`。
- 日志里的 `tokensIn` / `tokensOut` 恒为空，没有真实 token 计量。
- `useNeo4j.js` 的 `types()/graph()/node()` 是死代码，指向不存在的端点。
- `utils/lightrag-config.js` 的旧端口映射已无用。
- **闸门阈值尚未按本项目语料校准**：准入与保真阈值（覆盖率 60%/35%、乱码 5%/20%、
  结构差分 20%/40%、每页字符数 200）取自通用实践，**尚未按中文学科教辅语料校准**。
  校准工具已就绪：`easygraph/scripts/calibrate_gate_thresholds.py`——读样本清单 JSON
  （`path` + 人工标注 `label` + 可选 `markdown_path`），对每个样本跑两道闸门、采集特征向量，
  输出 JSONL，再扫候选阈值组合算混淆矩阵与 F1，推荐最优组合并写成 `.env` 片段：

  ```powershell
  # 1) 生成样本清单模板（标注语义：complete / partial / garbled / unreadable）
  python easygraph/scripts/calibrate_gate_thresholds.py --make-template samples.json
  # 2) 跑校准（产出特征 JSONL + 推荐阈值）
  python easygraph/scripts/calibrate_gate_thresholds.py samples.json `
      --jsonl-out out/features.jsonl `
      --recommended-out out/recommended_thresholds.json
  # 3) 把推荐值写成 .env 片段（不碰真正的 .env），再人工抄进 .env
  python easygraph/scripts/calibrate_gate_thresholds.py samples.json --apply .env.calibration.out
  ```

  该脚本对 DOCX 直接读 OOXML、对 PDF 用 `pypdf` 逐页抽取，**不复用转换器产物**
  ——源侧事实必须独立，否则差分恒等、测不出丢失。
  校准完成后仍需用"下游答对率增量"验证闸门真的有用。
- **解析引擎对照实验已有脚本但结论待定**：`easygraph/scripts/compare_parse_engines.py`
  对同一份文档分别跑 baidu / docling，量各自的产物事实（字符数 / 表格数 / 单元格数 /
  公式数 / 标题数 / 页数）做对照；某个引擎缺凭证或不可达时记为 `skipped` 不影响其余引擎。
  目前还没有基于该对照的正式结论。
- mdconv 目前只服务 pptx/xlsx/html；DOCX 走 native（保真更高），未做 Markdown 往返。
- Qdrant 的 HNSW 参数（`QDRANT_HNSW_M` 等）只对**新建** collection 生效，
  已建的 collection 不会自动重建索引参数。

### 15.3 不适合写进文档的说法

以下说法与代码不符，不要沿用：

- "向量存在 pgvector"——向量在 Qdrant，pgvector 扩展未启用；
- "每个主题一个 LightRAG 容器/workspace"——只有一个 `all_topics`；
- "Java 直连大模型"——已全部收口到 llm-service；
- "提示词创建后锁定"——没有锁定机制，随时可改；
- "Elasticsearch 未使用"——文档搜索在用，失败才回退 MySQL；
- "有两个问答页"——只有 `QueryView` 一个，`/query/chat` 是重定向；
- "问答链路不能按子主题过滤"——已支持，只是跨主题提问时退化（§7.2.1）；
- "上传前只能看到抽取结果"——有预览端点，可以先看（甚至先订正）再入库（§5.6.8）。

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
| `topic_file` | 文档台账：归属、存储路径、`markdown_path`（人工订正稿）、doc_id、抽取快照、实体/关系数 |
| `ingest_track` | 抽取进度：阶段、百分比、事件 |
| `pipeline_run` | 管道运行：kind、mode、status、stages、error |
| `conversation` | 会话 |
| `message` | 消息：文本、HTML、引用 |
| `qa_trace` | 问答留痕：实体/关系/块、模式 |
| `service_log` | 服务日志：级别、模块、事件、requestId |
| `topic_binding` | 主题与实体/关系/块的映射（V13），含 `sub_topic_id` 维度（子主题过滤的映射表口径） |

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
| 准入闸门 | 文件进流水线**之前**的闸门：格式 / 大小 / 加密 / 每页字符数 |
| 保真闸门 | 转换**之后**的闸门：覆盖率 / 乱码率 / 表格·公式·标题丢失率 |
| 源侧事实 | 从**源文件本身**量出来的数字（`source_*`），保真差分的独立一侧 |
| 产物侧事实 | 从**转换产物**（IR 或 Markdown）量出来的数字（`tables` / `formulas` / `headings`） |
| 可比性 / comparable | 源侧与产物侧单位是否一致；不一致则该差分被跳过（"没测"而非"测出丢了"） |
| 降级 / fallback | 在线解析引擎因配额 / 限流 / 超时 / 5xx / 连接失败而失败时，改用本地引擎重试一次 |
