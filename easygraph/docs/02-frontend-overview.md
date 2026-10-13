# 前端解读 —— EasyGraph 单页路由结构

> **目标**：让你看到 `.vue` 文件时一眼能认"这是哪一层"，并跟着一个用户的真实操作走一遍请求链路。

EasyGraph 前端是 Vue 3 + Element Plus + Vue Router 单页应用。
**唯一对外端口：11800**（easygraph-frontend 容器的 80 端口）。
构建产物由 nginx 直接 serve，所有 `/api/*` 反代到 easygraph-backend:11450。

**EasyGraph 主页设计**：
- 首页（HomeView）极简化——只展示主题卡片墙 + "+ 创建新主题"按钮卡
- 主题详情（TopicView）—— 紫色"总图谱"大宽条 + 紫色子图网格
- 点总图/子图 → 跳 GraphView（带 ws 参数）
- 点 AI 问答 → 跳 QueryView（带 topicId 参数）
- 子主题视角提问 → 跳 QueryView（带 topicId + subTopicId 参数，壳按子主题 docId 集合过滤上下文）

---

## 一、目录全景

```
easygraph/frontend/
├── package.json                  # 依赖 + npm scripts
├── vite.config.js                # Vite 配置（dev 用，prod 不需要）
├── index.html                    # 入口 HTML（含 <div id="app">）
├── Dockerfile                    # 多阶段：node build → nginx serve
├── nginx.conf                    # nginx 配置（静态 + /api/* 反代）
└── src/
    ├── main.js                   # 启动器：createApp + 装 ElementPlus + 装 router
    ├── router.js                 # 路由表（path → 哪个 view 组件）— 10 条路由
    ├── App.vue                   # 根组件：顶部栏 + <router-view/>
    │
    ├── api/                       # "和后端说话"的统一出口（3 个文件）
    │   ├── chat.js                # 调 /api/chat 与 /api/chat/stream（SSE 解析）
    │   ├── chunks.js              # 文档片段辅助
    │   └── origin.js              # 原文 URL 工具
    │
    ├── composables/               # 共享逻辑（ref + 函数；module-scope = 单例；4 个文件）
    │   ├── useCurrentTopic.js     # 全局当前主题（localStorage 持久化）
    │   ├── useTopics.js           # 主题 CRUD wrapper
    │   ├── useNeo4j.js            # 图谱 API wrapper（listWorkspaces / sampleEntities / searchEntities）
    │   └── useLightragApi.js      # barrel re-export（兼容老代码）
    │
    ├── components/                # 可复用 Vue 组件（14 个）
    │   ├── AttrTable.vue          # 属性表
    │   ├── ChunkList.vue          # 块列表
    │   ├── ChunkPanel.vue         # 文档片段面板
    │   ├── CiteHoverBubble.vue    # 引用悬浮气泡
    │   ├── DocInfoDialog.vue      # 文档信息对话框
    │   ├── EntityList.vue         # 实体列表
    │   ├── HeroPanel.vue          # 顶部 hero 面板
    │   ├── InsightListView.vue    # 洞察列表视图（用于 TopicInsightsView）
    │   ├── ProgressSteps.vue      # 抽取进度步骤条
    │   ├── RelationGrid.vue       # 关系网格
    │   ├── SectionHead.vue        # 段落标题
    │   ├── TopicCard.vue          # 主题卡片（EasyGraph 复用：HomeView / TopicView 主题网格）
    │   ├── TypeLegend.vue         # 实体类型图例
    │   └── WorkspaceBadge.vue     # workspace 角标
    │
    ├── views/                     # 路由页面（10 个）
    │   ├── HomeView.vue           # 极简：主题卡片墙（hero + 主题网格 + "+创建新主题"卡）
    │   ├── TopicView.vue          # 主题详情：紫色总图谱大宽条 + 紫色子图网格 + 底部上传/文件 tab
    │   ├── TopicNewView.vue       # 专门页面式"新建主题"（表单 + 实时 prompt 预览）
    │   ├── TopicInsightsView.vue # 主题洞察：实体/关系/文档/块 四列表，可切主题与子图范围
    │   ├── SubTopicOverviewView.vue # 子图总览：每个主题折叠/展开的商城式导航
    │   ├── GraphView.vue          # V2.3 原版：vis-network 力导向图（CDN 引入）
    │   ├── QueryView.vue          # V2.3 原版：流式 SSE 问答 + localStorage 历史
    │   ├── DocView.vue            # 文档管理（topic_file 列表 + 状态标签）
    │   ├── DocDetailView.vue      # 文档详情（块 / 实体 / 关系 三视图）
    │   └── SessionHistoryView.vue # 历史会话列表（首页"会话"统计点击进入）
    │
    ├── styles/main.css            # 全局样式（CSS 变量 + Element Plus 主题微调）
    └── utils/                     # 工具（3 个文件）
        ├── lightrag-config.js     # API_BASE + apiJson 通用 fetch（遗留 V2 多端口注释需清理）
        ├── markdown.js            # 迷你 Markdown 渲染（mdToHtml / waitingHtml）
        ├── entityTypePalette.js   # 实体类型配色映射
        └── text.js                # 文本工具（注：本文件在视图里被引用，但目前 src/utils/ 实际无此文件，需补）
```

> **遗留未清理注释**：[utils/lightrag-config.js](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/frontend/src/utils/lightrag-config.js#L9-L13) 顶部仍写"同时跑 7 个 LightRAG 实例（每个 workspace 一个进程）"——这是 V2 旧注释，V4 已切单实例。修订时建议同步清理。

---

## 二、路由表（`src/router.js`）

| 路径 | 视图 | 用途 | 模式 |
| --- | --- | --- | --- |
| `/` | HomeView | 极简：主题卡片墙（每张是 TopicCard 复用）+ "+ 创建新主题"按钮卡 | V4 特有 |
| `/topic/new` | TopicNewView | 专门页面式新建主题（表单 + prompt 预览） | V4 特有 |
| `/topic/:id` | TopicView | 主题详情：紫色总图谱大宽条 + 紫色子图网格 + 底部 tabs | V4 特有 |
| `/topic/:id/insights` | TopicInsightsView | 主题洞察：实体/关系/文档/块 四列表 | V4 特有 |
| `/subtopics-overview` | SubTopicOverviewView | 子图总览：每个主题折叠/展开的商城式导航 | V4 特有 |
| `/sessions` | SessionHistoryView | 历史会话列表（首页统计点击进入） | V4 特有 |
| `/graph/:ws` | GraphView | V2.3 原版：vis-network 力导向图（Neo4j 标签视角） | V2.3 保留 |
| `/query` | QueryView | V2.3 原版：流式 SSE 问答（支持 `?topicId=xxx&from=topic`） | V2.3 保留 |
| `/doc` | DocView | 文档管理（按主题列文件 + 状态标签） | V2.3 保留 |
| `/doc/:id` | DocDetailView | 文档详情（块 / 实体 / 关系 三视图） | V2.3 保留 |

**hash 模式**（`#/topic/xxx`）—— 避免 nginx 反代 SPA 路由 404。

**V2 旧链接兼容**（[router.js#L106-L116](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/frontend/src/router.js#L106-L116)）：`/?ws=xxx` → `/graph/xxx`；`/?topic=xxx` → `/topic/xxx`。

---

## 三、用户操作全流程（示例）

### 「用户问 AI：杨贵妃最爱哪种荔枝」→ 按子主题提问

1. **浏览器** 在主题详情页 TopicView 点 "💬 AI 问答" 或在子图卡点 "子主题问答"
2. **QueryView** 接住 URL 参数 `?topicId=xxx&subTopicId=yyy`（非空时即"按子主题提问"）
3. **QueryView.sendQuery()**
   - `messages.push({role:'user', text:q})` —— 立即显示用户气泡
   - `await queryData(topicId, q, {mode:'rag', subTopicId})` 调 `/api/chat` 拿实体 + 引用（壳按 subTopicId 查 docId 集合做上下文过滤）
   - `streamRag(topicId, q, {mode:'rag', subTopicId}, onDelta)` 流式调 `/api/chat/stream`
   - onDelta 每收到一帧 SSE → 更新 ai 消息 text + 滚到底
4. **api/chat.js.streamRag()**
   - `fetch(POST /api/chat/stream?topicId=...&subTopicId=...)`
   - 通过 nginx 反代 → `easygraph-backend:11450/api/chat/stream`
   - 后端流式返回 → 前端用 `consumeSse()` async 迭代器按 `data:` 帧解析
5. **历史问答** 写 localStorage（最多 50 条）

### 「用户新建主题」

1. HomeView 点 "+ 创建新主题" → `/topic/new`
2. **TopicNewView** 表单（标题 / 描述 / 子图数量 / 重点实体 / 抽取风格）+ 实时 prompt 预览
3. 提交 → `POST /api/topics` → 后端占用锁 + LLM 拆子主题 + 写 prompt 文件（**不重启**）+ 返回 topic
4. 跳 `/topic/{id}` 主题详情页

### 「用户在 TopicView 点子图卡」

1. TopicView `goGraph(sub)` → `router.push('/graph/g01_people_literature')`（直接走 V2.3 路由）
2. **GraphView.onMounted** 接 `:ws` 参数 → 渲染 vis-network

### 「用户查文档详情」

1. DocView 点某文件行 → `router.push('/doc/' + fileId)`
2. **DocDetailView** 拉文件 + 块 + 实体 + 关系 → 渲染三视图

### 「用户查主题洞察」

1. TopicView 点 "实体/关系/文档/块" 数字块 → `router.push('/topic/' + id + '/insights')`
2. **TopicInsightsView** 调 `/api/topics/{id}/stats` + `/api/graph/entities` + `/api/docs` 等聚合

### 「用户查历史会话」

1. HomeView 点 "会话" 统计 → `router.push('/sessions')`
2. **SessionHistoryView** 拉 `/api/conversations` 列表

---

## 四、视图组件设计

### HomeView（EasyGraph 极简）

- 顶部极简 hero：标题"知识图谱问答" + 4 块统计（专题/子图/实体/关系）—— **HerosPanel** 渲染
- 主题卡片网格：每个主题一张 TopicCard，第 1 张用 SUB_COLOR['00']（深蓝 + "荔"图标）
- 最后一张卡是 "+ 创建新主题"（虚线边框 + 紫色"+"图标，点击跳 `/topic/new`）
- 屏幕 3 列 → 2 列 → 1 列自适应（1100px / 720px 断点）

### TopicView（V2 风格 + V4 增强）

- 顶部 header（深蓝渐变）：
  - [‹ 首页] 按钮 + 标题 + 描述 + 实体/关系/文档统计
  - 右上 N 个操作按钮：💬AI问答 / 🌐查看图谱 / 📊主题洞察 / ➕新建专题
- "总图谱"大宽条（紫色渐变）：点击 → GraphView（不带 ws → 显示全节点）
- "专题子图"标题 + 紫色子图网格（每张 TopicCard）：点击 → GraphView（带 ws 参数）
- 底部 tabs：上传文档（el-upload + ProgressSteps）+ 文件列表（el-table）

### TopicInsightsView（V4 新增）

- 四 Tab：实体 / 关系 / 文档 / 块
- URL `?subTopicId=xxx` 预选子图范围
- InsightListView 组件按 tab 复用

### SubTopicOverviewView（V4 新增）

- 跨主题的"子图商城"：每个主题一个折叠面板，展开列出其子图卡
- 适合"我有 5 个主题，想一次看所有子图"场景

### GraphView（V2.3 原版保留）

- 顶部条：[‹ 首页] + 标题 + 🔄刷新
- Tab 1："所有图谱"——workspace 表格 + 查看节点按钮
- Tab 2：节点 + 力导向图（左节点列表 + 右 vis-network）
- URL `:ws=g01_xxx` 触发 inspect

### QueryView（V2.3 原版保留）

- 顶部条：[‹ 首页] + 标题 + 主题下拉（默认第一个）+ 🔄刷新
- 左：问答历史（localStorage / 50 条）
- 右：聊天区（用户气泡 / AI 气泡 + 引用 + 命中实体）+ 输入框
- URL `?topicId=...&subTopicId=...&from=topic` 自动选主题 + 子主题范围

### DocView（V2.3 原版保留）

- 文档管理：按主题列文件 + 状态标签（pending/processing/extracted/failed）
- 点文件行 → DocDetailView

### DocDetailView（V2.3 原版保留）

- 文档详情：顶部文件元信息 + 底部三 Tab（块 / 实体 / 关系）
- 块 tab 用 ChunkList + ChunkPanel 渲染
- 实体 tab 用 EntityList + CiteHoverBubble 渲染
- 关系 tab 用 RelationGrid 渲染

### SessionHistoryView（V4 新增）

- 列表展示所有会话（按主题分组）
- 点会话行 → 跳 QueryView 加载该会话历史

---

## 五、状态共享（`composables/`）

- **`useCurrentTopic.js`**：所有视图共享"当前主题"状态（localStorage 持久化）
  - `topics.value` — 主题列表
  - `loading.value` — 列表是否正在拉
  - `currentTopicId.value` — 当前选中的 id
  - `refresh()` — 拉 `/api/topics`
  - `setCurrentTopic(id)` — 切换并写 localStorage
- **`useTopics.js`**：主题 CRUD wrapper（createTopic / listTopics / getTopic / deleteTopic / listSubTopics）
- **`useNeo4j.js`**：图谱 API wrapper，导出 `neo4jApi` 对象（`listWorkspaces / sampleEntities / debugEntities / searchEntities`）
- **`useLightragApi.js`**：barrel re-export（兼容老代码）
- **`api/chat.js`**：streamRag / queryData / streamLlm（SSE 解析）

> **注意**：原 V3 兼容层 `useConversations.js` 在 V4 已不必要，会话状态直接由后端 `/api/conversations` 管理；前端不再有该 composable。

---

## 六、与后端的请求协议

EasyGraph 前端**不直接调 LightRAG**，只通过 `/api/*`：

| 前端路径 | 后端端点 | 用途 |
| --- | --- | --- |
| `GET /api/topics` | TopicController.list() | 列主题 |
| `POST /api/topics` | TopicController.create() | 建主题（占用 + 写 prompt，不重启） |
| `GET /api/topics/{id}` | TopicController.getTopic() | 单主题详情 |
| `GET /api/topics/{id}/stats` | StatsController.stats() | 主题统计（Redis 缓存） |
| `GET /api/topics/{id}/sub_topics` | TopicController.listSubTopics() | 子主题列表 |
| `GET /api/files/{topicId}` | UploadController.listFiles() | 文件列表（含 status） |
| `POST /api/upload?topicId=...` | UploadController.upload() | 上传（占用时拒绝 + MinIO） |
| `POST /api/chat?topicId=...&subTopicId=...` | ChatController.doChat() | 同步问答（subTopicId 真起作用） |
| `POST /api/chat/stream?topicId=...&subTopicId=...` | ChatController.chatStream() | 流式问答（SSE） |
| `GET /api/conversations?topicId=xxx` | ConversationController.list() | 列主题的会话 |
| `POST /api/conversations` | ConversationController.createOrGet() | 拿/建会话（按 topicId+subTopicId） |
| `GET /api/graph/workspaces` | GraphController.listWorkspaces() | 列 workspace |
| `GET /api/graph/sample?label=...&limit=...` | GraphController.sampleGraph() | 节点 + 边（给 SVG/vis-network 画） |
| `GET /api/graph/entities?label=...&limit=...` | GraphController.entities() | 节点列表 |
| `GET /api/docs/search?q=...&topicId=...` | DocController.search() | 文档全文检索（ES 优先 / MySQL 兜底） |
| `GET /api/ingest/{trackId}` | UploadController.status() | 文件抽取进度 |
| `GET /api/chunks/{chunkId}/text` | ChunkController.getText() | 块原文（复用 DocController） |

---

## 七、V4 vs V2/V3 前端区别

| 维度 | V2/V3 | V4 |
| --- | --- | --- |
| 入口 | Vite dev server (5173) | nginx 静态 serve（prod compose 一键） |
| 端口 | 5173（vite） + 9621-9627（lightrag） | **只有 11800**（nginx） |
| 视图文件 | 5~6 个（V2.3 子集） | **10 个**（V2.3 4 个 + V4 特有 6 个） |
| 组件文件 | 8~9 个 | **14 个**（补全 DocInfoDialog / InsightListView / RelationGrid 等） |
| 状态管理 | localStorage 散落 | composables 集中（4 个文件） |
| 图渲染 | vis-network 重依赖 | 纯 SVG 自实现 + 可选 vis-network CDN |
| 首页 | V2 = "荔枝主页"（单主题子图网格） | V4 = 多主题切换墙 + 进入具体主题 |
| 主题详情 | V2 homeview = 子图网格 | V4 TopicView = V2 风格（总图谱 + 子图网格） |
| 子主题提问 | 无 | V4 新增：`subTopicId` URL 参数 + 壳 docId 集合过滤 |

---

## 八、改前端后发布（重要）

由于前端走 nginx 静态 serve，**改完 .vue 文件后必须重 build 镜像**：

```powershell
cd e:\Trae_coding\lightRAG_agent\lightrag-deploy\easygraph\frontend
docker build -t easygraph-lightrag-frontend:dev .
docker restart easygraph-frontend
```

Dockerfile 有缓存层（先拷 package.json 再装 npm 依赖），改代码不重装包，build 约 1-2 分钟。

> **不建议**绕开 nginx 走 vite dev server（5173），那样会有两个对外端口，违背"统一对外"原则。
> 开发期调试可单跑 `npm run dev` 看热更新，但**生产发布必须走 nginx 镜像**——这是 [PC-V4-START.bat](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/PC-V4-START.bat) 的设计前提。

---

## 九、逐行注释约定

- 所有 `.vue` 文件的 `<template>` / `<script setup>` / `<style scoped>` 都有完整中文注释
- 注释重点说明"为什么这么写 / 业务背景 / 设计选择"，不是简单翻译代码
- 改完某个文件后顺手加注释，不要批量回头补

---

## 十、待清理事项

> 这些是文档与代码状态不一致、但暂未动手修的小项，建议作为单独 PR 处理：

1. [utils/lightrag-config.js](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/frontend/src/utils/lightrag-config.js#L9-L13) 顶部仍写"同时跑 7 个 LightRAG 实例"——V2 旧注释，需改写为"通过 `lightrag.single-base-url` 走单实例"
2. [utils/text.js](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/frontend/src/utils/text.js) 在旧文档中被引用，但当前 `src/utils/` 目录中实际没有该文件——可能已删除但引用残留
3. `useConversations.js` 已无引用但旧文档中仍列出——已删除
4. [api/origin.js](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/frontend/src/api/origin.js) 和 [api/chunks.js](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/frontend/src/api/chunks.js) 标为 "EasyGraph no-op 兼容层"——但 EasyGraph 实际有 [ChunkController](file:///e:/Trae_coding/lightRAG_agent/lightrag-deploy/easygraph/backend/src/main/java/com/lightrag/v4/controller/ChunkController.java) 提供 `/api/chunks/{id}/text`，chunks.js 或许可"复活"作 wrapper
