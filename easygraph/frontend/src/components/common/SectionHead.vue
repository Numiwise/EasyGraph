<!--
  SectionHead.vue —— 通用"可点击折叠分区头"
  ------------------------------------------------------------
  业务用途：
    GraphView 和 QueryView 在描述/属性/邻居等分区都用同一套结构：
      <div class="section-head" @click="...">
        <span class="sh-title">{标题}</span>
        <span class="sh-tog">收起 ▲ / 展开 ▼</span>
      </div>
    抽成组件后，父组件只需：<SectionHead title="描述" :open="x" @toggle="x = !x" />

  Props：
    - title  : string  —— 标题文本
    - open   : boolean —— 是否展开
    - toggle : string  —— 自定义切换文本，默认自动 '收起 ▲' / '展开 ▼'

  Emits：
    - toggle —— 用户点击头部时触发，父组件同步 open 状态

  行业实践：
    - Element Plus 的 el-collapse 要嵌套 el-collapse-item + v-model 数组，
      与本项目"独立 boolean 状态"的形态不匹配（多 el-collapse 互不影响）。
    - 抽出小组件后样式保持原样（不破坏视觉）。
  ============================================================ -->
<template>
  <div class="section-head" @click="emit('toggle')">
    <span class="sh-title">{{ title }}</span>
    <span class="sh-tog">{{ toggle || (open ? '收起 ▲' : '展开 ▼') }}</span>
  </div>
</template>

<script setup>
// ============================================================
// Props / Emits
// ============================================================
// 使用 defineProps 声明组件接收的 props，Vue 3 <script setup> 的推荐写法
defineProps({
  // 标题文本（必填），父组件必须传入
  title:  { type: String,  required: true },
  // 是否展开，默认为 true 表示默认展开状态
  open:   { type: Boolean, default: true },
  // 自定义切换文本（可选）。给则优先用；不传则按 open 自动切换。
  toggle: { type: String,  default: '' }
});
// 声明组件可以触发的事件，父组件通过 @toggle 监听
// emit('toggle') 通知父组件切换展开/收起状态
const emit = defineEmits(['toggle']);
</script>

<style scoped>
/* 引用 main.css 里的 .section-head / .sh-title / .sh-tog 设计风格：
   圆角浅蓝卡片 + 加粗标题 + 右侧小标签式切换指示。
   这里保留一套等价的 scoped 样式（不依赖外部样式，组件独立可用）。 */
.section-head {
  display: flex; /* 使用 flex 布局让标题和切换文本左右分布 */
  align-items: center; /* 垂直居中对齐 */
  justify-content: space-between; /* 两端对齐，标题在左，切换文本在右 */
  gap: 8px; /* 标题和切换文本之间留 8px 间距 */
  padding: 6px 10px; /* 内边距保持紧凑 */
  border-radius: 6px; /* 圆角设计 */
  background: var(--primary-soft); /* 使用 CSS 变量定义的浅蓝色背景 */
  border: 1px solid var(--border); /* 边框颜色由 CSS 变量控制 */
  cursor: pointer; /* 鼠标悬停时显示手型光标，提示可点击 */
  user-select: none; /* 禁止用户选中文本，提升点击体验 */
  margin-bottom: 6px; /* 与下方内容留 6px 间距 */
  transition: background 0.15s; /* 背景色过渡动画，时长 0.15s */
}
.section-head:hover {
  /* hover 时背景色变为渐变蓝，增强交互反馈 */
  background: linear-gradient(95deg, #d3e4ff, #c2d6fb);
}
.sh-title {
  font-size: 12.5px; /* 标题字号 */
  font-weight: 700; /* 加粗显示 */
  color: var(--primary-strong); /* 标题颜色使用 CSS 变量定义的主色 */
  letter-spacing: 0.5px; /* 字间距略微增加，提升可读性 */
}
.sh-tog {
  font-size: 11px; /* 切换文本字号比标题小 */
  color: var(--text-2); /* 使用次要文本颜色 */
  font-weight: 500; /* 中等字重 */
}
</style>
