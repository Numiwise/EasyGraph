/*
 * ============================================================================
 * src/router.js —— Vue Router 4 配置（hash 模式）
 * ============================================================================
 *
 * 这是整个前端的"路由表"。浏览器 URL 变化时，vue-router 根据 routes
 * 把对应的 Vue 组件塞到 App.vue 的 <router-view/> 槽位里。
 *
 * ----------------------------------------------------------------------------
 * 几个关键概念（给初学者）
 * ----------------------------------------------------------------------------
 *
 * (1) createRouter({ history, routes })
 *     Vue Router 实例化。history 决定 URL "长什么样"，routes 决定 path → component。
 *
 * (2) createWebHashHistory()  vs createWebHistory()
 *     Hash 模式（#/xxx）：
 *       - URL：  http://localhost:5173/#/topic/t_123
 *       - 优点：刷新页面 / 直接打开子页面时，请求始终落 index.html，不需要 nginx
 *         try_files 配置；适合本地演示
 *     History 模式（/xxx）：
 *       - URL：  http://localhost:5173/topic/t_123
 *       - 缺点：刷新会打 backend 404，需要 backend 配置 SPA fallback
 *
 *     V4 demo 选 hash 模式，跟 V3 保持一致。
 *
 * (3) routes: [{ path, component }]
 *     数组。每条表示"用户访问 path 时，渲染哪个 .vue 组件"。
 *     path: '/topic/:id'   —— :id 是动态段，会被注入到 component 的 prop / route.params.id
 *
 * (4) 动态 import
 *     component: () => import('./views/SettingsView.vue')
 *     写一个返回 Promise 的函数。Vite 会做"代码分割"：访问 /settings 才下载这个 chunk。
 *     V4 当前大多数 view 都是同步 import；只有 SettingsView 用了延迟加载（少用，懒加载无伤大雅）。
 *
 * (5) beforeEach((to) => ...) —— 全局守卫
 *     每次跳转前都跑一次。V4 现在没要重定向逻辑，但保留 demo：
 *     比如把 /  + ?ws= 旧 URL 跳到 /graph/...
 *
 * ----------------------------------------------------------------------------
 * V4 路由表
 * ----------------------------------------------------------------------------
 *   /             → HomeView      主题列表 + 新建主题
 *   /topic/:id    → TopicView     单主题 4 tab（子主题 / 上传 / 聊天 / 图谱）
 *   /graph        → GraphView     Neo4j workspace 浏览（无 ws 也能进）
 *   /settings     → SettingsView  系统状态页
 *
 * ============================================================================
 */

import { createRouter, createWebHashHistory } from 'vue-router';

import HomeView from './views/HomeView.vue';
import TopicView from './views/TopicView.vue';
import GraphView from './views/GraphView.vue';
// SettingsView 用异步加载，节省初始下载
const SettingsView = () => import('./views/SettingsView.vue');

const router = createRouter({
  // 用 hash 模式，URL 形如 http://localhost:5173/#/topic/t_xxx
  history: createWebHashHistory(),

  routes: [
    { path: '/',          name: 'home',     component: HomeView },
    { path: '/topic/:id', name: 'topic',    component: TopicView, props: true },
    { path: '/graph',     name: 'graph',    component: GraphView },
    { path: '/settings',  name: 'settings', component: SettingsView }
  ]
});

// 全局守卫：演示用，没特殊逻辑。占着 router 留 hook 给以后写
router.beforeEach((to) => {
  if (to.path === '/' && to.query.ws) {
    // 旧版 URL /?ws=g01 重定向到 /graph
    return { path: '/graph' };
  }
  // 其余情况放行（return undefined = 放行）
});

export default router;
