<!--
  ============================================================================
  SubTopicOverviewView.vue —— 子图总览页（每个主题一个"商品空间"）
  ============================================================================
  路由：/subtopics-overview

  业务（用户最新要求）：
    "首页 → 子图统计跳进一个新页 = 商城一样让人查看。
     每个主题一个天地，里面是自己的总图，子图卡片。
     顺序向下，可点击展开看到所有子图卡片。如果点击主题，进去是这得。点击子图进去看到全展开。"

  设计：
    - 顶部 HeroPanel 标题"主题图谱总览"
    - 主题筛选（如果主题多时方便跳转）
    - 每个主题一个 .topic-space 卡片：
        - 头部：主题标题 + 总图 + 描述（点开/折叠）
        - 展开后：网格 1 张总图卡 + N 个子图卡（同 TopicView 美术）
        - 总图卡走"进入总图"，子图卡走"进入子图"
  ============================================================================
-->
<template>
  <div class="subov-page">
    <!-- 顶部 Hero -->
    <HeroPanel
      title="主题图谱总览"
      subtitle="所有主题的子图与总图在这里一览无余 · 点总图卡进主题，点子图卡直接进入对应子图"
      hint="默认展开所有主题 · 想收起/展开某个主题，点主题标题即可"
      :stats="heroStats"
      :steps="heroSteps"
      @statClick="onHeroStat">
      <template #actions>
        <el-button round @click="goHome">‹ 首页</el-button>
        <el-button type="primary" round @click="goNew">➕ 创建新主题</el-button>
      </template>
    </HeroPanel>

    <!-- 主题筛选（主题多时方便） -->
    <div v-if="!loading && topics.length > 3" class="subov-filter">
      <span class="lbl">筛选主题</span>
      <el-select v-model="filterTid" placeholder="全部主题" clearable filterable size="default" style="width:260px">
        <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title" />
      </el-select>
      <span class="hint">共 {{ topics.length }} 个主题</span>
    </div>

    <!-- 主体：每个主题一个空间 -->
    <div class="subov-list">
      <div v-if="loading" class="empty">加载中…</div>
      <div v-else-if="!filteredTopics.length" class="empty">暂无主题</div>

      <div v-for="t in filteredTopics" :key="t.id" class="topic-space">
        <!-- 主题标题栏：点开/折叠；右上有"进入主题页"按钮（用户最新要求） -->
        <div class="ts-head" @click="toggle(t.id)">
          <div class="ts-left">
            <span class="ts-icon" :style="{ background: colorFor(t.id) }">{{ badgeFor(t.id) }}</span>
            <div class="ts-meta">
              <div class="ts-title">{{ t.title }}</div>
              <div class="ts-desc">{{ t.description || '（无描述）' }}</div>
            </div>
          </div>
          <div class="ts-right">
            <span class="ts-stat">{{ t.subTopicCount }} 子图</span>
            <span class="ts-stat">{{ t.fileCount }} 文档</span>
            <span class="ts-stat">{{ t.entityCount }} 实体</span>
            <!-- 进入主题页按钮（不冒泡到折叠） -->
            <el-button size="small" type="primary" round @click.stop="enterTopicPage(t)">进入主题页 →</el-button>
            <span class="ts-toggle">{{ isOpen(t.id) ? '收起 ▴' : '展开 ▾' }}</span>
          </div>
        </div>

        <!-- 展开区：总图卡 + 子图卡（与主题页同款卡片、同款按钮） -->
        <div v-if="isOpen(t.id)" class="ts-body">
          <!-- 总图横卡（复用主题页 featured 卡：统计胶囊 + 文档管理 + 进入图谱） -->
          <div class="ts-featured">
            <TopicCard
              variant="featured"
              :title="t.title"
              :desc="t.description || '所有子图汇成一张完整大图'"
              badge="总"
              accent="#ffd257"
              :stats="totalStats(t)"
              :show-docs-btn="true"
              go-text="进入图谱"
              @select="enterTotal(t)"
              @docs="goDocsOfTopic(t)"
              @stat="s => onCardStat(s, t.id, '')" />
          </div>

          <!-- 子图卡片网格：固定三列（用户要求"荔枝这个6个应该三列两行"） -->
          <div v-if="t.subs && t.subs.length" class="ts-grid">
            <TopicCard
              v-for="s in t.subs" :key="s.id"
              variant="normal"
              :title="s.name"
              :desc="s.description || ''"
              :badge="badgeFor(s.id)"
              :accent="colorFor(s.id)"
              :stats="subCardStats(s)"
              :show-docs-btn="true"
              go-text="进入图谱"
              @select="enterSub(t.id, s)"
              @docs="goDocsOfSub(t.id, s)"
              @stat="st => onCardStat(st, t.id, s.id)" />
          </div>
          <div v-else class="empty-mini">该主题还没有子图</div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * Imports
 * ============================================================ */
import { ref, computed, onMounted } from 'vue';
// 共享组件
import HeroPanel from '../components/HeroPanel.vue';
import TopicCard from '../components/TopicCard.vue';
// 主题列表 + 子主题
import { listTopics } from '../composables/useTopics.js';

/* ============================================================
 * 响应式状态
 * ============================================================ */
const loading = ref(true);
const topics = ref([]);            // [{id,title,description,subs,subTopicCount,fileCount,entityCount}]
const filterTid = ref('');         // 主题筛选
const openIds = ref(new Set());  // 已展开的主题 id

function isOpen(id) { return openIds.value.has(id); }
function toggle(id) {
  if (openIds.value.has(id)) openIds.value.delete(id);
  else openIds.value.add(id);
  // 触发视图
  openIds.value = new Set(openIds.value);
}

const filteredTopics = computed(() => {
  if (!filterTid.value) return topics.value;
  return topics.value.filter(t => t.id === filterTid.value);
});

const heroStats = computed(() => [
  { value: topics.value.length, label: '主题', key: 'topics' },
  { value: topics.value.reduce((a, t) => a + (t.subTopicCount || 0), 0), label: '子图', key: 'subs' },
  { value: topics.value.reduce((a, t) => a + (t.fileCount || 0), 0),    label: '文档', key: 'docs' }
]);
const heroSteps = [
  { text: '展开主题', note: '点主题标题即可展开/收起' },
  { text: '点总图卡', note: '进入主题详情，看完整大图' },
  { text: '点子图卡', note: '直接进入某个子图' }
];

/* ============================================================
 * 配色 / 徽标（与首页 / TopicView 同一组）
 * ============================================================ */
const PALETTE = ['#ffd257', '#4fa3ff', '#3ecf6a', '#ff7eb6', '#b28dff', '#ff9f43', '#4dd0c4', '#e57373'];
const BADGE_FALLBACK = ['总', '人', '路', '荔', '史', '岭', '产', '文'];
function hashOf(id) { return String(id || '').split('').reduce((a, c) => a + c.charCodeAt(0), 0); }
function colorFor(id) { return PALETTE[hashOf(id) % PALETTE.length]; }
function badgeFor(id) { return BADGE_FALLBACK[hashOf(id) % BADGE_FALLBACK.length]; }

/* ============================================================
 * 跳转（统一新页签）
 * ============================================================ */
function openTab(path) {
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}
function goHome() { openTab('/'); }
function goNew()  { openTab('/topic/new'); }

// ===== 与主题页同款的卡片行为（用户要求："总览里的主题卡片就把主题页的搬过来，按钮显示都一样"） =====
// 进入主题页（外层包装按钮）
function enterTopicPage(t) { openTab('/topic/' + encodeURIComponent(t.id)); }
// 总图卡"进入图谱" → 总图谱视图
function enterTotal(t) { openTab('/graph/g00_master_all?topicId=' + encodeURIComponent(t.id)); }
// 子图卡"进入图谱" → 该子图视图
function enterSub(tid, s) {
  openTab('/graph/' + encodeURIComponent(s.neo4jLabel || '') + '?topicId=' + encodeURIComponent(tid));
}
// 总图卡"文档管理" → 文档管理页（预选主题）
function goDocsOfTopic(t) { openTab('/doc?topicId=' + encodeURIComponent(t.id)); }
// 子图卡"文档管理" → 文档管理页（预选主题+子主题）
function goDocsOfSub(tid, s) {
  openTab('/doc?topicId=' + encodeURIComponent(tid) + '&subTopicId=' + encodeURIComponent(s.id));
}

// 总图卡统计胶囊（实体/关系/文档，带 key 可点 → 洞察页对应 tab）
function totalStats(t) {
  return [
    { value: t.entityCount || 0,   label: '实体', key: 'entities' },
    { value: t.relationCount || 0, label: '关系', key: 'relations' },
    { value: t.fileCount || 0,     label: '文档', key: 'docs' }
  ];
}
// 子图卡统计胶囊（实体/关系）
function subCardStats(s) {
  return [
    { value: s.entities || 0,   label: '实体', key: 'entities' },
    { value: s.relations || 0,  label: '关系', key: 'relations' }
  ];
}
// 统计胶囊点击 → 洞察页对应 tab（子图卡带 subTopicId 锁定范围）
function onCardStat(s, tid, subId) {
  if (!s || !s.key) return;
  const params = new URLSearchParams();
  if (s.key === 'entities') params.set('tab', 'entities');
  else if (s.key === 'relations') params.set('tab', 'relations');
  else if (s.key === 'docs') params.set('tab', 'docs');
  if (subId) params.set('subTopicId', subId);
  if (s.key === 'docs' && !subId) { openTab('/doc?topicId=' + encodeURIComponent(tid)); return; }
  openTab('/topic/' + encodeURIComponent(tid) + '/insights?' + params.toString());
}

function onHeroStat(s) {
  if (!s || !s.key) return;
  if (s.key === 'topics') openTab('/');
  if (s.key === 'docs')   openTab('/doc');
  if (s.key === 'subs')   {/* 当前页 */}
}

/* ============================================================
 * 数据加载：并发拉每个主题的 stats + 子图列表
 * ============================================================ */
async function loadAll() {
  loading.value = true;
  try {
    const list = await listTopics();
    const base = list.topics || [];
    const enriched = await Promise.all(base.map(async (t) => {
      let subTopicCount = t.subTopicCount || 0;
      let fileCount = 0;
      let entityCount = 0;
      let relationCount = 0;
      let subs = [];
      try {
        const r = await fetch('/api/topics/' + encodeURIComponent(t.id) + '/stats');
        const s = await r.json();
        if (s && s.ok) {
          subs = s.subTopics || [];
          subTopicCount = subs.length || subTopicCount;
          fileCount = s.totalDocs || 0;
          entityCount = s.totalEntities || 0;
          relationCount = s.totalRelations || 0;
        }
      } catch (_) {}
      return {
        id: t.id, title: t.title, description: t.description, status: t.status,
        subs, subTopicCount, fileCount, entityCount, relationCount
      };
    }));
    topics.value = enriched;
    // 默认全部展开
    openIds.value = new Set(enriched.map(t => t.id));
  } catch (e) {
    console.error('[SubTopicOverviewView] loadAll failed:', e);
    topics.value = [];
  } finally {
    loading.value = false;
  }
}
onMounted(loadAll);
</script>

<style scoped>
/* 页面根：与首页一致三层渐变背景 */
.subov-page {
  width: 100%; height: 100%;
  overflow: auto;
  background:
    radial-gradient(1200px 600px at 50% -6%, #c9dcf2 0%, rgba(201, 220, 242, 0) 68%),
    radial-gradient(900px 680px at 100% 104%, #c9e2d3 0%, rgba(201, 226, 211, 0) 62%),
    radial-gradient(840px 560px at 0% 102%, #dccdf0 0%, rgba(220, 205, 240, 0) 60%),
    linear-gradient(135deg, #e6edf7 0%, #e4e2f3 48%, #ece5f0 100%);
}

/* 筛选条 */
.subov-filter {
  max-width: 1280px; margin: 0 auto; padding: 6px 28px;
  display: flex; align-items: center; gap: 10px;
  font-size: 13px;
}
.subov-filter .lbl { font-size: 13px; color: #475569; font-weight: 700; }
.subov-filter .hint { font-size: 12px; color: #94a3b8; }

/* 主题空间列表 */
.subov-list {
  max-width: 1280px; margin: 0 auto; padding: 4px 28px 28px;
  display: flex; flex-direction: column; gap: 14px;
}

/* 单个主题空间（白底大卡片） */
.topic-space {
  background: #fff; border: 1px solid #e5e7eb;
  border-radius: 12px;
  overflow: hidden;
  box-shadow: 0 4px 14px rgba(31,45,61,.06);
}
/* 主题标题栏 */
.ts-head {
  display: flex; align-items: center; gap: 12px;
  padding: 14px 18px;
  background: linear-gradient(90deg, #f8fafc 0%, #f1f5f9 100%);
  cursor: pointer;
  transition: background .15s;
}
.ts-head:hover { background: linear-gradient(90deg, #f1f5f9 0%, #e2e8f0 100%); }
.ts-left { display: flex; align-items: center; gap: 12px; flex: 1; min-width: 0; }
.ts-icon {
  width: 40px; height: 40px; border-radius: 10px;
  display: flex; align-items: center; justify-content: center;
  color: #fff; font-size: 16px; font-weight: 800;
  box-shadow: 0 4px 10px rgba(31,45,61,.22);
  flex: 0 0 40px;
}
.ts-meta { min-width: 0; flex: 1; }
.ts-title {
  font-size: 16px; font-weight: 800; color: #0f1a2a;
  word-break: break-word; line-height: 1.4;
}
.ts-desc {
  font-size: 12.5px; color: #64748b; margin-top: 2px;
  word-break: break-word;
  display: -webkit-box; line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
}
.ts-right { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.ts-stat {
  font-size: 12px; color: #475569; font-weight: 700;
  background: #fff; border: 1px solid #e2e8f0;
  border-radius: 999px; padding: 3px 10px;
}
.ts-toggle { color: #1f6feb; font-weight: 700; font-size: 13px; min-width: 64px; text-align: right; }

/* 展开区 */
.ts-body { padding: 12px 18px 18px; display: flex; flex-direction: column; gap: 12px; }
/* 总图卡：横卡占满 */
.ts-featured :deep(.tk-card.featured) { width: 100%; }
/* 子图卡片网格：宽度自适应（每卡最少 520px，放得下 3 列否则 2 列；
   用户最新要求"卡片放不下一行胶囊就适当加长卡片"） */
.ts-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(520px, 1fr)); gap: 10px; }

.empty { padding: 60px 0; text-align: center; color: #64748b; }
.empty-mini { padding: 18px 0; text-align: center; color: #94a3b8; font-size: 13px; }

/* 窄屏响应式 */
@media (max-width: 900px) {
  .ts-grid { grid-template-columns: 1fr; }
  .ts-right { gap: 6px; }
}
</style>