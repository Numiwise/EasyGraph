/*
 * ============================================================================
 * src/api/chunks.js —— V4 占位
 * ============================================================================
 * V3 时 fetchChunk 调 /api/chunk 由后端代理 Qdrant
 * V4 时 chunk 通过 queryData 一起返回，无须单独端点
 * 保留本文件以防老代码引用，统一返回 null
 * ============================================================================
 */

/**
 * fetchChunk —— V3 老接口，V4 不再实现
 *
 * 旧用法：
 *   const pl = await fetchChunk(chunkId, ws);
 *   // pl.content 是 chunk 原文片段
 *
 * V4 替代：调 queryData(topicId, query, opts)，后端一次性返
 *   { entities, relationships, chunks: [{content, ...}], references }
 *
 * @param {string} chunkId  V3 时代的 chunk id（V4 已不识别）
 * @param {string} ws       workspace label（V4 已不识别）
 * @returns {Promise<null>} V4 永远返 null（不报错，老代码调用不崩）
 */
export async function fetchChunk(chunkId, ws) {
    // 直接返 null；不抛错，让老调用方自然走入"没数据"的分支
    return null;
}