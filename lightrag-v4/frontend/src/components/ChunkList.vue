<!--
  ChunkList.vue —— 跨视图共用的"块/段落"列表组件
  ------------------------------------------------------------
  数据：[{ chunkId, chunkIdx, content, contentPreview }]
  展示：每块一条卡片（浅蓝渐变底），显示序号 + 预览 + 展开全文。
  用途：DocDetailView（按文档块）、TopicInsightsView（主题范围块）
-->
<template>
  <div :class="['cl-list', { matrix: layout === 'matrix' }]">
    <div v-if="!items || !items.length" class="empty-mini">{{ emptyText || '该范围没有块' }}</div>
    <div v-for="(c, i) in items" :key="c.chunkId || i" class="cl-item">
      <div class="cl-head">
        <span class="cl-idx">第 {{ (c.chunkIdx != null && c.chunkIdx >= 0) ? (c.chunkIdx + 1) : (i + 1) }} 段</span>
        <el-button v-if="c.content" size="small" link @click="toggle(c.chunkId)">
          {{ isOpen(c.chunkId) ? '收起 ▴' : '展开 ▾' }}
        </el-button>
      </div>
      <div v-if="c.contentPreview" class="cl-preview">{{ c.contentPreview }}</div>
      <div v-if="isOpen(c.chunkId) && c.content" class="cl-full">{{ c.content }}</div>
      <div v-else-if="!c.contentPreview && !c.content" class="cl-empty">该段暂无文本（可能未抽取成功）</div>
    </div>
  </div>
</template>

<script setup>
import { reactive as _reactive } from 'vue';
const openMap = _reactive({});
function isOpen(id) { return !!openMap[id]; }
function toggle(id) { openMap[id] = !openMap[id]; }
defineProps({
  items:     { type: Array,  default: () => [] },
  emptyText: { type: String, default: '' },
  layout:    { type: String, default: 'list' }    // list | matrix
});
</script>

<style scoped>
/* ============ list 模式（详情页默认）：一行一条 ============ */
.cl-list { display: flex; flex-direction: column; gap: 10px; }
.cl-item {
  background: linear-gradient(135deg, #f8fafc 0%, #f0f9ff 100%);
  border-radius: 10px; border: 1px solid #e0f2fe;
  padding: 12px 14px; font-size: 14px;
}
.cl-head {
  display: flex; align-items: center; gap: 10px; margin-bottom: 6px;
}
.cl-idx {
  flex: 0 0 auto; min-width: 92px; text-align: center; font-size: 12px; color: #4338ca;
  background: #e0e7ff; border-radius: 999px; padding: 3px 10px; font-weight: 700;
}
.cl-preview {
  font-size: 13px; color: #34465c; line-height: 1.8;
  padding: 6px 0; border-top: 1px dashed #e5e7eb; margin-top: 4px;
  display: -webkit-box; line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
}
.cl-full {
  font-size: 13px; color: #0f1a2a; line-height: 1.85; white-space: pre-wrap;
  background: #fff; border: 1px solid #e5e7eb; border-radius: 6px;
  padding: 10px 14px; margin-top: 8px; max-height: 360px; overflow-y: auto;
}
.cl-empty { font-size: 12px; color: #94a3b8; padding: 6px 0; }
.empty-mini { padding: 24px 0; color: #94a3b8; text-align: center; font-size: 14px; }

/* ============ matrix 模式：固定三列紧凑卡片（用户要求"块矩阵三列就够"） ============ */
.cl-list.matrix {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
  align-items: start;
}
.cl-list.matrix .cl-item {
  padding: 10px 12px;
}
/* 默认显示部分内容（3 行截断），点"展开"看全文（全文占满该卡片整列宽） */
.cl-list.matrix .cl-preview {
  font-size: 12px; line-height: 1.7; -webkit-line-clamp: 3;
}
/* 展开全文在矩阵里允许撑高该卡片（align-items:start 保证行高自适应） */
.cl-list.matrix .cl-full {
  max-height: 300px; font-size: 12px; line-height: 1.75; padding: 8px 10px;
}
/* 窄屏响应式：两列 / 一列 */
@media (max-width: 1100px) { .cl-list.matrix { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 720px)  { .cl-list.matrix { grid-template-columns: 1fr; } }
</style>