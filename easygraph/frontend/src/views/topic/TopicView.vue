<!--
  ============================================================================
  TopicView.vue —— EasyGraph 主题详情页（风格）
  ============================================================================
  路由：/topic/:id（router 里 props: true）

  视觉（用户要求："首页、主题页整体布局设计风格统一，以 topic 页 的美术为准"）：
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
      - 副标可编辑：点 ✏️ 进入 inline edit（支持手动 + AI 改写）
    -->
    <HeroPanel
      :title="topic.title || topic.id"
      :subtitle="topic.description || '浏览本专题的关系网络 · 向 AI 提问 · 答案溯源'"
      :stats="heroStats"
      :steps="heroSteps"
      @statClick="onHeroStat">
      <template #actions>
        <el-button type="primary" round @click="goQuery">向 AI 提问<span class="cta-arrow">→</span></el-button>
        <el-button round @click="startEditDescription">
          <el-icon style="margin-right:4px"><EditPen /></el-icon>
          {{ editingDescription ? '编辑中…' : '✏️ 编辑简介' }}
        </el-button>
        <!--
          新增：主题设置入口。
          需求原文："进入主题页可改抽取提示词、子图数量、子图描述；可新增子图，对后续抽取生效。"
          抽屉里 3 个 tab：抽取提示词 / 子图管理 / 总图描述。
        -->
        <el-button round @click="openSettings">
          <el-icon style="margin-right:4px"><Setting /></el-icon>
          主题设置
        </el-button>
        <span class="ctahint">输入问题 → 基于本专题图谱回答 → 引用可点开</span>
      </template>
    </HeroPanel>

    <!-- 主题简介 inline 编辑面板（editingDescription=true 时展开） -->
    <div v-if="editingDescription" class="desc-edit">
      <div class="desc-edit-row">
        <span class="desc-edit-label">主题描述（可手动修改或点"AI 改写"由 LLM 生成）</span>
      </div>
      <el-input
        v-model="editingDescriptionText"
        type="textarea" :rows="3" :autosize="{ minRows: 2, maxRows: 8 }"
        placeholder="简要描述这个主题关注什么 / 研究范围 / 意义" />
      <div class="desc-edit-actions">
        <el-button size="small" @click="aiRewriteDescription" :loading="aiBusy">
          ✨ AI 改写
        </el-button>
        <el-button size="small" @click="aiRewriteTopicsList" :loading="aiBusy">
          ✨ AI 重建子主题列表
        </el-button>
        <div style="flex:1"></div>
        <el-button size="small" @click="cancelEditDescription">取消</el-button>
        <el-button size="small" type="primary" @click="saveDescription" :loading="savingDescription">
          保存
        </el-button>
      </div>
    </div>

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
      <div ref="subGridRef" class="sub-title">
        专题子图
        <span>点选查看详情；每个子图可单独进入图谱或看文档</span>
        <span style="flex:1"></span>
        <el-button size="small" round @click="aiRewriteAllSubDescs" :loading="aiAllBusy">
          ✨ AI 改写全部子主题描述
        </el-button>
      </div>
      <div class="sub-grid">
        <!-- 每个 sub_topic 一张 TopicCard（normal 变体）；统计胶囊带 key 可点 -->
        <TopicCard
          v-for="m in subCards"
          :key="m.id"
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

    <!--
      主题设置抽屉（子组件 TopicSettingsDrawer，拆自本文件）：
      三个 tab：抽取提示词 / 子图管理 / 总图描述。
      重要语义：改提示词 / 加子图只影响"之后上传或重抽取"的文档，已抽取文档保持原样。
    -->
    <TopicSettingsDrawer
      ref="settingsDrawerRef"
      :topic="topic"
      :subs="subs"
      :refresh-subs="refreshSubsData"
      @desc-saved="onDescSaved" />



  </div>

  <!-- 加载中占位 -->
  <div v-else class="loading">加载中…</div>
</template>

<script setup>
/* ============================================================================
 * Imports
 * ============================================================================ */
// Vue 响应式 API：ref 存状态、computed 派生卡片/统计、onMounted 首屏并发拉三份数据
import { ref, computed, onMounted } from 'vue';
// 路由：useRoute 取 URL 上的主题 id，useRouter 用于"返回首页"这种原地跳转
import { useRoute, useRouter } from 'vue-router';
// Element Plus 消息组件（取代原生 alert/confirm）
import { ElMessage } from 'element-plus';
// 共享组件：HeroPanel（顶部 hero）+ TopicCard（卡片）
import HeroPanel from '../../components/topic/HeroPanel.vue';
// 子图卡片组件：总图用 featured 变体、每个子主题用 normal 变体
import TopicCard from '../../components/topic/TopicCard.vue';
// 主题设置抽屉（子组件：抽取提示词 / 子图管理 / 总图描述三个 tab 的全部交互都在里面）
import TopicSettingsDrawer from '../../components/topic/TopicSettingsDrawer.vue';
// el-icon 图标（编辑笔 / 设置齿轮）
import { EditPen, Setting } from '@element-plus/icons-vue';
// useTopics：AI 改写/编辑接口
import {
  // 改主题（标题/描述/图标）：保存总图描述、回写 LLM 给的 topic_icon 都靠它
  patchTopic as apiPatchTopic,
  // 改子主题（名字/描述）：批量 AI 改写时逐条落库
  patchSubTopic as apiPatchSubTopic,
  // 让 LLM 生成主题描述：只回填到编辑框，不直接保存
  suggestTopicDescription as apiSuggestTopicDesc,
  // 让 LLM 生成单个子主题描述：批量改写时逐条调用
  suggestSubTopicDescription as apiSuggestSubDesc,
  // 让 LLM 按现有子主题数量重新生成一整套 name/description
  suggestSubTopicsForExisting as apiSuggestAllSubs
  // 主题页里所有 AI 改写/编辑接口都从这个模块拿，页面本身不直连 fetch
} from '../../composables/useTopics.js';

// 路由器实例：返回首页等少数原地跳转用它（其余跳转统一新开页签）
const router = useRouter();
// 当前路由对象：topicId 就是从这里读出来的
const route = useRoute();

/* ============================================================================
 * 数据状态
 * ============================================================================
 * topic —— 主题详情（id / title / description / ...）
 * stats —— 主题统计（totalEntities / totalRelations / totalDocs / subTopics[]）
 * subs  —— 子主题列表（[{ id, name, neo4jLabel, description }]）
 * ============================================================================ */
// 主题详情对象：为 null 时模板整体显示"加载中…"（v-if="topic" 的外层判断）
const topic = ref(null);
// 主题统计（实体/关系/文档/块的汇总 + 每个子主题的明细），驱动 Hero 与卡片数字块
const stats = ref(null);
// 子主题列表（每项是一条 sub_topic 记录，normalizeSub 之后额外带 _name/_desc 等草稿字段）
const subs = ref([]);

/* --- 主题/子主题 AI 改写状态 --- */
// editingDescription: 主题描述 inline 编辑面板开关
const editingDescription = ref(false);
// 编辑框里的草稿文本：只有点"保存"才会写回后端，中途可随意改
const editingDescriptionText = ref('');
// 保存描述的 loading：防重复提交，同时让按钮转圈给用户反馈
const savingDescription = ref(false);
// 全局 AI 改写 loading（"主题描述 AI 改写"）
const aiBusy = ref(false);
// "子主题全部 AI 改写" loading
const aiAllBusy = ref(false);

/* ============================================================================
 * 派生
 * ============================================================================
 * topicId —— URL 中的 :id
 * subCards —— 把 subs 映射成 TopicCard 的 props（含颜色 + 统计）
 * ============================================================================ */
// 路由参数 :id 的响应式包装：路由变了这里自动跟着变，所有请求都用它拼 URL
const topicId = computed(() => route.params.id);

/* Hero 数字块（4 个；key 决定点击去向：实体/关系/文档 → 洞察页对应 tab；
   子图 → 不跳转，只滚动聚焦到下方子图区） */
// Hero 上的 4 个数字块：computed 让 stats 一到就自动重算，模板无需再判断空值
const heroStats = computed(() => [
  // 实体总数：统计未回来时用 || 兜底成 0，避免 Hero 上出现 undefined
  { value: stats.value?.totalEntities || 0, label: '实体', key: 'entities' },
  // 关系总数：key='relations' 决定点击后进洞察页的关系 tab
  { value: stats.value?.totalRelations || 0, label: '关系', key: 'relations' },
  // 子图数量：直接数子主题卡片，不依赖 stats（stats 可能还没回来）
  { value: subCards.value.length,            label: '子图', key: 'subs' },
  // 文档总数：key='docs' 时点击跳文档管理页而不是洞察页
  { value: stats.value?.totalDocs || 0,      label: '文档', key: 'docs' }
// 数字块数组到此结束：交给 HeroPanel 的 stats prop 渲染
]);
/*
 * Hero 快速开始步骤 —— 用户最新要求"主题页缺了第四步问 AI"
 * 之前是 3 步（选择子图/问 AI/查看引用），现在 4 步
 */
const heroSteps = [
  // 第 1 步：上传文档，由 LLM 自动判定归属子主题（降低用户上手成本）
  { text: '上传文档', note: 'AI 自动归到合适的子主题' },
  // 第 2 步：点卡片进图谱，查看实体与关系网络
  { text: '看图谱', note: '点击子图卡进入图谱视图' },
  // 第 3 步：基于图谱向 AI 提问，答案能点开引用
  { text: '问 AI', note: '基于图谱回答 · 引用可点开' },
  // 第 4 步：点引用溯源到原文，核对 AI 说法是否有据
  { text: '查看引用', note: '点开溯源到原文' }
// 四步流程到此结束，交给 HeroPanel 的 steps prop 渲染
];
/* 子图区 DOM 引用（"子图"数字块点击时滚动聚焦到这里） */
const subGridRef = ref(null);

// 子图卡片数据：把 sub_topic 记录 + 统计明细拼成 TopicCard 需要的 props
// computed 依赖 subs 与 stats，任一变化（如 AI 改写后重拉）卡片都会自动刷新
const subCards = computed(() => {
  // 逐个把后端记录翻译成"卡片模型"，模板里不用再做任何判断
  return subs.value.map(s => {
    // 取配色：下没有 g01_xxx 这种 label 了，按 order_idx 轮转配色
    const c = colorForSub(s);
    // 从 stats.subTopics 数组里查这个子图的统计
    const subStats = (stats.value?.subTopics || []).find(x => x.id === s.id) || {};
    // 卡片模型：id 用于点击回传，统计用于胶囊，badge/color 用于视觉标识
    return {
      // 子主题 id：进入图谱、跳文档管理都要带上它
      id: s.id,
      // 卡片标题用子主题名（用户可改，改完 saveSub 后这里自动跟着变）
      name: s.name,
      // 描述缺失时给空串，避免卡片上渲染出 undefined
      desc: s.description || '',
      // 图谱标识（兼容旧数据用），点卡片进图谱时会用到
      neo4jLabel: s.neo4jLabel,
      // 卡片主色：由 colorForSub 按排序号轮转决定，保证三处页面同色
      color: c.color,
      // 徽标：优先用 LLM 在创建/拆子主题时定的字（用户需求：这个字不应写死，
      // 而应由 LLM 根据子主题来定，在创建环节搞好）。图标取 sub_topic.icon，
      // stats 里也带了同一份，取任一即可（这里先读 subs 再回退 stats）。
      badge: s.icon || subStats.icon || c.badge,
      // 实体数：缺统计时兜 0，数字块不能出现空值
      entities: subStats.entities || 0,
      // 关系数
      relations: subStats.relations || 0,
      // 文档数
      docs: subStats.docs || 0,
      // 文本块数（chunk）
      chunks: subStats.chunks || 0,
      // 是否系统子主题（「其他」）：卡片上会打"默认"标记
      isSystem: !!s.isSystem
    // 单个卡片模型结束
    };
  // 所有子主题映射完毕，得到卡片数组
  });
});

/* 总图横卡的统计（带 key 的可点：跳洞察页对应 tab；范围=主题总图）
   用户需求："总图和子图的胶囊还要加个块，用来显示块统计数" */
// 总图 4 个数字：与 Hero 的区别是多一个"块"，范围固定为整个主题
const totalStats = computed(() => [
  // 总图实体数：点击进洞察页 entities tab，范围是整个主题
  { value: stats.value?.totalEntities || 0, label: '实体', key: 'entities' },
  // 总图关系数：点击进 relations tab
  { value: stats.value?.totalRelations || 0, label: '关系', key: 'relations' },
  // 总图文档数：点击跳文档管理页（比洞察页列表更直接）
  { value: stats.value?.totalDocs || 0,      label: '文档', key: 'docs' },
  // 总图文本块数：key='chunks' 进洞察页 chunks tab
  { value: stats.value?.totalChunks || 0,    label: '块',   key: 'chunks' }
// 总图数字块数组结束
]);
/**
 * subCardStats —— 子图卡的统计胶囊（带 key 可点）。
 * 点"实体/关系/文档/块"→ 跳洞察页对应 tab，范围锁定该子图（subTopicId 由 onCardStat 带上）。
 * 用户需求："子主题卡片除了实体、关系的胶囊统计，加个文档" + "总图和子图还要加个块"。
 */
function subCardStats(m) {
  // 返回 4 个胶囊：value 是数字，key 决定点击后落到洞察页的哪个 tab
  return [
    // 实体胶囊
    { value: m.entities,   label: '实体', key: 'entities' },
    // 关系胶囊
    { value: m.relations,  label: '关系', key: 'relations' },
    // 文档胶囊：点它跳的是文档管理页（onCardStat 里做了分流）
    { value: m.docs,      label: '文档', key: 'docs' },
    // 文本块胶囊
    { value: m.chunks,    label: '块',   key: 'chunks' }
  // 4 个胶囊数组结束，交给 TopicCard 的 stats prop
  ];
}

/* 列数改由 CSS auto-fit 自适应（每卡最少 520px，放得下 3 列否则 2 列） */

/* ============================================================================
 * 配色字典（同款）
 * ============================================================================
 * 00=总图金色 01=人物蓝 02=地点绿 03=品种粉 04=历史紫 05=岭南橙 06=产业青
 * ============================================================================ */
const SUB_COLOR = {
    // 00：总图专用（金色高亮 + 徽标"总"），与子图的冷色系区分开
    '00': { gradient: 'linear-gradient(150deg, #4a3873 0%, #2c3e6b 45%, #1f6feb 100%)', color: '#ffd257', badge: '总' },
    // 01：人物蓝，第 1 个子主题用
    '01': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#4fa3ff', badge: '1' },
    // 02：地点绿
    '02': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#3ecf6a', badge: '2' },
    // 03：品种粉
    '03': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#ff7eb6', badge: '3' },
    // 04：历史紫
    '04': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#b28dff', badge: '4' },
    // 05：岭南橙
    '05': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#ff9f43', badge: '5' },
    // 06：产业青；超过 6 个子主题后从 01 重新轮转
    '06': { gradient: 'linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%)', color: '#4dd0c4', badge: '6' }
// 配色字典结束：key 是两位序号，value 是该档的主色与默认徽标
};
/**
 * colorForSub —— 配色：不再有 g01_xxx 这种 label，改用 order_idx 轮转。
 *
 * 背景：/每个子主题独占一个 LightRAG 容器，label 形如 g01_xxx，
 * 所以配色可以从 label 前缀解析。全项目只有一个 workspace（all_topics），
 * 子主题只是 sub_topic 表里的一行，于是配色只能按排序号轮转。
 *
 * 为什么不随机：同一子图在主题页/图谱页/洞察页三处必须同色，
 * 随机的话每次刷新颜色都会变，用户会以为是不同子图。
 */
// 可轮转的配色键集合：故意不含 '00'（总图专用色），子图只在 6 色里循环
const COLOR_KEYS = ['01', '02', '03', '04', '05', '06'];
// 按子主题算出卡片要用的主色与徽标字，主题页/图谱页/洞察页三处共用同一套规则
function colorForSub(sub) {
    // 排序号是配色的唯一依据；老数据没有 orderIdx 时按 0 处理，保证不会算出 NaN
    const idx = (sub && sub.orderIdx != null) ? Number(sub.orderIdx) : 0;
    // 取模轮转（0 → '01'，1 → '02' …… 5 → '06'，6 又回到 '01'）
    const key = COLOR_KEYS[Math.abs(idx) % COLOR_KEYS.length];
    // 取配色条目；万一 key 异常（如 orderIdx 是脏字符串）就退回 01，不让卡片无色
    const c = SUB_COLOR[key] || SUB_COLOR['01'];
    // 徽标兜底：正常路径是 sub_topic.icon（LLM 按子主题定的字）。
    // 只有存量数据没 icon 时才用"名字首字"，而不是原来写死的序号 1~6
    // —— 用户明确要求这个字不能写死，兜底也该跟子主题本身相关。
    const nm = (sub && sub.name ? String(sub.name) : '').trim();
    // Array.from 按码点切分，避免 emoji / 生僻字被截成半个字符
    const fallbackBadge = nm ? Array.from(nm)[0] : c.badge;
    // 只暴露卡片真正需要的两个字段，避免把整份配色字典漏到模板里
    return { color: c.color, badge: fallbackBadge };
}

/*
 * 数据加载三件套（loadTopic / loadSubs / loadStats）在 onMounted 里并发发起：
 *   loadTopic → Hero 标题与简介；loadSubs → 子图卡片；loadStats → 所有数字块。
 * 三者互不依赖，任何一个失败都不该拖垮整页，所以各自 try 各自兜底。
 */
async function loadTopic() {
    // 单独 try：主题接口挂了就保持 topic=null，页面停在"加载中"
    try {
        // fetch 主题详情：await 挂起直到后端返回，不阻塞页面渲染占位
        const r = await fetch(`/api/topics/${encodeURIComponent(topicId.value)}`);
        // 解析 JSON 响应体（fetch 只管 HTTP 层，业务结果在 body 里）
        const j = await r.json();
        // j.ok 为 false 说明后端没查到该主题，保持 topic=null 让页面停留"加载中"
        if (j.ok) topic.value = j.topic;
    // 网络异常同样静默：页面已有"加载中"兜底，不额外弹错
    } catch {}
}
// 拉子主题列表：子图卡片的唯一数据源，AI 改写/抽屉增删之后都会再调它
async function loadSubs() {
    // 子主题接口失败时保留原列表，至少不会让已渲染的卡片突然消失
    try {
        // 拉取该主题下的子主题列表（子图卡片的数据源）
        const r = await fetch(`/api/topics/${encodeURIComponent(topicId.value)}/sub_topics`);
        // 解析返回体：ok 与 sub_topics 数组都在这里
        const j = await r.json();
        // j.sub_topics 可能缺失（空主题），用 || 兜底为空数组再逐个挂草稿字段
        if (j.ok) subs.value = (j.sub_topics || []).map(normalizeSub);
    // 失败静默：空主题与请求失败在 UI 上都表现为"没有子图"
    } catch {}
}
/**
 * normalizeSub —— 给每个子主题挂上"抽屉里可编辑的草稿字段"。
 *
 * 为什么不在模板里直接 v-model="s.name"：
 *   1) 用户改了一半又不想保存时，需要能"还原"回库里的值；
 *   2) 保存请求发出前不应该影响卡片上的显示（卡片读 s.name）。
 * 所以额外开 _name / _desc 两个草稿字段 + _saving / _aiBusy 两个 loading 标记。
 */
function normalizeSub(s) {
    // 返回值是"原记录 + 草稿字段"的浅拷贝，原对象不动，便于随时丢弃草稿
    return {
        // 先摊平原记录（id / name / description / orderIdx / icon / isSystem 等）
        ...s,
        // 名称草稿：抽屉输入框绑它，保存成功前不影响卡片标题
        _name: s.name || '',
        // 描述草稿：同理，避免边打字边改卡片
        _desc: s.description || '',
        // 单条保存的 loading：抽屉里对应行显示转圈
        _saving: false,
        // 单条 AI 改写的 loading：防止同一行被连点多次
        _aiBusy: false
    // 草稿对象结束：_name/_desc 供抽屉编辑，_saving/_aiBusy 控制行内 loading
    };
}
// 拉主题统计：Hero 与总图、子图卡上的所有数字块都靠它（失败时统一显示 0）
async function loadStats() {
    // 统计接口挂了只是数字显示 0，不该阻断主题详情
    try {
        // 拉取主题统计（实体/关系/文档/块数量），驱动 Hero 与卡片的数字块
        const r = await fetch(`/api/topics/${encodeURIComponent(topicId.value)}/stats`);
        // 解析统计返回体
        const j = await r.json();
        // 统计接口失败不致命：保持 stats=null，数字块显示 || 兜底的 0
        if (j.ok) stats.value = j;
    // 异常同样静默，页面靠 0 兜底继续可用
    } catch {}
}

/* ============================================================================
 * 行为
 * ============================================================================
 * enter(sub) / enterTotal() —— 点击子图卡 / 总图谱卡 → 跳 GraphView
 * goQuery() —— 跳 QueryView（带 ws 参数，路由兼容）
 * goInsights() —— 点 Hero 数字块 → 进洞察页（实体/关系/文档/块 列表）
 * goDocsOfTopic / goDocsOfSub —— 卡片上的"文档管理"按钮
 * ============================================================================ */
/**
 * 页面级跳转统一新开页签（用户明确要求：所有页面跳转开新页签）
 */
function openTab(path) {
    // 拼成"当前站点 + hash 路由"再新开页签：hash 路由下直接 window.open('/doc') 会丢应用上下文
    window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}
// 点某个子图卡：进该子图的图谱（带 topicId 回源主题 + subTopicId 限定范围）
function enter(sub) {
    // ：不再依赖 sub_topic.neo4j_label（那是 每子主题一个容器的遗留字段）。
    // GraphView 认的是 ?topicId + ?subTopicId 这对参数（优先级高于路由上的 :ws）。
    openTab('/graph/' + encodeURIComponent(sub.id)
        // 带上 topicId，图谱页据此回源到本主题（面包屑/返回按钮要用）
        + '?topicId=' + encodeURIComponent(topicId.value)
        // 带上 subTopicId，图谱只渲染这个子图的实体与关系
        + '&subTopicId=' + encodeURIComponent(sub.id));
}
// 点总图横卡：进整个主题的大图（不传 subTopicId = 不过滤子图）
function enterTotal() {
    // 总图卡：进本主题的大图（不带 subTopicId = 不按子图过滤）
    openTab('/graph/' + encodeURIComponent(topicId.value)
        // 只带 topicId，等价于"全主题范围"
        + '?topicId=' + encodeURIComponent(topicId.value));
}
// Hero 上的"向 AI 提问"按钮：进问答页并默认锁定本主题
function goQuery() {
    // 进问答页：默认当前主题（问答页内可随时切换主题/子图）
    openTab('/query?topicId=' + encodeURIComponent(topicId.value));
}
/* Hero 数字块点击分发（用户要求：实体/关系/文档 → 洞察页对应 tab；
   "子图"不跳转，只滚动聚焦到下方子图网格） */
// Hero 数字块的点击分发器：子图滚屏，其余三种跳洞察页
function onHeroStat(s) {
  // 防御：没传统计对象或没有 key 时无法判断去向，直接忽略
  if (!s || !s.key) return;
  // 点的是"子图"数字块 → 不跳页，滚到下面看卡片
  if (s.key === 'subs') {
    // 滚动到子图区（scrollIntoView 平滑滚动 + 稍微上移一点留白）
    if (subGridRef.value) {
      // block:'start' 让子图标题贴到视口顶部，用户能立刻看到标题与卡片
      subGridRef.value.scrollIntoView({ behavior: 'smooth', block: 'start' });
    }
    // 滚动完就结束，不再走下面的跳转逻辑
    return;
  }
  // 实体 / 关系 / 文档 → 洞察页对应 tab（范围 = 主题总图）
  goInsightsTab(s.key, '');
}
// 总图 / 子图卡上的统计胶囊点击：跳洞察页对应 tab
// subId 非空时范围锁定该子图（子图卡传入其 id）
// 胶囊 key = 洞察页 tab key（entities/relations/docs/chunks），直接透传
// 卡片统计胶囊的点击分发器：文档走文档管理页，其余进洞察页对应 tab
function onCardStat(s, subId) {
  // 防御：没有 key 就不知道该去哪个 tab
  if (!s || !s.key) return;
  // 「文档」胶囊：跳文档管理页比跳洞察页更直接（用户要看的是文件列表）。
  // 子图卡点"文档"时带上 subTopicId，预选该子图；总图卡点"文档"只带 topicId。
  if (s.key === 'docs') {
    // 文档胶囊走专门的文档页跳转（不是洞察页）
    goDocsOfSubId(subId);
    // 处理完直接返回，避免重复跳转
    return;
  }
  // 其余胶囊（实体/关系/块）统一进洞察页对应 tab；总图卡 subId 为空串
  goInsightsTab(s.key, subId || '');
}
/* 洞察页跳转（带 tab 与范围参数） */
function goInsightsTab(tab, subId) {
  // 用 URLSearchParams 拼 query，自动处理编码，避免特殊字符破坏 URL
  const params = new URLSearchParams();
  // 目标 tab 必传：entities / relations / docs / chunks
  params.set('tab', tab);
  // 只有限定子图时才带 subTopicId；不带 = 整个主题范围
  if (subId) params.set('subTopicId', subId);
  // 新开页签进洞察页，路径里的 topicId 需要编码防止特殊字符打断路由
  openTab('/topic/' + encodeURIComponent(topicId.value) + '/insights?' + params.toString());
}
/*
 * goUpload —— 用户最新要求：
 *   "主题页点击下方上传文档按钮，跳转不对，不应该跳到主题页，
 *    而是跳到文档管理页，并弹出上传文档框，且主题写好从哪过主题跳过来的"
 *   + "如果从文档管理页点击上传文档，里面的主题，子主题应该默认写上当前筛选情况"
 *
 *   实现：跳到 /doc?topicId=xxx&upload=1&subTopicId=yyy
 *     - topicId/subTopicId 让 DocView 预选主题 + 子主题
 *     - upload=1 让 DocView 自动打开上传弹窗
 */
function goUpload() {
    // 拼参数表：让 DocView 一进去就"主题已选、弹窗已开"
    const params = new URLSearchParams();
    // 预选当前主题，省得用户在上传弹窗里再挑一遍
    params.set('topicId', topicId.value || '');
    // 当前总图卡对应"全部子主题"——不传 subTopicId，由 DocView 决定
    params.set('upload', '1');
    // 新开页签进文档管理页，DocView 的 onMounted 会读 upload=1 自动弹窗
    openTab('/doc?' + params.toString());
}
// 底部"创建新主题"按钮：新开页签进入新建页
function goNew() {
    // 新建主题是独立空白页，不需要带任何上下文
    openTab('/topic/new');
}
// 底部"返回首页"按钮：这一处刻意不新开页签，语义是"退回上一级"
function goHome() {
    // "返回"按钮语义，原地跳
    router.push('/');
}

/**
 * 文档管理按钮（总图卡上点）：
 *   跳文档管理页并预选当前主题；不预选子主题（=主题总图范围）
 */
function goDocsOfTopic() {
    // 只带 topicId：进文档页后筛"本主题全部子主题"
    openTab('/doc?topicId=' + encodeURIComponent(topicId.value));
}
/**
 * 文档管理按钮（子图卡上点）：
 *   跳文档管理页并预选主题 + 当前子主题
 */
function goDocsOfSub(m) {
    // 带 topicId 保证主题下拉已选
    openTab('/doc?topicId=' + encodeURIComponent(topicId.value)
        // 再带 subTopicId，文档页会预选该子主题，直接看到这一子图的文件
        + '&subTopicId=' + encodeURIComponent(m.id));
}
/**
 * 按子主题 id 跳文档管理页（subId 为空 = 主题总图范围）。
 * 「文档」统计胶囊点击走这里：用户点数字是想看文件，不是想看图。
 */
function goDocsOfSubId(subId) {
    // 先拼出主题级 URL（此时范围还是整个主题）
    let url = '/doc?topicId=' + encodeURIComponent(topicId.value);
    // 只有点了子图卡的文档胶囊才追加子主题条件
    if (subId) url += '&subTopicId=' + encodeURIComponent(subId);
    // 新开页签进文档管理页
    openTab(url);
}

/* ============================================================================
 * 主题/子主题 AI 改写 + 编辑
 * ============================================================================
 *
 * 设计目标（用户反复要求）：
 *   1. 主题描述可被 LLM 生成（AI 改写）+ 用户随时可手动改写后保存
 *   2. 子主题描述可被 LLM 重新生成（一次性改写全部）
 *   3. 子主题列表可被 LLM 重新生成（用户在 prompt 提示下重建；当前简化为"用户自编辑名字"）
 *
 * 关键：
 *   - 调用 useTopics.js 里的 patch* / suggest* 函数；不直连 fetch
 *   - 保存成功后立刻刷新主题 + 子主题列表，让卡片立即反映
 * ============================================================================ */
function startEditDescription() {
  // 进入编辑模式：用当前 description 作为初值
  editingDescriptionText.value = (topic.value && topic.value.description) || '';
  // 打开编辑面板（模板里 v-if="editingDescription" 控制显示）
  editingDescription.value = true;
}
// 放弃本次描述编辑：关面板 + 清草稿，不触碰后端数据
function cancelEditDescription() {
  // 关掉面板：不写后端，等于丢弃本次修改
  editingDescription.value = false;
  // 同时清掉草稿，下次打开时重新从 topic.description 取初值，不会残留已放弃的文本
  editingDescriptionText.value = '';
}
/**
 * saveDescription —— 用户改完文本后点保存。
 * 走 PATCH /api/topics/{id}，后端只支持 title / description；title 也允许一并改。
 */
async function saveDescription() {
  // 主题还没加载完就点保存：直接忽略，避免 PATCH 空地址
  if (!topic.value) return;
  // 点亮保存按钮 loading，防止重复提交
  savingDescription.value = true;
  // 请求可能失败，必须整体兜住
  try {
    // PATCH 描述到后端；await 挂起期间按钮保持 loading
    const r = await apiPatchTopic(topic.value.id, {
      // 空字符串也允许提交 = 用户主动清空描述
      description: editingDescriptionText.value || ''
    });
    // r.ok 为 false 说明后端校验失败（如主题已删），本地 topic 保持原数据不变
    if (r && r.ok && r.topic) {
      // 用后端返回的权威值覆盖本地，保证与库一致
      topic.value = r.topic;
    }
    // 无论成功失败都退出编辑模式（失败已有 error 提示，不再留在编辑态）
    editingDescription.value = false;
  // 网络异常（断网/超时）
  } catch (e) {
    // 网络异常等：弹错误提示，用户文本不丢（textarea 内容未动）
    ElMessage.error('保存失败：' + (e.message || e));
  // finally 保证按钮不会卡在 loading
  } finally {
    // 无论成败都关闭 loading，否则按钮永久禁用
    savingDescription.value = false;
  }
}
/**
 * aiRewriteDescription —— 让 LLM 生成/改写主题描述；放到 textarea 让用户微调 → 保存。
 */
async function aiRewriteDescription() {
  // 主题未加载时无从取 title，直接忽略点击
  if (!topic.value) return;
  // 点亮 AI 按钮 loading，防止用户连点触发多次 LLM 调用
  aiBusy.value = true;
  // LLM 调用耗时长且可能失败（超时/配额），必须 try 兜住
  try {
    // 调 LLM 建议接口：基于主题标题生成一段描述；await 挂起等待 LLM 返回
    const r = await apiSuggestTopicDesc(topic.value.title || '', '');
    // r.description 为空说明 LLM 没给出可用文本，不覆盖用户正在编辑的内容
    if (r && r.ok && r.description) {
      // 只填入 textarea 草稿，用户可继续微调
      editingDescriptionText.value = r.description;
      // 不自动保存；让用户在面板里点"保存"
    }
  // LLM 侧异常
  } catch (e) {
    // LLM 调用失败（超时/配额等）：提示错误，编辑面板保持原样
    ElMessage.error('AI 改写失败：' + (e.message || e));
  // 无论成败都要放掉按钮 loading
  } finally {
    // 恢复按钮可点状态
    aiBusy.value = false;
  }
}
/**
 * aiRewriteTopicsList —— 让 LLM 重新生成 N 个子主题（name + description）。
 * 把结果直接 PATCH 到现有 sub_topic 上（按顺序配对），用户可继续在 sub-grid 改名字。
 */
async function aiRewriteTopicsList() {
  // 主题未加载无从发起请求
  if (!topic.value) return;
  // 没有子主题就没法按顺序配对改写，先拦截并提示
  if (!subs.value.length) {
    // 用 warning 而非 error：这属于"前置条件未满足"，不是系统故障
    ElMessage.warning('当前主题还没有子主题，请先确认主题已创建好');
    // 直接结束，不发请求
    return;
  }
  // 点亮按钮 loading（与描述改写共用 aiBusy）
  aiBusy.value = true;
  // 生成 + 逐条写库整体耗时，异常路径多，统一兜住
  try {
    // 请求 LLM 一次性生成与现有子主题等量的 name/description 列表
    const r = await apiSuggestAllSubs(topic.value.id, {
      // count 传现有子主题数量，保证"改描述"而不是"增删子图"
      count: subs.value.length,
      // hint 留空：不额外给 LLM 方向性要求，让它按主题自己判断
      hint: ''
    });
    // r.sub_topics 不是数组说明后端生成失败，跳过写入保持原子主题列表
    if (r && r.ok && Array.isArray(r.sub_topics)) {
      // 按顺序配对 → 把 LLM 生成的 name/desc PATCH 回对应 sub_topic
      for (let i = 0; i < subs.value.length && i < r.sub_topics.length; i++) {
        // 当前要改写的本地子主题
        const target = subs.value[i];
        // LLM 生成的对应建议项
        const ai = r.sub_topics[i];
        // 单条写库单独包 try：一条失败不该让后面几条都不改
        try {
          // PATCH 单条：LLM 名字为空时保留原名（|| 兜底），避免清空
          await apiPatchSubTopic(topic.value.id, target.id, {
            // 名字优先用 LLM 给的；它没给就沿用原名，绝不能把名字写空
            name: ai.name || target.name,
            // 描述允许被清空（LLM 返回空串时按空处理）
            description: ai.description || ''
          });
        // 单条失败静默跳过，继续处理下一个子主题
        } catch (e) { }
      }
      // 主题徽标：后端顺带产出 topic_icon（与创建主题时同一契约），PATCH 主题落库并更新本地卡片
      if (r.topic_icon) {
        // 徽标更新失败不该影响已经成功的子主题改写
        try {
          // 把 LLM 定的徽标字写回主题
          await apiPatchTopic(topic.value.id, { icon: r.topic_icon });
          // 同步更新本地 topic，Hero/卡片不用等重拉就能显示新徽标
          topic.value.icon = r.topic_icon;
        // 徽标失败静默：子主题已改好，这部分属锦上添花
        } catch (e) { }
      }
      // 重新拉子主题
      await loadSubs();
    }
  // 整体请求失败（生成阶段就挂了）
  } catch (e) {
    // 整体请求失败（网络/后端异常）：提示用户，子主题列表不变
    ElMessage.error('AI 重建失败：' + (e.message || e));
  // finally 保证按钮恢复
  } finally {
    // 无论如何恢复按钮状态，避免永久 loading
    aiBusy.value = false;
  }
}
/**
 * aiRewriteAllSubDescs —— 对所有子主题并行触发"AI 改写描述"。
 * 不动子主题名字（名字是用户自定义的）；只刷 description。
 *
 * 注意：这是一个简单实现 —— 一次请求只调一次后端，逐条串行，
 * 因为后端目前只支持"按 sub_topic id 调一次"；
 * 后续可在后端加批量接口。
 */
async function aiRewriteAllSubDescs() {
  // 主题或子主题列表任一缺失都无法改写，直接返回
  if (!topic.value || !subs.value.length) return;
  // 点亮批量按钮 loading，期间其余入口按钮也被禁
  aiAllBusy.value = true;
  // 批量改写是"多次串行 LLM 调用"，整体异常与单条异常要分开处理
  try {
    // 顺序执行，避免一次性触发大量 LLM 请求阻塞后端
    for (const sub of subs.value) {
      // 单个子主题失败不该阻断其余，循环体内再包一层 try
      try {
        // 对单个子主题请求 LLM 生成描述；await 保证串行
        const r = await apiSuggestSubDesc(topic.value.id, sub.id, '');
        // r.description 为空说明该条没生成出可用文本，跳过保存
        if (r && r.ok && r.description) {
          // 自动保存：让 UI 立刻看到新描述
          await apiPatchSubTopic(topic.value.id, sub.id, {
            // 只改描述，名字保持用户自定义的版本
            description: r.description
          });
        }
      // 该条跳过，继续处理下一个子主题
      } catch (e) { }
    }
    // 全部处理完后统一重拉列表，让卡片描述立即刷新
    await loadSubs();
  // 外层兜底：理论上只有 loadSubs 之类循环外逻辑会抛
  } catch (e) {
    // 外层兜底：只有 for 之外的异常才会走到这
    ElMessage.error('AI 批量改写失败：' + (e.message || e));
  // finally 保证按钮恢复可点
  } finally {
    // 恢复批量按钮可点状态
    aiAllBusy.value = false;
  }
}

/* ============================================================================
 * 主题设置抽屉（子组件 TopicSettingsDrawer）
 * ============================================================================
 * 抽屉内部的提示词 / 子图 / 描述编辑逻辑全部在 TopicSettingsDrawer.vue 内，
 * 这里只负责打开入口、子图数据刷新回传与描述更新。
 * ============================================================================ */
// 抽屉组件引用（调 open() 打开）
const settingsDrawerRef = ref(null);
/** 打开设置抽屉；targetTab 可选（prompt|subs|desc），URL ?settings=prompt 会带上 */
function openSettings(targetTab) {
  // 先判空：抽屉组件可能尚未挂载（如首屏 200ms 内触发），直接调用会报 undefined
  settingsDrawerRef.value && settingsDrawerRef.value.open(targetTab);
}
/** 子图数量调整 / 新增成功后由抽屉回调：重拉子主题列表 + 统计 */
async function refreshSubsData() {
  // 子图有增删，卡片数据必须重拉，否则页面与库不一致
  await loadSubs();
  // 子图数量变了，Hero 与总图的数字块也要跟着更新
  await loadStats();
}
/** 总图描述保存成功：用后端返回的最新 topic 更新 Hero 副标 */
function onDescSaved(t) {
  // 有返回才覆盖；空值不写入，避免把已加载的 topic 清成 null 导致整页消失
  if (t) topic.value = t;
}


/* ============================================================================
 * 生命周期
 * ============================================================================ */
// 首屏并发拉三份数据：不 await，谁先回来谁先渲染，缩短白屏时间
onMounted(() => {
    // 主题详情（Hero 标题/简介）
    loadTopic();
    // 子主题列表（子图卡片）
    loadSubs();
    // 统计（所有数字块）
    loadStats();
});

// 接收 URL ?focusSub=1 自动滚动到下方子图区（首页"子图"统计按钮跳进来触发）
// 接收 URL ?settings=prompt 自动打开主题设置抽屉并落到"抽取提示词"tab
// （文档管理页"模板"列点值跳进来触发）
onMounted(() => {
  // 延迟 200ms：等首屏渲染完成再滚动/开抽屉，否则 DOM 还没就位
  setTimeout(() => {
    // URL 解析可能抛错（hash 结构异常），包 try 避免影响页面其余逻辑
    try {
      // 兼容两种 URL 形态：正常的 search（?a=b）与 hash 路由里的 query（#/path?a=b）
      const usp = new URLSearchParams(window.location.search || window.location.hash.split('?')[1] || '');
      // focusSub=1 且子图区已渲染 → 滚动聚焦到子图网格
      if (usp.get('focusSub') && subGridRef.value) {
        // 平滑滚到子图区顶部，与 Hero 上"子图"数字块的点击行为保持一致
        subGridRef.value.scrollIntoView({ behavior: 'smooth', block: 'start' });
      }
      // settings=prompt 是文档管理页"模板"列的约定参数 → 自动打开抽屉并定位提示词 tab
      if (usp.get('settings') === 'prompt') {
        // 抽屉内部负责切换到 prompt tab
        openSettings('prompt');
      }
    // URL 解析异常静默忽略，不能让"自动开抽屉"这种便利功能破坏首屏
    } catch (_) {}
  // 200ms 足够让子组件挂载（settingsDrawerRef 有值）
  }, 200);
});
</script>

<style scoped>
/* ============ 页面根容器（三层渐变背景） ============ */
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

/*
 * "专题子图"小标题：用户最新要求"标题字太小，两倍"
 * 16 → 28，渐变竖条 + 副标字体同步调大
 */
.sub-title {
    display: flex; align-items: baseline; gap: 12px;
    font-size: 28px; font-weight: 800;
    color: #0f1a2a;
    letter-spacing: .5px; padding-left: 8px; margin-top: 6px;
    line-height: 1.4;
}
.sub-title span { font-size: 16px; font-weight: 500; color: #6b7a8f; }
.topic-page .loading {
    padding: 80px 20px;
    text-align: center;
    color: #888;
}

/* ==== 主题简介 inline 编辑面板（折叠展开） ==== */
.desc-edit {
    max-width: 1280px;
    margin: -6px auto 8px;
    padding: 14px 18px;
    background: rgba(255,255,255,.92);
    border: 1px solid #dbe1ed;
    border-radius: 10px;
    box-shadow: 0 4px 14px rgba(31,45,61,.10);
}
.desc-edit-row {
    display: flex;
    align-items: center;
    margin-bottom: 6px;
}
.desc-edit-label {
    font-size: 12px;
    color: #6b7a8f;
}
.desc-edit-actions {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-top: 8px;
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

/* "专题子图"小标题：详细定义见前文（首页顶部），这里保留 ::before 渐变竖条 */
.sub-title::before {
    content: ''; display: inline-block;
    width: 6px; height: 28px; border-radius: 3px;
    background: linear-gradient(180deg, #1f6feb, #9333ea);
    align-self: center;
}

/* 子图网格：自适应列数。
   用户要求："如果胶囊位置够，就一行三个子主题卡片，如果不够才是两个。适当紧凑"。
   minmax(360px, 1fr) + auto-fit：
     - 容器 ≥ ~1100px → 一行 3 张
     - 740~1100px        → 一行 2 张
     - < 740px           → 1 张
   阈值从 520 降到 360 是因为卡片内胶囊已经压缩过（4 个统计 + 文档管理 + 进入），
   360px 宽仍能一行放下不换行；再窄就交给 flex 自然撑开。 */
.sub-grid { display: grid; gap: 10px; margin: 0; grid-template-columns: repeat(auto-fit, minmax(360px, 1fr)); }
@media (max-width: 760px) {
    .sub-grid { grid-template-columns: 1fr; }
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

/* 主题设置抽屉内部样式（.stp-* 系列）已迁移到 components/topic/TopicSettingsDrawer.vue */
</style>
