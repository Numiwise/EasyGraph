# 第三方组件与开源许可说明（THIRD_PARTY_NOTICES）

> 本文件记录 EasyGraph 使用的第三方开源组件、版本、许可证与合规义务。
> **这不是法律意见**；对外商业化或对外提供托管服务前，请让法务按各组件许可证原文复核。

## 0. 本项目自身

| 项目 | 许可证 |
|---|---|
| EasyGraph（本仓库自有代码：`easygraph/backend`、`easygraph/frontend`、`easygraph/llm-service` 及部署脚本） | **MIT**，见根目录 [LICENSE](LICENSE) |

MIT 允许商用、修改、再分发，但要求保留版权声明与许可声明。

## 1. 随源码一起入库的第三方项目

| 组件 | 位置 | 许可证 | 许可证全文 |
|---|---|---|---|
| LightRAG（本项目做过 prompt 热加载改造） | `easygraph/lightrag/lightrag/` | **MIT** | 同目录 `LICENSE` |

> 该目录的许可证与版权声明**随源码保留**，请勿在打包/分发时删除。

## 1.1 不入库、由使用者自行获取的第三方项目

| 组件 | 获取方式 | 许可证 | 许可证全文 |
|---|---|---|---|
| MinIO（未修改，仅用于本地构建镜像） | `easygraph/minio/fetch-minio-src.ps1` 拉取上游源码（master，commit `7aac2a2c`，2026-02-12） | **AGPL-3.0** | 拉下来的 `minio-master/` 目录内 `LICENSE`（另见 `NOTICE`、`CREDITS`） |

> MinIO 上游开源项目已归档，官方镜像也已从 Docker Hub / GHCR 撤下，因此本项目固定走
> 「自行拉源码 + 本地编译」路线。该源码本项目从未修改，约 36MB / 1300+ 文件，
> 故不入仓库（见 `easygraph/minio/README.md`）。**分发本项目时不附带该源码**，
> 但 AGPL 第 13 条的源码提供义务仍适用，见 §6 第 1 条。

## 2. Docker 镜像（compose 直接拉取或本地构建）

| 服务 | 镜像 | 许可证 | 合规要点 |
|---|---|---|---|
| 图数据库 | `neo4j:5.26`（Community） | **GPL-3.0** | 分发含 Neo4j 的镜像/二进制时，需按 GPLv3 提供对应源码；内部自用无额外义务 |
| 向量库 | `qdrant/qdrant:latest` | **Apache-2.0** | 保留 NOTICE/版权声明即可 |
| 业务库 | `mysql:8.0` | **GPL-2.0 + FOSS Exception** | FOSS 例外允许与自有程序组合分发 |
| 缓存 | `redis:7-alpine` | **RSALv2 / SSPLv1**（7.4 起）<br>7.2 及更早为 **BSD-3-Clause** | 仅内部使用没问题；**若对外提供 Redis 托管服务**需换 7.2 或改用 Valkey |
| 对象存储 | `easygraph-minio:latest`（由本地 MinIO 源码构建） | **AGPL-3.0** | **见 §5 风险提示第 1 条** |
| 文档检索 | `docker.elastic.co/elasticsearch/elasticsearch:8.15.0` | **SSPL-1.0 / Elastic License 2.0**（双选） | 不得把 ES 作为托管服务对外转售；内部检索使用不受限 |
| 任务队列 | `rabbitmq:3.13-management-alpine` | **MPL-2.0** | 修改 MQ 源码文件需开源该文件；仅使用无义务 |
| LightRAG KV | `pgvector/pgvector:pg16` | **PostgreSQL License**（类 BSD/MIT） | 保留版权声明 |
| AI 网关 | `easygraph-llm-service:latest`（自建） | 本项目 MIT + 下列 Python 依赖 | — |
| 业务壳 | `easygraph-backend:latest`（自建） | 本项目 MIT + 下列 Java 依赖 | — |
| 前端 | `easygraph-frontend:latest`（自建，基于 nginx） | 本项目 MIT + nginx **BSD-2-Clause** | 保留 nginx 版权声明 |
| 运行时基础镜像 | `eclipse-temurin:23-jdk/jre`、`python:3.1x` | **GPL-2.0 + Classpath Exception** / **PSF** | Temurin 的 CPE 允许闭源程序随附分发 |

## 3. 后端 Java 依赖（`easygraph/backend/build.gradle`）

| 依赖 | 许可证 |
|---|---|
| Spring Boot / Spring Framework / Spring Data Redis / Spring AMQP / Actuator | Apache-2.0 |
| MyBatis-Plus | Apache-2.0 |
| Lombok | MIT |
| Flyway（Community） | Apache-2.0 |
| langchain4j | Apache-2.0 |
| Neo4j Java Driver | Apache-2.0 |
| Elasticsearch Java Client / jakarta.json / Parsson | Apache-2.0 / EPL-2.0 / EPL-2.0 |
| AWS SDK for Java v2（s3 / auth） | Apache-2.0 |
| PostgreSQL JDBC | BSD-2-Clause |
| MySQL Connector/J | GPL-2.0 + FOSS Exception |
| Micrometer（Prometheus registry） | Apache-2.0 |
| Jackson（core / databind / jsr310 / parameter-names） | Apache-2.0 |
| H2 Database（仅 dev / 内存模式） | MPL-2.0 或 EPL-1.0（双许可） |
| JUnit 5 / Mockito / AssertJ（测试） | EPL-2.0 / MIT / Apache-2.0 |

## 4. AI 网关 Python 依赖（`easygraph/llm-service/pyproject.toml`）

| 依赖 | 许可证 |
|---|---|
| FastAPI | MIT |
| uvicorn | BSD-3-Clause |
| Pydantic / pydantic-settings | MIT |
| httpx | BSD-3-Clause |
| langchain / langchain-openai / langgraph | MIT |
| asyncpg | Apache-2.0 |
| PyYAML | MIT |
| tenacity | Apache-2.0 |
| structlog | Apache-2.0 或 MIT（双许可） |
| rank-bm25 | Apache-2.0 |
| pytest / pytest-asyncio / ruff（开发） | MIT |

## 5. 前端依赖（`easygraph/frontend/package.json`）

| 依赖 | 许可证 |
|---|---|
| Vue 3 / vue-router | MIT |
| Element Plus | MIT |
| vis-network | MIT 或 Apache-2.0（双许可） |
| Vite / @vitejs/plugin-vue | MIT |

## 6. 需要留意的合规风险

1. **MinIO 是 AGPL-3.0（最强 copyleft）**
   AGPL 第 13 条：如果用户通过网络与本软件交互，你有义务向他们提供**对应源码**
   （含你对 MinIO 的修改）。当前项目**未修改** MinIO，因此提供上游源码地址
   （<https://github.com/minio/minio>，版本对应 `minio-master`）即可满足。
   MinIO 源码现已不在本仓库内，需由使用者通过 `easygraph/minio/fetch-minio-src.ps1`
   自行获取；该脚本拉取的即为上述上游源码。
   若未来把系统作为公网 SaaS 对外提供服务，建议让法务确认这一条；纯内网/教学演示通常不受影响。

2. **Elasticsearch 是 SSPL / Elastic License 2.0**
   可以内部使用、可以随产品分发，但**不能把 ES 本身作为托管服务卖给第三方**。
   如果将来要做"搜索即服务"，需换成 OpenSearch（Apache-2.0）。

3. **Redis 7.4+ 已改为 RSALv2 / SSPLv1**
   本项目只把 Redis 当缓存与锁用，内部部署无义务。若需完全宽松的许可，
   把镜像固定为 `redis:7.2-alpine`（BSD-3），或使用 Valkey。

4. **Neo4j Community 是 GPL-3.0**
   通过 Docker 分发不构成"分发 GPL 程序"的争议通常较小（镜像由用户自行拉取），
   但如果你把含 Neo4j 的整机镜像交给第三方，需同时提供 Neo4j 对应源码。

5. **MySQL 的 FOSS Exception**
   允许你把 MySQL 与自有程序一起分发而不触发 GPL 传染，前提是你是"FOSS 应用"。
   商业闭源分发时请复核该例外条款。

## 7. 维护约定

- 新增任何第三方依赖/镜像时，**同步更新本文件对应表格**（组件名、版本、许可证）。
- 升级镜像 tag 时留意许可证是否变化（Redis、Elasticsearch 都发生过协议变更）。
- 各组件许可证全文：
  - 随源码入库的（LightRAG）：见其目录内 `LICENSE`
  - 自行获取的（MinIO）：`easygraph/minio/fetch-minio-src.ps1` 拉下来后见其目录内 `LICENSE`
  - 镜像类：`docker run --rm <image> cat /licenses/*` 或对应项目仓库
  - Maven / npm / pip 类：构建工具自带（`gradle dependencies`、`npm ls`、`pip show`）
- 需要自动化扫描时可接入：`license-checker`（npm）、`gradle-license-plugin`、
  `pip-licenses`、`trivy fs --scanners license`。
