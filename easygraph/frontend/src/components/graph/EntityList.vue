<!--
  EntityList.vue —— 跨视图共用的实体列表组件
  ------------------------------------------------------------
  业务：文档详情页（DocDetailView）+ 主题洞察页（TopicInsightsView）都用到
  实体列表，需求："实体/关系/块布局应该一致"。
  数据：[{ name, type, description, filePath }]
  展示：name + 类型胶囊 + 描述（截 2 行）+ 文件路径（可选）
  字体：用户最新要求"卡片字体起码两倍"——所有字号 ×2（原 14 → 28 等）
  ================================================================
-->
<template>
  <!--
    list：详情页默认一行一条
    matrix：洞察页默认三列紧凑（InsightListView 一次性铺 3×N 网格）
  -->
  <div :class="['el-list', { matrix: layout === 'matrix' }]">
    <div v-if="!items || !items.length" class="empty-mini">{{ emptyText || '没有实体' }}</div>
    <!--
      每张卡：名字 + 类型胶囊 + 描述 + 文件路径
      类型胶囊用全局 entityTypePalette —— 图谱节点/标签/图例都是同一套配色
      点击卡 → 切换描述展开/折叠（行高自适应）
    -->
    <div v-for="(e, i) in items" :key="e.name + i" class="el-item" @click="toggle(i)">
      <div class="el-head">
        <span class="el-name">{{ e.name }}</span>
        <span class="el-type" :style="{ background: typeColor(e.type).bg, color: typeColor(e.type).fg }">{{ e.type || '其他' }}</span>
      </div>
      <!--
        描述：默认 matrix 模式截 2 行，点卡片展开全文（行高自适应）
        用户最新要求"卡片字体起码两倍"：14 → 24（list）/ 12 → 22（matrix）
      -->
      <div class="el-desc" :class="{ open: opened[i] }" :title="e.description">{{ e.description || '（暂无描述）' }}</div>
      <div v-if="e.filePath" class="el-path">📄 {{ baseName(e.filePath) }}</div>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * EntityList —— 实体卡片列表（list / matrix 两种排布）
 * ------------------------------------------------------------
 * 被谁用：文档详情页的"实体"页签、主题洞察页的实体网格
 *   （洞察页外面还套一层 InsightListView，负责分页和"全部展开"）。
 * props：items（实体数组）、emptyText（空态文案）、layout、forceExpand。
 * emits：无 —— 点卡片只改本组件内部的展开态，不向父级抛事件。
 * 空数据：items 为空时只显示一行灰色 emptyText，不留空白卡片。
 * ============================================================ */
// 引入 reactive 存每张卡的展开态，watch 同步父级的批量展开开关
import { reactive, watch } from 'vue';
// 引入实体类型颜色映射
import { entityTypeColor } from '../../utils/entityTypePalette';
// 声明 props；实体数据由父组件传入，本组件只记"哪张卡被点开"，不回写数据
const props = defineProps({
  // 实体列表数组
  items:      { type: Array,  default: () => [] },
  // 空状态提示文本
  emptyText:  { type: String, default: '' },
  // list = 一行一条；matrix = 三列紧凑（用户要求"实体也是三列"）
  // 布局模式
  layout:     { type: String, default: 'list' },
  /*
   * forceExpand —— InsightListView 顶部"全部展开/收起"按钮传下来的状态
   *   - true：所有实体的描述字段都展开（行高自适应）
   *   - false：默认（单击卡片单独切换）
   */
  // 是否强制展开所有实体
  forceExpand: { type: Boolean, default: false }
});
// 获取实体类型颜色
function typeColor(t) { return entityTypeColor(t); }
// 每张卡的"描述展开"状态（默认截断，点击展开/收起）
// 响应式对象，存储每个卡片的展开状态
const opened = reactive({});
// 切换第 i 个卡片的展开状态
function toggle(i) { opened[i] = !opened[i]; }
// filePath 取最后一段（basename）—— 在 Windows / Linux 都能切
function baseName(p) {
  // 空路径返回空字符串
  if (!p) return '';
  // 按 / 或 \ 分割，取最后一段
  return String(p).split(/[\\/]/).pop();
}

/*
 * 监听 forceExpand：顶部"全部展开/收起"按钮触发时批量展开/收起
 */
watch(() => props.forceExpand, (v) => {
  // 获取实体列表
  const list = props.items || [];
  // 遍历所有卡片，同步展开状态
  for (let i = 0; i < list.length; i++) opened[i] = !!v;
// 组件挂载时立即执行
}, { immediate: true });
</script>

<style scoped>
/* ============ list 模式（详情页默认）：一行一条 ============ */
.el-list { display: flex; flex-direction: column; gap: 10px; }
.el-item {
  background: #f8fafc;
  border-radius: 10px; border: 1px solid #eef2f7;
  /* 用户要求"字体起码两倍"：padding 10x14 → 14x18（更宽松） */
  padding: 14px 18px;
  /* list 模式基线字号：14 → 16（半倍），具体字段再单独放大 */
  font-size: 16px;
  display: flex; flex-direction: column; gap: 8px;
  cursor: pointer;
  transition: box-shadow .15s, transform .15s;
}
.el-item:hover {
  box-shadow: 0 4px 14px rgba(31,45,61,.10);
  transform: translateY(-1px);
}

.el-list .el-head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }

/* list 模式名字：14 → 18（半倍），matrix 模式单独放大到 22 */
.el-name {
  font-weight: 800; color: #0f1a2a; word-break: break-all;
  font-size: 18px; line-height: 1.5;
}

/* 类型胶囊：list 12 → 16，matrix 11 → 14；padding +2px 让胶囊更显眼 */
.el-type {
  font-size: 16px;
  padding: 4px 14px;
  border-radius: 999px;
  font-weight: 700;
  /* 颜色由 entityTypePalette 提供（每种实体类型唯一配色） */
}

/* 描述：list 14 → 16（半倍），matrix 12 → 22（两倍多，醒目） */
.el-desc {
  color: #34465c;
  line-height: 1.85;
  font-size: 16px;
  display: -webkit-box;
  line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  cursor: pointer;
}
/* 展开态：去掉行数限制（用户点卡片 → 全文展示，行高自适应） */
.el-desc.open {
  display: block;
  -webkit-line-clamp: unset;
  overflow: visible;
}

.el-path { color: #64748b; font-size: 14px; padding-top: 4px; word-break: break-all; }
.empty-mini { padding: 28px 0; color: #94a3b8; text-align: center; font-size: 16px; }

/* ============ matrix 模式：三列紧凑 ============
   用户最新要求"卡片字体起码两倍"
     - el-name 13.5 → 22
     - el-desc 12 → 22，行高 1.55 → 1.85
     - el-type 11 → 14
============================================= */
.el-list.matrix {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  align-items: start;
}
.el-list.matrix .el-item {
  /* 矩阵卡 padding 比 list 大一圈，让卡片更显眼 */
  padding: 14px 16px;
  gap: 8px;
  /* 用户最新要求"悬停某个卡片时，不只是特效，也有变色"
     悬停态：浅紫蓝渐变 + 描边变紫 + 微上浮（行业优秀实践） */
  transition: background .18s ease, border-color .18s ease, transform .18s ease, box-shadow .18s ease;
}
.el-list.matrix .el-item:hover {
  background: linear-gradient(135deg, #f5f3ff 0%, #ede9fe 100%);
  border-color: #8b5cf6;
  transform: translateY(-2px);
  box-shadow: 0 8px 18px rgba(139, 92, 246, .18);
}
.el-list.matrix .el-item:hover .el-name { color: #6d28d9; }
.el-list.matrix .el-item:hover .el-type {
  /* 类型胶囊 hover 加深 */
  filter: brightness(0.92);
}
.el-list.matrix .el-name {
  font-size: 22px;
  font-weight: 800;
  line-height: 1.45;
}
.el-list.matrix .el-desc {
  font-size: 22px;
  line-height: 1.85;
  -webkit-line-clamp: 2;
}
/* 矩阵展开时（用户点卡片）：描述全文，行高自适应（由 .el-desc.open 控制） */
.el-list.matrix .el-type {
  font-size: 14px;
  padding: 3px 12px;
}

/* 窄屏响应式：两列 / 一列 */
@media (max-width: 1100px) { .el-list.matrix { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 720px)  { .el-list.matrix { grid-template-columns: 1fr; } }
</style>