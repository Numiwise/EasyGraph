<!--
  ============================================================================
  ProgressSteps.vue —— 问答管道面板（紧凑版 + 可折叠）
  ============================================================================
  为什么改版：
    旧版把"总管道 7 步 + 两条子管道 + 每步耗时条"一次性全铺开，
    放在对话区左侧时既占地又难读，窗口一窄还会把内容挤到看不见。
    新版收成三层，并把详解放进可折叠区：
      ① 头部：标题 + 当前阶段 + 计时 + 「详情 / 收起」按钮
      ② 进度条 + 7 个步骤胶囊（胶囊内嵌"耗时比例条"，一眼看出瓶颈）
      ③ 折叠区：LightRAG 召回车 + AI 子管道五节点（默认在等待时展开，
         回答结束后自动收起，把空间让给右侧证据子图）

  数据来源（与后端帧协议一致）：
    - events  : stage 帧历史（含 source: java / lightrag / llm-service）
    - lightrag: GET /api/pipeline/lightrag 的结果（LightRAG 自己的抽取管道状态）
    - elapsed : 父组件每秒累加的等待秒数
  出错后果：
    events 为空时退化成"纯步骤条"；lightrag 为 null 时引擎徽标显示"未探测"，
    任何字段缺失都不影响其它部分渲染。
  ============================================================================ -->
<template>
  <!-- show 用 v-show：保留 DOM，避免每次流式开始都重建组件 -->
  <div class="pp" v-show="show" :class="{ busy: loading, open }">
    <!-- ① 头部：一行说清"现在在哪一步、等了多久、能不能展开" -->
    <div class="pp-head">
      <!-- 标题：固定文案，不随阶段变化，避免用户视线跳动 -->
      <span class="pp-title">管道</span>
      <!-- 当前阶段：后端 stage 帧的 label + note（如"主题过滤 · chunk 20→20"） -->
      <span class="pp-cur" v-if="currentLabel" :title="currentLabel">{{ currentLabel }}</span>
      <!-- 占位：把计时和按钮推到最右 -->
      <span class="pp-spacer"></span>
      <!-- 运行中显示"已等 Ns"，结束后显示总耗时 -->
      <span class="pp-elapsed" v-if="loading">已等 {{ elapsed }}s</span>
      <!-- 结束后常驻总耗时，方便回看这次问答到底慢在哪 -->
      <span class="pp-total" v-else-if="totalMs > 0">总耗时 {{ fmtMs(totalMs) }}</span>
      <!-- 折叠开关：默认等待时展开、结束后收起，用户也可随时手动切换 -->
      <button class="pp-toggle" type="button" @click="open = !open">
        {{ open ? '收起' : '详情' }}
      </button>
    </div>

    <!-- ②-1 总进度条：按步骤数均分，只做粗略提示，细节看下面的胶囊 -->
    <div class="ppbar">
      <span class="ppfill" :style="{ width: pct + '%' }"></span>
    </div>

    <!-- ②-2 步骤胶囊：窄栏时自动换行，每个胶囊自带"耗时比例条" -->
    <div class="pp-chips">
      <!-- 逐个渲染 7 个步骤：done=已走过，cur=正在跑 -->
      <span v-for="(s, i) in steps" :key="i" class="pp-chip"
            :class="{ done: i < active, cur: i === active }">
        <!-- 耗时比例条：宽度相对最慢的一步，作为胶囊底色贴在左侧 -->
        <em class="pp-chip-bar" :style="{ width: pctOf(i) + '%' }"></em>
        <!-- 步骤名 -->
        <span class="pp-chip-t">{{ s }}</span>
        <!-- 该步耗时：没有数据（还没走到）时不渲染，避免一排 0ms -->
        <em class="pp-chip-d" v-if="stepMs[i] > 0">{{ fmtMs(stepMs[i]) }}</em>
      </span>
    </div>

    <!-- ③ 折叠区：两条子管道的细节，只在这里出现，收起后完全不占高度 -->
    <div class="pp-more" v-show="open">
      <!-- LightRAG 车道：召回量 + 引擎忙闲 -->
      <div class="pp-lane" :class="{ on: laneActive('lightrag') }">
        <!-- 车道名 -->
        <span class="pp-lane-t">LightRAG</span>
        <!-- 引擎徽标：忙/闲/不可达，解释"为什么这一步慢" -->
        <span class="pp-badge" :class="lightragBusy ? 'warn' : 'ok'">{{ lightragBadge }}</span>
        <!-- 召回说明：鼠标悬停可看完整抽取任务名与进度 -->
        <span class="pp-lane-b" :title="lightragJob || lightragNote">{{ lightragNote || '等待召回…' }}</span>
        <!-- 车道累计耗时 -->
        <span class="pp-t" v-if="laneMs.lightrag > 0">{{ fmtMs(laneMs.lightrag) }}</span>
      </div>

      <!-- AI 子管道车道：过滤 → 合并 → 重排 → 拼词 → 生成 -->
      <div class="pp-lane" :class="{ on: laneActive('llm-service') }">
        <!-- 车道名 -->
        <span class="pp-lane-t">AI</span>
        <!-- 五颗节点药丸：出现过即 done，最后一个出现的为 cur -->
        <span class="pp-pills">
          <span v-for="p in subPills" :key="p.key" class="pp-pill"
                :class="{ done: p.done, cur: p.cur }"
                :title="subMs[p.key] ? '本节点耗时 ' + fmtMs(subMs[p.key]) : ''">
            {{ p.label }}<em v-if="subMs[p.key]"> {{ fmtMs(subMs[p.key]) }}</em>
          </span>
        </span>
        <!-- 车道累计耗时 -->
        <span class="pp-t" v-if="laneMs['llm-service'] > 0">{{ fmtMs(laneMs['llm-service']) }}</span>
      </div>

      <!-- 安抚文案：只在运行中显示，告诉用户"在做什么、为什么值得等" -->
      <div class="pp-foot" v-if="loading">{{ hintText }}</div>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * Props / 计算逻辑
 * ============================================================ */
// computed：派生状态；ref：折叠开关；watch：等待开始/结束时自动展开/收起
import { computed, ref, watch } from 'vue';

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

/* 折叠开关：等待时自动展开（用户关心进度），回答结束后自动收起（把空间还给证据子图）。
   手动点过之后不会被自动逻辑覆盖——watch 只在 loading 变化的那一瞬间生效。 */
const open = ref(true);
// 监听 loading 的翻转：true=开始提问，false=本轮结束
watch(() => props.loading, (v) => {
  // 运行中展开看进度；结束后收起，右侧子图拿回高度
  open.value = v;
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

// 最近一条 LightRAG 车道的备注（召回量）
const lightragNote = computed(() => {
  for (let k = props.events.length - 1; k >= 0; k--) {
    const e = props.events[k];
    if (e.source === 'lightrag' && e.note) return e.note;
  }
  return '';
});

// LightRAG 引擎徽标：busy=true 说明它在跑"抽取任务"（与本次问答并发时能看到）
// 文案特意写"抽取"：问答召回是同步请求，不会让引擎进入 busy 状态，
// 只写"空闲"会让用户误以为召回没发生
const lightragBusy = computed(() => !!(props.lightrag && props.lightrag.busy));
const lightragBadge = computed(() => {
  if (!props.lightrag) return '未探测';
  if (props.lightrag.error) return '不可达';
  return lightragBusy.value ? '抽取忙' : '抽取闲';
});
// 抽取任务描述：job_name + 进度（有才显示，收进 title 不占版面）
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
/* 面板外壳：紧凑，宽度由父容器决定（右侧栏 / 左侧对话区都能自适应） */
.pp {
  padding: 7px 10px 8px;
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: 8px;
  /* 折叠区最高 150px：展开后内容再多也只在内部滚动，不会把证据子图挤没 */
  display: flex;
  flex-direction: column;
  min-width: 0;
}
/* 运行中：左侧加一条呼吸色带，暗示"活着" */
.pp.busy { box-shadow: inset 3px 0 0 var(--primary); }

/* 头部：单行，超出部分省略，绝不换行撑高面板 */
.pp-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  min-width: 0;
}
.pp-title { font-weight: 600; color: var(--text-1); flex: 0 0 auto; }
/* 当前阶段：占剩余宽度，过长省略（完整文案在 title 里） */
.pp-cur {
  color: var(--primary-strong);
  flex: 1 1 auto;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.pp-spacer { flex: 0 0 auto; }
/* 已等秒数：暖色胶囊，比正文更醒目但不刺眼 */
.pp-elapsed {
  font-variant-numeric: tabular-nums;
  color: #b8860b;
  background: rgba(255, 210, 87, .14);
  padding: 0 6px;
  border-radius: 8px;
  flex: 0 0 auto;
}
/* 总耗时：中性色，回答结束后常驻 */
.pp-total { color: var(--text-2); font-variant-numeric: tabular-nums; flex: 0 0 auto; }
/* 折叠按钮：无边框小按钮，弱化到与正文同层 */
.pp-toggle {
  flex: 0 0 auto;
  border: 0;
  background: transparent;
  color: var(--text-3);
  font-size: 11.5px;
  cursor: pointer;
  padding: 0 2px;
  border-radius: 4px;
}
.pp-toggle:hover { color: var(--primary-strong); background: rgba(31, 111, 235, .08); }

/* 总进度条 */
.ppbar {
  position: relative;
  height: 3px;
  border-radius: 2px;
  background: var(--border);
  overflow: hidden;
  margin: 6px 0 6px;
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

/* 步骤胶囊：流式排布，窄栏自动换行到第二行 */
.pp-chips { display: flex; flex-wrap: wrap; gap: 4px; }
.pp-chip {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 1px 6px;
  border-radius: 7px;
  border: 1px solid var(--border);
  background: var(--surface-1);
  color: var(--text-3);
  font-size: 11px;
  line-height: 16px;
  overflow: hidden;
  transition: color .2s, border-color .2s;
}
/* 耗时比例条：贴在胶囊底部的淡色填充，宽度相对最慢一步 */
.pp-chip-bar {
  position: absolute;
  left: 0; bottom: 0;
  height: 2px;
  background: var(--primary);
  opacity: .45;
  transition: width .3s ease-out;
}
/* 已走过：文字变深、边框染蓝 */
.pp-chip.done { color: var(--text-2); border-color: rgba(31, 111, 235, .28); }
/* 进行中：实心高亮 + 呼吸动画，视线一眼锁定 */
.pp-chip.cur {
  color: #fff;
  background: var(--primary);
  border-color: var(--primary);
  font-weight: 600;
  animation: pppulse 1.2s ease-in-out infinite;
}
/* 胶囊内耗时数字：更小更淡，不抢步骤名 */
.pp-chip-d {
  font-style: normal;
  font-size: 9.5px;
  opacity: .75;
  font-variant-numeric: tabular-nums;
}
@keyframes pppulse { 0%,100% { opacity: 1; } 50% { opacity: .72; } }

/* 折叠区：内部可滚动，整体高度上限避免挤占证据子图 */
.pp-more {
  margin-top: 6px;
  padding-top: 6px;
  border-top: 1px dashed var(--border);
  max-height: 150px;
  overflow-y: auto;
}

/* 单条车道：一行放完（名称 / 徽标 / 说明 / 耗时），说明过长省略 */
.pp-lane {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 11px;
  min-width: 0;
  padding: 2px 4px;
  border-radius: 5px;
  transition: background .2s;
}
/* 当前车道：淡底高亮，用户一眼看出现在卡在哪段 */
.pp-lane.on { background: rgba(31, 111, 235, .07); }
.pp-lane-t { font-weight: 600; color: var(--text-2); flex: 0 0 auto; }
/* 车道说明：占剩余宽度，超出省略（完整内容在 title） */
.pp-lane-b {
  flex: 1 1 auto;
  min-width: 0;
  color: var(--text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
/* 徽标：忙/闲/不可达 */
.pp-badge {
  flex: 0 0 auto;
  font-size: 10px;
  padding: 0 5px;
  border-radius: 7px;
  background: var(--surface-1);
  color: var(--text-3);
  border: 1px solid var(--border);
}
.pp-badge.ok { color: #16a34a; border-color: rgba(22,163,74,.35); }
.pp-badge.warn { color: #b45309; border-color: rgba(180,83,9,.35); }
/* 车道累计耗时 */
.pp-t { flex: 0 0 auto; font-size: 10px; color: var(--text-3); font-variant-numeric: tabular-nums; }

/* 五颗节点药丸：允许换行，窄栏也不会溢出 */
.pp-pills { display: flex; flex-wrap: wrap; gap: 3px; flex: 1 1 auto; min-width: 0; }
.pp-pill {
  font-size: 10px;
  padding: 0 5px;
  border-radius: 7px;
  background: var(--surface-1);
  color: var(--text-3);
  border: 1px solid var(--border);
  line-height: 15px;
}
.pp-pill.done { color: var(--text-2); border-color: rgba(31,111,235,.35); }
.pp-pill.cur {
  color: #fff; background: var(--primary); border-color: var(--primary);
  animation: pppulse 1.2s ease-in-out infinite;
}
/* 药丸里的节点耗时：半透明小字，不抢"节点名"的注意力 */
.pp-pill em {
  font-style: normal;
  font-size: 9px;
  opacity: .75;
  font-variant-numeric: tabular-nums;
}

/* 安抚文案 */
.pp-foot { font-size: 10.5px; color: var(--text-3); margin-top: 4px; }
</style>
