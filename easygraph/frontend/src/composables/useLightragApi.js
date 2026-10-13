/* ============================================================
 * useLightragApi —— 与后端问答、Qdrant 向量库交互的 HTTP 客户端（V4 适配版）
 * ------------------------------------------------------------
 * 文件作用：
 *   EasyGraph 前端"和后端说话"的统一出口。视图组件不直接写 fetch，
 *   而是调用本文件导出的函数，便于：
 *     1) 统一处理基地址（EasyGraph 走统一 /api 路径，不再分端口）
 *     2) 统一处理流式 SSE 解析、错误抛出
 *     3) 同一份代码在多个 view 中复用（GraphView/QueryView/DocView...）
 *
 * V2.3 → V4 端点变化：
 *   - streamRag：V2.3 直连 lightrag /query/stream（端口 9621-9627）
 *               V4 调 /api/chat/stream?topicId=&subTopicId=（Spring Boot 统一代理）
 *   - queryData：V2.3 调 /query/data；V4 调 /api/chat?topicId=&subTopicId=
 *   - fetchChunk：V2.3 调 /api/chunk；V4 没这端点，返 null
 *   - kbUrl/originUrl/openOriginal 等：V4 没有 /kb/ 静态目录，统一返 ''
 *
 * 对外暴露的函数（按场景分组）：
 *
 *   【问答】
 *     - streamRag(ws, q, opt, onToken)   流式问答（SSE，每帧回调）
 *     - queryData(ws, q, opt)           仅检索（拿到实体 / 关系 / chunks）
 *
 *   【原文回查】（EasyGraph demo 不支持，保留函数签名返 null）
 *     - fetchChunk(chunkId, ws)
 *     - kbUrl(ws, filePath)
 *     - openOriginal(filePath, ws)
 *     - loadOriginManifest()
 *     - isBrowserOpenable(filePath)
 *
 *   【小工具】
 *     - splitSep(s)                      按 LightRAG 约定的 <SEP> 切多来源字符串
 *     - baseKey(filePath)                提取文件名主干
 *
 * ============================================================ */

// 从 utils/lightrag-config.js 引入 SEP 常量
import { SEP } from '../utils/lightrag-config.js';

/* ============================================================
 * 公共 fetch 包装
 * ------------------------------------------------------------
 * 统一走同源 /api/*，由 nginx 反代到 easygraph-backend:11450
 * EasyGraph 调后端问答要带 topicId（EasyGraph 用单 LightRAG 实例，按 topic 隔离）
 * ============================================================ */

/**
 * isPublic() —— V2.3 时代的"是否公网"判断。EasyGraph 已经没有直连模式（统一走反代），
 * 但保留函数以防老代码引用。
 *
 * @returns {boolean}
 */
export function isPublic() {
  if (typeof window === 'undefined') return false;
  const h = window.location.hostname;
  return !(h === '127.0.0.1' || h === 'localhost' || h === '0.0.0.0');
}

/**
 * streamRag(ws, query, opts, onToken) —— 流式问答（SSE）
 * ------------------------------------------------------------
 * EasyGraph 调后端 POST /api/chat/stream（Spring Boot 内部代理到 LightRAG）
 * 注意：
 *   - ws 参数实际是 neo4jLabel（如 g01_people_literature）；EasyGraph 后端接受 topicId/subTopicId 路由
 *   - 我们把 ws 当成"工作区标识"，后端按话题维度拆解
 *   - 响应是 SSE 格式（每帧 data: {...}\n\n），不再是 V2.3 的 NDJSON
 *
 * @param {string} ws workspace label（兼容 V2.3 签名）
 * @param {string} query 用户问题
 * @param {object} opts { mode, subTopicId, system, signal }
 * @param {function} onToken (delta, full) => void
 * @returns {Promise<{response, references, responseTime, workspace}>}
 */
export async function streamRag(ws, query, opts = {}, onToken) {
  // ============ 1) 参数映射：ws → topicId/subTopicId ============
  // V2.3 调用代码：ws 形如 g01_people_literature（Neo4j label）
  // EasyGraph 后端需要 topicId + subTopicId：
  //   - opts.topicId 优先（调用方显式传）
  //   - 否则 demo 主题自动用 't_demo_lychee_v2' 作为 topicId
  //   - ws 作为 subTopicId 段补全（'st_demo_' + ws）
  const topicId = opts.topicId || 't_demo_lychee_v2';
  let subTopicId = opts.subTopicId || '';
  // 只对 g\d{2}_xxx 形式做转换（防止误把任意 ws 当作 demo sub_topic）
  if (!subTopicId && ws && /^g\d{2}_/.test(ws)) {
    subTopicId = 'st_demo_' + ws;
  }

  // ============ 2) 拼 URL ============
  // URLSearchParams 自动 URL-encode（处理 ws/topicId 里的下划线 / 中文）
  const params = new URLSearchParams({ topicId });
  if (subTopicId) params.set('subTopicId', subTopicId);
  const url = '/api/chat/stream?' + params.toString();

  // ============ 3) POST 请求 ============
  // mode 默认 rag（基于图谱）；system 留给调用方传自定义 prompt
  // signal 让外部 AbortController 可以取消请求
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      query,
      mode: opts.mode || 'rag',
      system: opts.system || ''
    }),
    signal: opts.signal
  });
  // 非 200 / body 空都抛
  if (!res.ok || !res.body) throw new Error('HTTP ' + res.status);

  // ============ 4) 累计变量 ============
  let full = '';
  let references = [];
  let responseTime = null;
  let workspace = '';
  // 通道来源（pure-llm / lightrag），由后端 meta 帧带回；前端可据此显示"未检索"
  let source = '';

  // ============ 5) SSE 解析 ============
  // Web Streams API：getReader() 拿到 reader，read() 异步读一段字节
  const reader = res.body.getReader();
  // TextDecoder 把字节（Uint8Array）解码成 UTF-8 字符串
  // stream:true 保留残余字节（多字节字符可能被切断）
  const decoder = new TextDecoder('utf-8');
  // 半帧缓冲：可能收到半个 JSON，下一段拼上
  let buf = '';
  while (true) {
    // 异步读一段字节；done=true 表示服务端关闭连接
    const { value, done } = await reader.read();
    if (done) break;
    // 把这段字节拼到 buf（stream:true 让 decoder 知道可能跨段）
    buf += decoder.decode(value, { stream: true });
    // SSE 帧分隔：\n\n（空行）
    let idx;
    while ((idx = buf.indexOf('\n\n')) !== -1) {
      // 切出当前帧到 event，剩下的继续保留在 buf
      const event = buf.slice(0, idx);
      buf = buf.slice(idx + 2);
      // 把所有 "data: " 起始的行拼起来当 JSON
      const dataLines = event.split('\n')
        .filter(l => l.startsWith('data:'))
        .map(l => l.slice(5).trim())
        .join('\n');
      if (!dataLines) continue;
      let obj;
      try { obj = JSON.parse(dataLines); } catch { continue; }

      // ---- EasyGraph 壳新帧类型（meta / references / delta / stream_end / error）----
      // 后端 ChatController 现在统一发这些 type；优先按 type 分派。
      if (obj.type) {
        // meta 帧：带回 workspace + 通道来源（pure-llm / lightrag）
        if (obj.type === 'meta') {
          if (obj.workspace) workspace = obj.workspace;
          if (obj.source) source = obj.source;
          continue;
        }
        // references 帧：本条回答命中的引用文档列表
        if (obj.type === 'references') {
          if (Array.isArray(obj.references)) references = obj.references;
          continue;
        }
        // delta 帧：增量文本（打字机效果）
        if (obj.type === 'delta' && obj.delta) {
          full += obj.delta;
          if (onToken) onToken(obj.delta, full);
          continue;
        }
        // error 帧：服务端报错 → 抛给调用方
        if (obj.type === 'error') {
          throw new Error(obj.error || '服务端错误');
        }
        // stream_end / 其它 type：忽略（不作为文本）
      }

      // ---- 旧格式兜底（兼容历史帧）----
      // workspace 标签（首帧返回；前端显示"命中哪子图"）
      if (obj.workspace) workspace = obj.workspace;
      // 增量文本（流式打字机效果）；无 type 时才走这里，避免和 delta 帧重复计数
      if (!obj.type && obj.delta) {
        full += obj.delta;
        if (onToken) onToken(obj.delta, full);
      } else if (!obj.type && obj.answer) {
        // 兜底：非流式一次性返 answer
        full += obj.answer;
        if (onToken) onToken(obj.answer, full);
      } else if (!obj.type && obj.payload && obj.payload.response) {
        // 透传 LightRAG 的 NDJSON 帧
        full += obj.payload.response;
        if (onToken) onToken(obj.payload.response, full);
      } else if (!obj.type && obj.error) {
        // 服务端报错的帧 → 抛
        throw new Error(obj.error);
      }
    }
  }
  return { response: full, references, responseTime, workspace, source };
}


/* ============================================================
 * queryData(ws, query, opts) —— 同步检索（不调 LLM 生成）
 * ------------------------------------------------------------
 * EasyGraph 调后端 POST /api/chat（Spring Boot 同步问答端点；mode='rag' 不调 LLM）
 *
 * opts.signal —— 可选 AbortController.signal
 * 返回：{ entities, relationships, chunks, references, metadata, workspace }
 * ============================================================ */
export async function queryData(ws, query, opts = {}) {
  const topicId = opts.topicId || 't_demo_lychee_v2';
  let subTopicId = opts.subTopicId || '';
  if (!subTopicId && ws && /^g\d{2}_/.test(ws)) {
    subTopicId = 'st_demo_' + ws;
  }

  const params = new URLSearchParams({ topicId });
  if (subTopicId) params.set('subTopicId', subTopicId);
  const url = '/api/chat?' + params.toString();

  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      query,
      // 默认 mix（图谱+原文综合）；'llm' 走纯 LLM 通道。后端 normalizeMode 会兜底非法值。
      mode: opts.mode || 'mix',
      system: opts.system || ''
    }),
    signal: opts.signal
  });
  if (!res.ok) throw new Error('HTTP ' + res.status);

  const d = await res.json();
  return {
    entities: d.entities || [],
    relationships: d.relationships || [],
    chunks: d.chunks || [],
    references: d.references || [],
    metadata: d.metadata || {},
    workspace: d.workspace || '',
    // 通道来源（pure-llm / lightrag），纯 LLM 时前端可提示"未检索知识库"
    source: d.source || ''
  };
}


/* ============================================================
 * fetchChunk —— 调后端 /api/chunks/{chunkId}/detail 拿原文
 * ------------------------------------------------------------
 * EasyGraph 后端 ChunkController 提供该端点（LightRagPgClient 直连 lightrag-postgres 拿 content）。
 * 返回 { content, file_path, ... }；UI 端 (ChunkPanel / GraphView populateSegs) 用 .content 显示。
 * ============================================================ */
export async function fetchChunk(chunkId, ws) {
  if (!chunkId) return null;
  try {
    const r = await fetch('/api/chunks/' + encodeURIComponent(chunkId) + '/detail');
    if (!r.ok) return null;
    const j = await r.json();
    if (!j || !j.ok) return null;
    return { content: j.content || '', file_path: j.file_path || '' };
  } catch (e) {
    return null;
  }
}


/* ============================================================
 * kb 静态原文目录相关（EasyGraph 不支持）
 * V2.3 时 lightrag 把 .md 挂到 /kb/<ws>/__parsed__/；V4 没有
 * 这些函数全部返 '' 让 UI 降级。
 * ============================================================ */

/**
 * kbUrl(ws, filePath) —— V2.3 用法；V4 不支持，返 ''
 *
 * @param {string} ws
 * @param {string} filePath
 * @returns {string} EasyGraph 永远返 ''
 */
export function kbUrl(ws, filePath) {
  return '';
}

/**
 * splitSep(s) —— 按 <SEP> 切多来源字符串（EasyGraph 仍兼容 LightRAG 的合并字符串）
 *
 * @param {string} s
 * @returns {string[]}
 */
export function splitSep(s) {
  return String(s || '').split(SEP).map(x => x.trim()).filter(Boolean);
}


/* ============================================================
 * Original 相关（EasyGraph 不支持）
 * ============================================================ */

const OPENABLE_EXT = ['html', 'htm', 'pdf', 'png', 'jpg', 'jpeg', 'gif', 'webp', 'svg'];
let _originManifest = null;

export function loadOriginManifest() {
  return Promise.resolve({});
}

/**
 * baseKey(filePath) —— 提取短键名（EasyGraph 仍可用）
 *
 * @param {string} filePath
 * @returns {string}
 */
export function baseKey(filePath) {
  let b = String(filePath || '');
  b = b.replace(/\\/g, '/');
  b = b.replace(/^.*__parsed__\//, '').replace(/^.*data\/inputs\//, '');
  b = b.split('/').pop();
  return b.replace(/\.[^./]+$/, '');
}

export function originUrl(filePath) {
  return '';
}

export function isBrowserOpenable(filePath) {
  const name = baseKey(filePath);
  const ext = String(name).split('.').pop().toLowerCase();
  return OPENABLE_EXT.indexOf(ext) >= 0;
}

/**
 * openOriginal(filePath, ws) —— 一站式打开原文（EasyGraph 不支持）
 *
 * @param {string} filePath
 * @param {string} ws
 * @returns {Promise<boolean>} EasyGraph 永远返 false（UI 降级到 DocView 占位）
 */
export async function openOriginal(filePath, ws) {
  return false;
}