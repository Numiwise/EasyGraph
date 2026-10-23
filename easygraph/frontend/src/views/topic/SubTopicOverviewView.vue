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
            <span class="ts-icon" :style="{ background: colorFor(t.id) }">{{ badgeFor(t) }}</span>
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
              :badge="badgeFor(s)"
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
import HeroPanel from '../../components/topic/HeroPanel.vue';
// 主题卡片组件：渲染单个主题空间里的总图卡 + 子图卡（与首页同款美术）
import TopicCard from '../../components/topic/TopicCard.vue';
// 主题列表 + 子主题
import { listTopics } from '../../composables/useTopics.js';

/* ============================================================
 * 响应式状态
 * ============================================================ */
// 整页加载开关：为 true 时只渲染"加载中…"，防止主题还没拉回来就先画出空列表
const loading = ref(true);
// 主题列表（每项已合并统计与子图数组）：[{id,title,description,subs,subTopicCount,fileCount,entityCount}]
const topics = ref([]);
// 顶部"筛选主题"下拉的当前值，空串表示不筛选、显示全部主题
const filterTid = ref('');
// 已展开的主题 id 集合：用 Set 判断某主题是否展开是 O(1)，数据回来后默认全部展开
const openIds = ref(new Set());

/**
 * isOpen —— 判断某个主题空间当前是否展开，供模板决定要不要渲染子图网格。
 * 模板里无法直接调 Set.has，所以包一层返回布尔值；主题不在集合里就是收起态。
 * 关键路径：这里返回错会导致主题卡片一进来就全折叠，用户以为没有子图。
 */
// 集合里有该 id 即展开态，模板据此显示 / 隐藏总图卡与子图卡网格
function isOpen(id) { return openIds.value.has(id); }
/**
 * toggle —— 点主题标题栏时切换该主题的展开 / 收起。
 * 业务流程：本页每个"主题空间"的折叠开关；全展开时页面很长，收起便于快速扫到下一个主题。
 */
function toggle(id) {
  // Set 里已有 = 当前展开 → delete 掉表示收起；没有则 add 进去表示展开
  if (openIds.value.has(id)) openIds.value.delete(id);
  // 当前是收起态 → add 进集合，模板随即渲染出该主题的总图卡与子图卡
  else openIds.value.add(id);
  // Set 的增删不会触发 ref 依赖更新（实例引用没变）→ 换一个新 Set 让 computed / 模板重算
  openIds.value = new Set(openIds.value);
}

/**
 * filteredTopics —— 顶部"筛选主题"生效后的数组，模板 v-for 用它渲染主题空间。
 * 不筛选时直接返回原数组（引用不变，避免无谓重渲染）；筛选时派生新数组。
 */
const filteredTopics = computed(() => {
  // 没选主题（空串）→ 原样返回全部主题，保持原数组引用
  if (!filterTid.value) return topics.value;
  // 选了主题 → 只保留 id 完全相等的那个主题，其余过滤掉
  return topics.value.filter(t => t.id === filterTid.value);
});

/**
 * heroStats —— HeroPanel 顶部的三个统计数字（主题 / 子图 / 文档）。
 * 用 reduce 把每个主题的子图数、文档数累加成全局总量；topics 一变 computed 自动重算。
 * 关键路径：这里算错会让顶部数字与下方卡片数量对不上，用户会怀疑数据丢了。
 */
const heroStats = computed(() => [
  // 主题总数：直接取主题数组长度
  { value: topics.value.length, label: '主题', key: 'topics' },
  // 子图总数：逐主题累加 subTopicCount，字段缺失按 0 算
  { value: topics.value.reduce((a, t) => a + (t.subTopicCount || 0), 0), label: '子图', key: 'subs' },
  // 文档总数：逐主题累加 fileCount，字段缺失按 0 算
  { value: topics.value.reduce((a, t) => a + (t.fileCount || 0), 0),    label: '文档', key: 'docs' }
// 三个统计项组装完毕，作为 HeroPanel 的 stats 数据源返回
]);
// HeroPanel 里的三步引导文案：先展开主题，再点总图卡看大图，最后点子图卡进子图
const heroSteps = [
  // 第一步：提示主题标题可以点，用来展开 / 收起
  { text: '展开主题', note: '点主题标题即可展开/收起' },
  // 第二步：说明总图卡进去的是主题详情大图
  { text: '点总图卡', note: '进入主题详情，看完整大图' },
  // 第三步：说明子图卡是直达某个子图
  { text: '点子图卡', note: '直接进入某个子图' }
// 三步引导文案数组结束，顺序就是 HeroPanel 里从左到右的展示顺序
];

/* ============================================================
 * 配色 / 徽标（与首页 / TopicView 同一组）
 * ============================================================ */
// 徽标底色候选：与首页主题卡共用同一套色，保证跨页面视觉一致
const PALETTE = ['#ffd257', '#4fa3ff', '#3ecf6a', '#ff7eb6', '#b28dff', '#ff9f43', '#4dd0c4', '#e57373'];
// 徽标文字兜底字表：仅当后端没给 icon、对象也没有名字时才按 id 取一个占位字
const BADGE_FALLBACK = ['总', '人', '路', '荔', '史', '岭', '产', '文'];
/**
 * hashOf —— 把任意 id 字符串压成一个稳定的整数。
 * 用途：同一主题每次进页面都拿到同一个颜色 / 占位徽标，不用随机数，避免刷新就变色。
 */
// 逐字符累加 charCode 得到哈希；空 id 先兜成空串，避免 split 抛错
function hashOf(id) { return String(id || '').split('').reduce((a, c) => a + c.charCodeAt(0), 0); }
/**
 * colorFor —— 按 id 哈希从调色板取色，作为主题徽标底色。
 * 同一 id 永远同色，不同主题大概率撞到不同色，便于肉眼区分多个主题。
 */
// 哈希值对调色板长度取模，保证下标一定落在数组范围内
function colorFor(id) { return PALETTE[hashOf(id) % PALETTE.length]; }
/**
 * badgeFor —— 子图徽标（右上角那个字）。
 *
 * 改为按 id 哈希从「子主题名首字」里取，而不是从固定字表轮转：
 * 用户要求"这个字不应写死，而是 LLM 根据子主题来定"。正常路径是后端
 * sub_topic.icon（LLM 在创建环节定的字）；icon 缺失（存量数据）时，
 * 用名字首字——至少和子主题内容相关，不会出现"力学基础"配出"史"这种错位。
 *
 * @param {object|string} s 子图对象或主题对象（对象时读 s.icon / s.name）
 */
function badgeFor(s) {
  // 入参可能是对象（子图 / 主题），也可能是裸 id 字符串；先判断是不是对象
  const obj = (s && typeof s === 'object') ? s : null;
  // 取 id：对象读 obj.id，非对象就把入参本身当 id 用
  const id = obj ? obj.id : s;
  // 最高优先级：后端 LLM 给子主题定的图标字，直接用
  if (obj && obj.icon) return obj.icon;
  // 次选：用名称首字，保证徽标和子主题内容相关（不会出现"力学基础"配"史"这种错位）
  if (obj && obj.name) {
    // 去掉首尾空白；Array.from 按码点切分，中文 / emoji 都不会被切成半个字
    const nm = String(obj.name).trim();
    // 名字确实有内容才取首字，空白串继续走兜底
    if (nm) return Array.from(nm)[0];
  }
  // 都没有 → 回退固定字表，按 id 哈希取一个占位字
  return BADGE_FALLBACK[hashOf(id) % BADGE_FALLBACK.length];
}

/* ============================================================
 * 跳转（统一新页签）
 * ============================================================ */
/**
 * openTab —— 全页统一的"新页签打开"封装。
 * hash 路由拼 '#/xxx'，刷新或直接粘贴地址都不会 404；失败只影响导航，不影响页面数据。
 */
function openTab(path) {
  // 基于当前 origin + pathname 拼绝对地址，部署在子路径下也不会写死域名
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}
// 返回首页（主题卡片墙）
function goHome() { openTab('/'); }
// 去"创建新主题"页
function goNew()  { openTab('/topic/new'); }

// ===== 与主题页同款的卡片行为（用户要求："总览里的主题卡片就把主题页的搬过来，按钮显示都一样"） =====
/**
 * enterTopicPage —— 点主题空间头部 → 进入该主题详情页（新页签）。
 * id 做 encodeURIComponent，防止中文 / 特殊字符把 hash 路由切坏。
 */
function enterTopicPage(t) { openTab('/topic/' + encodeURIComponent(t.id)); }
/**
 * enterTotal —— 总图卡"进入图谱" → 打开该主题的完整总图。
 * 路由首段 g00_master_all 只是占位 workspace，GraphView 真正按 ?topicId 决定画哪张图。
 */
function enterTotal(t) { openTab('/graph/g00_master_all?topicId=' + encodeURIComponent(t.id)); }
/**
 * enterSub —— 子图卡"进入图谱" → 直接打开该子图。
 * 首段用子图的 neo4jLabel（后端给的真实 label 名），缺失时留空串占位避免路由变成 undefined。
 */
function enterSub(tid, s) {
  // 子图 label 与主题 id 都要转义，再拼进 hash 路由的路径段与 query
  openTab('/graph/' + encodeURIComponent(s.neo4jLabel || '') + '?topicId=' + encodeURIComponent(tid));
}
// 总图卡"文档管理" → 文档管理页，并用 topicId 预选该主题
function goDocsOfTopic(t) { openTab('/doc?topicId=' + encodeURIComponent(t.id)); }
/**
 * goDocsOfSub —— 子图卡"文档管理" → 文档管理页，同时预选主题与子主题。
 * 落地后直接是这个子图下的文档，用户不用再手动筛两遍。
 */
function goDocsOfSub(tid, s) {
  // topicId 定位主题、subTopicId 缩小到子图范围，两个参数缺一不可
  openTab('/doc?topicId=' + encodeURIComponent(tid) + '&subTopicId=' + encodeURIComponent(s.id));
}

/**
 * totalStats —— 总图卡下方的四个统计胶囊（实体 / 关系 / 文档 / 块）。
 * key 与洞察页的 tab 名对齐，点击时可直接切到对应视图，不用再传业务参数。
 */
function totalStats(t) {
  // 后端字段可能缺失，统一用 || 0 兜底，避免胶囊上冒出 undefined
  return [
    // 该主题的实体总数
    { value: t.entityCount || 0,   label: '实体', key: 'entities' },
    // 该主题的关系总数
    { value: t.relationCount || 0, label: '关系', key: 'relations' },
    // 该主题的文档总数
    { value: t.fileCount || 0,     label: '文档', key: 'docs' },
    // 该主题的块总数
    { value: t.chunkCount || 0,    label: '块',   key: 'chunks' }
  // 四个胶囊组装完毕，交给卡片组件渲染
  ];
}
/**
 * subCardStats —— 子图卡的四个统计胶囊。
 * 注意这里读的是子图对象自带的计数字段（entities / relations / docs / chunks），
 * 与总图卡的命名不同，取错字段会让子图卡数字全是 0。
 */
function subCardStats(s) {
  // key 命名与总图卡保持一致，点击后能复用同一套跳转逻辑
  return [
    // 子图内实体数
    { value: s.entities || 0,   label: '实体', key: 'entities' },
    // 子图内关系数
    { value: s.relations || 0,  label: '关系', key: 'relations' },
    // 子图内文档数
    { value: s.docs || 0,      label: '文档', key: 'docs' },
    // 子图内块数
    { value: s.chunks || 0,    label: '块',   key: 'chunks' }
  // 子图卡的四个胶囊组装完毕，数据结构与总图卡保持一致
  ];
}
// 统计胶囊点击 → 洞察页对应 tab（子图卡带 subTopicId 锁定范围）
// 「文档」胶囊直达文档管理页（用户点数字是想看文件，不是想看图）
/**
 * onCardStat —— 统计胶囊点击的跳转分发。
 * 流程：先特判"文档"去文档管理页，其余三类去洞察页并带上 tab 与子图范围。
 * 出错后果：tab 名与洞察页不一致会落到默认页签，用户以为点错了。
 */
function onCardStat(s, tid, subId) {
  // 没有统计项、或胶囊没有 key（纯展示）→ 不跳转
  if (!s || !s.key) return;
  // "文档"胶囊特判：直达文档管理页（带主题/子主题预选）
  if (s.key === 'docs') {
    // 基础 URL 先带主题，落地页自动按该主题筛好
    let url = '/doc?topicId=' + encodeURIComponent(tid);
    // 若点的是子图卡，再叠加子主题参数把范围缩小到子图
    if (subId) url += '&subTopicId=' + encodeURIComponent(subId);
    // 新页签打开文档管理页
    openTab(url);
    // 文档分支处理完立即返回，不再走下面的洞察页拼装
    return;
  }
  // URLSearchParams 自动做 URL 编码，比手工拼字符串安全
  const params = new URLSearchParams();
  // entities / relations / chunks 都是洞察页的合法 tab
  params.set('tab', s.key);
  // 子图卡点击时锁范围；总图卡无 subId，看到的就是全主题并集
  if (subId) params.set('subTopicId', subId);
  // 跳到该主题的洞察页，并直接落到对应页签
  openTab('/topic/' + encodeURIComponent(tid) + '/insights?' + params.toString());
}

/**
 * onHeroStat —— 顶部 HeroPanel 统计数字点击的分发。
 * 主题数 → 首页主题墙；文档数 → 文档管理页；子图数 → 当前页（无需跳转）。
 */
function onHeroStat(s) {
  // 没有 key 的统计项不可点，直接返回
  if (!s || !s.key) return;
  // 点"主题"：回首页看主题卡片墙
  if (s.key === 'topics') openTab('/');
  // 点"文档"：去文档管理页看全量文件
  if (s.key === 'docs')   openTab('/doc');
  // 点"子图"：目的地就是当前页，这里什么都不做（保留分支说明这是已知情况）
  if (s.key === 'subs')   { }
}

/* ============================================================
 * 数据加载：并发拉每个主题的 stats + 子图列表
 * ============================================================ */
/**
 * loadAll —— 页面数据总入口，onMounted 后立刻执行。
 * 流程：拉主题列表 → 对每个主题并发请求 /stats → 合并成卡片直接可用的扁平对象 → 默认全部展开。
 * 关键路径出错后果：主题列表失败整页空态；单个主题 stats 失败只丢统计数字，不影响其他主题。
 */
async function loadAll() {
  // 先打开加载态，让首屏有"加载中…"反馈而不是空白
  loading.value = true;
  // 下面整段可能抛错（网络失败 / JSON 解析失败），统一由 catch 兜底
  try {
    // 拉主题列表（composable 内部封装了 /api/topics）
    const list = await listTopics();
    // 主题数组在 topics 字段；缺失时兜底空数组，防止后面 map 直接报错
    const base = list.topics || [];
    // 并发拉每个主题的 stats：Promise.all 让 N 个请求同时飞，比 for 串行快一个量级
    const enriched = await Promise.all(base.map(async (t) => {
      // 子图数量：先用列表自带的值，stats 回来后再覆盖
      let subTopicCount = t.subTopicCount || 0;
      // 文档数初值，stats 失败时卡片就显示 0
      let fileCount = 0;
      // 实体数初值
      let entityCount = 0;
      // 关系数初值
      let relationCount = 0;
      // 块数初值
      let chunkCount = 0;
      // 子图数组初值空数组：拿不到时只渲染总图卡，不会崩
      let subs = [];
      // 单个主题的 stats 可能失败，单独 try 包住，不能让一个失败拖垮整页
      try {
        // 该主题的统计接口：实体/关系/文档/块总量 + 子图列表
        const r = await fetch('/api/topics/' + encodeURIComponent(t.id) + '/stats');
        // 解析 JSON；fetch 对 4xx/5xx 不 reject，所以下面必须再看 s.ok
        const s = await r.json();
        // s.ok 为 false 说明该主题统计不可用，保留列表初值，页面不报错
        if (s && s.ok) {
          // 子图列表：卡片网格靠它渲染每个子图卡
          subs = s.subTopics || [];
          // 子图数量优先用真实数组长度；空数组时退回列表自带值
          subTopicCount = subs.length || subTopicCount;
          // 全主题文档总数
          fileCount = s.totalDocs || 0;
          // 全主题实体总数
          entityCount = s.totalEntities || 0;
          // 全主题关系总数
          relationCount = s.totalRelations || 0;
          // 全主题块总数
          chunkCount = s.totalChunks || 0;
        }
      // 单个主题统计失败就跳过，保留上面的 0 初值，其他主题照常渲染
      } catch (_) {}
      // 把 stats 结果合并回主题对象，供卡片与统计块渲染
      return {
        // 主题标识，同时用于路由跳转与徽标颜色哈希
        id: t.id, title: t.title, description: t.description, status: t.status,
        // 子图数组 + 五个统计数，字段名与卡片组件的 props 约定一致
        subs, subTopicCount, fileCount, entityCount, relationCount, chunkCount
      // 单个主题的合并对象到此结束，作为 map 的返回值
      };
    // 等所有主题的 stats 都回来才继续（只要有一个失败被 catch 兜住，不会卡住）
    }));
    // 用合并后的数组整体替换，触发整页响应式重渲染
    topics.value = enriched;
    // 默认全部展开：用户要求"顺序向下，全部展开可点开看到所有子图卡片"
    openIds.value = new Set(enriched.map(t => t.id));
  // 整条数据链路的兜底分支：任何未预期的异常都落到这里，页面不能白屏
  } catch (e) {
    // 整条链路挂了（如主题接口不可用）：打日志便于排查定位
    console.error('[SubTopicOverviewView] loadAll failed:', e);
    // 清空列表让模板走"暂无主题"空态，而不是残留半截旧数据
    topics.value = [];
  // finally 无论成功失败都执行，用来收尾加载态
  } finally {
    // 无论成败都要关加载态，否则页面永远停在"加载中…"
    loading.value = false;
  }
}
// 组件挂载后立刻拉数据（此时 DOM 已就绪，后续响应式变化能直接反映到页面）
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
/* 子图卡片网格：自适应列数（与主题页 sub-grid 同一套阈值）。
   minmax(360px, 1fr) + auto-fit：≥ ~1100px 一行 3 张，740~1100px 两张，更窄 1 张。
   360px 是"一行放得下 4 个统计胶囊 + 文档管理 + 进入"的实测下限。 */
.ts-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(360px, 1fr)); gap: 10px; }

.empty { padding: 60px 0; text-align: center; color: #64748b; }
.empty-mini { padding: 18px 0; text-align: center; color: #94a3b8; font-size: 13px; }

/* 窄屏响应式 */
@media (max-width: 760px) {
  .ts-grid { grid-template-columns: 1fr; }
  .ts-right { gap: 6px; }
}
</style>