/* ============================================================
 * useCurrentTopic.js —— v3.0 "当前激活专题" composable
 * ============================================================
 * 业务用途：
 *   v3.0 通用化后，整个应用围绕"当前激活专题"运转：
 *     - HomeView 拉 DimMeta 列表显示卡片
 *     - GraphView 拿当前 ws 的元数据（name/badge/color/desc）
 *     - QueryView 同上
 *   本模块负责：
 *     1) 维护"当前专题"状态（响应式 ref）
 *     2) 调 /api/topics 拉所有活跃专题 + DimMeta
 *     3) 提供 wsMeta(id)：查 DimMeta 当前数据，fallback 到 v2.0 WS_META
 *     4) 持久化当前专题 id 到 localStorage（关浏览器不丢）

  Vue 3 基础概念：
 *   - 模块级 ref：所有 import 这模块的组件共享同一份状态（单例）
 *   - computed：派生状态，依赖变化时自动更新
 *   - 一个"refresh()" 函数手动重新拉（专题切换 / 新建后调用）
 * ============================================================ */
import { ref, computed } from 'vue';
import {
  listTopics,
  getCurrentTopicId,
  setCurrentTopicId,
} from './useTopics.js';

/* ============================================================
 * 单例状态（整个 SPA 共享）
 * ============================================================ */
// 所有专题列表（[{id, appTitle, status, ...}]）
const topics = ref([]);
// 当前激活专题 id
const currentTopicId = ref(getCurrentTopicId());
// 当前专题的 DimMeta 列表（master + subs）
const currentDims = ref([]);
// 当前专题的 TopicMeta
const currentTopic = ref(null);
// loading flag
const loading = ref(false);

// v2.0 兜底（找不到当前专题时显示这些硬编码卡片）
//   这样新装系统的用户能看到示例，而不是空白页
import { WS_META } from './useNeo4j.js';


/* ============================================================
 * 公开 API
 * ============================================================ */

/**
 * 刷新专题列表 + 当前专题的 DimMeta
 * @param {string} topicId 指定要激活的专题 id；null = 用 localStorage 当前值
 */
async function refresh(topicId = null) {
  loading.value = true;
  try {
    const arr = await listTopics();
    topics.value = arr;
    // 决定激活哪个专题
    let targetId = topicId || currentTopicId.value;
    // 如果指定 id 不存在（可能已被删），回退到第一个
    if (targetId && !arr.find(t => t.id === targetId)) targetId = null;
    if (!targetId && arr.length > 0) targetId = arr[0].id;
    currentTopicId.value = targetId;
    setCurrentTopicId(targetId || null);
    // 拉 DimMeta
    if (targetId) {
      // 调 listTopics + 内部用 getTopic（避免循环 import）
      const { getTopic } = await import('./useTopics.js');
      const meta = await getTopic(targetId);
      currentTopic.value = meta;
      currentDims.value = meta && meta.dims ? meta.dims : [];
    } else {
      currentTopic.value = null;
      currentDims.value = [];
    }
  } catch (err) {
    console.error('refresh topics failed:', err);
    topics.value = [];
    currentTopic.value = null;
    currentDims.value = [];
  } finally {
    loading.value = false;
  }
}

/** 切换当前专题（点击 HomeView 上的专题切换器时调用） */
async function setCurrentTopic(topicId) {
  currentTopicId.value = topicId;
  setCurrentTopicId(topicId);
  await refresh(topicId);
}

/* ============================================================
 * 暴露给 view 的 wsMeta(wsId) —— 关键兼容函数
 * ------------------------------------------------------------
 * 用法（与 v2.0 完全相同）：
 *   import { wsMeta } from '../composables/useNeo4j.js';
 *   const meta = wsMeta(wsId);  // {id, name, badge, color, desc}
 *
 * 查找顺序：
 *   1) 当前专题的 DimMeta 里有没有 wsId（命中 → 用 LLM 生成的元数据）
 *   2) 没有 → fallback 到 v2.0 WS_META（保留示例专题可看）
 *   3) 都没有 → 占位（id 作为 name）
 * ============================================================ */
export function wsMeta(wsId) {
  if (!wsId) return { id: '', name: '全部专题', badge: '全', desc: '', color: '#4fa3ff' };
  // 1) 当前专题 DimMeta
  const dim = currentDims.value.find(d => d.wsId === wsId);
  if (dim) {
    return {
      id: wsId,
      name: dim.name || '',
      badge: dim.badge || '',
      color: dim.color || '#4fa3ff',
      desc: dim.desc || '',
    };
  }
  // 2) 当前专题的 TopicMeta（说明这是 master ws）
  if (currentTopic.value && currentTopic.value.wsIds && currentTopic.value.wsIds[0] === wsId) {
    return {
      id: wsId,
      name: currentTopic.value.appTitle + ' · 总图',
      badge: '总',
      color: '#ffd257',
      desc: currentTopic.value.appTitle + ' 全部内容的总图',
    };
  }
  // 3) v2.0 WS_META fallback
  const v2 = WS_META.find(m => m.id === wsId);
  if (v2) return v2;
  // 4) 兜底
  return { id: wsId, name: wsId, badge: '图', desc: '', color: '#4fa3ff' };
}

/* ============================================================
 * 暴露给 HomeView 的"当前专题的卡片列表"
 * ------------------------------------------------------------
 * 返回结构：{ master: {...}, subs: [{...}] }
 *   master：第一个 dim（如果有）→ 兜底用 v2.0
 *   subs：剩余 dims（如果有）→ 兜底用 v2.0
 * ============================================================ */
const currentCardLayout = computed(() => {
  const dims = currentDims.value;
  if (!dims || dims.length === 0) {
    // 兜底：用 v2.0 WS_META
    const v2 = WS_META;
    return {
      master: v2.find(m => m.id === 'g00_master_all') || null,
      subs: v2.filter(m => m.id !== 'g00_master_all'),
      source: 'v2-fallback',
    };
  }
  // dims 已按 index 排好序
  const master = dims[0];
  const subs = dims.slice(1);
  return {
    master: {
      id: master.wsId,
      name: master.name,
      badge: master.badge,
      color: master.color,
      desc: master.desc,
    },
    subs: subs.map(d => ({
      id: d.wsId,
      name: d.name,
      badge: d.badge,
      color: d.color,
      desc: d.desc,
    })),
    source: 'dynamic',
  };
});

/* ============================================================
 * 模块加载时自动拉一次（让 v2.0 老实例 + 任何新建专题都被加载）
 * ============================================================ */
let _initialized = false;
function ensureInit() {
  if (_initialized) return;
  _initialized = true;
  refresh().catch(err => console.error('init refresh failed:', err));
}

// 在模块顶层立即触发一次（非异步，让引用该模块的 view 拿到的状态已经是填充好的）
ensureInit();

/* ============================================================
 * 导出
 * ============================================================ */
export {
  topics,
  currentTopicId,
  currentTopic,
  currentDims,
  loading,
  currentCardLayout,
  refresh,
  setCurrentTopic,
};