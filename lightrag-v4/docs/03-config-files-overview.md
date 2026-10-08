# 配置文件解读 —— 那些"项目根目录意外文件"都在干什么

> **目标**：让你在仓库根目录（或 `lightrag-v4/`）下看到任何"非 .java / .vue / .js"的文件
> 都能立刻知道"它控制什么、什么时候用、改它有什么后果"。

---

## 1. 仓库根目录

### `README.md`（17 KB）

- **是什么**：项目的主文档 / 入口。
- **里面讲什么**：
  - 核心特性表（Spring Boot + MyBatis-Plus + langchain4j + docker-java + SSE …）
  - 架构总览图（一张 ASCII 图，浏览器 → Vite → Spring Boot → 各 client）
  - 一键启动步骤（docker compose / bootRun / npm run dev）
  - 端口分配表（V4 哪些端口，谁占）
  - 开发工作流（curl 示例）
  - 关键设计决策（为什么每个 sub_topic 一容器 / 为什么 LLM classify）
  - V4 vs V2/V3 区别表
  - 项目结构（每个目录做什么）
  - 7 个 FAQ
- **项目里有什么用**：新人第一个看的就是它。改业务、改端口、改架构，先来这里更新它。
- **我什么时候需要动它**：加新接口、改端口、加新中间件、修复常见踩坑时。

### `.env.example`（1.5 KB）

- **是什么**：环境变量**模板**。Spring Boot 启动时读 OS 环境变量，application.yml 里 `${XXX:default}` 占位。
- **里面讲什么**：
  ```bash
  LLM_BINDING_HOST=...           # OpenAI 兼容 LLM base URL
  LLM_BINDING_API_KEY=...        # API key
  LLM_MODEL=...                  # 模型名
  EMBEDDING_MODEL=BAAI/bge-m3   # 向量模型
  EMBEDDING_DIM=1024

  NEO4J_URI=bolt://127.0.0.1:7689
  NEO4J_USER=neo4j
  NEO4J_PASSWORD=LightRAG2026v4neo4j

  QDRANT_URL=http://127.0.0.1:6335
  PG_HOST=127.0.0.1
  PG_PORT=5439
  ...
  DOCKER_HOST=npipe:////./pipe/docker_engine
  LIGHTRAG_IMAGE=ghcr.1ms.run/hkuds/lightrag:latest
  ```
- **项目里有什么用**：application.yml 用 `${NEO4J_URI:bolt://127.0.0.1:7689}` 读它。
- **重要**：`.env.example` 是模板，**没有真密码**（都是占位符）；真值应该写在 `.env`（已加进 `.gitignore`）。
- **改它**：换 LLM 厂商 / 换 LLM key / 换中间件地址 / 加新变量。

### `.env`（1.5 KB，跟 .env.example 几乎一样）

- **是什么**：你本机的**真实凭据**。`git status` 看不到它（被 `.gitignore` 忽略）。
- **项目里有什么用**：Spring Boot 启动时优先读 OS env，再读 `.env`（Spring Boot 不会自动读 .env 文件，需要 IDE 插件或 systemd）。
- **我什么时候需要动它**：从 V2 沿用过来，已经包含硅基流动 DeepSeek 的 key（看代码）。**正式上云前必须换 key**。
- ⚠️ **这个文件已经不入 git 了，但你仍应该定期 rotate key**（泄漏到云上很危险）。

### `.gitignore`

- **是什么**：告诉 git 哪些文件**不要**入版本控制。
- **里面讲什么**（按块）：
  - `_private/` — 私有材料不入公开仓库
  - `.env`、`.env.local` — 真密码不入
  - `logs/`、`.log` — 日志不入
  - `__pycache__/` — Python 编译产物（V4 没有 Python，但放这里以防未来）
  - `node_modules/` — npm 安装的依赖太大
  - `dist/` — 前端 build 产物
  - `_refactor_bak/`、`*_backup*`、`*.bak` — 重构临时文件
  - **V4 关键**：
    ```
    lightrag-v4/backend/build/
    lightrag-v4/backend/.gradle/
    lightrag-v4/backend/gradle-8.10.2/   ← vendored Gradle（150MB）
    lightrag-v4/frontend/node_modules/
    lightrag-v4/frontend/dist/
    ```
- **项目里有什么用**：上面列的"大块"如果误入 git，仓库会膨胀到 100MB+。
- **改它**：加新忽略项时。

### `LICENSE`

- **是什么**：MIT License 声明。
- **项目里有什么用**：声明代码可以被谁用 / 改 / 商用。
- **我什么时候需要动它**：基本不动。

### `.editorconfig` / `.prettierrc`

- **是什么**：编辑器/格式化器配置。
- **项目里有什么用**：保证不同人写出来的代码风格一致（缩进、引号、换行）。

---

## 2. `lightrag-v4/` 目录下

### `lightrag-v4/.gitignore`（159 字节）

- **是什么**：子目录的 gitignore（只对子目录生效）。
- **里面讲什么**：V4 子项目的 Gradle/Java 忽略项（`build/`、`.gradle/`、`.jar`、`.iml`、`.idea/`、系统级 `.DS_Store`）。
- ⚠️ **注意**：这个文件当前是**根 .gitignore 的子集**。如果你加了 V4 专属的大目录（比如 `lightrag-v4/data/`），应该加到这里。

### `lightrag-v4/docker-compose.v4.yml`（3.1 KB）

- **是什么**：V4 中间件编排。
- **里面讲什么**：
  ```yaml
  services:
    v4-neo4j:    image: neo4j:5.26  ports: 7476/7689
    v4-qdrant:   image: qdrant/qdrant:latest  ports: 6335/6336
    v4-postgres: image: pgvector/pgvector:pg16  ports: 5439
    v4-redis:    image: redis:7-alpine  ports: 6390
    v4-nginx:    image: nginx:alpine  ports: 11800
      volumes: ./v4-nginx.conf:/etc/nginx/conf.d/default.conf:ro
  networks: v4-net
  volumes: v4_neo4j_data, v4_qdrant_data, v4_postgres_data, v4_redis_data
  ```
- **项目里有什么用**：`docker compose -f docker-compose.v4.yml up -d` 启动整个 V4 中间件栈。
- **改它**：加新中间件（Elasticsearch） / 改端口 / 改镜像版本 / 加 init scripts。

### `lightrag-v4/v4-nginx.conf`（797 字节）

- **是什么**：nginx 反代配置。
- **里面讲什么**：
  ```nginx
  location /api/ {
      proxy_pass http://host.docker.internal:11450/api/;
      proxy_buffering off;     # SSE 必需
  }
  location / {
      proxy_pass http://host.docker.internal:5173;  # Vite dev
  }
  ```
- **项目里有什么用**：浏览器访问 `http://localhost:11800/` 时，nginx 把 `/api/*` 转给 Spring Boot，把其它转给 Vite dev。
- **生产部署**：Vite 改打成 dist 静态文件，nginx 同时托管 `dist/`。
- **改它**：加 location（如果要前端打包后由 nginx 直接托管）。

### `lightrag-v4/backend/build.gradle`（构建脚本）

- **是什么**：Gradle 项目描述。相当于 Maven 的 `pom.xml`。
- **里面讲什么**（分块）：
  1. **plugins**：用 `org.springframework.boot` 3.3.5 + `io.spring.dependency-management` 1.1.6
  2. **java { toolchain languageVersion = 23 }**：强制用 JDK 23
  3. **repositories**：mavenCentral() + 阿里云镜像（加速国内下载）
  4. **dependencies**：Spring Boot starters + MyBatis-Plus + H2 + MySQL connector + langchain4j + Neo4j Driver + Elasticsearch Client + docker-java + Redis + JDBC + Qdrant REST 工具
- **项目里有什么用**：声明项目用什么库、什么版本。每加一个外部库，都要在这里加一行。
- **改它**：加新依赖、升级 Spring Boot 版本。

### `lightrag-v4/backend/settings.gradle`

- **是什么**：Gradle 多模块项目设置（V4 是单模块，留着方便以后拆）。
- **里面讲什么**：`rootProject.name = 'v4-lightrag-backend'`

### `lightrag-v4/backend/gradle.properties`

- **是什么**：Gradle JVM 参数。
- **里面讲什么**：`org.gradle.jvmargs=-Xmx2g`（限制 Gradle daemon 用 2GB 内存）。

### `lightrag-v4/backend/gradle-8.10.2/`（vendored Gradle）

- **是什么**：把 Gradle 二进制 vendored 进项目。
- **为什么**：V4 用户不必先装 Gradle，直接 `./gradle-8.10.2/bin/gradle.bat` 用。
- **大小**：~150 MB（被 .gitignore 排除）。

### `lightrag-v4/backend/src/main/resources/application.yml`（V4 总配置）

- **是什么**：Spring Boot 总配置中心。**这是 V4 配置最重要的单一文件**。
- **里面讲什么**（按块）：
  ```yaml
  server:
    port: 11450                # 后端监听端口

  spring:
    application: { name: v4-lightrag }
    profiles: { active: local } # 默认 profile
    servlet: { multipart: { max-file-size: 200MB } }  # 上传文件上限
    jackson: ...                # JSON 序列化配置
    datasource:                  # H2 内存数据库
      url: jdbc:h2:mem:lightrag_v4;MODE=MySQL;...
    sql: { init: { mode: always, schema-locations: schema.sql } }  # 启动时跑 schema.sql

  langchain4j:
    open-ai:                    # langchain4j OpenAI 兼容客户端
      chat-model: { base-url, api-key, model-name, temperature, max-tokens }
      streaming-chat-model: { ... }

  mybatis-plus:                 # MyBatis-Plus 配置
    mapper-locations: classpath*:/mapper/**/*.xml
    global-config: { db-config: { id-type: ASSIGN_UUID, logic-delete-field: deleted_at } }

  lightrag:                     # V4 业务专属配置
    neo4j: { uri, user, password }
    elasticsearch: { hosts, username, password }
    qdrant: { url, collection }
    postgres: { host, port, user, password, database }
    redis: { host, port }
    python-base-url: http://127.0.0.1:9721   # LightRAG 默认容器
    docker-host: npipe:////./pipe/docker_engine
    image: ghcr.1ms.run/hkuds/lightrag:latest
    network-name: lightrag-v4-net
    llm: { binding-host, api-key, model, embedding-model, embedding-dim }
    storage: { mode: local, local-base-path: /var/lightrag-v4/storage }
    port-pool: { base: 9721, step: 1 }
  ```
- **项目里有什么用**：上面所有 `@Value("${lightrag.x.y}")` 都是从这里读。
- **改它**：
  - 改端口（11450）
  - 改中间件地址（生产 vs 本地）
  - 改 LLM 厂商 / key
  - 改 max-file-size（如果上传 >200MB 文件）

### `lightrag-v4/backend/src/main/resources/schema.sql`

- **是什么**：H2 数据库自动建表 SQL。Spring Boot 启动时跑（`spring.sql.init.mode=always`）。
- **里面讲什么**：
  ```sql
  CREATE TABLE topic (
    id VARCHAR(36) PRIMARY KEY,
    title VARCHAR(255) NOT NULL,
    status VARCHAR(32) DEFAULT 'draft',
    ...
  );
  CREATE TABLE sub_topic (
    id VARCHAR(36) PRIMARY KEY,
    topic_id VARCHAR(36) NOT NULL,
    name VARCHAR(255) NOT NULL,
    ...
  );
  ```
- **项目里有什么用**：H2 第一次启动时建表。`IF NOT EXISTS` 让重复启动也安全。
- **改它**：加新表 / 加新字段（记得同步改 `domain/Topic.java` 和 `domain/SubTopic.java`）。

### `lightrag-v4/backend/src/main/resources/mapper/SubTopicMapper.xml`

- **是什么**：自定义 SQL（MyBatis-Plus BaseMapper 没法自动生成的复杂查询）。
- **里面讲什么**：
  ```xml
  <select id="selectByTopicId" resultType="...SubTopic">
      SELECT * FROM sub_topic
      WHERE topic_id = #{topicId}
      ORDER BY order_idx
  </select>
  ```
- **项目里有什么用**：给 `SubTopicMapper.selectByTopicId(topicId)` 这个方法提供 SQL。
- **改它**：如果 `selectByTopicId` 的逻辑变了（例如多表 JOIN、过滤逻辑），在这里改 SQL。

### `lightrag-v4/frontend/package.json`（依赖清单）

- **是什么**：npm 项目描述（相当于后端的 `build.gradle`）。
- **里面讲什么**：
  ```json
  "dependencies": {
    "vue": "^3.4.0",
    "vue-router": "^4.4.0",
    "element-plus": "^2.8.0",
    "@element-plus/icons-vue": "^2.3.1"
  },
  "devDependencies": {
    "@vitejs/plugin-vue": "^5.1.0",
    "vite": "^5.4.0"
  }
  ```
- **项目里有什么用**：`npm install` 按这里装依赖。`npm run dev / build` 按 `scripts` 跑。
- **改它**：加新前端依赖（Pinia / axios / lodash / chart.js 等）。

### `lightrag-v4/frontend/vite.config.js`

- **是什么**：Vite 配置（dev server + 代理 + 插件）。
- **里面讲什么**：
  ```js
  export default defineConfig({
    plugins: [vue()],
    server: {
      host: '127.0.0.1',
      port: 5173,
      proxy: {
        '/api': { target: 'http://127.0.0.1:11450', changeOrigin: true },
      },
    },
  });
  ```
- **项目里有什么用**：dev 时 Vite 跑在 5173，浏览器打 `/api/*` 走 proxy 到 11450。
- **改它**：生产环境改 base / assetsDir / 多个 proxy。

### `lightrag-v4/frontend/index.html`

- **是什么**：HTML 入口。
- **里面讲什么**：
  ```html
  <div id="app"></div>           ← Vue 渲染到这里
  <script src="/src/main.js"></script>   ← 启动器
  ```
- **项目里有什么用**：浏览器加载的第一个文件。
- **改它**：改 title / 引入外链 / 加 favicon。

### `PC-V4-START.bat` / `PC-V4-STOP.bat`（仓库根）

- **是什么**：Windows 一键启动 / 停止脚本。
- **里面讲什么**（START）：
  ```bat
  docker compose -f lightrag-v4/docker-compose.v4.yml up -d
  cd lightrag-v4/backend && gradle bootRun
  cd lightrag-v4/frontend && npm run dev
  ```
- **项目里有什么用**：双击 → 起中间件 + 后端 + 前端三个进程。
- **STOP**：taskkill 掉 11450 / 5173，再 docker compose down，再删 v4-lightrag-* 容器。
- **改它**：换端口、加新服务。

### `knowledge/`（仓库根）

- **是什么**：原始资料库（V2 留下来的荔枝文化 PDF / HTML / MD）。
- **项目里有什么用**：V4 demo 时，可以从这里挑几个 .md 上传到 TopicView 测试摄取流程。
- **改它**：加新领域资料 / 删旧资料。

### `docs/`

- **是什么**：V4 项目文档目录（这是新建的）。
- **里面讲什么**：
  - `01-backend-overview.md`：后端目录 + 请求全流程
  - `02-frontend-overview.md`：前端目录 + 用户操作全流程
  - `03-config-files-overview.md`：本文件（你正在读的）
- **改它**：每次架构调整、模块增减、端口变更，都更新对应文档。

---

## 3. 速查表

| 文件 | 改什么时动它 |
|---|---|
| `README.md` | 加新功能 / 改架构 / 加 FAQ |
| `.env` | 换 LLM key / 改中间件真实地址（**别 commit**） |
| `.env.example` | 改模板默认值（**可以 commit**） |
| `.gitignore` | 加新忽略项（如大文件 / 私有目录） |
| `docker-compose.v4.yml` | 加新中间件 / 改端口 / 改镜像版本 |
| `v4-nginx.conf` | 加 location（生产部署） / 改反代目标 |
| `application.yml` | **改最多**。端口 / 中间件 / LLM / 文件大小 都在这里 |
| `schema.sql` | 加新表 / 加新字段（同时改 domain 实体） |
| `build.gradle` | 加新依赖 / 升级 Spring Boot |
| `package.json` | 加新前端依赖 |
| `vite.config.js` | 改 dev server 配置 / 加新 proxy |
| `PC-V4-START.bat` / `STOP.bat` | 改启动顺序 / 加新服务 |
| `SubTopicMapper.xml` | 加复杂 SQL（join / 多条件） |

---

## 4. "我不该碰什么"

- `gradle-8.10.2/` 整个目录（vendored Gradle，150MB；改完 build 一下没意义）
- `node_modules/` 整个目录（npm install 会重装）
- `build/` / `dist/`（构建产物）
- `.env` 真凭据（**别 commit**；改的话直接覆盖本机这个文件）
- `gradle-8.10.2/bin/gradle.bat` 之外的所有 `.bat` / `.sh` 启动脚本（V3 时代的，PC-V4-START.bat 已经替代了它们）
