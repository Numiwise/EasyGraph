/**
 * chat.js —— 与 LightRAG 后端的问答 API（v3 通用化分支）
 * --------------------------------------------------------------
 * 职责：把"问答"相关的 HTTP 调用集中在此。
 *   - streamRag(ws, query, opts, onToken)  RAG 流式问答（按 token 一段一段回调）
 *   - queryData(ws, query, opts)          仅检索（拿到实体 / 关系 / chunks）
 *   - streamLlm(messages, opts, onToken)  纯 LLM 对话（v3.0 P14，不走 RAG）
 *
 * 协议要点：
 *   - 流式响应是 NDJSON（每行一个 JSON 对象），换行 \n 分割
 *     不是 EventSource 那种 data: 前缀的 SSE
 *   - 通用 NDJSON 解析已下沉到 utils/ndjsonStream.js
 *
 * 端口随 workspace 变化（每个 workspace 一个 LightRAG 实例），
 *   通过 utils/lightrag-config.js 的 portOf(ws) 查端口表。
 */
import { portOf } from '../utils/lightrag-config.js';
import { consumeNdjson } from '../utils/ndjsonStream.js';

/* ================== RAG 流式问答 ================== */

/**
 * 流式 RAG 问答。后端每推一段就回调 onToken(delta, full)。
 *
 * 返回：{ response: 全文, references: [], responseTime }
 */
export async function streamRag(ws, query, opts = {}, onToken) {
  // response_type 给 LLM 的"风格"指令。后端 Pydantic 模型规定该字段 <= 256 字符
  const responseType = opts.responseType || (
    '中文直接回答。仅依据所给检索资料整理输出，忠实原文事实，' +
    '严禁编造、严禁上网或凭空补充内容；开门见山，分点论据；' +
    '引用用行内[1][2]，禁止REFxx；不输出思考块、不写开场白；文末不要References清单。'
  );
  if (responseType.length > 256) throw new Error('response_type 超过 256 字符上限，请精简');

  const body = {
    query,
    mode: opts.mode || 'mix',
    include_references: true,
    include_chunk_content: true,
    response_type: responseType,
    top_k: opts.topK != null ? opts.topK : 10,
    chunk_top_k: opts.chunkTopK != null ? opts.chunkTopK : 5
  };

  const res = await fetch('http://127.0.0.1:' + portOf(ws) + '/query/stream', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body)
  });
  if (!res.ok || !res.body) throw new Error('HTTP ' + res.status + ' ' + res.statusText);

  const state = { full: '', references: [], responseTime: null };
  await consumeNdjson(res, {
    on(obj) {
      if (obj.error) throw new Error(obj.error);
      if (Array.isArray(obj.references)) state.references = obj.references;
      if (typeof obj.response === 'string') {
        state.full += obj.response;
        if (onToken) onToken(obj.response, state.full);
      }
      if (obj.response_time != null) state.responseTime = obj.response_time;
    }
  });
  return { response: state.full, references: state.references, responseTime: state.responseTime };
}


/* ================== 仅检索（不调 LLM 生成）================== */

/**
 * 仅检索知识库（不调用 LLM），用于图谱视图：拿到实体/关系/chunks 后前端画图。
 * opts.signal —— AbortController.signal，用于上层"取消请求"。
 * 返回：{ entities, relationships, chunks, references, metadata }
 */
export async function queryData(ws, query, opts = {}) {
  const body = {
    query,
    mode: opts.mode || 'mix',
    top_k: opts.topK != null ? opts.topK : 10,
    chunk_top_k: opts.chunkTopK != null ? opts.chunkTopK : 5
  };
  const res = await fetch('http://127.0.0.1:' + portOf(ws) + '/query/data', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal: opts.signal
  });
  if (!res.ok) throw new Error('HTTP ' + res.status + ' ' + res.statusText);
  const d = await res.json();
  const data = d.data || {};
  return {
    entities: data.entities || [],
    relationships: data.relationships || [],
    chunks: data.chunks || [],
    references: data.references || [],
    metadata: d.metadata || {}
  };
}


/* ================== 纯 LLM 对话（P14）================== */

/**
 * 纯 LLM 流式对话（不走 RAG，不查图谱）。
 *   - 教师出题 / 翻译 / 总结 / 通用问答
 *   - 不暴露 API key 给前端（统一走 Bridge Token）
 *   - 不存 Neo4j ChatRecord（不属于专题对话）
 *
 * 返回：{ response, latency_ms, model, protocol, done }
 */
export async function streamLlm(messages, opts = {}, onToken) {
  const body = {
    messages,
    temperature: opts.temperature,
    max_tokens: opts.max_tokens,
  };
  const res = await fetch('/api/llm/chat/stream', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  if (!res.ok || !res.body) throw new Error('HTTP ' + res.status + ' ' + res.statusText);

  const state = { full: '', latencyMs: null, model: '', protocol: '' };
  await consumeNdjson(res, {
    on(obj) {
      if (obj.error) throw new Error(obj.error);
      if (typeof obj.delta === 'string' && obj.delta) {
        state.full += obj.delta;
        if (onToken) onToken(obj.delta, state.full);
      }
      if (obj.latency_ms != null) state.latencyMs = obj.latency_ms;
      if (obj.model) state.model = obj.model;
      if (obj.protocol) state.protocol = obj.protocol;
    }
  });
  return { response: state.full, latency_ms: state.latencyMs, model: state.model, protocol: state.protocol, done: true };
}