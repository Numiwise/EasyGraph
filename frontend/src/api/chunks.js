/**
 * chunks.js —— 从 Qdrant 取回原文段落（v3 通用化分支）
 * --------------------------------------------------------------
 * 职责：把"取原文 chunk"这一类调用集中。
 *
 *   - fetchChunk(chunkId, ws)   按 chunk 主键 + workspace 取一条 chunk 完整 payload
 *
 * 历史：早期前端直接连 Qdrant(6333) 取数据；现在统一走后端 api-bridge 的
 *   /api/chunk（由后端代理 Qdrant），前端不再暴露任何数据库地址/端口。
 */
import { api } from '../composables/useNeo4j.js';

/**
 * @param {string} chunkId chunk 主键
 * @param {string} ws workspace id（用于消歧）
 * @returns {Promise<Object|null>} payload（含 content/workspace_id/full_doc_id 等），无内容时返回 null
 */
export async function fetchChunk(chunkId, ws) {
  if (!chunkId) return null;
  const d = await api.chunk(chunkId, ws);
  return (d && d.payload) ? d.payload : null;
}