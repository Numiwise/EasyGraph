/* ============================================================
 * utils/format.js —— 全站共用的展示格式化工具
 * ------------------------------------------------------------
 * 背景：日志 / 台账 / 管线 / 会话等页面都反复需要同一组"把后端数据
 * 变成人话"的函数（时间、耗时、JSON 美化、新开页签…）。
 * 以前这些函数在每个 view 里各抄一份，改一处要翻五个文件。
 * 现在统一收在这里，view 里只 `import { fmtTime } from '../utils/format.js'`。
 * ============================================================ */

/**
 * 时间 → "2026-10-20 14:30:05"
 * 空值返回 '—' 而不是空串，避免表格里出现"看起来像没渲染完"的空白格。
 */
export function fmtTime(t) {
  // 空值返回 '—' 而不是空串，避免表格里出现"看起来像没渲染完"的空白格
  if (!t) return '—';
  // toLocaleString('zh-CN', {hour12:false}) 输出 "2026/10/20 14:30:05" 风格；24 小时制
  // zh-CN + hour12:false 会按浏览器本地时区（这里是 Asia/Shanghai）换算成 24 小时制字符串
  try { return new Date(t).toLocaleString('zh-CN', { hour12: false }); }
  // 非法日期串兜底原样返回，不让整个表格渲染崩掉
  catch { return String(t); }
}

/** 毫秒时间戳 → 同上（AdminStats / AdminLogs 的时间选择器用得到） */
export function fmtMs(ms) {
  // 0/null 都算"未设置"，返回'不限'（0 是合法时间戳起点，但业务上表示未过滤）
  if (!ms) return '不限';
  // Number() 兜底：后端可能把毫秒时间戳序列化成字符串
  // 先转数字再交给 Date，否则字符串时间戳会被当成本地日期文本解析出错
  return new Date(Number(ms)).toLocaleString('zh-CN', { hour12: false });
}

/**
 * 耗时：ms → 人话。null 显示 '—'，不用 0 冒充"瞬间完成"。
 *   < 1s   → 320ms
 *   < 60s  → 12.4s
 *   >= 60s → 3m25s
 */
export function fmtDur(ms) {
  // null/undefined → '—'；不用 0 冒充"瞬间完成"（0 是合法值：真的耗了 0ms）
  if (ms == null) return '—';
  // < 1s 直接显示整数毫秒，避免 "0.3s" 这种精度损失
  if (ms < 1000) return ms + 'ms';
  // 1s ~ 60s 显示一位小数的秒；toFixed 自带四舍五入
  if (ms < 60_000) return (ms / 1000).toFixed(1) + 's';
  // >= 1min 拆成 分+秒：Math.floor 取整分，余数换算成秒并四舍五入
  // 先算出整分钟数，剩下的零头再单独换算成秒
  const m = Math.floor(ms / 60_000);
  // 余数（不足一分钟的部分）除以 1000 得到秒，Math.round 避免出现 59.7s 这种小数尾巴
  const s = Math.round((ms % 60_000) / 1000);
  // 拼成 "3m25s" 这种紧凑格式，日志表格里一列能放下
  return m + 'm' + s + 's';
}

/** JSON 字符串美化；不是合法 JSON 就原样返回（payload 可能是纯文本）。 */
export function prettyJson(s) {
  // 空值返空串，避免 undefined 被 String 化显示在 <pre> 里
  if (!s) return '';
  // 先 parse 再 stringify(indent=2)：一次往返完成校验 + 格式化
  // parse 失败会直接跳到 catch，所以这一行同时承担"是不是合法 JSON"的判断
  try { return JSON.stringify(JSON.parse(s), null, 2); }
  // 纯文本 payload（如 LLM 原始回答）不美化，原样展示
  catch { return s; }
}

/** 日志级别 → Element Plus tag 配色 */
export function levelType(l) {
  // 对象字面量当查表用；查不到（如 TRACE）返空串 = tag 用默认灰色
  // || '' 兜住 undefined：Element Plus 的 type 传 undefined 会报 prop 警告
  return { INFO: 'info', WARN: 'warning', ERROR: 'danger', DEBUG: '' }[l] || '';
}

/** 慢查询阈值：抽取超过 2 分钟标红，一眼看到卡住的任务 */
export function isSlow(ms) {
  // != null 同时排除 null/undefined；0ms 不算慢
  // 严格用 > 而不是 >=：恰好 120 秒属于正常边界，不误报
  return ms != null && ms > 120_000;
}

/**
 * 新开浏览器页签打开 SPA 内的某个路由。
 * hash 模式下必须自己拼 `origin + pathname + '#' + path`，
 * 不能只给 path —— 否则浏览器会把它当成普通 URL 去请求。
 */
export function openTab(path) {
  // 手工拼 hash 路由完整地址 + _blank 新页签；漏掉 origin/pathname 会打开错误域名
  // 服务部署在子路径时，只写 '/' + path 会丢掉子路径前缀，打开 404 页面
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}

/* ============================================================
 * 文档域通用小工具（DocView / TopicInsightsView / DocDetailView 共用）
 * ============================================================ */

/** 文档状态 → 用户语言（不直接暴露英文枚举） */
export function statusText(s) {
  // 三元链查表；兜底 (s || '未知')：既保留未知枚举原文，又兜住 null/undefined
  // 抽取完成：后端 extracted 状态对应前端"已抽取"
  return s === 'extracted' ? '已抽取'
       // 正在抽取：LightRAG 还在处理，页面需要提示用户等待
       : s === 'processing' ? '处理中'
       // 排队中：已入库但还没轮到抽取
       : s === 'pending' ? '待处理'
       // 其余已知状态里只有 failed 需要翻译；未知枚举原样返回，方便排查新状态
       : s === 'failed' ? '失败' : (s || '未知');
}

/** 从文件名取扩展名（统一大写；无后缀 → 'BIN'） */
export function fileExt(name) {
  // 无名字兜底 'BIN'：文件卡片图标需要一个确定值才能渲染
  if (!name) return 'BIN';
  // 只取最后一个 . 后的字母数字段；lowercase 统一，toUpperCase 输出统一大写
  // 正则锚定 $ 保证只取最后一个点后面那段，文件名里带多个点也不会取错
  const m = String(name).toLowerCase().match(/\.([a-z0-9]+)$/);
  // 取到扩展名就转大写，没取到（无后缀/后缀含中文）统一给 'BIN'
  return m ? m[1].toUpperCase() : 'BIN';
}

/** 抽取阶段 → 用户语言（不直接显示 uploading_to_lightrag） */
export function stageText(stage) {
  // 空值单独处理：'未开始' 比空串更清楚
  if (!stage) return '未开始';
  // 查表翻译；新阶段名没进表时兜底显示原始 stage（宁可见英文也不见空白）
  // 用对象字面量当映射表，key 是后端返回的英文阶段名
  return ({
    // 初始化：任务刚创建，还没开始读文件
    init: '初始化',
    // 上传中：浏览器→后端的文件传输阶段
    uploading: '上传中',
    // 读文件：后端解析原始文档内容
    reading: '读文件',
    // 分类归属：判断文档属于哪个主题/子图
    classifying: '分类归属',
    // 抽取中：已交给 LightRAG 做实体关系抽取，最耗时的阶段
    uploading_to_lightrag: '抽取中',
    // 完成：抽取成功，实体关系已入库
    done: '完成',
    // 失败：抽取出错，需要去日志中心看原因
    failed: '失败'
  // 用 [stage] 取值，查不到返回 undefined，再由 || stage 兜底成原始英文名
  })[stage] || stage;
}
