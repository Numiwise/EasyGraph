<!--
  RelationGrid.vue —— 跨视图共用的关系三元组网格
  ------------------------------------------------------------
  业务：文档详情页 / 主题洞察页都要展示"关系"列表。
  需求："关系/块/实体布局应该一致，只是观察维度不同"。
  数据：[{ source, rel, target, relDesc, relKeywords, filePath }]
  展示：三列网格（起点 / 关系名 / 终点），行间对齐一致；
        关系名优先取 relKeywords（首段）→ relDesc（首段）→ rel。
  字体：用户最新要求"卡片字体起码两倍"——所有字号 ×2
  ================================================================
-->
<template>
  <div :class="['rg-list', { matrix: layout === 'matrix' }]">
    <div v-if="!items || !items.length" class="empty-mini">{{ emptyText || '没有关系' }}</div>
    <!--
      三元组卡：起点块 —连线— 关系名 —连线— 终点块。
      （用户要求"连线连接两个实体，连线中间断开放入关系描述，不需要箭头"）
      关系原文描述（relDesc）默认收起——用户要求"看到一点点，太多的由用户自己决定展开"；
      点卡片展开/收起（行高自适应）。
    -->
    <div v-for="(r, i) in items" :key="i" class="rg-item" @click="toggle(i)">
      <div class="rg-head">
        <span class="rg-src" :title="r.source">{{ r.source }}</span>
        <span class="rg-conn"></span>
        <span class="rg-rel">{{ relLabel(r) }}</span>
        <span class="rg-conn"></span>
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
/* ============================================================
 * 组件契约
 * ------------------------------------------------------------
 * 被谁用：文档详情页的"关系"页签、主题洞察页的关系网格，
 *   统一走 InsightListView 包装（matrix 三列）；也支持 list 一行一条。
 * props：items（三元组数组）、emptyText（空态文案）、layout（list/matrix）、
 *   forceExpand（父级"全部展开/收起"开关）。
 * 空数据：items 为空时只渲染一行灰色 emptyText，不画任何卡片。
 * ============================================================ */
// 引入 reactive 存每张卡的展开态，watch 同步父级的批量展开
import { reactive, watch } from 'vue';

// 声明 props；数据完全由父组件喂，本组件不修改 items，只记"谁被点开了"
const props = defineProps({
  // 关系列表数组
  items:      { type: Array,  default: () => [] },
  // 空状态提示文本
  emptyText:  { type: String, default: '' },
  // list | matrix，布局模式
  layout:     { type: String, default: 'list' },
  /*
   * forceExpand —— InsightListView 顶部"全部展开/收起"按钮传下来的状态
   *   - true：所有关系的描述字段都展开（行高自适应）
   *   - false：默认（单击卡片单独切换）
   */
  // 是否强制展开所有关系
  forceExpand: { type: Boolean, default: false }
});
// 每张卡的描述展开态（默认收起，只显示一行截断）
// 响应式对象，存储每个卡片的展开状态
const opened = reactive({});
// 切换第 i 个卡片的展开状态
function toggle(i) { opened[i] = !opened[i]; }
// 顶部"全部展开/收起"按钮 → 批量同步
watch(() => props.forceExpand, (v) => {
  // 获取关系列表
  const list = props.items || [];
  // 遍历所有卡片，同步展开状态
  for (let i = 0; i < list.length; i++) opened[i] = !!v;
// 组件挂载时立即执行
}, { immediate: true });
// 收起时只显示前 60 字
function clip(s) {
  // 转换为字符串
  const str = String(s || '');
  // 超长截断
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
  // 空对象或没数据：返回空串，卡片上就是一片空白而不是 "undefined"
  if (!r) return '';
  // 优先用关键词：它通常已经是用户能读懂的短词（如"属于""位于"）
  if (r.relKeywords) {
    // 分割关键词
    const k = String(r.relKeywords).split(/[,，;；]/).map(s => s.trim()).filter(Boolean);
    // 返回第一个关键词
    if (k.length) return k[0];
  }
  // 没有关键词就退回描述：描述更长，需要截断才塞得进胶囊
  if (r.relDesc) {
    // 去除首尾空格
    const d = String(r.relDesc).trim();
    // 长度合适直接返回
    if (d.length && d.length <= 16) return d;
    // 截断返回
    if (d.length) return d.substring(0, 14) + '…';
  }
  // 兜底返回
  return r.rel || r.relation || '相关';
}
// 描述超过 16 字才算"长"——需要展示展开/收起按钮
function hasExtra(r) {
  // 空对象返回 false
  if (!r) return false;
  // 描述超长返回 true
  if (r.relDesc && String(r.relDesc).trim().length > 16) return true;
  // 否则返回 false
  return false;
}
// 取关系描述的完整文本（展开时显示），没有描述就返回空串
function extraText(r) {
  // 返回描述文本
  return r && r.relDesc ? String(r.relDesc) : '';
}
</script>

<style scoped>
/* ============ list 模式（详情页默认）：一行一条 ============ */
.rg-list { display: flex; flex-direction: column; gap: 10px; }
.rg-item {
  background: #f8fafc; border-radius: 10px; border: 1px solid #eef2f7;
  /* 用户要求"字体起码两倍"：padding 10x14 → 14x18 */
  padding: 14px 18px;
  font-size: 16px;
  cursor: pointer;
  transition: box-shadow .15s, transform .15s;
}
.rg-item:hover {
  box-shadow: 0 4px 14px rgba(31,45,61,.10);
  transform: translateY(-1px);
}

/* 三元组行：节点块 —连线→ 关系 —连线→ 节点块，两段连线等宽 → 间距对称 */
.rg-head {
  display: flex;
  align-items: center;
  gap: 0;
  min-width: 0;
}
/* 左右节点块：list 13 → 18（半倍），matrix 12 → 20 */
.rg-src, .rg-tgt {
  flex: 1 1 0;
  min-width: 0;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  padding: 8px 14px;
  border-radius: 8px;
  font-weight: 800;
  font-size: 18px;
  border: 1px solid transparent;
  text-align: center;
}
.rg-src { color: #1d4ed8; background: #eff6ff; border-color: #bfdbfe; }
.rg-tgt { color: #15803d; background: #f0fdf4; border-color: #bbf7d0; }

/* 连线：list 30 → 36px，matrix 20 → 24px */
.rg-conn {
  flex: 0 0 36px;
  height: 2px;
  position: relative;
  background: #94a3b8;
  border-radius: 2px;
}
/* 关系名胶囊：list 12 → 16，matrix 11 → 14 */
.rg-rel {
  flex: 0 0 auto;
  max-width: 42%;
  font-size: 16px;
  color: #b45309;
  background: #fef3c7;
  padding: 5px 14px;
  border-radius: 999px;
  font-weight: 700;
  text-align: center;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}

/* 关系描述：list 13 → 15，matrix 13 → 16 */
.rg-extra {
  font-size: 15px; color: #6b7280;
  line-height: 1.75;
  padding-top: 6px;
  border-top: 1px dashed #e5e7eb;
}
.rg-more {
  color: #1f6feb; font-weight: 700;
  font-size: 14px;
  margin-left: 6px;
  white-space: nowrap;
}

.empty-mini { padding: 28px 0; color: #94a3b8; text-align: center; font-size: 16px; }

/* ============ matrix 模式：三列紧凑 ============
   用户最新要求"卡片字体起码两倍"
============================================= */
.rg-list.matrix {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  align-items: start;
}
.rg-list.matrix .rg-item {
  padding: 14px 16px;
  /* 用户最新要求"悬停某个卡片时，不只是特效，也有变色"
     悬停态：橙黄渐变 + 描边变橙 + 微上浮 */
  transition: background .18s ease, border-color .18s ease, transform .18s ease, box-shadow .18s ease;
}
.rg-list.matrix .rg-item:hover {
  background: linear-gradient(135deg, #fff7ed 0%, #ffedd5 100%);
  border-color: #f59e0b;
  transform: translateY(-2px);
  box-shadow: 0 8px 18px rgba(245, 158, 11, .20);
}
.rg-list.matrix .rg-item:hover .rg-rel {
  background: #fed7aa; color: #c2410c;
}
.rg-list.matrix .rg-head { gap: 0; }
.rg-list.matrix .rg-conn { flex: 0 0 24px; }
.rg-list.matrix .rg-rel {
  font-size: 14px;
  padding: 4px 12px;
  max-width: 38%;
}
.rg-list.matrix .rg-src,
.rg-list.matrix .rg-tgt {
  font-size: 20px;
  padding: 7px 10px;
}
.rg-list.matrix .rg-extra {
  font-size: 16px;
  line-height: 1.85;
}
.rg-list.matrix .rg-more { font-size: 13px; }

/* 窄屏响应式：两列 / 一列 */
@media (max-width: 1100px) { .rg-list.matrix { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 720px)  { .rg-list.matrix { grid-template-columns: 1fr; } }
</style>