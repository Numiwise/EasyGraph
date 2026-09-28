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
 * @param {object} [opts] 可选扩展参数（v3.0 P15）
 * @param {string} [opts.promptProfile='general_zh'] 抽取 Prompt Profile 标识
 * @param {File}   [opts.promptProfileFile] 自定义 Profile 的 .yml 文件（仅 promptProfile='custom' 时使用）
 * @returns {Promise<{id, appTitle, wsIds, wsPorts, ...}>}
 */
export async function createTopic(appTitle, dimCount, opts = {}) {
  const body = { appTitle, dimCount };
  if (opts.promptProfile) body.promptProfile = opts.promptProfile;
  // 注意：File 对象没法走 JSON 序列化给后端；自定义 yml 走单独的上传端点
  // 这里只把标识传给后端；文件上传由 onBuild() / startBuild 流程单独处理
  return _fetchJson('POST', '/api/topics', body);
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


/**
 * 启动专题建图（POST /api/topics/{id}/build）
 *
 * 返回：
 *   { ok: bool, status, scriptPath, message, wsCount, ports, stopScriptPath, error? }
 */
export async function startBuild(topicId) {
  return _fetchJson(
    'POST',
    `/api/topics/${encodeURIComponent(topicId)}/build`
  );
}


/**
 * 查专题建图状态（GET /api/topics/{id}/build/status）—— 前端轮询用
 * 返回：
 *   { ok, status, wsStatus, readyCount, totalCount, allReady }
 */
export async function getBuildStatus(topicId) {
  return _fetchJson(
    'GET',
    `/api/topics/${encodeURIComponent(topicId)}/build/status`
  );
}


/**
 * 上传文件到某个维度（POST /api/topics/{id}/dims/{idx}/files）
 * @param {string} topicId
 * @param {number} dimIdx
 * @param {FileList|File[]} files
 * @returns {Promise<{files: [{filename, status, sha256, size}], wsId}>}
 */
export async function uploadDimFiles(topicId, dimIdx, files) {
  const fd = new FormData();
  for (const f of files) fd.append('files', f, f.name);
  const r = await fetch(
    `/api/topics/${encodeURIComponent(topicId)}/dims/${dimIdx}/files`,
    { method: 'POST', body: fd }
  );
  if (!r.ok) {
    const txt = await r.text().catch(() => '');
    throw new Error(`HTTP ${r.status} 上传失败: ${txt.slice(0, 200)}`);
  }
  return r.json();
}


/**
 * 删除专题（DELETE /api/topics/{id}，软删除）
 */
export async function deleteTopic(topicId) {
  return _fetchJson('DELETE', `/api/topics/${encodeURIComponent(topicId)}`);
}


/**
 * 从回收站恢复（POST /api/topics/{id}/restore）
 */
export async function restoreTopicRemote(topicId) {
  return _fetchJson(
    'POST',
    `/api/topics/${encodeURIComponent(topicId)}/restore`
  );
}


/**
 * 触发 Neo4j 索引创建（一般启动时自动跑，手动重置用）
 */
export async function initSchema() {
  return _fetchJson('GET', '/api/topics/_schema/init');
}


/* ============================================================
 * v3.0 P11：专题文件列表 + 复用候选
 * ------------------------------------------------------------
 * 文件列表按 ws 分组，前端展示用 TopicView。
 * 复用候选：列出"其它专题已抽取过"的 sha256 文件，可复用避免重复抽取。
 * ============================================================ */

/**
 * 列专题的文件清单
 * @param {string} topicId
 * @param {string} [wsId] 可选：只取某个 ws 的文件
 * @returns {Promise<{topicId, files: [{filename,size,sha256,docId,wsId,dimIndex,uploadedAt,globalUploadCount,firstUploadedBy}]}>}
 */
export async function listTopicFiles(topicId, wsId) {
  const qs = wsId ? `?ws_id=${encodeURIComponent(wsId)}` : '';
  return _fetchJson('GET', `/api/topics/${encodeURIComponent(topicId)}/files${qs}`);
}


/**
 * 列"其它专题已抽取过、当前专题还没用"的 sha256 文件
 * @returns {Promise<{topicId, candidates: [{filename,size,sha256,wsId,uploadCount,firstUploadedAt,uploadedByTopicId}]}>}
 */
export async function listReuseCandidates(topicId) {
  return _fetchJson('GET', `/api/topics/${encodeURIComponent(topicId)}/files/reuse-candidates`);
}


/* ============================================================
 * v3.0 P11：ChatRecord（AI 对话记录）CRUD
 * ------------------------------------------------------------
 * 这些端点替代 v2.0 的 localStorage 用法，让对话记录持久化到 Neo4j。
 * QueryView.vue 会切换到这套 API。
 * ============================================================ */

/**
 * 列专题的所有对话（按更新时间倒序）
 * @param {string} topicId
 * @param {string} [wsId] 按 ws 过滤
 */
export async function listChats(topicId, wsId) {
  const qs = wsId ? `?ws=${encodeURIComponent(wsId)}` : '';
  return _fetchJson('GET', `/api/topics/${encodeURIComponent(topicId)}/chats${qs}`);
}


/**
 * 创建新对话
 * @param {string} topicId
 * @param {{wsId, title, messages, entities}} body
 */
export async function createChatRemote(topicId, body) {
  return _fetchJson('POST', `/api/topics/${encodeURIComponent(topicId)}/chats`, body);
}


/**
 * 查单个对话（含 messages + entities）
 */
export async function getChatRemote(topicId, chatId) {
  return _fetchJson('GET', `/api/topics/${encodeURIComponent(topicId)}/chats/${encodeURIComponent(chatId)}`);
}


/**
 * 更新对话（标题 / 追加消息 / 合并实体）—— PATCH 语义，未提供的字段不动
 */
export async function patchChatRemote(topicId, chatId, body) {
  return _fetchJson('PATCH', `/api/topics/${encodeURIComponent(topicId)}/chats/${encodeURIComponent(chatId)}`, body);
}


/**
 * 删除单个对话
 */
export async function deleteChatRemote(topicId, chatId) {
  return _fetchJson('DELETE', `/api/topics/${encodeURIComponent(topicId)}/chats/${encodeURIComponent(chatId)}`);
}


/* ============================================================
 * v3.0 P12：LLM / Embedding 设置（SettingsView 用）
 * ============================================================ */

/** 读设置（key 返回掩码） */
export async function getSettingsApi() {
  return _fetchJson('GET', '/api/settings');
}

/** 写设置（apiKey 是明文；后端自动 Fernet 加密） */
export async function updateSettingsApi(patch) {
  return _fetchJson('PUT', '/api/settings', patch);
}

/** 读系统设置状态（FERNET_KEY / 是否已配置） */
export async function getSettingsStatus() {
  return _fetchJson('GET', '/api/settings/status');
}

/** 测试 LLM 连通 */
export async function testLlmConn() {
  return _fetchJson('POST', '/api/settings/test/llm');
}

/** 测试 Embedding 连通 */
export async function testEmbedConn() {
  return _fetchJson('POST', '/api/settings/test/embedding');
}

/** 一次性返回某 section 的明文 key（前端"显示完整"按钮用） */
export async function revealKeyApi(section, reason = '') {
  return _fetchJson('POST', '/api/settings/reveal-key', { section, reason });
}


/* ============================================================
 * 当前活跃专题的本地持久化（localStorage）
 * ============================================================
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