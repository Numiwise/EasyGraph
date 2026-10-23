<!--
  ============================================================================
  TopicCard.vue —— 通用"主题/子图"卡片（紫色渐变风格）
  ============================================================================
  业务用途（用户要求："首页、主题页整体布局设计风格统一，以 topic 页 的美术为准"）：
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
      <!-- 进入动作行：独立一行放在统计胶囊上方（用户要求：胶囊 + 进入按钮超宽太挤，
           把"进入图谱 →"上移一行，右对齐，让胶囊行只放胶囊） -->
      <div class="go-row">
        <span class="go" @click.stop="$emit('select')">{{ goText }} <span class="arr">→</span></span>
      </div>
      <!-- 底部一行：统计胶囊 + 文档管理胶囊（一行只放胶囊，不再混排进入按钮） -->
      <div class="stat-row">
        <!--
          stats 数组逐个渲染成统计胶囊（圆胶囊）；带 key 的胶囊可点击（emit 'stat'）。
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
        <!-- 兜底：没有任何统计时不显示（用户要求"创建新主题卡不需要暂无数据胶囊"） -->
        <span v-if="!stats || !stats.length" class="count dim" style="display:none"></span>
        <!-- 文档管理：与统计胶囊同款圆胶囊，跟统计同行 -->
        <el-button
          v-if="showDocsBtn"
          size="small" round class="doc-btn"
          @click.stop="$emit('docs')">📁 文档管理</el-button>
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
  // 卡片标题，默认空字符串
  title:       { type: String,  default: '' },
  // 卡片描述，默认空字符串
  desc:        { type: String,  default: '' },
  // 右上角徽标文字，默认空字符串
  badge:       { type: String,  default: '' },
  // 主题色，默认蓝色
  accent:      { type: String,  default: '#4fa3ff' },
  // 统计数据数组，默认空数组
  stats:       { type: Array,   default: () => [] },
  // 是否显示文档管理按钮，默认不显示
  showDocsBtn: { type: Boolean, default: false },
  // 右下角动作文案，默认"进入图谱"
  goText:      { type: String,  default: '进入图谱' },
  // 卡片变体：normal/featured/new
  variant:     { type: String,  default: 'normal' },
  // 是否为虚线占位卡，默认否
  ghost:       { type: Boolean, default: false }
});

/* 事件声明（供 Vue 提示 + 模板内 $emit 类型检查）
 *  stat —— 用户点了带 key 的统计胶囊（参数 = 该 stat 对象）；
 *          父组件决定跳转目标（如洞察页对应 tab）
 */
// 声明三个事件：select、docs、stat
const emit = defineEmits(['select', 'docs', 'stat']);

/**
 * onStatClick —— 统计胶囊点击。
 * 只有带 key 的统计才是"可点按钮"（用户要求：实体/关系统计做成按钮跳洞察页）；
 * 不带 key 的胶囊点击无动作（仍 @click.stop 阻止冒泡到整卡 select）。
 */
function onStatClick(s) {
  // 如果统计对象有 key 字段，触发 stat 事件并传递该对象
  if (s && s.key) emit('stat', s);
}
</script>

<style scoped>
/* ============================================================
 * 卡片主体：深紫渐变 + 圆角 + 阴影（同款）
 * 注意：CSS 不支持 // 行注释，这里一律用块注释
 * ============================================================ */
.tk-card {
  position: relative; /* 为绝对定位的子元素（光条、徽标）提供参考 */
  color: #fff;
  cursor: pointer;
  overflow: hidden; /* 配合伪元素光晕效果 */
  /* 主题页同款渐变：暗紫 → 靛蓝 → 亮紫 */
  background: linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%);
  border: 1px solid #1c2742;
  border-radius: 12px;
  /* 卡片更紧凑：默认 11/13/11/16 → 8/12/9/14，留出更多行内空间给胶囊 */
  padding: 9px 12px 9px 14px;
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
  position: absolute; top: 10px; right: 10px;
  width: 26px; height: 26px;
  border-radius: 8px;
  display: flex; align-items: center; justify-content: center;
  font-size: 13px; font-weight: 900; color: #fff;
  box-shadow: 0 4px 10px rgba(31, 45, 61, .45);
}

/* 内容体：右侧预留 34px 给徽标，避免标题被徽标压住 */
.tk-card .body { padding-right: 34px; min-width: 0; flex: 1 1 auto; display: flex; flex-direction: column; }
/* 用户要求"标题行字体调大"：15 → 17，加 letter-spacing 更稳 */
.tk-card h3 {
  font-size: 17px; color: #fff;
  font-weight: 800; letter-spacing: .4px; line-height: 1.3;
  margin: 0 0 4px;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
/* 描述：3 行才省略 + 紧凑（min-height 54，line-height 1.5） */
.tk-card .desc {
  font-size: 12.5px; color: #d9e1f4; line-height: 1.5;
  opacity: .95; margin: 0 0 8px;
  min-height: 54px;
  display: -webkit-box;
  -webkit-line-clamp: 3; -webkit-box-orient: vertical;
  overflow: hidden;
}

/* 底部一行：统计胶囊 + 文档管理胶囊 + 右侧"进入 →"文字 */
.tk-card .stat-row {
  display: flex;
  flex-wrap: nowrap;
  align-items: center;
  gap: 4px;
  margin-top: auto;
}
.tk-card .count {
  display: inline-flex; align-items: baseline; gap: 3px;
  padding: 3px 9px;
  flex: 0 0 auto;
  background: rgba(255, 255, 255, .18);
  border: 1px solid rgba(255, 255, 255, .32);
  border-radius: 999px;      /* 圆胶囊形状（用户要求改回） */
  backdrop-filter: blur(4px);
}
.tk-card .count b {
  font-weight: 900; color: #fef3c7;
  font-size: 13px; line-height: 1.2;
  font-variant-numeric: tabular-nums;
}
.tk-card .count .cnt-lbl {
  font-size: 10.5px; color: rgba(255, 255, 255, .88);
  white-space: nowrap;
}
.tk-card .count.dim { opacity: .6; font-weight: 500; }
/* 可点击的统计胶囊（带 key）：hover 高亮 + 手型光标 + 金边 */
.tk-card .count.link { cursor: pointer; transition: background .15s, border-color .15s, transform .15s; }
.tk-card .count.link:hover {
  background: rgba(255, 255, 255, .36);
  border-color: #ffd257;
  transform: translateY(-2px);
  box-shadow: 0 4px 10px rgba(255, 210, 87, .25);
}
/* 文档管理：圆胶囊按钮，与统计胶囊同排 */
.tk-card .doc-btn {
  flex: 0 0 auto;
  background: rgba(255, 255, 255, .92); color: #1f2937;
  border: 1px solid rgba(255, 255, 255, .6);
  font-size: 10.5px; font-weight: 700;
  padding: 3px 9px; border-radius: 999px;
}
.tk-card .doc-btn:hover {
  background: #fff; color: var(--accent, #1f6feb);
  border-color: var(--accent, #1f6feb);
  box-shadow: 0 4px 10px rgba(31, 111, 235, .30);
}
/* 进入动作行：独立一行，右对齐（在统计胶囊上方），让胶囊行不再拥挤 */
.tk-card .go-row {
  display: flex;
  justify-content: flex-end;
  align-items: center;
  margin: 0 0 4px;
}
/* 进入动作：纯文字 + 箭头 */
.tk-card .go {
  flex: 0 0 auto;
  color: #fff; opacity: .92; font-weight: 700;
  font-size: 13px; letter-spacing: .3px; white-space: nowrap;
  cursor: pointer;
}
.tk-card .go .arr { display: inline-block; transition: transform .18s; margin-left: 4px; }
.tk-card .go:hover { opacity: 1; text-decoration: underline; }
.tk-card .go:hover .arr { transform: translateX(3px); }

/* ============================================================
 * variant = featured：总图横卡（整行宽，横向布局，标题更大）
 * ============================================================ */
.tk-card.featured { display: flex; flex-direction: row; align-items: stretch;
  padding: 11px 16px;
  background: linear-gradient(150deg, #4a3873 0%, #2c3e6b 45%, #1f6feb 100%);
  box-shadow: 0 10px 24px rgba(31, 111, 235, .28); }
.tk-card.featured .badge {
  position: static;
  flex: 0 0 38px; width: 38px; height: 38px;
  font-size: 17px; border-radius: 10px; margin-right: 14px;
}
.tk-card.featured .body { padding-right: 0; }
/* featured 标题也调大：17 → 19 */
.tk-card.featured h3 { font-size: 19px; white-space: normal; margin-bottom: 2px; }
.tk-card.featured .desc { font-size: 13.5px; min-height: 0; margin-bottom: 6px; -webkit-line-clamp: 1; }
.tk-card.featured .go-row { margin: 0 0 2px; }
.tk-card.featured .stat-row { margin-top: 2px; }
.tk-card.featured .count { background: rgba(255, 255, 255, .22); border-color: rgba(255, 255, 255, .4); }
.tk-card.featured .count b { font-size: 15px; }
.tk-card.featured .count .cnt-lbl { font-size: 11px; }

/* ============================================================
 * variant = new / ghost：创建新主题占位卡（白底黑字 + 主题色虚线）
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
