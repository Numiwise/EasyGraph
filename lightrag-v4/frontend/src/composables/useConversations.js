/**
 * ============================================================================
 * src/composables/useConversations.js —— 会话记忆前端封装（V4 通用多主题版）
 * ============================================================================
 *
 * 一句话：把"对后端 /api/conversations/* 的调用"封装成简单 async 函数，
 *        让 QueryView.vue / 新会话侧栏 / 摘要按钮都通过本文件发起请求。
 *
 * 后端能力（见 ConversationController）：
 *   POST   /api/conversations                   创建 / 获取会话
 *   GET    /api/conversations?topicId=xxx       列某主题的会话
 *   PATCH  /api/conversations/{id}              重命名
 *   POST   /api/conversations/{id}/archive      归档
 *   POST   /api/conversations/{id}/summarize    手动触发摘要
 *   GET    /api/conversations/{id}/messages     列所有消息（按 position ASC）
 *
 * 设计要点（V4 会话记忆）：
 *   - 服务端持久化（MySQL.conversation / message 表）
 *   - 轮数控制：超过 memory_turns（默认 12 轮）自动摘要
 *   - 跨设备可看（不依赖 localStorage）
 *   - 摘要 + 最近 N 条原文混合，给 LLM 当上下文（buildMemoryContext）
 *
 * ============================================================================
 */

async function api(url, init = {}) {
    const headers = Object.assign(
        { 'Content-Type': 'application/json', 'Accept': 'application/json' },
        init.headers || {}
    );
    const r = await fetch(url, Object.assign({}, init, { headers }));
    if (!r.ok) {
        const txt = await r.text().catch(() => '');
        throw new Error('HTTP ' + r.status + ' ' + r.statusText + (txt ? ' · ' + txt.slice(0, 120) : ''));
    }
    return await r.json();
}

/**
 * createOrGetConversation —— 首次发问前调一次。
 *
 * @param {object} body { topicId, subTopicId?, title?, conversationId?, memoryTurns? }
 * @returns {Promise<object>} {ok, conversation}
 */
export function createOrGetConversation(body) {
    return api('/api/conversations', {
        method: 'POST',
        body: JSON.stringify(body)
    });
}

/**
 * listConversations —— 列某主题的全部会话（active 状态）。
 *
 * @param {string} topicId
 * @returns {Promise<{ok, conversations, count}>}
 */
export function listConversations(topicId) {
    return api('/api/conversations?topicId=' + encodeURIComponent(topicId), { method: 'GET' });
}

/**
 * renameConversation —— 重命名会话。
 *
 * @param {string} conversationId
 * @param {string} title
 */
export function renameConversation(conversationId, title) {
    return api('/api/conversations/' + encodeURIComponent(conversationId), {
        method: 'PATCH',
        body: JSON.stringify({ title })
    });
}

/**
 * archiveConversation —— 归档（软删）。
 *
 * @param {string} conversationId
 */
export function archiveConversation(conversationId) {
    return api('/api/conversations/' + encodeURIComponent(conversationId) + '/archive', {
        method: 'POST'
    });
}

/**
 * manualSummarize —— 手动触发摘要（前端"立即压缩"按钮）。
 *
 * @param {string} conversationId
 * @returns {Promise<{ok, summary}>}
 */
export function manualSummarize(conversationId) {
    return api('/api/conversations/' + encodeURIComponent(conversationId) + '/summarize', {
        method: 'POST'
    });
}

/**
 * listMessages —— 列某会话的所有消息（按 position ASC）。
 *
 * @param {string} conversationId
 * @returns {Promise<{ok, messages, count}>}
 */
export function listMessages(conversationId) {
    return api('/api/conversations/' + encodeURIComponent(conversationId) + '/messages', {
        method: 'GET'
    });
}

/**
 * 轮数阈值提示（前端 UI 显示）。
 *
 * @param {object} conv  会话对象（含 memory_turns / summary_msg_count）
 * @param {number} msgCount  当前消息数（user+ai）
 * @returns {{shouldSummarize: boolean, percent: number}}
 */
export function summarizationStatus(conv, msgCount) {
    const turns = conv && conv.memoryTurns ? conv.memoryTurns : 12;
    const threshold = turns * 2; // 一轮 = 1 user + 1 ai
    const used = msgCount || 0;
    return {
        shouldSummarize: used > threshold,
        percent: Math.min(100, Math.round((used / threshold) * 100)),
        threshold,
        used
    };
}