/* ============================================================
 * useLightragApi —— barrel re-export（v3 重构后）
 * --------------------------------------------------------------
 * v3 重构：本文件已拆分为以下 4 个职责模块：
 *
 *   frontend/src/api/chat.js      streamRag / queryData / streamLlm
 *   frontend/src/api/chunks.js    fetchChunk
 *   frontend/src/api/origin.js    kbUrl / originUrl / baseKey / isBrowserOpenable /
 *                                  loadOriginManifest / openOriginal
 *   frontend/src/utils/text.js    splitSep
 *
 *   共享 NDJSON 流解析：frontend/src/utils/ndjsonStream.js
 *
 * 本文件保留，作为兼容层（不让老的 `from '../composables/useLightragApi.js'` 路径失效）。
 * 新代码应该直接从上述模块导入以表达清晰意图。
 * ============================================================ */

// 问答（chat）
export { streamRag, queryData, streamLlm } from '../api/chat.js';

// 原文段落（chunks）
export { fetchChunk } from '../api/chunks.js';

// 原文目录（origin）
export {
  kbUrl,
  originUrl,
  baseKey,
  isBrowserOpenable,
  loadOriginManifest,
  openOriginal,
} from '../api/origin.js';

// 文本小工具
export { splitSep } from '../utils/text.js';
