# 前端解读 —— 目录结构 + 用户操作全流程

> **目标**：让你看到 `.vue` 文件时一眼能认"这是哪一层"，并跟着一个用户的真实操作走一遍请求链路。

---

## 一、目录全景

```
lightrag-v4/frontend/
├── package.json                  ← 依赖 + npm scripts
├── vite.config.js                ← Vite 配置（dev server + /api proxy）
├── index.html                    ← 入口 HTML（含 <div id="app">）
└── src/
    ├── main.js                   ← 启动器：createApp + 装 ElementPlus + 装 router
    ├── router.js                 ← 路由表（path → 哪个 view 组件）
    ├── App.vue                    ← 根组件：顶部栏 + <router-view/>
    │
    ├── api/                       ← "和后端说话"的统一出口
    │   ├── chat.js                ← 调 /api/chat 与 /api/chat/stream（SSE 解析）
    │   ├── chunks.js              ← V4 占位（V3 时调 /api/chunk 拿 Qdrant 数据）
    │   └── origin.js              ← V4 占位（V3 时拼 /kb/ 静态 URL）
    │
    ├── composables/               ← "跨组件共享状态 + 通用 API 客户端"
    │   ├── useTopics.js           ← 主题 CRUD（调 /api/topics 系列）
    │   ├── useCurrentTopic.js     ← 全局单例：当前主题 + 它的 sub_topics
    │   ├── useNeo4j.js            ← 图谱 API 客户端（workspaces / entities）
    │   ├── useConversations.js    ← V3 留的 localStorage 会话历史（V4 不真用）
    │   └── useLightragApi.js      ← V3 barrel re-export（保持兼容）
    │
    ├── components/                ← 可复用小组件（V3 留的，V4 大多没直接用）
    │   ├── AttrTable.vue / ChunkPanel.vue / CiteHoverBubble.vue
    │   ├── HistoryDrawer.vue / ProgressSteps.vue
    │   ├── SectionHead.vue / TypeLegend.vue
    │   └── WorkspaceBadge.vue / WorkspaceSelect.vue
    │
    ├── views/                     ← 路由 → 视图（一页 = 一个 .vue）
    │   ├── HomeView.vue           ← /             主题列表 + 新建
    │   ├── TopicView.vue          ← /topic/:id    单主题 4 tab
    │   ├── QueryView.vue          ← /query?topicId 流式聊天（备用）
    │   ├── GraphView.vue          ← /graph         Neo4j 浏览
    │   ├── InitView.vue           ← /init          V4 占位（跳首页）
    │   ├── SettingsView.vue       ← /settings      系统状态
    │   └── DocView.vue            ← /doc           V4 占位（待补）
    │
    ├── utils/                     ← 工具函数
    │   ├── lightrag-config.js     ← API_BASE 常量 + apiJson() 通用 fetch
    │   ├── ndjsonStream.js        ← V3 留的 NDJSON 解析（V4 用 SSE 替代）
    │   ├── markdown.js            ← V3 留的 markdown 渲染
    │   └── text.js                ← V3 留的文本工具
    │
    └── styles/
        └── main.css               ← 全局 CSS 变量、scrollbar 样式
```

---

## 二、每个目录/文件的"作用一句话"

### 1. `main.js` —— **整个 SPA 启动器**

```js
const app = createApp(App);       // 用根组件造一个 Vue app
app.use(router);                    // 装路由
app.use(ElementPlus, { zIndex: 3000 });  // 装 UI 库
app.mount('#app');                  // 渲染到 <div id="app">
```

### 2. `router.js` —— **URL 路径 → 视图组件的映射表**

```js
{ path: '/',          component: HomeView }
{ path: '/topic/:id', component: TopicView }
{ path: '/graph',     component: GraphView }
{ path: '/settings',  component: SettingsView }
```

URL 变化时，vue-router 自动卸载/挂载对应的 view 组件。

### 3. `App.vue` —— **根组件：永远在外壳**

结构固定（所有路由都共享）：
```
<header>  ← 品牌 + 当前主题下拉 + 跳转按钮
<main>    ← <router-view />  ← vue-router 在这渲染当前 view
```

### 4. `api/` —— **"和后端说话"的 HTTP 客户端层**

业务组件**不直接** fetch，统一调这里。理由：
- 改 baseUrl 只动一个文件
- 统一错误处理（throw + log）
- 改请求协议（JSON→SSE）只动一个文件

### 5. `composables/` —— **共享状态 + 通用客户端**

Vue 3 的 composable 模式 = 任何 .js 文件导出的 ref / function。
- `useTopics.js`：CRUD 函数（listTopics / createTopic / ...）
- `useCurrentTopic.js`：**单例**。所有视图 import 同一份 ref（topics / currentTopic / currentSubs）。用户切主题、点首页，所有视图都自动更新。
- `useNeo4j.js`：图谱 API 客户端（listWorkspaces / sampleEntities）

### 6. `views/` —— **路由 → 一页 = 一个 .vue**

每个 .vue 是"路由级"组件：一个文件管一个 URL。

| view | 路由 | 用户进来做什么 |
|---|---|---|
| HomeView | / | 看主题列表；点"新建" |
| TopicView | /topic/:id | 看子主题；起容器；上传；聊天；看图谱 |
| QueryView | /query | 备用流式聊天（V4 主要在 TopicView 里用） |
| GraphView | /graph | 列 Neo4j workspace + 采样实体 |
| SettingsView | /settings | 看系统状态 |
| InitView / DocView | /init / /doc | V4 占位（V3 拆出来的功能已合并到首页） |

### 7. `utils/` —— **杂项工具**

- `lightrag-config.js`：API_BASE + 通用 fetch 包装 `apiJson()`
- `ndjsonStream.js` / `markdown.js` / `text.js`：V3 残留的辅助函数，V4 大多不用但保留 import 不报错

### 8. `components/` —— **可复用小组件库**

V3 留下的（AttrTable / ChunkPanel / CiteHoverBubble / HistoryDrawer / ProgressSteps / SectionHead / TypeLegend / WorkspaceBadge / WorkspaceSelect）。V4 暂未直接使用，但代码留着，将来可拆 TopicView 的长模板时复用。

### 9. `styles/main.css` —— **全局样式**

CSS 变量（品牌色）、scrollbar 微调。

---

## 三、用户操作 → 请求 → 后端 → 响应 全流程

### 场景 1：用户**新建主题**

```
┌──────────────────────────────────────────────────────────────┐
│  浏览器（HomeView.vue）                                       │
│  用户点"新建主题" → 弹出 el-dialog                              │
│  填表 → 点"创建"                                                │
└─────────────────┬────────────────────────────────────────────┘
                  │ createTopic() —— 调 composables/useTopics.js
                  ▼
┌──────────────────────────────────────────────────────────────┐
│  api/chat.js... 不直接用这个！                                 │
│  用的是 composables/useTopics.js: createTopic(body)            │
│  fetch('/api/topics', { method: 'POST', body: ... })          │
└─────────────────┬────────────────────────────────────────────┘
                  │ HTTP POST
                  ▼
┌──────────────────────────────────────────────────────────────┐
│  Vite dev proxy（vite.config.js）                              │
│  /api/* → http://127.0.0.1:11450                              │
└─────────────────┬────────────────────────────────────────────┘
                  │ 转发
                  ▼
┌──────────────────────────────────────────────────────────────┐
│  Spring Boot（后端 11450）                                     │
│  controller/TopicController.java: @PostMapping create()        │
│    → service/topic/TopicService.java: create()                 │
│       → topicMapper.insert(t)                                 │
│       → llmClient.splitSubTopics(...)                          │
│         （调硅基流动 LLM）                                      │
│       → subTopicMapper.insert(st) ...                          │
│    → 返 {ok, topic, sub_topics}                                │
└─────────────────┬────────────────────────────────────────────┘
                  │ JSON 响应
                  ▼
┌──────────────────────────────────────────────────────────────┐
│  useTopics.js createTopic() 返回                              │
│  HomeView 拿到 → ElMessage.success()                          │
│  refresh() 重新拉主题列表                                     │
│  → topics 数组更新 → 模板自动重渲染（v-for 把新卡片加上去）   │
└──────────────────────────────────────────────────────────────┘
```

**关键文件**（按处理顺序）：
- `views/HomeView.vue`（UI 触发）
- `composables/useTopics.js`（HTTP 调用）
- 后端 `TopicController.java`（接收）
- 后端 `TopicService.java`（业务）
- 后端 `LlmClient.java`（调 LLM）
- 后端 `SubTopicMapper.java`（写表）

### 场景 2：用户**进入主题，点"上传"**

```
┌──────────────────────────────────────────────────────────────┐
│  views/TopicView.vue （路由 /topic/:id）                       │
│  onMounted → reload() → fetch /api/topics/{id} 拉主题+子主题  │
│  用户点"上传文件" tab → 选文件                                │
│  el-upload :http-request="uploadFile"                          │
│  uploadFile() 调 fetch POST /api/upload?topicId=...            │
└─────────────────┬────────────────────────────────────────────┘
                  │ HTTP POST multipart
                  ▼
┌──────────────────────────────────────────────────────────────┐
│  后端 controller/UploadController.java: @PostMapping /api/upload│
│    拿 MultipartFile                                              │
│    tracker.newTrackId() + tracker.init(...)                   │
│    ingestService.runAsync(trackId, topicId, file, content)   │
│      → @Async 立刻返（不让 HTTP 阻塞）                        │
│    HTTP 立刻返 {trackIds: [...]}                              │
└──────────────────────────────────────────────────────────────┘
                  │
                  │ 浏览器收到 trackId
                  ▼
┌──────────────────────────────────────────────────────────────┐
│  浏览器（TopicView.vue）                                       │
│  tracks.push({trackId, filename, stage:'init', progress:0})  │
│  pollTrack(trackId) → 每 2s 调 GET /api/ingest/{trackId}     │
│  进度条更新                                                     │
└─────────────────┬────────────────────────────────────────────┘
                  │ 轮询
                  ▼
┌──────────────────────────────────────────────────────────────┐
│  后端 controller/UploadController.java: @GetMapping /api/ingest/{id}│
│    tracker.get(trackId) → 内存快照                            │
│  返 {stage, progress, events[]}                                │
└─────────────────┬────────────────────────────────────────────┘
                  │
                  ▼ 浏览器进度条更新
┌──────────────────────────────────────────────────────────────┐
│  （另开线程）                                                   │
│  service/ingest/IngestService.java: runAsync 跑：             │
│    1. topicMapper.selectById(topicId)                          │
│    2. subTopicMapper.selectByTopicId(...)                      │
│    3. llmClient.classifySubTopic(...)                          │
│    4. lightRagClient.uploadFile(label, content)                 │
│    5. subTopicMapper.updateById(st)  // status='extracted'    │
│    6. tracker.stage(trackId, 'done', 100, ...)                 │
└──────────────────────────────────────────────────────────────┘
```

### 场景 3：用户**在聊天 tab 发问**

```
┌──────────────────────────────────────────────────────────────┐
│  views/TopicView.vue 聊天 tab                                 │
│  用户输入问题 → Ctrl+Enter → send()                          │
│  streamRag(topicId, query, {mode}, onDelta)                    │
│  ↑ api/chat.js: streamRag                                    │
└─────────────────┬────────────────────────────────────────────┘
                  │ fetch POST /api/chat/stream?topicId=...&subTopicId=...
                  │ produces: text/event-stream
                  ▼
┌──────────────────────────────────────────────────────────────┐
│  后端 controller/ChatController.java: @PostMapping /chat/stream │
│    解析 topicId / subTopicId                                   │
│    resolveTarget() 找到 LightRAG label                        │
│    llmClient.chat(...) 或 lightRagClient.queryStream(label, q)│
│    → Flux<Map> emit 帧（SSE data: 行）                         │
└─────────────────┬────────────────────────────────────────────┘
                  │ SSE 流
                  ▼
┌──────────────────────────────────────────────────────────────┐
│  api/chat.js 的 streamRag                                     │
│    for await (const frame of consumeSse(res))                 │
│    每收到一帧就 onDelta(delta, full)                          │
│    aiMsg.text = full                                           │
│  Vue 自动重新渲染（ref 改了）                                   │
│  聊天框出现打字机效果                                          │
└──────────────────────────────────────────────────────────────┘
```

---

## 四、跨组件共享状态：composables 模式

V4 的"当前主题"需要在 4 个地方同步（顶部下拉、HomeView 卡片、TopicView 内容、App.vue 标题）。
**不能每个组件各 fetch 一次**。用 composable 单例：

```js
// composables/useCurrentTopic.js
const topics = ref([]);          // ← 模块级 ref，整个应用只有这一份
const currentTopicId = ref(...);
const currentTopic = ref(null);
const currentSubs = ref([]);

export { topics, currentTopicId, currentTopic, currentSubs, refresh, setCurrentTopic };
```

任何 .vue 里 `import { topics } from '...useCurrentTopic.js'` 拿到的都是同一份。
**这就是 Vue 3 版本的"全局 store"**（比 Pinia / Vuex 轻得多）。

---

## 五、代理（很重要的一行）

`vite.config.js` 里：

```js
proxy: {
  '/api': {
    target: 'http://127.0.0.1:11450',
    changeOrigin: true,
  },
}
```

**作用**：浏览器请求 `/api/*` 时，Vite 拦截并转发到 Spring Boot。
**好处**：
1. 浏览器不会触发 CORS（跨源）错误
2. 前端代码用相对路径 `/api`，不用写绝对地址
3. 后端不用配 CORS allow-origin

生产时这条 proxy 改成 nginx 反代（见 `lightrag-v4/v4-nginx.conf`，结构一样）。

---

## 六、Vue 3 新人 5 个最关键概念

| 概念 | 一句话 | 文件里出现的形态 |
|---|---|---|
| `<script setup>` | 组合式 API 语法糖，所有 import / function 写顶层 | 每个 .vue |
| `ref(initialValue)` | 响应式对象。改 `.value` 触发模板更新 | `const x = ref([])` |
| `reactive({...})` | 响应式对象本身（无 .value 前缀） | 不在 V4 用 |
| `v-model` | 双向绑定。`<el-input v-model="x">` 等同 `:value` + `@input` | 表单类 |
| `v-for / :key` | 列表渲染 + 唯一键 | `v-for="t in topics" :key="t.id"` |
| `<template #default="{row}">` | el-table-column 的作用域插槽 | el-table 用 |
| `onMounted` | 组件挂载完跑一次 | 各 view 拉数据 |
| `onBeforeUnmount` | 组件卸载前跑一次 | 清理 setInterval |
| `watch(() => route.params.id, ...)` | 监听路由参数变化 | TopicView |
| `nextTick` | DOM 更新完之后再跑 | 聊天滚到底部 |

---

## 七、几件"放在眼里"的事

1. **Vite 5173 / Spring 11450 都要在跑** — 浏览器先打 5173，Vite 自动 proxy 到 11450。
2. **不要在 view 里直接 fetch** — 走 `api/` 或 `composables/`，便于切换协议 / 改 baseUrl。
3. **ref 是单例** — 改 `useCurrentTopic.js` 里的 ref 一次，所有 import 它的视图都更新。
4. **localStorage 持久化"当前主题 id"** — `composables/useCurrentTopic.js` 里的 `getCurrentTopicId` / `setCurrentTopicId`。
5. **不要急着删 `composables/useConversations.js`** — 它是 V3 的 localStorage 会话历史，V4 暂时不依赖但 import 路径保留以防外部引用。
