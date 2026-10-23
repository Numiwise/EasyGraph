<!--
  MarkdownView.vue —— 可复用的 Markdown 渲染容器
  ------------------------------------------------------------
  业务用途：
    全站所有"Markdown 文本"（AI 回答 / chunk 原文 / 文档原文 / 日志回答）
    都用这一个组件渲染，保证：
      - 公式（KaTeX）、Mermaid 图、代码高亮、表格观感一致
      - Mermaid 在 DOM 更新后自动出图（utils/markdown.js 的 hydrateRichContent）
      - 代码块自带"复制"按钮

  两种用法：
    1) 直接给 Markdown 源码：
       <MarkdownView :source="rawText" />
       <MarkdownView :source="answer" citations />   ← 需要 [n] 引用角标时加 citations
    2) 已经渲染好的 HTML（聊天流式场景，父组件每帧已算好）：
       <MarkdownView :html="m.html" :streaming="m.streaming" />

  streaming：
    true 时不执行 Mermaid 渲染。因为流式过程中 ```mermaid 代码块可能只写了一半，
    强行解析会失败且留下错误状态；等流结束再一次性出图。
-->
<template>
  <!--
    .md-body 是全局样式类（styles/main.css），负责标题/段落/表格/代码块的统一排版
    v-html 内容已在 utils/markdown.js 里过 DOMPurify，安全
  -->
  <div ref="root" class="md-body" :class="{ 'md-dense': dense }" v-html="html"></div>
</template>

<script setup>
// computed：source/html 变化时自动重算；watch：渲染结果变化后触发 Mermaid/复制按钮增强
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
// 渲染内核与 DOM 增强
import { hydrateRichContent, mdToHtml, renderMarkdown } from '../../utils/markdown.js';

/* ============================================================
 * Props
 * ============================================================ */
const props = defineProps({
  // Markdown 源码（与 html 二选一，html 优先）
  source: { type: String, default: '' },
  // 已渲染好的 HTML（聊天流式场景父组件已经算过，避免重复解析）
  html: { type: String, default: '' },
  // true 时用 mdToHtml（剥思考块 + 归一引用），false 时用 renderMarkdown（原文）
  citations: { type: Boolean, default: false },
  // 紧凑排版：hover 气泡 / chunk 卡片这类小面积场景用
  dense: { type: Boolean, default: false },
  // 是否正在流式输出：true 时跳过 Mermaid 渲染
  streaming: { type: Boolean, default: false },
});

// 容器 DOM：hydrateRichContent 的扫描起点
const root = ref(null);

// 最终要 v-html 的 HTML：html 属性优先，否则按 source 现场渲染
const html = computed(() => {
  if (props.html) return props.html;
  const src = props.source || '';
  return props.citations ? mdToHtml(src) : renderMarkdown(src);
});

// 防抖定时器：流式回答每几十毫秒就会更新一次 HTML，
// 每次都去扫 Mermaid 既慢又容易撞上半截代码块，所以合并成一次
let timer = null;

// 计划一次 DOM 增强（Mermaid 出图 + 绑定代码复制）
function scheduleHydrate(delay = 0) {
  if (timer) clearTimeout(timer);
  timer = setTimeout(async () => {
    timer = null;
    // 流式中只更新文字，不做 Mermaid（见文件头说明）
    if (props.streaming) return;
    // 等这次 v-html 真正写进 DOM 再扫描
    await nextTick();
    hydrateRichContent(root.value);
  }, delay);
}

// HTML 变化：延迟 80ms 合并连续更新
watch(html, () => scheduleHydrate(80));
// 流式结束：立刻补一次 Mermaid 渲染
watch(() => props.streaming, (v) => { if (!v) scheduleHydrate(0); });
// 首次挂载：历史消息里可能直接带 mermaid / 代码块
onMounted(() => scheduleHydrate(0));
// 卸载时清掉定时器，避免回调操作已销毁的 DOM
onBeforeUnmount(() => { if (timer) clearTimeout(timer); });
</script>
