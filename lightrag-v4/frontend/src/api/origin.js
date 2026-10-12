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

// 浏览器能直接打开的图片/PDF/HTML 文件后缀白名单
const OPENABLE_EXT = ['html', 'htm', 'pdf', 'png', 'jpg', 'jpeg', 'gif', 'webp', 'svg'];

// V3 时缓存 _origin_manifest.json（每个文件 _origin 路径），V4 不再需要
let _originManifest = null;

/**
 * kbUrl —— 拼"转写版文件"的 URL（V3 用法）
 *
 * V4 不再支持；为兼容老视图调用，这里直接返空字符串。
 *
 * @param {string} ws       workspace 标签（V4 已无意义）
 * @param {string} filePath  文件相对路径（V4 已无意义）
 * @returns {string}         V4 永远返 ''
 */
export function kbUrl(ws, filePath) {
    // V4 不再支持：返空字符串
    return '';
}

/**
 * baseKey —— 从 filePath 抽短键名
 *
 * 例：
 *   baseKey('/a/b/c/d.md') → 'd'
 *   baseKey('foo.docx')    → 'foo'
 *
 * 注意：保留这个工具函数实现，V4 之后如果想从 filePath 抽短名可以复用。
 *
 * @param {string} filePath  路径或文件名
 * @returns {string}         去掉目录前缀和扩展名的短名
 */
export function baseKey(filePath) {
    // 转成字符串（null/undefined 兜底成 ''）
    let b = String(filePath || '');
    // 把 Windows 反斜杠 \ 替换成正斜杠 /（统一分隔符）
    b = b.replace(/\\/g, '/');
    // 取最后一段（pop() 取数组最后一个，split 后是数组）
    b = b.split('/').pop();
    // 把最后一个 .xxx 扩展名删掉（regex: \.[^./]+$ 匹配最后一个点+非点斜杠字符）
    return b.replace(/\.[^./]+$/, '');
}

/**
 * loadOriginManifest —— V3 读 /kb/_origin_manifest.json 的函数（V4 不再支持）
 *
 * V4 改返空对象，让老代码 fallback 到"无原始文件"分支不报错。
 *
 * @returns {Promise<object>} V4 永远返 {}
 */
export function loadOriginManifest() {
    // V4 不再支持：返空对象
    return Promise.resolve({});
}

/**
 * originUrl —— 拼"_origin 命中后"的 URL（V3 用法）
 *
 * V4 不再支持；为兼容老视图调用，这里直接返空字符串。
 *
 * @param {string} filePath  原文相对路径（V4 已无意义）
 * @returns {string}         V4 永远返 ''
 */
export function originUrl(filePath) {
    return '';
}

/**
 * isBrowserOpenable —— 浏览器能不能直接打开这个文件？
 *
 * 判断逻辑：取出 filePath 的扩展名（小写），查 OPENABLE_EXT 白名单。
 *
 * @param {string} filePath  文件路径
 * @returns {boolean}        true 表示浏览器能渲染（图片 / PDF / HTML）
 */
export function isBrowserOpenable(filePath) {
    // 先取短名（去掉目录前缀），再取最后一段后的扩展名
    const name = baseKey(filePath);
    // split('.').pop() 取最后一段（如 'd.tar.gz' → 'gz'）
    const ext = String(name).split('.').pop().toLowerCase();
    // indexOf(ext) >= 0 表示扩展名在白名单里
    return OPENABLE_EXT.indexOf(ext) >= 0;
}

/**
 * openOriginal —— 一站式打开原文（V3 用法）
 *
 * V4 不再支持：返 false 让上层跳 DocView 占位页（docUrl 给一个友好提示）。
 *
 * @param {string} filePath  原文相对路径（V4 已无意义）
 * @param {string} ws        workspace 标签（V4 已无意义）
 * @returns {Promise<boolean>} V4 永远返 false
 */
export async function openOriginal(filePath, ws) {
    // V4 不再支持：返 false 让上层跳 DocView 占位页
    return false;
}