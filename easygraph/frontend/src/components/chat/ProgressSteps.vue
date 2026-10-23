<!--
  ============================================================================
  ProgressSteps.vue —— 处理进度条（横向长条 · 用户语言）
  ============================================================================
  为什么改版：
    旧版把"管道 / LightRAG / 子管道 / 重排 / 耗时比例"等技术细节全铺出来，
    放在对话区或子图上方既占地方又难懂，等待时还会被"子图生长中"遮罩盖住。
    新版只保留用户真正关心的两件事：
      ① 现在做到哪一步（6 段横向进度，一眼扫完）
      ② 已经等了多久（秒数）
    文案全部改成用户语言，不再出现"管道 / LightRAG / 召回 / 重排"等内部术语。

  使用方式：
    父组件负责容器位置与显隐（例如只处理期间整条横跨在对话区和子图上方），
    本组件只画进度内容，不带外框、背景和圆角，方便铺满整行。
  ============================================================================ -->
<template>
  <!-- show 用 v-show：保留 DOM，避免每次提问都重建组件 -->
  <div class="pp" v-show="show" :class="{ busy: loading, finished }">
    <!-- 第一行：当前在做什么 + 已等秒数 -->
    <div class="pp-head">
      <!-- 呼吸圆点：暗示"还在处理"，但不抢文字注意力 -->
      <span class="pp-dot" aria-hidden="true"></span>
      <!-- 当前阶段（用户语言）：超长时省略，不换行撑高 -->
      <span class="pp-cur">{{ currentText }}</span>
      <!-- 占位：把计时推到最右 -->
      <span class="pp-spacer"></span>
      <!-- 已等秒数：处理中显示"已等"，完成后显示本轮总用时 -->
      <span class="pp-elapsed" v-if="loading">已等 {{ elapsed }} 秒</span>
      <span class="pp-elapsed" v-else-if="finished && elapsed">用时 {{ elapsed }} 秒</span>
    </div>

    <!-- 第二行：6 段横向进度，每段下面写这一步在做什么 -->
    <div class="pp-track">
      <div v-for="(s, i) in steps" :key="i" class="pp-seg"
           :class="{ done: i < active || (finished && i === active), cur: loading && i === active }">
        <!-- 段条：未到=灰，已过=浅蓝，当前=蓝色呼吸 -->
        <span class="pp-bar"></span>
        <!-- 步骤名：用户语言（理解问题 / 查找资料 / …） -->
        <span class="pp-name">{{ s }}</span>
      </div>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * Props
 * ============================================================ */
// computed：派生当前文案与进度百分比
import { computed } from 'vue';

const props = defineProps({
  // 6 个步骤名（用户语言，由父组件传；默认值与问答页一致）
  steps: { type: Array, default: () => ['理解问题', '查找资料', '筛选内容', '整理要点', '挑选依据', '回答展示'] },
  // 与 steps 对齐的阶段 key：保留给调用方做扩展，当前界面不直接展示
  stageKeys: { type: Array, default: () => ['preparing', 'graph_retrieval', 'filtering', 'merging', 'reranking', 'generating'] },
  // 当前步骤下标（由父组件根据后的阶段帧更新）
  active: { type: Number, default: -1 },
  // 显隐开关（v-show，保留 DOM）
  show: { type: Boolean, default: true },
  // 阶段历史：[{ stage, label, note, source, at }]，只用 stage 推导当前文案
  events: { type: Array, default: () => [] },
  // 已等待秒数（父组件每秒 +1）
  elapsed: { type: Number, default: 0 },
  // 是否正在处理（控制呼吸动画与计时展示）
  loading: { type: Boolean, default: false },
  // 检索服务状态：保留入参兼容旧调用，界面不再展示技术细节
  lightrag: { type: Object, default: null }
});

/* ============================================================
 * 内部阶段 → 用户语言
 * ------------------------------------------------------------
 * 后端推来的 stage 是 internal key（graph_retrieval / reranking…），
 * 直接显示会让用户看到一堆技术词，所以统一翻译成"正在做什么"。
 * ============================================================ */
const STAGE_TEXT = {
  // 开始：解析问题与主题范围
  preparing: '正在理解你的问题',
  // 检索：知识库查找相关资料（含 LightRAG 召回、BM25 关键词召回与子流程）
  graph_retrieval: '正在查找相关知识',
  recalling: '正在查找相关知识',
  subpipeline: '正在查找相关知识',
  // BM25 关键词召回
  bm25: '正在做关键词匹配',
  // 过滤：按主题筛掉无关内容
  filtering: '正在筛选最相关的内容',
  // 合并：多路结果去重整理
  merging: '正在整理资料要点',
  // 重排：把最重要的依据排在前面
  reranking: '正在挑选最重要的依据',
  // 组织回答：拼提示词并逐字生成
  building_prompt: 'AI 正在组织回答',
  generating: 'AI 正在组织回答',
  // 收尾：落库保存
  persisting: '正在保存这次回答'
};

/**
 * finished —— 本轮是否已结束（不在处理，但已有阶段记录）。
 * 结束后进度条要留在原地：所有段置为已完成，文案改成"已完成"。
 */
const finished = computed(() => !props.loading && props.events.length > 0);

/**
 * currentText —— 当前阶段文案。
 * 优先用最近一条阶段帧的 stage 翻译；没有帧时退回"正在 + 第 N 步名称"。
 */
const currentText = computed(() => {
  // 已结束：不再显示"正在…"，避免用户误以为还在跑
  if (finished.value) return '本次回答已完成';
  // 取最近一条阶段事件（数组尾部就是最新）
  const last = props.events.length ? props.events[props.events.length - 1] : null;
  // 命翻译表就用用户语言
  if (last && STAGE_TEXT[last.stage]) return STAGE_TEXT[last.stage];
  // 没帧 / 未知阶段：用当前步骤名兜底
  const a = Math.max(0, Math.min(props.active, props.steps.length - 1));
  return props.steps[a] ? '正在' + props.steps[a] : '正在准备';
});
</script>

<style scoped>
/* 面板本体：无外框（外框由父容器提供），垂直两行 */
.pp {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
}

/* 第一行：圆点 + 当前动作 + 计时 */
.pp-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  min-width: 0;
}
/* 呼吸圆点：处理中一直闪动 */
.pp-dot {
  flex: 0 0 auto;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--primary);
  box-shadow: 0 0 0 3px rgba(31, 111, 235, .14);
  animation: ppBreath 1.3s ease-in-out infinite;
}
/* 已完成：圆点变绿并停止呼吸，和"处理中"区分开 */
.pp.finished .pp-dot {
  background: var(--ok);
  box-shadow: 0 0 0 3px rgba(22, 163, 74, .12);
  animation: none;
}
/* 当前动作：深色加粗，过长省略 */
.pp-cur {
  color: var(--text-1);
  font-weight: 600;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
/* 占位：把计时推到最右 */
.pp-spacer { flex: 1 1 auto; }
/* 已等秒数：弱化色，不与步骤名抢视线 */
.pp-elapsed {
  flex: 0 0 auto;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
}

/* 第二行：7 段等宽进度 */
.pp-track { display: flex; gap: 6px; }
.pp-seg {
  flex: 1 1 0;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 5px;
}
/* 段条：未走到 = 中性灰，和蓝色进度形成明确对比 */
.pp-bar {
  height: 5px;
  border-radius: 3px;
  background: #d8dee9;
  transition: background .3s;
}
/* 已走过：直接用菜单栏主题蓝，实心不透明，避免浅色让人误以为没走完 */
.pp-seg.done .pp-bar { background: var(--primary); }
/* 当前段：同色系深一档 + 光环呼吸，靠光环区分"进行中"而不是靠变淡 */
.pp-seg.cur .pp-bar {
  background: var(--primary-strong);
  animation: ppGlow 1.4s ease-in-out infinite;
}
/* 步骤名：小号灰字；已走过加深，当前变蓝加粗 */
.pp-name {
  font-size: 11px;
  color: var(--text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.pp-seg.done .pp-name { color: var(--text-2); }
.pp-seg.cur .pp-name { color: var(--primary-strong); font-weight: 600; }

/* 圆点呼吸 */
@keyframes ppBreath {
  0%, 100% { transform: scale(1); opacity: 1; }
  50% { transform: scale(.72); opacity: .6; }
}
/* 当前段呼吸：用外圈光环，不再用透明度（透明度会像"没走完"） */
@keyframes ppGlow {
  0%, 100% { box-shadow: 0 0 0 0 rgba(31, 111, 235, .38); }
  50% { box-shadow: 0 0 0 4px rgba(31, 111, 235, .10); }
}
</style>
