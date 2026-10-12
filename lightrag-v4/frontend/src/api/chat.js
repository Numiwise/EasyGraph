/*
 * ============================================================================
 * src/api/chat.js —— V4 与后端问答接口
 * ============================================================================
 *
 * V3 vs V4 端点变化：
 *   - V3 直接 fetch 9621-9627 端口（每个 workspace 一个端口）
 *   - V4 改成统一走 /api/chat 与 /api/chat/stream
 *   - 后端按 topicId/subTopicId 内部转发到对应 LightRAG 容器
 *
 * ----------------------------------------------------------------------------
 * 协议
 * ----------------------------------------------------------------------------
 *   /api/chat/stream 是 SSE（text/event-stream），data: 前缀每行 JSON 一帧
 *   与 V3 的 NDJSON 不同，这里靠 data: 解析
 *
 * ----------------------------------------------------------------------------
 * 主要 API
 * ----------------------------------------------------------------------------
 *   streamRag(topicId, query, opts, onDelta)
 *     流式 RAG 问答
 *
 *   queryData(topicId, query, opts)
 *     同步 RAG 检索（拿 entities / relationships / chunks / references）
 *
 *   streamLlm(topicId, query, opts, onDelta)
 *     纯 LLM 流式（mode='llm'）
 * ============================================================================
 */

// API_BASE —— 从 utils/lightrag-config.js 导出的"API 根路径"
//   Vite dev 下走 proxy（/api）；生产日也可由 nginx 反代
//   实际写 fetch 时直接拼 URL：fetch(API_BASE + '/chat/stream?...' )
import { API_BASE } from '../utils/lightrag-config.js';

/* ================== 工具：读 SSE 流 ================== */

/**
 * 读 SSE 响应并按帧回调。
 *
 * SSE 格式：
 *   data: {"delta":"..."}\n\n
 *   data: {"workspace":"g01_xxx"}\n\n
 *   ...
 *   <blank line>  ← 帧分隔符
 *
 * 这是一个 async generator，调用方用 for-await-of 迭代。
 */
async function* consumeSse(res) {
    // Web Streams API：拿到 reader 后能异步一段一段读 body
    const reader = res.body.getReader();
    // 把 Uint8Array 字节流解码成字符串（utf-8；stream:true 模式保留残余字节）
    const decoder = new TextDecoder('utf-8');
    // 半帧缓冲：\n\n 切出来的事件可能跨两次 read
    let buf = '';
    while (true) {
        // read() 返回 { value: Uint8Array, done: boolean }
        const { value, done } = await reader.read();
        // done=true 表示服务端关闭流；跳出大循环
        if (done) break;
        // 把刚读到的字节拼到 buf 后面
        buf += decoder.decode(value, { stream: true });
        // 用 \n\n 切事件（SSE 标准：事件之间用空行分隔）
        let idx;
        while ((idx = buf.indexOf('\n\n')) !== -1) {
            // 切出 idx 之前作为一个完整事件
            const event = buf.slice(0, idx);
            // 把 idx+2 之后留在 buf（含下一事件或半事件）
            buf = buf.slice(idx + 2);
            // 把所有 "data: " 起始的行拼起来当 JSON 解析
            // SSE 里一个事件可以有多个 data: 行（多行 JSON）；这里按多行拼
            const dataLines = event.split('\n')
                .filter(l => l.startsWith('data:'))        // 只取 data: 行
                .map(l => l.slice(5).trim())               // 去掉 "data:" 前缀
                .join('\n');                                // 多行拼接
            // 空事件（如心跳注释）跳过
            if (!dataLines) continue;
            // yield 是 async generator 的关键字：每 yield 一次就返一个值给 for-await-of
            // 解析失败则静默跳过（向后兼容服务端偶发不规范输出）
            try { yield JSON.parse(dataLines); } catch {}
        }
        // buf 还有残余半帧 → 回到 while 等下一次 read() 拼接
    }
}

/* ================== RAG 流式问答（V4 SSE） ================== */

/**
 * 流式 RAG 问答。
 *
 * @param {string} topicId     主题 id
 * @param {string} query       用户问题
 * @param {object} opts        { subTopicId, mode: 'rag'|'llm', system: '...' }
 * @param {function} onDelta   (delta, fullText) => void
 * @returns {Promise<{full, workspace, mode}>}
 */
export async function streamRag(topicId, query, opts = {}, onDelta) {
    // 取 subTopicId（可能为空串）：用于把请求路由到对应 LightRAG 子容器
    const subTopicId = opts.subTopicId || '';
    // URLSearchParams 帮你拼 "?topicId=xxx&subTopicId=yyy"
    // subTopicId 为空时不加这个参数（条件展开）
    const params = new URLSearchParams({ topicId, ...(subTopicId ? { subTopicId } : {}) });
    // 模板字符串拼 URL：/api/chat/stream?topicId=...
    const url = `${API_BASE}/chat/stream?${params}`;

    // POST 请求：把 query / mode / system 写 body
    const res = await fetch(url, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
            query,                              // 用户问题
            mode: opts.mode || 'rag',           // 模式：rag / llm
            system: opts.system || ''           // 系统提示（可选）
        })
    });
    // HTTP 非 200..299 或 body 缺失都视为失败
    if (!res.ok || !res.body) throw new Error('HTTP ' + res.status);

    // 累计"到目前为止收到的完整文本"（拼接所有 delta 帧）
    let full = '';
    // 命中 workspace label（首帧会返，用于 UI 显示"用了哪个子容器"）
    let workspace = '';
    // for-await-of 异步迭代 SSE 帧
    for await (const frame of consumeSse(res)) {
        // 1) 首帧 workspace 标签
        if (frame.workspace) workspace = frame.workspace;
        // 2) 增量文本（流式输出的打字机增量）
        if (frame.delta) {
            full += frame.delta;
            // 调用方每收到一帧就更新 UI（打字机效果）
            if (onDelta) onDelta(frame.delta, full);
        } else if (frame.answer) {
            // 整段一次性（兜底分支）
            full += frame.answer;
            if (onDelta) onDelta(frame.answer, full);
        } else if (frame.payload && frame.payload.response) {
            // 透传 LightRAG 的 NDJSON 原始帧（payload.response 是它原始增量）
            full += frame.payload.response;
            if (onDelta) onDelta(frame.payload.response, full);
        } else if (frame.type === 'fallback') {
            // LLM 失败兜底：把全段 answer 直接覆写
            full = frame.answer || full;
            if (onDelta) onDelta('', full);
        } else if (frame.error) {
            // 服务端报错的帧 → 抛 Error 让外层 catch
            throw new Error(frame.error);
        }
    }
    // 流结束：返回汇总
    return { full, workspace, mode: opts.mode || 'rag' };
}

/* ================== 仅检索（拿到 entities/chunks）================== */

/**
 * 同步 RAG 检索（不调 LLM）。
 * V4 后端 POST /api/chat?topicId=xxx&subTopicId=yyy
 * 内部走 LightRagClient.queryData() 返回完整结构。
 */
export async function queryData(topicId, query, opts = {}) {
    // 同 streamRag：取 subTopicId 用于路由
    const subTopicId = opts.subTopicId || '';
    // 拼 URL：/api/chat?topicId=...&subTopicId=...
    const params = new URLSearchParams({ topicId, ...(subTopicId ? { subTopicId } : {}) });
    const url = `${API_BASE}/chat?${params}`;

    // 同步 POST 请求
    const res = await fetch(url, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
            query,                              // 用户问题
            mode: opts.mode || 'rag',
            system: opts.system || ''
        }),
        // signal 用于外部 abort（调用方取消请求时用 AbortController）
        signal: opts.signal
    });
    // HTTP 错误直接抛
    if (!res.ok) throw new Error('HTTP ' + res.status);
    // 反序列化响应
    const d = await res.json();
    // 把后端返的字段映射成前端友好的对象（缺字段时用空数组兜底）
    return {
        entities: d.entities || [],             // 检索到的实体
        relationships: d.relationships || [],   // 实体关系
        chunks: d.chunks || [],                 // 原文片段
        references: d.references || [],         // 引用编号
        workspace: d.workspace || '',           // 命中的 workspace label
        mode: d.mode || 'rag'                   // 实际生效的模式
    };
}

/* ================== 纯 LLM 流式对话 ================== */

/**
 * 纯 LLM 流式（mode='llm'）。
 * V4 直接复用 streamRag 但传 mode='llm'。后端 ChatController 会走纯 LLM 分支。
 */
export async function streamLlm(topicId, query, opts = {}, onDelta) {
    // 直接转发：把 opts.mode 强行改成 'llm'，其余透传
    return streamRag(topicId, query, { ...opts, mode: 'llm' }, onDelta);
}
