<!--
  ============================================================================
  src/App.vue —— V4 根组件：顶部栏 + 路由出口
  ============================================================================
  整个 V4 前端的所有"外壳"都在这一个 .vue 文件里：
    - 顶部品牌条 + 当前主题下拉 + 跳转按钮
    - <router-view /> 是路由出口，由 router.js 根据 URL 决定渲染哪个 view

  Vue 3 关键概念：
  (1) <script setup> 组合式 API + setup 语法糖。所有 import / ref / function 直接写顶层。
  (2) ref(initialValue) 响应式对象；模板用 const 变量。
  (3) useRouter() / useRoute()：拿 router / route 对象做跳转。
  (4) @click = v-on:click。

  V4 顶部栏：
    - 左侧品牌（点击回首页）
    - 中间：当前主题下拉选择器（切换触发 setCurrentTopic）
    - 右侧：图谱 / 设置

  <main><router-view /></main> 是路由出口，根据 router.js 的 path 渲染 view。
-->
<template>
  <!-- ============ 顶部固定条 ============ -->
  <header class="app-topbar">
    <div class="app-topbar-l">
      <span class="logo" @click="goHome" title="返回首页">
        <span class="logo-mark">KG</span>
        <span class="logo-text">主题机器人 V4</span>
      </span>
    </div>

    <div class="app-topbar-c">
      <span class="topic-tag-label">当前主题：</span>
      <el-select
        v-if="topics.length > 0"
        :model-value="currentTopicId || ''"
        @change="onSwitchTopic"
        size="small"
        style="min-width: 240px;">
        <!-- v-for="t in topics" 渲染所有主题作下拉选项 -->
        <el-option
          v-for="t in topics"
          :key="t.id"
          :label="formatTopicLabel(t)"
          :value="t.id" />
      </el-select>
      <span v-else class="topic-tag-empty">尚未创建主题（点右下角"设置"或首页"新建主题"）</span>
    </div>

    <div class="app-topbar-r">
      <el-button size="small" @click="goHome">首页</el-button>
      <el-button size="small" @click="goGraph">🌐 图谱</el-button>
      <el-button size="small" @click="goSettings">⚙ 设置</el-button>
    </div>
  </header>

  <!-- ============ 路由出口 ============ -->
  <main class="app-main">
    <!-- vue-router 自动根据 URL 渲染对应 view 组件到这里 -->
    <router-view />
  </main>
</template>

<script setup>
/* ============ Imports ============ */
import { useRouter } from 'vue-router';

// 共享状态：所有视图 import 同一份 useCurrentTopic.js，状态互相同步
import {
  topics,
  currentTopicId,
  setCurrentTopic,
} from './composables/useCurrentTopic.js';

const router = useRouter();

/* ============ 行为 ============ */
// 切换主题（下拉选项变化）
async function onSwitchTopic(topicId) {
  // useCurrentTopic 持久化 + refresh + 通知其它视图
  await setCurrentTopic(topicId);
  // 不强跳页：如果用户在 TopicView，主题已换，但页面本身会监听刷新
}

function goHome()  { router.push('/'); }
function goGraph() { router.push('/graph'); }
function goSettings() { router.push('/settings'); }

// 下拉项文字（status 加在 title 后面）
function formatTopicLabel(t) {
  const tag =
    t.status === 'building' ? ' · 建图中' :
    t.status === 'draft'    ? ' · 草稿'   :
    t.status === 'deleted'  ? ' · 已删除' :
    t.status === 'ready'    ? ' · 就绪'   :
    '';
  return (t.title || t.id) + tag;
}
</script>

<style scoped>
/* scoped = 样式只作用于本组件，不污染其他 view */

.app-topbar {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 8px 18px;
  background: linear-gradient(95deg, #1f2d3d 0%, #2a4365 100%);
  color: #f4f7fc;
  box-shadow: 0 2px 10px rgba(20, 30, 55, .28);
  border-bottom: 1px solid rgba(255, 255, 255, .08);
}
.app-topbar-l { flex: 0 0 auto; }
.app-topbar-c { flex: 1 1 auto; display: flex; align-items: center; gap: 8px; min-width: 0; }
.app-topbar-r { flex: 0 0 auto; display: flex; gap: 6px; }

.logo {
  display: inline-flex; align-items: center; gap: 8px;
  cursor: pointer; user-select: none;
}
.logo-mark {
  display: inline-flex; width: 28px; height: 28px; border-radius: 8px;
  align-items: center; justify-content: center;
  background: linear-gradient(135deg, #fbbf24, #f97316);
  color: #fff; font-size: 13px; font-weight: 900;
  letter-spacing: -.5px; box-shadow: 0 2px 6px rgba(0, 0, 0, .25);
}
.logo-text { font-size: 15px; font-weight: 800; letter-spacing: .4px; color: #f4f7fc; }

.topic-tag-label { font-size: 12.5px; color: rgba(244, 247, 252, .85); white-space: nowrap; }
.topic-tag-empty { font-size: 12.5px; color: rgba(244, 247, 252, .55); font-style: italic; }

.app-main {
  width: 100%;
  height: calc(100% - 46px);
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
</style>
