# 部署清单 —— EasyGraph （LightRAG Fork + Python LLM 服务 + Java 壳）

> **架构升级**：单 LightRAG 实例 + **Python LLM 服务（langgraph 编排）** + Java 壳转发。
> 全部 LLM 调用由 Python 服务承担，Java 壳只做业务编排与持久化。
>
> 预计耗时：首次完整跑 **40~60 分钟**（构建是瓶颈）。

---

## 0. 关键架构（改动点）

```
┌──────────────────────────────────────────────────────────────┐
│  Vue3 浏览器（双栏：左消息流 + 右证据子图）                    │
└────────────────────────┬─────────────────────────────────────┘
                         │ HTTP
                         ▼
┌──────────────────────────────────────────────────────────────┐
│  Java 壳（Spring Boot，端口 11450）                           │
│  - 业务编排：主题 CRUD、文档入库、Conversation 持久化           │
│  - 不直接调 LLM —— 全部转给 Python LLM 服务                   │
│  - LlmServiceClient（HTTP）→ http://llm-service:8000         │
└────────┬──────────────────────────────────┬──────────────────┘
         │ HTTP                             │ HTTP
         ▼                                   ▼
┌─────────────────────┐         ┌────────────────────────────────┐
│  LightRAG           │         │  Python LLM 服务（FastAPI）    │
│  v1.5.7 + 补丁   │         │  端口 8000                     │
│  - 抽/存/检索大图   │         │  - langgraph 编排              │
│  - workspace=       │◄────────│  - 一切 LLM 调用走这里         │
│    "all_topics"     │         │  - 含 extract/chat 工作流      │
│  - 单实例 1 张大图  │ Python │  - 内部 Python 直调 LightRAG   │
│                    │  import│                                │
└─────────────────────┘         └────────────────────────────────┘
         │                                   │
         └──────────┬────────────────────────┘
                    ▼
        ┌────────────────────────────────┐
        │  PG / Redis / Neo4j / Qdrant  │
        │  / MinIO（共享基础设施）      │
        └────────────────────────────────┘
```

**关键设计**：
- **单 LightRAG 实例、WORKSPACE="all_topics" 写死** → 所有主题共享一张 Neo4j 大图
- **主题 = 逻辑命名空间**（壳层 MySQL 维护）→ 检索时壳按 topic_ids 过滤 LightRAG 返回的 entities
- **5 个 mode（naive/local/global/hybrid/mix）** 全部保留 —— LLM 服务内部按 workspace 检索
- **LLM 编排全部在 Python 侧**（langgraph StateGraph）—— Java 壳只做参数解析 + 流式转发 + 落库

---

## 1. 前置确认

```powershell
cd E:\Trae_coding\lightRAG_agent\lightrag-deploy\easygraph

# Docker 在跑
docker version

# .env 存在
Test-Path ..\.env   # True

# 当前分支
git -C lightrag/lightrag branch   # 应在 feature/dynamic-extraction-prompt
```

---

## 2. 构建 4 个镜像

### 2.1 LightRAG 镜像（最小 fork，仅 2 个文件改动）

```powershell
cd E:\Trae_coding\lightRAG_agent\lightrag-deploy\easygraph\lightrag\lightrag
git status   # 应见：modified lightrag/prompt.py, lightrag/operate.py
docker build -t easygraph-lightrag:latest -f Dockerfile .
```

### 2.2 后端镜像（含 改造）

```powershell
cd E:\Trae_coding\lightRAG_agent\lightrag-deploy\easygraph\backend
.\gradle-8.10.2\bin\gradle.bat bootJar --no-daemon
docker build -t easygraph-backend:latest .
```

### 2.3 LLM 服务镜像（**新**，关键）

```powershell
cd E:\Trae_coding\lightRAG_agent\lightrag-deploy\easygraph\llm-service
docker build -t easygraph-llm-service:latest -f Dockerfile .
```

### 2.4 前端镜像

```powershell
cd E:\Trae_coding\lightRAG_agent\lightrag-deploy\easygraph\frontend
npm install
npm run build
docker build -t easygraph-frontend:latest .
```

### 2.5 校验

```powershell
docker images | Select-String "easygraph-lightrag|easygraph-backend|easygraph-llm-service|easygraph-frontend"
# 预期看到 4 行
```

---

## 3. 启动全栈

```powershell
cd E:\Trae_coding\lightRAG_agent\lightrag-deploy\easygraph
docker compose -f docker-compose.yml up -d

# 看启动过程
docker compose -f docker-compose.yml logs -f --tail=50
```

**预期顺序**（按 depends_on 链）：
1. `mysql / neo4j / qdrant / s3 / redis` 先 healthy（~30s）
2. `lightrag` healthy（~30s）
3. `llm-service` healthy（~30s，关键看 `wget /llm/health`）
4. `backend` 起（~20s）
5. `frontend` 最后

按 `Ctrl+C` 退出日志跟踪（容器后台跑）。

---

## 4. 验证就绪

```powershell
# 容器都在跑
docker ps --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}"

# 关键端到端
curl http://localhost:9621/health                                    # LightRAG
curl http://localhost:8000/llm/health                                # LLM 服务
curl http://localhost:11800/                                         # 前端
```

**`curl http://localhost:8000/llm/health` 预期输出**：

```json
{
  "status": "ok",
  "llm_ready": true,
  "lightrag_ready": true,
  "version": "0.1.0"
}
```

---

## 5. 端到端验证 核心特性

### 5.1 验证"单 LightRAG + 单 workspace = 一张大图"

```powershell
# 在 neo4j 容器内查看所有数据库（每个 workspace 一个）
docker exec easygraph-neo4j cypher-shell -u neo4j -p LightRAG2026neo4j "SHOW DATABASES"
# 预期只有 1 个数据库（all_topics，不是 7 个 时代 workspace）
```

### 5.2 创建"大学物理"主题

打开浏览器 `http://localhost:11800/#/topic/new`：
1. 标题填：**大学物理**
2. 描述：随便填
3. 子图数量：3
4. **不点**"AI 填写"按钮（先验证手填也工作）
5. 提交

后端会写到：
- MySQL `topic` 表（lightrag_workspace='all_topics'）
- MySQL `topic_prompt_profile` 表（如果走 AI 路径）
- 文件 `/var/lightrag/prompts/entity_type/{topicId}.yml`

### 5.3 上传 demo 文档

把 3 篇大学物理文档（`easygraph/data/demo/university-physics/`）上传到该主题。

后端链路：
```
UploadController → 入队（RabbitMQ：easygraph.pipeline / pipeline.extract）→ PipelineQueueWorker → IngestService.runInline
  → LlmServiceClient.extract  (POST http://llm-service:8000/llm/extract)
    → langgraph extract workflow
      → load_topic_prompt_node 读 entity_type/{topicId}.yml
      → call_lightrag_extract_node 调 lightrag.ainsert
      → tag_with_topic_node 打 topic_id 标签
  → 写 topic_file.status='extracted'
```

进度条 100% 即上传成功。

### 5.4 单主题提问

打开 `http://localhost:11800/#/query/chat?topicId=<topicId>`：
1. 主题多选 chip 默认勾选该主题
2. 输入："牛顿第二定律是什么？"
3. 回车
4. 等 AI 流式输出
5. 右侧自动渲染**证据子图**（命中的 entities + relations）

### 5.5 验证"动态 prompt 热加载"

```powershell
# 后端生成的 yml（如果创建时 AI 提炼了）
docker exec easygraph-lightrag cat /var/lightrag/prompts/entity_type/<topicId>.yml

# 改 yml（手动追加一行）
docker exec easygraph-lightrag sh -c "echo '# 改过一遍\n' >> /var/lightrag/prompts/entity_type/<topicId>.yml"

# 上传一篇新文档 → 应该用新 prompt 抽取（不重启 lightrag 容器！）
docker inspect --format='{{.State.StartedAt}}' easygraph-lightrag
# 启动时间应该和上面一样
```

### 5.6 多主题提问（关键新功能）

再创建一个"大学化学"主题（手测：直接 跑通后用 UI 操作）。

打开 `/query/chat?topicId=<物理id>`：
1. **同时勾选**"大学物理" + "大学化学"
2. 输入："麦克斯韦方程组在物理和化学中如何应用？"
3. 看 AI 答案 + 右侧证据子图 —— 应该有跨主题关联

---

## 6. 故障排查

| 现象 | 排查 |
|---|---|
| `easygraph-lightrag` 一直 restart | `docker logs easygraph-lightrag`：多半是 Neo4j/Postgres 凭据问题 |
| `easygraph-llm-service` unhealthy | `docker logs easygraph-llm-service`：多半是 LLM API key 缺失（检查 .env） |
| `easygraph-backend` 报 502 | 等 `easygraph-llm-service` health 后会自动重试 |
| 上传后 topic_file 状态卡在 processing | `docker logs easygraph-llm-service`：看 langgraph workflow 哪个节点失败 |
| 右侧子图一直空 | `/llm/chat/stream` 返回里搜 `evidence`，看 LLM 服务是否正确返 evidence 帧 |
| 主题多选 chip 看不到 | 检查后端 `/api/topics` 返了主题列表 |

---

## 7. 端口/镜像速查（完整）

| 镜像 | 容器 | 服务名（容器内） | 端口 | 状态 |
|---|---|---|---|---|
| `easygraph-lightrag:latest` | `easygraph-lightrag` | `lightrag` | 9621 | 核心 |
| `easygraph-llm-service:latest` | `easygraph-llm-service` | `llm-service` | 8000 | **新增** |
| `easygraph-backend:latest` | `easygraph-backend` | `backend` | 11450 | 改造 |
| `easygraph-frontend:latest` | `easygraph-frontend` | `frontend` | 12800 | 浏览器唯一入口 |
| `neo4j:5.26` | `easygraph-neo4j` | `neo4j` | 17689/17476 | 一张大图 |
| `qdrant/qdrant:latest` | `easygraph-qdrant` | `qdrant` | 16335/16336 | 向量库 |
| `mysql:8.0` | `easygraph-mysql` | `mysql` | 33308 | 元数据 |
| `redis:7-alpine` | `easygraph-redis` | `redis` | 6390 | 缓存 |
| `easygraph-minio:latest` | `easygraph-s3` | `s3` | 9000/9001 | 文件 |

---

## 8. 关闭 / 重启 / 清空

```powershell
# 停
docker compose -f docker-compose.yml down

# 重启（数据保留）
docker compose -f docker-compose.yml up -d

# 清空所有数据（慎用）
docker compose -f docker-compose.yml down -v
```

---

## 9. 与 部署的关键差异

| 维度 | | |
|---|---|---|
| LightRAG 实例 | 单实例，但多 workspace 隔离 | 单实例 + 单 workspace 强制大图 |
| LLM 调用方 | Java 壳直接调 | Java 壳 → Python LLM 服务（langgraph） |
| 后端依赖 langchain4j 调 LLM | ✅ | 仅保留 ping 探活 |
| 主题提问 | 单主题（workspace 强隔离） | 单/多主题由壳层 docId 过滤 |
| 证据子图 | 仅 LightRAG 返回的数据 | LLM 服务显式构图 + 持久化到 message.evidence_graph |
| 新增服务 | — | **llm-service**（Python + langgraph） |
| 新增镜像 | 3 个 | **4 个**（+ easygraph-llm-service:latest） |
