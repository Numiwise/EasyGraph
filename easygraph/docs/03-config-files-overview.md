# 配置文件解读 —— EasyGraph 配置全图

> **让你在仓库根目录或 `easygraph/` 下看到任何"非 .java / .vue / .js"的文件**
> 都能立刻知道"它控制什么、什么时候用、改它有什么后果"。

---

## 1. 仓库根目录

### `README.md`（项目入口）

- **是什么**：EasyGraph 项目总览
- **讲什么**：
  - V4 vs V2/V3 区别（V4-Native 模式 / MySQL / MinIO / Redis / 单 LightRAG 桥接）
  - 端口分配表（**唯一对外 11800**）
  - 启动步骤（docker compose / frontend build / MinIO build）
  - API 速查

### `PC-V4-START.bat` / `PC-V4-STOP.bat`

- 一键启停脚本——`docker compose -f docker-compose.yml up -d` / `down`
- 这是**唯一推荐的启动入口**（prod compose 模式，不用 vite dev server）

### `docker-compose.prod.yml`

- 生产用 compose（与 `docker-compose.yml` 类似但面向云端部署）

---

## 2. `easygraph/` 根目录

### `docker-compose.yml`（★ EasyGraph 当前部署文件）

- **是什么**：7 个服务的 docker compose 文件（中间件 + 后端 + 前端；**自编译 MinIO 替代之前的 easygraph-s3mock**）
- **服务清单**：

| 服务 | 镜像 | 对外端口 | 用途 |
| --- | --- | --- | --- |
| `easygraph-mysql` | mysql:8.0 | 33307 | 关系型 DB（topic / sub_topic / topic_file / conversation / message / ingest_track） |
| `easygraph-redis` | redis:7-alpine | 6390 | 缓存 + 占用锁 |
| `easygraph-s3` | **easygraph-minio:latest（自编译）** | 9000 / 9001 | **S3 兼容对象存储（MinIO）** |
| `easygraph-neo4j` | neo4j:5.26 | 7689/7476 | 图数据库（实体/关系存这里） |
| `easygraph-qdrant` | qdrant/qdrant | 6335/6336 | 向量库 |
| `easygraph-backend` | easygraph-lightrag-backend:dev | **不暴露**（容器内 11450） | Spring Boot |
| `easygraph-frontend` | easygraph-lightrag-frontend:dev | **11800**（唯一对外） | nginx + dist |

- **网络**：所有服务在 `lightrag-v4-net` 桥接网络，互相用服务名访问
- **健康检查**：每个服务都有 `healthcheck:`，easygraph-backend 的 `depends_on` 都用 `condition: service_healthy`
- **LIGHTRAG_SINGLE_\* 环境变量**（[docker-compose.yml#L164-L166](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/docker-compose.yml#L164-L166)）—— 单 LightRAG 桥接配置：
  - `LIGHTRAG_SINGLE_BASE_URL=http://lightrag-server:9621`
  - `LIGHTRAG_SINGLE_WORKSPACE=g00_master_all`（默认 workspace 标签）
  - `LIGHTRAG_SINGLE_TIMEOUT=180`（HTTP 超时秒）

### `frontend/`（EasyGraph 静态构建）

- `Dockerfile`：node:20-alpine 构建 → nginx:alpine serve dist
- `nginx.conf`：静态文件 + `/api/*` 反代到 easygraph-backend + SPA fallback
- 详见 `02-frontend-overview.md`

### `backend/`（EasyGraph Spring Boot）

- `Dockerfile`：eclipse-temurin:23-jdk 多阶段 build → JRE runtime
- `gradle-8.10.2/`：vendored Gradle（容器内离线 build 用）
- `src/main/resources/application*.yml`：详见下方 §3

### `easygraph-minio/`（EasyGraph 自编译 MinIO 镜像）

- **为什么需要它**：DockerHub / 阿里云 / DaoCloud 都拉不到 `minio/minio:latest`
  （阿里云公共 registry 没有该镜像；DaoCloud 白名单不含；网易/百度镜像被墙）
- **解决方案**：本地 Windows 用 Go 1.23.4 交叉编译 linux/amd64 静态二进制
  → 封装进 alpine:3.20 → `easygraph-minio:latest`
- **目录结构**：
  ```
  easygraph-minio/
  ├── Dockerfile                       # alpine:3.20 + minio 二进制 + minio 用户
  ├── build.sh                         # shell 包装：调 build-linux.ps1
  ├── build-linux.ps1                  # PowerShell 脚本：GOOS=linux GOARCH=amd64 交叉编译
  └── minio-master/                    # MinIO GitHub 源码（克隆，git 仓库）
      ├── minio-linux                  # 编译产物：linux/amd64 静态二进制（~150MB）
      ├── cmd/                         # Go 源代码（很多 *.go 文件）
      ├── go.mod / go.sum
      ├── Dockerfile / Dockerfile.scratch
      └── ...
  ```
- **编译步骤**：
  ```powershell
  # 1) 安装 Go 1.23.4 (https://go.dev/dl/go1.23.4.windows-amd64.zip → 解压到 C:\Go)
  # 2) 编译 Linux 版静态二进制
  cd e:\Trae_coding\lightRAG_agent\lightrag-deploy\easygraph\easygraph-minio
  powershell -File build-linux.ps1
  # 3) 构建 docker 镜像
  docker build -t easygraph-minio:latest -f Dockerfile .
  # 4) docker compose 起服务（自动跑）
  ```
- **GOPROXY** 配国内镜像（编译时拉 Go module 更快）：
  ```powershell
  C:\Go\bin\go.exe env -w GOPROXY=https://goproxy.cn,https://proxy.golang.org,direct
  C:\Go\bin\go.exe env -w GOSUMDB=sum.golang.google.cn
  ```
- **环境变量**：
  | 变量 | 值 | 说明 |
  | --- | --- | --- |
  | `MINIO_ROOT_USER` | `lightrag` | MinIO root 账户 |
  | `MINIO_ROOT_PASSWORD` | `LightRAG2026v4s3` | MinIO root 密码 |

### `lightrag/`（★ EasyGraph fork 主线准备）

- **用途**：fork 后的 LightRAG 源码，供"按 workspace 动态读取抽取 prompt"补丁使用
- **结构**：
  ```
  lightrag/
  ├── lightrag/                  # git clone 自 HKUDS/LightRAG v1.5.7（带 .git/）
  │     ├── lightrag/            # 核心 Python 源码（补丁目标）
  │     ├── Dockerfile
  │     └── ...
  └── （未来）feature/dynamic-extraction-prompt 分支做 ~80 行补丁
  ```
- **作用**：见 `01-backend-overview.md` §六
- **不参与当前 prod compose**——等补丁落地 + 镜像重建后才会进 docker-compose

---

## 3. `backend/src/main/resources/` 配置

### `application.yml`（默认 / dev profile）

- **生效条件**：`SPRING_PROFILES_ACTIVE` 不是 `prod`
- **作用**：本地开发（h2 内存 + 文件系统 + 无 redis）
- 用途：用 `gradle bootRun` 直跑开发
- **关键配置**：
  - `spring.datasource`：H2 in-memory（`jdbc:h2:mem:lightrag_v4;MODE=MySQL`）
  - `spring.flyway.enabled=false`：dev 不用 Flyway，跑 schema.sql 自动建表
  - `langchain4j.open-ai.*`：默认 base-url/api-key/model（OpenAI 兼容）
  - `lightrag.single-base-url`：单 LightRAG 桥接地址（默认 `http://lightrag-server:9621`）
  - `lightrag.single-workspace`：默认 workspace 标签（默认 `g00_master_all`）

### `application-prod.yml`（EasyGraph prod profile — 关键）

- **生效条件**：`SPRING_PROFILES_ACTIVE=prod`（docker compose 自动设置）
- **重点配置**：
  - `spring.datasource`：MySQL 8.0（`jdbc:mysql://easygraph-mysql:3306/lightrag_v4`）
  - `spring.flyway.enabled=true`：跑 V1/V2/V3/V4 自动建表
  - `spring.sql.init.mode=never`：不让 schema.sql 干扰
  - `lightrag.neo4j.uri`：`bolt://easygraph-neo4j:7687`
  - `lightrag.qdrant.url`：`http://easygraph-qdrant:6333`
  - `lightrag.redis`：easygraph-redis:6379
  - `lightrag.s3.endpoint`：`http://easygraph-s3:9000`，`bucket=lightrag-v4`
  - `lightrag.prompt.dir`：`/var/lightrag-v4/prompts`（V4-Native 模式下不使用，fork 落地后会启用）
  - `management.endpoint.health.show-components=always`：prod 暴露详细健康组件

### `schema.sql`

- **生效条件**：dev profile 自动跑（`spring.sql.init.mode=always`）
- **作用**：H2 兼容 DDL（dev 启动建表）
- **注意**：prod profile **不**用 schema.sql，由 Flyway 的 V1/V2/V3/V4 接管

### `db/migration/`（V4 Flyway 脚本）

- **V1__init.sql**：建 topic / sub_topic / ingest_track 三张表（MySQL dialect）
  - JSONB → JSON
  - 加 `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4`
- **V2__topic_file.sql**：建 topic_file 表（含 status / storagePath / contentHash）
- **V3__topic_file_subtopic_and_share.sql**（V4 新增）：topic_file 加 `sub_topic_id`（文档归属标签）+ `share_key`（跨主题复用）
- **V4__conversation.sql**（V4 新增）：建 conversation + message 两张表（问答会话与历史）

---

## 4. 数据卷（docker volumes）

| 卷名 | 容器路径 | 用途 |
| --- | --- | --- |
| `lightrag-v4_v4_mysql_data` | `/var/lib/mysql` | MySQL 持久化 |
| `lightrag-v4_v4_neo4j_data` | `/data` | Neo4j 图数据 |
| `lightrag-v4_v4_qdrant_data` | `/qdrant/storage` | 向量 |
| `lightrag-v4_v4_redis_data` | `/data` | Redis AOF 持久化 |
| `lightrag-v4_v4_s3_data` | `/data` | **MinIO 对象数据**（按 bucket 分目录） |
| `lightrag-v4_v4_prompts` | `/var/lightrag-v4/prompts` | V4-Native 模式预留；fork 落地后启用（动态 prompt 文件） |

---

## 5. 环境变量（compose 注入）

每个 `easygraph-*` 服务都有自己的环境变量块（`environment:`），关键的有：

### 后端（easygraph-backend）

| 变量 | 值 | 说明 |
| --- | --- | --- |
| `SPRING_PROFILES_ACTIVE` | `prod` | 切到 prod 配置 |
| `NEO4J_HOST` / `NEO4J_PORT` | `easygraph-neo4j` / `7687` | Neo4j Bolt |
| `REDIS_HOST` / `REDIS_PORT` | `easygraph-redis` / `6379` | Redis |
| `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_DB` / `MYSQL_USER` / `MYSQL_PASSWORD` | 容器内 + 凭据 | MySQL |
| `QDRANT_HOST` / `QDRANT_PORT` | `easygraph-qdrant` / `6333` | Qdrant |
| `S3_ENDPOINT` | `http://easygraph-s3:9000` | MinIO endpoint |
| `S3_ACCESS_KEY` / `S3_SECRET_KEY` / `S3_BUCKET` | `lightrag` / `LightRAG2026v4s3` / `lightrag-v4` | MinIO 凭据 + 桶名 |
| `LIGHTRAG_SINGLE_BASE_URL` | `http://lightrag-server:9621` | 单 LightRAG 桥接地址（V4-Native 下不使用） |
| `LIGHTRAG_SINGLE_WORKSPACE` | `g00_master_all` | 默认 workspace 标签 |
| `LIGHTRAG_SINGLE_TIMEOUT` | `180` | HTTP 超时秒 |

### 中间件（中间件自己的）

- `easygraph-mysql`：`MYSQL_DATABASE=lightrag_v4` / `MYSQL_ROOT_PASSWORD=...`
- `easygraph-redis`：`--appendonly yes`（持久化 AOF）
- `easygraph-neo4j`：`NEO4J_AUTH=neo4j/LightRAG2026neo4j`
- `easygraph-s3`（MinIO）：`MINIO_ROOT_USER=lightrag` / `MINIO_ROOT_PASSWORD=LightRAG2026v4s3`

---

## 6. 网络拓扑

```
┌────────────────────────────────────────────────────┐
│              lightrag-v4-net (bridge)              │
│                                                    │
│   easygraph-frontend (nginx:80 → 11800)                  │
│       │ /api/* 反代                                  │
│       ↓                                            │
│   easygraph-backend (11450) — 仅容器内可访问              │
│       │                                            │
│       ├──→ easygraph-mysql (3306)  ← MySQL 持久化        │
│       ├──→ easygraph-redis (6379)  ← AOF 持久化          │
│       ├──→ easygraph-neo4j (7687) ← Bolt 协议           │
│       ├──→ easygraph-qdrant (6333) ← HTTP 协议          │
│       └──→ easygraph-s3 (9000)    ← MinIO S3 协议      │
│                                                    │
└────────────────────────────────────────────────────┘
                       ↑
            唯一对外：easygraph-frontend (11800)
            辅助对外：easygraph-s3 console (9001)
```

**注意**：
- 11800 = 浏览器唯一入口（前端 + /api 反代）
- 9001 = MinIO Web Console（运维/调试用，**可关掉**）
- 11450 / 9000 等都不直接对外（容器内网访问）

**单 LightRAG 桥接**（可选，未画入图）：
- 未来部署 `lightrag-server:9621` 容器时，它**也连同一组 MySQL/Redis/Neo4j/Qdrant/MinIO**
- easygraph-backend 通过 `LIGHTRAG_SINGLE_BASE_URL` 调它，传 `X-Workspace=topicId` 头
- workspace 隔离靠 PG/Qdrant/Neo4j 的 workspace 前缀字段（不是锁）

---

## 7. 修改配置后怎么生效

| 改了啥 | 怎么生效 |
| --- | --- |
| 后端 `.java` / `application*.yml` | `docker build -t easygraph-lightrag-backend:dev backend && docker restart easygraph-backend` |
| Flyway `V*.sql` | 同上（Flyway 自动检测新版本） |
| 前端 `.vue` / `router.js` | `cd frontend && docker build -t easygraph-lightrag-frontend:dev . && docker restart easygraph-frontend` |
| `docker-compose.yml`（端口/服务） | `docker compose -f docker-compose.yml up -d` |
| nginx.conf | 重 build frontend 镜像 |
| MinIO 二进制（minio-master 源码） | 重跑 `build-linux.ps1` + `docker build` + 替换 easygraph-s3 容器 |
| MinIO Dockerfile / docker-compose | `docker compose up -d --force-recreate --no-deps easygraph-s3` |
| 主题级 prompt 文件（未来 fork 落地） | **直接改** `/var/lightrag-v4/prompts/topic_{id}.txt`，下一个 chunk 自动生效，**无需任何重启** |
| 提示词目录 V4-Native 下 | 当前 noop；fork 落地后生效 |

---

## 8. 外部访问速查

| 服务 | URL | 凭据 |
| --- | --- | --- |
| 前端 SPA | http://localhost:11800/ | 无 |
| MinIO Console | http://localhost:9001/ | lightrag / LightRAG2026v4s3 |
| Neo4j Browser | http://localhost:7476/ | neo4j / LightRAG2026neo4j |
| Qdrant Dashboard | http://localhost:6335/dashboard | 无 |

> **生产环境**：用 nginx 域名代理 11800 即可，其它端口都不应暴露公网。

---

## 9. 与 V2/V3 配置对比

| 维度 | V2/V3 | V4 |
| --- | --- | --- |
| 关系型 DB | Postgres | MySQL 8.0 |
| 文件存储 | 本机磁盘挂载 | MinIO（S3 兼容） |
| 图缓存 | 每次打 Neo4j | Redis 缓存 + invalidate |
| 占用锁 | 无 | Redis SETNX EX 60s |
| 启动模式 | per-sub_topic 容器 | 单 LightRAG 桥接（或 V4-Native 模式 noop） |
| 提示词配置 | 启动时加载 | V4-Native：未启用；fork 路线：按 workspace 抽时读（见 01 §六） |
| Flyway 迁移 | 无 | V1/V2/V3/V4 四版（V3 主题文件 sub_topic/share_key，V4 会话） |
| LLM 配置 | 散在多处 | `langchain4j.open-ai.*` 集中（application.yml 顶层） |
