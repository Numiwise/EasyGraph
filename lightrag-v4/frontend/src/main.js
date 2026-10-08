/*
 * ============================================================================
 * src/main.js —— Vue 3 应用入口
 * ============================================================================
 *
 * 这个文件是整个前端的"启动器"。
 *
 * 浏览器加载 index.html 时，里面写的是：
 *     <script type="module" src="/src/main.js"></script>
 * Vite dev 时这一行直接被浏览器拉取；生产时由 Vite 把 main.js 打包后拉。
 *
 * ----------------------------------------------------------------------------
 * 几个关键概念（给初学者）
 * ----------------------------------------------------------------------------
 *
 * (1) createApp(App)
 *     Vue 3 的"工厂函数"。你需要用根组件（这里是 App.vue）造一个 Vue app 实例。
 *     类比 React 的 createRoot(<App />)。
 *
 * (2) app.use(ElementPlus)
 *     Vue 3 的插件机制。任何"跨组件可用"的东西都通过 app.use(...) 安装。
 *     ElementPlus 就是这种"UI 插件" —— 它会把所有按钮/表格/对话框等组件注册到全局。
 *
 * (3) app.use(router)
 *     Vue Router 也是插件。它会接管浏览器 URL 变化，按 router.js 把对应的页面
 *     渲染到 App.vue 的 <router-view/> 槽位里。
 *
 * (4) app.component('Edit', EditComp)
 *     全局注册一个组件。任何 .vue 里 <Edit /> 都能直接用，不用 import。
 *     这里循环注册 Element Plus 的所有图标。
 *
 * (5) app.mount('#app')
 *     把整个 Vue app 渲染到 index.html 里的 <div id="app"></div>。
 *     之前所有的 use 都是"安装"，mount 才是真正"开跑"。
 *
 * (6) 为什么 Element Plus 用 zIndex: 3000
 *     Element Plus 的所有弹出浮层（dialog/drawer/tooltip）默认 z-index 起始值。
 *     业务里如果用了画布（如 GraphView 的 vis-network 浮在 z=2000），
 *     弹窗的 z 必须更大才能盖在上面。
 *
 * ============================================================================
 */

import { createApp } from 'vue';

// Element Plus 组件库与样式
import ElementPlus from 'element-plus';
import 'element-plus/dist/index.css';

// Element Plus 图标库（命名空间导入）
import * as ElementPlusIconsVue from '@element-plus/icons-vue';

// 项目根组件
import App from './App.vue';

// 路由
import router from './router';

// 全局样式（CSS 变量、scrollbar 等）
import './styles/main.css';

// === 1. 创建 Vue app 实例 ===
const app = createApp(App);

// === 2. 注册 Element Plus 图标为全局组件 ===
// Object.entries 把图标对象变成 [[key, Comp], ...] 数组。
// app.component(name, def) 把 "name" 注册成全局组件，之后 <name /> 可以直接用。
for (const [key, comp] of Object.entries(ElementPlusIconsVue)) {
  app.component(key, comp);
}

// === 3. 安装路由 ===
app.use(router);

// === 4. 安装 Element Plus，并把弹出浮层 z-index 设为 3000 ===
app.use(ElementPlus, { zIndex: 3000 });

// === 5. 渲染到 <div id="app"></div> ===
app.mount('#app');
