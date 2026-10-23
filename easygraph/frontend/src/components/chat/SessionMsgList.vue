<!--
  ============================================================================
  SessionMsgList.vue —— 会话对话内容列表（气泡形式）
  ============================================================================
  用途：
    历史会话展开区 / 任何需要展示「一问一答」对话流的地方。
    把消息数组渲染成 user / ai 两种气泡，内部处理加载中 / 空态。
  数据来源（由父组件按需拉取）：
    GET /api/conversations/{id}/messages → { messages: [...] }
  消息字段约定：
    - role：'user' | 'ai'
    - text：纯文本（QueryView 本地存储格式）
    - content：字符串或字符串数组（流式分段）
    - ts / createdAt / position：时间
  ============================================================================
-->
<template>
  <div class="sml-wrap">
    <div v-if="loading" class="sml-tip">加载对话中…</div>
    <div v-else-if="!messages.length" class="sml-tip">该会话没有对话内容</div>
    <div v-else class="sml-list">
      <div v-for="(m, i) in messages" :key="i" class="sml-item" :class="m.role === 'user' ? 'user' : 'ai'">
        <span class="sml-avatar">{{ m.role === 'user' ? '你' : 'AI' }}</span>
        <div class="sml-body">
          <!-- AI 回答是 Markdown：渲染后再显示；用户提问保持纯文本 -->
          <MarkdownView v-if="m.role !== 'user'" class="sml-text" dense :source="msgText(m)" />
          <div v-else class="sml-text">{{ msgText(m) }}</div>
          <div class="sml-time">{{ fmtTime(m.ts || m.createdAt || m.position) }}</div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * 导入区
 * ============================================================ */
// 引入 defineProps 用于声明组件 props
import { defineProps } from 'vue';
// 引入时间格式化工具函数
import { fmtTime } from '../../utils/format.js';
// 通用 Markdown 渲染组件：历史会话里的 AI 回答按 Markdown 显示
import MarkdownView from '../common/MarkdownView.vue';

/* ============================================================
 * Props
 * ============================================================ */
defineProps({
  // 消息数组（父组件拉取后传入）
  // 默认空数组，避免所有组件共享同一个空数组
  messages: { type: Array, default: () => [] },
  // 是否正在加载
  // 默认不加载状态
  loading: { type: Boolean, default: false }
});

/* ============================================================
 * 消息文本归一化
 * ------------------------------------------------------------
 *   user：直接显示原文
 *   ai  ：text 优先；content 是数组（流式分段）时拼接
 * ============================================================ */
function msgText(m) {
  // 防御性编程：消息为空时返回空字符串
  if (!m) return '';
  // 用户消息优先取 text，其次 content
  if (m.role === 'user') return m.text || m.content || '';
  // AI 消息有 text 字段时直接返回
  if (m.text) return m.text;
  // content 是数组时用换行符拼接
  if (Array.isArray(m.content)) return m.content.join('\n');
  // content 是字符串时直接返回
  if (typeof m.content === 'string') return m.content;
  // 都没有时返回空字符串
  return '';
}
</script>

<style scoped>
.sml-wrap { min-height: 60px; } /* 容器最小高度，避免加载时塌陷 */
.sml-tip { text-align: center; color: #94a3b8; font-size: 13px; padding: 18px 0; } /* 提示文字样式 */
.sml-list { display: flex; flex-direction: column; gap: 10px; } /* 消息列表垂直排列，间距 10px */
/* 单条消息：头像 + 文本气泡（user 右对齐 / ai 左对齐） */
.sml-item { display: flex; gap: 8px; align-items: flex-start; font-size: 14px; } /* flex 布局，头像和气泡间距 8px */
.sml-item.user { flex-direction: row-reverse; } /* 用户消息反向排列，头像在右 */
.sml-avatar {
  flex: 0 0 26px; width: 26px; height: 26px; /* 固定尺寸，不被压缩 */
  border-radius: 50%; /* 圆形头像 */
  display: flex; align-items: center; justify-content: center; /* flex 居中 */
  font-size: 11px; font-weight: 800; color: #fff; /* 头像文字样式 */
}
.sml-item.user .sml-avatar { background: linear-gradient(135deg, #b45309, #ff9f43); } /* 用户头像橙黄色渐变 */
.sml-item.ai .sml-avatar { background: linear-gradient(135deg, #1f6feb, #4a3873); } /* AI 头像蓝紫色渐变 */
.sml-body {
  max-width: 80%; /* 气泡最大宽度为容器的 80% */
  padding: 8px 12px; border-radius: 10px; /* 内边距和圆角 */
  background: #fff; border: 1px solid #e2e8f0; /* 白色背景 + 浅灰边框 */
}
.sml-item.user .sml-body { background: #e0e7ff; border-color: #c7d2fe; } /* 用户气泡浅蓝色背景 */
.sml-text { word-break: break-word; color: #1f2937; line-height: 1.7; } /* 文本断行、颜色 */
/* 用户提问是纯文本，保留换行；AI 回答交给 MarkdownView 排版 */
.sml-item.user .sml-text { white-space: pre-wrap; }
.sml-time { margin-top: 4px; font-size: 11px; color: #94a3b8; } /* 时间戳样式 */
</style>
