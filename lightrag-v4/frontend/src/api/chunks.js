/**
 * chunks.js —— V4 占位（V4 不再从 Qdrant 取 chunk，前端直接用 RAG 结果）
 * --------------------------------------------------------------
 * V3 时 fetchChunk 调 /api/chunk 由后端代理 Qdrant
 * V4 时 chunk 通过 queryData 一起返回，无须单独端点
 * 保留此文件以防老代码引用，统一返回 null
 */
export async function fetchChunk(chunkId, ws) {
  return null;
}
