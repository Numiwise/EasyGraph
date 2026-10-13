<!--
  EntityList.vue —— 跨视图共用的实体列表组件
  ------------------------------------------------------------
  业务：文档详情页（DocDetailView）+ 主题洞察页（TopicInsightsView）都用到
  实体列表，需求："实体/关系/块布局应该复用"。
  数据：[{ name, type, description, filePath }]
  展示：name + 类型胶囊 + 描述（截 2 行）+ 文件路径（可选）
-->
<template>
  <div :class="['el-list', { matrix: layout === 'matrix' }]">
    <div v-if="!items || !items.length" class="empty-mini">{{ emptyText || '没有实体' }}</div>
    <!--
      每张卡：名字 + 类型胶囊 + 描述（默认截断 2 行，点卡片展开全文；用户要求"太长的话用户点开可往下看，
      展开后行高适应"）。list 模式也支持点击展开。
      类型胶囊用全局 entityTypePalette —— 图谱节点/标签/图例都是同一套配色
    -->
    <div v-for="(e, i) in items" :key="e.name + i" class="el-item" @click="toggle(i)">
      <div class="el-head">
          <span class="el-name">{{ e.name }}</span>
          <span class="el-type" :style="{ background: typeColor(e.type).bg, color: typeColor(e.type).fg }">{{ e.type || '其他' }}</span>
        </div>
      <div class="el-desc" :class="{ open: opened[i] }" :title="e.description">{{ e.description || '（暂无描述）' }}</div>
      <div v-if="e.filePath" class="el-path">📄 {{ baseName(e.filePath) }}</div>
    </div>
  </div>
</template>

<script setup>
import { reactive } from 'vue';
import { entityTypeColor } from '../utils/entityTypePalette';
defineProps({
  items:     { type: Array,  default: () => [] },
  emptyText: { type: String, default: '' },
  // list = 一行一条；matrix = 三列紧凑卡片（用户要求"实体也是三列"）
  layout:    { type: String, default: 'list' }
});
function typeColor(t) { return entityTypeColor(t); }
// 每张卡"描述是否展开"（默认截断，点击展开/收起；行高自适应）
const opened = reactive({});
function toggle(i) { opened[i] = !opened[i]; }
function baseName(p) {
  if (!p) return '';
  return String(p).split(/[\\/]/).pop();
}
</script>

<style scoped>
/* ============ list 模式（详情页默认）：一行一条 ============ */
.el-list { display: flex; flex-direction: column; gap: 8px; }
.el-item {
  background: #f8fafc; border-radius: 8px; border: 1px solid #eef2f7;
  padding: 10px 14px; font-size: 14px;
  display: flex; flex-direction: column; gap: 6px;
}
.el-list .el-head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.el-name { font-weight: 700; color: #0f1a2a; word-break: break-all; font-size: 14px; }
.el-type {
  font-size: 12px; padding: 3px 10px;
  border-radius: 999px; font-weight: 700;
  /* 颜色由 entityTypePalette 提供（每种实体类型唯一配色） */
}
.el-desc { color: #34465c; line-height: 1.75; font-size: 14px;
  display: -webkit-box; line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
  cursor: pointer; }
/* 展开态：去掉行数限制，显示完整描述（行高自适应） */
.el-desc.open { display: block; -webkit-line-clamp: unset; overflow: visible; }
.el-path { color: #64748b; font-size: 13px; padding-top: 2px; word-break: break-all; }
.el-item { cursor: pointer; transition: box-shadow .15s; }
.el-item:hover { box-shadow: 0 4px 10px rgba(31,45,61,.08); }
.empty-mini { padding: 24px 0; color: #94a3b8; text-align: center; font-size: 14px; }

/* ============ matrix 模式：固定三列紧凑卡片（用户要求"实体也是三列"） ============ */
.el-list.matrix {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
  align-items: start;
}
.el-list.matrix .el-item {
  padding: 10px 12px; gap: 4px;
}
.el-list.matrix .el-name { font-size: 13.5px; }
.el-list.matrix .el-desc { line-height: 1.55; font-size: 12px; -webkit-line-clamp: 2; }
.el-list.matrix .el-type { font-size: 11px; padding: 2px 8px; }
/* 窄屏响应式：两列 / 一列 */
@media (max-width: 1100px) { .el-list.matrix { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 720px)  { .el-list.matrix { grid-template-columns: 1fr; } }
</style>