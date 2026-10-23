<!--
  LogsLayout.vue —— 日志中心布局（侧边导航 + 内容出口）
  ------------------------------------------------------------
  用户需求原文：
    "首页进入一个日志导航页，然后全部除了基本功能的各种信息查询页，
     都在这里面能查到，如管道、日志等。"

  以前日志类页面散落在 4 套前缀下（/logs、/admin/logs、/admin/stats、
  /admin/pipeline、/admin/chunk-trace、/sessions），入口分散在首页、
  文档管理、日志详情里，用户根本记不住"这个功能在哪"。

  现在统一收敛成：左侧固定导航 + 右侧内容区。所有"查询 / 观测"类
  页面都挂在这里面做子路由，互相切换不需要离开日志中心。

  路由约定（见 router.js）：
    /logs              总览（本布局 + LogsHomeView）
    /logs/extract      抽取时间
    /logs/qa           提问时间
    /logs/pipeline     管线监控
    /logs/runtime      运行台账
    /logs/trace        请求追溯
    /logs/stats        汇总统计
    /logs/sessions     历史会话

  旧地址（/admin/logs、/sessions …）全部保留 redirect，老书签不会 404。
-->
<template>
  <div class="logs-layout">
    <!-- 侧边导航：el-menu，高亮跟随当前路由 -->
    <aside class="logs-side">
      <div class="logs-brand">
        <span class="brand-icon">📊</span>
        <div class="brand-text">
          <div class="brand-name">日志中心</div>
          <div class="brand-sub">运行观测 · 数据查询</div>
        </div>
      </div>
      <el-menu
        :default-active="activeMenu"
        class="logs-menu"
        router
        unique-opened>
        <el-menu-item index="/logs">
          <el-icon><DataBoard /></el-icon>
          <span>总览</span>
        </el-menu-item>

        <div class="menu-group-label">关键时间</div>
        <el-menu-item index="/logs/extract">
          <el-icon><Files /></el-icon>
          <span>抽取时间</span>
        </el-menu-item>
        <el-menu-item index="/logs/qa">
          <el-icon><ChatDotRound /></el-icon>
          <span>提问时间</span>
        </el-menu-item>

        <div class="menu-group-label">运行观测</div>
        <el-menu-item index="/logs/pipeline">
          <el-icon><Connection /></el-icon>
          <span>管线监控</span>
        </el-menu-item>
        <el-menu-item index="/logs/runtime">
          <el-icon><Tickets /></el-icon>
          <span>运行台账</span>
        </el-menu-item>
        <el-menu-item index="/logs/trace">
          <el-icon><Aim /></el-icon>
          <span>LLM 交互流水</span>
        </el-menu-item>
        <el-menu-item index="/logs/stats">
          <el-icon><TrendCharts /></el-icon>
          <span>汇总统计</span>
        </el-menu-item>

        <div class="menu-group-label">业务查询</div>
        <el-menu-item index="/logs/sessions">
          <el-icon><ChatLineSquare /></el-icon>
          <span>历史会话</span>
        </el-menu-item>
      </el-menu>

      <div class="logs-side-foot">
        <el-button size="small" round @click="goHome">← 回到首页</el-button>
      </div>
    </aside>

    <!-- 内容区：子路由渲染到这里 -->
    <main class="logs-main">
      <router-view />
    </main>
  </div>
</template>

<script setup>
// 引入 computed：菜单高亮项完全由当前路由推导，路由一动就重算
import { computed } from 'vue';
// 引入路由 API：useRoute 读当前路径，useRouter 负责"回到首页"的跳转
import { useRoute, useRouter } from 'vue-router';
// 引入日志中心侧栏用到的图标，每个菜单项配一个
import {
  // 总览 / 抽取时间 / 提问时间 / 管线监控
  DataBoard, Files, ChatDotRound, Connection,
  // 运行台账 / 请求追溯 / 汇总统计 / 历史会话
  Tickets, Aim, TrendCharts, ChatLineSquare,
// 图标清单结束；这批图标由 Element Plus 官方图标包提供，模板里按组件名直接用
} from '@element-plus/icons-vue';

// 获取当前路由
const route = useRoute();
// 获取路由实例
const router = useRouter();

/*
 * 菜单高亮：el-menu 按 index 精确匹配字符串。
 * 注意 /logs/trace 这类页面会带 ?rid=xxx 查询串，理论上用 fullPath 更稳；
 * 当前实现取的是 route.path（见下一行），改这里前先确认带 query 的页面是否还高亮。
 */
// 顶部菜单的默认高亮项：直接等于当前路由路径，路由切换时自动刷新
const activeMenu = computed(() => route.path);

// 侧栏底部"回到首页"：站内跳转，不整页刷新
function goHome() {
  // '/' 是首页路由；push 只换视图，浏览历史里能正常后退回日志中心
  router.push('/');
}
</script>

<style scoped>
.logs-layout {
  display: grid;
  grid-template-columns: 208px 1fr;
  height: 100vh;
  width: 100%;
  overflow: hidden;
  background:
    radial-gradient(1200px 600px at 50% -6%, #c9dcf2 0%, rgba(201, 220, 242, 0) 68%),
    radial-gradient(900px 680px at 100% 104%, #c9e2d3 0%, rgba(201, 226, 211, 0) 62%),
    linear-gradient(135deg, #e6edf7 0%, #e4e2f3 48%, #ece5f0 100%);
}

/* ---------- 侧边栏 ---------- */
.logs-side {
  display: flex;
  flex-direction: column;
  background: rgba(255, 255, 255, 0.72);
  backdrop-filter: blur(6px);
  border-right: 1px solid rgba(255, 255, 255, 0.9);
  box-shadow: 2px 0 14px rgba(15, 26, 42, 0.05);
  overflow: hidden;
}

.logs-brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 16px 14px 12px;
}
.brand-icon { font-size: 24px; }
.brand-name { font-size: 16px; font-weight: 800; color: #0f1a2a; }
.brand-sub { font-size: 11px; color: #7b8899; margin-top: 1px; }

.logs-menu {
  flex: 1;
  overflow-y: auto;
  border-right: none;
  background: transparent;
  padding: 0 8px;
}

/* 分组小标题：el-menu 本身没有 group 概念，用一行文字代替 */
.menu-group-label {
  padding: 12px 14px 4px;
  font-size: 11px;
  color: #94a3b8;
  letter-spacing: 0.5px;
}

.logs-side-foot {
  padding: 10px 12px 14px;
  border-top: 1px dashed #dbe3ee;
}

/* 菜单项微调：圆角 + 选中态浅色底，跟全站风格一致 */
.logs-menu :deep(.el-menu-item) {
  border-radius: 8px;
  margin-bottom: 2px;
  height: 40px;
  font-size: 13.5px;
  color: #475569;
}
.logs-menu :deep(.el-menu-item:hover) {
  background: rgba(31, 111, 235, 0.08);
  color: #1f6feb;
}
.logs-menu :deep(.el-menu-item.is-active) {
  background: linear-gradient(90deg, rgba(31, 111, 235, 0.14), rgba(147, 51, 234, 0.1));
  color: #1f6feb;
  font-weight: 600;
}

/* ---------- 内容区 ---------- */
.logs-main {
  height: 100%;
  overflow: hidden;
  min-width: 0;
}
</style>
