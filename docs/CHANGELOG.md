# 更新日志

## v3.0.0 — 2026-09-25（refactor/generalize 分支）

**v3.0 通用化重构：让教师能创建任意主题的专题。**

主要变更：

### 架构
- v2.0 是"妃子笑荔枝示例"，v3.0 是"通用教学工具"
- 新增 TopicMeta / DimMeta / FileRecord 三个 Neo4j label
- 端口自动分配（避让 v2.0 老实例 9621-9627）
- 数据目录改为 `data/topics/<topic_id>/{inputs,rag_storage}/<ws_id>`
- 总图用 hardlink/symlink 复用其他维度文件（零拷贝）

### 后端
- `backend/services/` 新增 6 个服务：
  - `topics.py` —— 专题 CRUD + 端口分配 + sha256 查重 + 文件计数同步
  - `storage.py` —— 目录骨架 + 硬链接 + 配置 JSON + 软删除移文件
  - `lightrag_manager.py` —— 生成 build.sh/stop.sh（宿主机一键启动）
  - `build.py` —— 建图状态机（draft → building → ready）+ 后台异步触发剪裁 + LLM
  - `prune.py` —— k-core 剪裁（默认 k=2）
  - `infer_labels.py` —— LLM 反向归纳 DimMeta（基于 entity_type 统计）
  - `neo4j_schema.py` —— TopicMeta/DimMeta/FileRecord 索引/约束（启动时幂等创建）
- `backend/api_topics.py` —— 12 个端点：list / create / get / delete / restore / storage / link-master / build / build/status / dims/{idx}/files / trash / _schema/init
- 修复 `python:3.11-slim` 默认 ASCII 编码导致中文乱码（加 LANG=PYTHONUTF8）

### 前端
- 新增 `composables/useTopics.js`（13 个 API 函数 + localStorage 持久化）
- 新增 `composables/useCurrentTopic.js`（v3.0 单例：当前激活专题 + 动态 wsMeta）
- 新增 `views/InitView.vue`（三步向导 + 回收站模式）
- `App.vue` 顶部新增"专题切换器" + 新建 / 回收站 / 首页导航（全 SPA 可见）
- 新增路由 `/init`、`/init/:id/dims`、`/init/:id/build`、`/init/trash`
- HomeView / GraphView / QueryView 改为动态读 DimMeta，保留 v2.0 WS_META 作 fallback
- 移除所有"妃子笑"硬编码（document.title 等）
- InitView 步骤 3 真接入：逐维 uploadDimFiles（带进度条）→ startBuild → 3s 轮询
- 端到端验证脚本 `scripts/test_e2e_flow.py`（curl 模拟教师完整操作）

### 文件上传（v3.0 P8）
- 只接受 .md，不接受 .zip
- 不落盘原始文件，只存 sha256 + 派生数据
- LightRAG HTTP POST /documents/text 直推（去掉 inputs 目录挂载）
- sha256 查重（重复上传自动跳过）
- TopicMeta.fileCount / DimMeta.fileCount 上传后自动递增

### 交付状态
- ✅ P1-P10 全部完成（除 LLM/embedding 容器启动须在宿主机执行 build.sh）
- ✅ 端到端流程跑通：创建 → 上传 2 个 .md → startBuild → build.sh 自动生成
- ✅ 软删除 → 回收站 → 恢复可逆
- ⏳ v3.0 正式 tag 待发布（教师首次使用需执行 build.sh 拉容器）

### v3.0.1 — 2026-09-28（增量）

- **P14 纯 LLM 对话**：QueryView 顶部加 `🤖 纯 LLM` 开关，跳过 RAG 检索直接调 LLM。
  - 后端 `POST /api/llm/chat/stream`（OpenAI / Anthropic / Gemini 三种协议）
  - 多轮上下文维护在 `llmMessages`（不存 Neo4j ChatRecord，纯 LLM 不属于专题对话）
- **P15 通用化中文抽取 Prompt**：
  - v2.0 的 `lychee_culture.yml`（15 类荔枝专用）→ 迁 `data/prompts/entity_type/_archive_lychee/`
    （归档但保留，作为"如何写强领域定制"的范例）
  - 新建 `data/prompts/entity_type/general_zh.yml`：18 类中文通用（人物/人物群体/地点/交通线路/
    组织机构/制度/朝代年号/历史事件/概念/方法/作品文献/生物/物产作物/人造物/文化符号/品牌商标/数据指标）。
    覆盖人文/历史/教育/科技/产业等多领域；不预设任何具体主题。
  - `.env.example` 与 `docker-compose.yml` 默认值改 `general_zh.yml`
  - InitView 步骤 1 加"抽取 Profile"下拉（中文通用 / 妃子笑教学示例 / 自定义上传 .yml）
  - 后端 `POST /api/topics` 加可选 `promptProfile` 字段（白名单校验），
    写入 `TopicMeta.promptProfile` + `config/topics/<id>.json`，
    build.sh 自动据此设置每个 LightRAG 容器的 `ENTITY_TYPE_PROMPT_FILE` 环境变量
- **PC-EXE 路线（P13）撤销**：原本想用 PyInstaller + pywebview 打包 ~60MB 的绿色版，但发现
  PC-EXE 不含 Neo4j/Qdrant/Postgres，必须依赖 Docker，等于"换皮版 Docker"。决定删除该路线，
  回归纯 Docker Compose 部署。
  - 移除文件：`desktop.py` / `scripts/build/build_desktop.py` / `.github/workflows/build-pc-desktop.yml` / `docs/08-pc-exe-edition.md`
  - 文档：删除 PC-README 里"形态 1：PC-EXE 绿色版"整节，保留"PC 单机版（Docker Desktop + 启动脚本）"
  - Git 历史保留 P13 commit（不重写），后续如想恢复可 `git checkout ae1f16c`

---

## v2.0.0 — 2026-09-24

**Vue3 重写 + 前后端数据库隔离 + 安全加固**

主要变更：

- 完整 Vue 3 重写（GraphView/QueryView/HomeView/DocView）+ Vite 构建
- 前后端数据库隔离：浏览器只调同源 `/api/*`，由 nginx 反代到 api-bridge
- 端口全本地绑定（5006/9630/7474/6333 都只绑 127.0.0.1）
- 移除所有默认密码（从 .env 读取）
- 前后端 Bridge Token 共享密钥鉴权（nginx 注入头，浏览器拿不到）
- 修复 AI 回答后右子图白屏 bug（buildGraph 每次销毁重建 Network 实例）
- 修复 GraphView 关系名称隐藏 bug + 联动运动问题
- 取消图谱关键词搜索功能（前端 UI 简化）
- 代码清理：删除无用变量/函数 + 补全 60+ 个函数注释
- Tag v1.0.0（Vue2 初始版）+ v2.0.0（当前稳定版）

---

## v1.0.0 — 2026-09-23

**首次对外发布。**

主要变更：

### 内容
- 1 张总图（g00_master_all）+ 6 张专题子图（g01~g06），覆盖人物、文献、地点、交通、品种、历史、制度、岭南文化、荔湾、现代产业共 10 个领域
- 约 80 个核心实体 + 数百条关系
- 全部基于公开素材（人民网、新华网、中新网、南方+、广东省林业局、广州市政府等）

### 工程
- 多工作区并行架构（1 套数据库 + 7 个 LightRAG 实例）
- 生产级存储栈：Neo4j + Qdrant + PostgreSQL
- 领域定制抽取：`lychee_culture.yml`（15 实体类型 + 关系词典 + 抽取准则 + few-shot）
- 零构建前端（Vue 3 + Element Plus + vis-network，nginx 直接伺服）
- 完整溯源链路（行内 `[n]` 引用 → 原文段落 → 原网页）
- 左侧历史会话抽屉（ChatGPT 式）
- 引用悬浮气泡（450ms 缓冲 + 离开弹窗即消失）

### 文档
- 完整 README + 6 篇教程（快速开始 / 架构 / 部署 / 使用 / 定制 / 故障排查）
- 项目级烟雾测试（pytest）
- 旧手写测试脚本迁到 `scripts/tests/`

### 存储
- 双 Neo4j 实例（完整版写入 + 展示版清理后供前端）
- 反向代理保护 LLM key（nginx `/llm/`）