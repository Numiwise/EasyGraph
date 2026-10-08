/*
 * ============================================================================
 * src/composables/useCurrentTopic.js —— V4 "当前激活主题" composable
 * ============================================================================
 *
 * 业务背景：
 *   V4 整个 UI 围绕"当前激活主题"运转：
 *     - HomeView  拉主题列表，标出当前
 *     - TopicView 拿当前主题的 sub_topics
 *     - App.vue   顶部下拉切换
 *
 *   所以"当前主题"是 V4 跨组件共享状态，必须有"单例"机制。
 *
 * ----------------------------------------------------------------------------
 * 几个 Vue 3 关键概念（给初学者）
 * ----------------------------------------------------------------------------
 *
 * (1) 模块级 ref
 *     V4 把 ref() 写在 useCurrentTopic.js 的最顶层（函数外面），
 *     而不写在 setup() 里。结果：所有 import 这个模块的组件共享同一份 ref。
 *     类比 React 中的"useContext 全局 store"。
 *
 *     const topics = ref([])    ← 这是单例
 *     export function useTopic() { return topics }   ← 所有 import 拿同一份
 *
 * (2) 模块加载即自动初始化
 *     V4 在文件末尾写 `refresh()` 当模块被 import 时立刻跑一次，
 *     这样首页打开就有数据，不用等组件 mount。
 *
 * (3) localStorage 持久化
 *     用户切到 t_123 → 写 localStorage；下次打开页面，从 localStorage 读出
 *     "上次选的是 t_123" 自动激活。
 *
 * ============================================================================
 */

import { ref } from 'vue';

// 调后端 /api/topics 系列端点
import {
  listTopics,
  getTopic,
  getCurrentTopicId,
  setCurrentTopicId,
} from './useTopics.js';

/* ============================================================
 * 单例状态（整个 SPA 共享）
 * ============================================================ */
const topics = ref([]);                 // 所有主题 [{id, title, ...}]
const currentTopicId = ref(getCurrentTopicId());  // 当前主题 id（先从 localStorage 读）
const currentTopic = ref(null);         // 当前主题的详情
const currentSubs = ref([]);             // 当前主题的子主题数组
const loading = ref(false);              // 加载中的 flag（按钮 loading 效果用）

/* ============================================================
 * 公开方法
 * ============================================================ */

/**
 * 刷新：重新拉主题列表 + 当前主题详情。
 * 调用时机：
 *   - 用户在 HomeView 顶部点"刷新"
 *   - 用户在 App.vue 顶部下拉切换主题
 *   - 用户在 TopicView 创建/上传/删除后
 *
 * @param topicId 指定要激活的 id；null=用 localStorage 上次选
 */
async function refresh(topicId = null) {
  loading.value = true;
  try {
    // 先拉所有主题
    const arr = await listTopics();
    topics.value = arr;

    // 决定激活哪个
    let targetId = topicId || currentTopicId.value;
    // 如果上次选的那个被删了，回退到第一个
    if (targetId && !arr.find(t => t.id === targetId)) targetId = null;
    if (!targetId && arr.length > 0) targetId = arr[0].id;

    // 更新 ref + 持久化到 localStorage
    currentTopicId.value = targetId;
    setCurrentTopicId(targetId || null);

    // 拉详情（含 sub_topics）
    if (targetId) {
      const detail = await getTopic(targetId);
      currentTopic.value = detail.topic || detail;
      currentSubs.value = detail.sub_topics || [];
    } else {
      currentTopic.value = null;
      currentSubs.value = [];
    }
  } catch (err) {
    console.error('[useCurrentTopic] refresh failed:', err);
    topics.value = [];
    currentTopic.value = null;
    currentSubs.value = [];
  } finally {
    loading.value = false;
  }
}

/**
 * 切换主题（来自顶部下拉选择器）。
 * 同时更新 id ref + localStorage + 远程 fetch 详情。
 */
async function setCurrentTopic(topicId) {
  currentTopicId.value = topicId;
  setCurrentTopicId(topicId);
  await refresh(topicId);
}

/**
 * 查某 neo4jLabel 的 workspace 元数据。
 * V4 没用 V3 的静态 WS_META 数组，所有信息从 currentSubs 查。
 *
 * @returns { id, name, badge, color, desc }
 */
export function wsMeta(label) {
  if (!label) return { id: '', name: '全部', badge: '全', color: '#4fa3ff', desc: '' };
  const sub = currentSubs.value.find(s => s.neo4jLabel === label || s.id === label);
  if (sub) {
    return {
      id: label,
      name: sub.name || label,
      badge: (sub.name || label).slice(0, 1),
      color: '#4fa3ff',
      desc: sub.description || ''
    };
  }
  return { id: label, name: label, badge: '图', color: '#4fa3ff', desc: '' };
}

export {
  topics,
  currentTopicId,
  currentTopic,
  currentSubs,
  loading,
  refresh,
  setCurrentTopic,
};

/* ============================================================
 * 自动初始化
 * ============================================================ */
// 这个文件被 import 进来时立即执行一次 refresh()
// 任何视图 import 后都会触发；首次加载即"自动准备好数据"
let _initialized = false;
export function ensureInit() {
  if (_initialized) return;
  _initialized = true;
  refresh();
}
