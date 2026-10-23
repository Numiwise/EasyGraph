# EasyGraph —— 全栈本地开发平台

> Vue3 + Spring Boot 3 + 单 LightRAG 实例 + MySQL + Redis + MinIO（S3 兼容）

---

## 1. 项目定位

EasyGraph 是一套"图谱增强检索生成（GraphRAG）教具系统"：

- **壳层（Java + Vue）**：主题管理 / 子主题 / 文档 / 会话 / 图谱剪裁视图 / 提示词归档
- **检索引擎（LightRAG fork）**：单实例 + 单 workspace `all_topics` + Neo4j 标签切片
- **存储（严格隔离）**：MySQL（壳业务） / PostgreSQL（LightRAG KV + DocStatus） / Qdrant（向量） / Neo4j（图） / Redis（缓存 + 队列 + 占用锁） / MinIO（原始文件） / Elasticsearch（文档关键词检索）

设计目标：**让 LightRAG 当成一个唯一实例的抽取 + 图查询工具**；壳在外面做编排 / 缓存 / 持久化 / 权限 / 主题隔离。

---

## 2. 启动

```bash
# 1) 起所有中间件
docker compose -f docker-compose.yml up -d

# 2) 构建并起后端（vendored gradle，无需联网下载）
cd backend
.\gradle-8.10.2\bin\gradle.bat bootJar --no-daemon
docker build -t easygraph-backend:latest .
docker compose -f ../docker-compose.yml up -d backend

# 3) 构建并起前端
cd ../frontend
npm install
npm run build

# 4) 浏览器访问唯一对外入口
# http://localhost:12800
```

详细字段、端口、命名见 `../docs/03-config.md`（本地文档，不入库）；验证步骤见 [VERIFY.md](VERIFY.md)。

---

## 3. 命名约定（不带版本号）

| 东西 | 命名 |
| --- | --- |
| compose project | `easygraph` |
| 容器名 | `easygraph-*` |
| 数据卷 | `easygraph_*` |
| 网络 | `easygraph-net` |
| 镜像 | `easygraph-*:latest`（后端 / 前端 / lightrag / llm-service / minio 统一） |
| Java 包名 | `com.lightrag.easygraph` |
| 数据库 | MySQL 库名 `easygraph`（业务） / PostgreSQL 库名 `lightrag`（LightRAG） |

> 早期文档里出现的 `easygraph-v5-*` / `lightrag_v4` / `easygraph-mysql`（旧）都是历史命名，本仓库已删除。请勿复用。

---

## 4. 关键 API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET  | `/api/topics`                          | 列全部未删主题 |
| POST | `/api/topics`                          | 创建主题（占用 LLM + prompt 归档） |
| GET  | `/api/topics/{id}/stats`               | 主题统计（Redis 缓存） |
| POST | `/api/docs/upload`                     | 上传文档（多模态 PDF / MD / DOCX） |
| POST | `/api/docs/{id}/reextract`             | 重抽取 |
| POST | `/api/chat`                             | 同步问答，支持 mode=`llm|local|global|hybrid|naive|mix|bypass|exact` |
| POST | `/api/chat/stream`                      | 流式问答（NDJSON） |
| GET  | `/api/chunks/{chunkId}/detail`          | 块原文（仅查询） |
| GET  | `/api/topics/{id}/graph/subgraph`       | 主题子图（Neo4j 按 `topic_<id>` label 切片） |
| POST | `/api/admin/log/ingest`                 | llm-service 等外部服务推日志到 service_log |

完整端点：`../docs/01-backend.md`（本地文档，不入库）。

---

## 5. 项目结构

```
easygraph/
├── docker-compose.yml         # 12 个服务（neo4j / qdrant / mysql / redis / minio / elasticsearch / rabbitmq / postgres / lightrag / llm-service / backend / frontend）
├── backend/                   # Spring Boot 3.3.5 + Java 23 + Flyway + langchain4j
├── frontend/                  # Vue3 + Element Plus + Vite
├── llm-service/               # FastAPI + langgraph（LLM 统一网关，备用）
├── lightrag/lightrag/         # upstream LightRAG fork（含 prompt.py 热加载改造，随仓库提交）
├── minio/                     # MinIO 源码 + build 脚本（源码随仓库提交，便于离线构建镜像；许可证 AGPL-3.0）
├── data/demo/                 # 演示用 Markdown 语料
└── README.md / VERIFY.md / DEPLOY.md
```

包名 `com.lightrag.easygraph`：与制品名、容器名保持一致，不带任何版本号后缀。

---

## 6. 文档索引

详细技术文档（后端 / 前端 / 配置 / 中间件 / 错误码 / 交接）放在**仓库外**的
`../docs/`（与 `.env` 同级的项目根目录），已在 `.gitignore` 中排除，随本地环境维护。

| 文档 | 干什么 |
| --- | --- |
| `../docs/01-backend.md` | 后端架构 + 13 个 Controller 端点 + Neo4j 标签切片机制 + 逐文件清单 |
| `../docs/02-frontend.md` | 前端路由、组件与逐文件清单 |
| `../docs/03-config.md` | compose / 环境变量 / Dockerfile / nginx 缓存策略 |
| `../docs/05-ask-modes.md` | 问答模式的原理 + 代码链路 |
| `../docs/06-cache-and-perf.md` | nginx 静态缓存 + Redis 加速 + RabbitMQ 队列 |
| `../docs/07-middleware-landscape.md` | 中间件全景：12 个中间件各存什么、谁写谁读、卷与端口、排障速查 |
| `../docs/08-ai-and-llm.md` | AI 能力全景：执行主体 + 能力入口 + 可调参数 |
| `../docs/09-error-codes-and-fallback.md` | 错误码体系 + 兜底话术 + 前端双层展示 |
| `../docs/10-llm-service.md` | LLM-Service 详解：提示词、端点、问答子管道、配置与排障 |
| `../docs/CODE_NOTES_INDEX.md` | 代码改动位置索引 |
| `../docs/USER_GUIDE.md` | 使用与上手手册 |
| `../docs/COMPLETE-HANDOFF.md` | 完整交接清单 |
| `VERIFY.md` | 部署后跑一遍的验证步骤 |
