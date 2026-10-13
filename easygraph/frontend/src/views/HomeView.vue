<!--
  ============================================================================
  HomeView.vue —— EasyGraph 首页（主题卡片墙）
  ============================================================================
  路由：/
  视觉（用户要求）：与主题详情页（TopicView）完全统一 —— 都用 V2 的美术：
    - 三层径向渐变背景
    - 顶部 HeroPanel（大标题 + CTA + 数字块 + 快速开始）
    - 主题卡 = TopicCard 组件（深紫渐变 + 左侧光条 + 右上徽标 + 底部统计）
  数据来源：
    - /api/topics                  主题列表
    - /api/topics/{id}/stats       单主题统计（含 subTopics 数组；文档数已修）
  ============================================================================
-->
<template>
  <div class="home">
    <!-- 顶部 Hero：复用 HeroPanel 组件（与主题页同款） -->
    <HeroPanel
      title="EasyGraph · 知识图谱问答"
      subtitle="多主题知识图谱平台 · 浏览关系网络 · 向 AI 提问 · 答案溯源到原文"
      hint="选主题 → 看图谱 → 问 AI → 引用可点开溯源"
      :stats="heroStats"
      :steps="heroSteps"
      @statClick="onStatClick">
      <!-- CTA 按钮区（插槽） -->
      <template #actions>
        <el-button type="primary" round @click="goNew">➕ 创建新主题</el-button>
        <el-button round @click="goDoc">📁 文档管理</el-button>
        <el-button round @click="goQuery">向 AI 提问 →</el-button>
      </template>
    </HeroPanel>

    <!-- 主题卡片区 -->
    <div class="cards">
      <!-- 小标题：主题卡片（点选查看详情） -->
      <div class="sub-title">主题卡片<span>点击卡片进入主题，或用「文档管理」直达该主题的文档</span></div>

      <!-- 加载 / 空态 -->
      <div v-if="loading" class="empty">加载中…</div>
      <div v-else-if="topics.length === 0" class="empty">
        <div class="empty-icon">🪴</div>
        <div class="empty-text">还没有主题</div>
        <el-button type="primary" round @click="goNew">创建第一个主题</el-button>
      </div>

      <!-- 卡片网格：宽度自适应（放得下 3 列否则 2 列） -->
      <div v-else class="card-grid">
        <!-- 已存在的主题卡（TopicCard 组件） -->
        <TopicCard
          v-for="t in topics" :key="t.id"
          variant="normal"
          :title="t.title"
          :desc="t.description"
          :badge="badgeFor(t.id)"
          :accent="colorFor(t.id)"
          :stats="cardStats(t)"
          :show-docs-btn="true"
          go-text="进入主题"
          @select="enter(t.id)"
          @docs="goDocsOf(t)"
          @stat="onCardStat" />

        <!-- "创建新主题"占位卡（同一组件的 ghost 变体） -->
        <TopicCard
          variant="normal" ghost
          title="创建新主题"
          desc="开始一个全新的知识图谱方向，自动拆分子主题，让 AI 帮你规划"
          badge="+"
          accent="#8b5cf6"
          :stats="[]"
          go-text="立即创建"
          @select="goNew" />
      </div>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * 导入区
 * ============================================================ */
// Vue 组合式 API
import { ref, computed, onMounted } from 'vue';
// 主题 API（列主题）
import { listTopics } from '../composables/useTopics.js';
// 共享组件：HeroPanel（顶部 hero）+ TopicCard（主题卡）
import HeroPanel from '../components/HeroPanel.vue';
import TopicCard from '../components/TopicCard.vue';

/* ============================================================
 * 响应式状态
 * ============================================================ */
const loading = ref(true);
// 主题列表（ enrich 过：带 subTopicCount / fileCount / convCount）
const topics = ref([]);
// Hero 数字块（主题 / 子图 / 文档 三个总数）
const displayTopics = ref(0);
const displaySubs = ref(0);
const displayFiles = ref(0);
const displayConvs = ref(0);   // 历史会话总数

/* ============================================================
 * Hero 数据（计算属性：数字块 + 快速开始步骤）
 * ============================================================ */
const heroStats = computed(() => [
  { value: displayTopics.value, label: '主题', key: 'topics' },
  { value: displaySubs.value,   label: '子图', key: 'subs' },
  { value: displayFiles.value,  label: '文档', key: 'files' },
  { value: displayConvs.value,  label: '会话', key: 'convs' }
]);
/*
 * 首页快速开始步骤 —— 用户最新要求"看图谱，问 AI 拆成两步"
 * 之前是 3 步合并"看图谱+问 AI"，现在 4 步细分
 */
const heroSteps = [
  { text: '创建主题', note: '描述你想做的知识图谱方向' },
  { text: '上传文档', note: '子主题会自动归属' },
  { text: '看图谱', note: '点击主题卡进入图谱视图' },
  { text: '问 AI', note: '基于图谱回答 · 引用可点开溯源' }
];

/* ============================================================
 * 主题卡配色 / 徽标（按 id 哈希取色，8 色轮转）
 * ------------------------------------------------------------
 * PALETTE：与主题页子图卡同一批金色/彩色系
 * BADGE_FALLBACK：徽标单字（总/人/路/荔/史/岭/产/文）
 * ============================================================ */
const PALETTE = ['#ffd257', '#4fa3ff', '#3ecf6a', '#ff7eb6', '#b28dff', '#ff9f43', '#4dd0c4', '#e57373'];
const BADGE_FALLBACK = ['总', '人', '路', '荔', '史', '岭', '产', '文'];
function hashOf(id) {
  return String(id || '').split('').reduce((a, c) => a + c.charCodeAt(0), 0);
}
function colorFor(id) { return PALETTE[hashOf(id) % PALETTE.length]; }
function badgeFor(id) { return BADGE_FALLBACK[hashOf(id) % BADGE_FALLBACK.length]; }

/* 卡片统计胶囊：子图 / 文档 / 会话 / 实体 / 关系（五个数字全部可点击跳转）
   用户最新要求："实体/关系做成按钮跳洞察页" + "会话/文档/子图"也支持跳转
   各 key：
     subs   → 该主题主题页（滚动聚焦子图区）
     docs   → 文档管理（预选该主题）
     convs  → 问答页（带 topicId）
     ents   → 洞察页实体 tab
     rels   → 洞察页关系 tab
*/
function cardStats(t) {
  return [
    { value: t.subTopicCount || 0, label: '子图', key: 'subs',  tId: t.id },
    { value: t.fileCount || 0,     label: '文档', key: 'docs',  tId: t.id },
    { value: t.convCount || 0,     label: '会话', key: 'convs', tId: t.id },
    { value: t.entityCount || 0,   label: '实体', key: 'ents',  tId: t.id },
    { value: t.relationCount || 0, label: '关系', key: 'rels',  tId: t.id }
  ];
}

/* 列数改由 CSS auto-fit 自适应（每卡最少 520px，放得下 3 列否则 2 列） */

/* ============================================================
 * 动作（页面级跳转统一新开页签——用户明确要求）
 * ============================================================ */
function openTab(path) {
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}
function goNew() { openTab('/topic/new'); }
function goDoc() { openTab('/doc'); }
/* "向 AI 提问"：默认进第一个主题的总图；问答页内可随时切换 */
function goQuery() {
  if (topics.value.length > 0) {
    openTab('/query?topicId=' + topics.value[0].id + '&ws=g00_master_all&expandHistory=1');
  } else {
    openTab('/query?expandHistory=1');
  }
}
/* 点主题卡 → 新页签打开主题详情 */
function enter(id) { openTab('/topic/' + id); }
/* 点卡上的"文档管理" → 新页签打开文档管理并预选该主题 */
function goDocsOf(t) { openTab('/doc?topicId=' + encodeURIComponent(t.id)); }

/**
 * 卡片统计胶囊点击分发：
 *   subs   → 主题页（hash=focusSub，TopicView 自动滚动聚焦下方子图）
 *   docs   → 文档管理（预选该主题）
 *   convs  → 问答页（带 topicId + expandHistory=1 展开左侧历史）
 *   ents   → 洞察页（实体 tab）
 *   rels   → 洞察页（关系 tab）
 */
function onCardStat(s) {
  if (!s || !s.key) return;
  const tid = s.tId;
  switch (s.key) {
    case 'subs': openTab('/topic/' + encodeURIComponent(tid) + '?focusSub=1'); break;
    case 'docs': openTab('/doc?topicId=' + encodeURIComponent(tid)); break;
    case 'convs': openTab('/sessions'); break;   // 跳历史会话列表页
    case 'ents':  openTab('/topic/' + encodeURIComponent(tid) + '/insights?tab=entities'); break;
    case 'rels':  openTab('/topic/' + encodeURIComponent(tid) + '/insights?tab=relations'); break;
  }
}
/* 点 Hero 数字块（首页顶部 hero）：
 *   主题数 → 子图总览页（/subtopics-overview）；
 *   子图数 → 同上（用户最新要求："首页主题数统计点击没反应，应该跟点击子主题数统计的效果一样"）；
 *   其余 → 文档管理 */
function onStatClick(s) {
  if (!s || !s.key) return;
  switch (s.key) {
    case 'subs':
    case 'topics': openTab('/subtopics-overview'); break;
    case 'convs': openTab('/sessions'); break;   // 跳历史会话列表页
    default: goDoc(); break;
  }
}

/* ============================================================
 * 数据加载：列主题 + 逐主题补统计（并发 Promise.all）
 * ============================================================ */
async function loadAll() {
  loading.value = true;
  try {
    const list = await listTopics();
    const base = list.topics || [];
    // 每个主题并发拉：stats（实体/关系/文档数）+ 会话数
    const enriched = await Promise.all(base.map(async (t) => {
      // stats：后端已把文档数从 topic_file 统计（不再是 0）
      let subTopicCount = t.subTopicCount || 0;
      let fileCount = 0;
      let entityCount = 0;
      let relationCount = 0;
      try {
        const r = await fetch('/api/topics/' + encodeURIComponent(t.id) + '/stats');
        const s = await r.json();
        if (s && s.ok) {
          subTopicCount = (s.subTopics || []).length || subTopicCount;
          // totalDocs = 各子图文档 + 未归类文档（与文档管理页一致）
          fileCount = s.totalDocs || 0;
          // 实体/关系数（累加各子图 = 主题总图范围内实数）
          entityCount = s.totalEntities || 0;
          relationCount = s.totalRelations || 0;
        }
      } catch (_) {}
      // 会话数
      let convCount = 0;
      try {
        const r = await fetch('/api/conversations?topicId=' + encodeURIComponent(t.id));
        const d = await r.json();
        convCount = (d && d.count) || 0;
      } catch (_) {}
      return {
        id: t.id, title: t.title, description: t.description, status: t.status,
        subTopicCount, fileCount, convCount,
        entityCount, relationCount,
        createdAt: t.createdAt
      };
    }));
    topics.value = enriched;
    // Hero 数字块 = 各主题累加
    displayTopics.value = enriched.length;
    displaySubs.value = enriched.reduce((a, t) => a + (t.subTopicCount || 0), 0);
    displayFiles.value = enriched.reduce((a, t) => a + (t.fileCount || 0), 0);
    // 加载历史会话总数（显示在 Hero 数字块）
    try {
      const cr = await fetch('/api/conversations').then(r => r.json());
      displayConvs.value = ((cr && cr.conversations) || []).length;
    } catch (_) { displayConvs.value = 0; }
  } catch (e) {
    console.error('[HomeView] loadAll 失败:', e);
    topics.value = [];
  } finally {
    loading.value = false;
  }
}

/* 进入页面立刻拉数据 */
onMounted(loadAll);
</script>

<style scoped>
/* ============================================================
 * 页面根容器：三层径向渐变 + 线性渐变背景（V2 主题页同款）
 * ============================================================ */
.home {
  width: 100%; height: 100%;
  overflow: auto;
  background:
    radial-gradient(1200px 600px at 50% -6%, #c9dcf2 0%, rgba(201, 220, 242, 0) 68%),
    radial-gradient(900px 680px at 100% 104%, #c9e2d3 0%, rgba(201, 226, 211, 0) 62%),
    radial-gradient(840px 560px at 0% 102%, #dccdf0 0%, rgba(220, 205, 240, 0) 60%),
    linear-gradient(135deg, #e6edf7 0%, #e4e2f3 48%, #ece5f0 100%);
}

/* ============ 卡片区容器（居中 + 最大宽） ============ */
.cards {
  max-width: 1280px;
  margin: 0 auto;
  padding: 4px 28px 28px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

/*
 * "主题卡片"小标题 —— 用户最新要求"标题字太小，两倍"：14 → 28
 * 副标描述也调大：12 → 16
 * 渐变竖条高度同步：14 → 28
 */
.sub-title {
  display: flex; align-items: baseline; gap: 12px;
  font-size: 28px; font-weight: 800;
  color: #0f1a2a;
  letter-spacing: .5px; padding-left: 8px; margin-top: 6px;
  line-height: 1.4;
}
.sub-title span {
  font-size: 16px; font-weight: 500; color: #6b7a8f;
}
.sub-title::before {
  content: ''; display: inline-block;
  width: 6px; height: 28px; border-radius: 3px;
  background: linear-gradient(180deg, #1f6feb, #9333ea);
  align-self: center;
}

/* ============ 卡片网格：宽度自适应 ============
   用户要求"主题卡片一行只放两个，但是如果放得下，放三个"：
   每张卡最少 520px（保证统计胶囊+文档管理+进入文字一行放下，胶囊不换行），
   容器够宽时 auto-fit 自动排 3 列，不够则 2 列 / 1 列。 */
.card-grid { display: grid; gap: 12px; margin: 0; grid-template-columns: repeat(auto-fit, minmax(520px, 1fr)); }

/* 加载 / 空态 */
.empty { text-align: center; padding: 48px 0; color: #64748b; }
.empty-icon { font-size: 48px; margin-bottom: 10px; }
.empty-text { font-size: 14px; margin-bottom: 12px; }

/* 窄屏响应式 */
@media (max-width: 900px) {
  .card-grid { grid-template-columns: 1fr; }
}
</style>
