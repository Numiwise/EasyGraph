/* ============================================================
 * utils/markdown.js —— 轻量 Markdown 渲染 + 引用归一 + 等待动画
 * ------------------------------------------------------------
 * 文件作用：
 *   前端自己写的"迷你 Markdown 渲染器"，不依赖第三方库（marked / markdown-it）。
 *   主要功能：
 *     - mdToHtml(s)              LLM 输出 → 含 [n] cite 哨兵的 HTML（带引用处理）
 *     - renderMarkdown(s)        通用 markdown → HTML（DocView 显示原始资料）
 *     - waitingHtml()            「正在组织答案…」等待动画的 HTML
 *     - normCite(s)（内部）       剥离思考块 + 归一 [n] 编号
 *
 * 设计要点（初学者看这里）：
 *   - 不用真实 DOM，靠 replace() 把一行行文本替换成 HTML 字符串。
 *   - "哨兵"机制：先用不会出现在文本里的特殊字符 \u0000R 包裹引用编号，
 *     等所有 HTML escape / 标签替换完成后再还原成 <span class="cite">。
 *     这样可以避免把 [1] 转义后再替换的麻烦。
 *   - 引用归一：把 LLM 输出的 [REF 5] / REFxx 全部规整成 [n]，
 *     并按"首次出现顺序"重新编号为 [1][2][3]…
 *
 * ============================================================ */

/* ---------- 1) 引用归一：剥离思考块 + 归一 [n] 编号 ----------
 * 内置辅助函数，不导出。被 mdToHtml() 调用。
 */
function normCite(s) {
  // 强制转字符串，避免传入 null/undefined 时崩
  s = String(s);

  /* ============ 1.1 剥离"思考块" ============
   * 不同 LLM 输出的"内心 OS"块长得都不一样，我们把常见的几种全部干掉，
   * 让用户看到的是"干净的答案"。正则说明：
   *   - ```thinking ... ``` ：Qwen 等用代码块包思考
   *   - <think>...</think> : 一些模型用 XML 标签
   *   - «thinking»...«/thinking» : 法语书名号形式（极少）
   *   - 行首 "### 思考过程 / Thinking Process / 思考" 整段：DeepSeek 等用 markdown 标题
   */
  // 整段删掉被 ```thinking / ```reasoning / ```thought 代码块包住的思考内容
  s = s.replace(/```(?:thinking|reasoning|thought)[\s\S]*?```/gi, '');
  // 先删成对标签包住的整段思考内容：必须放在"删裸标签"之前，
  // 否则标签先被删掉后这里再也匹配不到，模型的思考过程会漏进答案给用户看到
  s = s.replace(/<think(?:ing)?>[\s\S]*?<\/think(?:ing)?>/gi, '');
  // 再删掉没配成对的裸标签本身（单独出现的 <think> / </thinking> 等）
  s = s.replace(/<\/?think(?:ing)?>/gi, '');
  // 删掉 «thinking»…«/thinking» 这类书名号包裹的思考段（个别模型会这么输出）
  s = s.replace(/«(?:think|thinking|reasoning)»[\s\S]*?«\/(?:think|thinking|reasoning)»/gi, '');
  // 删掉以"### 思考过程 / Thinking Process / 思考"开头的整段：向后吃到下一个空行或文末
  s = s.replace(/^\s*(?:###\s*)?(?:思考过程|Thinking Process|Reasoning|思考|Thinking)\s*[:：]?[\s\S]*?(?=\n\s*\n|$)/i, '');

  /* ============ 1.2 REFxx 标准化成 [n] ============
   * 把 "REF 5"、"REFxx" 之类的"非标准引用"统一替换成 [5]（带方括号）。
   * 注意大小写不敏感（/gi 标志）。
   */
  // 把模型爱写的 "REF 5" / "ref12" 统一改写成 [5] / [12]，后面才能按 [n] 统计
  s = s.replace(/REF\s*(\d+)/gi, '[$1]');

  /* ============ 1.3 按首次出现顺序重编号 ============
   * LLM 可能输出 [7] [3] [7] …… 实际引用是 1-3（顺序）。
   * 我们用一个对象 seen 把"原编号 → 新编号"映射起来，第一次遇到就分配新号。
   *
   * 这里用 \u0000R${oldStr}-${n}\u0000 当作"哨兵占位符"。
   * \u0000 是 ASCII 控制字符，正常 Markdown 文本里不会出现；
   * 这样可以保证后面做 HTML escape 时它不被误伤。
   */
  // 记录"原编号 → 新编号"的映射表；key 用字符串，因为正则捕获到的是字符串
  const seen = {};
  // 递增计数器，代表下一个可分配的新编号（从 1 开始）
  let seq = 0;
  // 扫描正文里所有 [数字]，逐个换成"哨兵 + 新旧编号"的占位符
  s = s.replace(/\[(\d+)\]/g, (m, oldStr) => {
    // 注意 oldStr 是字符串而不是数字（正则捕获组），所以用 in/[] 而不是 < 比较
    if (!(oldStr in seen)) {
      // 这个旧编号第一次出现：计数器加一，把新编号让给它
      seq += 1;
      // 把"旧编号 → 新编号"记进映射表，后续重复出现的旧编号直接复用
      seen[oldStr] = seq;
    }
    // 取出这个旧编号对应的新编号（首次分配或之前分配过的都一样）
    const n = seen[oldStr];
    // 把哨兵写回去
    return '\u0000R' + oldStr + '-' + n + '\u0000';
  });

  /* ============ 1.4 干掉 LightRAG 默认追加的 References 段 ============
   * LightRAG 默认在回答末尾加一个 ### References 段，把引用的 file_path 列出来。
   * 这个段在前端是多余的（前端自己已经有了"引用列表面板"），
   * 所以检测到行尾的 References 段就直接删除。
   */
  // 从 "\n### References" 起删到文末：前端有独立引用面板，这段留着只会重复占版面
  s = s.replace(/\n{0,2}#{1,3}\s*References[\s\S]*$/i, '');

  // 返回处理干净的文本：思考块已删、引用已变成哨兵占位符、末尾 References 段已删
  return s;
}


/* ---------- 2) mdToHtml：LLM 输出 → 含 cite 哨兵的 HTML ----------
 * 公开导出，被 QueryView 的回答区使用。
 *
 * 整体流程：
 *   1. normCite 归一引用 + 删思考块
 *   2. 转义 HTML（但哨兵不会被 escape）
 *   3. 处理 ```代码块``` 和 `行内代码`
 *   4. 处理 **粗体** 和 *斜体*
 *   5. 处理 #/##/###/#### 标题
 *   6. 处理 "1. 2. 3." 这种有序列表
 *   7. 把空行分段，外面套 <p>
 *   8. 把哨兵 \u0000R...-... \u0000 替换成 <span class="cite" data-ref>
 */
export function mdToHtml(s) {
  // 空值直接返回空串
  if (!s) return '';
  // 步骤 1：归一引用
  s = normCite(s);

  // 步骤 2：HTML 转义 —— 必须先做，避免 LLM 在回答里写 <script> 时被当作标签。
  // & 也要先转义，否则后面的 &lt; 会被"二次转义"成 &amp;lt;
  // 先把原始 & 转成 &amp;：这一步必须最先做，否则后续生成的 &lt; 会被再转一次成 &amp;lt; 显示成乱码
  s = s.replace(/&/g, '&amp;')
       // 再把 < 转成 &lt;：LLM 输出里万一带 <script>/<img onerror>，转义后只会显示成文字，杜绝 XSS
       .replace(/</g, '&lt;')
       // 最后把 > 转成 &gt;：让所有裸尖括号都变成可见文本，页面结构不会被回答内容破坏
       .replace(/>/g, '&gt;');

  // 步骤 3：代码块 / 行内代码。注意 \u0000R 哨兵在自己内部，不会出现在代码块里。

  // 3.1 三反引号代码块：```...``` → <pre class="md-code">...</pre>
  // 整段代码块原样塞进 <pre> 保留换行与空格（内容上面已整体转义过，安全）
  s = s.replace(/```([\s\S]*?)```/g, (m, p1) => '<pre class="md-code">' + p1 + '</pre>');
  // 3.2 单反引号行内代码：`code` → <code>
  // 行内代码用 <code> 包起来，配合等宽字体，与正文区分
  s = s.replace(/`([^`]+)`/g, '<code class="md-code">$1</code>');

  // 步骤 4：粗体 / 斜体
  // **加粗**
  // **文字** 转 <b>；用 [^*]+ 限定中间不能再有星号，避免贪婪匹配吞掉整段
  s = s.replace(/\*\*([^*]+)\*\*/g, '<b>$1</b>');
  // 斜体：排除左右已经是 * 的情况，以免和粗体冲突
  // (?<!\*) / (?!\*) 前后否定环视确保只认单个星号，遇到 ** 或 *** 时让位给粗体规则
  s = s.replace(/(?<!\*)\*([^*]+)\*(?!\*)/g, '<i>$1</i>');

  // 步骤 5：标题 (# ~ ####)
  // 四个 # 转 <h4>；正则要求 # 后必须跟空格，所以不会把更长的 # 串误判成标题
  s = s.replace(/^#### (.+)$/gm, '<h4 class="md-h">$1</h4>');
  // 三个 # 转 <h3>，行首锚定 + gm 多行模式，保证只匹配整行的标题
  s = s.replace(/^### (.+)$/gm, '<h3 class="md-h">$1</h3>');
  // 两个 # 转 <h2>
  s = s.replace(/^## (.+)$/gm, '<h2 class="md-h">$1</h2>');
  // 一个 # 转 <h1>；同样要求 # 后跟空格，所以 ### 开头的行不会被这条规则匹配
  s = s.replace(/^# (.+)$/gm, '<h1 class="md-h">$1</h1>');

  // 步骤 6：有序列表 (1. 2. 3. ...)
  //   匹配 "(1. xxx\n2. yyy\n3. zzz)\n+" 这样一整段作为一个列表
  // 一次抓取连续的"数字. 内容"行，整块交给回调拼成 <ol>，避免每行单独包标签
  s = s.replace(/(?:^|\n)((?:\d+\.\s+.+(?:\n|$))+)/g, (m, block) => {
    // 按行拆
    // 先去掉首尾空白再按换行拆成单行数组，便于逐条加工
    const items = block.trim().split(/\n/)
      // 只要 "数字+点+空格" 开头的行
      // 过滤掉混进来的非列表行（例如段末的空行），只保留真正的列表项
      .filter(l => /^\d+\.\s+/.test(l))
      // 去前缀，套 <li>
      // 去掉 "1. " 这样的编号前缀，用 <li> 包住剩余内容
      .map(l => '<li>' + l.replace(/^\d+\.\s+/, '') + '</li>')
      // 所有 <li> 拼成一个字符串，供外层包 <ol>
      .join('');
    // 用 <ol> 包住整个列表块，前面补 \n 保持与上下段落分隔
    return '\n<ol class="md-list">' + items + '</ol>';
  });

  // 步骤 7：把空行 (\n\n 或更多) 作为段落分隔
  // 按"连续空行"切块，逐块判断要不要包 <p>，最后用换行拼回完整 HTML
  s = s.split(/\n{2,}/).map(blk => {
    // 去掉块首尾空白，避免 <p> 里出现多余空行
    blk = blk.trim();
    // 空段忽略
    if (!blk) return '';
    // 已经是 h/pre 标签就不外包 <p>
    // 标题、代码块本身是块级元素，再套 <p> 会产生非法嵌套导致浏览器重排错乱
    if (/^<(h\d|pre)/.test(blk)) return blk;
    // ol 也是
    // 有序列表同样已是块级元素，直接原样返回
    if (/^<ol/.test(blk)) return blk;
    // 段内换行用 <br>
    // 普通段落包 <p>，块内单换行转 <br>，让用户看到的换行与模型输出一致
    return '<p class="md-p">' + blk.replace(/\n/g, '<br>') + '</p>';
  // 各段 HTML 用换行拼成最终结果；这个换行只影响源码可读性，浏览器渲染时会被折叠
  }).join('\n');

  // 步骤 8：把哨兵还原为可点击的 cite 标签
  //   \u0000R<old>-<new>\u0000 → <span class="cite" data-ref="<old>">[<new>]</span>
  //   data-ref 里保存"旧编号"，用于点击时去 references 里找具体来源。
  // 只认哨兵格式，普通文本里的 [1] 不会被误变成引用；data-ref 带旧编号供点击定位来源
  s = s.replace(/\u0000R(\d+)-(\d+)\u0000/g, (_, oldIdx, newIdx) =>
    // 哨兵拆成三部分：data-ref 存旧编号（去 references 里查），显示文本用重排后的新编号
    '<span class="cite" data-ref="' + oldIdx + '">[' + newIdx + ']</span>');

  // 返回最终 HTML 字符串，调用方拿它去 v-html 渲染
  return s;
}


/* ---------- 3) waitingHtml：等待回答时的占位动画 ----------
 * 公开导出。点击发送 → 流式首字节前的兜底动画。
 *
 * 业务流（与 QueryView 的 stepIdx 对齐）：
 *   - stage='search'    检索资料（默认）
 *   - stage='generate'  正在生成回答（流式响应到达后）
 *   - stage='finalize'  收尾（流结束、还在拼 markdown）
 *
 * 行业实践（参考 ChatGPT / Claude / Gemini）：
 *   - 三圆点"波浪跳"用 CSS animation，不靠 JS 定时器（性能更好）。
 *   - caret 用 CSS blink 比 ▍ 字符更精致（颜色与状态词一致）。
 *   - 用 data-stage 属性驱动样式切换，外层只需传一个 stage 参数。
 *
 * 配套样式在 main.css 里的 .typing/.typing-dots/.caret/.stream-caret。
 */
export function waitingHtml(stage) {
  // 阶段文案映射
  // 生成阶段显示"正在生成回答"：用户这时已看到流式响应，文案要跟上真实进度
  const txt = stage === 'generate' ? '正在生成回答'
            // 收尾阶段显示"正在收尾"：流已结束但 markdown 还在拼装，避免用户以为卡住
            : stage === 'finalize' ? '正在收尾'
            // 其余情况（含刚点发送）显示"正在检索资料"：此时后端还在查资料，还没开始回答
            : '正在检索资料';
  // 外层容器带 data-stage，CSS 据此切换圆点/光标颜色；stage 缺省时兜底为 search
  return '<div class="typing" data-stage="' + (stage || 'search') + '">' +
    // 三个空 <i> 就是三个跳动的圆点，纯 CSS 动画驱动，不需要 JS 定时器
    '<span class="typing-dots"><i></i><i></i><i></i></span>' +
    // 状态文字 + 闪烁光标，光标紧跟文字形成"正在输入"的观感
    '<span class="typing-text">' + txt + '<span class="caret"></span></span>' +
    // 收尾闭合容器，返回的是可直接塞进 v-html 的 HTML 片段
    '</div>';
}

/* ---------- 3.5) streamCaretHtml：流式响应末尾的闪烁光标 ----------
 * 公开导出。流式响应过程中跟在 markdown 后面，告诉用户"还在打字"。
 * 行业惯例：ChatGPT / Claude 在 streaming 阶段给一个 2px 宽的细竖条，
 * 用 CSS animation: typing-blink 1s steps(1) infinite（详见 main.css）。
 * 之所以做成单独函数而不是模板里写死字符串，是为了避免 v-html 属性解析问题
 * （v-html 字符串里的双引号会让模板 attribute 提前闭合）。
 */
export function streamCaretHtml() {
  // 只返回一个空 span，宽度/闪烁节奏全交给 CSS 的 .stream-caret 控制
  return '<span class="stream-caret"></span>';
}


/* ---------- 4) renderMarkdown：DocView 用的通用渲染 ----------
 * 公开导出，给"打开 .md 原始资料"页用，比 mdToHtml 兼容更多 GFM 语法
 * （链接、引用块、列表嵌套等），因为它走的是逐行扫描的状态机方式。
 *
 * 涉及的数据结构：
 *   - lines      ：按行拆好的输入数组
 *   - html       ：累积的输出 HTML
 *   - listType   ：当前在累积 <ul> 还是 <ol>，null 表示没在列表中
 *   - listItems  ：当前列表里 <li> 字符串数组
 */

/* ====== 内部工具：HTML 转义 ====== */
function escapeHtml(s) {
  // 先 String 化再转义，保证传入非字符串（数字/undefined）也不会让 replace 报错
  return String(s)
    // 必须先把 & 转成 &amp;，否则下面生成的 &lt;/&gt; 会被二次转义成 &amp;lt; 显示成乱码
    .replace(/&/g, '&amp;')
    // 再把 < 转成 &lt;，确保原始资料里的 HTML 标签只显示不执行（防 XSS）
    .replace(/</g, '&lt;')
    // 最后把 > 转成 &gt;，让裸尖括号一律作为文本显示
    .replace(/>/g, '&gt;');
}

/* ====== 内部工具：行内 Markdown → HTML ======
 *   - `code`   → <code>
 *   - [text](url) → <a>
 *   - **bold** → <b>
 *   - *ita*    → <i>
 *   - [n]      → <span class="cite" data-ref="n">[n]</span>
 */
function inline(text) {
  // 先整体做 HTML 转义，之后所有替换都是在"已转义的安全文本"上做，顺序不能反
  let t = escapeHtml(text);
  // 行内代码：`xxx` 转 <code>，内容已转义，不会被当成标签执行
  t = t.replace(/`([^`]+)`/g, (_, c) => '<code class="md-code">' + c + '</code>');
  // 链接：只匹配 http(s) URL，避免被误用到 chunk 路径上
  // 链接语法 [文字](https://...) 转成 <a>；只放行 http/https，防止 javascript: 伪协议被点击执行
  t = t.replace(
    // 第 1 组是显示文字，第 2 组是 URL；URL 必须以 http:// 或 https:// 开头
    /\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g,
    // 新页签打开（target=_blank），rel=noopener 防止新页面通过 window.opener 反向控制本页
    '<a href="$2" target="_blank" rel="noopener" class="md-link">$1</a>'
  );
  // **文字** 转 <b>，必须在单星号斜体之前处理，否则 ** 会被斜体规则先吃掉
  t = t.replace(/\*\*([^*]+)\*\*/g, '<b>$1</b>');
  // 剩下的单星号 *文字* 转 <i>（此时粗体的星号已被替换完，不会再冲突）
  t = t.replace(/\*([^*]+)\*/g, '<i>$1</i>');
  // 正文里的 [3] 认成引用编号，包成可点击的 cite 标签，data-ref 存原编号供查来源
  t = t.replace(/\[(\d+)\]/g, '<span class="cite" data-ref="$1">[$1]</span>');
  // 返回行内 HTML，供块级拼装时嵌入
  return t;
}

/**
 * renderMarkdown(md) —— 把 Markdown 按行扫描成 HTML
 *
 * 处理块级元素：
 *   - # / ## / ### / #### ：h1 ~ h4
 *   - > 引用块           ：<blockquote>
 *   - 无序列表 (- *)     ：<ul>
 *   - 有序列表 (1. 2.)   ：<ol>
 *   - 段落              ：<p>
 *
 * 用法（DocView）：
 *   const html = renderMarkdown(mdText);
 *   document.querySelector('#md').innerHTML = html;
 */
export function renderMarkdown(md) {
  // 空内容直接返回空串，调用方 innerHTML 设为空即可
  if (!md) return '';
  // 1) 把 CRLF 统一成 LF，拆成行数组
  // 先归一换行符：Windows 的 \r\n 不统一掉，后面按 \n 切分和正则匹配都会漏字符
  const lines = String(md).replace(/\r\n/g, '\n').split('\n');
  // 累积输出的 HTML 片段，循环里不断往后追加
  let html = '';
  // 当前列表类型（'ul' / 'ol' / null）
  // null 表示当前不在列表里；记成 ul/ol 是为了列表结束时能补上正确的闭合标签
  let listType = null;
  // 当前列表里 <li> 集合
  // 列表项先暂存在数组里，等遇到非列表行/空行再一次性 flush 成完整列表
  let listItems = [];

  /* ===== 辅助：把累计的 listItems 拼成 html，然后清空状态 ===== */
  const flushList = () => {
    // 只有真的攒过列表项才需要输出，避免凭空冒出空 <ul></ul>
    if (listItems.length) {
      // 按当前类型拼出完整列表标签并追加到输出，标签字符全部用字符串拼接避免误解析
      html += '<' + listType + ' class="md-list">' + listItems.join('') + '</' + listType + '>';
      // 清空暂存数组，为下一个列表做准备
      listItems = [];
      // 列表类型复位，表示"现在不在列表里了"
      listType = null;
    }
  // 列表辅助函数定义结束；它通过闭包读写外层的 html / listType / listItems
  };

  // 2) 状态机主循环：按行扫描，遇到块级元素就 flush + 输出块。
  // 行游标：很多分支会一次吃掉多行（代码块/引用/段落），所以用手动下标而不是 for
  let i = 0;
  // 逐行推进，直到扫描完所有输入行
  while (i < lines.length) {
    // 取出当前这一行的原文，后续所有判断都以它为准
    const line = lines[i];

    // 标题：正则捕获组 [1] = '#' 个数 [2] = 文本
    const h = line.match(/^(#{1,4})\s+(.*)$/);
    // 命中了 1~4 级标题语法
    if (h) {
      // 标题是块级元素，先把可能挂起的列表收尾，避免列表把标题包进去
      flushList();
      // 1~4
      // # 的个数直接决定 h1~h4，无需再写四套分支
      const lvl = h[1].length;
      // 标题文字走行内解析（支持粗体/链接），拼成对应级别的标题标签
      html += '<h' + lvl + ' class="md-h">' + inline(h[2]) + '</h' + lvl + '>';
      // 标题只占一行，游标前进一行
      i++;
      // 本行已处理完，回到循环顶部读下一行
      continue;
    }

    // 引用块："> xxx"，支持连续多行
    // 行首 > 开头即视为引用块的开始
    if (/^>\s?/.test(line)) {
      // 引用块也是块级元素，先输出暂存的列表，保证标签嵌套合法
      flushList();
      // 暂存该引用块的所有行文本
      const buf = [];
      // 连续多行 > 开头的行合并成同一个引用块，直到遇到非引用行
      while (i < lines.length && /^>\s?/.test(lines[i])) {
        // 剥掉每行开头的 "> " 标记，只留正文
        buf.push(lines[i].replace(/^>\s?/, ''));
        // 游标前进一行
        i++;
      }
      // 多行用空格连成一段，包进 blockquote
      html += '<blockquote class="md-quote">' + inline(buf.join(' ')) + '</blockquote>';
      // 引用块已处理完，回到循环顶部
      continue;
    }

    // 列表项： "- item" / "* item" / "1. item"
    //   [1] = 缩进 [2] = 标记 [3] = 内容
    const lm = line.match(/^(\s*)([-*]|\d+\.)\s+(.*)$/);
    // 命中了列表项语法（无序 - / * 或有序 1.）
    if (lm) {
      // 标记是 "数字." 就归为有序列表 ol，否则是无序列表 ul
      const t = /^\d+\./.test(lm[2]) ? 'ol' : 'ul';
      // 如果当前列表类型跟新项不一样（比如 ul 中突然出现 1.），先 flush 再起新列表
      if (listType && t !== listType) flushList();
      // 更新当前列表类型，后续同类列表项会继续累积到同一个列表里
      listType = t;
      // 列表内容走行内解析后包成 <li>，先暂存，等列表结束再统一输出
      listItems.push('<li>' + inline(lm[3]) + '</li>');
      // 一个列表项占一行，游标前进
      i++;
      // 本行已处理完，回到循环顶部
      continue;
    }

    // 空行：flush 列表 + 跳过
    // 纯空白行是列表/段落的天然分隔符
    if (/^\s*$/.test(line)) {
      // 空行意味着列表结束，先把攒着的列表项一次性输出成完整列表
      flushList();
      // 空行不用输出任何标签，只把游标推过去
      i++;
      // 继续处理下一行
      continue;
    }

    // 其他：当作段落（吸收连续非空、非块级的行）
    // 走到这里说明是普通文本，先把可能挂起的列表收尾
    flushList();
    // 段落缓冲区，先把当前行放进去
    const para = [line];
    // 当前行已消费，游标前进
    i++;
    // 持续吸收后续普通行，直到遇到空行/标题/引用/列表为止
    while (
      // 还没到文件末尾才继续看下一行
      i < lines.length &&
      // 不是空行
      // 遇到空行就结束本段，空行由外层循环处理
      !/^\s*$/.test(lines[i]) &&
      // 不是标题
      // 遇到标题说明新块开始，本段到此为止
      !/^(#{1,4})\s+/.test(lines[i]) &&
      // 不是引用
      // 遇到引用行同样另起一块
      !/^>\s?/.test(lines[i]) &&
      // 不是列表
      // 遇到列表项就停，让外层去累积列表
      !/^(\s*)([-*]|\d+\.)\s+/.test(lines[i])
    // 四个条件都满足（非空、非标题、非引用、非列表）才继续把下一行并进本段
    ) {
      // 普通续行收进段落缓冲
      para.push(lines[i]);
      // 游标前进一行
      i++;
    }
    // 多行用空格连成一段（Markdown 里单换行视为空格），包进 <p>
    html += '<p class="md-p">' + inline(para.join(' ')) + '</p>';
  }
  // 收尾：可能最后一次循环结束时还有未 flush 的列表项
  flushList();
  // 返回拼装好的完整 HTML，交给调用方写入容器
  return html;
}
