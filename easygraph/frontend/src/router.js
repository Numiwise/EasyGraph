/* ============================================================
 * Vue Router 4 配置（hash 模式）
 * ------------------------------------------------------------
 * 业务说明：
 *   本文件是 EasyGraph 前端"路由表"。浏览器地址栏里 hash 段（# 后面的内容）
 *   变化时，vue-router 会根据下方的 routes 配置，把对应的 Vue 组件
 *   渲染到 App.vue 的 <router-view /> 里。
 *
 * V4 路由表（兼容 V2.3 4 个 + V4 特有 3 个）：
 *
 *   V2.3 保留（照搬原 V2.3 路由；ws 是 Neo4j 标签如 g01_people_literature）：
 *     /                  → HomeView        EasyGraph 主题选择墙（多主题卡片 + "+ 创建新主题"按钮）
 *     /graph/:ws         → GraphView       V2.3 原版图谱（vis-network 力导向）
 *     /query             → QueryView       V2.3 原版问答（SSE 流式）
 *     /doc               → DocView         V2.3 原版文档浏览
 *
 *   V4 特有（多主题架构需要）：
 *     /topic/new         → TopicNewView    专门页面式"新建主题"（表单 + prompt 预览）
 *     /topic/:id         → TopicView       主题详情（紫色总图谱 + 子图网格 + 底部 tabs）
 *
 * 兼容旧链接：?ws=gxx_... 自动重定向到 /graph/gxx_...
 *
 * 为什么用 hash 模式（createWebHashHistory）而不是 history 模式？
 *   - hash 模式 URL 形如 /#/topic/xxx，刷新页面 / 直接打开子页面时，
 *     请求始终落到 index.html 上，不需要 nginx 配置 try_files，避免 404。
 *   - Vite dev / 生产 nginx 都不需要特别设置 → 一致性最佳。
 * ============================================================ */

// 从 vue-router 引入两个工具函数：
//   createRouter          —— 创建一个路由实例
//   createWebHashHistory  —— 告诉路由使用"hash 模式"的 history（URL 不需服务端配合）
import { createRouter, createWebHashHistory } from 'vue-router';

// 路由会用到的 6 个页面组件（都是 .vue 单文件组件）。
// 注意：这里的路径必须用相对路径（或 @ 别名），因为路由配置由 vite 在运行时加载。
import HomeView from './views/HomeView.vue';
import GraphView from './views/GraphView.vue';
import QueryView from './views/QueryView.vue';
import DocView from './views/DocView.vue';
import DocDetailView from './views/DocDetailView.vue';
import TopicView from './views/TopicView.vue';
import TopicNewView from './views/TopicNewView.vue';
import TopicInsightsView from './views/TopicInsightsView.vue';

// 创建路由实例。
// createRouter 接收一个配置对象：
//   - history：决定 URL 怎么"看起来"。这里指定 hash 模式（#/xxx）。
//   - routes ：路由表。每条路由描述"path 匹配 → 渲染哪个 component"。
const router = createRouter({
    history: createWebHashHistory(),
    routes: [
        // 根路径 /：直接显示 HomeView（EasyGraph 多主题选择墙）。
        { path: '/', name: 'home', component: HomeView },

        /* ----------------------------------------------------------
         * V2.3 保留路由（不删）
         * ---------------------------------------------------------- */

        // /graph/:ws —— 进入某个 workspace 的图谱视图。
        //   :ws 是 Neo4j label（如 /graph/g00_master_all → ws="g00_master_all"）
        //   props 把 params.ws 透传给 GraphView 的 prop（名为 ws0）。
        { path: '/graph/:ws', name: 'graph', component: GraphView,
          props: (route) => ({ ws0: route.params.ws }) },

        // /query：问答页。QueryView 内部读 ?ws=xxx。
        { path: '/query', name: 'query', component: QueryView },

        // /doc：单文档查看页（用于"打开某一段原始资料"链接）。
        { path: '/doc', name: 'doc', component: DocView },

        // /doc/:id —— 文档详情页（从文档管理点某行进入，新开页签）。
        //   :id 是 topic_file 主键；页面内展示 块 / 实体列表 / 关系列表。
        //   注意放 /doc 之后注册不影响匹配（vue-router 按 path 精确度优先）。
        { path: '/doc/:id', name: 'doc-detail', component: DocDetailView, props: true },

        /* ----------------------------------------------------------
         * V4 特有路由（多主题架构）
         * ---------------------------------------------------------- */

        // /topic/new：专门页面式新建主题（表单 + prompt 预览）。
        { path: '/topic/new', name: 'topic-new', component: TopicNewView },
        // /subtopics-overview：子图总览页（每个主题折叠/展开的商城式导航）
        { path: '/subtopics-overview', name: 'subtopics-overview', component: () => import('./views/SubTopicOverviewView.vue') },

        // /topic/:id/insights —— 主题洞察页（实体/关系/文档/块 四列表，可切主题与子图范围）。
        //   从主题页/首页点数字块进入；?subTopicId=xxx 预选子图范围。
        //   放在 /topic/:id 之前注册（vue-router 按 path 精确度匹配，此顺序更直观）。
        { path: '/topic/:id/insights', name: 'topic-insights', component: TopicInsightsView, props: true },

        // /topic/:id：主题详情。TopicView 读 :id 拉主题和子图。
        { path: '/topic/:id', name: 'topic', component: TopicView, props: true },

        // /sessions：历史会话列表页（首页"会话"统计点击进入）
        { path: '/sessions', name: 'sessions', component: () => import('./views/SessionHistoryView.vue') }
    ]
});

/* ----------------------------------------------------------
 * router.beforeEach：全局"前置守卫"。
 * 每次路由跳转（包括页面刚加载、点击链接、router.push）都会先走这里。
 *
 * 兼容两条 V2 旧链接：
 *   - /?ws=xxx      → 重定向到 /#/graph/xxx
 *   - /?topic=xxx   → 重定向到 /#/topic/xxx（EasyGraph 主题详情）
 * ---------------------------------------------------------- */
router.beforeEach((to) => {
    // V2 兼容：旧链接 /?ws=xxx 改写到 /graph/xxx
    if (to.path === '/' && to.query.ws) {
        return { path: '/graph/' + to.query.ws };
    }
    // V4 链接：/?topic=xxx 改写到 /topic/xxx
    if (to.path === '/' && to.query.topic) {
        return { path: '/topic/' + to.query.topic };
    }
    // 其它路径：原路跳转
});

// ES Module 默认导出，main.js 会 import 这个 router。
export default router;