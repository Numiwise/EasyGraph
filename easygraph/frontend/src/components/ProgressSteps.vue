<!--
  ============================================================================
  ProgressSteps.vue —— 问答管道面板（三车道）
  ============================================================================
  为什么叫 ProgressSteps 却做成"面板"：
    它是 QueryView 唯一的进度组件，改名会牵动多处 import；这里保持文件名，
    内部升级成"总管道 + 两条子管道"的展示，调用方式向后兼容。

  展示结构（自上而下）：
    ① 总管道（Java）：7 个步骤横排，已完成/进行中/待执行三态，格子上带计数备注
    ② 子管道 A（LightRAG）：召回模式 + 召回量 + LightRAG 引擎当前是否忙碌
    ③ 子管道 B（llm-service）：过滤 → 合并 → 重排 → 拼词 → 生成 五颗药丸
    ④ 底部：已等待秒数 + 一句安抚文案

  数据来源：
    - events  : 后端 SSE 的 stage 帧历史（含 source: java/lightrag/llm-service）
    - lightrag: GET /api/pipeline/lightrag 的结果（LightRAG 自己的抽取管道状态）
    - elapsed : 父组件每秒累加的等待秒数
  出错后果：
    events 为空时退化成"纯步骤条"；lightrag 为 null 时引擎徽标显示"未探测"，
    任何字段缺失都不影响其它部分渲染。
  ============================================================================ -->
<template>
  <div class="pp" v-show="show" :class="{ busy: loading }">
    <!-- ① 头部：标题 + 当前阶段 + 等待秒数 -->
    <div class="pp-head">
      <span class="pp-title">问答管道</span>
      <span class="pp-cur" v-if="currentLabel">{{ currentLabel }}</span>
      <span class="pp-spacer"></span>
      <span class="pp-total" v-if="!loading && totalMs > 0">总耗时 {{ fmtMs(totalMs) }}</span>
      <span class="pp-elapsed" v-if="loading">已等 {{ elapsed }}s</span>
      <span class="pp-done" v-else-if="active >= steps.length - 1">完成</span>
    </div>

    <!-- ② 总管道：横向进度条 + 步骤格 -->
    <div class="ppbar">
      <span class="ppfill" :style="{ width: pct + '%' }"></span>
    </div>
    <div class="pp-steps">
      <div v-for="(s, i) in steps" :key="i" class="pp-step"
           :class="{ done: i < active, cur: i === active }">
        <span class="pp-dot"></span>
        <div class="pp-step-body">
          <div class="pp-step-line">
            <span class="pp-name">{{ s }}</span>
            <!-- 每步耗时：由 stage 帧时间戳算出，跑完即固定 -->
            <em class="pp-dur" v-if="stepMs[i] > 0">{{ fmtMs(stepMs[i]) }}</em>
          </div>
          <!-- 耗时比例条：宽度相对最慢的一步，一眼看出瓶颈在哪 -->
          <span class="pp-mini" v-if="stepMs[i] > 0">
            <i :style="{ width: pctOf(i) + '%' }"></i>
          </span>
          <!-- 备注只显示在当前步：避免整行被计数文字撑爆 -->
          <em class="pp-note" v-if="i === active && noteOf(i)">{{ noteOf(i) }}</em>
        </div>
      </div>
    </div>

    <!-- ③ 两条子管道 -->
    <div class="pp-lanes">
      <!-- LightRAG：召回 + 引擎负载 -->
      <div class="pp-lane" :class="{ on: laneActive('lightrag') }">
        <div class="pp-lane-h">
          <span class="pp-lane-t">LightRAG 召回</span>
          <!-- 本车道累计耗时（召回阶段通常只有一两帧，直接显示总值） -->
          <span class="pp-t" v-if="laneMs.lightrag > 0">{{ fmtMs(laneMs.lightrag) }}</span>
          <span class="pp-badge" :class="lightragBusy ? 'warn' : 'ok'">{{ lightragBadge }}</span>
        </div>
        <div class="pp-lane-b">{{ lightragNote || '等待召回…' }}</div>
        <div class="pp-lane-sub" v-if="lightragJob">{{ lightragJob }}</div>
      </div>

      <!-- llm-service：AI 子管道五节点 -->
      <div class="pp-lane" :class="{ on: laneActive('llm-service') }">
        <div class="pp-lane-h">
          <span class="pp-lane-t">AI 子管道</span>
          <span class="pp-t" v-if="laneMs['llm-service'] > 0">{{ fmtMs(laneMs['llm-service']) }}</span>
          <span class="pp-badge ok">llm-service</span>
        </div>
        <div class="pp-pills">
          <span v-for="p in subPills" :key="p.key" class="pp-pill"
                :class="{ done: p.done, cur: p.cur }"
                :title="subMs[p.key] ? '本节点耗时 ' + fmtMs(subMs[p.key]) : ''">
            {{ p.label }}<em v-if="subMs[p.key]"> {{ fmtMs(subMs[p.key]) }}</em>
          </span>
        </div>
        <div class="pp-lane-sub">{{ lastSubNote || '过滤 → 合并 → 重排 → 拼提示词 → 生成' }}</div>
      </div>
    </div>

    <!-- ④ 安抚文案：回答慢时告诉用户"在做什么、为什么值得等" -->
    <div class="pp-foot" v-if="loading">{{ hintText }}</div>
  </div>
</template>

<script setup>
/* ============================================================
 * Props / 计算逻辑
 * ============================================================ */
import { computed } from 'vue';

const props = defineProps({
  // 总管道步骤名（默认与后端 7 阶段对齐）
  steps: { type: Array, default: () => ['理解问题', 'LightRAG 召回', '主题过滤', '去重合并', '重排', '生成回答', '保存结果'] },
  // 与 steps 对齐的阶段 key（用于从 events 里找备注）
  stageKeys: { type: Array, default: () => ['preparing', 'graph_retrieval', 'filtering', 'merging', 'reranking', 'generating', 'persisting'] },
  // 当前步骤下标（由父组件根据 stage 帧更新）
  active: { type: Number, default: -1 },
  // 显隐开关（v-show，保留 DOM）
  show: { type: Boolean, default: true },
  // stage 帧历史：[{stage,label,note,source,at}]
  events: { type: Array, default: () => [] },
  // 已等待秒数（父组件每秒 +1）
  elapsed: { type: Number, default: 0 },
  // 是否正在等待回答（控制动画与文案）
  loading: { type: Boolean, default: false },
  // LightRAG 内部管道状态（GET /api/pipeline/lightrag 的 upstream）
  lightrag: { type: Object, default: null }
});

// 已完成百分比：active=-1 为 0，最后一步为 100%
const pct = computed(() => {
  const a = Math.max(-1, Math.min(props.active, props.steps.length - 1));
  return a < 0 ? 0 : ((a + 1) / props.steps.length) * 100;
});

/* ===== 耗时统计：全部由 stage 帧的 at 时间戳推导，不额外请求后端 ===== */

// 时间轴"现在"：运行中 = 首帧时间 + 已等待秒数；结束后 = 最后一帧时间。
// 依赖 elapsed 是为了让运行中的最后一步耗时每秒刷新（computed 才会重算）。
const nowAt = computed(() => {
  const ev = props.events;
  if (!ev.length) return 0;
  if (!props.loading) return ev[ev.length - 1].at;
  return ev[0].at + props.elapsed * 1000;
});

// 每条事件的持续时间 = 下一条事件时间 - 本条时间；最后一条用 nowAt
const eventDur = computed(() => {
  const ev = props.events;
  const out = [];
  for (let i = 0; i < ev.length; i++) {
    const end = i + 1 < ev.length ? ev[i + 1].at : nowAt.value;
    out.push(Math.max(0, end - ev[i].at));
  }
  return out;
});

// 总耗时：首帧到"现在"
const totalMs = computed(() =>
  props.events.length ? Math.max(0, nowAt.value - props.events[0].at) : 0);

// 每步累计耗时：同一阶段可能有多帧（如 graph_retrieval + recalling），累加
const stepMs = computed(() => {
  const out = new Array(props.steps.length).fill(0);
  props.events.forEach((e, i) => {
    const idx = props.stageKeys.indexOf(e.stage);
    if (idx >= 0) out[idx] += eventDur.value[i];
  });
  return out;
});

// 最慢一步的耗时：作为耗时条 100% 的基准
const maxStepMs = computed(() => Math.max(1, ...stepMs.value));

// 某步耗时条宽度（%）：相对最慢一步
function pctOf(i) {
  return Math.round((stepMs.value[i] / maxStepMs.value) * 100);
}

// 三条车道的累计耗时
const laneMs = computed(() => {
  const out = { java: 0, lightrag: 0, 'llm-service': 0 };
  props.events.forEach((e, i) => {
    const k = e.source || 'java';
    out[k] = (out[k] || 0) + eventDur.value[i];
  });
  return out;
});

// AI 子管道每个节点的累计耗时（用于药丸上的小数字与 title）
const subMs = computed(() => {
  const out = {};
  props.events.forEach((e, i) => {
    if (e.source !== 'llm-service') return;
    out[e.stage] = (out[e.stage] || 0) + eventDur.value[i];
  });
  return out;
});

// 毫秒 → 可读文本：<1s 用 ms，>=1s 保留 1 位小数
function fmtMs(ms) {
  if (!ms || ms < 0) return '';
  if (ms < 1000) return Math.round(ms) + 'ms';
  return (ms / 1000).toFixed(1) + 's';
}

// 当前阶段的中文名（取最近一条 stage 事件，避免 labels 与后端不同步）
const currentLabel = computed(() => {
  const last = props.events.length ? props.events[props.events.length - 1] : null;
  if (!last) return props.active >= 0 ? props.steps[props.active] : '';
  return last.note ? `${last.label} · ${last.note}` : last.label;
});

// 取某一步的备注：同 key 的最后一条 stage 事件里带的 note
function noteOf(i) {
  const key = props.stageKeys[i];
  for (let k = props.events.length - 1; k >= 0; k--) {
    const e = props.events[k];
    if (e.stage === key && e.note) return e.note;
  }
  return '';
}

// 最近一条 LightRAG 车道的备注（召回量）
const lightragNote = computed(() => {
  for (let k = props.events.length - 1; k >= 0; k--) {
    const e = props.events[k];
    if (e.source === 'lightrag' && e.note) return e.note;
  }
  return '';
});

// LightRAG 引擎徽标：busy=true 说明它在跑抽取任务（与本次问答并发时能看到）
const lightragBusy = computed(() => !!(props.lightrag && props.lightrag.busy));
const lightragBadge = computed(() => {
  if (!props.lightrag) return '未探测';
  if (props.lightrag.error) return '不可达';
  return lightragBusy.value ? '引擎忙碌' : '引擎空闲';
});
// 抽取任务描述：job_name + 进度（有才显示）
const lightragJob = computed(() => {
  const s = props.lightrag;
  if (!s || s.error || !s.busy) return '';
  const job = s.job_name || s.current_job_name || '抽取任务';
  const p = s.job_progress ?? s.progress;
  return typeof p === 'number' ? `${job} · ${Math.round(p * (p <= 1 ? 100 : 1))}%` : String(job);
});

// AI 子管道的 5 个节点：出现过即 done，最后一个出现的为 cur
const SUB_NODES = [
  { key: 'filtering', label: '过滤' },
  { key: 'merging', label: '合并' },
  { key: 'reranking', label: '重排' },
  { key: 'building_prompt', label: '拼词' },
  { key: 'generating', label: '生成' }
];
const subEvents = computed(() => props.events.filter(e => e.source === 'llm-service'));
const lastSubEvent = computed(() => subEvents.value.length ? subEvents.value[subEvents.value.length - 1] : null);
const lastSubNote = computed(() => (lastSubEvent.value && lastSubEvent.value.note) || '');
const subPills = computed(() => {
  const seen = new Set(subEvents.value.map(e => e.stage));
  const curKey = lastSubEvent.value ? lastSubEvent.value.stage : '';
  return SUB_NODES.map(n => ({ ...n, done: seen.has(n.key), cur: n.key === curKey }));
});

// 车道高亮：最近一条事件来自哪条车道
function laneActive(source) {
  const last = props.events.length ? props.events[props.events.length - 1] : null;
  return !!last && last.source === source;
}

// 底部安抚文案：按当前车道说"正在做什么"，让等待有预期
const hintText = computed(() => {
  const last = props.events.length ? props.events[props.events.length - 1] : null;
  if (!last) return '正在准备检索…';
  if (last.source === 'lightrag') return '正在从知识图谱与原文中召回证据，召回范围越大耗时越长';
  if (last.stage === 'reranking') return '正在用重排模型给证据打分，确保最相关的内容进入回答';
  if (last.stage === 'generating' || last.stage === 'building_prompt') return 'AI 正在组织答案，马上开始逐字输出';
  return '管道运转中，请稍候…';
});
</script>

<style scoped>
/* 面板外壳：与聊天卡片同色系，紧凑不抢内容 */
.pp {
  margin: 8px 16px 0;
  padding: 8px 12px 9px;
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: 8px;
}
/* 运行中：左侧加一条呼吸色带，暗示"活着" */
.pp.busy { box-shadow: inset 3px 0 0 var(--primary); }

.pp-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  margin-bottom: 6px;
}
.pp-title { font-weight: 600; color: var(--text-1); }
.pp-cur { color: var(--primary-strong); }
.pp-spacer { flex: 1; }
.pp-elapsed {
  font-variant-numeric: tabular-nums;
  color: #b8860b;
  background: rgba(255, 210, 87, .14);
  padding: 1px 7px;
  border-radius: 9px;
}
.pp-done { color: #16a34a; }
/* 总耗时：比"已等 N s"更中性，回答结束后常驻 */
.pp-total { color: var(--text-2); font-variant-numeric: tabular-nums; }

/* 总进度条 */
.ppbar {
  position: relative;
  height: 4px;
  border-radius: 2px;
  background: var(--border);
  overflow: hidden;
  margin-bottom: 8px;
}
.ppfill {
  position: absolute;
  left: 0; top: 0; bottom: 0;
  background: linear-gradient(90deg, var(--primary), var(--primary-strong));
  transition: width .35s ease-out;
}
.pp.busy .ppfill {
  /* 运行中加流动条纹，视觉上"还在动" */
  background-image: linear-gradient(90deg, var(--primary), var(--primary-strong),
                    var(--primary), var(--primary-strong));
  background-size: 200% 100%;
  animation: ppflow 1.6s linear infinite;
}
@keyframes ppflow { to { background-position: -200% 0; } }

/* 步骤格 */
.pp-steps { display: flex; align-items: center; gap: 4px; }
.pp-step {
  display: inline-flex;
  align-items: flex-start;
  gap: 4px;
  min-width: 0;
  flex: 1 1 0;
  font-size: 11.5px;
  color: var(--text-3);
  transition: color .2s;
}
/* 步骤主体：名称 + 耗时 + 耗时条纵向排列，保证 7 列也不会互相挤 */
.pp-step-body { min-width: 0; flex: 1 1 auto; }
.pp-step-line { display: flex; align-items: center; gap: 4px; min-width: 0; }
.pp-name { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
/* 每步耗时：小号等宽数字，弱于步骤名 */
.pp-dur {
  font-style: normal;
  font-size: 10px;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
  flex: 0 0 auto;
}
/* 耗时比例条：宽度相对最慢一步，一眼看出瓶颈 */
.pp-mini {
  display: block;
  height: 2px;
  margin-top: 2px;
  background: var(--border);
  border-radius: 1px;
  overflow: hidden;
}
.pp-mini i {
  display: block;
  height: 100%;
  background: var(--primary);
  opacity: .6;
  border-radius: 1px;
  transition: width .3s ease-out;
}
.pp-dot {
  width: 6px; height: 6px; border-radius: 50%;
  background: var(--border); flex: 0 0 auto;
}
.pp-step.done { color: var(--text-2); }
.pp-step.done .pp-dot { background: var(--primary); opacity: .55; }
.pp-step.cur { color: var(--primary-strong); font-weight: 600; }
.pp-step.cur .pp-dot {
  background: var(--primary);
  animation: ppdot 1.2s ease-in-out infinite;
}
@keyframes ppdot {
  0%,100% { box-shadow: 0 0 0 3px rgba(31,111,235,.16); }
  50%     { box-shadow: 0 0 0 6px rgba(31,111,235,.05); }
}
.pp-note { font-style: normal; color: var(--text-3); font-weight: 400; white-space: nowrap; }

/* 两条子管道 */
.pp-lanes {
  display: grid;
  grid-template-columns: 1fr 1.25fr;
  gap: 8px;
  margin-top: 8px;
}
.pp-lane {
  border: 1px dashed var(--border);
  border-radius: 7px;
  padding: 6px 8px;
  background: transparent;
  transition: border-color .2s, background .2s;
  min-width: 0;
}
/* 当前车道：实线 + 淡底，用户一眼看出现在卡在哪段 */
.pp-lane.on {
  border-style: solid;
  border-color: var(--primary);
  background: rgba(31, 111, 235, .05);
}
.pp-lane-h { display: flex; align-items: center; gap: 6px; font-size: 11.5px; }
.pp-lane-t { font-weight: 600; color: var(--text-2); }
/* 车道累计耗时：小号数字，放在标题与徽标之间 */
.pp-t { font-size: 10.5px; color: var(--text-3); font-variant-numeric: tabular-nums; }
.pp-badge {
  font-size: 10.5px; padding: 0 6px; border-radius: 8px;
  background: var(--surface-1); color: var(--text-3); border: 1px solid var(--border);
}
.pp-badge.ok { color: #16a34a; border-color: rgba(22,163,74,.35); }
.pp-badge.warn { color: #b45309; border-color: rgba(180,83,9,.35); }
.pp-lane-b { font-size: 11.5px; color: var(--text-2); margin-top: 3px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.pp-lane-sub { font-size: 11px; color: var(--text-3); margin-top: 2px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

/* 五颗粒子 */
.pp-pills { display: flex; gap: 4px; margin-top: 4px; flex-wrap: wrap; }
.pp-pill {
  font-size: 10.5px; padding: 0 6px; border-radius: 8px;
  background: var(--surface-1); color: var(--text-3); border: 1px solid var(--border);
}
.pp-pill.done { color: var(--text-2); border-color: rgba(31,111,235,.35); }
.pp-pill.cur {
  color: #fff; background: var(--primary); border-color: var(--primary);
  animation: pppulse 1.2s ease-in-out infinite;
}
/* 药丸里的节点耗时：半透明小字，不抢"节点名"的注意力 */
.pp-pill em {
  font-style: normal;
  font-size: 9.5px;
  opacity: .75;
  font-variant-numeric: tabular-nums;
}
@keyframes pppulse { 0%,100% { opacity: 1; } 50% { opacity: .65; } }

.pp-foot { font-size: 11px; color: var(--text-3); margin-top: 6px; }
</style>
