<!--
  ============================================================================
  HomeView.vue —— V4 首页（主题卡片墙）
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
        <el-button round @click="goLogs">🛠 日志中心</el-button>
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
          :badge="badgeFor(t)"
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
 * 首页导航层：首屏一进来就把主题列表和各项统计拉齐，
 * 供顶部 Hero 数字块和下方主题卡片墙同时渲染。
 * 数据只在这里读一次，页面本身不写业务状态。
 * ============================================================ */

/* ============================================================
 * 导入区
 * ============================================================ */
// Vue 组合式 API：ref 存可变状态、computed 派生数字块、onMounted 在挂载后触发首屏拉取
import { ref, computed, onMounted } from 'vue';
// 主题列表接口封装，内部请求 /api/topics
import { listTopics } from '../../composables/useTopics.js';
// 顶部 Hero 面板组件（大标题 + CTA 插槽 + 数字块）
import HeroPanel from '../../components/topic/HeroPanel.vue';
// 主题卡片组件：真实主题卡和"创建新主题"占位卡共用一套样式
import TopicCard from '../../components/topic/TopicCard.vue';

/* ============================================================
 * 响应式状态
 * ------------------------------------------------------------
 * 骨架思路：进页面先 loading=true 显示"加载中…"，
 * loadAll 走完 finally 再翻成 false，避免空列表闪一下。
 * ============================================================ */
// 卡片墙的数据源，loadAll 请求回来整体替换一次
const topics = ref([]);
// 首屏加载开关，为 true 时模板只渲染"加载中…"
const loading = ref(true);
// Hero 数字块的"主题"数，取 enriched 数组长度
const displayTopics = ref(0);
// Hero 数字块的"子图"数，各主题 subTopicCount 累加
const displaySubs = ref(0);
// Hero 数字块的"文档"数，各主题 fileCount 累加
const displayFiles = ref(0);
// Hero 数字块的"会话"数，另发一次 /api/conversations 单独统计
const displayConvs = ref(0);

/* ============================================================
 * Hero 数据（计算属性：数字块 + 快速开始步骤）
 * ============================================================ */
// 数字块配置：computed 跟踪四个 ref，任一统计变化 HeroPanel 自动重渲染
const heroStats = computed(() => [
  // 主题总数，点击后进子图总览
  { value: displayTopics.value, label: '主题', key: 'topics' },
  // 子图总数，点击后同样进子图总览
  { value: displaySubs.value,   label: '子图', key: 'subs' },
  // 文档总数，点击后进文档管理
  { value: displayFiles.value,  label: '文档', key: 'files' },
  // 会话总数，点击后进历史会话列表
  { value: displayConvs.value,  label: '会话', key: 'convs' }
// 数字块数组结束，作为 stats 属性交给 HeroPanel
]);
// 首页快速开始四步：创建主题 → 上传文档 → 看图谱 → 问 AI，纯静态文案无需响应式
const heroSteps = [
  // 第一步：把想做的方向描述出来，后端会拆子主题
  { text: '创建主题', note: '描述你想做的知识图谱方向' },
  // 第二步：传文档，抽取出来的内容按子主题归位
  { text: '上传文档', note: '子主题会自动归属' },
  // 第三步：点主题卡进入图谱视图看关系网络
  { text: '看图谱', note: '点击主题卡进入图谱视图' },
  // 第四步：基于图谱问答，答案里的引用能点开溯源
  { text: '问 AI', note: '基于图谱回答 · 引用可点开溯源' }
// 四步数组结束，HeroPanel 按 steps 渲染"快速开始"
];

/* ============================================================
 * 主题卡配色 / 徽标（按 id 哈希取色，8 色轮转）
 * ------------------------------------------------------------
 * PALETTE：与主题页子图卡同一批金色/彩色系
 * 徽标（右上角那个字）优先级：
 *   1) t.icon      —— 后端 LLM 在创建主题时按主题名挑的代表字（如"高中物理"→"物"），
 *                     与子主题 icon 同一机制（splitSubTopicsFull 同一次调用产出）
 *   2) 主题名首字 —— 存量主题/兜底路径（如"经典力学"→"经"）
 *   3) BADGE_FALLBACK —— 真没有名字时的最后兜底（不应出现）
 * ============================================================ */
// 8 色轮转调色板：同一主题 id 每次渲染都取同一个颜色，卡片不会"跳色"
const PALETTE = ['#ffd257', '#4fa3ff', '#3ecf6a', '#ff7eb6', '#b28dff', '#ff9f43', '#4dd0c4', '#e57373'];
// 极端兜底徽标：主题既没 icon 又没标题时才轮到它，正常数据走不到这里
const BADGE_FALLBACK = ['总', '人', '路', '荔', '史', '岭', '产', '文'];
// 把 id 逐字符的 charCode 求和，得到稳定哈希，作为取色和兜底徽标的下标
function hashOf(id) {
  // 空 id 兜底成空串，避免把 "undefined" 字样也拿去算哈希
  return String(id || '').split('').reduce((a, c) => a + c.charCodeAt(0), 0);
}
// 哈希对调色板长度取模，给主题卡选左侧光条和强调色
function colorFor(id) { return PALETTE[hashOf(id) % PALETTE.length]; }
// 右上角徽标：优先用后端 LLM 给的主题代表字，没有再退回主题名首字
function badgeFor(t) {
  // 入参可能是整个主题对象，也可能只是 id 字符串，先把对象形式取出来
  const obj = (t && typeof t === 'object') ? t : null;
  // 1) 创建主题时 LLM 定的代表字（如"高中物理"→"物"）最贴题，直接用
  if (obj && obj.icon) return obj.icon;
  // 2) 主题名首字兜底：至少和主题内容相关，不会出现"力学"配"史"这种错位
  const title = obj ? String(obj.title || '').trim() : String(t || '').trim();
  // 拿到标题就取第一个字（Array.from 兼容中文/emoji，不会切出半个字符）
  if (title) return Array.from(title)[0];
  // 3) 既没 icon 也没标题：用 id 哈希在兜底字表里随机一个
  return BADGE_FALLBACK[hashOf(obj ? obj.id : t) % BADGE_FALLBACK.length];
}

/* 卡片统计胶囊：子图 / 文档 / 会话 / 实体 / 关系（五个数字全部可点击跳转）
 * 用户最新要求："实体/关系做成按钮跳洞察页" + "会话/文档/子图"也支持跳转
 * 各 key：
 *   subs   → 该主题主题页（滚动聚焦子图区）
 *   docs   → 文档管理（预选该主题）
 *   convs  → 问答页（带 topicId）
 *   ents   → 洞察页实体 tab
 *   rels   → 洞察页关系 tab
 */
function cardStats(t) {
  // 每个胶囊带上 key 和主题 id，点击时 onCardStat 靠它们决定跳哪
  return [
    // 子图数：点击回到主题页并聚焦子图区
    { value: t.subTopicCount || 0, label: '子图', key: 'subs',  tId: t.id },
    // 文档数：点击进文档管理并预选本主题
    { value: t.fileCount || 0,     label: '文档', key: 'docs',  tId: t.id },
    // 会话数：点击进历史会话列表
    { value: t.convCount || 0,     label: '会话', key: 'convs', tId: t.id },
    // 实体数：点击进洞察页实体 tab
    { value: t.entityCount || 0,   label: '实体', key: 'ents',  tId: t.id },
    // 关系数：点击进洞察页关系 tab
    { value: t.relationCount || 0, label: '关系', key: 'rels',  tId: t.id }
  // 胶囊数组结束，交给 TopicCard 以 stats 属性渲染
  ];
}

/* 列数改由 CSS auto-fit 自适应（每卡最少 520px，放得下 3 列否则 2 列） */

/* ============================================================
 * 动作（页面级跳转统一新开页签——用户明确要求）
 * ============================================================ */
// 统一拼哈希路由新开页签：origin+pathname+'#'+path，浏览器原页面保留不刷新
function openTab(path) {
  // '_blank' 让目标页在新标签打开，避免丢掉当前主题墙的滚动位置
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}
// 顶部"创建新主题"：去 /topic/new 填写主题描述
function goNew() { openTab('/topic/new'); }
// 顶部"文档管理"：去 /doc 传文档
function goDoc() { openTab('/doc'); }
/* 日志中心：抽取日志 / 问答日志 / 管线 / 运行时 / 溯源 / 统计 / 会话 的入口 */
// 日志中心入口，/logs 下挂复核用的各个日志页
function goLogs() { openTab('/logs'); }
/* "向 AI 提问"：默认进第一个主题的总图；问答页内可随时切换 */
function goQuery() {
  // 已有主题就带上首个主题 id 和总图工作区，问答页直接开在该主题上下文
  if (topics.value.length > 0) {
    // 拼 topicId + ws + expandHistory=1，进去时左侧历史会话是展开的
    openTab('/query?topicId=' + topics.value[0].id + '&ws=g00_master_all&expandHistory=1');
  // 没有主题时走另一条兜底分支
  } else {
    // 一个主题都没有时不带 topicId，问答页自己兜底提示先建主题
    openTab('/query?expandHistory=1');
  }
}
/* 点主题卡 → 新页签打开主题详情 */
// 点卡片主体：进该主题的图谱详情页
function enter(id) { openTab('/topic/' + id); }
/* 点卡上的"文档管理" → 新页签打开文档管理并预选该主题 */
// 点卡上的文档按钮：进文档管理并用 topicId 预选本主题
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
  // 胶囊没带 key 就直接忽略，防止 undefined 走进 switch 乱跳
  if (!s || !s.key) return;
  // 取出胶囊所属主题 id，五个分支都要拼进目标地址
  const tid = s.tId;
  // 按胶囊 key 分发：每个 case 都是一次新页签跳转
  switch (s.key) {
    // 子图：回主题页并带 focusSub=1，由 TopicView 自己滚动到子图区
    case 'subs': openTab('/topic/' + encodeURIComponent(tid) + '?focusSub=1'); break;
    // 文档：进文档管理并预选该主题
    case 'docs': openTab('/doc?topicId=' + encodeURIComponent(tid)); break;
    // 跳历史会话列表页
    case 'convs': openTab('/sessions'); break;
    // 实体：进洞察页并默认停在实体 tab
    case 'ents':  openTab('/topic/' + encodeURIComponent(tid) + '/insights?tab=entities'); break;
    // 关系：进洞察页并默认停在关系 tab
    case 'rels':  openTab('/topic/' + encodeURIComponent(tid) + '/insights?tab=relations'); break;
  }
}
/* 点 Hero 数字块（首页顶部 hero）：
 *   主题数 → 子图总览页（/subtopics-overview）；
 *   子图数 → 同上（用户最新要求："首页主题数统计点击没反应，应该跟点击子主题数统计的效果一样"）；
 *   其余 → 文档管理 */
function onStatClick(s) {
  // 数字块没带 key 直接返回，避免 default 分支把用户莫名带走
  if (!s || !s.key) return;
  // 按数字块的 key 分发跳转
  switch (s.key) {
    // 子图数
    case 'subs':
    // 主题数：两个都落到子图总览，行为保持一致
    case 'topics': openTab('/subtopics-overview'); break;
    // 跳历史会话列表页
    case 'convs': openTab('/sessions'); break;
    // 文档数及其它：兜底进文档管理
    default: goDoc(); break;
  }
}

/* ============================================================
 * 数据加载：列主题 + 逐主题补统计（并发 Promise.all）
 * ============================================================ */
async function loadAll() {
  // 每次进页面先亮"加载中…"，避免旧数据残留
  loading.value = true;
  // try 包住整段请求，任何一步抛错都落到 catch，页面不至于白屏
  try {
    // 先拿主题基础列表（只有标题/描述这些轻字段）
    const list = await listTopics();
    // 后端返回结构里主题数组挂在 topics 上，缺字段时兜底空数组
    const base = list.topics || [];
    // 每个主题并发拉：stats（实体/关系/文档数）+ 会话数
    const enriched = await Promise.all(base.map(async (t) => {
      // stats：后端已把文档数从 topic_file 统计（不再是 0）
      // 子图数先用列表自带值，stats 回来后再用更准的数组长度覆盖
      let subTopicCount = t.subTopicCount || 0;
      // 文档数默认 0，等 stats 的 totalDocs
      let fileCount = 0;
      // 实体数默认 0，等 stats 的 totalEntities
      let entityCount = 0;
      // 关系数默认 0，等 stats 的 totalRelations
      let relationCount = 0;
      // 单主题统计接口：失败只影响这张卡的数字，不影响整页
      try {
        // 按主题 id 请求统计，id 要编码防止特殊字符拼坏 URL
        const r = await fetch('/api/topics/' + encodeURIComponent(t.id) + '/stats');
        // 解析 JSON（注意这里没判 r.ok，接口报错时会在下一行抛异常被外层 catch 吞掉）
        const s = await r.json();
        // 只有后端明确返回 ok 才认这份统计
        if (s && s.ok) {
          // 子图数以 stats 数组长度为准，数组为空时保留列表自带值
          subTopicCount = (s.subTopics || []).length || subTopicCount;
          // totalDocs = 各子图文档 + 未归类文档（与文档管理页一致）
          fileCount = s.totalDocs || 0;
          // 实体/关系数（累加各子图 = 主题总图范围内实数）
          entityCount = s.totalEntities || 0;
          // 关系数同理，供卡片第五个胶囊显示
          relationCount = s.totalRelations || 0;
        }
      // 统计接口失败就保留默认 0，单张卡数字不准但不影响整页渲染
      } catch (_) {}
      // 会话数
      // 会话数单独请求：卡片上的"会话"胶囊要用
      let convCount = 0;
      // 会话接口失败也只让这张卡的会话数保持 0
      try {
        // 按 topicId 过滤会话，只数本主题下的历史会话
        const r = await fetch('/api/conversations?topicId=' + encodeURIComponent(t.id));
        // 取返回体里的会话列表/计数
        const d = await r.json();
        // count 字段优先，缺失时按 0 处理
        convCount = (d && d.count) || 0;
      // 会话接口失败：会话胶囊显示 0，不阻断其它统计
      } catch (_) {}
      // 组装卡片真正用的扁平对象，只保留模板需要的字段
      return {
        // 主题 id：卡片 key 和跳转都用它
        id: t.id, title: t.title, description: t.description, status: t.status,
        // 三项统计：子图 / 文档 / 会话，供卡片胶囊展示
        subTopicCount, fileCount, convCount,
        // 实体与关系数供胶囊展示
        entityCount, relationCount,
        // 创建时间模板暂未展示，先透传保留
        createdAt: t.createdAt
      // 单个主题的扁平对象组装完，交回 map 回调
      };
    // Promise.all 拿到全部主题的结果数组
    }));
    // 一次性替换列表，Vue 由此触发卡片墙重渲染
    topics.value = enriched;
    // Hero 数字块 = 各主题累加
    // "主题"数就是主题条数
    displayTopics.value = enriched.length;
    // "子图"数按各主题子图数求和
    displaySubs.value = enriched.reduce((a, t) => a + (t.subTopicCount || 0), 0);
    // "文档"数按各主题文档数求和
    displayFiles.value = enriched.reduce((a, t) => a + (t.fileCount || 0), 0);
    // 加载历史会话总数（显示在 Hero 数字块）
    // 全量会话再请求一次，用于顶部"会话"数字块
    try {
      // 不带 topicId 取全部会话，再取 conversations 数组长度
      const cr = await fetch('/api/conversations').then(r => r.json());
      // 接口没给 conversations 字段时按空数组算，显示 0 而不是 NaN
      displayConvs.value = ((cr && cr.conversations) || []).length;
    // 全量会话取不到时把数字归零，避免 Hero 上留旧值
    } catch (_) { displayConvs.value = 0; }
  // 整段加载的主 catch：列主题都失败才会走到这里
  } catch (e) {
    // 列主题这一步就挂了：打日志并把列表清空，模板走空态提示创建主题
    console.error('[HomeView] loadAll 失败:', e);
    // 清空列表避免展示上一轮的脏数据
    topics.value = [];
  // finally 一定会执行，用来收尾 loading
  } finally {
    // 无论成功失败都关掉 loading，否则页面会一直卡在"加载中…"
    loading.value = false;
  }
}

/* 进入页面立刻拉数据 */
// 组件挂载后触发一次首屏加载；本页无定时器，无需 onUnmounted 清理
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
