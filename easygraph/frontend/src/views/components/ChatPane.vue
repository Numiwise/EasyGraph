<!--
  ChatPane.vue —— 聊天面板（从 QueryView 拆分）
  ------------------------------------------------------------
  业务：聊天气泡列表（AI 流式 / 用户文本）+ 底部输入区（回车发送 / Shift+Enter 换行）
  QueryView 中"初始态(#qcenter)"与"提问后(#qmain)"两处聊天区模板完全相同，
  抽出本组件消除重复；事件（点击/悬浮/滚动）通过 emits 转发给父组件处理
  （引用气泡 hover、贴底检测等仍是父组件职责）。
  expose：scrollEl（滚动容器 DOM）、textareaEl（输入框原生元素，父组件用来聚焦）
-->
<template>
  <div class="chat-pane">
    <!-- 聊天滚动区 -->
    <div ref="scrollEl" class="chat-scroll" @click="$emit('chat-click', $event)"
      @mouseover="$emit('chat-over', $event)" @mousemove="$emit('chat-move', $event)"
      @mouseleave="$emit('chat-leave', $event)" @scroll="$emit('chat-scroll', $event)">
      <div class="bubbles">
        <div v-for="(m, i) in messages" :key="i" class="bubble-row" :class="m.role">
          <div v-if="m.role === 'ai'" class="avatar">AI</div>
          <!--
            AI 气泡用 v-html 注入 mdToHtml 输出；用户气泡用 escapeHtml 转义。
            四种渲染分支：
            1) 检索阶段（!m.html && m.streaming）→ "正在检索资料" + 三圆点动画
            2) 流式正在生成（m.streaming && !m.html）→ "正在生成回答" + 三圆点动画
            3) 流式响应中（m.streaming && m.html）    → 真实 markdown + 末尾闪烁光标
            4) 完成                                  → 真实 markdown（无光标）
          -->
          <div v-if="m.role === 'ai'" class="bubble" :class="m.role"
            v-html="m.html ? (m.html + (m.streaming ? streamCaretHtml() : ''))
                             : waitingHtml(m.streaming ? 'generate' : 'search')"></div>
          <div v-else class="bubble" :class="m.role" v-html="escapeHtml(m.text)"></div>
          <div v-if="m.role === 'user'" class="avatar me">你</div>
        </div>
        <div class="bubbles-end"></div>
      </div>
    </div>

    <!-- 输入区：固定在底部，ChatGPT 风格 -->
    <div class="chat-input">
      <div class="input-wrap">
        <el-input
          :model-value="modelValue"
          class="chat-textarea"
          type="textarea"
          :rows="1"
          :disabled="loading"
          :placeholder="placeholder"
          @update:model-value="$emit('update:modelValue', $event)"
          @keydown.enter.exact.prevent="$emit('send')"
          @keydown.shift.enter.exact="appendNewline"
          @keydown.ctrl.enter="$emit('send')"
          @input="autoResize"
          ref="inputComp"></el-input>
        <el-button
          type="primary"
          class="send-btn"
          :loading="loading"
          :disabled="loading || !modelValue || !modelValue.trim()"
          @click="$emit('send')">
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none">
            <path d="M2.01 21L23 12 2.01 3 2 10l15 2-15 2z" fill="currentColor"/>
          </svg>
        </el-button>
      </div>
    </div>
  </div>
</template>

<script setup>
// ref 用来拿原生 DOM / 组件实例；nextTick 用于等 DOM 更新后再量高度、移光标
import { ref, nextTick } from 'vue';
// 气泡渲染工具（与 QueryView 同源）：markdown 转 HTML + 等待/流式动画的 HTML 片段
import { waitingHtml, streamCaretHtml } from '../../utils/markdown.js';

/* ============================================================================
 * Props / Emits —— 与父组件 QueryView 的分工
 * ============================================================================
 * 本组件只负责"把消息画出来 + 收集输入"，不持有会话状态、不发请求：
 *   messages    —— 父组件维护的消息数组，流式回答就是不断替换最后一条的 html
 *   loading     —— 是否正在等回答：为真时输入框与发送键都禁用
 *   placeholder —— 输入框占位文案（初始态/追问态文案不同，由父组件给）
 *   modelValue  —— 输入内容，配合 update:modelValue 实现 v-model
 * 事件除 send 外，都是把聊天区的鼠标/滚动事件原样转发给父组件：
 * 引用气泡 hover、贴底检测等逻辑仍留在 QueryView，本组件只管展示与输入。
 * expose：scrollEl / textareaEl / focusInput / scrollToBottom，
 * 让父组件能直接控制滚动位置与输入焦点（流式追加后要贴底、发送后要回车继续问）。
 * ============================================================================ */
// defineProps：父 → 子单向下发，消息内容完全由父组件决定，这里绝不本地改写
const props = defineProps({
  // 消息数组：每条含 role（ai/user）、text、html、streaming
  messages: { type: Array, required: true },
  // 是否正在等回答：为真时禁用输入与发送，避免并发提问把上下文打乱
  loading: { type: Boolean, default: false },
  // 输入框占位文案，由父组件按"首次提问 / 继续追问"切换
  placeholder: { type: String, default: '输入问题，回车发送（Shift+Enter 换行）' },
  // 输入内容：父组件用 v-model 绑定，本组件通过 emit 回写，不在本地留副本
  modelValue: { type: String, default: '' }
});

// defineEmits：向父组件回传输入变化、发送动作，以及聊天区的鼠标/滚动事件
const emit = defineEmits(['update:modelValue', 'send',
  // 以下事件原样转发给父组件：引用气泡 hover、贴底检测都在 QueryView 里实现
  'chat-click', 'chat-over', 'chat-move', 'chat-leave', 'chat-scroll']);

/* ============================================================================
 * DOM 引用 —— 父组件通过 expose 拿到它们来操作滚动与焦点
 * ============================================================================ */
// 滚动容器的 DOM 引用（模板 ref="scrollEl"），父组件靠它判断是否贴底
const scrollEl = ref(null);
// el-input 组件实例（模板 ref="inputComp"），可取内部 textarea 做聚焦与量高
const inputComp = ref(null);

/* ============================================================================
 * 渲染辅助
 * ============================================================================ */
/**
 * escapeHtml —— 把用户输入的纯文本转义成可安全塞进 v-html 的 HTML。
 * 用户消息也走 v-html（为了保留换行），所以必须先转义：
 * 否则用户输入一段 <img onerror=...> 就能在本页面执行脚本（XSS）。
 */
function escapeHtml(s) {
  // null/undefined 兜底成空串，String() 保证后续 replace 总有对象可处理
  return String(s == null ? '' : s)
    // 先转 &，否则后面生成的 &lt; 会被二次转义成 &amp;lt;
    .replace(/&/g, '&' + 'amp;')
    // 转义左尖括号，堵住标签注入
    .replace(/</g, '&' + 'lt;')
    // 转义右尖括号
    .replace(/>/g, '&' + 'gt;')
    // 换行转 <br>，保留用户敲出来的段落感
    .replace(/\n/g, '<br>');
}

/* ============================================================================
 * 输入框行为：换行、自适应高度、聚焦
 * ============================================================================ */
/**
 * appendNewline —— Shift+Enter 换行：往 v-model 值尾部追加 \n 并回写父组件。
 * 输入框是受控的（值存在父组件），必须通过 emit 改；
 * 直接改 DOM 会在下一次渲染被父组件的值覆盖掉。
 */
function appendNewline() {
  // 在现有内容后追加一个换行（props 兜底空串，避免拼出 "undefined"）
  const next = String(props.modelValue || '') + '\n';
  // 按 v-model 约定回写，父组件的 modelValue 随之更新
  emit('update:modelValue', next);
  // 等父组件值回写、DOM 重排完成后再调高度和光标
  nextTick(() => {
    // 先按新内容重算高度，否则光标位置会算在旧高度上
    autoResize();
    // 取内部原生 textarea
    const el = inputComp.value?.textarea;
    // 光标移到内容末尾，用户接着往下敲
    if (el) el.selectionStart = el.selectionEnd = next.length;
  });
}

/**
 * autoResize —— 输入框自适应高度：内容多了撑高，到 120px 后改为内部滚动。
 * 每次 input 与换行后调用；el-input 本身不会随内容长高。
 */
function autoResize() {
  // 等 DOM 把新文本渲染出来，scrollHeight 才是准确的内容高度
  nextTick(() => {
    // 取内部原生 textarea
    const el = inputComp.value?.textarea;
    // 拿不到节点（组件还没挂载）就跳过
    if (el) {
      // 先归零再读 scrollHeight，否则高度只增不减
      el.style.height = 'auto';
      // 取内容高度与 120px 的较小值，超出部分交给内部滚动
      el.style.height = Math.min(el.scrollHeight, 120) + 'px';
    }
  });
}

/** focusInput —— 供父组件在发送完成 / 切回会话后把焦点还给输入框 */
function focusInput() {
  // 取内部原生 textarea
  const el = inputComp.value?.textarea;
  // 节点存在且有 focus 方法才调用（防御未挂载时就被父组件调用）
  if (el && el.focus) el.focus();
}

/**
 * scrollToBottom —— 滚动到底部；返回是否真的滚了，父组件据此维护"是否贴底"。
 * force=true 用于初次进入会话、刚发出消息这类必须见底的场景。
 */
function scrollToBottom(force) {
  // 滚动容器 DOM；未挂载时直接当作"没滚动"
  const el = scrollEl.value;
  // 没有容器就没有可滚的东西
  if (!el) return false;
  // 距底部 80px 以内视为贴底（留余量，轻微上滑不算用户离开底部）
  const near = el.scrollHeight - el.scrollTop - el.clientHeight < 80;
  // 强制滚动或本来就贴底时才动，避免用户翻历史时被流式输出拽回底部
  if (force || near) { el.scrollTop = el.scrollHeight; return true; }
  // 用户正在看历史：不动滚动位置，返回 false 让父组件知道"没贴底"
  return false;
}

// 暴露给父组件：滚动容器、原生 textarea、聚焦与滚动方法
defineExpose({ scrollEl, textareaEl: () => inputComp.value?.textarea, focusInput, scrollToBottom });
</script>

<style scoped>
/* 面板根容器：占满父级 flex 列容器（#qcenter 下的 .chat-card / #qleft） */
.chat-pane {
  flex: 1 1 auto;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

/* 聊天滚动容器 */
.chat-scroll {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  padding: 18px 20px;
  background: var(--surface);
}

/* 气泡列表 */
.bubbles {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.bubbles-end { height: 1px; }
.bubble-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}
.bubble-row.user { justify-content: flex-end; }
.bubble-row.ai { justify-content: flex-start; }

/* 头像圆 */
.avatar {
  width: 30px;
  height: 30px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 800;
  color: #fff;
  background: linear-gradient(135deg, #1f6feb, #4a3873);
  box-shadow: 0 4px 10px rgba(31, 45, 61, .18);
  flex: 0 0 30px;
}
.avatar.me {
  background: linear-gradient(135deg, #b45309, #ff9f43);
}
.bubble {
  max-width: 78%;
  padding: 10px 14px;
  border-radius: 12px;
  font-size: 13.5px;
  line-height: 1.7;
  word-break: break-word;
}
.bubble.user {
  background: var(--primary-soft);
  color: var(--text-1);
  border-top-right-radius: 4px;
}
.bubble.ai {
  background: var(--surface-2);
  color: var(--text-1);
  border: 1px solid var(--border);
  border-top-left-radius: 4px;
}
.bubble.ai :deep(.cite) {
  color: var(--primary);
  font-weight: 700;
  cursor: pointer;
  padding: 0 2px;
}
.bubble.ai :deep(.cite:hover) {
  text-decoration: underline;
}
.bubble.ai :deep(.md-p) { margin: 0 0 8px; }
.bubble.ai :deep(.md-h) { color: var(--primary-strong); margin: 8px 0 4px; }
.bubble.ai :deep(.md-code) {
  background: #0f1a2a;
  color: #e8eefb;
  padding: 1px 6px;
  border-radius: 4px;
  font-family: ui-monospace, Menlo, Consolas, monospace;
  font-size: 12.5px;
}
.bubble.ai :deep(.md-list) { margin: 4px 0 8px 18px; }

/* ============================================================
 * ChatGPT 风格底部固定输入区
 * ============================================================ */
.chat-input {
  flex: 0 0 auto;
  padding: 12px 16px 14px;
  background: var(--surface);
  border-top: 1px solid var(--border);
}
.input-wrap {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  background: #f4f6f8;
  border: 1px solid var(--border-2);
  border-radius: 12px;
  padding: 6px 6px 6px 12px;
  box-shadow: 0 2px 8px rgba(15, 26, 42, .08);
  transition: border-color 0.15s, box-shadow 0.15s;
}
.input-wrap:focus-within {
  border-color: var(--primary);
  box-shadow: 0 2px 12px rgba(31, 111, 235, .15);
}
.chat-textarea {
  flex: 1;
  min-height: 24px;
  max-height: 120px;
}
.chat-textarea :deep(.el-textarea__inner) {
  border: none;
  background: transparent;
  resize: none;
  padding: 4px 0;
  font-size: 14px;
  line-height: 1.5;
  color: var(--text-1);
  box-shadow: none !important;
}
.chat-textarea :deep(.el-textarea__inner::placeholder) {
  color: var(--text-3);
}
.chat-textarea :deep(.el-textarea__inner:disabled) {
  background: transparent;
}
.send-btn {
  flex: 0 0 auto;
  width: 34px;
  height: 34px;
  min-width: 34px;
  padding: 0;
  border-radius: 8px;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: background-color 0.15s, transform 0.1s;
}
.send-btn:not(:disabled):hover {
  background: var(--primary-strong);
  transform: scale(1.05);
}
.send-btn:not(:disabled):active {
  transform: scale(0.95);
}
.send-btn:disabled {
  background: var(--border);
  opacity: 0.6;
}

/* "打字中"动画（waitingHtml/streamCaretHtml 生成的 DOM 用） */
.typing {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  color: var(--text-3);
  font-size: 12.5px;
}
.typing-dots { display: inline-flex; gap: 4px; }
.typing-dots i {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #1f6feb;
  animation: typingBounce 1.2s infinite ease-in-out;
}
.typing-dots i:nth-child(2) { animation-delay: .15s; }
.typing-dots i:nth-child(3) { animation-delay: .3s; }
@keyframes typingBounce {
  0%, 80%, 100% { transform: scale(0.6); opacity: 0.4; }
  40% { transform: scale(1); opacity: 1; }
}
.typing-text { position: relative; }
.typing .caret {
  display: inline-block;
  width: 2px;
  height: 1em;
  margin-left: 2px;
  vertical-align: -2px;
  background: currentColor;
  animation: caretBlink 1s step-end infinite;
}
@keyframes caretBlink { 50% { opacity: 0; } }
</style>
