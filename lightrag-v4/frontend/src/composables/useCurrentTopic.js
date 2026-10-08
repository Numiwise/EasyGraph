/* ============================================================
 * useCurrentTopic.js —— V4 "当前激活主题" composable
 * ------------------------------------------------------------
 * V3 vs V4：
 *   V3 围绕 wsIds/wsPorts/dims 复杂结构
 *   V4 简化为：每个 Topic 有 sub_topics[]，每个 sub_topic 有
 *     {id, name, neo4jLabel, ...}
 *
 * 公开状态：
 *   topics            ref<Topic[]>
 *   currentTopicId    ref<string|null>
 *   currentTopic      ref<Topic|null>
 *   currentSubs       ref<SubTopic[]>   当前主题的所有子主题
 *
 * 公开方法：
 *   refresh()                  重拉
 *   setCurrentTopic(id)        切换并 reload
 *   wsMeta(label)              查 sub_topic 元数据（{id, name, badge, color, desc}）
 * ============================================================ */
import { ref } from 'vue';
import {
  listTopics,
  getTopic,
  getCurrentTopicId,
  setCurrentTopicId,
} from './useTopics.js';

/* ============================================================
 * 单例状态
 * ============================================================ */
const topics = ref([]);
const currentTopicId = ref(getCurrentTopicId());
const currentTopic = ref(null);
const currentSubs = ref([]);
const loading = ref(false);

/* ============================================================
 * 公开方法
 * ============================================================ */

async function refresh(topicId = null) {
  loading.value = true;
  try {
    const arr = await listTopics();
    topics.value = arr;

    let targetId = topicId || currentTopicId.value;
    // 如果指定 id 不存在（被删了），回退第一个
    if (targetId && !arr.find(t => t.id === targetId)) targetId = null;
    if (!targetId && arr.length > 0) targetId = arr[0].id;

    currentTopicId.value = targetId;
    setCurrentTopicId(targetId || null);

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

async function setCurrentTopic(topicId) {
  currentTopicId.value = topicId;
  setCurrentTopicId(topicId);
  await refresh(topicId);
}

/**
 * wsMeta(label) —— 查某 neo4jLabel 的元数据
 * V4 没有静态 WS_META，所有信息从 currentSubs 查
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
  // 兜底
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
 * 自动初始化（首次加载时拉一次）
 * ============================================================ */
let _initialized = false;
export function ensureInit() {
  if (_initialized) return;
  _initialized = true;
  refresh();
}
