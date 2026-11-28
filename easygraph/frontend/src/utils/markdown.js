/* ============================================================
 * utils/markdown.js —— Markdown 渲染内核（marked + KaTeX + Mermaid + DOMPurify）
 * ------------------------------------------------------------
 * 文件作用：
 *   把模型输出 / 原始资料（Markdown 文本）渲染成可直接 v-html 的 HTML。
 *   相比早期手写的"迷你渲染器"，这里全部交给成熟库：
 *     - marked        Markdown → HTML（GFM：表格、任务列表、删除线、自动链接…）
 *     - katex         LaTeX 公式（$...$ 行内 / $$...$$ 块级）
 *     - mermaid       流程图 / 时序图 / 甘特图（```mermaid 代码块）
 *     - highlight.js  代码块语法高亮
 *     - dompurify     对最终 HTML 做 XSS 消毒（模型可能输出 <script>）
 *
 * 对外导出（保持旧接口名，调用方无需大改）：
 *   - mdToHtml(s)             AI 回答专用：剥思考块 + 归一 [n] 引用 + 渲染
 *   - renderMarkdown(s)       通用 Markdown 渲染（原文 / 块内容 / 日志回答）
 *   - hydrateRichContent(el)  渲染后的 DOM 增强：Mermaid 出图 + 代码块复制按钮
 *   - waitingHtml(stage)      「正在检索 / 生成 / 收尾」等待动画
 *   - streamCaretHtml()       流式回答末尾的闪烁光标
 *
 * 关键设计：
 *   1) [1][2] 引用仍然保留：marked 的自定义 inline 扩展把 [n] 变成
 *      <span class="cite" data-ref="n">[n]</span>，data-ref 存原始编号，
 *      点击/悬浮逻辑（.cite / data-ref）完全不用改。
 *   2) 公式走"占位符 + 后置回填"：KaTeX 输出是完整 HTML，如果先交给 DOMPurify
 *      有被裁剪样式的风险，所以先用 @@KATEX_n@@ 占位，消毒完再替换成 KaTeX HTML。
 *   3) Mermaid 是异步的：渲染函数只输出 <pre class="mermaid">源码</pre>，
 *      组件挂载 / 数据更新后再调用 hydrateRichContent() 把它变成 SVG。
 *      这样流式输出过程中不会对"半截 ```mermaid"反复解析导致报错。
 * ============================================================ */

// marked：Markdown 解析器。用 Marked 类而不是全局单例，避免影响其它库
import { Marked } from 'marked';
// katex：LaTeX → HTML。本地依赖，不联网
import katex from 'katex';
// DOMPurify：把 HTML 洗干净，挡住模型输出里的 <script> / onerror 等
import DOMPurify from 'dompurify';
// highlight.js：代码块语法高亮。lib/common 只打包常用语言，体积可控
import hljs from 'highlight.js/lib/common';

/* ============================================================
 * 一、基础工具
 * ============================================================ */

// HTML 文本转义：用于代码块、Mermaid 源码、属性值等"不能再当标签解析"的场景
function escapeHtml(s) {
  return String(s == null ? '' : s)
    // & 必须第一个替换，否则后面生成的 &lt; 会被二次转义成 &amp;lt;
    .replace(/&/g, '&amp;')
    // 左尖括号 → 实体，堵住标签注入
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    // 引号也转：这些值可能被拼进属性
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

/* ============================================================
 * 二、公式：占位符仓库
 * ------------------------------------------------------------
 * marked 的解析是同步的，所以模块级仓库 + 每次渲染前清空是安全的。
 * 为什么要占位：
 *   KaTeX 输出包含大量 <span style="..."> 与 MathML，DOMPurify 默认会
 *   保留它们，但为了 100% 不被裁剪，我们等消毒完成后再把占位符换成 HTML。
 * ============================================================ */
// 每次渲染的公式仓库：[tex, displayMode]
let mathStore = [];

// 把一条公式塞进仓库，返回一个"不会出现在正文里"的占位符
function stashMath(tex, display) {
  mathStore.push([tex, display]);
  return '@@KATEX_' + (mathStore.length - 1) + '@@';
}

// KaTeX 渲染：失败时退化成源码，绝不让整段回答白屏
function renderKatex(tex, display) {
  try {
    return katex.renderToString(tex, {
      // $$...$$ 走块级（居中、独立成行），$...$ 走行内
      displayMode: !!display,
      // 语法错误时渲染成红色原文，而不是抛异常
      throwOnError: false,
      // 只输出 HTML（不输出 MathML），体积更小、样式统一（KaTeX CSS 已全局引入）
      output: 'html',
      // 宽松模式：允许 \text{} 里的中文等常见写法，避免控制台噪音
      strict: 'ignore',
    });
  } catch (e) {
    // 极端语法错误：至少把公式源码留给用户看
    return escapeHtml(tex);
  }
}

/* ============================================================
 * 三、marked 自定义扩展
 * ============================================================ */

/* 3.0 辅助：判断某个下标是否落在行内代码（`...`）里
 * 为什么需要：
 *   marked 的 inline 扩展用 start() 提前"截断"普通文本，让扩展有机会匹配。
 *   如果 start() 直接返回第一个 $ 的下标，而它恰好在一个 `代码段` 里，
 *   marked 会先截断文本、再在代码段中间尝试数学公式，把 `$x$` 渲染成公式。
 *   所以 start() 要跳过代码段里的候选位置。
 */
function isInsideCodeSpan(src, idx) {
  // 从开头扫到 idx，维护"是否在代码段内"
  let i = 0;
  while (i < idx) {
    // 反斜杠转义：跳过下一个字符，避免把 \` 当代码段起点
    if (src[i] === '\\') { i += 2; continue; }
    if (src[i] === '`') {
      // 统计这一串反引号的长度（代码段用等长的反引号闭合）
      let len = 1;
      while (src[i + len] === '`') len++;
      // 往后找等长的闭合串
      const close = src.indexOf('`'.repeat(len), i + len);
      // 没有闭合：说明只是普通文本里的一个反引号，继续往后扫
      if (close === -1) { i += len; continue; }
      // idx 在闭合串之前 → 落在代码段内部
      if (idx < close + len) return true;
      // 否则跳过整个代码段继续找
      i = close + len;
      continue;
    }
    i++;
  }
  return false;
}

// 在"非代码段"里查找第一个匹配下标；找不到返回 undefined
function findOutsideCode(src, re) {
  // 复制成正则的全局版本（start 里传进来的正则可能没有 g）
  const g = new RegExp(re.source, re.flags.includes('g') ? re.flags : re.flags + 'g');
  let m;
  while ((m = g.exec(src))) {
    if (!isInsideCodeSpan(src, m.index)) return m.index;
    // 防止零宽匹配导致死循环
    if (g.lastIndex === m.index) g.lastIndex++;
  }
  return undefined;
}

/* 3.1 块级公式 $$...$$
 * level: 'block' 表示只在"块起点"尝试匹配，所以不会把正文里的 $ 误判成公式。
 * 匹配后返回 token，原始文本必须放在 raw 里（marked 靠它推进游标）。
 */
const blockMathExt = {
  name: 'blockMath',
  level: 'block',
  // start：告诉 marked 下一个可能的匹配位置；找不到就返回 undefined
  start(src) {
    const i = src.indexOf('$$');
    return i < 0 ? undefined : i;
  },
  tokenizer(src) {
    // 必须从当前位置开头匹配；允许 $$ 前后有空白，公式体可跨行
    const m = /^\$\$[ \t]*\n?([\s\S]+?)\n?[ \t]*\$\$[ \t]*(?:\n+|$)/.exec(src);
    if (!m) return undefined;
    return {
      type: 'blockMath',
      // raw 必须覆盖整段（含结尾换行），否则 marked 会把结尾换行再当一次段落
      raw: m[0],
      text: m[1].trim(),
    };
  },
  renderer(token) {
    // 返回占位符，等 DOMPurify 之后统一回填 KaTeX HTML
    return stashMath(token.text, true);
  },
};

/* 3.2 行内公式 $...$
 * 排除：
 *   - 转义的 \$
 *   - $ 后紧跟空白（避免 "价格 $ 5" 被误判）
 *   - 结尾 $ 前是空白（避免 "$5 到 $10" 整段被吃掉）
 */
const inlineMathExt = {
  name: 'inlineMath',
  level: 'inline',
  start(src) {
    // 找下一个未被转义的 $（跳过行内代码里的 $）
    return findOutsideCode(src, /(?<![\\$])\$(?!\s)/);
  },
  tokenizer(src) {
    // 先尝试同一行内的 $$...$$（有些模型会把块级公式写进段落中间）
    let m = /^\$\$([^$\n]+?)\$\$/.exec(src);
    if (m) return { type: 'inlineMath', raw: m[0], text: m[1], display: true };
    // 再尝试普通行内 $...$
    m = /^\$(?!\s)([^$\n]+?)(?<!\s)\$/.exec(src);
    if (m) return { type: 'inlineMath', raw: m[0], text: m[1], display: false };
    return undefined;
  },
  renderer(token) {
    return stashMath(token.text, token.display);
  },
};

/* 3.3 引用编号 [n]
 * 渲染成 <span class="cite" data-ref="n">[n]</span>，与旧版完全一致：
 *   - 悬浮气泡靠 .cite + data-ref 找 lastRefs[n-1]
 *   - 样式复用 ChatPane / main.css 里的 .cite
 * 注意：不匹配 [n](url)，那是链接语法，不能被引用扩展抢走。
 */
const citeExt = {
  name: 'cite',
  level: 'inline',
  start(src) {
    // 找下一个 [n]（跳过行内代码里的 [n]）
    return findOutsideCode(src, /\[\d+\](?!\()/);
  },
  tokenizer(src) {
    const m = /^\[(\d+)\](?!\()/.exec(src);
    if (!m) return undefined;
    return { type: 'cite', raw: m[0], num: m[1] };
  },
  renderer(token) {
    return '<span class="cite" data-ref="' + token.num + '">[' + token.num + ']</span>';
  },
};

/* 3.4 代码块 / 行内代码 / 链接
 * 代码块：
 *   - ```mermaid → 只输出源码占位，等 hydrateRichContent 异步出图
 *   - 其它语言   → highlight.js 高亮 + 顶部语言标签 + 复制按钮
 * 链接：
 *   - http(s) 外链自动 target=_blank + rel=noopener
 *   - 相对链接保持普通行为（避免打开新窗口把 SPA 状态丢掉）
 */
const renderer = {
  code(token) {
    // 语言标记可能带额外信息（```js title="x"），只取第一个词
    const lang = String(token.lang || '').trim().split(/\s+/)[0].toLowerCase();
    // 代码正文（marked 已把缩进/围栏剥掉）
    const code = token.text || '';

    // Mermaid：输出可被 JS 找到的 <pre class="mermaid">，先显示源码，再异步替换成 SVG
    if (lang === 'mermaid') {
      return '<div class="md-mermaid"><pre class="mermaid">' + escapeHtml(code) + '</pre></div>';
    }

    // 代码高亮：语言已知才高亮，未知语言原样转义显示
    let body;
    if (lang && hljs.getLanguage(lang)) {
      try {
        // highlight() 返回的是已转义的安全 HTML
        body = hljs.highlight(code, { language: lang }).value;
      } catch (e) {
        // 高亮失败不能影响代码展示，退化为纯文本
        body = escapeHtml(code);
      }
    } else {
      body = escapeHtml(code);
    }

    // 语言标签：没有语言时显示 text，避免标题栏空着
    const label = lang ? escapeHtml(lang) : 'text';
    // 复制按钮用事件委托统一处理（见 bindCopyHandler），这里只放标记
    return '<div class="md-code-card">' +
      '<div class="md-code-head">' +
        '<span class="md-code-lang">' + label + '</span>' +
        '<button type="button" class="md-copy">复制</button>' +
      '</div>' +
      '<pre class="md-code-block"><code class="hljs' +
        (lang ? ' language-' + escapeHtml(lang) : '') + '">' + body + '</code></pre>' +
      '</div>';
  },

  codespan(token) {
    // 行内代码：内容必须转义，否则 ` <img onerror> ` 会被当标签执行
    return '<code class="md-inline-code">' + escapeHtml(token.text) + '</code>';
  },

  link(token) {
    // token.tokens 是链接文字的 inline token，交给 parser 递归渲染（支持粗体等）
    const text = this.parser.parseInline(token.tokens || []);
    const href = token.href || '';
    // 只给 http(s) 外链加新窗口，避免把页内锚点/相对路径也弹新页
    const external = /^https?:\/\//i.test(href);
    const attrs = external ? ' target="_blank" rel="noopener noreferrer"' : '';
    const title = token.title ? ' title="' + escapeHtml(token.title) + '"' : '';
    // href 交给 DOMPurify 再做一次协议校验（javascript: 会被清掉）
    return '<a href="' + escapeHtml(href) + '" class="md-link"' + title + attrs + '>' + text + '</a>';
  },
};

/* 3.5 创建解析器实例
 * breaks: true —— 单个换行也当 <br>，与旧版渲染行为一致（模型回答里常用单换行分行）
 * gfm: true    —— 表格 / 任务列表 / 删除线 / 自动链接
 * 两个实例：
 *   mdCited —— AI 回答用，带 [n] 引用角标扩展
 *   mdPlain —— 原始资料用，不把正文里的 [n] 变成"看起来能点但点了没反应"的角标
 */
function createParser(withCitations) {
  const parser = new Marked();
  parser.use({
    gfm: true,
    breaks: true,
    renderer,
    extensions: withCitations
      ? [blockMathExt, inlineMathExt, citeExt]
      : [blockMathExt, inlineMathExt],
  });
  return parser;
}
// AI 回答：带引用角标
const md = createParser(true);
// 原始资料 / chunk 原文：不带引用角标
const mdPlain = createParser(false);

/* ============================================================
 * 四、HTML 消毒
 * ------------------------------------------------------------
 * 模型输出 = 不可信输入，必须过 DOMPurify 再 v-html。
 * ADD_ATTR：链接新窗口属性 + 引用编号；data-* 默认放行，但显式写上更稳。
 * ============================================================ */
const SANITIZE_OPTS = {
  ADD_ATTR: ['target', 'rel', 'data-ref'],
  // 复制按钮是合法的交互元素，DOMPurify 默认允许，这里显式声明防止配置变化
  ADD_TAGS: ['button'],
  // 这些标签在回答里没有任何正当用途，直接禁止
  FORBID_TAGS: ['style', 'form', 'input', 'textarea', 'select', 'iframe', 'object', 'embed'],
};

// 统一渲染入口：marked 解析 → DOMPurify 消毒 → 回填公式
function renderHtml(src, parser) {
  // 每次渲染重置公式仓库，避免上一次的公式串进这一次
  mathStore = [];

  // 1) Markdown → HTML
  const rawHtml = (parser || md).parse(String(src == null ? '' : src));

  // 2) XSS 消毒
  const safeHtml = DOMPurify.sanitize(rawHtml, SANITIZE_OPTS);

  // 3) 公式回填：只认本模块生成的占位符，普通文本里的 @@KATEX_x@@ 不会被误伤
  //    （实际几乎不可能出现在模型输出里；即便出现也只是原样保留）
  return safeHtml.replace(/@@KATEX_(\d+)@@/g, (m, idx) => {
    const item = mathStore[Number(idx)];
    // 仓库里没有就原样返回，避免输出空白
    return item ? renderKatex(item[0], item[1]) : m;
  });
}

/* ============================================================
 * 五、思考块剥离 + 引用归一（仅 AI 回答需要）
 * ============================================================ */
function normCite(s) {
  s = String(s == null ? '' : s);

  /* 5.1 剥离"思考块"
   * 不同模型输出"内心 OS"的方式不一样，这里把常见形式都干掉：
   *   - ```thinking ... ``` 代码块
   *   - <think>...</think> / <thinking>...</thinking>
   *   - «thinking»...«/thinking»
   *   - 行首 "### 思考过程 / Thinking Process" 开头的整段
   */
  // 代码块包裹的思考内容
  s = s.replace(/```(?:thinking|reasoning|thought)[\s\S]*?```/gi, '');
  // 成对标签包住的整段（必须放在"删裸标签"之前，否则再也匹配不到）
  s = s.replace(/<think(?:ing)?>[\s\S]*?<\/think(?:ing)?>/gi, '');
  // 没配成对的裸标签本身
  s = s.replace(/<\/?think(?:ing)?>/gi, '');
  // 书名号包裹的思考段
  s = s.replace(/«(?:think|thinking|reasoning)»[\s\S]*?«\/(?:think|thinking|reasoning)»/gi, '');
  // 行首"### 思考过程"整段：吃到下一个空行或文末
  s = s.replace(/^\s*(?:###\s*)?(?:思考过程|Thinking Process|Reasoning|思考|Thinking)\s*[:：]?[\s\S]*?(?=\n\s*\n|$)/i, '');

  /* 5.2 REFxx → [n]
   * 模型爱写 "REF 5" / "ref12"，统一改写成 [5] / [12]，
   * 之后才能被 citeExt 识别成引用角标。
   */
  s = s.replace(/REF\s*(\d+)/gi, '[$1]');

  /* 5.3 干掉 LightRAG 默认追加的 References 段
   * 前端有独立的引用悬浮面板，这段列文件路径只会重复占版面。
   */
  s = s.replace(/\n{0,2}#{1,3}\s*References[\s\S]*$/i, '');

  return s;
}

/* ============================================================
 * 六、对外渲染接口
 * ============================================================ */

/**
 * mdToHtml(s) —— AI 回答专用
 * 流程：剥思考块 → 归一引用 → Markdown/公式/Mermaid 渲染 → 消毒
 * 返回的 HTML 里，[n] 已变成 <span class="cite" data-ref="n">，悬浮/点击逻辑不变。
 */
export function mdToHtml(s) {
  // 空值直接返回空串，避免模板里出现 "null"
  if (s == null || s === '') return '';
  return renderHtml(normCite(s));
}

/**
 * renderMarkdown(s) —— 通用 Markdown 渲染
 * 用于：文档原文、chunk 原文、日志里的历史回答、会话消息等。
 * 不做思考块剥离（原文里出现 "思考" 二字不该被删），也不把 [n] 当引用角标
 * （原始资料里的方括号数字不是回答引用，点不了会让人困惑）。
 */
export function renderMarkdown(s) {
  if (s == null || s === '') return '';
  return renderHtml(String(s), mdPlain);
}

/* ============================================================
 * 七、DOM 增强：Mermaid 出图 + 代码复制
 * ============================================================ */

// mermaid 体积较大（数百 KB），用动态 import 做成独立 chunk，首屏不加载
let mermaidLoader = null;
// mermaid.render 需要全局唯一 id，这里用递增序号生成
let mermaidSeq = 0;

// 懒加载 mermaid 并初始化（只初始化一次）
function loadMermaid() {
  if (!mermaidLoader) {
    mermaidLoader = import('mermaid').then((mod) => {
      const mermaid = mod.default || mod;
      mermaid.initialize({
        // 不自动扫描页面：由 hydrateRichContent 精确控制渲染时机
        startOnLoad: false,
        // 浅色主题，与项目整体配色一致
        theme: 'default',
        // strict：禁止 click 回调 / 内联 HTML 等危险特性
        securityLevel: 'strict',
      });
      return mermaid;
    }).catch((err) => {
      // 加载失败后允许下一次重试
      mermaidLoader = null;
      throw err;
    });
  }
  return mermaidLoader;
}

/* 7.1 代码复制：委托到 document 上，避免每个代码块都挂监听
 * 只绑定一次；组件卸载后监听仍在，但它只处理 .md-copy 点击，开销可以忽略
 */
let copyBound = false;
function bindCopyHandler() {
  if (copyBound || typeof document === 'undefined') return;
  copyBound = true;
  document.addEventListener('click', (e) => {
    // 事件目标可能不是元素（如文本节点），用 closest 前先做存在性判断
    const target = e.target;
    const btn = target && target.closest ? target.closest('.md-copy') : null;
    if (!btn) return;
    // 找到按钮所在的代码卡片，再取里面的 code
    const card = btn.closest('.md-code-card');
    const codeEl = card ? card.querySelector('code') : null;
    if (!codeEl) return;
    const text = codeEl.textContent || '';
    // 复制成功后的反馈：按钮文字短暂变成"已复制"
    const done = () => {
      btn.textContent = '已复制';
      setTimeout(() => { btn.textContent = '复制'; }, 1500);
    };
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(done).catch(() => fallbackCopy(text, done));
    } else {
      fallbackCopy(text, done);
    }
  });
}

// 老浏览器 / 非安全上下文（http + 非 localhost）的复制兜底
function fallbackCopy(text, done) {
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    // 移出视口，避免页面闪一下
    ta.style.position = 'fixed';
    ta.style.left = '-9999px';
    document.body.appendChild(ta);
    ta.select();
    document.execCommand('copy');
    document.body.removeChild(ta);
    done();
  } catch (e) {
    // 复制失败就不做反馈，用户可手动选中
  }
}

/* 7.2 hydrateRichContent(root)
 * 在 v-html 写入 DOM 之后调用（nextTick），做两件事：
 *   1) 绑定代码复制（一次性）
 *   2) 把所有还没渲染的 pre.mermaid 换成 Mermaid 生成的 SVG
 * 注意：
 *   - 流式输出过程中不要调用（半截图会解析失败）；等 streaming=false 再调
 *   - 已经渲染过的节点不会重复处理（data-mermaid-state）
 */
export async function hydrateRichContent(root) {
  // root 可能是 null（组件还没挂载）或普通元素，做一次防御
  if (!root || typeof root.querySelectorAll !== 'function') return;
  // 复制按钮是纯 DOM 监听，和 mermaid 无关，先绑上
  bindCopyHandler();

  // 收集待渲染的 Mermaid 源码节点
  const nodes = Array.from(root.querySelectorAll('pre.mermaid'))
    .filter((n) => !n.getAttribute('data-mermaid-state'));

  // 没有图就直接结束，不用加载 mermaid 那几百 KB
  if (!nodes.length) return;

  // 懒加载失败（网络/构建问题）时把所有节点标成 failed，避免反复重试卡顿
  let mermaid;
  try {
    mermaid = await loadMermaid();
  } catch (e) {
    nodes.forEach((n) => n.setAttribute('data-mermaid-state', 'failed'));
    return;
  }

  // 串行渲染：mermaid.render 内部会操作全局临时节点，并发容易互相踩
  for (const node of nodes) {
    // 等待期间节点可能已被 Vue 卸载（流式重渲染会整块替换）
    if (!node.isConnected) continue;
    // 源码：Mermaid 语法本体（renderer 里已转义，这里 textContent 拿回原文）
    const code = (node.textContent || '').trim();
    if (!code) continue;

    // 标记 rendering，避免同一节点被两次 hydrate 并发处理
    node.setAttribute('data-mermaid-state', 'rendering');
    try {
      // id 必须唯一且以字母开头
      const id = 'md-mermaid-' + (++mermaidSeq);
      const { svg } = await mermaid.render(id, code);
      // render 是异步的，回来时节点可能已经不在文档里
      if (!node.isConnected) continue;
      // 用 div 包住 SVG：方便 CSS 控制最大宽度、居中、滚动
      const holder = document.createElement('div');
      holder.className = 'md-mermaid-svg';
      holder.innerHTML = svg;
      // 用 SVG 替换源码节点
      node.replaceWith(holder);
      // 清理 mermaid 内部残留的临时节点（mermaid 会临时建一个 id="d<id>" 的容器）
      // 注意：不能按 id 本身去删——mermaid 生成的 <svg id="<id>"> 就在我们的 holder 里，
      // 误删会把刚插入的图整个移除（表现为容器空着）
      const tmp = document.getElementById('d' + id);
      if (tmp && tmp.parentNode) tmp.parentNode.removeChild(tmp);
    } catch (err) {
      // 语法错误：保留源码 + 标记失败，CSS 会给一个"渲染失败"的提示条
      node.setAttribute('data-mermaid-state', 'failed');
      if (node.parentNode && node.parentNode.classList) {
        node.parentNode.classList.add('md-mermaid-error');
      }
    }
  }
}

/* ============================================================
 * 八、等待动画 / 流式光标（原样保留）
 * ============================================================ */

/**
 * waitingHtml(stage) —— 首字节到达前的占位动画
 *   stage='search'   检索资料（默认）
 *   stage='thinking' 推理模型思考中（尚未产出正文）
 *   stage='generate' 正在生成回答
 *   stage='finalize' 收尾
 * 配套样式：main.css 的 .typing / .typing-dots / .caret
 */
export function waitingHtml(stage) {
  const txt = stage === 'thinking' ? '模型正在深入思考（推理模型，约需 10~30 秒）…'
    : stage === 'generate' ? '正在生成回答'
    : stage === 'finalize' ? '正在收尾'
    : '正在检索资料';
  return '<div class="typing" data-stage="' + (stage || 'search') + '">' +
    '<span class="typing-dots"><i></i><i></i><i></i></span>' +
    '<span class="typing-text">' + txt + '<span class="caret"></span></span>' +
    '</div>';
}

/**
 * streamCaretHtml() —— 流式回答末尾的闪烁光标
 * 单独成函数是为了避免模板 v-html 属性里双引号提前闭合。
 */
export function streamCaretHtml() {
  return '<span class="stream-caret"></span>';
}
