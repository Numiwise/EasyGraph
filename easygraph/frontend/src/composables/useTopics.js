/**
 * ============================================================================
 * src/composables/useTopics.js —— Topic CRUD 的 fetch 包装
 * ============================================================================
 *
 * 一句话：把"调后端 /api/topics 系列端点"封装成几个简单 async 函数。
 *
 * 谁 import 它？
 *   - HomeView.vue（createTopic + getTopic + deleteTopic）
 *   - TopicView.vue（getTopic）
 *
 * 关键概念（给初学者看）
 *
 * (1) fetch 二次包装的好处
 *     - 把 headers 默认 Content-Type / Accept 都设好
 *     - 失败统一抛 Error，调用方只用 try/catch
 *
 * (2) body 是 JSON
 *     调 JSON.stringify 序列；headers 'Content-Type': 'application/json'
 *
 * (3) response.ok
 *     fetch 自带，200..299 = true；其余都视为失败
 *
 * ============================================================================
 */

/**
 * 调后端的统一封装。
 *
 * @param {string} url    相对路径（如 '/api/topics/xxx'）
 * @param {object} init   fetch options（method / body / headers）
 * @returns {Promise<object>}   后端 JSON 响应（失败抛 Error）
 */
async function api(url, init = {}) {
    // 默认 headers：告诉后端"我发的是 JSON / 我收的是 JSON"
    // Object.assign(target, src1, src2, ...) 把 src 字段合并到 target，后同名覆盖前
    const headers = Object.assign(
        // 第一个 src：默认的 Content-Type / Accept
        { 'Content-Type': 'application/json', 'Accept': 'application/json' },
        // 第二个 src：调用方传入的额外 headers（没有就空对象）
        init.headers || {}
    );
    // fetch(url, options) 发 HTTP 请求；await 等响应头回来
    // 这里再 Object.assign 把 headers 合并回 init（init.method / body 不变）
    const r = await fetch(url, Object.assign({}, init, { headers }));
    // fetch 的 .ok 是 200..299 的状态码快捷判断
    if (!r.ok) throw new Error('HTTP ' + r.status + ' ' + r.statusText);
    // 后端永远返 JSON
    return await r.json();
}

/**
 * POST /api/topics —— 创建主题（自动调 LLM 拆子主题）。
 *
 * @param {object} body {title, description, sub_topic_strategy}
 * @returns {object} {ok, topic, sub_topics}
 */
export async function createTopic(body) {
    // 调后端 POST /api/topics
    return api('/api/topics', {
        method: 'POST',                            // 明确 POST 方法
        body: JSON.stringify(body)                 // JS 对象 → JSON 字符串（body 字段是字符串）
    });
}

/**
 * GET /api/topics —— 列出全部"未软删"主题。
 * （一般用 useCurrentTopic.refresh()，这里保留函数形态）
 */
export async function listTopics() {
    // 调后端 GET /api/topics（不传 body = GET）
    return api('/api/topics', { method: 'GET' });
}

/**
 * GET /api/topics/{id} —— 单主题详情。
 *
 * @param {string} id topic id
 * @returns {object} {ok, topic, sub_topics}
 */
export async function getTopic(id) {
    // URL 拼接：'/api/topics/' + 't_xxx' = '/api/topics/t_xxx'
    return api('/api/topics/' + id, { method: 'GET' });
}

/**
 * DELETE /api/topics/{id} —— 软删。
 *
 * @param {string} id
 * @returns {object} {ok}
 */
export async function deleteTopic(id) {
    // DELETE 方法（后端只把 status 改成 'deleted'，不真删）
    return api('/api/topics/' + id, { method: 'DELETE' });
}

/**
 * GET /api/topics/{id}/sub_topics —— 列子主题。
 *
 * @param {string} id topic id
 * @returns {object} {ok, count, sub_topics}
 */
export async function listSubTopics(id) {
    // 路径拼接：'/api/topics/' + id + '/sub_topics'
    return api('/api/topics/' + id + '/sub_topics', { method: 'GET' });
}
