/**
 * chat.js —— V4 与后端的问答 API
 * --------------------------------------------------------------
 * V3 vs V4 变化：
 *   - V3 直接 fetch 9621-9627 端口（每个 workspace 一个端口）
 *   - V4 改成统一走 /api/chat 与 /api/chat/stream，
 *     后端按 topicId/subTopicId 内部转发到对应 LightRAG 容器
 *
 * 协议：
 *   /api/chat/stream 是 SSE（text/event-stream），data: 前缀每行 JSON 一帧
 *   与 V3 的 NDJSON 不同，这里靠 data: 解析
 */
import { API_BASE } from '../utils/lightrag-config.js';

/* ================== 工具：读 SSE 流 ================== */

/**
 * 读 SSE 响应并按帧回调。
 * 流格式：data: {...}\n\n
 */
async function consumeSse(res, onFrame) {
  const reader = res.body.getReader();
  const decoder = new TextDecoder('utf-8');
  let buf = '';
  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    buf += decoder.decode(value, { stream: true });
    // 按双换行切事件
    let idx;
    while ((idx = buf.indexOf('\n\n')) !== -1) {
      const event = buf.slice(0, idx);
      buf = buf.slice(idx + 2);
      // 取出所有 data: 行
      const dataLines = event.split('\n')
        .filter(l => l.startsWith('data:'))
        .map(l => l.slice(5).trim())
        .join('\n');
      if (!dataLines) continue;
      try {
        onFrame(JSON.parse(dataLines));
      } catch {}
    }
  }
}

/* ================== RAG 流式问答（V4 SSE） ================== */

/**
 * 流式 RAG 问答。
 * @param {string} topicId     主题 id
 * @param {string} subTopicId  可选；锁定某子主题，否则取第一个
 * @param {string} query
 * @param {object} opts        { mode: 'rag' | 'llm' | 'hybrid', system: '...' }
 * @param {function} onDelta   (delta, fullText) => void
 * @returns {Promise<{full, mode}>}
 */
export async function streamRag(topicId, query, opts = {}, onDelta) {
  const subTopicId = opts.subTopicId || '';
  const params = new URLSearchParams({ topicId, ...(subTopicId ? { subTopicId } : {}) });
  const url = `${API_BASE}/chat/stream?${params}`;
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      query,
      mode: opts.mode || 'rag',
      system: opts.system || ''
    })
  });
  if (!res.ok || !res.body) throw new Error('HTTP ' + res.status);

  let full = '';
  let workspace = '';
  await consumeSse(res, (frame) => {
    if (frame.workspace) workspace = frame.workspace;
    if (frame.delta) {
      full += frame.delta;
      if (onDelta) onDelta(frame.delta, full);
    } else if (frame.answer) {
      full += frame.answer;
      if (onDelta) onDelta(frame.answer, full);
    } else if (frame.payload && frame.payload.response) {
      // 透传 LightRAG 流式原始 frame
      full += frame.payload.response;
      if (onDelta) onDelta(frame.payload.response, full);
    } else if (frame.type === 'fallback') {
      full = frame.answer || full;
      if (onDelta) onDelta('', full);
    } else if (frame.error) {
      throw new Error(frame.error);
    }
  });
  return { full, workspace, mode: opts.mode || 'rag' };
}

/* ================== 仅检索（拿到 entities/chunks）================== */

/**
 * 同步 RAG 检索（不调 LLM）。返回 { entities, relationships, chunks, references }。
 * V4 后端：POST /api/chat?topicId=xxx&subTopicId=yyy
 * 内部走 LightRagClient.queryData() 返回完整结构。
 */
export async function queryData(topicId, query, opts = {}) {
  const subTopicId = opts.subTopicId || '';
  const params = new URLSearchParams({ topicId, ...(subTopicId ? { subTopicId } : {}) });
  const url = `${API_BASE}/chat?${params}`;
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
  if (!res.ok) throw new Error('HTTP ' + res.status);
  const d = await res.json();
  return {
    entities: d.entities || [],
    relationships: d.relationships || [],
    chunks: d.chunks || [],
    references: d.references || [],
    workspace: d.workspace || '',
    mode: d.mode || 'rag'
  };
}

/* ================== 纯 LLM 流式对话 ================== */

/**
 * 纯 LLM 流式对话（不走 RAG）。
 * V4 直接复用 streamRag 但 mode = 'llm'。
 */
export async function streamLlm(topicId, query, opts = {}, onDelta) {
  return streamRag(topicId, query, { ...opts, mode: 'llm' }, onDelta);
}
