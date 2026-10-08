/*
 * ============================================================================
 * src/api/origin.js —— V4 占位（原文回看走 Spring Boot 后端，非 /kb/ 静态目录）
 * ============================================================================
 * V3 时 LightRAG 把转写好的 Markdown 等挂到 /kb/<ws>/__parsed__/
 * V4 时所有文件走 /api/upload + /api/orch/*，无 /kb/ 静态文件
 * 保留本文件 + 函数签名仅供老视图不报错；URL 函数均返空字符串
 *
 * V3 时这些函数是做什么的（保持代码风格一致）:
 *   - kbUrl(ws, filePath)        拼 "转写版文件" 的 URL
 *   - originUrl(filePath)        拼 "_origin 命中后" 的 URL
 *   - baseKey(filePath)          提取短键名
 *   - isBrowserOpenable(filePath) 浏览器能直接打开的文件？
 *   - loadOriginManifest()       读并缓存 /kb/_origin_manifest.json
 *   - openOriginal(filePath, ws) 一站式打开原文
 *
 * V4 不再使用。后续如果需要原文回看，建议：
 *   - Spring Boot 加 GET /api/documents/{id}/raw 端点
 *   - 这个文件加 fetchRaw(docId) 函数返 URL
 *   - TopicView 调用 fetchRaw 即可
 * ============================================================================
 */

const OPENABLE_EXT = ['html', 'htm', 'pdf', 'png', 'jpg', 'jpeg', 'gif', 'webp', 'svg'];

let _originManifest = null;

export function kbUrl(ws, filePath) {
  // V4 不再支持：返空字符串
  return '';
}

export function baseKey(filePath) {
  // 仍保留工具函数（V4 之后如果想从 filePath 抽短名可以复用）
  let b = String(filePath || '');
  b = b.replace(/\\/g, '/');
  b = b.split('/').pop();
  return b.replace(/\.[^./]+$/, '');
}

export function loadOriginManifest() {
  // V4 不再支持：返空对象
  return Promise.resolve({});
}

export function originUrl(filePath) {
  return '';
}

export function isBrowserOpenable(filePath) {
  const name = baseKey(filePath);
  const ext = String(name).split('.').pop().toLowerCase();
  return OPENABLE_EXT.indexOf(ext) >= 0;
}

export async function openOriginal(filePath, ws) {
  // V4 不再支持：返 false 让上层跳 DocView 占位页
  return false;
}
