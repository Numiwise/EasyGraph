<!--
  ============================================================================
  InsightListView.vue —— 矩阵 + 分页 共享列表容器（EasyGraph）
  ============================================================================
  业务用途：
    文档详情页 + 主题洞察页的「实体/关系/块」三页签布局同款
    （用户要求"这两个页很多内容雷同，抽取共性共享"）。

    本组件对 EntityList / RelationGrid / ChunkList 的 matrix 模式做统一包装：
      - 默认每页 9 条（matrix 三列 × 三行；用户最新要求 "三行九格"）
      - 每页大小按 3 的倍数：3 / 6 / 9 / 12 / 15 / 18（用户最新要求"每页多少个应该是3的倍数，上限18"）
      - 顶部工具栏：共 N 条 + 展开/收起 按钮（用户最新要求"上方只需要放共多少条 + 展开按钮"）
      - 底部分页条：共 N 条 + X/Y + 跳页 input + 每页大小下拉 + 首末页 + 上下页
        （参照 DocView 文档管理页风格，集中放底部更清晰）
      - 事件 itemClick：把列表内部点击冒泡给父组件（DocDetailView 点块卡片弹块详情）

  用法：
    <InsightListView :items="data.entities" :list-comp="EntityList" layout="matrix" empty-text="没有实体" />
  ============================================================================
-->
<template>
  <!--
    容器：垂直布局 = 顶部工具条 + 列表主体 + 底部分页条
    用户最新要求"上方只需要放共多少条 + 展开按钮，跳页和每页多少行放到下方"
  -->
  <div class="ilv-wrap" @click="$emit('itemClick', $event)">
    <!--
      顶部工具条（极简）：
        - 左：共 N 条
        - 展开/收起按钮（用户最新要求"上方还需要展开按钮，让所有当前页块都展开"）
    -->
    <div v-if="total > 0" class="ilv-toolbar-top">
      <span class="ilv-info">共 <b>{{ total }}</b> 条</span>
      <span class="ilv-spacer"></span>
      <!--
        展开/收起切换：当前页所有块都展开
        - collapsed=true：当前页所有块收起（仅显示前 4 行预览 + "展开 ▾" 按钮）
        - collapsed=false：当前页所有块展开全文（行高自适应）
        用户最新要求"上方展开按钮应该讲当前页块都展开"
      -->
      <button class="ilv-toggle" :class="{ expanded: !collapsed }"
              :title="collapsed ? '展开（当前页所有块都展开全文）' : '收起（当前页所有块恢复收起）'"
              @click.stop="toggleCollapse">
        <span class="ilv-toggle-icon">{{ collapsed ? '全部展开 ▾' : '全部收起 ▴' }}</span>
      </button>
    </div>

    <!--
      列表主体：动态组件渲染（外部传入 ListComp 组件引用）
      collapsed 状态作为 prop 传到子组件 → 子组件内全部卡片同步展开/收起
    -->
    <component
      :is="listComp"
      :class="['ilv-list', { 'ilv-collapsed': collapsed }]"
      :items="pagedItems"
      :layout="layout"
      :empty-text="emptyText"
      :force-expand="!collapsed" />

    <!--
      底部分页条（参照 DocView 文档管理页的风格，集中放底部）：
        - 共 N 条
        - 跳到第 N 页 input + X/Y
        - 每页大小下拉（用户最新要求"3 的倍数，最大 18，最小 3"）
        - 首页 / 上一页 / 下一页 / 末页
    -->
    <div v-if="total > 0" class="ilv-pagination">
      <span class="ilv-info">共 <b>{{ total }}</b> 条</span>
      <el-button size="small" :disabled="page <= 1" @click="goFirst">« 首页</el-button>
      <el-button size="small" :disabled="page <= 1" @click="prev">‹ 上一页</el-button>
      <span class="ilv-cur">{{ page }} / {{ totalPages }}</span>
      <el-button size="small" :disabled="page >= totalPages" @click="next">下一页 ›</el-button>
      <el-button size="small" :disabled="page >= totalPages" @click="goLast">末页 »</el-button>
      <span class="ilv-spacer"></span>
      <!-- 跳到第 ___ 页 input（参照 DocView 文档管理页同款） -->
      <span class="ilv-jump">跳到第</span>
      <el-input-number v-model="page" :min="1" :max="totalPages" size="small"
                       style="width: 90px" @change="goPage(page)" />
      <span class="ilv-jump">页</span>
      <!-- 每页大小下拉（用户最新要求"3 的倍数，最小 3 最大 18"） -->
      <span class="ilv-jump">每页</span>
      <el-select v-model="pageSize" size="small" style="width: 110px" @change="page = 1">
        <el-option v-for="n in [3, 6, 9, 12, 15, 18]" :key="n" :value="n" :label="n + ' 条'" />
      </el-select>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * Props
 *   items —— 全部数据数组（外部传入，本组件做切片分页）
 *   listComp —— 列表子组件（EntityList / RelationGrid / ChunkList）
 *   layout —— 列表子组件的 layout prop（默认 'matrix'）
 *   emptyText —— 列表子组件的 empty-text prop
 *   defaultPageSize —— 默认每页条数（用户要求 "9 条 = 三行九格"，默认 9）
 * ============================================================ */
import { ref, computed, watch } from 'vue';

// 事件透传：让父组件能捕获列表内部点击事件（DocDetailView 点块卡片弹块详情）
const emit = defineEmits(['itemClick']);

const props = defineProps({
  items:      { type: Array,  default: () => [] },
  listComp:   { type: [Object, Function], required: true },
  layout:     { type: String, default: 'matrix' },
  emptyText:  { type: String, default: '' },
  // 用户最新要求："都设置为 10 行默认"→"三行九格" → 默认 9（matrix 三列 × 三行）
  defaultPageSize: { type: Number, default: 9 }
});

/* ============================================================
 * 响应式状态
 * ============================================================ */
// 当前页码
const page = ref(1);
// 每页条数：默认 9（matrix 3 列 × 3 行），可由外部 defaultPageSize 覆盖
const pageSize = ref(props.defaultPageSize);
// 折叠状态：true = 当前页所有卡片压缩（默认），false = 当前页所有卡片展开
//   用户最新要求："上方展开按钮应该讲当前页块都展开" → 顶部按钮控制所有当前页块的展开
const collapsed = ref(true);

/* ============================================================
 * 计算属性
 * ============================================================ */
// 总条数
const total = computed(() => (props.items || []).length);
// 总页数（最少 1 页）
const totalPages = computed(() => Math.max(1, Math.ceil(total.value / pageSize.value)));
// 当前页要显示的切片
const pagedItems = computed(() => {
  const list = props.items || [];
  const start = (page.value - 1) * pageSize.value;
  return list.slice(start, start + pageSize.value);
});

/* ============================================================
 * 动作：分页按钮
 * ============================================================ */
function goFirst() { page.value = 1; }
function prev()    { if (page.value > 1) page.value--; }
function next()    { if (page.value < totalPages.value) page.value++; }
function goLast()  { page.value = totalPages.value; }

/*
 * goPage(n) —— 跳到第 N 页（参照 DocView 文档管理页同款）
 *   - n 在合法范围内才跳转（1 ≤ n ≤ totalPages）
 *   - el-input-number 的 @change 会传 n 进来；非法值（n=undefined 等）会被忽略
 */
function goPage(n) {
  if (!n || n < 1 || n > totalPages.value) return;
  page.value = n;
}

/*
 * toggleCollapse —— 顶部"全部展开 / 全部收起"按钮
 *   - 用户最新要求"上方展开按钮应该讲当前页块都展开"
 *   - 切 collapsed 状态，collapsed 作为 force-expand prop 传给子组件
 *   - 子组件（如 ChunkList）根据 force-expand 批量同步所有卡片展开
 */
function toggleCollapse() {
  collapsed.value = !collapsed.value;
}

// 监听数据总量变化时回到第 1 页（避免停留在空页）
watch(total, (n) => {
  if (page.value > Math.max(1, Math.ceil(n / pageSize.value))) {
    page.value = 1;
  }
});
</script>

<style scoped>
/* ===== 容器 ===== */
.ilv-wrap {
  display: flex; flex-direction: column; gap: 10px;
}

/* ===== 顶部工具条（极简：仅 共 N 条 + 全部展开/收起 按钮） ===== */
.ilv-toolbar-top {
  display: flex; align-items: center; gap: 10px;
  padding: 8px 14px;
  background: rgba(255, 255, 255, .82);
  border: 1px solid #c5d4e8;
  border-radius: 10px;
  backdrop-filter: blur(4px);
}
.ilv-info { font-size: 13px; color: #475569; }
.ilv-info b { color: #1f6feb; font-size: 14px; font-weight: 800; margin: 0 2px; }

/* 全部展开 / 收起按钮（用户最新要求"上方展开按钮应该讲当前页块都展开"）
   默认收起态（蓝色）→ 点击变展开态（绿色） */
.ilv-toggle {
  display: inline-flex; align-items: center; gap: 4px;
  padding: 5px 14px;
  font-size: 13px; font-weight: 700;
  border: 1px solid #c5d4e8;
  border-radius: 999px;
  background: #f1f5f9;
  color: #1f6feb;
  cursor: pointer;
  transition: background .15s, border-color .15s, color .15s;
}
.ilv-toggle:hover {
  background: #e0e7ff;
  border-color: #6366f1;
}
.ilv-toggle.expanded {
  background: #dcfce7;
  border-color: #16a34a;
  color: #15803d;
}
.ilv-toggle-icon {
  font-size: 12px;
  line-height: 1;
}

.ilv-spacer { flex: 1; }
.ilv-jump { color: #64748b; font-size: 12px; }

/* ===== 底部分页条（参照 DocView 文档管理页风格） ===== */
.ilv-pagination {
  display: flex; align-items: center; gap: 8px;
  padding: 10px 16px; margin-top: 4px;
  font-size: 13px; color: #475569;
  background: rgba(255,255,255,.82); border: 1px solid #c5d4e8; border-radius: 10px;
  backdrop-filter: blur(4px);
  flex-wrap: wrap;
}
.ilv-cur { font-weight: 700; color: #0f1a2a; min-width: 40px; text-align: center; }

/* ============ 列表本身的折叠样式 ============
   用户最新要求"块卡片可以高度缩小到一半，反正用户靠滚轴去浏览"
   ilv-collapsed=true：默认状态，子组件内每张卡自己控制展开/收起
     （每张卡自带展开按钮，用户可以单独控制一张卡）
   ilv-collapsed=false：顶部按钮触发了"全部展开"，forceExpand=true
     子组件强制全部展开（行高自适应）
================================================= */
</style>