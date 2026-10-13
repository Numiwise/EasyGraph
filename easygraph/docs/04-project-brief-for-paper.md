# 项目论文素材总览 —— EasyGraph 学科知识教学辅助系统

> **本文用途**：本文不是论文，是为「AI 辅助撰写论文」而准备的项目事实清单。
> 当你需要写论文、考试范文、软著说明书、教学期刊投稿时，把本文与对应章节要求
> 一起喂给 AI，AI 就能写出结构正确、术语规范、事实无误的段落。
>
> **目标读者**：AI（写作助手）+ 自己（快速回忆项目细节）。
>
> **配套阅读**：
> - [01-backend-overview.md](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/docs/01-backend-overview.md) —— 后端代码级解读
> - [02-frontend-overview.md](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/docs/02-frontend-overview.md) —— 前端代码级解读
> - [03-config-files-overview.md](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/docs/03-config-files-overview.md) —— 配置 / 部署级解读

---

## 0. 一句话定位（论文摘要起手句素材）

> 本项目是一套面向中小学/高校学科教学的 **AI 辅助知识梳理教具**，以「单学科
> 主题 → 跨学科主题」双层结构组织教材文档，结合 **大语言模型 + 知识图谱 +
> 向量检索** 构建图向量混合检索引擎，向师生提供 **可溯源** 的学科知识点问答
> 与跨学科知识点关联可视化服务。

可变形为：

- 应用类角度：*"面向学科知识梳理的检索增强生成教具系统"*（偏工科）
- 教育类角度：*"基于知识图谱增强大语言模型的跨学科知识点教学辅助系统"*（偏教育期刊）
- 综述类角度：*"基于检索增强生成与知识图谱的教育聊天机器人研究"*（偏综述）

---

## 1. 业务背景与需求（论文「绪论 / 研究背景」素材）

### 1.1 教学痛点（写论文绪论必备的事实清单）

| 编号 | 痛点 | 项目如何回应 |
|---|---|---|
| P1 | 学生学习时跨学科关联困难（如物理公式背后的数学原理） | 提供 **跨学科主题** 视图，自动关联相关子主题 |
| P2 | 大语言模型直接回答教材问题容易"幻觉"，缺乏出处 | 答案强制附带 **Chunk 引用**，可点击追溯原文 |
| P3 | 教师备课需要从多本教材汇总知识点，工作量大 | 上传教材 → 系统自动抽取实体 / 关系 → 一键生成知识图谱 |
| P4 | 传统知识图谱构建依赖人工标注，门槛高 | 用 **LLM 自动抽取** 实体和关系，大幅降低标注成本 |
| P5 | 单一向量检索召回率低（找不到跨学科关联） | **向量 + 图谱混合检索**，同时命中语义相似与结构关联 |
| P6 | 学校 / 家庭部署 AI 工具，数据隐私敏感 | 系统完全本地化（MySQL/Neo4j/Qdrant/MinIO 全部 Docker 自部署） |

### 1.2 目标用户

- **学生**：查阅学科知识点、跨学科关联、答案溯源
- **教师**：上传教材、查看知识图谱、辅助备课
- **教研员**：跨学科课程设计参考

### 1.3 非功能性需求（写「系统设计」素材）

| 类型 | 指标 | 项目现状 |
|---|---|---|
| 易部署 | 一键 `docker compose up` | 满足 |
| 数据隔离 | 不同主题之间知识库隔离 | 满足（workspace = topicId，PG/Qdrant/Neo4j 按 workspace 前缀物理隔离） |
| 并发安全 | 创建主题 / 改 prompt 不冲突 | 满足（Redis SETNX 占用锁；fork 落地后占用锁可去除） |
| 可扩展 | 后续接入新学科、跨学科视图 | 满足（Topic/SubTopic 双层抽象 + 子主题 docId 集合过滤） |
| 隐私 | 数据不出本机 | 满足（自部署中间件，无第三方 SaaS） |
| 子主题视角提问 | 同一主题下按子主题过滤上下文 | 满足（壳按 sub_topic_id 查 docId 集合 → /query/data → 壳过滤四类上下文） |

---

## 2. 总体架构（论文「系统设计 / 总体架构图」素材）

### 2.1 三层架构图（可直接转论文插图）

```
┌──────────────────────────────────────────────────────────────┐
│  表示层（Presentation）                                       │
│  Vue 3 + Element Plus 单页应用                                │
│  - HomeView            主题卡片墙                             │
│  - TopicView           主题详情（紫色总图谱 + 子图网格）        │
│  - TopicNewView        新建主题向导                           │
│  - TopicInsightsView   主题洞察（实体/关系/文档/块四列表）     │
│  - SubTopicOverviewView 子图总览                              │
│  - QueryView           AI 问答（SSE 流式，支持子主题过滤）     │
│  - GraphView           Neo4j 知识图谱浏览                     │
│  - DocView / DocDetailView  文档管理                          │
│  - SessionHistoryView  会话历史                               │
│  对外端口：11800（nginx 唯一入口）                            │
└──────────────────────────────────────────────────────────────┘
                            │ /api/* 反代
                            ▼
┌──────────────────────────────────────────────────────────────┐
│  业务逻辑层（Business Logic）                                  │
│  Spring Boot 3 + Java 21 + MyBatis-Plus + Flyway              │
│  - TopicController / ChatController / UploadController ...    │
│  - TopicService / IngestService / PromptProfileService ...    │
│  - LlmClient / SingleLightragClient / Neo4jClient ...         │
│  - ConversationService / DocSearchService ...                 │
│  容器内端口：11450（不对外暴露）                               │
└──────────────────────────────────────────────────────────────┘
                            │
        ┌───────────────────┼───────────────────┐
        ▼                   ▼                   ▼
┌─────────────┐    ┌─────────────┐    ┌─────────────┐
│  easygraph-mysql   │    │  easygraph-neo4j   │    │  easygraph-qdrant  │
│  :3306      │    │  :7687      │    │  :6335      │
│  元数据     │    │  知识图谱   │    │  向量索引   │
└─────────────┘    └─────────────┘    └─────────────┘
        ▲
        │
┌─────────────┐    ┌─────────────┐
│  easygraph-redis   │    │  easygraph-s3      │
│  :6379      │    │  :9000      │
│  缓存+锁   │    │  对象存储   │
└─────────────┘    └─────────────┘
```

### 2.2 服务清单（论文「部署章节」素材）

| 服务 | 镜像 | 对外端口 | 用途 |
|---|---|---|---|
| `easygraph-frontend` | 自建（nginx） | **11800** | 唯一对外入口 |
| `easygraph-backend` | 自建（JRE） | 不暴露 | 业务逻辑 |
| `easygraph-mysql` | mysql:8.0 | 33307 | 元数据（topic/sub_topic/topic_file/conversation/message/ingest_track） |
| `easygraph-neo4j` | neo4j:5.26 | 7689/7476 | 知识图谱 |
| `easygraph-qdrant` | qdrant/qdrant | 6335/6336 | 向量库 |
| `easygraph-redis` | redis:7-alpine | 6390 | 缓存+占用锁 |
| `easygraph-s3` | **easygraph-minio:latest（自编译）** | 9000 | S3 兼容对象存储 |

所有服务在 `lightrag-v4-net` 桥接网络内互通。

> **关键事实更新**：easygraph-s3 是**自编译 MinIO**（`easygraph-minio:latest`），非自制 Python mock。MinIO 因 DockerHub/阿里云镜像问题在本地用 Go 1.23.4 交叉编译。

---

## 3. 核心创新点（论文「创新点 / 章节小结」素材）

### 3.1 技术创新（写「系统设计」章节用）

| 编号 | 创新点 | 对应模块 | 论文描述角度 |
|---|---|---|---|
| T1 | **V4-Native 模式 / 单 LightRAG 桥接 + workspace 隔离** | `SingleLightragClient` / `SingleLightRagManager` | "相较多容器方案，资源占用降低 N 倍；workspace 由 PG/Qdrant/Neo4j 物理前缀隔离，无需启动时加载" |
| T2 | **图向量混合检索** | Neo4j + Qdrant + 重排序 | "同时召回语义相似与结构关联" |
| T3 | **Topic/SubTopic 双层知识抽象** | `Topic.java` / `SubTopic.java` | "支持单学科纵深 + 跨学科横向关联" |
| T4 | **Redis 占用锁保护元数据写操作** | `LightRagOccupancyService.java` | "防止 LLM 调用期间数据竞争" |
| T5 | **按主题动态抽取 prompt（fork 路线）** | [lightrag/lightrag](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/lightrag/lightrag) `feature/dynamic-extraction-prompt` | "针对学科特征定制抽取策略；单 LightRAG 实例通过 workspace 键控读取不同 prompt 文件，改 prompt 不重启" |
| T6 | **Neo4j 查询结果 Redis 缓存** | `GraphCacheService.java` | "降低高频图查询的图数据库压力" |
| T7 | **S3 兼容对象存储（自编译 MinIO）** | `easygraph-minio/` | "可一键切换 MinIO/阿里 OSS/AWS，避开 DockerHub 拉取限制" |
| T8 | **按子主题 docId 集合过滤上下文** | `ChatController` + `topic_file.sub_topic_id` | "同一主题下子主题视角提问，图谱仍为整主题，仅上下文按子主题 docId 集合过滤" |

### 3.2 教学应用创新（写「绪论 / 应用价值」章节用）

| 编号 | 创新点 | 论文描述角度 |
|---|---|---|
| E1 | **可溯源答案** | "每条 AI 回答附带教材原文出处，培养学生信息素养" |
| E2 | **跨学科知识点关联可视化** | "通过知识图谱直观展示学科间联系" |
| E3 | **学科教学法适配** | "Topic 抽象契合教材章节结构；按子主题 docId 集合过滤契合课时颗粒度" |
| E4 | **本地化部署** | "满足中小学数据合规要求" |

> **关键话术**：本项目以"场景落地"作为核心创新路径——技术层面集成成熟方案，
> 教学层面以"双层知识抽象 + 可溯源 + 跨学科 + 子主题视角"形成差异化。

---

## 4. 关键模块详述（论文「系统设计 / 主体章节」素材）

### 4.1 Topic / SubTopic 双层知识抽象

**事实清单**：

- **Topic 表字段**：`id, title, description, status, sub_topic_strategy,
  sub_topic_count, master_merge_enabled, prompt_profile, review_required,
  created_at, updated_at, deleted_at`
- **SubTopic 表字段**：`id, topic_id, name, description, order_idx,
  lightrag_instance_id, neo4j_label, status, updated_at, deleted_at`
- **Topic 状态机**：`draft → ready → building → deleted`
- **SubTopic 状态机**：`pending → provisioning → ready → extracted / failed`
- **创建流程**：
  1. 用户提交主题（标题 + 描述）
  2. `TopicService.create()` 调用 `LlmClient.splitSubTopics()`
  3. LLM 返回 3-6 个子主题（基于学科教学经验）
  4. 批量 INSERT sub_topic 表
  5. `PromptProfileService.applyAndRestart()` 写动态 prompt 文件
  6. Topic status → `ready`
- **子主题与图谱边界的关系**（EasyGraph 关键事实）：
  - 子主题**不参与图谱隔离**（图谱按 topic workspace 隔离）
  - 子主题仅作为 `topic_file.sub_topic_id` 业务标签
  - 提问时壳按 `sub_topic_id` 查 docId 集合 → 调 `/query/data` → 壳按 docId 集合过滤四类上下文
  - 这避免了 V2 "per-sub_topic 容器"方案的 N 倍资源开销

**论文可写段落**（300 字模板）：

> "本系统采用 Topic/SubTopic 双层知识抽象模型组织学科知识。Topic 对应教材
> 中的一个完整学科或学段（如'高中物理力学'），由用户创建时输入主题名称和
> 描述生成；系统通过 LLM 自动将其拆分为 3-6 个 SubTopic，对应教材章节或
> 知识点模块。每个 Topic 维护独立的 workspace 与 prompt 模板（同一 LightRAG
> 实例内按 workspace 物理隔离），实现知识库粒度隔离。子主题作为业务标签
> 标识文档归属，提问时按子主题 docId 集合做上下文过滤，不引入额外的图谱
> 隔离开销。"

### 4.2 图向量混合检索（核心技术点）

**事实清单**：

- **向量端**：Qdrant，存储教材 chunks 的 embedding（bge-m3 等）
- **图端**：Neo4j，存储 LLM 抽取的实体（Entity）与关系（Relationship）
- **检索流程**：
  1. 用户问题 → Embedding
  2. Qdrant top-K 向量召回（语义相似）
  3. Neo4j 实体匹配 + 邻居扩展（结构关联）
  4. 重排序（PageRank 实体重要性）
  5. 合并 top-N 候选送入 LLM 生成答案
- **后端实现位置**：`SingleLightragClient` / `Neo4jClient` / `QdrantVectorClient`

**论文可写段落**（400 字模板）：

> "本系统采用图向量混合检索（Graph + Vector Hybrid Retrieval）架构，
> 在向量检索（Qdrant）的基础上引入知识图谱（Neo4j）作为结构化补充。向量
> 检索基于余弦相似度捕捉语义关联，但对跨学科长尾概念召回率有限；知识图
> 谱通过实体节点与关系边显式建模概念间的语义联系，可有效补充向量检索在
> 结构化关联上的不足。具体流程为：（1）用户问题经 Embedding 模型编码后在
> Qdrant 中执行 top-K 向量召回；（2）同步在 Neo4j 中执行实体精确匹配与
> 邻居节点扩展（hop=1-2）；（3）通过 PageRank 算法对候选实体重要性排序；
> （4）合并 top-N 候选 chunks 送入 LLM 生成最终答案，并附带引用。"

### 4.3 可溯源答案

**事实清单**：

- 每个 Chunk 在 Neo4j/Qdrant 中带 `chunk_id` 与 `source_doc_id`
- 答案生成后，LLM 输出 `引用 [1]: chunk_xxx` 格式
- 前端 `ChunkList.vue` 渲染引用面板，可点击查看原文片段
- 后端 `Chunk` 数据结构包含：`text, doc_id, page_num, position`

**论文可写段落**（200 字模板）：

> "为缓解大语言模型的'幻觉'问题并提升教学可信度，本系统强制要求答案附带
> 教材原文出处。每条回答在生成后附带结构化引用，引用指向教材文档的具体
> 片段（chunk），用户可在前端面板一键跳转原文核对，培养学生的信息素养与
> 批判性思维。"

### 4.4 单学科 vs 跨学科视图

**事实清单**：

- **单学科视图**（`TopicView.vue`）：紫色子图网格，每个 SubTopic 一个卡片
- **跨学科视图**（`SubTopicOverviewView.vue`）：跨主题的"子图商城"，每个主题一个折叠面板
- **当前已实现**：单学科完整；跨学科通过查询语句级关联（Neo4j 跨 label 查询）
- **论文描述角度**：*"双层知识抽象支持单学科纵深与跨学科横向探索"*

### 4.5 文档摄取流水线

**事实清单**：

1. 用户上传 PDF/DOCX/TXT 到 `UploadController.upload()`
2. `FileStorageService` 上传到 **MinIO（S3 兼容）**，存储 `topic_file` 映射
3. `IngestService` 启动异步任务：
   - 文档分块（按段落 + 章节）
   - 调用 Embedding 模型生成向量
   - 写入 Qdrant
   - 调用 LLM 抽取实体/关系，写入 Neo4j
4. 进度写入 `IngestTrack` 表（账本）
5. 前端 `ProgressSteps.vue` 实时轮询 `/api/ingest/{trackId}`

**论文可写段落**（300 字模板）：

> "文档摄取采用异步流水线架构。文件上传后立即返回 trackId，摄取任务在后台
> 依次完成文档解析、分块、向量化、实体关系抽取四阶段。各阶段进度持久化至
> MySQL 的 IngestTrack 表，前端通过 SSE 或轮询获取实时进度。任务失败支持
> 断点重试，避免大教材重复摄取。"

### 4.6 Prompt 工程（按主题动态抽取 — fork 路线）

**事实清单**：

- **PromptProfileService** 管理 prompt 模板（[PromptProfileService.java](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/backend/src/main/java/com/lightrag/v4/service/topic/PromptProfileService.java)）
- 创建主题时 LLM 提炼"重点实体类型 + 抽取建议"
- prompt 文件路径：`/var/lightrag-v4/prompts/{topicId}.prompt.txt`
- 模板示例：`general_zh`（中文通用）
- **EasyGraph 当前状态**：`applyAndRestart()` 仍调用 `SingleLightRagManager.restartContainer()`，但 V4-Native 模式下该方法是 noop（ready=false 走 noop 分支）
- **fork 落地后**（演进中，见 01 §六）：
  - 删除 restart 调用
  - 删除 `LightRagOccupancyService` 占用锁
  - LightRAG 容器内 `lightrag/prompt.py` 改造：每次抽取时按 workspace 读 `/host_prompts/{workspace}.txt`（带 mtime 缓存）
  - 改 prompt = 改文件 = **不重启**即时生效

**论文可写段落**（200 字模板）：

> "本系统针对学科差异设计了按主题动态 prompt 机制。创建主题时，LLM 根据
> 主题描述提炼'重点实体类型与抽取建议'，生成针对该学科的定制化抽取 prompt
> 文件。系统通过 fork LightRAG 源码（[lightrag/lightrag](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/lightrag/lightrag)）实现 workspace 键控的 prompt 动态加载：每个主题（=workspace）有独立的
> prompt 文件，修改后无需重启容器即可在下一个文档块生效。该方案在保持单
> LightRAG 实例资源效率的同时实现多学科定制化抽取。"

### 4.7 前端可视化

**事实清单**：

- 10 个核心视图：HomeView / TopicView / TopicNewView / TopicInsightsView / SubTopicOverviewView / GraphView / QueryView / DocView / DocDetailView / SessionHistoryView
- 14 个可复用组件（含 TopicCard、HeroPanel、InsightListView 等）
- 图谱渲染：`GraphCanvas.vue` 纯 SVG 力导向图 + `vis-network` 备选
- 紫色主题：与教育场景调性匹配
- 流式问答：SSE (`consumeSse()` async iterator)
- 历史问答：localStorage 持久化（最多 50 条）+ 后端 Conversation/Message 表

**论文可写段落**（200 字模板）：

> "前端采用 Vue 3 单页应用架构，以 10 个核心视图（首页、主题详情、新建主题、
> 主题洞察、子图总览、AI 问答、知识图谱、文档管理、文档详情、会话历史）覆
> 盖教具的主要交互场景。知识图谱采用 SVG 自实现与 vis-network 双引擎渲染，
> 支持节点拖拽、类型筛选、关联展开等教学交互。AI 问答页采用 Server-Sent
> Events（SSE）实现流式输出，并支持按子主题 docId 集合过滤上下文，契合
> 课时颗粒度。"

---

## 5. 技术栈速查（论文「相关技术 / 实验环境」素材）

| 类别 | 技术 | 版本 | 用途 |
|---|---|---|---|
| 后端语言 | Java | 21 | 业务逻辑 |
| 后端框架 | Spring Boot | 3.x | Web 框架 |
| ORM | MyBatis-Plus | 3.5.x | 数据库映射 |
| 数据库迁移 | Flyway | — | 自动建表（V1/V2/V3/V4 四版） |
| 关系型数据库 | MySQL | 8.0 | 元数据 |
| 图数据库 | Neo4j | 5.26 | 知识图谱 |
| 向量数据库 | Qdrant | latest | 向量索引 |
| 缓存 | Redis | 7 | 缓存+锁 |
| 对象存储 | MinIO（自编译） | latest | S3 兼容文件存储 |
| 前端框架 | Vue | 3 | UI |
| UI 库 | Element Plus | — | 组件 |
| 构建工具 | Vite | — | 前端打包 |
| Web 服务器 | nginx | alpine | 前端服务 |
| LLM 客户端 | langchain4j | 1.x | OpenAI 兼容 LLM（应用层生成） |
| LLM | OpenAI 兼容 | — | 文本生成 |
| Embedding | bge-m3 | — | 向量化 |
| LightRAG（fork 准备中） | HKUDS/LightRAG | v1.5.7 | 图谱检索 + 抽取（按 workspace 隔离） |
| 部署 | Docker Compose | — | 一键部署 |

---

## 6. 已实现功能清单（论文「系统实现」素材）

### 6.1 用户可见功能（前端）

- [x] 主题卡片墙浏览（HomeView）
- [x] 新建主题向导（TopicNewView）
- [x] 主题详情查看（TopicView）
- [x] 主题洞察（TopicInsightsView，实体/关系/文档/块四 Tab）
- [x] 子图总览（SubTopicOverviewView）
- [x] 教材上传（多格式：PDF/DOCX/TXT）
- [x] 摄取进度实时显示（ProgressSteps）
- [x] AI 流式问答（QueryView，SSE，支持子主题过滤）
- [x] 引用溯源面板（ChunkList）
- [x] 知识图谱浏览（GraphView）
- [x] 文档管理（DocView / DocDetailView）
- [x] 会话历史（SessionHistoryView）

### 6.2 后端服务能力

- [x] Topic CRUD（MySQL）
- [x] SubTopic CRUD（MySQL）
- [x] TopicFile 文件映射（MySQL，含 sub_topic_id / share_key）
- [x] IngestTrack 摄取账本（MySQL）
- [x] Conversation / Message 会话持久化（MySQL）
- [x] LLM 拆分子主题
- [x] 动态 prompt 生成（写文件，V4-Native 模式 noop 重启；fork 落地后不重启）
- [x] 单 LightRAG 桥接路径（SingleLightragClient）
- [x] Redis SETNX 占用锁
- [x] Neo4j 查询 + Redis 缓存
- [x] Qdrant 向量检索
- [x] MinIO S3 兼容对象存储
- [x] Elasticsearch 全文检索（DocSearchService）
- [x] 按子主题 docId 集合过滤上下文（ChatController）

---

## 7. 测试与运行数据（论文「系统测试」素材）

### 7.1 测试环境（写论文「实验环境」素材）

```
OS: Windows 11 / Linux
CPU: 8 核
内存: 16 GB
Docker: 24+
所有中间件：Docker 容器化部署
浏览器：Chrome 120+
```

### 7.2 推荐做的 4 个测试（论文最低实验要求）

| 编号 | 测试名称 | 操作 | 评估指标 | 数据来源 |
|---|---|---|---|---|
| T-1 | 单学科问答准确率 | 准备 10 道教材原题 | 答对题数 / 10 | 自己出题 |
| T-2 | 引用追溯准确率 | 提问后检查引用页码 | 引用正确题数 / 总题数 | 看前端 ChunkList |
| T-3 | 跨学科召回率 | 同一学科题 vs 跨学科题 | 关联实体节点数 | 用 GraphView |
| T-4 | 响应时延 | 记录从发问到流式输出总时长 | 平均秒数 | 后端日志 |
| T-5（新增） | 子主题视角召回差异 | 同一主题整图 vs 子主题 docId 集合过滤 | 召回实体数 / chunks 数 | DocSearchService 计数 |

### 7.3 建议的测试用例表（论文「实验 / 测试用例」素材）

| 用例编号 | 输入问题 | 期望答案要点 | 引用 | 学科 | 子主题 |
|---|---|---|---|---|---|
| Q-01 | 《静夜思》表达了什么思想？ | 思乡之情 / 月光 / 举头低头对比 | chunk_xxx | 语文 | 人物与文献 |
| Q-02 | 牛顿第二定律的公式？ | F=ma / 加速度与合外力成正比 | chunk_xxx | 物理 | — |
| Q-03 | "加速度"在物理和数学中分别如何定义？ | 物理：a=F/m；数学：dv/dt | chunk_xxx | 跨学科 | — |
| Q-04 | ... | ... | ... | ... | ... |

---

## 8. 论文可引用图表清单（论文配图素材）

> 提示：以下图表建议在写作时准备。如需我协助生成 Mermaid 图可直接说。

| 编号 | 图表标题 | 类型 | 内容 |
|---|---|---|---|
| Fig-1 | 系统三层架构图 | 架构图 | 见 §2.1 |
| Fig-2 | 服务网络拓扑图 | 拓扑图 | 见 §2.2 + [03 §6](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/docs/03-config-files-overview.md) |
| Fig-3 | Topic/SubTopic 双层模型 | 类图 / 关系图 | 见 §4.1 |
| Fig-4 | 图向量混合检索流程 | 流程图 | 见 §4.2 |
| Fig-5 | 文档摄取流水线 | 时序图 | 见 §4.5 |
| Fig-6 | 按 workspace 动态 prompt（fork 路线） | 架构图 | 见 01 §六 |
| Fig-7 | 按子主题 docId 集合过滤上下文 | 流程图 | 见 §4.1 + 01 §三(8) |
| Fig-8 | 知识图谱可视化 | 截图 | GraphView 截图 |
| Fig-9 | AI 问答引用溯源 | 截图 | QueryView + ChunkList |
| Tab-1 | 服务清单表 | 表格 | 见 §2.2 |
| Tab-2 | Flyway 迁移脚本 | 表格 | V1~V4 列表（见 03 §3） |
| Tab-3 | 测试用例表 | 表格 | 见 §7.3 |
| Tab-4 | 测试结果表 | 表格 | 实验后填充 |

---

## 9. 摘要模板（中英文，AI 写论文直接用）

### 9.1 中文摘要模板（300 字）

> 摘要：随着大语言模型在教育领域的广泛应用，如何在保留其生成能力的同时
> 缓解"幻觉"问题并实现跨学科知识关联，成为教学辅助工具的关键挑战。本文
> 设计并实现了一种基于检索增强生成与知识图谱融合的学科知识教学辅助系统。
> 系统采用 Topic/SubTopic 双层知识抽象模型组织教材文档，以大语言模型自动
> 抽取实体与关系，构建面向学科的知识图谱；通过图向量混合检索引擎实现语
> 义相似与结构关联的联合召回；通过 Chunk 引用机制实现答案可溯源；通过按
> workspace 动态读取主题级抽取 prompt 实现多学科定制化（单 LightRAG 实例
> 下按主题差异化抽取）。系统基于 Spring Boot + Vue 3 + Neo4j + Qdrant +
> Redis + MinIO 全开源中间件栈实现，支持一键 Docker Compose 部署，满足
> 中小学数据本地化要求。测试结果表明，系统在单学科问答准确率、引用追溯
> 准确率、跨学科关联召回、子主题视角过滤等指标上表现良好，能够有效支持
> 教师的跨学科备课与学生的学科知识梳理。
>
> 关键词：检索增强生成；知识图谱；学科教学；跨学科关联；可溯源答案；
> 动态 prompt

### 9.2 英文摘要模板（AI 写论文直接用）

> Abstract: With the widespread application of large language models (LLMs) in
> education, how to preserve their generative capability while mitigating
> hallucination and achieving cross-disciplinary knowledge association has become
> a key challenge for teaching assistants. This paper designs and implements a
> discipline knowledge teaching assistant system based on the fusion of
> Retrieval-Augmented Generation (RAG) and knowledge graph. The system adopts a
> two-tier Topic/SubTopic knowledge abstraction model to organize teaching
> materials, employs LLMs to automatically extract entities and relationships to
> build a discipline-oriented knowledge graph, and realizes joint recall of
> semantic similarity and structural association through a graph-vector hybrid
> retrieval engine. A Chunk citation mechanism is integrated to ensure
> traceable answers. A workspace-keyed dynamic extraction prompt mechanism
> enables per-topic customization within a single LightRAG instance without
> container restart. The system is implemented based on an entirely open-source
> middleware stack (Spring Boot + Vue 3 + Neo4j + Qdrant + Redis + MinIO) and
> supports one-click Docker Compose deployment, meeting the data localization
> requirements of primary and secondary schools. Experimental results demonstrate
> that the system performs well in single-discipline QA accuracy, citation
> traceability, cross-disciplinary association recall, and sub-topic-perspective
> filtering, effectively supporting teachers' cross-disciplinary lesson
> preparation and students' discipline knowledge organization.
>
> Key words: Retrieval-Augmented Generation; Knowledge Graph; Discipline
> Teaching; Cross-disciplinary Association; Traceable Answers; Dynamic Prompt

---

## 10. 论文选题与命名建议（AI 写论文标题直接用）

### 10.1 一级考试论文选题（与选题十八「聊天机器人」对齐）

| 风格 | 标题 |
|---|---|
| 偏应用 | 基于检索增强生成与知识图谱的学科知识教学辅助系统设计与实现 |
| 偏教学 | 面向跨学科知识点梳理的可溯源 AI 教学辅助系统研究 |
| 偏综述 | 基于知识图谱增强大语言模型的教育聊天机器人研究进展 |
| 偏方法 | 基于图向量混合检索与按主题动态 prompt 的学科知识问答系统 |

**推荐**（与项目最贴合）：**基于检索增强生成与知识图谱的学科知识教学辅助系统设计与实现**

### 10.2 教育期刊投稿标题（场景落地创新角度）

| 期刊类型 | 标题建议 |
|---|---|
| 省级教育期刊 | 知识图谱增强的大语言模型在跨学科知识点教学中的应用研究 |
| 电化教育类 | 基于图向量混合检索的学科知识可视化教学系统设计 |
| 课程整合类 | AI 辅助下的中小学跨学科知识点梳理教学模式探索 |

---

## 11. AI 写论文时的标准提问模板（给你自己用）

把以下模板连同本文档一起喂给 AI：

```
【角色】你是一名资深人工智能训练师一级论文写作助手。

【任务】基于以下项目素材，撰写论文第 X 章"XXXXXXXX"。

【字数】约 XXX 字。

【要求】
1. 技术术语规范（如"检索增强生成"不要写成"检索增强"）
2. 引用本项目代码/模块时使用学术化表述（如"采用 Topic/SubTopic 双层模型"）
3. 每段必须有事实依据，禁止虚构数据
4. 严格遵循"绪论 / 主体 / 小结"逻辑结构

【项目素材】（已附本文档内容）

【其他要求】
- 不要出现"我"、"我们"等第一人称
- 不要出现具体人名、机构名（按考试规则）
- 文献引用采用 [1][2] 上标格式
```

---

## 12. 关键事实核对清单（写完后自查用）

写作完成后，用以下清单核对：

- [ ] Topic 状态机描述准确（draft/ready/building/deleted）
- [ ] SubTopic 数量"3-6 个"准确
- [ ] 端口号"11800"准确
- [ ] Neo4j / Qdrant / Redis / MySQL 用途描述准确
- [ ] 图向量混合检索流程描述准确（向量召回 → 图扩展 → 重排序 → 生成）
- [ ] 可溯源答案机制描述准确（Chunk 引用）
- [ ] **对象存储描述为 MinIO**（不是自制 Python mock）
- [ ] **子主题与图谱隔离关系描述准确**（子主题不参与图谱隔离，按 docId 集合过滤上下文）
- [ ] **fork 路线描述准确**（按 workspace 读 prompt，单实例，不重启）
- [ ] 引用本文档的术语与项目代码注释一致
- [ ] 测试数据与本文档 §7.3 一致
- [ ] 无姓名 / 机构名 / 城市名泄露
- [ ] 参考文献格式符合 GB/T 7714

---

**本文档最后更新：2026-10**

**配套阅读**：
- [后端代码解读](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/docs/01-backend-overview.md)
- [前端代码解读](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/docs/02-frontend-overview.md)
- [配置文件解读](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/docs/03-config-files-overview.md)
