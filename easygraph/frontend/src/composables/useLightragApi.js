/* ============================================================
 * useLightragApi —— 与后端问答、Qdrant 向量库交互的 HTTP 客户端（适配版）
 * ------------------------------------------------------------
 * 文件作用：
 *   EasyGraph 前端"和后端说话"的统一出口。视图组件不直接写 fetch，
 *   而是调用本文件导出的函数，便于：
 *     1) 统一处理基地址（EasyGraph 走统一 /api 路径，不再分端口）
 *     2) 统一处理流式 SSE 解析、错误抛出
 *     3) 同一份代码在多个 view 中复用（GraphView/QueryView/DocView...）
 *
 * → 端点变化：
 *   - streamRag：直连 lightrag /query/stream（端口 9621-9627）
 *               调 /api/chat/stream?topicId=&subTopicId=（Spring Boot 统一代理）
 *   - queryData：调 /query/data；调 /api/chat?topicId=&subTopicId=
 *   - fetchChunk：调 /api/chunk；没这端点，返 null
 *   - kbUrl/originUrl/openOriginal 等：没有 /kb/ 静态目录，统一返 ''
 *
 * 对外暴露的函数（按场景分组）：
 *
 *   【问答】
 *     - streamRag(ws, q, opt, onToken)   流式问答（SSE，每帧回调）
 *     - queryData(ws, q, opt)           仅检索（拿到实体 / 关系 / chunks）
 *
 *   【原文回查】（EasyGraph demo 不支持，保留函数签名返 null）
 *     - fetchChunk(chunkId, ws)
 *     - kbUrl(ws, filePath)
 *     - openOriginal(filePath, ws)
 *     - loadOriginManifest()
 *     - isBrowserOpenable(filePath)
 *
 *   【小工具】
 *     - splitSep(s)                      按 LightRAG 约定的 <SEP> 切多来源字符串
 *     - baseKey(filePath)                提取文件名主干
 *
 * ============================================================ */

// 从 utils/lightrag-config.js 引入 SEP 常量
import { SEP } from '../utils/lightrag-config.js';

/* ============================================================
 * 公共 fetch 包装
 * ------------------------------------------------------------
 * 统一走同源 /api/*，由 nginx 反代到 easygraph-backend:11450
 * EasyGraph 调后端问答要带 topicId（EasyGraph 用单 LightRAG 实例，按 topic 隔离）
 * ============================================================ */

/**
 * isPublic() —— 时代的"是否公网"判断。EasyGraph 已经没有直连模式（统一走反代），
 * 但保留函数以防老代码引用。
 *
 * @returns {boolean}
 */
export function isPublic() {
  // SSR 环境（无 window）下直接视为非公网，避免访问 undefined 抛错
  if (typeof window === 'undefined') return false;
  // location.hostname 是当前访问的域名；只有明确是本机回环地址才算非公网
  const h = window.location.hostname;
  // 取反返回：回环地址视为"非公网"，其余域名（含内网域名）都按公网口径处理
  return !(h === '127.0.0.1' || h === 'localhost' || h === '0.0.0.0');
}

/**
 * streamRag(ws, query, opts, onToken) —— 流式问答（SSE）
 * ------------------------------------------------------------
 * EasyGraph 调后端 POST /api/chat/stream（Spring Boot 内部代理到 LightRAG）
 * 注意：
 *   - ws 参数实际是 neo4jLabel（如 g01_people_literature）；EasyGraph 后端接受 topicId/subTopicId 路由
 *   - 我们把 ws 当成"工作区标识"，后端按话题维度拆解
 *   - 响应是 SSE 格式（每帧 data: {...}\n\n），不再是 的 NDJSON
 *
 * @param {string} ws workspace label（兼容 签名）
 * @param {string} query 用户问题
 * @param {object} opts { mode, subTopicId, system, signal }
 * @param {function} onToken (delta, full) => void
 * @returns {Promise<{response, references, responseTime, workspace, source, qaId}>}
 *   qaId —— 本轮问答的 qa_trace 主键（后端 stream_end 帧回带）；
 *   前端"看 AI 走过的图"按钮靠它拼 /graph?topicId=xxx&qaTraceId=yyy
 */
export async function streamRag(ws, query, opts = {}, onToken) {
  // ============ 1) 参数映射：ws → topicId/subTopicId ============
  // 只有一张 LightRAG 大图（workspace=all_topics），主题过滤由壳按 topicId/subTopicId 完成。
  //   - topicId 由调用方显式传（当前主题 tab）；未传时后端按"全部主题"处理
  //   - subTopicId 也由调用方显式传（当前子图 tab），不再从 ws 反推
  const topicId = opts.topicId || '';
  // 子主题 tab 的 id；空串表示这次提问不过滤子图
  const subTopicId = opts.subTopicId || '';
  // topicIds（新增）：跨主题提问时传多个主题 id（数组）。
  //   后端契约（ChatController）：topicIds 优先于 topicId；缺省时退化为 [topicId]。
  //   多选 → URL 传 topicIds=a,b,c（走 all_topics 大图）；单选 → 维持 topicId 单值不变。
  const topicIds = Array.isArray(opts.topicIds)
    // 只保留非空字符串：脏值（null / 空白）拼进 URL 会让后端把整串参数判为非法
    ? opts.topicIds.filter(x => typeof x === 'string' && x.trim()) : [];

  // ============ 2) 拼 URL ============
  // URLSearchParams 自动 URL-encode（处理 ws/topicId 里的下划线 / 中文）
  const params = new URLSearchParams();
  // 多选主题优先：逗号拼接后一个参数带多值，后端走跨主题大图检索
  if (topicIds.length) params.set('topicIds', topicIds.join(','));
  // 没多选时退化到单主题参数；两者都没有就是不限主题
  else if (topicId) params.set('topicId', topicId);
  // 子主题过滤：只在用户选了某个子图 tab 时才带
  if (subTopicId) params.set('subTopicId', subTopicId);
  // 拼成流式问答端点；params 已完成编码，直接字符串拼接即可
  const url = '/api/chat/stream?' + params.toString();

  // ============ 3) POST 请求 ============
  // mode 默认 rag（基于图谱）；system 留给调用方传自定义 prompt
  // signal 让外部 AbortController 可以取消请求（用户点"停止回答"时用）
  const res = await fetch(url, {
    // 流式问答用 POST，body 承载 query/mode/system
    method: 'POST',
    // 必须声明，否则后端 415 拒收
    headers: { 'Content-Type': 'application/json' },
    // 请求体：问题 + 检索模式 + 系统提示 + 多主题数组
    body: JSON.stringify({
      // 用户原始问题
      query,
      // 检索模式兜底 rag，防止 undefined 传给后端
      mode: opts.mode || 'rag',
      // 空串兜底：后端模板要求该字段存在
      system: opts.system || '',
      // 历史轮数（0 = 不带历史，只保留摘要）
      ...(opts.historyTurns != null ? { historyTurns: opts.historyTurns } : {}),
      // 采样温度（用户可调）
      ...(opts.temperature != null ? { temperature: opts.temperature } : {}),
      // 最终进入提示词的片段条数（用户可调）
      ...(opts.topK != null ? { topK: opts.topK } : {}),
      // 多主题：body 数组再传一份（后端 URL 参数与 body 二选一，双路一致防丢失）
      ...(topicIds.length ? { topicIds } : {})
    // 关闭请求体对象；body 必须是已序列化的字符串，fetch 不会自动转换
    }),
    // 外部取消信号：用户点"停止回答"时 AbortController 让这次 fetch 直接抛 AbortError
    signal: opts.signal
  });
  // 非 200 / body 空都抛：body 为 null 时后面 getReader() 会直接 TypeError
  if (!res.ok || !res.body) throw new Error('HTTP ' + res.status);

  // ============ 4) 累计变量 ============
  let full = '';
  // 命中的引用文档列表，由 references 帧带回；面板"来源"区渲染它
  let references = [];
  // 后端耗时（毫秒）；目前后端不一定回，先留 null 占位
  let responseTime = null;
  // 实际命中的 workspace 标签，meta 帧带回后显示"命中哪张图"
  let workspace = '';
  // 通道来源（pure-llm / lightrag），由后端 meta 帧带回；前端可据此显示"未检索"
  let source = '';
  // 本轮问答的 qa_trace 主键，由后端 stream_end 帧带回。
  // 前端每条 AI 回答下方的"看 AI 走过的图"按钮靠它拼 /graph?qaTraceId=xxx，
  // 没有它按钮就永远不显示（此前 ChatPane 的 v-if="m.qaId" 恒为 false）。
  let qaId = '';
  // 返回值在函数尾部组装：response/references/responseTime/workspace/source/qaId

  // ============ 5) SSE 解析 ============
  // Web Streams API：getReader() 拿到 reader，read() 异步读一段字节
  const reader = res.body.getReader();
  // TextDecoder 把字节（Uint8Array）解码成 UTF-8 字符串
  // stream:true 保留残余字节（多字节字符可能被切断）
  const decoder = new TextDecoder('utf-8');
  // 半帧缓冲：可能收到半个 JSON，下一段拼上
  let buf = '';
  // 无限循环读流：靠 done 标志跳出，直到服务端把连接关掉
  while (true) {
    // 异步读一段字节；done=true 表示服务端关闭连接
    const { value, done } = await reader.read();
    // 读完就跳出：不 break 会继续 read 已关闭的流，拿到一堆 undefined
    if (done) break;
    // 把这段字节拼到 buf（stream:true 让 decoder 知道可能跨段）
    buf += decoder.decode(value, { stream: true });
    // SSE 帧分隔：\n\n（空行）
    let idx;
    // 缓冲里可能一次来了多帧，循环把能切出来的都切完
    while ((idx = buf.indexOf('\n\n')) !== -1) {
      // 切出当前帧到 event，剩下的继续保留在 buf
      const event = buf.slice(0, idx);
      // 丢掉已消费的两字节分隔符，剩余部分留给下一次切分
      buf = buf.slice(idx + 2);
      // 把所有 "data: " 起始的行拼起来当 JSON
      const dataLines = event.split('\n')
        // 只认 data: 开头的行（SSE 还有 event:/id: 等字段，这里用不到）
        .filter(l => l.startsWith('data:'))
        // 去掉 "data:" 这 5 个字符并 trim，得到纯 JSON 文本
        .map(l => l.slice(5).trim())
        // 多行 data 用换行拼回去（规范允许一个事件拆成多行 data）
        .join('\n');
      // 空帧（心跳/注释行）直接跳过，不浪费一次 JSON.parse
      if (!dataLines) continue;
      // JSON.parse 单帧包 try：坏帧（后端异常输出）只丢这一帧，不能让整条流崩掉
      let obj;
      // 解析失败就 continue 处理下一帧：半包/脏帧不该中断整段回答
      try { obj = JSON.parse(dataLines); } catch { continue; }

      // ---- EasyGraph 壳新帧类型（meta / references / delta / stream_end / error）----
      // 后端 ChatController 现在统一发这些 type；优先按 type 分派。
      if (obj.type) {
        // meta 帧：带回 workspace + 通道来源（pure-llm / lightrag）
        if (obj.type === 'meta') {
          // meta 里有 workspace 就记下，用于 UI 显示"这次命中哪张图"
          if (obj.workspace) workspace = obj.workspace;
          // 通道来源：pure-llm 表示没走检索，前端可提示"未使用知识库"
          if (obj.source) source = obj.source;
          // meta 只是元信息，不含正文，处理完立刻进入下一帧
          continue;
        }
        // references 帧：本条回答命中的引用文档列表
        if (obj.type === 'references') {
          // 只接受数组：后端若回特例对象，直接忽略避免下游把它的每个字符当引用
          if (Array.isArray(obj.references)) references = obj.references;
          // 引用帧处理完即结束，不参与正文拼接
          continue;
        }
        // delta 帧：增量文本（打字机效果）；累加进 full 并回调，UI 据此追加渲染
        if (obj.type === 'delta' && obj.delta) {
          // 把增量拼到全文；full 是最终返回值，也是回传给 UI 的累积文本
          full += obj.delta;
          // onToken 缺省时只累计不渲染
          if (onToken) onToken(obj.delta, full);
          // 增量帧只做追加，不再走后面的旧格式兜底
          continue;
        }
        // stage 帧（新增）：后端真实管线阶段（召回/过滤/合并/重排/生成）。
        //   调用方传 opts.onStage 即可把"当前阶段 + 计数"显示在状态栏，
        //   这才是"整条链路可监控"的前端入口（不再靠猜进度）。
        if (obj.type === 'stage') {
          // 整帧原样交给调用方，因为它含阶段名与计数，前端不需要再挑字段
          if (opts.onStage) opts.onStage(obj);
          // 阶段帧只是进度通知，不产生正文
          continue;
        }
        // evidence 帧（新增）：过滤后的证据子图（实体/关系），供右侧图渲染
        if (obj.type === 'evidence') {
          // 空证据兜底成 {}：调用方渲染图时不用再判 null
          if (opts.onEvidence) opts.onEvidence(obj.evidence || {});
          // 证据帧只喂图，不参与回答文本
          continue;
        }
        // error 帧：服务端报错 → 抛给调用方（带友好消息 + 兜底文案）；
        // 不 continue 不抛的话错误会被当普通帧吞掉，用户看到"回答突然中断"
        if (obj.type === 'error') {
          // 把 code/adminHint/audience/fallback 挂到 Error 上，调用方按 audience 决定展示哪段文案
          const err = new Error(obj.message || '服务端错误');
          // 错误码：调用方按 code 做分支（如上下文超限可提示缩短问题）
          err.code = obj.code || 'UNKNOWN';
          // 给管理员看的排查提示，普通用户不展示
          err.adminHint = obj.adminHint || '';
          // 这段文案该给谁看：user 直显、admin 只进日志
          err.audience = obj.audience || 'user';
          // 兜底话术：后端建议的"退一步"提示，前端可直接展示
          err.fallback = obj.fallback || '';
          // 打标：调用方据此区分"接口业务错误"与"网络异常"
          err.isApiError = true;
          // 抛出去终止整个流：错误帧之后的内容都不该再当作正常回答
          throw err;
        }
        // stream_end 帧：流正常结束。顺带取本轮 qa_trace 主键（后端在落库后回带）。
        //   前端"看 AI 走过的图"按钮靠它拼 /graph?topicId=xxx&qaTraceId=yyy。
        if (obj.type === 'stream_end') {
          // 有 qaId 才记：写库失败时后端不带这个字段
          if (obj.qaId) qaId = String(obj.qaId);
          // stream_end 只表示流结束，不产生正文
          continue;
        }
        // 其它 type：忽略（不作为文本）
      }

      // ---- 旧格式兜底（兼容历史帧）----
      // workspace 标签（首帧返回；前端显示"命中哪子图"）
      if (obj.workspace) workspace = obj.workspace;
      // 增量文本（流式打字机效果）；无 type 时才走这里，避免和 delta 帧重复计数
      if (!obj.type && obj.delta) {
        // 兼容老后端：没有 type 时把 delta 也当增量文本累加
        full += obj.delta;
        // 有回调就实时吐字，没有就只累计
        if (onToken) onToken(obj.delta, full);
      // 未按增量推送时，后端会改成一次性给完整 answer，走这一支
      } else if (!obj.type && obj.answer) {
        // 兜底：非流式一次性返 answer
        full += obj.answer;
        // 一次性答案也按增量回调，UI 的追加逻辑不用分叉
        if (onToken) onToken(obj.answer, full);
      // 还有一种老格式：把 LightRAG 原始 payload 原样透传，正文在 payload.response
      } else if (!obj.type && obj.payload && obj.payload.response) {
        // 透传 LightRAG 的 NDJSON 帧
        full += obj.payload.response;
        // 同样按增量回调，保持 UI 侧只有一条渲染路径
        if (onToken) onToken(obj.payload.response, full);
      // 最后一类老帧：错误直接放在 error 字段
      } else if (!obj.type && obj.error) {
        // 旧帧兼容：服务端报错的帧 → 抛
        const err = new Error(obj.error);
        // 老帧可能不带 code，统一补 UNKNOWN 便于调用方分支
        err.code = obj.code || 'UNKNOWN';
        // 老帧没有管理员提示，给空串占位
        err.adminHint = '';
        // 老帧无法区分受众，按普通用户展示
        err.audience = 'user';
        // 打标为接口业务错误
        err.isApiError = true;
        // 抛出中断：旧格式的错误同样不能被当成普通文本吞掉
        throw err;
      }
    }
  }
  // 流读完后组装最终结果：正文、引用、耗时、命中的图、通道来源与 qa_id
  return { response: full, references, responseTime, workspace, source, qaId };
}


/* ============================================================
 * rewriteQuestion(question) —— 提问润色（口语化 → 可检索问句）
 * ------------------------------------------------------------
 * 调后端 POST /api/chat/rewrite，Java 侧再转发给 llm-service 的
 * /llm/prompt/rewrite-question。返回的改写文本由调用方回填输入框，
 * 用户确认后才发起检索——本函数只改措辞，不消耗检索预算。
 *
 * @param {string} question 用户原始提问
 * @returns {Promise<{ok: boolean, rewritten: string, error?: string}>}
 * ============================================================ */
export async function rewriteQuestion(question) {
  // 后端对空提问直接返回 ok=false，这里也短路一次，省一次网络往返
  const q = (question || '').trim();
  if (!q) return { ok: false, rewritten: '', error: '问题不能为空' };

  const r = await fetch('/api/chat/rewrite', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
    body: JSON.stringify({ question: q })
  });
  // 后端约定：业务失败也返回 200 + {ok:false,error}，所以不能只看 HTTP 状态
  const data = await r.json();
  return data;
}


/* ============================================================
 * queryData(ws, query, opts) —— 同步检索（不调 LLM 生成）
 * ------------------------------------------------------------
 * EasyGraph 调后端 POST /api/chat（Spring Boot 同步问答端点；mode='rag' 不调 LLM）
 *
 * opts.signal —— 可选 AbortController.signal
 * 返回：{ entities, relationships, chunks, references, metadata, workspace }
 * ============================================================ */
export async function queryData(ws, query, opts = {}) {
  // 与 streamRag 相同的参数映射：调用方显式传 topicId/subTopicId，不从 ws 反推
  const topicId = opts.topicId || '';
  // 子主题过滤 id；空串表示不限子图（与 streamRag 语义一致）
  const subTopicId = opts.subTopicId || '';
  // topicIds（新增）：跨主题提问传多个主题 id；topicIds 优先，缺省退化为 topicId（与 streamRag 一致）
  const topicIds = Array.isArray(opts.topicIds)
    // 过滤掉非字符串与空白项，防止脏值把后端参数解析搞崩
    ? opts.topicIds.filter(x => typeof x === 'string' && x.trim()) : [];

  // URLSearchParams 自动 encode；不传 topic 时后端按全部主题检索
  const params = new URLSearchParams();
  // 多选主题优先：一个参数带逗号分隔的多值
  if (topicIds.length) params.set('topicIds', topicIds.join(','));
  // 否则退化为单主题参数
  else if (topicId) params.set('topicId', topicId);
  // 子主题过滤：选了子图才带
  if (subTopicId) params.set('subTopicId', subTopicId);
  // 同步检索端点；参数已编码，直接拼
  const url = '/api/chat?' + params.toString();

  // 同步检索也走 POST：问题可能很长，塞进 query string 会超长被网关截断
  const res = await fetch(url, {
    // 检索是"提交一次查询"，用 POST
    method: 'POST',
    // 声明 JSON，否则后端 415
    headers: { 'Content-Type': 'application/json' },
    // 请求体：问题 + 模式 + 系统提示 + 多主题
    body: JSON.stringify({
      // 用户原始问题
      query,
      // 默认 mix（图谱+原文综合）；'llm' 走纯 LLM 通道。后端 normalizeMode 会兜底非法值。
      mode: opts.mode || 'mix',
      // 空串兜底：后端模板要求该字段存在
      system: opts.system || '',
      // 多主题：body 数组再传一份（与 streamRag 一致，双路防丢失）
      ...(topicIds.length ? { topicIds } : {})
    // 关闭请求体对象；fetch 只接受字符串 body
    }),
    // 外部取消信号：调用方切换问题时用它中止旧请求
    signal: opts.signal
  });
  // fetch 对 4xx/5xx 不会 reject，必须自己判状态，否则会把错误体当检索结果
  if (!res.ok) {
    // 同步端点：抓 body，按 ApiException 风格解析（code/message/adminHint）
    let body = null;
    // 错误体可能不是 JSON（网关 502 HTML），解析失败就保持 null 走兜底文案
    try { body = await res.json(); } catch { /* ignore */ }
    // 优先用后端给的 message，没有就退化到状态码文本
    const err = new Error((body && body.message) || ('HTTP ' + res.status));
    // 业务错误码，调用方按 code 分支
    err.code = (body && body.code) || 'UNKNOWN';
    // 运维排查提示，普通用户不展示
    err.adminHint = (body && body.adminHint) || '';
    // 受众标记：决定前端展示哪一段文案
    err.audience = (body && body.audience) || 'user';
    // 打标：区分"接口业务错误"与"网络异常"
    err.isApiError = true;
    // 抛出后由调用方 catch 并弹出提示
    throw err;
  }

  // 成功：解析检索结果（实体 / 关系 / 原文片段 / 引用）
  const d = await res.json();
  // 统一整理成前端固定结构，字段缺失一律补空值
  return {
    // 命中实体，供右侧图渲染节点
    entities: d.entities || [],
    // 命中关系，供右侧图渲染边
    relationships: d.relationships || [],
    // 原文片段，供"证据原文"列表展示
    chunks: d.chunks || [],
    // 引用文档元信息
    references: d.references || [],
    // 检索元数据（耗时、命中数等）
    metadata: d.metadata || {},
    // 实际命中的 workspace 标签
    workspace: d.workspace || '',
    // 通道来源（pure-llm / lightrag），纯 LLM 时前端可提示"未检索知识库"
    source: d.source || ''
  // 关闭返回对象，queryData 到此交回整理好的检索结果
  };
}


/* ============================================================
 * fetchChunk —— 调后端 /api/chunks/{chunkId}/detail 拿原文
 * ------------------------------------------------------------
 * EasyGraph 后端 ChunkController 提供该端点（LightRagPgClient 直连 lightrag-postgres 拿 content）。
 * 返回 { content, file_path, ... }；UI 端 (ChunkPanel / GraphView populateSegs) 用 .content 显示。
 * ============================================================ */
export async function fetchChunk(chunkId, ws) {
  // 没 id 直接返 null：调用方 UI 显示"无原文"，不发无意义请求
  if (!chunkId) return null;
  // 整段兜底：原文回查只是增强功能，任何失败都降级成 null
  try {
    // encodeURIComponent：chunkId 可能含 '/' 等路径字符，不编码会破坏 URL 结构
    const r = await fetch('/api/chunks/' + encodeURIComponent(chunkId) + '/detail');
    // 非 200 返 null 而非抛错：原文回查是增强功能，失败不应打断主流程
    if (!r.ok) return null;
    // 解析后端返回的 {ok, content, file_path}
    const j = await r.json();
    // 后端约定 {ok:true, content, file_path}；ok=false 说明 chunk 不存在
    if (!j || !j.ok) return null;
    // 只取 UI 需要的两个字段，其余后端字段不外泄到组件层
    return { content: j.content || '', file_path: j.file_path || '' };
  // 断网 / 非 JSON 响应都会落到这里，同样降级
  } catch (e) {
    // 断网等异常也降级为 null，UI 统一显示"无原文"
    return null;
  }
}


/* ============================================================
 * kb 静态原文目录相关（EasyGraph 不支持）
 * 时 lightrag 把 .md 挂到 /kb/<ws>/__parsed__/；没有
 * 这些函数全部返 '' 让 UI 降级。
 * ============================================================ */

/**
 * kbUrl(ws, filePath) —— 用法；不支持，返 ''
 *
 * @param {string} ws
 * @param {string} filePath
 * @returns {string} EasyGraph 永远返 ''
 */
export function kbUrl(ws, filePath) {
  // 后端没有 /kb/ 静态目录，统一返空串让调用方走"无原文"分支
  return '';
}

/**
 * splitSep(s) —— 按 <SEP> 切多来源字符串（EasyGraph 仍兼容 LightRAG 的合并字符串）
 *
 * @param {string} s
 * @returns {string[]}
 */
export function splitSep(s) {
  // String() 兜底 null/undefined；trim 去首尾空格；filter 去掉切出来的空段
  return String(s || '').split(SEP).map(x => x.trim()).filter(Boolean);
}


/* ============================================================
 * Original 相关（EasyGraph 不支持）
 * ============================================================ */

// 浏览器能直接渲染的扩展名白名单：命中这些才允许"在新标签打开原文"
const OPENABLE_EXT = ['html', 'htm', 'pdf', 'png', 'jpg', 'jpeg', 'gif', 'webp', 'svg'];
// 原文清单缓存（原先用于提前拉 manifest）；EasyGraph 不支持，保留变量占位
let _originManifest = null;

// 加载原文清单：后端无此能力，直接给空对象，调用方拿到 {} 后走降级分支
export function loadOriginManifest() {
  // 用 Promise.resolve 保持函数签名一致，调用方仍可 await
  return Promise.resolve({});
}

/**
 * baseKey(filePath) —— 提取短键名（EasyGraph 仍可用）
 *
 * @param {string} filePath
 * @returns {string}
 */
export function baseKey(filePath) {
  // 统一斜杠：Windows 路径的反斜杠先归一化，后续正则才能匹配
  let b = String(filePath || '');
  // 归一化之后所有切分都按 '/' 走，反斜杠路径不会再漏成"整个路径一个键"
  b = b.replace(/\\/g, '/');
  // 剥掉 LightRAG 的 __parsed__ / data/inputs 前缀目录，只留文件名
  b = b.replace(/^.*__parsed__\//, '').replace(/^.*data\/inputs\//, '');
  // 取最后一段路径（防漏网目录）；再剥掉扩展名，得到短键
  b = b.split('/').pop();
  // 剥掉最后一个点及其后缀（扩展名），得到不带后缀的短键；没有点则原样返回
  return b.replace(/\.[^./]+$/, '');
}

// 原文的访问 URL：后端没有静态原文目录，统一返空串
export function originUrl(filePath) {
  // 返空串让调用方判定"拿不到原文"，转而显示占位提示
  return '';
}

// 判断某个文件能否直接用浏览器打开（看扩展名是否在 OPENABLE_EXT 白名单里）
export function isBrowserOpenable(filePath) {
  // baseKey 不含扩展名，这里 split('.')[?] 拿不到后缀 —— 但保留原逻辑以兼容旧调用
  const name = baseKey(filePath);
  // 取扩展名并小写比较；命中 OPENABLE_EXT 白名单才允许浏览器直接打开
  const ext = String(name).split('.').pop().toLowerCase();
  // indexOf >= 0 即命中白名单：命中返回 true，调用方才会渲染"打开原文"入口
  return OPENABLE_EXT.indexOf(ext) >= 0;
}

/**
 * openOriginal(filePath, ws) —— 一站式打开原文（EasyGraph 不支持）
 *
 * @param {string} filePath
 * @param {string} ws
 * @returns {Promise<boolean>} EasyGraph 永远返 false（UI 降级到 DocView 占位）
 */
export async function openOriginal(filePath, ws) {
  // 没有可打开的原文地址，返 false 让 UI 走"无法打开"的降级提示
  return false;
}