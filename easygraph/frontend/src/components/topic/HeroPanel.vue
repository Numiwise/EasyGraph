<!--
  ============================================================================
  HeroPanel.vue —— 通用"顶部 Hero"面板（首页 / 主题详情页共用）
  ============================================================================
  业务用途（用户要求："首页、主题页整体布局设计风格统一，以 topic 页 的美术为准"）：
    两个页面顶部都是"左：大标题 + 副标题 + CTA + 数字块；右：快速开始 1/2/3 步"。
    抽成组件后两处共用同一份结构与样式。

  用法：
    <HeroPanel
      title="知识图谱问答"
      subtitle="..."
      hint="选主题 → 看图谱 → 问 AI"
      :stats="[{value: 1, label: '主题'}, ...]"
      :steps="[{text: '创建主题', note: '描述方向'}, ...]">
      <template #actions>
        <el-button ...>创建新主题</el-button>
      </template>
    </HeroPanel>

  Props：
    title     —— 大标题（渐变文字）
    subtitle  —— 副标题一行
    hint      —— CTA 下方的小提示（可选）
    stats     —— 数字块数组 [{value, label}]
    steps     —— 快速开始步骤 [{text, note}]；空数组则整块不渲染
    stepsTitle—— 快速开始标题（默认"快速开始"）

  Slots：
    actions —— CTA 按钮区（放在副标题下方）

  Emits：
    statClick —— 点了某个数字块（参数 = 该 stat 对象）；父组件可跳详情页
  ============================================================================
-->
<template>
  <!-- 两列网格：左 1.2fr 大内容 / 右 1fr 快速开始面板 -->
  <div class="hero">
    <!-- 左侧：标题 + 副标题 + CTA + 数字块 -->
    <div class="hero-l">
      <!-- 大标题：渐变文字（橙 → 紫红 → 紫） -->
      <h1>{{ title }}</h1>
      <!-- 副标题 -->
      <p class="subtitle">{{ subtitle }}</p>
      <!-- CTA 按钮区（具名插槽，父组件塞按钮） -->
      <div class="cta-row" v-if="$slots.actions">
        <slot name="actions"></slot>
      </div>
      <!-- 小提示 -->
      <div class="ctahint" v-if="hint">{{ hint }}</div>
      <!-- 数字块：可点（emit statClick），hover 时上浮 -->
      <div class="stats" v-if="stats && stats.length">
        <div
          v-for="(s, i) in stats" :key="i"
          class="stat" :class="{ clickable: s.clickable !== false }"
          @click="$emit('statClick', s)">
          <div class="num">{{ s.value }}</div>
          <div class="lbl">{{ s.label }}</div>
        </div>
      </div>
    </div>

    <!-- 右侧：快速开始 1/2/3 步（steps 为空则整块隐藏） -->
    <div class="hero-r" v-if="steps && steps.length">
      <div class="hero-r-title">{{ stepsTitle }}</div>
      <div class="step-list">
        <div v-for="(s, i) in steps" :key="i" class="step">
          <!-- 圆形序号（渐变底白字） -->
          <div class="n">{{ i + 1 }}</div>
          <!-- 步骤文字：text 加粗，note 普通跟在后面 -->
          <div class="t"><b>{{ s.text }}</b><span v-if="s.note">，{{ s.note }}</span></div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * Props（见文件头注释）
 * ============================================================ */
defineProps({
  // 标题文本
  title:      { type: String,  default: '' },
  // 副标题文本
  subtitle:   { type: String,  default: '' },
  // 提示文本
  hint:       { type: String,  default: '' },
  // 统计数据数组
  stats:      { type: Array,   default: () => [] },
  // 步骤数组
  steps:      { type: Array,   default: () => [] },
  // 步骤标题
  stepsTitle: { type: String,  default: '快速开始' }
});

/* 数字块点击事件（父组件决定跳哪） */
// 声明 statClick 事件
defineEmits(['statClick']);
</script>

<style scoped>
/* ============================================================
 * 两列网格布局（主题页同款）
 * 用户最新要求"让快速开始卡片与左侧内容高度差不多"
 *   之前 align-items: center 让两列错位（左侧内容 + 右侧卡片高度差大）
 *   现在 align-items: stretch 让两列高度一致，再用 hero-l 自带 flex 自适应
 * ============================================================ */
.hero {
  display: grid;
  grid-template-columns: 1.2fr 1fr;
  gap: 24px;
  /* 用户要求"快速开始卡片高度与左侧内容差不多"：
     stretch 让右列拉到与左列同高，hero-r 内 padding 决定视觉高度 */
  align-items: stretch;
  max-width: 1280px;
  margin: 0 auto;
  padding: 28px 28px 18px;
}

/* ============ 左侧 ============ */
.hero-l { display: flex; flex-direction: column; gap: 10px; }
/* 大标题：渐变文字 + 轻投影（同款美术） */
.hero-l h1 {
  /* 用户要求字体调大：34 → 36（不影响布局，只微调） */
  font-size: 36px;
  font-weight: 900;
  letter-spacing: 2px;
  line-height: 1.15;
  margin: 0;
  background: linear-gradient(92deg, #b45309, #e67e22 40%, #db2777 80%, #6d28d9);
  -webkit-background-clip: text;
  background-clip: text;
  -webkit-text-fill-color: transparent;
  filter: drop-shadow(0 3px 10px rgba(180, 83, 9, .18));
}
.hero-l .subtitle {
  /* 用户要求"描述文字字体调大"：14 → 16（首页/主题页通用要求） */
  color: #34465c;
  font-size: 16px;
  line-height: 1.75;
  letter-spacing: .3px;
  font-weight: 500;
  max-width: 560px;
  margin: 0;
}
/* CTA 行：按钮 + 可选提示 */
.hero-l .cta-row { display: flex; align-items: center; gap: 12px; margin-top: 6px; flex-wrap: wrap; }
.hero-l .cta-row :deep(.el-button) {
  /* 用户要求"快速开始卡片字大一点" → 顺便把 CTA 也调高（38 → 42） */
  height: 42px; padding: 0 22px; font-size: 15px; font-weight: 700; border-radius: 999px;
  box-shadow: 0 8px 20px rgba(31, 111, 235, .22);
}
/* 用户要求 hint 字号调大：12 → 14 */
.hero-l .ctahint { font-size: 14px; color: #475569; font-weight: 500; }

/* 数字块：一行几个半透明白底卡片，可点 */
.hero-l .stats { display: flex; gap: 10px; margin-top: 12px; flex-wrap: wrap; }
.hero-l .stat {
  /* 用户要求"中文字调大"：min-width 110 → 130, padding 10x16 → 14x18 */
  min-width: 130px; text-align: center;
  background: rgba(255, 255, 255, .78);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  padding: 14px 18px;
  box-shadow: 0 5px 14px rgba(31, 45, 61, .10);
  backdrop-filter: blur(6px);
  transition: transform .15s, box-shadow .15s, border-color .15s;
}
/* 可点击的数字块：hover 上浮 + 边框变主色 */
.hero-l .stat.clickable { cursor: pointer; }
.hero-l .stat.clickable:hover {
  transform: translateY(-2px);
  border-color: #6366f1;
  box-shadow: 0 10px 22px rgba(99, 102, 241, .18);
}
.hero-l .stat .num {
  /* 用户要求"中文字调大"：22 → 28 */
  font-size: 28px; font-weight: 900;
  background: linear-gradient(92deg, #1f6feb, #9333ea);
  -webkit-background-clip: text; background-clip: text;
  -webkit-text-fill-color: transparent;
  line-height: 1.15;
}
/* 用户要求"描述文字字体调大"：11.5 → 14 */
.hero-l .stat .lbl { font-size: 14px; color: #34465c; font-weight: 700; margin-top: 4px; letter-spacing: .5px; }

/* ============ 右侧：快速开始面板 ============ */
.hero-r {
  background: rgba(255, 255, 255, .78);
  border: 1px solid #c5d4e8;
  border-radius: 14px;
  /* 用户要求"快速开始卡片字大一点" → padding 18 → 22 + line-height 提升 */
  padding: 22px 26px;
  box-shadow: 0 8px 22px rgba(31, 45, 61, .10);
  backdrop-filter: blur(8px);
  /* 高度与左列对齐：stretch 父布局 + display:flex 拉伸内部 */
  display: flex; flex-direction: column;
}
.hero-r .hero-r-title {
  /* 用户要求字大：14 → 16 */
  font-size: 16px; font-weight: 800; color: #0f1a2a;
  letter-spacing: .5px; margin-bottom: 14px;
  display: flex; align-items: center; gap: 8px;
}
/* 标题左侧的小渐变竖条 */
.hero-r .hero-r-title::before {
  content: ''; width: 4px; height: 16px; border-radius: 2px;
  background: linear-gradient(180deg, #1f6feb, #9333ea);
}
/* 步骤之间间距放大（与字号同步） */
.hero-r .step-list { display: flex; flex-direction: column; gap: 12px; }
.hero-r .step { display: flex; gap: 12px; align-items: flex-start; }
/* 圆形序号（用户要求字大：22 → 26，序号字 12 → 13） */
.hero-r .step .n {
  flex: 0 0 26px; width: 26px; height: 26px; border-radius: 50%;
  background: linear-gradient(135deg, #1f6feb, #9333ea); color: #fff;
  font-size: 13px; font-weight: 800;
  display: flex; align-items: center; justify-content: center;
}
/* 步骤文字（用户要求字大：12.5 → 15） */
.hero-r .step .t { font-size: 15px; color: #0f1a2a; line-height: 1.7; padding-top: 2px; }
.hero-r .step .t b { color: #1857c0; }

/* 响应式：窄屏两列塌成一列 */
@media (max-width: 900px) {
  .hero { grid-template-columns: 1fr; padding: 18px; gap: 14px; }
  .hero-l h1 { font-size: 26px; }
}
</style>
