/*
 * ============================================================================
 * src/utils/lightrag-config.js —— V4 API 路由配置
 * ============================================================================
 *
 * V3 时每个 workspace 一个端口（9621-9627），前端直接 fetch 端口。
 * V4 改成"统一走 Spring Boot 后端 11450，按 topicId/subTopicId
 *   由后端内部转发到对应 LightRAG 实例"。
 *
 *   这样前端只需要知道：
 *     - Vite dev 期间，/api/* 通过 vite.config.js 代理到 11450
 *     - 不需要关心每个 sub_topic 容器的端口
 *
 * ----------------------------------------------------------------------------
 * 端点约定（Spring Boot V4）
 * ----------------------------------------------------------------------------
 *   POST   /api/topics                              创建主题
 *   GET    /api/topics                              主题列表
 *   GET    /api/topics/{id}                         主题详情（含子主题）
 *   DELETE /api/topics/{id}                       软删
 *
 *   POST   /api/upload?topicId=xxx                  上传文件
 *   GET    /api/ingest/{trackId}                    抽取进度
 *
 *   POST   /api/chat?topicId=xxx&subTopicId=yyy     同步回答（rag/llm）
 *   POST   /api/chat/stream?...                      流式 SSE
 *
 *   GET    /api/graph/workspaces                    所有 workspace label
 *   GET    /api/graph/entities?label=xxx&limit=10   采样实体
 *
 *   GET    /api/orch/status                         docker / es / qdrant / redis / pg 状态
 *   POST   /api/orch/provision?subTopicId=xxx      动态起 LightRAG 容器
 *   DELETE /api/orch/{subTopicId}                 销毁容器
 *
 *   GET    /api/orch/es/search?keyword=xxx&index=yy  ES 关键词 demo
 * ============================================================================
 */

// API 基址（Vite dev 下走 proxy；生产 nginx 反代也可）
export const API_BASE = '/api';

// LightRAG 抽取管道返回的多来源分隔符（与 V3 保持一致）
export const SEP = '<SEP>';

/**
 * 简单 fetch 包装：统一 JSON / 错误处理。
 *
 * 用法：
 *   const data = await apiJson('/topics');
 *   const created = await apiJson('/topics', { method: 'POST', body: { ... } });
 *
 * 行为：
 *   - path 以 http 开头 → 当成绝对 URL（不拼 API_BASE）
 *   - 其它 → 自动加 API_BASE 前缀
 *   - 自动加 Content-Type: application/json
 *   - 4xx / 5xx → throw Error('HTTP 500: <body前200字>')
 *   - 204 No Content → 返 null
 *   - application/json → 返 JSON.parse 结果
 *   - 其它 content-type → 返文本
 */
export async function apiJson(path, opts = {}) {
  const url = path.startsWith('http') ? path : API_BASE + path;
  const res = await fetch(url, {
    headers: { 'Content-Type': 'application/json', ...(opts.headers || {}) },
    ...opts,
  });
  if (!res.ok) {
    let body = '';
    try { body = await res.text(); } catch {}
    throw new Error(`HTTP ${res.status}: ${body.slice(0, 200)}`);
  }
  if (res.status === 204) return null;
  const ct = res.headers.get('content-type') || '';
  if (ct.includes('application/json')) return res.json();
  return res.text();
}
