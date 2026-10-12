<!--
  ============================================================================
  TopicCard.vue —— 通用"主题/子图"卡片（V2 紫色渐变风格）
  ============================================================================
  业务用途（用户要求："首页、主题页整体布局设计风格统一，以 topic 页 V2 的美术为准"）：
    首页（HomeView）的主题卡片墙 和 主题详情页（TopicView）的子图卡片，
    视觉完全一致：深紫渐变背景 + 左侧光条 + 右上角单字徽标 + 底部统计 + 右下"进入 →"。
    抽成组件后两处共用同一份 UI / 样式 / 行为，改一处两边同步。

  用法：
    <TopicCard
      title="妃子笑"
      desc="..."
      badge="荔" accent="#ff7eb6"
      :stats="[{value: 120, label: '实体'}, {value: 80, label: '关系'}]"
      :show-docs-btn="true"
      variant="normal"
      @select="..." @docs="..." />

  Props：
    title        —— 卡片标题（必填）
    desc         —— 描述（2 行截断）
    badge        —— 右上角单字徽标（"总/人/路/荔/史/岭/产/+"）
    accent       —— 主题色（左侧光条 + 徽标底色 + hover 描边）
    stats        —— 数组 [{value, label}]，渲染成半透明白色统计胶囊
    showDocsBtn  —— 是否显示"📁 文档管理"小按钮（点击不冒泡，跳文档管理并预选归属）
    goText       —— 右下角动作文案（默认"进入图谱"）
    variant      —— 'normal'（子图卡）/ 'featured'（总图横卡，整行宽）/ 'new'（创建新主题占位卡）
    ghost        —— 是否虚线占位卡（创建新主题用）

  Emits：
    select —— 点卡片主体（进入图谱 / 创建主题）
    docs   —— 点"文档管理"小按钮（父组件决定跳转参数）
  ============================================================================
-->
<template>
  <!--
    卡片根节点：
      - class 绑定 variant（控制 normal/featured/new 三种布局）
      - :style 绑定 --accent CSS 变量（左侧光条、徽标、hover 描边都用它）
      - @click 整卡可点 → emit('select')
  -->
  <div
    class="tk-card"
    :class="[variant, { ghost }]"
    :style="{ '--accent': accent }"
    @click="$emit('select')">
    <!-- 左侧"光条"：4px 宽竖条，用主题色 + 外发光 -->
    <span class="bar" :style="{ background: accent }"></span>
    <!-- 右上角单字徽标 -->
    <div class="badge" :style="{ background: accent }">{{ badge }}</div>

    <div class="body">
      <!-- 标题：单行省略；featured 时字号更大不省略 -->
      <h3>{{ title }}</h3>
      <!-- 描述：2 行截断（webkit-line-clamp） -->
      <p class="desc">{{ desc || '（无描述）' }}</p>
      <!-- 底部统计：胶囊矩阵（用户最新要求"矩阵排列"，宽屏一行 5 个，窄屏自动流） -->
      <div class="count-grid">
        <!--
          stats 数组逐个渲染成统计胶囊；带 key 的胶囊可点击（emit 'stat'）。
          矩阵用 grid auto-fit 1fr minmax(...) 自适应列数。
        -->
        <span
          v-for="(s, i) in stats" :key="i"
          class="count"
          :class="{ link: !!s.key }"
          :title="s.key ? '点此跳转到' + s.label : ''"
          @click.stop="onStatClick(s)">
          <b>{{ s.value }}</b>
          <span class="cnt-lbl">{{ s.label }}</span>
        </span>
        <!-- 兜底：没有任何统计时不显示统计区 -->
        <span v-if="!stats || !stats.length" class="count dim">暂无数据</span>
      </div>
      <!-- 底部动作行：文档管理按钮 + 进入动作（同一行，最后一行；用户最新要求） -->
      <div class="foot">
        <el-button
          v-if="showDocsBtn"
          size="small" round class="doc-btn"
          @click.stop="$emit('docs')">📁 文档管理</el-button>
        <el-button size="small" round class="enter-btn" @click.stop="$emit('select')">
          {{ goText }} <span class="arr">→</span>
        </el-button>
      </div>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * Props 定义（见文件头注释）
 * ------------------------------------------------------------
 * 受控原则：卡片不自己算颜色 / 数字 / 跳转，全部由父组件喂。
 * 这样首页与主题页可以各自决定"这张卡代表什么、点了去哪"。
 * ============================================================ */
defineProps({
  title:       { type: String,  default: '' },
  desc:        { type: String,  default: '' },
  badge:       { type: String,  default: '' },
  accent:      { type: String,  default: '#4fa3ff' },
  stats:       { type: Array,   default: () => [] },
  showDocsBtn: { type: Boolean, default: false },
  goText:      { type: String,  default: '进入图谱' },
  variant:     { type: String,  default: 'normal' },  // normal | featured | new
  ghost:       { type: Boolean, default: false }
});

/* 事件声明（供 Vue 提示 + 模板内 $emit 类型检查）
   stat —— 用户点了带 key 的统计胶囊（参数 = 该 stat 对象）；
           父组件决定跳转目标（如洞察页对应 tab） */
const emit = defineEmits(['select', 'docs', 'stat']);

/**
 * onStatClick —— 统计胶囊点击。
 * 只有带 key 的统计才是"可点按钮"（用户要求：实体/关系统计做成按钮跳洞察页）；
 * 不带 key 的胶囊点击无动作（仍 @click.stop 阻止冒泡到整卡 select）。
 */
function onStatClick(s) {
  if (s && s.key) emit('stat', s);
}
</script>

<style scoped>
/* ============================================================
 * 卡片主体：深紫渐变 + 圆角 + 阴影（V2 同款）
 * ============================================================ */
.tk-card {
  position: relative;
  color: #fff;
  cursor: pointer;
  overflow: hidden;
  /* V2 主题页同款渐变：暗紫 → 靛蓝 → 亮紫 */
  background: linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%);
  border: 1px solid #1c2742;
  border-radius: 12px;
  padding: 12px 14px 12px 16px;
  display: flex;
  flex-direction: column;
  min-height: 0;
  transition: transform .2s, box-shadow .2s, border-color .2s;
  box-shadow: 0 8px 18px rgba(28, 39, 66, .24);
}
/* 顶部"光晕"：径向渐变从上边缘往下淡出，hover 时更亮 */
.tk-card::before {
  content: '';
  position: absolute; inset: 0;
  border-radius: 12px;
  pointer-events: none;
  background: radial-gradient(300px 130px at 50% -22%, var(--accent, #4fa3ff) 0%, rgba(0, 0, 0, 0) 70%);
  opacity: .20;
  transition: opacity .2s;
}
/* hover：上浮 + 描边变主题色 + 光晕加深 */
.tk-card:hover {
  border-color: var(--accent, #1f6feb);
  transform: translateY(-3px);
  box-shadow: 0 14px 30px rgba(28, 39, 66, .40);
}
.tk-card:hover::before { opacity: .38; }

/* 左侧光条（4px 竖条 + 外发光） */
.tk-card .bar {
  position: absolute; left: 0; top: 0; bottom: 0; width: 4px;
  box-shadow: 0 0 8px var(--accent, #4fa3ff);
}
/* 右上角单字徽标 */
.tk-card .badge {
  position: absolute; top: 12px; right: 12px;
  width: 28px; height: 28px;
  border-radius: 8px;
  display: flex; align-items: center; justify-content: center;
  font-size: 13px; font-weight: 900; color: #fff;
  box-shadow: 0 4px 10px rgba(31, 45, 61, .45);
}

/* 内容体：右侧预留 36px 给徽标，避免标题被徽标压住 */
.tk-card .body { padding-right: 36px; min-width: 0; flex: 1 1 auto; display: flex; flex-direction: column; }
.tk-card h3 {
  font-size: 15px; color: #fff;
  font-weight: 800; letter-spacing: .3px; line-height: 1.3;
  margin: 0 0 4px;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
/* 描述：2 行截断 */
.tk-card .desc {
  font-size: 12px; color: #d9e1f4; line-height: 1.55;
  opacity: .95; margin: 0 0 8px;
  min-height: 36px;
  display: -webkit-box;
  -webkit-line-clamp: 2; -webkit-box-orient: vertical;
  overflow: hidden;
}

/* 底部统计：胶囊一行能放就一行,放不下再换行
   用户最新反馈"之前合适宽度很好看,改回来":用 auto-fill + 固定最小宽度 56px,
   一行尽量铺满但不超过每个胶囊 ~60-72px,数字少的胶囊不会被拉得过长 */
.tk-card .count-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: stretch;
  margin-top: auto; margin-bottom: 8px;
}
.tk-card .count {
  display: flex; flex-direction: column; align-items: center; justify-content: center;
  gap: 1px;
  padding: 6px 8px;
  min-width: 56px; max-width: 96px;
  flex: 0 0 auto;
  background: rgba(255, 255, 255, .18);
  border: 1px solid rgba(255, 255, 255, .32);
  border-radius: 10px;
  backdrop-filter: blur(4px);
}
.tk-card .count b {
  font-weight: 900; color: #fef3c7;
  font-size: 15px; line-height: 1.15;
  font-variant-numeric: tabular-nums;
}
.tk-card .count .cnt-lbl {
  font-size: 11px; color: rgba(255, 255, 255, .88);
  white-space: nowrap;
}
.tk-card .count.dim { opacity: .6; font-weight: 500; }
/* 可点击的统计胶囊（带 key）：hover 高亮 + 手型光标 + 蓝色边框，提示"这是个按钮" */
.tk-card .count.link { cursor: pointer; transition: background .15s, border-color .15s, transform .15s; }
.tk-card .count.link:hover {
  background: rgba(255, 255, 255, .36);
  border-color: #ffd257;
  transform: translateY(-2px);
  box-shadow: 0 4px 10px rgba(255, 210, 87, .25);
}
.tk-card .foot {
  display: flex; align-items: center; gap: 8px;
  font-size: 13px;
  padding-top: 6px;
  border-top: 1px dashed rgba(255, 255, 255, .22);
}
/* 底部按钮按原样:各自内容宽度,不强制 flex:1 拉满 */
.tk-card .foot .el-button { padding: 6px 12px !important; }
.tk-card .foot .enter-btn { margin-left: auto; }
.tk-card .foot .doc-btn { background: rgba(255, 255, 255, .92); color: #1f2937; border: 1px solid rgba(255, 255, 255, .6); }
.tk-card .foot .doc-btn:hover { background: #fff; color: var(--accent, #1f6feb); border-color: var(--accent, #1f6feb); }
.tk-card .foot .enter-btn { background: var(--accent, #4fa3ff); color: #fff; border: 1px solid var(--accent, #4fa3ff); font-weight: 700; }
.tk-card .foot .enter-btn:hover { background: #fff; color: var(--accent, #4fa3ff); }
.tk-card .foot .arr { display: inline-block; transition: transform .18s; margin-left: 4px; }
.tk-card .foot .enter-btn:hover .arr { transform: translateX(3px); }

/* 文档管理小按钮：白底小圆角，hover 转主题色 */
.tk-card .doc-btn {
  background: rgba(255, 255, 255, .92); color: #1f2937;
  border: 1px solid rgba(255, 255, 255, .6);
  font-size: 11px; font-weight: 700;
  padding: 4px 10px; border-radius: 999px;
  margin-left: auto;
}
.tk-card .doc-btn:hover {
  background: #fff; color: var(--accent, #1f6feb);
  border-color: var(--accent, #1f6feb);
  box-shadow: 0 4px 10px rgba(31, 111, 235, .30);
}

/* 右下"进入 →"：hover 时箭头右移 */
.tk-card .go {
  color: #fff; opacity: .9; font-weight: 700;
  font-size: 12px; letter-spacing: .3px; white-space: nowrap;
  margin-left: auto;
}
.tk-card .doc-btn + .go { margin-left: 8px; }
.tk-card .go .arr { display: inline-block; transition: transform .18s; margin-left: 4px; }
.tk-card:hover .go .arr { transform: translateX(3px); }

/* ============================================================
 * variant = featured：总图横卡（整行宽，横向布局，标题更大）
 * ============================================================ */
.tk-card.featured { display: flex; flex-direction: row; align-items: stretch;
  padding: 14px 18px;
  background: linear-gradient(150deg, #4a3873 0%, #2c3e6b 45%, #1f6feb 100%);
  box-shadow: 0 10px 24px rgba(31, 111, 235, .28); }
.tk-card.featured .badge {
  position: static;
  flex: 0 0 38px; width: 38px; height: 38px;
  font-size: 17px; border-radius: 10px; margin-right: 14px;
}
.tk-card.featured .body { padding-right: 0; }
.tk-card.featured h3 { font-size: 17px; white-space: normal; margin-bottom: 2px; }
.tk-card.featured .desc { font-size: 12.5px; min-height: 0; margin-bottom: 4px; -webkit-line-clamp: 1; }
.tk-card.featured .foot { margin-top: 2px; font-size: 13px; border-top-color: rgba(255, 255, 255, .32); }
.tk-card.featured .count { background: rgba(255, 255, 255, .22); border-color: rgba(255, 255, 255, .4); }
.tk-card.featured .count b { font-size: 16px; }
.tk-card.featured .count .cnt-lbl { font-size: 11px; }

/* ============================================================
 * variant = new / ghost：创建新主题占位卡
 * 用户最新反馈："模糊看不清，索性白底黑字的卡片吧"。
 * 修正：白底 + 黑色字 + 主题色虚线描边 + 彩色 + 号徽标。
 * ============================================================ */
.tk-card.new,
.tk-card.ghost {
  background: #ffffff;
  color: #0f1a2a;
  border: 2px dashed #1f6feb;
  box-shadow: 0 6px 14px rgba(31, 111, 235, .12);
}
.tk-card.new:hover,
.tk-card.ghost:hover {
  background: #f4f9ff;
  border-color: #1857c0;
  border-style: solid;
  box-shadow: 0 12px 26px rgba(31, 111, 235, .25);
}
/* 幽灵卡的标题/描述/动作文案 = 黑字（保证可读） */
.tk-card.ghost h3 { color: #0f1a2a; }
.tk-card.ghost .desc { color: #475569; opacity: 1; }
.tk-card.ghost .go { color: #1f6feb; opacity: 1; }
/* 幽灵卡的徽标（+号）：蓝色块白字 */
.tk-card.ghost .badge { background: #1f6feb; color: #fff; font-size: 16px; }
/* 幽灵卡的统计区文字（"暂无数据"）：浅灰 */
.tk-card.ghost .count { background: #f1f5f9; border-color: #cbd5e1; color: #475569; }
.tk-card.ghost .count.dim { color: #94a3b8; }
/* 幽灵卡的左侧光条：仍用 accent 主题色 */
.tk-card.ghost .bar { box-shadow: 0 0 8px var(--accent, #1f6feb); }
</style>
