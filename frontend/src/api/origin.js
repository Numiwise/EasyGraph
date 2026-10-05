/**
 * origin.js —— kb 静态原文目录 & 原始资料回查（v3 通用化分支）
 * --------------------------------------------------------------
 * 职责：
 *   - 拼出"webviz 转写版文件" / "原始资料"对应的前端 URL
 *   - 在浏览器中代为打开原文（HTML/PDF/图片优先 _origin，否则 .md 当文本看）
 *
 * LightRAG 把转写好的 Markdown 等文件挂到前端服务的 /kb/<ws>/__parsed__/ 下。
 * 原始网页/扫描件放在 /kb/_origin/ 下，由一份 _origin_manifest.json 索引。
 *
 *   kbUrl(ws, filePath)           拼出"转写版文件"的 URL
 *   originUrl(filePath)           拼出"_origin 命中后"的 URL（否则返回 ''）
 *   baseKey(filePath)             把任意完整路径提取成"短键名"（用于查 manifest）
 *   isBrowserOpenable(filePath)   文件后缀浏览器能不能直开？
 *   loadOriginManifest()          读取并缓存 /kb/_origin_manifest.json
 *   openOriginal(filePath, ws)    一站式"打开原文"
 */

// 这些扩展名浏览器可以直接打开渲染（无需依赖外部应用）
const OPENABLE_EXT = ['html', 'htm', 'pdf', 'png', 'jpg', 'jpeg', 'gif', 'webp', 'svg'];

// 在内存里缓存一次 _origin_manifest，避免每次都 fetch
let _originManifest = null;


/**
 * kbUrl(ws, filePath) —— 拼出"webviz 转写版文件"的前端可访问 URL
 *
 * 入参 filePath 通常形如：
 *   "e:\\...\\data\\inputs\\g00_master_all\\__parsed__\\01a-...md"
 *   或：".../data/inputs/g00_master_all/__parsed__/01a-...md"
 */
export function kbUrl(ws, filePath) {
  let base = String(filePath || '');
  base = base.replace(/^.*__parsed__\//, '');
  base = base.replace(/^.*data\/inputs\//, '');
  const encoded = base.split('/').map(encodeURIComponent).join('/');
  return '/kb/' + ws + '/__parsed__/' + encoded;
}


/**
 * baseKey(filePath) —— 把任意完整路径提取成"短键名"（用于查 manifest）
 *   /kb/g00_master_all/__parsed__/01a-妃子笑-...md  →  "01a-妃子笑-..."
 *   规则：去掉路径前缀、去掉扩展名。
 */
export function baseKey(filePath) {
  let b = String(filePath || '');
  b = b.replace(/\\/g, '/');
  b = b.replace(/^.*__parsed__\//, '').replace(/^.*data\/inputs\//, '');
  b = b.split('/').pop();
  return b.replace(/\.[^./]+$/, '');
}


/**
 * loadOriginManifest() —— 读取并缓存 /kb/_origin_manifest.json
 * 返回值是形如 { "01a-妃子笑-xxx": "01a-妃子笑-...html", ... } 的对象。
 */
export function loadOriginManifest() {
  if (_originManifest) return Promise.resolve(_originManifest);
  return fetch('/kb/_origin_manifest.json', { cache: 'no-cache' })
    .then(res => (res.ok ? res.json() : {}))
    .catch(() => ({}))
    .then(m => { _originManifest = m || {}; return _originManifest; });
}


/**
 * originUrl(filePath) —— 计算"原始资料"对应的 URL（_origin 命中则返回，否则返回 ''）
 *   注意：必须先调用 loadOriginManifest() 让 _originManifest 缓存生效，否则永远拿到 ''。
 */
export function originUrl(filePath) {
  const name = _originManifest && _originManifest[baseKey(filePath)];
  return name ? ('/kb/_origin/' + encodeURIComponent(name)) : '';
}


/**
 * isBrowserOpenable(filePath) —— 这个文件浏览器能不能直接打开？
 *   优先用 _origin 命中后的"原始文件名"来判扩展名，否则用 baseKey 自身的扩展名。
 */
export function isBrowserOpenable(filePath) {
  const name = (_originManifest && _originManifest[baseKey(filePath)]) || baseKey(filePath);
  const ext = String(name).split('.').pop().toLowerCase();
  return OPENABLE_EXT.indexOf(ext) >= 0;
}


/**
 * openOriginal(filePath, ws) —— 一站式"打开原文"
 *   业务策略（按优先级）：
 *     1) 先尝试 _origin 命中，且浏览器能直开（HTML/PDF/图片等），就直接打开原始文件。
 *     2) 否则 .docx 等 Office 文件浏览器打不开，返回 false 让上层跳 DocView。
 *     3) 其它情况（主要是 .md）：直接打开 kbUrl() 给浏览器当纯文本看。
 *
 *   返回 true / false 表示"是否成功代为打开新页面"。
 */
export async function openOriginal(filePath, ws) {
  if (!filePath) return false;
  await loadOriginManifest();

  if (isBrowserOpenable(filePath)) {
    const url = originUrl(filePath);
    if (url) { window.open(url, '_blank', 'noopener'); return true; }
  }

  const ext = String(filePath).split('.').pop().toLowerCase();
  if (ext === 'docx' || ext === 'doc') return false;

  const url = kbUrl(ws || '', filePath);
  if (url) { window.open(url, '_blank', 'noopener'); return true; }
  return false;
}