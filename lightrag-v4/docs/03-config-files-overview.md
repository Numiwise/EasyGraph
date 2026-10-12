# 配置文件解读 —— V4 单 LightRAG 实例配置全图

> **让你在仓库根目录或 `lightrag-v4/` 下看到任何"非 .java / .vue / .js"的文件**
> 都能立刻知道"它控制什么、什么时候用、改它有什么后果"。

---

## 1. 仓库根目录

### `README.md`（项目入口）

- **是什么**：V4 项目总览
- **讲什么**：
  - V4 vs V2/V3 区别（单 LightRAG / MySQL / MinIO / Redis）
  - 端口分配表（**唯一对外 11800**）
  - 启动步骤（docker compose / frontend build / MinIO build）
  - API 速查

### `PC-V4-START.bat` / `PC-V4-STOP.bat`（如果有）

- 一键启停脚本

---

## 2. `lightrag-v4/` 根目录

### `docker-compose.v4.yml`（★ V4 改过）

- **是什么**：6 个服务的 docker compose 文件（中间件 + 后端 + 前端；**自编译 MinIO 替代之前的 v4-s3mock**）
- **服务清单**：
  | 服务 | 镜像 | 对外端口 | 用途 |
  | --- | --- | --- | --- |
  | `v4-mysql` | mysql:8.0 | 33307 | 关系型 DB |
  | `v4-redis` | redis:7-alpine | 6390 | 缓存 + 占用锁 |
  | `v4-s3` | **v4-minio:latest（自编译）** | 9000 / 9001 | **S3 兼容对象存储（MinIO）** |
  | `v4-neo4j` | neo4j:5.26 | 7689/7476 | 图数据库 |
  | `v4-qdrant` | qdrant/qdrant | 6335/6336 | 向量库 |
  | `v4-backend` | v4-lightrag-backend:dev | **不暴露**（容器内 11450） | Spring Boot |
  | `v4-frontend` | v4-lightrag-frontend:dev | **11800**（唯一对外） | nginx + dist |

- **网络**：所有服务在 `lightrag-v4-net` 桥接网络，互相用服务名访问
- **健康检查**：每个服务都有 `healthcheck:`，v4-backend 的 `depends_on` 都用 `condition: service_healthy`

### `frontend/`（★ V4 改了）

- `Dockerfile`：node:20-alpine 构建 → nginx:alpine serve dist
- `nginx.conf`：静态文件 + `/api/*` 反代到 v4-backend + SPA fallback
- 详见 `docs/02-frontend-overview.md`

### `backend/`（★ V4 改了）

- `Dockerfile`：eclipse-temurin:23-jdk 多阶段 build → JRE runtime
- `gradle-8.10.2/`：vendored Gradle（容器内离线 build 用）
- `src/main/resources/application*.yml`：详见下方

### `v4-minio/`（★ V4 新增 — MinIO 自编译镜像）

- **为什么需要它**：DockerHub / 阿里云 / DaoCloud 都拉不到 `minio/minio:latest`
  （阿里云公共 registry 没有该镜像；DaoCloud 白名单不含；网易/百度镜像被墙）
- **解决方案**：本地 Windows 用 Go 1.23.4 交叉编译 linux/amd64 静态二进制
  → 封装进 alpine:3.20 → `v4-minio:latest`
- **目录结构**：
  ```
  v4-minio/
  ├── Dockerfile                       # alpine:3.20 + minio 二进制 + minio 用户
  ├── build.sh                         # 用 Go 编译 windows 版（调试用）
  ├── build-linux.ps1                  # PowerShell 脚本：GOOS=linux GOARCH=amd64 交叉编译
  └── minio-master/                    # MinIO GitHub 源码（克隆）
      ├── minio-linux                  # ★ 编译产物：linux/amd64 静态二进制（151MB）
      ├── cmd/                         # Go 源代码（很多 *.go 文件）
      ├── go.mod / go.sum
      ├── Dockerfile / Dockerfile.scratch
      └── ...
  ```
- **编译步骤**：
  ```powershell
  # 1) 安装 Go 1.23.4 (https://go.dev/dl/go1.23.4.windows-amd64.zip → 解压到 C:\Go)
  # 2) 编译 Linux 版静态二进制
  powershell -File v4-minio/build-linux.ps1
  # 3) 构建 docker 镜像
  docker build -t v4-minio:latest -f v4-minio/Dockerfile v4-minio
  # 4) docker-compose 起服务（自动跑）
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

---

## 3. `backend/src/main/resources/` 配置

### `application.yml`（默认 / dev profile）

- **生效条件**：SPRING_PROFILES_ACTIVE 不是 `prod`
- **作用**：本地开发（h2 内存 + 文件系统 + 无 redis）
- 用途：用 `gradle bootRun` 直跑开发

### `application-prod.yml`（★ V4 改过 — 关键）

- **生效条件**：SPRING_PROFILES_ACTIVE=prod（docker compose 自动设置）
- **重点配置**：
  - `spring.datasource`：MySQL 8.0（`jdbc:mysql://v4-mysql:3306/lightrag_v4`）
  - `spring.flyway.enabled=true`：跑 V1/V2 自动建表
  - `lightrag.mysql`：MySQL 连接信息（host/port/db/user/pass/pass）
  - `lightrag.redis`：v4-redis:6379
  - `lightrag.s3`：**endpoint=http://v4-s3:9000，bucket=lightrag-v4**
  - `lightrag.python-base-url`：http://v4-backend 内部用（V4-Native 模式 = noop）
  - `lightrag.image`：ghcr.1ms.run/hkuds/lightrag:latest（备用）
  - `lightrag.docker-host`：npipe:////./pipe/docker_engine

### `schema.sql`

- **生效条件**：dev profile 自动跑（`spring.sql.init.mode=always`）
- **作用**：H2 兼容 DDL（dev 启动建表）
- **注意**：prod profile **不**用 schema.sql，由 Flyway 的 V1/V2 接管

### `db/migration/`（★ V4 改过）

- `V1__init.sql`：建 topic/sub_topic/ingest_track 三张表（MySQL dialect）
  - JSONB → JSON
  - 加 `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4`
- `V2__topic_file.sql`：建 topic_file 表（新增的文件映射）

---

## 4. 数据卷（docker volumes）

| 卷名 | 容器路径 | 用途 |
| --- | --- | --- |
| `lightrag-v4_v4_mysql_data` | `/var/lib/mysql` | MySQL 持久化 |
| `lightrag-v4_v4_neo4j_data` | `/data` | Neo4j 图数据 |
| `lightrag-v4_v4_qdrant_data` | `/qdrant/storage` | 向量 |
| `lightrag-v4_v4_redis_data` | `/data` | Redis AOF 持久化 |
| `lightrag-v4_v4_s3_data` | `/data` | **MinIO 对象数据**（按 bucket 分目录） |
| `lightrag-v4_v4_prompts` | `/var/lightrag-v4/prompts` | ★ V4 新增：动态 prompt 文件 |

---

## 5. 环境变量（compose 注入）

每个 `v4-*` 服务都有自己的环境变量块（`environment:`），关键的有：

### 后端（v4-backend）

| 变量 | 值 | 说明 |
| --- | --- | --- |
| `SPRING_PROFILES_ACTIVE` | `prod` | 切到 prod 配置 |
| `NEO4J_HOST` | `v4-neo4j` | 容器内服务名 |
| `NEO4J_PORT` | `7687` | Bolt 端口（容器内） |
| `REDIS_HOST` / `REDIS_PORT` | `v4-redis` / `6379` | Redis |
| `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_DB` / `MYSQL_USER` / `MYSQL_PASSWORD` | 容器内 + 凭据 | MySQL |
| `S3_ENDPOINT` | `http://v4-s3:9000` | **MinIO endpoint** |
| `S3_ACCESS_KEY` / `S3_SECRET_KEY` / `S3_BUCKET` | `lightrag` / `LightRAG2026v4s3` / `lightrag-v4` | MinIO 凭据 + 桶名 |

### 中间件（中间件自己的）

- `v4-mysql`：`MYSQL_DATABASE=lightrag_v4` / `MYSQL_ROOT_PASSWORD=...`
- `v4-redis`：`--appendonly yes`（持久化 AOF）
- `v4-neo4j`：`NEO4J_AUTH=neo4j/LightRAG2026neo4j`
- `v4-s3`（MinIO）：`MINIO_ROOT_USER=lightrag` / `MINIO_ROOT_PASSWORD=LightRAG2026v4s3`

---

## 6. 网络拓扑

```
┌────────────────────────────────────────────────────┐
│              lightrag-v4-net (bridge)              │
│                                                    │
│   v4-frontend (nginx:80 → 11800)                  │
│       │ /api/* 反代                                  │
│       ↓                                            │
│   v4-backend (11450) — 仅容器内可访问              │
│       │                                            │
│       ├──→ v4-mysql (3306)  ← MySQL 持久化        │
│       ├──→ v4-redis (6379)  ← AOF 持久化          │
│       ├──→ v4-neo4j (7687) ← Bolt 协议           │
│       ├──→ v4-qdrant (6333) ← HTTP 协议          │
│       └──→ v4-s3 (9000)    ← MinIO S3 协议      │
│                                                    │
└────────────────────────────────────────────────────┘
                       ↑
            唯一对外：v4-frontend (11800)
            辅助对外：v4-s3 console (9001)
```

**注意**：
- 11800 = 浏览器唯一入口（前端 + /api 反代）
- 9001 = MinIO Web Console（运维/调试用，**可关掉**）
- 11450 / 9000 等都不直接对外（容器内网访问）

---

## 7. 修改配置后怎么生效

| 改了啥 | 怎么生效 |
| --- | --- |
| 后端 `.java` / `application*.yml` | `docker build -t v4-lightrag-backend:dev backend && docker restart v4-backend` |
| Flyway `V*.sql` | 同上（Flyway 自动检测新版本） |
| 前端 `.vue` / `router.js` | `cd frontend && docker build -t v4-lightrag-frontend:dev . && docker restart v4-frontend` |
| `docker-compose.v4.yml`（端口/服务） | `docker compose -f docker-compose.v4.yml up -d` |
| nginx.conf | 重 build frontend 镜像 |
| MinIO 二进制（minio-master 源码） | 重跑 `build-linux.ps1` + `docker build` + 替换 v4-s3 容器 |
| MinIO Dockerfile / docker-compose | `docker compose up -d --force-recreate --no-deps v4-s3` |

---

## 8. 外部访问速查

| 服务 | URL | 凭据 |
| --- | --- | --- |
| 前端 SPA | http://localhost:11800/ | 无 |
| MinIO Console | http://localhost:9001/ | lightrag / LightRAG2026v4s3 |
| Neo4j Browser | http://localhost:7476/ | neo4j / LightRAG2026neo4j |
| Kibana | http://localhost:5601/ | （可选） |
| Qdrant Dashboard | http://localhost:6335/dashboard | 无 |

> **生产环境**：用 nginx 域名代理 11800 即可，其它端口都不应暴露公网。