/**
 * 一行一行解析 NDJSON 流式响应。
 * ------------------------------------------------------------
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
 *   const reducer = makeReducer();   // reducer.on(obj) 每次拿到一个 JSON 对象时调用
 *   await consumeNdjson(res, reducer);
 *
 * 设计原则：
 *   - 半行 / 解析失败 = 跳过该行（向后兼容：服务端偶发换行不规范也能继续）
 *   - 让 reducer 抛出 error 时中止整个流
 */
export async function consumeNdjson(res, reducer) {
  if (!res || !res.body) throw new Error('HTTP empty body');
  const decoder = new TextDecoder('utf-8');
  const stream = res.body.getReader();
  let buf = '';  // 半行缓冲
  while (true) {
    const { value, done } = await stream.read();
    if (done) break;
    buf += decoder.decode(value, { stream: true });
    let nl;
    while ((nl = buf.indexOf('\n')) !== -1) {
      const line = buf.slice(0, nl).trim();
      buf = buf.slice(nl + 1);
      if (!line) continue;
      let obj;
      try { obj = JSON.parse(line); } catch (e) { continue; }
      const r = reducer.on(obj);
      if (r === false) return;  // reducer 可选地终止后续
    }
  }
}
