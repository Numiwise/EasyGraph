/**
 * ============================================================================
 * utils/ndjsonStream.js —— 一行一行解析 NDJSON 流式响应
 * ============================================================================
 *
 * NDJSON = Newline Delimited JSON。每行是一个 JSON 对象，用 \n 分隔。
 *
 * 与浏览器 EventSource（SSE）不同：这里没有 `data: ` 前缀，纯 JSON 行。
 *
 * 为什么需要手动解析？
 *   - 我们希望"打字机式"地拿到一段一段的回答增量，浏览器内置 fetch
 *     + response.json() 是一次性返回，无法满足。
 *   - 字节可能被多字节字符（如中文）切断在两次 read 之间，所以用
 *     TextDecoder 的 stream: true 模式保持残余字节继续解码。
 *
 * 用法：
 *   const reducer = { on(obj) { console.log(obj) } };   // reducer.on(obj) 每次拿到一个 JSON 对象时调用
 *   await consumeNdjson(res, reducer);
 *
 * 设计原则：
 *   - 半行 / 解析失败 = 跳过该行（向后兼容：服务端偶发换行不规范也能继续）
 *   - 让 reducer 抛出 error 时中止整个流
 * ============================================================================
 */
export async function consumeNdjson(res, reducer) {
    // 防御：响应对象为空 / body 已经用过了 → 报错
    if (!res || !res.body) throw new Error('HTTP empty body');
    // TextDecoder 用于把字节流（Uint8Array）解码成字符串
    // 'utf-8' 编码；后面用 stream: true 模式保留残余字节
    const decoder = new TextDecoder('utf-8');
    // Web Streams API：getReader() 拿到 reader，read() 异步读一段字节
    const stream = res.body.getReader();
    // buf 是"半行"缓冲（如果一行 JSON 被两个 read 切到中间，先存到 buf 后面再拼接）
    let buf = '';
    while (true) {
        // read() 异步返回 { value: Uint8Array, done: boolean }
        // done=true 表示服务端关闭连接
        const { value, done } = await stream.read();
        // done 为真就跳出大循环（流结束）
        if (done) break;
        // 把字节片段接到 buf 后面；stream:true 让内部保留残余字节
        buf += decoder.decode(value, { stream: true });
        // 不断看 buf 里有没有完整的一行（\n 分隔）
        let nl;
        while ((nl = buf.indexOf('\n')) !== -1) {
            // 切出 0..nl 这一段，去掉前后空白
            const line = buf.slice(0, nl).trim();
            // 把 nl+1 之后的内容留在 buf（包含下一行或半行）
            buf = buf.slice(nl + 1);
            // 空行（如服务端偶尔的空 \n）不处理
            if (!line) continue;
            // 尝试 JSON 解析这行；失败就跳过（向后兼容）
            let obj;
            try { obj = JSON.parse(line); } catch (e) { continue; }
            // 把解析出的对象交给 reducer 的 on(obj) 回调
            // reducer 可以选择返 false 来中止后续读取
            const r = reducer.on(obj);
            if (r === false) return;  // reducer 可选地终止后续
        }
        // buf 还残留半行 → 回到 while(true) 等下一次 read() 拼接
    }
}