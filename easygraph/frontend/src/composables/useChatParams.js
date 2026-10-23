/**
 * useChatParams —— 对话生成参数（历史轮数 / 温度 / Top-K）的默认值、校验与持久化。
 *
 * 为什么单独抽一个 composable：
 *   1) 两个问答页（QueryView、QueryViewChat）都要用同一套默认值与范围；
 *   2) 默认值属于产品约定（行业常见值），集中一处方便后续统一调整；
 *   3) 用户改过的参数要跨刷新保留，统一在这里读写 localStorage。
 *
 * 行业默认值说明：
 *   - 历史轮数 8：一轮 = 用户 + AI 两条消息，8 轮 ≈ 16 条，兼顾连贯性与 token 成本；
 *   - 温度 0.3：RAG 问答偏事实，比聊天场景的 0.7 更稳定；
 *   - Top-K 8：最终进入提示词的片段条数，5~10 是常见区间。
 */

// localStorage 的 key：带版本号，未来默认值/结构变更时可以平滑迁移
const STORAGE_KEY = 'eg_chat_params_v1';

// 默认值：所有页面共用（冻结对象，防止被误改）
export const CHAT_DEFAULTS = Object.freeze({
  // 历史轮数：0 表示不带历史，只保留摘要
  historyTurns: 8,
  // 采样温度：0 最稳定，1.5 最发散
  temperature: 0.3,
  // 最终证据条数
  topK: 8,
});

// 允许范围：前端滑块与后端夹紧逻辑保持一致
export const CHAT_LIMITS = Object.freeze({
  // 0~20 轮：再多基本都会被摘要压缩，调大只会浪费 token
  historyTurns: { min: 0, max: 20, step: 1 },
  // 0~1.5：再高容易胡编，RAG 场景不建议超过 1.0
  temperature: { min: 0, max: 1.5, step: 0.1 },
  // 1~20 条：过少证据不足，过多会挤占模型上下文
  topK: { min: 1, max: 20, step: 1 },
});

/**
 * 把任意输入夹到合法范围。
 * 前端可能拿到旧版本 localStorage、手工改过的脏值，统一在这里兜底。
 */
export function normalizeChatParams(raw) {
  // 非对象（null / 字符串 / 数组）直接回默认值
  const src = raw && typeof raw === 'object' ? raw : {};
  // 历史轮数：先转数字，NaN 用默认值，再夹区间并取整
  const ht = Number(src.historyTurns);
  // 温度同样处理，保留一位小数避免浮点噪声
  const tp = Number(src.temperature);
  // Top-K 取整
  const tk = Number(src.topK);
  return {
    // 历史轮数
    historyTurns: clampInt(Number.isFinite(ht) ? ht : CHAT_DEFAULTS.historyTurns,
      CHAT_LIMITS.historyTurns.min, CHAT_LIMITS.historyTurns.max),
    // 温度
    temperature: clampFloat(Number.isFinite(tp) ? tp : CHAT_DEFAULTS.temperature,
      CHAT_LIMITS.temperature.min, CHAT_LIMITS.temperature.max),
    // Top-K
    topK: clampInt(Number.isFinite(tk) ? tk : CHAT_DEFAULTS.topK,
      CHAT_LIMITS.topK.min, CHAT_LIMITS.topK.max),
  };
}

/** 读取用户上次保存的参数；任何异常都回默认值，不能让坏 localStorage 把页面搞崩。 */
export function loadChatParams() {
  try {
    // 没存过时 getItem 返回 null，按空对象处理
    const raw = localStorage.getItem(STORAGE_KEY);
    // JSON.parse 失败 / 脏结构都由 normalize 兜底
    return normalizeChatParams(raw ? JSON.parse(raw) : {});
  } catch (e) {
    // 隐私模式 / 存储被禁用时读会抛异常，静默回默认值
    return { ...CHAT_DEFAULTS };
  }
}

/** 保存参数到 localStorage（写失败只影响下次默认值，不影响本次请求）。 */
export function saveChatParams(params) {
  try {
    // 先规范化再存，保证存进去的永远是合法值
    localStorage.setItem(STORAGE_KEY, JSON.stringify(normalizeChatParams(params)));
  } catch (e) {
    // 存储不可用时忽略：本次对话仍使用内存里的参数
  }
}

// 整数夹紧工具
function clampInt(v, min, max) {
  // 先四舍五入成整数，再夹到区间
  return Math.max(min, Math.min(Math.round(v), max));
}

// 浮点夹紧工具
function clampFloat(v, min, max) {
  // 夹紧后保留一位小数，避免 0.30000000000000004 这种展示
  return Number(Math.max(min, Math.min(v, max)).toFixed(1));
}
