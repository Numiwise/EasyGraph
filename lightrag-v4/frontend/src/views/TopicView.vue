<!--
  ============================================================================
  TopicView.vue —— V4 主题详情页（V2 风格）
  ============================================================================
  路由：/topic/:id（router 里 props: true）

  视觉（用户要求："首页、主题页整体布局设计风格统一，以 topic 页 V2 的美术为准"）：
    - 顶部 HeroPanel 组件（大标题 + CTA + 4 个可点数字块 + 快速开始）
    - 总图谱横卡 + 子图网格都用 TopicCard 组件（深紫渐变卡）
    - 数字块可点击 → 进洞察页（实体/关系/文档/块 列表）
  ============================================================================
-->
<template>
  <div class="topic-page" v-if="topic">
    <!--
      顶部 Hero：复用 HeroPanel 组件
      - stats 的 4 个数字块（实体/关系/子图/文档）都可点 → 进洞察页
      - CTA：向 AI 提问
    -->
    <HeroPanel
      :title="topic.title || topic.id"
      :subtitle="topic.description || '浏览本专题的关系网络 · 向 AI 提问 · 答案溯源'"
      :stats="heroStats"
      :steps="heroSteps"
      @statClick="onHeroStat">
      <template #actions>
        <el-button type="primary" round @click="goQuery">向 AI 提问<span class="cta-arrow">→</span></el-button>
        <span class="ctahint">输入问题 → 基于本专题图谱回答 → 引用可点开</span>
      </template>
    </HeroPanel>

    <!-- 卡片区：总图谱横卡 + 子图网格（都用 TopicCard 组件） -->
    <div class="cards">
      <!-- 总图谱横卡（featured 变体：整行宽） -->
      <TopicCard
        variant="featured"
        :title="topic.title || '总图谱'"
        :desc="topic.description || '全部内容合在一起的大图，人物、地点、故事都连起来了'"
        badge="总"
        accent="#ffd257"
        :stats="totalStats"
        :show-docs-btn="true"
        go-text="进入图谱"
        @select="enterTotal"
        @docs="goDocsOfTopic"
        @stat="s => onCardStat(s, '')" />

      <!-- 子图网格标题 + 卡片 -->
      <div ref="subGridRef" class="sub-title">专题子图<span>点选查看详情；每个子图可单独进入图谱或看文档</span></div>
      <div class="sub-grid" :class="'c' + subCols">
        <!-- 每个 sub_topic 一张 TopicCard（normal 变体）；统计胶囊带 key 可点 -->
        <TopicCard
          v-for="m in subCards" :key="m.id"
          variant="normal"
          :title="m.name"
          :desc="m.desc"
          :badge="m.badge"
          :accent="m.color"
          :stats="subCardStats(m)"
          :show-docs-btn="true"
          go-text="进入图谱"
          @select="enter(m)"
          @docs="goDocsOfSub(m)"
          @stat="s => onCardStat(s, m.id)" />
      </div>

      <!-- 底部操作按钮组 -->
      <div class="home-actions">
        <el-button size="large" round @click="goUpload">📤 上传文档</el-button>
        <el-button size="large" round type="primary" @click="goNew">➕ 创建新主题</el-button>
        <el-button size="large" round @click="goDocsOfTopic">📁 文档管理</el-button>
        <el-button size="large" round @click="goHome">‹ 返回首页</el-button>
      </div>
    </div>
  </div>

  <!-- 加载中占位 -->
  <div v-else class="loading">加载中…</div>
</template>

<script setup>
/* ============================================================================
 * Imports
 * ============================================================================ */
import { ref, computed, onMounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
// 共享组件：HeroPanel（顶部 hero）+ TopicCard（卡片）
import HeroPanel from '../components/HeroPanel.vue';
import TopicCard from '../components/TopicCard.vue';

const router = useRouter();
const route = useRoute();

/* ============================================================================
 * 数据状态
 * ============================================================================
 * topic —— 主题详情（id / title / description / ...）
 * stats —— 主题统计（totalEntities / totalRelations / totalDocs / subTopics[]）
 * subs  —— 子主题列表（[{ id, name, neo4jLabel, description }]）
 * ============================================================================ */
const topic = ref(null);
const stats = ref(null);
const subs = ref([]);

/* ============================================================================
 * 派生
 * ============================================================================
 * topicId —— URL 中的 :id
 * subCards —— 把 subs 映射成 TopicCard 的 props（含颜色 + 统计）
 * subCols  —— 子图网格列数（按数量决定）
 * ============================================================================ */
const topicId = computed(() => route.params.id);

/* Hero 数字块（4 个；key 决定点击去向：实体/关系/文档 → 洞察页对应 tab；
   子图 → 不跳转，只滚动聚焦到下方子图区） */
const heroStats = computed(() => [
  { value: stats.value?.totalEntities || 0, label: '实体', key: 'entities' },
  { value: stats.value?.totalRelations || 0, label: '关系', key: 'relations' },
  { value: subCards.value.length,            label: '子图', key: 'subs' },
  { value: stats.value?.totalDocs || 0,      label: '文档', key: 'docs' }
]);
/* Hero 快速开始步骤 */
const heroSteps = [
  { text: '选择子图', note: '浏览本专题实体' },
  { text: '问 AI', note: '输入问题，AI 基于图谱回答' },
  { text: '查看引用', note: '点开即可溯源' }
];
/* 子图区 DOM 引用（"子图"数字块点击时滚动聚焦到这里） */
const subGridRef = ref(null);

const subCards = computed(() => {
  return subs.value.map(s => {
    // 取配色（按 ws 前两位号 00..06）
    const c = colorFor(s.neo4jLabel);
    // 从 stats.subTopics 数组里查这个子图的统计
    const subStats = (stats.value?.subTopics || []).find(x => x.id === s.id) || {};
    return {
      id: s.id,
      name: s.name,
      desc: s.description || '',
      neo4jLabel: s.neo4jLabel,
      color: c.color,
      badge: c.badge,
      entities: subStats.entities || 0,
      relations: subStats.relations || 0
    };
  });
});

/* 总图横卡的统计（带 key 的可点：跳洞察页对应 tab；范围=主题总图） */
const totalStats = computed(() => [
  { value: stats.value?.totalEntities || 0, label: '实体', key: 'entities' },
  { value: stats.value?.totalRelations || 0, label: '关系', key: 'relations' },
  { value: stats.value?.totalDocs || 0,      label: '文档', key: 'docs' }
]);

/**
 * subCardStats —— 子图卡的统计胶囊（带 key 可点）。
 * 点"实体/关系"→ 跳洞察页对应 tab，范围锁定该子图（subTopicId 由 onCardStat 带上）。
 */
function subCardStats(m) {
  return [
    { value: m.entities,   label: '实体', key: 'entities' },
    { value: m.relations,  label: '关系', key: 'relations' }
  ];
}

/* 动态列数：按子图数量决定（V2.3 同款逻辑） */
const subCols = computed(() => {
  const n = subCards.value.length;
  if (n <= 1) return 1;
  if (n === 2 || n === 4) return 2;
  if (n === 3 || n === 6 || n === 9) return 3;
  let best = 2;
  for (let c = 4; c >= 2; c--) {
    const rows = Math.ceil(n / c);
    if (c * (rows - 1) >= n - 1) best = c;
  }
  return best;
});

/* ============================================================================
 * 配色字典（V2.3 同款）
 * ============================================================================
 * 00=总图金色 01=人物蓝 02=地点绿 03=品种粉 04=历史紫 05=岭南橙 06=产业青
 * ============================================================================ */
const SUB_COLOR = {
    '00': { gradient: 'linear-gradient(150deg, #4a3873 0%, #2c3e6b 45%, #1f6feb 100%)', color: '#ffd257', badge: '总' },
    '01': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#4fa3ff', badge: '人' },
    '02': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#3ecf6a', badge: '路' },
    '03': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#ff7eb6', badge: '荔' },
    '04': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#b28dff', badge: '史' },
    '05': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#ff9f43', badge: '岭' },
    '06': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#4dd0c4', badge: '产' }
};
function colorFor(neo4jLabel) {
    // 取 "g01_xxx" 的两位号
    const m = String(neo4jLabel || '').match(/^g(\d{2})_/);
    return SUB_COLOR[m ? m[1] : '01'] || SUB_COLOR['01'];
}

/* ============================================================================
 * 数据加载（2 个并发拉）
 * ============================================================================ */
async function loadTopic() {
    try {
        const r = await fetch(`/api/topics/${encodeURIComponent(topicId.value)}`);
        const j = await r.json();
        if (j.ok) topic.value = j.topic;
    } catch {}
}
async function loadSubs() {
    try {
        const r = await fetch(`/api/topics/${encodeURIComponent(topicId.value)}/sub_topics`);
        const j = await r.json();
        if (j.ok) subs.value = j.sub_topics || [];
    } catch {}
}
async function loadStats() {
    try {
        const r = await fetch(`/api/topics/${encodeURIComponent(topicId.value)}/stats`);
        const j = await r.json();
        if (j.ok) stats.value = j;
    } catch {}
}

/* ============================================================================
 * 行为
 * ============================================================================
 * enter(sub) / enterTotal() —— 点击子图卡 / 总图谱卡 → 跳 GraphView
 * goQuery() —— 跳 QueryView（带 ws 参数，V2.3 路由兼容）
 * goInsights() —— 点 Hero 数字块 → 进洞察页（实体/关系/文档/块 列表）
 * goDocsOfTopic / goDocsOfSub —— 卡片上的"文档管理"按钮
 * ============================================================================ */
/**
 * 页面级跳转统一新开页签（用户明确要求：所有页面跳转开新页签）
 */
function openTab(path) {
    window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}
function enter(sub) {
    // V2.3 路由：/graph/<ws>，ws 就是 neo4jLabel；带上 topicId+subTopicId 让问答页能反查归属
    openTab('/graph/' + encodeURIComponent(sub.neo4jLabel));
}
function enterTotal() {
    // 总图卡：进总图谱（问答页默认该主题总图）
    openTab('/graph/g00_master_all?topicId=' + encodeURIComponent(topicId.value));
}
function goQuery() {
    // 进问答页：默认当前主题的总图（问答页内可随时切换主题/子图）
    openTab('/query?topicId=' + encodeURIComponent(topicId.value) + '&ws=g00_master_all');
}
/* Hero 数字块点击分发（用户要求：实体/关系/文档 → 洞察页对应 tab；
   "子图"不跳转，只滚动聚焦到下方子图网格） */
function onHeroStat(s) {
  if (!s || !s.key) return;
  if (s.key === 'subs') {
    // 滚动到子图区（scrollIntoView 平滑滚动 + 稍微上移一点留白）
    if (subGridRef.value) {
      subGridRef.value.scrollIntoView({ behavior: 'smooth', block: 'start' });
    }
    return;
  }
  // 实体 / 关系 / 文档 → 洞察页对应 tab（范围 = 主题总图）
  goInsightsTab(s.key, '');
}
/* 总图 / 子图卡上的统计胶囊点击：跳洞察页对应 tab；
   subId 非空时范围锁定该子图（子图卡传入其 id） */
function onCardStat(s, subId) {
  if (!s || !s.key) return;
  goInsightsTab(s.key, subId || '');
}
/* 洞察页跳转（带 tab 与范围参数） */
function goInsightsTab(tab, subId) {
  const params = new URLSearchParams();
  params.set('tab', tab);
  if (subId) params.set('subTopicId', subId);
  openTab('/topic/' + encodeURIComponent(topicId.value) + '/insights?' + params.toString());
}
function goUpload() {
    openTab('/topic/' + encodeURIComponent(topicId.value) + '?tab=upload');
}
function goNew() {
    openTab('/topic/new');
}
function goHome() {
    // "返回"按钮语义，原地跳
    router.push('/');
}

/**
 * 文档管理按钮（总图卡上点）：
 *   跳文档管理页并预选当前主题；不预选子主题（=主题总图范围）
 */
function goDocsOfTopic() {
    openTab('/doc?topicId=' + encodeURIComponent(topicId.value));
}
/**
 * 文档管理按钮（子图卡上点）：
 *   跳文档管理页并预选主题 + 当前子主题
 */
function goDocsOfSub(m) {
    openTab('/doc?topicId=' + encodeURIComponent(topicId.value)
        + '&subTopicId=' + encodeURIComponent(m.id));
}

/* ============================================================================
 * 生命周期
 * ============================================================================ */
onMounted(() => {
    loadTopic();
    loadSubs();
    loadStats();
});

// 接收 URL ?focusSub=1 自动滚动到下方子图区（首页"子图"统计按钮跳进来触发）
onMounted(() => {
  setTimeout(() => {
    try {
      const usp = new URLSearchParams(window.location.search || window.location.hash.split('?')[1] || '');
      if (usp.get('focusSub') && subGridRef.value) {
        subGridRef.value.scrollIntoView({ behavior: 'smooth', block: 'start' });
      }
    } catch (_) {}
  }, 200);
});
</script>

<style scoped>
/* ============ 页面根容器（V2 三层渐变背景） ============ */
.topic-page {
    width: 100%;
    height: 100%;
    /* 用户反馈："右边没滚条可以向下找"。改为可滚动：
       6 个子图卡两行放得下（不滚）；内容更多时自动出滚动条。 */
    overflow: auto;
    background:
        radial-gradient(1200px 600px at 50% -6%, #c9dcf2 0%, rgba(201, 220, 242, 0) 68%),
        radial-gradient(900px 680px at 100% 104%, #c9e2d3 0%, rgba(201, 226, 211, 0) 62%),
        radial-gradient(840px 560px at 0% 102%, #dccdf0 0%, rgba(220, 205, 240, 0) 60%),
        linear-gradient(135deg, #e6edf7 0%, #e4e2f3 48%, #ece5f0 100%);
}
.topic-page .loading {
    padding: 80px 20px;
    text-align: center;
    color: #888;
}

/* ============ 卡片区（居中 + 最大宽） ============ */
.cards {
    max-width: 1280px;
    margin: 0 auto;
    padding: 4px 28px 28px;
    display: flex;
    flex-direction: column;
    gap: 14px;
}

/* "专题子图"小标题：左侧渐变竖条 + 标题 + 灰色副标 */
.sub-title {
    display: flex; align-items: baseline; gap: 10px;
    font-size: 14px; font-weight: 800;
    color: #0f1a2a;
    letter-spacing: .5px; padding-left: 6px; margin-top: 4px;
}
.sub-title span { font-size: 12px; font-weight: 500; color: #6b7a8f; }
.sub-title::before {
    content: ''; display: inline-block;
    width: 4px; height: 14px; border-radius: 2px;
    background: linear-gradient(180deg, #1f6feb, #9333ea);
    align-self: center;
}

/* 子图网格：动态列数 */
.sub-grid { display: grid; gap: 12px; margin: 0; }
.sub-grid.c1 { grid-template-columns: repeat(1, minmax(0, 1fr)); }
.sub-grid.c2 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.sub-grid.c3 { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.sub-grid.c4 { grid-template-columns: repeat(4, minmax(0, 1fr)); }
@media (max-width: 720px) {
    .sub-grid.c3, .sub-grid.c4 { grid-template-columns: repeat(2, 1fr); }
}

/* ============ 底部操作按钮组 ============ */
.home-actions {
    display: flex;
    justify-content: center;
    gap: 14px;
    flex-wrap: wrap;
    margin: 18px auto 0;
    max-width: 1280px;
    padding: 0 28px;
}
.home-actions :deep(.el-button) {
    box-shadow: 0 6px 14px rgba(28, 39, 66, .10);
    font-weight: 700;
    letter-spacing: .5px;
}

/* CTA 按钮的箭头 hover 右移 */
.cta-arrow { display: inline-block; margin-left: 6px; transition: transform .2s; }
.el-button:hover .cta-arrow { transform: translateX(4px); }
</style>
