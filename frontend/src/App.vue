<!--
  App.vue —— 根组件：v3.0 顶部主题切换器 + 路由出口
  --------------------------------------------------------------
  v3.0 变更：
    1) 顶部加"专题切换器"，所有路由都可见（之前在 HomeView 上，跨页面无感）
       - 显示当前专题名（没有时回退 v2.0 lychee）
       - 切换专题会触发 useCurrentTopic.setCurrentTopic，全局共享
       - "新建" / "回收站" 快捷入口
    2) <router-view /> 仍是主出口
    3) 右上角加搜索/导航无关的工具条，复用 InitView 路由
  ----------------------------------------------------------
-->
<template>
  <!-- 顶部固定栏：品牌 + 当前专题 + 切换 -->
  <header class="app-topbar">
    <div class="app-topbar-l">
      <span class="logo" @click="goHome" title="返回首页">
        <span class="logo-mark">KG</span>
        <span class="logo-text">知识图谱</span>
      </span>
    </div>
    <div class="app-topbar-c">
      <span class="topic-tag-label">当前专题：</span>
      <el-select
        v-if="topics.length > 0"
        :model-value="currentTopicId || ''"
        @change="onSwitchTopic"
        size="small"
        style="min-width: 240px;">
        <el-option
          v-for="t in topics"
          :key="t.id"
          :label="formatTopicLabel(t)"
          :value="t.id" />
      </el-select>
      <span v-else class="topic-tag-empty">尚未创建专题（点击右侧"新建专题"开始）</span>
    </div>
    <div class="app-topbar-r">
      <el-button size="small" @click="goInit">📚 新建专题</el-button>
      <el-button size="small" @click="goTrash">回收站</el-button>
      <el-button size="small" @click="goSettings">⚙ 设置</el-button>
      <el-button size="small" @click="goHome">首页</el-button>
    </div>
  </header>

  <!-- 路由出口 -->
  <main class="app-main">
    <router-view />
  </main>
</template>

<script setup>
/* ============================================================
 * 导入
 * ============================================================ */
import { useRouter } from 'vue-router';

import {
  topics,
  currentTopicId,
  currentTopic,
  setCurrentTopic,
} from './composables/useCurrentTopic.js';

const router = useRouter();

/* ============================================================
 * 行为
 * ============================================================ */
// 切换专题（下拉）
async function onSwitchTopic(topicId) {
  await setCurrentTopic(topicId);
  // 如果当前在 HomeView 以外，跳回首页让用户立即看到新专题的卡片
  if (router.currentRoute.value.path === '/' || router.currentRoute.value.path === '') {
    // 已在首页，主题已切换（useCurrentTopic 已更新 master/subs）
  } else {
    // 其它页面：跳回首页看新专题的卡片
    router.push('/');
  }
}

// 跳转：新建 / 回收站 / 首页
function goInit() {
  router.push('/init');
}
function goTrash() {
  router.push('/init/trash');
}
function goSettings() {
  router.push('/settings');
}
function goHome() {
  router.push('/');
}

// 下拉项文本
function formatTopicLabel(t) {
  const tag =
    t.status === 'building' ? ' · 建图中' :
    t.status === 'draft'    ? ' · 草稿'   :
    t.status === 'deleted'  ? ' · 已删除' :
    t.status === 'ready'    ? ' · 就绪'   :
    '';
  return (t.appTitle || t.id) + tag;
}
</script>

<style scoped>
/* ============================================================
 * 顶部栏样式（v3.0）
 * ============================================================ */
.app-topbar {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 8px 18px;
  background: linear-gradient(95deg, var(--chrome, #1f2d3d) 0%, var(--chrome-2, #2a4365) 100%);
  color: var(--chrome-text, #f4f7fc);
  box-shadow: 0 2px 10px rgba(20, 30, 55, .28);
  border-bottom: 1px solid rgba(255, 255, 255, .08);
}
.app-topbar-l {
  flex: 0 0 auto;
}
.app-topbar-c {
  flex: 1 1 auto;
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.app-topbar-r {
  flex: 0 0 auto;
  display: flex;
  gap: 6px;
}

/* 品牌 logo */
.logo {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  user-select: none;
}
.logo-mark {
  display: inline-flex;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #fbbf24, #f97316);
  color: #fff;
  font-size: 13px;
  font-weight: 900;
  letter-spacing: -.5px;
  box-shadow: 0 2px 6px rgba(0, 0, 0, .25);
}
.logo-text {
  font-size: 15px;
  font-weight: 800;
  letter-spacing: .4px;
  color: #f4f7fc;
}

/* 当前专题标签 */
.topic-tag-label {
  font-size: 12.5px;
  color: rgba(244, 247, 252, .85);
  white-space: nowrap;
}
.topic-tag-empty {
  font-size: 12.5px;
  color: rgba(244, 247, 252, .55);
  font-style: italic;
}

/* 主出口：撑满高度 */
.app-main {
  width: 100%;
  height: calc(100% - 46px);   /* 顶部栏高度 */
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
</style>
