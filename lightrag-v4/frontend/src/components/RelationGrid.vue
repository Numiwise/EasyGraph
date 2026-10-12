<!--
  RelationGrid.vue —— 跨视图共用的关系三元组网格
  ------------------------------------------------------------
  业务：文档详情页 / 主题洞察页都要展示"关系"列表。
  需求："关系/块/实体布局应该一致，只是观察维度不同"。
  数据：[{ source, rel, target, relDesc, relKeywords, filePath }]
  展示：三列网格（起点 / 关系名 / 终点），行间对齐一致；
        关系名优先取 relKeywords（首段）→ relDesc（首段）→ rel。
-->
<template>
  <div :class="['rg-list', { matrix: layout === 'matrix' }]">
    <div v-if="!items || !items.length" class="empty-mini">{{ emptyText || '没有关系' }}</div>
    <!--
      三元组卡：起点 —关系名→ 终点。
      关系原文描述（relDesc）默认收起——用户要求"看到一点点，太多的由用户自己决定展开"；
      点卡片展开/收起（行高自适应）。
    -->
    <div v-for="(r, i) in items" :key="i" class="rg-item" @click="toggle(i)">
      <div class="rg-head">
        <span class="rg-src" :title="r.source">{{ r.source }}</span>
        <span class="rg-rel">{{ relLabel(r) }}</span>
        <span class="rg-tgt" :title="r.target">{{ r.target }}</span>
      </div>
      <div v-if="hasExtra(r)" class="rg-extra" :class="{ open: opened[i] }">
        {{ opened[i] ? extraText(r) : clip(extraText(r)) }}
        <span class="rg-more">{{ opened[i] ? '收起 ▴' : '展开 ▾' }}</span>
      </div>
    </div>
  </div>
</template>

<script setup>
import { reactive } from 'vue';
defineProps({
  items:     { type: Array,  default: () => [] },
  emptyText: { type: String, default: '' },
  layout:    { type: String, default: 'list' }   // list | matrix（matrix = 固定三列）
});
// 每张卡的描述展开态（默认收起，只显示一行截断）
const opened = reactive({});
function toggle(i) { opened[i] = !opened[i]; }
// 收起时只显示前 60 字
function clip(s) {
  const str = String(s || '');
  return str.length > 60 ? str.slice(0, 60) + '…' : str;
}

/**
 * relLabel —— 关系显示标签。
 * 优先级（用户要求"用自然语言描述，不要 DIRECTED"）：
 *   1) relKeywords 数组首段
 *   2) relDesc 截短
 *   3) rel 兜底
 */
function relLabel(r) {
  if (!r) return '';
  if (r.relKeywords) {
    const k = String(r.relKeywords).split(/[,，;；]/).map(s => s.trim()).filter(Boolean);
    if (k.length) return k[0];
  }
  if (r.relDesc) {
    const d = String(r.relDesc).trim();
    if (d.length && d.length <= 16) return d;
    if (d.length) return d.substring(0, 14) + '…';
  }
  return r.rel || r.relation || '相关';
}
function hasExtra(r) {
  if (!r) return false;
  if (r.relDesc && String(r.relDesc).trim().length > 16) return true;
  return false;
}
function extraText(r) {
  return r && r.relDesc ? String(r.relDesc) : '';
}
</script>

<style scoped>
/* ============ list 模式（详情页默认）：一行一条 ============ */
.rg-list { display: flex; flex-direction: column; gap: 8px; }
.rg-item {
  background: #f8fafc; border-radius: 8px; border: 1px solid #eef2f7;
  padding: 10px 14px; font-size: 14px;
}
.rg-head {
  display: grid;
  grid-template-columns: minmax(120px, 1fr) minmax(80px, 0.8fr) minmax(120px, 1fr);
  gap: 10px; align-items: center;
}
.rg-src { color: #1d4ed8; font-weight: 700; word-break: break-all; }
.rg-rel {
  font-size: 13px; color: #b45309; background: #fef3c7; padding: 4px 12px;
  border-radius: 999px; font-weight: 700; text-align: center; justify-self: center;
}
.rg-tgt { color: #15803d; font-weight: 700; word-break: break-all; }
.rg-extra {
  font-size: 12px; color: #6b7280; line-height: 1.6; padding-top: 4px;
  border-top: 1px dashed #e5e7eb;
}
.rg-more { color: #1f6feb; font-weight: 700; margin-left: 6px; white-space: nowrap; }
.rg-item { cursor: pointer; transition: box-shadow .15s; }
.rg-item:hover { box-shadow: 0 4px 10px rgba(31,45,61,.08); }
.empty-mini { padding: 24px 0; color: #94a3b8; text-align: center; font-size: 14px; }

/* ============ matrix 模式：固定三列紧凑卡片（用户要求"关系也是三列"） ============ */
.rg-list.matrix {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
  align-items: start;
}
.rg-list.matrix .rg-item { padding: 10px 12px; }
.rg-list.matrix .rg-head {
  grid-template-columns: 1fr auto 1fr;
  gap: 6px;
}
.rg-list.matrix .rg-rel { font-size: 12px; padding: 2px 8px; }
.rg-list.matrix .rg-src, .rg-list.matrix .rg-tgt { font-size: 13px; }
/* 窄屏响应式：两列 / 一列 */
@media (max-width: 1100px) { .rg-list.matrix { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 720px)  { .rg-list.matrix { grid-template-columns: 1fr; } }
</style>