/*
 * docLink.js —— 由「文件路径」定位到「文档详情页」的公共逻辑
 * ----------------------------------------------------------------------------
 * 背景：
 *   LightRAG 的 chunk / 引用只带 file_path（甚至只有 basename），
 *   前端要跳转必须先反查 topic_file.id，才能打开 /doc/{id}。
 *
 * 页面里凡是出现"查看原文"的地方（答案 [n] 引用、图谱节点原文片段、
 * 问答页右侧原文面板）都必须走这里，否则会出现"点了打开文档列表页"的不一致。
 *
 * 导出：
 *   resolveDocIdByPath(fp, topicId) —— 反查文档 id；查不到返回 null
 *   （打开页签统一走各页面已有的 openTab，避免这里再造一套导航）
 */

/**
 * 用文件路径反查 topic_file.id。
 * 先带主题查（同一文件可能归属多个主题，优先当前主题那份），
 * 查不到再去掉主题过滤兜底。
 *
 * @param {string} fp       LightRAG 的 file_path（可带目录前缀，后端按 basename 匹配）
 * @param {string} [topicId] 当前主题 id，可为空
 * @returns {Promise<string|null>}
 */
export async function resolveDocIdByPath(fp, topicId) {
  // 没有路径直接判失败，避免发出无意义的请求
  if (!fp) return null;

  // 单次查询封装：withTopic=true 时带上主题做优先匹配
  const ask = async (withTopic) => {
    // path 必传；topicId 只是优先级提示
    const qs = new URLSearchParams({ path: fp });
    // 同一份文件可能被多个主题引用：优先命中当前主题下的那条
    if (withTopic && topicId) qs.set('topicId', topicId);
    // 后端接口：GET /api/docs/by-file → {ok, id, filename, topicId}
    const r = await fetch('/api/docs/by-file?' + qs.toString());
    // HTTP 失败按"没查到"处理
    if (!r.ok) return null;
    // 解析响应：ok=true 且带 id 才算查到
    const j = await r.json();
    return (j && j.ok && j.id) ? j.id : null;
  };

  try {
    // 第一轮：带主题查
    const hit = await ask(true);
    if (hit) return hit;
    // 第二轮：会话主题与台账主题不一致时，去掉主题过滤再查一次
    return await ask(false);
  } catch (e) {
    // 网络异常 / JSON 解析失败都走兜底，不影响主流程
    return null;
  }
}
