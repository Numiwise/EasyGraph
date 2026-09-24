/* ============================================================
 * useTopics —— v3.0 通用化的"专题管理" composable
 * ------------------------------------------------------------
 * 业务用途：
 *   把后端 /api/topics/* 一组端点封装成 Vue 3 友好的函数，供 InitView
 *   / HomeView / 顶部专题切换器调用。
 *
 *   - 后端地址：同源 /api/*（由 webviz nginx 反代到 api-bridge）
 *   - 鉴权：X-Bridge-Token 由 nginx 注入，前端不感知
 *   - 返回 Promise<json>；调用方负责 try/catch
 *
 * 设计要点：
 *   - 与 useNeo4j.js 的 `api` 对象风格保持一致（直接导出函数，不做
 *     ref/reactive 包装，让调用方自己决定是否用响应式）
 *   - 中文 encode：URL 里的 topicId 可能含中文，用 encodeURIComponent 包
 * ============================================================ */

// 调后端 /api/topics 系列端点
// 返回 Promise<{...}>；失败抛 Error（带 status + message）
async function _fetchJson(method, path, body) {
  const init = {
    method,
    headers: { 'Content-Type': 'application/json' }
  };
  if (body !== undefined) init.body = JSON.stringify(body);
  const r = await fetch(path, init);
  if (!r.ok) {
    // 401/403/404 都抛出，调用方 try/catch 处理
    const txt = await r.text().catch(() => '');
    throw new Error(`HTTP ${r.status} ${path}: ${txt.slice(0, 200)}`);
  }
  return r.json();
}


/**
 * 列专题（默认不含软删除）
 * @param {boolean} includeDeleted 是否含回收站里的
 */
export async function listTopics(includeDeleted = false) {
  const qs = includeDeleted ? '?include_deleted=true' : '';
  const r = await _fetchJson('GET', `/api/topics${qs}`);
  return r.topics || [];
}


/**
 * 创建专题（教师新建）
 * @param {string} appTitle 专题名
 * @param {number} dimCount 维度数（1-64）
 * @returns {Promise<{id, appTitle, wsIds, wsPorts, ...}>}
 */
export async function createTopic(appTitle, dimCount) {
  return _fetchJson('POST', '/api/topics', { appTitle, dimCount });
}


/**
 * 查单个专题详情（含 TopicMeta + 所有 DimMeta）
 */
export async function getTopic(topicId) {
  return _fetchJson('GET', `/api/topics/${encodeURIComponent(topicId)}`);
}


/**
 * 软删除专题（移文件到 .trash/，30 天内可恢复）
 */
export async function softDeleteTopic(topicId) {
  return _fetchJson('DELETE', `/api/topics/${encodeURIComponent(topicId)}`);
}


/**
 * 从 .trash/ 恢复专题
 */
export async function restoreTopic(topicId) {
  return _fetchJson(
    'POST',
    `/api/topics/${encodeURIComponent(topicId)}/restore`
  );
}


/**
 * 查专题的文件系统布局 + 各 ws 文件清单
 * @returns {Promise<{exists, topicRoot, wsDirs: {...}}>}
 */
export async function getTopicStorage(topicId) {
  return _fetchJson(
    'GET',
    `/api/topics/${encodeURIComponent(topicId)}/storage`
  );
}


/**
 * 触发总图构建链接（hardlink/symlink sub 文件到 master 目录）
 * P8 追加文件后会用到。
 */
export async function linkMasterFiles(topicId) {
  return _fetchJson(
    'POST',
    `/api/topics/${encodeURIComponent(topicId)}/storage/link-master`
  );
}


/* ============================================================
 * 当前活跃专题的本地持久化（localStorage）
 * ------------------------------------------------------------
 * 设计要点：
 *   - 教师切换专题时，本地记住"当前 topic"，下次打开直接定位
 *   - key 用 `currentTopicId` 单一字段，不存其它（避免数据不一致）
 *   - 旧值无效时（专题被删）由调用方 try/catch 后清掉
 * ============================================================ */
const LS_KEY = 'currentTopicId';

export function getCurrentTopicId() {
  try {
    return localStorage.getItem(LS_KEY) || null;
  } catch {
    return null;
  }
}

export function setCurrentTopicId(topicId) {
  try {
    if (topicId) localStorage.setItem(LS_KEY, topicId);
    else localStorage.removeItem(LS_KEY);
  } catch {
    // 隐私模式可能抛错，忽略
  }
}