/* ============================================================
 * Vue Router 路由表（hash 模式）
 * ------------------------------------------------------------
 * 业务说明：
 *   本文件是 EasyGraph 前端"路由表"。浏览器地址栏里 hash 段（# 后面的内容）
 *   变化时，vue-router 会根据下方的 routes 配置，把对应的 Vue 组件
 *   渲染到 App.vue 的 <router-view /> 里。
 *
 * 路由表：
 *   基本功能（独立页面）：
 *     /                  → HomeView        EasyGraph 主题选择墙（多主题卡片 + "+ 创建新主题"按钮）
 *     /graph/:ws         → GraphView       原版图谱（vis-network 力导向）
 *     /query             → QueryView       问答页（顶部蓝 bar + 左侧历史抽屉 + 右侧子图分栏）
 *     /query/chat        → 重定向到 /query （旧地址兼容）
 *     /doc               → DocView         文档管理
 *     /doc/:id           → DocDetailView   单文档详情
 *     /parser/capability → ParserCapabilityView 解析引擎能力矩阵（后缀白名单 + 引擎矩阵）
 *     /topic/new         → TopicNewView    专门页面式"新建主题"（表单 + prompt 预览）
 *     /topic/:id         → TopicView       主题详情（紫色总图谱 + 子图网格 + 底部 tabs）
 *     /topic/:id/insights→ TopicInsightsView 主题洞察（实体/关系/文档/块）
 *     /subtopics-overview→ SubTopicOverviewView 子图总览
 *
 *   日志中心（LogsLayout 侧边导航 + 子路由，全部"查询/观测"类页面都在这里）：
 *     /logs              → LogsHomeView      总览（两个关键时间统计 + 入口）
 *     /logs/extract      → LogsExtractView   抽取时间
 *     /logs/qa           → LogsQaView        AI 提问时间
 *     /logs/pipeline     → PipelineView      管线监控
 *     /logs/runtime      → AdminLogsView     运行台账
 *     /logs/trace        → ChunkTraceView    请求追溯（?rid=xxx）
 *     /logs/stats        → AdminStatsView    汇总统计
 *     /logs/sessions     → SessionHistoryView 历史会话
 *
 *   旧地址重定向（老书签不 404）：
 *     /admin/logs        → /logs/runtime
 *     /admin/stats       → /logs/stats
 *     /admin/pipeline    → /logs/pipeline
 *     /admin/chunk-trace → /logs/trace
 *     /sessions          → /logs/sessions
 *
 * 兼容旧链接：?ws=gxx_... 自动重定向到 /graph/gxx_...
 *
 * 为什么用 hash 模式（createWebHashHistory）而不是 history 模式？
 *   - hash 模式 URL 形如 /#/topic/xxx，刷新页面 / 直接打开子页面时，
 *     请求始终落到 index.html 上，不需要 nginx 配置 try_files，避免 404。
 *   - Vite dev / 生产 nginx 都不需要特别设置 → 一致性最佳。
 *   - 代价是 URL 里有个 #，但图谱类内部工具不在乎 URL 美观。
 * ============================================================ */

// 从 vue-router 引入两个工具函数：
//   createRouter          —— 创建一个路由实例
//   createWebHashHistory  —— 告诉路由使用"hash 模式"的 history（URL 不需服务端配合）
import { createRouter, createWebHashHistory } from 'vue-router';

// 路由会用到的页面组件。
// 注意：这里的路径必须用相对路径（或 @ 别名），因为路由配置由 vite 在运行时加载。
import HomeView from './views/home/HomeView.vue';
// 原版图谱页：vis-network 力导向图，按 :ws 拉取某个方向的实体关系
import GraphView from './views/graph/GraphView.vue';
// 原版问答页：单栏问答 + SSE 流式输出，workspace 从 query 读
import QueryView from './views/query/QueryView.vue';
// 文档管理页：文档列表 + 上传/删除入口
import DocView from './views/doc/DocView.vue';
// 单文档详情页：展示该文档切出的块、实体、关系
import DocDetailView from './views/doc/DocDetailView.vue';
// 解析引擎能力矩阵页：后缀白名单 + 各引擎支持的后缀（数据后端从 LightRAG 实时拉）
import ParserCapabilityView from './views/doc/ParserCapabilityView.vue';
// 主题详情页：紫色总图谱 + 子图网格 + 底部 tabs
import TopicView from './views/topic/TopicView.vue';
// 新建主题页：表单 + prompt 预览，单独成页便于填长内容
import TopicNewView from './views/topic/TopicNewView.vue';
// 主题洞察页：实体/关系/文档/块四张列表，支持按子图筛选
import TopicInsightsView from './views/topic/TopicInsightsView.vue';
// 日志中心布局组件：左侧导航 + 右侧子页面容器，所有 /logs/* 共用
import LogsLayout from './components/layout/LogsLayout.vue';

// 创建路由实例。
// createRouter 接收一个配置对象：
//   - history：决定 URL 怎么"看起来"。这里指定 hash 模式（#/xxx）。
//   - routes ：路由表。每条路由描述"path 匹配 → 渲染哪个 component"。
// 整个应用只创建这一个路由实例，main.js 里通过 app.use(router) 安装
const router = createRouter({
    // 使用 hash 模式：URL 形如 /#/topic/xxx，刷新子页面时服务端只会收到 index.html 请求
    history: createWebHashHistory(),
    // 路由表数组：每条路由描述 路径 → 组件 的映射，vue-router 按注册顺序与精确度匹配
    routes: [
        // 根路径 /：直接显示 HomeView（EasyGraph 多主题选择墙）。
        { path: '/', name: 'home', component: HomeView },

        /* ----------------------------------------------------------
         * 保留路由（不删）
         * ---------------------------------------------------------- */

        // /graph/:ws —— 进入某个 workspace 的图谱视图。
        //   :ws 是 Neo4j label（如 /graph/g00_master_all → ws="g00_master_all"）
        //   props 把 params.ws 透传给 GraphView 的 prop（名为 ws0）。
        { path: '/graph/:ws', name: 'graph', component: GraphView,
          // props 函数把路径参数转成组件 prop（ws0），GraphView 内部不用自己读 route
          props: (route) => ({ ws0: route.params.ws }) },

        // /query：问答页。QueryView 内部读 ?ws=xxx。
        // 用 query 而不是路径段传 workspace，便于在同一页面内切换主题而不触发路由重建
        //
        // 布局说明（用户 2026-10-29 明确要求恢复到这一版设计）：
        //   顶部渐变蓝 bar（品牌 + 首页 + 图谱视图 + 新建对话 + 历史按钮
        //   + 主题下拉 + 图谱下拉 + 模式选择 + 生成参数）
        //   左侧可折叠的历史对话抽屉（HistoryDrawer，汉堡按钮开合）
        //   右侧 el-splitter 分栏：左边聊天流，右边"走过的子图"占半屏
        { path: '/query', name: 'query', component: QueryView },
        // /query/chat：曾用 QueryViewChat（chip 多选主题 + 右侧证据子图），
        // 与用户要的"下拉框选主体 + 左侧历史抽屉"设计不符。
        // 现在统一走 /query，这里保留一条重定向，老书签不会 404。
        { path: '/query/chat', redirect: (to) => ({ path: '/query', query: to.query }) },

        /* ----------------------------------------------------------
         * 日志中心（父路由 + 侧边导航布局）
         * ------------------------------------------------------------
         * 用户需求原文：
         *   "首页进入一个日志导航页，然后全部除了基本功能的各种信息查询页，
         *    都在这里面能查到，如管道、日志等。"
         *
         * 以前日志/观测类页面散落在 4 套前缀下，入口分散、用户记不住位置。
         * 现在统一收敛到 /logs 父路由下，由 LogsLayout 提供侧边导航：
         *
         *   /logs             总览（两个关键时间的统计入口）
         *   /logs/extract     抽取时间（上传 → 抽取完成，两时间戳 + 耗时）
         *   /logs/qa          AI 提问时间（提问时刻 + 问答全文 + 检索命中）
         *   /logs/pipeline    管线监控（队列积压 + 每条任务卡在哪一步）
         *   /logs/runtime     运行台账（Java + Python 服务日志集中查询）
         *   /logs/trace       请求追溯（按 requestId 串一次完整调用）
         *   /logs/stats       汇总统计（按 module + event 分组聚合）
         *   /logs/sessions    历史会话（会话列表 + 消息回放）
         *
         * 子路由都在同一页签内切换，不新开窗口，保持"在日志里"的连续感。
         * ---------------------------------------------------------- */
        // 日志中心父路由：本身不渲染独立页面，只作为壳把子页面装进 LogsLayout
        {
            // 父路径 /logs，下面 children 里的 path 都相对它拼接
            path: '/logs',
            // 布局组件：左侧导航 + 右侧内容区；切子路由时左侧导航不会重建、滚动位置保持
            component: LogsLayout,
            // 子路由表：path 为空串表示 /logs 本身，即默认落在总览页
            children: [
                // 总览页：两个关键时间统计 + 各子页面入口
                { path: '', name: 'logs', component: () => import('./views/logs/LogsHomeView.vue') },
                // 抽取时间页：只看"上传 → 抽取完成"的耗时，懒加载
                { path: 'extract', name: 'logs-extract', component: () => import('./views/logs/LogsExtractView.vue') },
                // AI 提问时间页：提问时刻 + 问答全文 + 检索命中，懒加载
                { path: 'qa', name: 'logs-qa', component: () => import('./views/logs/LogsQaView.vue') },
                // 管线监控页：队列积压 + 每条任务卡在哪一步，懒加载
                { path: 'pipeline', name: 'logs-pipeline', component: () => import('./views/logs/PipelineView.vue') },
                // 运行台账页：Java / Python 服务日志集中查询，懒加载
                { path: 'runtime', name: 'logs-runtime', component: () => import('./views/logs/AdminLogsView.vue') },
                // 请求追溯页：按 requestId（?rid=xxx）串起一次完整调用链，懒加载
                { path: 'trace', name: 'logs-trace', component: () => import('./views/logs/ChunkTraceView.vue') },
                // 汇总统计页：按 module + event 分组聚合，懒加载
                { path: 'stats', name: 'logs-stats', component: () => import('./views/logs/AdminStatsView.vue') },
                // 历史会话页：会话列表 + 消息回放，懒加载
                { path: 'sessions', name: 'logs-sessions', component: () => import('./views/logs/SessionHistoryView.vue') },
            ],
        },

        /* ----------------------------------------------------------
         * 旧地址重定向（老书签 / 历史链接不 404，自动跳到日志中心）
         * ---------------------------------------------------------- */
        // 旧运行台账地址：重定向到日志中心下的新路径，老书签照样能打开
        { path: '/admin/logs', redirect: '/logs/runtime' },
        // 旧汇总统计地址：重定向到 /logs/stats
        { path: '/admin/stats', redirect: '/logs/stats' },
        // 旧管线监控地址：重定向到 /logs/pipeline
        { path: '/admin/pipeline', redirect: '/logs/pipeline' },
        // 旧请求追溯地址：重定向到 /logs/trace（?rid=xxx 这类 query 会一并保留）
        { path: '/admin/chunk-trace', redirect: '/logs/trace' },
        // 旧历史会话地址：重定向到 /logs/sessions
        { path: '/sessions', redirect: '/logs/sessions' },

        // /doc：单文档查看页（用于"打开某一段原始资料"链接）。
        { path: '/doc', name: 'doc', component: DocView },

        // /doc/:id —— 文档详情页（从文档管理点某行进入，新开页签）。
        //   :id 是 topic_file 主键；页面内展示 块 / 实体列表 / 关系列表。
        //   注意放 /doc 之后注册不影响匹配（vue-router 按 path 精确度优先）。
        // props: true 把路径参数直接注入组件的 props，组件里不用再读 $route
        { path: '/doc/:id', name: 'doc-detail', component: DocDetailView, props: true },

        // /parser/capability —— 解析引擎能力矩阵页。
        //   回答"当前部署到底能上传哪些格式、这些格式走哪条解析链路"。
        //   数据来自 GET /api/docs/supported-formats（后端从 LightRAG 解析注册表实时推导），
        //   所以它跟着 LIGHTRAG_PARSER 路由规则与已配置的在线解析服务一起变。
        //   路径是静态两段，不会与 /doc 或 /doc/:id 冲突。
        { path: '/parser/capability', name: 'parser-capability', component: ParserCapabilityView },

        /* ----------------------------------------------------------
         * 特有路由（多主题架构）
         * ---------------------------------------------------------- */

        // /topic/new：专门页面式新建主题（表单 + prompt 预览）。
        // 它与 /topic/:id 的区分靠 vue-router 的路径评分：静态段 new 得分高于动态段，不会被当成主题 id
        { path: '/topic/new', name: 'topic-new', component: TopicNewView },
        // /subtopics-overview：子图总览页（每个主题折叠/展开的商城式导航）
        // 独立静态路径，不会和 /topic/:id 冲突，懒加载减小首屏包体
        { path: '/subtopics-overview', name: 'subtopics-overview', component: () => import('./views/topic/SubTopicOverviewView.vue') },

        // /topic/:id/insights —— 主题洞察页（实体/关系/文档/块 四列表，可切主题与子图范围）。
        //   从主题页/首页点数字块进入；?subTopicId=xxx 预选子图范围。
        //   放在 /topic/:id 之前注册（vue-router 按 path 精确度匹配，此顺序更直观）。
        // 路径参数 :id 指定主题，query 里的 subTopicId 只是"预选子图"的可选筛选项
        { path: '/topic/:id/insights', name: 'topic-insights', component: TopicInsightsView, props: true },

        // /topic/:id：主题详情。TopicView 读 :id 拉主题和子图。
        // 这是 /topic 下最宽的匹配（只有一段动态参数）；/topic/new、/topic/:id/insights 因路径更具体会优先命中
        { path: '/topic/:id', name: 'topic', component: TopicView, props: true }
    // 路由表数组收尾；下面的 beforeEach 守卫和默认导出都在路由实例创建之后
    ]
});

/* ----------------------------------------------------------
 * router.beforeEach：全局"前置守卫"。
 * 每次路由跳转（包括页面刚加载、点击链接、router.push）都会先走这里。
 *
 * 兼容两条 旧链接：
 *   - /?ws=xxx      → 重定向到 /#/graph/xxx
 *   - /?topic=xxx   → 重定向到 /#/topic/xxx（EasyGraph 主题详情）
 * ---------------------------------------------------------- */
router.beforeEach((to) => {
    // 兼容：旧链接 /?ws=xxx 改写到 /graph/xxx
    // 只在根路径判断：其它页面的 ?ws= 是页面自己的业务参数，不能被当成重定向
    if (to.path === '/' && to.query.ws) {
        // 返回一个新的目标位置，vue-router 会按它重新匹配，不会真的去渲染首页
        return { path: '/graph/' + to.query.ws };
    }
    // 链接：/?topic=xxx 改写到 /topic/xxx
    // 同样只拦根路径，避免影响带 topic 参数的业务页面
    if (to.path === '/' && to.query.topic) {
        // 返回重定向目标；不返回任何值就等于放行原路径
        return { path: '/topic/' + to.query.topic };
    }
    // 其它路径：原路跳转
});

// ES Module 默认导出，main.js 会 import 这个 router。
// 没有默认导出，main.js 的 app.use(router) 会拿到 undefined，整站白屏
export default router;
