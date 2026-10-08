/* ============================================================
 * useTopics —— V4 主题管理 composable
 * ------------------------------------------------------------
 * V3 vs V4：
 *   V3 用 /api/topics/* 调 FastAPI + api-bridge，端点丰富（dim / build / chats 等）
 *   V4 用 Spring Boot 端点，端点更精简：
 *     POST   /api/topics                  创建
 *     GET    /api/topics                  列表
 *     GET    /api/topics/{id}             详情
 *     DELETE /api/topics/{id}             软删
 *
 *   V4 的设计：不再有「手动建图」步骤，子主题由 LLM 自动拆 + 容器按需 provision。
 * ============================================================ */

async function _fetchJson(method, path, body) {
  const init = {
    method,
    headers: { 'Content-Type': 'application/json' }
  };
  if (body !== undefined) init.body = JSON.stringify(body);
  const r = await fetch(path, init);
  if (!r.ok) {
    const txt = await r.text().catch(() => '');
    throw new Error(`HTTP ${r.status} ${path}: ${txt.slice(0, 200)}`);
  }
  return r.json();
}

/**
 * 列主题
 */
export async function listTopics() {
  const r = await _fetchJson('GET', '/api/topics');
  return r.topics || [];
}

/**
 * 创建主题
 * @param {{title, description, sub_topic_strategy}} body
 *   sub_topic_strategy: 'llm_auto' | 'user_defined'
 * @returns {Promise<{ok, topic, sub_topics}>}
 */
export async function createTopic(body) {
  return _fetchJson('POST', '/api/topics', body);
}

/**
 * 查主题详情
 */
export async function getTopic(topicId) {
  return _fetchJson('GET', `/api/topics/${encodeURIComponent(topicId)}`);
}

/**
 * 软删
 */
export async function softDeleteTopic(topicId) {
  return _fetchJson('DELETE', `/api/topics/${encodeURIComponent(topicId)}`);
}

/* ============================================================
 * 当前主题持久化（localStorage）
 * ============================================================ */
const LS_KEY = 'v4_currentTopicId';

export function getCurrentTopicId() {
  try { return localStorage.getItem(LS_KEY) || null; }
  catch { return null; }
}

export function setCurrentTopicId(topicId) {
  try {
    if (topicId) localStorage.setItem(LS_KEY, topicId);
    else localStorage.removeItem(LS_KEY);
  } catch {}
}
