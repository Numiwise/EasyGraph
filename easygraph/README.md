# EasyGraph 部署与源码主体

> Vue 3 + Spring Boot 3 + 单 LightRAG 实例 + FastAPI(llm-service) + MySQL / PostgreSQL / Qdrant / Neo4j / Redis / RabbitMQ / MinIO / Elasticsearch

完整架构、设计取舍、目录地图、排障手册见 **[../docs/PROJECT_GUIDE.md](../docs/PROJECT_GUIDE.md)**。

---

## 1. 定位

- **业务壳（Java + Vue）**：主题 / 子主题 / 文档 / 会话 / 图谱切片视图 / 提示词归档 / 管线队列
- **AI 服务（llm-service）**：所有提示词、生成、重排、BM25 关键词召回、模型代理
- **检索引擎（LightRAG fork）**：单实例 + 单 workspace `all_topics`，抽取与召回
- **存储严格隔离**：MySQL（壳业务）/ PostgreSQL（LightRAG KV）/ Qdrant（向量）/ Neo4j（图）/ Redis（缓存+锁）/ RabbitMQ（队列）/ MinIO（原文件）/ ES（全文检索）

设计目标：LightRAG 只当"抽取 + 召回"工具，编排、持久化、主题隔离都在 Java 壳。

---

## 2. 启动

```powershell
# 0) 准备环境变量
copy ..\.env.example ..\.env
notepad ..\.env        # 填模型 Key 与数据库密码

# 1) 构建 4 个本地镜像并启动全部服务
cd easygraph
.\local-start.ps1

# 2) 访问唯一对外入口
# http://localhost:12800
```

只改后端时（用本地已打的 jar，不联网）：

```powershell
cd backend
.\gradle-8.10.2\bin\gradle.bat bootJar --no-daemon -x test
docker build -f Dockerfile.fast -t easygraph-backend:latest .
cd ..
docker compose -p easygraph -f docker-compose.yml up -d backend
```

停止（保留数据卷）：`docker compose -p easygraph -f docker-compose.yml down`。

---

## 3. 命名约定（不带版本号）

| 东西 | 命名 |
|---|---|
| compose project | `easygraph` |
| 容器 | `easygraph-*` |
| 数据卷 | `easygraph_*` |
| 网络 | `easygraph-net` |
| 镜像 | `easygraph-*:latest` |
| Java 包名 | `com.lightrag.easygraph` |
| 数据库 | MySQL `easygraph`（业务）/ PostgreSQL `lightrag`（LightRAG） |

---

## 4. 关键 API

| 方法 | 路径 | 说明 |
|---|---|---|
| GET/POST | `/api/topics` | 列主题 / 建主题 |
| GET | `/api/topics/{id}/stats` | 主题统计（Redis 缓存） |
| GET | `/api/topics/{id}/graph` | 主题图（Neo4j 按 label 切片） |
| POST | `/api/docs/upload` | 上传文档（入队抽取） |
| POST | `/api/docs/{id}/reextract` | 重抽取 |
| GET | `/api/docs/by-file` | 按文件名反查文档 |
| GET | `/api/chunks/corpus` | 块级语料（BM25 数据源） |
| POST | `/api/chat/stream` | 流式问答（SSE） |
| GET | `/api/pipeline/{runId}` | 管线进度 |
| GET | `/api/admin/log` | 统一日志视图 |

问答模式：`mix` / `mix_bm25` / `naive_bm25` / `bm25` / `hybrid` / `local` / `global` / `naive` / `exact` / `llm`。

---

## 5. 项目结构

```
easygraph/
├── docker-compose.yml         # 12 个服务，唯一部署入口
├── local-start.ps1            # 构建 4 个镜像 → 启动 → 自检
├── backend/                   # Spring Boot 3.3.5 + Java 23 + MyBatis-Plus + Flyway(V1~V13)
├── frontend/                  # Vue 3 + Element Plus + Vite + nginx
├── llm-service/               # FastAPI + langgraph，所有 AI 能力与 BM25
├── lightrag/lightrag/         # LightRAG fork（prompt 热加载改造）
├── minio/                     # MinIO 源码（离线构建，AGPL-3.0）
├── scripts/                   # 演示数据构建脚本
└── data/demo/                 # 演示语料（大学物理）
```

端口：前端 12800 / llm-service 18000 / LightRAG 19621 / MySQL 33308 / PostgreSQL 5433 /
Qdrant 16335 / Neo4j 17476+17689 / Redis 6391 / RabbitMQ 5673+15673 / MinIO 19000+19001 /
Elasticsearch 19200。backend 仅内网 11450，不发布。
