# 前端解读 —— V4 单页路由结构（HomeView + TopicView + GraphView + QueryView）

> **目标**：让你看到 `.vue` 文件时一眼能认"这是哪一层"，并跟着一个用户的真实操作走一遍请求链路。

V4 前端是 Vue 3 + Element Plus + Vue Router 单页应用。
**唯一对外端口：11800**（v4-frontend 容器的 80 端口）。
构建产物由 nginx 直接 serve，所有 `/api/*` 反代到 v4-backend:11450。

**最新设计（V4 重构版）**：
- 首页（HomeView）极简化——只展示主题卡片墙 + "+ 创建新主题"按钮卡
- 主题详情（TopicView）按 V2 风格——紫色"总图谱"大宽条 + 紫色子图网格
- 点总图/子图 → 跳 GraphView（带 label 参数）
- 点 AI 问答 → 跳 QueryView（带 topicId 参数）

---

## 一、目录全景

```
lightrag-v4/frontend/
├── package.json                  # 依赖 + npm scripts
├── vite.config.js                # Vite 配置（dev 用，prod 不需要）
├── index.html                    # 入口 HTML（含 <div id="app">）
├── Dockerfile                    # 多阶段：node build → nginx serve
├── nginx.conf                    # nginx 配置（静态 + /api/* 反代）
└── src/
    ├── main.js                   # 启动器：createApp + 装 ElementPlus + 装 router
    ├── router.js                 # 路由表（path → 哪个 view 组件）
    ├── App.vue                   # 根组件：顶部栏 + <router-view/>
    │
    ├── api/                       # "和后端说话"的统一出口
    │   ├── chat.js                # 调 /api/chat 与 /api/chat/stream（SSE 解析）
    │   ├── chunks.js              # 文档片段辅助（V4 no-op 兼容层）
    │   └── origin.js              # 原文 URL 工具（V4 no-op 兼容层）
    │
    ├── composables/               # 共享逻辑（ref + 函数；module-scope = 单例）
    │   ├── useCurrentTopic.js     # 全局当前主题（localStorage 持久化）
    │   ├── useTopics.js           # 主题 CRUD wrapper
    │   ├── useConversations.js    # AI 问答会话（V3 兼容层）
    │   ├── useNeo4j.js            # 图谱 API wrapper（listWorkspaces / sampleEntities / searchEntities）
    │   └── useLightragApi.js      # barrel re-export（兼容老代码）
    │
    ├── components/                # 可复用 Vue 组件（11 个）
    │   ├── SubTopicCard.vue       # ★ V4 新增：紫色横向长方形子图卡（HomeView + TopicView 复用）
    │   ├── AttrTable.vue          # 属性表
    │   ├── ChunkPanel.vue         # 文档片段面板
    │   ├── CiteHoverBubble.vue    # 引用悬浮气泡
    │   ├── GraphCanvas.vue        # ★ V4 新增：纯 SVG 力导向图组件
    │   ├── HistoryDrawer.vue      # 历史问答抽屉
    │   ├── ProgressSteps.vue      # 抽取进度步骤条
    │   ├── SectionHead.vue        # 段落标题
    │   ├── TypeLegend.vue         # 实体类型图例
    │   ├── WorkspaceBadge.vue     # workspace 角标
    │   └── WorkspaceSelect.vue    # workspace 选择器
    │
    ├── views/                     # 路由页面（核心 6 个）
    │   ├── HomeView.vue           # ★ V4 简化：主题卡片墙（hero + 主题网格 + "+创建新主题"卡）
    │   ├── TopicView.vue          # ★ V4 V2 风格：紫色总图谱大宽条 + 紫色子图网格 + 底部上传/文件 tab
    │   ├── TopicNewView.vue       # 专门页面式"新建主题"（表单 + 实时 prompt 预览）
    │   ├── GraphView.vue          # V2 原版：vis-network 力导向图（CDN 引入，无需 npm install）
    │   ├── QueryView.vue          # V2 原版：流式 SSE 问答 + localStorage 历史
    │   └── DocView.vue            # 文档管理（topic_file 列表 + 状态标签）
    │
    ├── styles/main.css            # 全局样式（CSS 变量 + Element Plus 主题微调）
    └── utils/                     # 工具
        ├── lightrag-config.js     # API_BASE + apiJson 通用 fetch
        ├── markdown.js            # 迷你 Markdown 渲染（mdToHtml / waitingHtml）
        ├── ndjsonStream.js        # NDJSON 流式解析（V3 兼容）
        └── text.js                # 文本工具（splitSep 按多来源分隔符切）
```

---

## 二、路由表（`src/router.js`）

| 路径 | 视图 | 用途 |
| --- | --- | --- |
| `/` | HomeView | ★ V4 极简：主题卡片墙（每张是 SubTopicCard 复用）+ "+ 创建新主题"按钮卡 |
| `/topic/new` | TopicNewView | 专门页面式新建主题（表单 + prompt 预览） |
| `/topic/:id` | TopicView | ★ V2 风格：紫色总图谱大宽条 + 紫色子图网格 + 底部上传/文件 tab |
| `/graph` | GraphView | V2 原版：vis-network 力导向图（支持 `?label=g01_xxx&from=topic`） |
| `/query` | QueryView | V2 原版：流式 SSE 问答（支持 `?topicId=xxx&from=topic`） |
| `/doc` | DocView | 文档管理（按主题列文件 + 状态标签） |

**hash 模式**（`#/topic/xxx`）—— 避免 nginx 反代 SPA 路由 404。

---

## 三、用户操作全流程（示例）

### 「用户问 AI：杨贵妃最爱哪种荔枝」

1. **浏览器** 在 `/query` 页（默认示范主题）输入问题，按 Ctrl+Enter
2. **QueryView.sendQuery()**
   - `messages.push({role:'user', text:q})` —— 立即显示用户气泡
   - `await queryData(topicId, q, {mode:'rag'})` 调 `/api/chat` 拿实体 + 引用
   - `streamRag(topicId, q, {mode:'rag'}, onDelta)` 流式调 `/api/chat/stream`
   - onDelta 每收到一帧 SSE → 更新 ai 消息 text + 滚到底
3. **api/chat.js.streamRag()**
   - `fetch(POST /api/chat/stream?topicId=...)`
   - 通过 nginx 反代 → `v4-backend:11450/api/chat/stream`
   - 后端流式返回 → 前端用 `consumeSse()` async 迭代器按 `data:` 帧解析
4. **历史问答** 写 localStorage（最多 50 条）

### 「用户新建主题」

1. HomeView 点 "+ 创建新主题" → `/topic/new`
2. **TopicNewView** 表单（标题 / 描述 / 子图数量 / 重点实体 / 抽取风格）+ 实时 prompt 预览
3. 提交 → `POST /api/topics` → 后端占用锁 + LLM 拆子主题 + 写 prompt + 返回 topic
4. 跳 `/topic/{id}?tab=overview`（实际不消费 tab，新版 TopicView 默认 overview）

### 「用户在 TopicView 点子图卡」

1. TopicView `goGraph(sub)` → `router.push('/graph?topicId=xxx&label=g01_xxx&from=topic')`
2. **GraphView.onMounted** 检测 URL `?label` → 自动 `inspect(label)` 切到节点详情 Tab + 渲染 vis-network

---

## 四、视图组件设计

### HomeView（★ V4 简化）

- 顶部极简 hero：标题"知识图谱问答" + 4 块统计（专题/子图/实体/关系）
- 主题卡片网格：每个主题一张 SubTopicCard，第 1 张用 SUB_COLOR['00']（深蓝 + "荔"图标）
- 最后一张卡是 "+ 创建新主题"（虚线边框 + 紫色"+"图标，点击跳 `/topic/new`）
- 屏幕 3 列 → 2 列 → 1 列自适应（1100px / 720px 断点）

### TopicView（★ V2 风格）

- 顶部 header（深蓝渐变）：
  - [‹ 首页] 按钮 + 标题 + 描述 + 实体/关系/文档统计
  - 右上 3 个操作按钮：💬AI问答 / 🌐查看图谱 / ➕新建专题
- "总图谱"大宽条（紫色渐变）：点击 → GraphView（不带 label → 显示全节点）
- "专题子图"标题 + 紫色子图网格（每张 SubTopicCard）：点击 → GraphView（带 label 参数）
- 底部 tabs：上传文档（el-upload + 进度列表）+ 文件列表（el-table）

### GraphView（V2 原版）

- 顶部条：[‹ 首页] + 标题 + 🔄刷新
- Tab 1："所有图谱"——workspace 表格 + 查看节点按钮
- Tab 2：节点 + 力导向图（左节点列表 + 右 vis-network）
- URL `?label=...&from=topic` 自动触发 inspect

### QueryView（V2 原版）

- 顶部条：[‹ 首页] + 标题 + 主题下拉（默认第一个）+ 🔄刷新
- 左：问答历史（localStorage / 50 条）
- 右：聊天区（用户气泡 / AI 气泡 + 引用 + 命中实体）+ 输入框
- URL `?topicId=...&from=topic` 自动选中该主题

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
- **`api/chat.js`**：streamRag / queryData / streamLlm（SSE 解析）
- **`api/origin.js`**：V3 兼容层（kbUrl / originUrl / baseKey / isBrowserOpenable — V4 都返 no-op）

---

## 六、与后端的请求协议

V4 前端**不直接调 LightRAG**，只通过 `/api/*`：

| 前端路径 | 后端端点 | 用途 |
| --- | --- | --- |
| `GET /api/topics` | TopicController.list() | 列主题 |
| `POST /api/topics` | TopicController.create() | 建主题（占用 + prompt + 重启） |
| `GET /api/topics/{id}` | TopicController.getTopic() | 单主题详情 |
| `GET /api/topics/{id}/stats` | StatsController.stats() | 主题统计（Redis 缓存） |
| `GET /api/topics/{id}/sub_topics` | TopicController.listSubTopics() | 子主题列表 |
| `GET /api/files/{topicId}` | UploadController.listFiles() | 文件列表（含 status） |
| `POST /api/upload?topicId=...` | UploadController.upload() | 上传（占用时拒绝 + MinIO） |
| `POST /api/chat` | ChatController.doChat() | 同步问答 |
| `POST /api/chat/stream` | ChatController.chatStream() | 流式问答（SSE） |
| `GET /api/graph/workspaces` | GraphController.listWorkspaces() | 列 workspace |
| `GET /api/graph/sample?label=...&limit=...` | GraphController.sampleGraph() | 节点 + 边（给 SVG/vis-network 画） |
| `GET /api/graph/entities?label=...&limit=...` | GraphController.entities() | 节点列表 |
| `GET /api/ingest/{trackId}` | UploadController.status() | 文件抽取进度 |

---

## 七、V4 vs V2/V3 前端区别

| 维度 | V2/V3 | V4 |
| --- | --- | --- |
| 入口 | Vite dev server (5173) | nginx 静态 serve（prod） |
| 端口 | 5173（vite） + 9621-9627（lightrag） | **只有 11800**（nginx） |
| 视图文件 | 10+ 个（含 InitView/GraphView/QueryView/DocView/SettingsView） | 6 个（精简） |
| 状态管理 | Vuex 或 localStorage | 全部用 composables（共享 ref） |
| 图渲染 | vis-network 重依赖 | 纯 SVG 自实现 + 可选 vis-network CDN |
| 首页 | V2 = "荔枝主页"（单主题子图网格） | V4 = 多主题切换墙 + 进入具体主题 |
| 主题详情 | V2 homeview = 子图网格 | V4 TopicView = V2 风格（总图谱 + 子图网格） |

---

## 八、改前端后发布（重要）

由于前端走 nginx 静态 serve，**改完 .vue 文件后必须重 build 镜像**：

```powershell
cd e:\Trae_coding\lightRAG_agent\lightrag-deploy\lightrag-v4\frontend
docker build -t v4-lightrag-frontend:dev .
docker restart v4-frontend
```

Dockerfile 有缓存层（先拷 package.json 再装 npm 依赖），改代码不重装包，build 约 1-2 分钟。

> **不建议**绕开 nginx 走 vite dev server（5173），那样会有两个对外端口，违背"统一对外"原则。

---

## 九、逐行注释约定

- 所有 `.vue` 文件的 `<template>` / `<script setup>` / `<style scoped>` 都有完整中文注释
- 注释重点说明"为什么这么写 / 业务背景 / 设计选择"，不是简单翻译代码
- 改完某个文件后顺手加注释，不要批量回头补