<!--
  DocDetailView.vue —— EasyGraph 文档详情页（新页签打开）
  ------------------------------------------------------------
  路由：/doc/:id（:id = topic_file 主键）?tab=origin|chunks|entities|relations
  数据：GET /api/docs/{id}/detail
  用途（用户要求）：点文档管理中某行后新开页签进入，能看到
    - 文档元数据（主题 / 子主题 / 阶段 / 进度）
    - 该文档在克隆图中产生的 实体列表 / 关系列表
    - 该文档涵盖的 块 列表（chunk id）
    - 块的正文文本（用户要求"应该是块文本而不是块名称"）
  设计：4 个并列页签（原文 / 块 / 实体 / 关系）
    - 块 / 实体 / 关系 三页签都用 InsightListView 共享组件（用户要求"统一布局"）
    - 默认每页 10 条，可选页大小（用户要求"10行默认，可选一页多少行"）
  字号：用户要求"字体太小，调大" → 摘要卡、页签标题、内容均放大
-->
<template>
  <div class="dd-page">
    <!-- 第一行：菜单工具栏（筛选 + 按钮），所有可操作元素都在一行 -->
    <div class="dd-toolbar">
      <el-button size="default" @click="goBack">‹ 返回文档管理</el-button>
      <div class="lbl">主题</div>
      <el-select v-model="filter.topicId" placeholder="全部主题" clearable filterable size="default" style="width:180px" @change="onTopicChange">
        <el-option v-for="t in topics" :key="t.id" :label="t.title" :value="t.id" />
      </el-select>
      <div class="lbl">子主题</div>
      <el-select v-model="filter.subTopicId" placeholder="全部子主题" clearable :disabled="!filter.topicId" size="default" style="width:180px">
        <el-option v-for="s in subTopics" :key="s.id" :label="s.name" :value="s.id" />
      </el-select>
      <div class="lbl">文档</div>
      <el-select :model-value="props.id" placeholder="切换文档" filterable size="default" style="width:320px" @change="switchDoc">
        <el-option v-for="d in docsForSwitch" :key="d.id" :label="d.filename" :value="d.id" />
      </el-select>
      <span class="spacer"></span>
      <el-button size="default" type="primary" @click="download">⬇ 下载原文</el-button>
      <el-button size="default" @click="loadDetail">🔄 刷新</el-button>
    </div>

    <!-- 第二行：文档名 + 文件格式 + 关键摘要 -->
    <div v-if="data && data.file" class="dd-titlebar">
      <span class="title-icon">📄</span>
      <span class="title-name">{{ data.file.filename }}</span>
      <span v-if="data.file && data.file.filename" :class="['fmt', 'fmt-' + fileExt(data.file.filename)]">{{ fileExt(data.file) }}</span>
    </div>

    <!-- 加载 / 错误 -->
    <div v-if="loading" class="empty">加载中…</div>
    <div v-else-if="!data" class="empty">
      <div class="empty-icon">📄</div>
      <div class="empty-text">未找到该文档</div>
      <div class="empty-hint">它可能已被删除，或文档 id 不正确</div>
    </div>

    <template v-else>

      <!--
        顶部摘要卡：4 列（文档 / 主题 / 子主题 / 抽取段落）
          - 文档卡 / 抽取段落卡 → 切页签 (origin / chunks)
          - 主题 / 子主题 → 跳主题页 / 子图谱
          - 全部可点击（用户要求"卡片能点击跳转"）
        用户最新要求：
          - "卡片太高，高度收窄一点，原来的 2/3 就够了"
          - "宽度应该一样，四等分屏幕宽度自适应"
          - "鼠标悬停是卡片转深色"
        实现：padding 14x16 → 10x12（约 2/3），grid-template-columns repeat(4, 1fr) 四等分
      -->
      <div class="dd-summary">
        <div class="s-cell clickable" title="点击查看原文" @click="activeTab = 'origin'">
          <div class="s-lbl">文档</div>
          <div class="s-val">{{ data.file.filename }}</div>
          <div class="s-sub">{{ fmtTime(data.file.updatedAt) }}</div>
        </div>
        <div class="s-cell clickable" title="进入该主题图谱" @click="goTopic">
          <div class="s-lbl">主题</div>
          <div class="s-val"><span class="link">{{ data.topic && data.topic.title || data.file.topicId }}</span></div>
          <div class="s-sub">{{ data.topic && data.topic.description || '（无描述）' }}</div>
        </div>
        <!--
          子主题摘要卡 —— 用户最新要求：
            - 描述文字"不要写点击进入子图图谱，写主题页里面子图的描述文字"
            - 字号"文件、主题、子主题、抽取段落这些字太小，调大"
          显示子主题描述（来自后端 /api/docs/{id}/info 的 subTopicDescription），
          没有描述时显示"该子主题未提供描述"。
        -->
        <div class="s-cell clickable" :title="data.subTopicName ? '进入该子图图谱' : ''" @click="data.subTopicName && goSubGraph()">
          <div class="s-lbl">子主题</div>
          <div class="s-val">
            <span v-if="data.subTopicName" class="link">{{ data.subTopicName }}</span>
            <span v-else class="dim">未细分（主题总图）</span>
          </div>
          <!--
            显示子主题的描述（不是"点击进入..."的操作提示）：
              优先用 data.subTopicDescription（来自 /api/docs/{id}/info）
              兜底：显示"该子主题暂未提供描述"
          -->
          <div class="s-sub">
            {{ data.subTopicDescription || (data.subTopicName ? '该子主题暂未提供描述' : '并集（所有子图）') }}
          </div>
        </div>
        <div class="s-cell clickable" title="点击查看抽取段落" @click="activeTab = 'chunks'">
          <div class="s-lbl">抽取段落</div>
          <div class="s-val">{{ data.chunkCount || 0 }} 段</div>
          <div class="s-sub">{{ data.entityCount || 0 }} 个实体 · {{ data.relationCount || 0 }} 条关系</div>
        </div>
      </div>

      <!--
        四个页签：原文 / 块 / 实体 / 关系
          - 块 / 实体 / 关系 三页签都用 InsightListView 共享组件
            （用户最新："块、实体、关系都设置为10行默认，可选一页多少行"）
        字号：用户要求"页签字体太小，调大"
      -->
      <div class="dd-tabs">
        <div
          v-for="t in tabs"
          :key="t.key"
          :class="['tab', { active: activeTab === t.key }]"
          @click="activeTab = t.key">
          {{ t.label }}<template v-if="t.count != null">（{{ t.count }}）</template>
        </div>
      </div>

      <div class="dd-body">
        <!--
          原文页签：Markdown 渲染（用户要求"用 Markdown 格式显示原文"）
          这是用户要求"图谱点击实体/关系右侧弹窗下面查看原文按钮"应该跳到的页签
        -->
        <div v-if="activeTab === 'origin'" class="origin-view">
          <div v-if="!data.rawContent" class="empty-mini">暂无原文内容</div>
          <div v-else class="origin-md" v-html="renderedOrigin"></div>
        </div>

        <!--
          块列表：复用 InsightListView 共享组件（默认10行/页，可选页大小）
            - 用户要求"块/实体/关系三页签布局应该复用"
            - 用户要求"默认10行，可选一页多少行"
          @item-click 透传点击事件（块卡片非按钮 → 弹块详情）
        -->
        <div v-else-if="activeTab === 'chunks'">
          <InsightListView
              :items="data.chunkItems"
              :list-comp="ChunkList"
              layout="matrix"
              empty-text="该文档没有块"
              @item-click="onChunkClick" />
        </div>

        <!-- 实体列表：复用 InsightListView 共享组件（无点击事件，仅展示） -->
        <div v-else-if="activeTab === 'entities'">
          <InsightListView
              :items="data.entities"
              :list-comp="EntityList"
              layout="matrix"
              empty-text="没有实体" />
        </div>

        <!-- 关系列表：复用 InsightListView 共享组件（无点击事件，仅展示） -->
        <div v-else-if="activeTab === 'relations'">
          <InsightListView
              :items="data.relations"
              :list-comp="RelationGrid"
              layout="matrix"
              empty-text="没有关系" />
        </div>
      </div>

      <!-- 块详情弹窗（与主题洞察页同款） -->
      <el-dialog v-model="chunkDlgOpen" title="块详情" width="760px" :close-on-click-modal="true">
        <div v-if="chunkLoading" class="dlg-loading">加载中…</div>
        <div v-else-if="chunkInfo" class="dlg-body">
          <div class="dlg-sec">
            <div class="dlg-lbl">块编号</div>
            <div class="dlg-mono">{{ chunkInfo.chunkId }}</div>
          </div>
          <div class="dlg-sec">
            <div class="dlg-lbl">所属文档</div>
            <div v-if="!chunkInfo.docs || !chunkInfo.docs.length" class="dlg-dim">未匹配到文档记录</div>
            <div v-for="doc in chunkInfo.docs" :key="doc.id" class="dlg-doc">
              <span class="dd-name">{{ doc.filename }}</span>
              <span class="dd-topic">{{ doc.topicTitle }}</span>
              <span v-if="doc.subTopicName" class="dd-sub">{{ doc.subTopicName }}</span>
            </div>
          </div>
          <div class="dlg-sec">
            <div class="dlg-lbl">原文内容</div>
            <div class="dlg-text">{{ chunkInfo.content || '（暂无文本）' }}</div>
          </div>
          <div class="dlg-sec">
            <div class="dlg-lbl">该块涉及的实体（{{ (chunkInfo.entities || []).length }}）</div>
            <div v-if="!chunkInfo.entities || !chunkInfo.entities.length" class="dlg-dim">无</div>
            <div v-for="(e, i) in (chunkInfo.entities || [])" :key="i" class="dlg-ent">
              <span class="de-name">{{ e.name }}</span>
              <span class="de-type">{{ e.type }}</span>
            </div>
          </div>
          <div class="dlg-sec">
            <div class="dlg-lbl">该块涉及的关系（{{ (chunkInfo.relations || []).length }}）</div>
            <div v-if="!chunkInfo.relations || !chunkInfo.relations.length" class="dlg-dim">无</div>
            <div v-for="(r, i) in (chunkInfo.relations || [])" :key="i" class="dlg-rel">
              <span class="dr-src">{{ r.source }}</span>
              <span class="dr-rel">{{ r.rel || r.keywords || '' }}</span>
              <span class="dr-tgt">{{ r.target }}</span>
            </div>
          </div>
        </div>
      </el-dialog>
    </template>
  </div>
</template>

<script setup>
/* ============================================================
 * 导入区
 * ============================================================ */
// 从 vue 引入组合式 API
import { ref, computed, onMounted, watch } from 'vue';
// vue-router 4：路由 props（id 由路由 :id 注入）+ router 原地返回
import { useRoute, useRouter } from 'vue-router';
// 跨视图共享组件：实体/关系/块列表（用户要求 DocDetailView + TopicInsightsView 统一布局）
import ChunkList from '../components/ChunkList.vue';
import EntityList from '../components/EntityList.vue';
import RelationGrid from '../components/RelationGrid.vue';
// 共享"矩阵+分页"容器（用户要求"块/实体/关系都10行默认，可选页大小"）
import InsightListView from '../components/InsightListView.vue';
// 轻量 Markdown 渲染器（前端自写，不依赖第三方库）
import { renderMarkdown } from '../utils/markdown.js';

const router = useRouter();
const route = useRoute();

// 路由 props 注入的 id（topic_file 主键）
const props = defineProps({ id: { type: String, default: '' } });

// 详情原始响应（file/topic/subTopicId/subTopicLabel/chunks/chunkItems/entities/relations + *_count）
const data = ref(null);
// 加载态 / 错误态
const loading = ref(true);
/*
 * 当前激活的 tab —— 用户最新要求"点击进去详情应该默认打开原文卡片"
 * 默认值从 'chunks' 改为 'origin'（原文页签）；URL 上的 ?tab= 参数仍然优先
 */
const activeTab = ref('origin');
// 块详情弹窗状态（与主题洞察页一致）
const chunkDlgOpen = ref(false);
const chunkLoading = ref(false);
const chunkInfo = ref(null);
// 块"展开 / 收起"状态：key = chunkId
const expanded = ref({});

// ============== 文档切换器数据（主题 / 子主题 / 候选文档） ==============
// 主题列表（用于顶部下拉）
const topics = ref([]);
// 当前筛选的 主题 / 子主题
const filter = ref({ topicId: '', subTopicId: '' });
// 当前主题下的子主题列表
const subTopics = ref([]);
// 候选文档列表（按筛选条件过滤）
const docsForSwitch = ref([]);

// 进入页面后立刻取一次主题列表（默认全主题）
async function loadTopics() {
  try {
    const r = await fetch('/api/topics');
    const j = await r.json();
    if (j && j.ok) topics.value = j.topics || j.items || j.list || [];
  } catch (_) {}
}
// 主题切换 → 拉子主题 + 默认把当前 doc 主题设置上
async function onTopicChange(val) {
  filter.value.subTopicId = '';
  subTopics.value = [];
  if (!val) { docsForSwitch.value = []; return; }
  try {
    // 修正：后端端点是 /sub_topics（下划线），响应字段是 sub_topics（snake_case）
    // 之前写成 /sub-topics + j.subTopics 导致列表永远为空 → 预选子主题在下拉里
    // 找不到匹配项，只能显示 st_xxx 代号（用户要求"子主题筛选框显示名称而不是代号"）
    const r = await fetch('/api/topics/' + encodeURIComponent(val) + '/sub_topics');
    const j = await r.json();
    if (j && j.ok) subTopics.value = j.sub_topics || j.subTopics || j.items || j.list || [];
  } catch (_) {}
  refreshDocSwitch();
}
// 子主题或文子过滤变化时刷新文档下拉
function refreshDocSwitch() {
  const qs = new URLSearchParams();
  if (filter.value.topicId) qs.set('topicId', filter.value.topicId);
  if (filter.value.subTopicId) qs.set('subTopicId', filter.value.subTopicId);
  qs.set('pageSize', '100');
  fetch('/api/docs?' + qs.toString())
    .then(r => r.json())
    .then(j => { docsForSwitch.value = (j && j.files) || []; })
    .catch(() => { docsForSwitch.value = []; });
}
// 切换文档（关掉原页 → 开新页签）
function switchDoc(newId) {
  if (!newId || newId === props.id) return;
  // 用 window.open 走 hash 路由（新页签）
  const u = new URL(window.location.href);
  u.hash = '#/doc/' + encodeURIComponent(newId);
  window.open(u.toString(), '_blank');
}

// tab 列表（原文 / 块 / 实体 / 关系）—— 原文 tab 不显示数量
const tabs = computed(() => [
  { key: 'origin',    label: '原文', count: null },
  { key: 'chunks',    label: '块',     count: data.value?.chunkCount    || (data.value?.chunks    || []).length },
  { key: 'entities',  label: '实体',   count: data.value?.entityCount  || (data.value?.entities  || []).length },
  { key: 'relations', label: '关系',   count: data.value?.relationCount|| (data.value?.relations || []).length }
]);

/* ============================================================
 * URL ?tab=xxx 解析（用户最新要求）
 * ------------------------------------------------------------
 *   用户要求"图谱右侧原文按钮应该跳到原文页签，而不是块页签"。
 *   后端/前端通过 ?tab=origin 跳转进来时，直接置 activeTab = 'origin'，
 *   用户看不到中间的"块"页签一闪而过。
 *
 *   允许值：origin / chunks / entities / relations（其它忽略）
 * ============================================================ */
function resolveTabFromUrl() {
  const q = (route.query && route.query.tab) ? String(route.query.tab) : '';
  const allow = ['origin', 'chunks', 'entities', 'relations'];
  if (allow.includes(q)) activeTab.value = q;
}

// 原文 Markdown 渲染（用户要求"用 Markdown 格式显示原文"；用前端自带 renderMarkdown）
const renderedOrigin = computed(() => {
  const raw = data.value && data.value.rawContent;
  return raw ? renderMarkdown(raw) : '';
});

// 块详情弹窗（与主题洞察页 openChunk 一致）
async function openChunkDetail(c) {
  if (!c || !c.chunkId) return;
  chunkDlgOpen.value = true;
  chunkLoading.value = true;
  chunkInfo.value = null;
  try {
    const r = await fetch('/api/chunks/' + encodeURIComponent(c.chunkId) + '/detail');
    const j = await r.json();
    chunkInfo.value = j && j.ok ? j : null;
  } catch (e) {
    chunkInfo.value = null;
  } finally {
    chunkLoading.value = false;
  }
}
// 块卡片点击（捕获阶段拦截）
//   InsightListView 把原生 DOM 事件透传出来 → @click="$emit('itemClick', $event)"
//   这里：跳过"展开 / 收起"按钮（用户最新要求块卡自带展开按钮，点了不弹块详情）
//   按卡片其它区域 → 弹块详情
function onChunkClick(e) {
  if (e && e.target && e.target.closest && e.target.closest('button')) return;
  const card = e.target.closest('.cl-item');
  if (!card) return;
  const idx = Array.from(card.parentNode.children).indexOf(card);
  const chunks = data.value && data.value.chunkItems;
  if (chunks && chunks[idx]) openChunkDetail(chunks[idx]);
}

// "返回"是页面内的"‹ 返回"按钮，原地跳回文档管理
function goBack() { router.push('/doc'); }

// 点"主题"值 → 进入该主题的图谱（新页签）
function goTopic() {
  // 用户要求"主题和子主题卡片点击可进入对应图谱"：
  // 主题 → 该主题的总图（并集）图谱页
  const tid = data.value && data.value.file && data.value.file.topicId;
  if (!tid) return;
  const u = new URL(window.location.href);
  u.hash = '#/graph/g00_master_all?topicId=' + encodeURIComponent(tid);
  window.open(u.toString(), '_blank');
}
// 点"子主题"值 → 直接进入该子图（subTopicLabel 来自后端 enrich）
function goSubGraph() {
  const f = data.value && data.value.file;
  if (!f || !f.topicId) return;
  const u = new URL(window.location.href);
  if (f.subTopicLabel) {
    u.hash = '#/graph/' + encodeURIComponent(f.subTopicLabel) + '?topicId=' + encodeURIComponent(f.topicId);
  } else {
    u.hash = '#/topic/' + encodeURIComponent(f.topicId);
  }
  window.open(u.toString(), '_blank');
}

// 从文件名取后缀（无扩展名 → 'BIN'）
function fileExt(nameOrFile) {
  if (!nameOrFile) return 'BIN';
  const n = (nameOrFile && nameOrFile.filename) ? nameOrFile.filename : nameOrFile;
  const m = String(n).toLowerCase().match(/\.([a-z0-9]+)$/);
  return m ? m[1].toUpperCase() : 'BIN';
}

// 下载原文（用户最新要求："下载文件是我提供的 Markdown 文件"）
//   - 后端 Content-Disposition 已带 UTF-8 filename，这里再读一遍 response headers 优先用后端给的。
//   - 兜底用 data.file.filename（用户主动选择）。
async function download() {
  if (!props.id) return;
  const r = await fetch('/api/docs/' + encodeURIComponent(props.id) + '/download');
  if (r.ok) {
    const blob = await r.blob();
    // 优先用 Content-Disposition 头里的文件名；否则用详情页上的 filename
    let fileName = (data.value && data.value.file && data.value.file.filename) || (props.id + '.bin');
    const cd = r.headers.get('Content-Disposition') || '';
    const m = cd.match(/filename\*=UTF-8''([^;]+)/i) || cd.match(/filename="?([^";]+)"?/i);
    if (m && m[1]) {
      try { fileName = decodeURIComponent(m[1]); } catch (_) { fileName = m[1]; }
    }
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url; a.download = fileName;
    document.body.appendChild(a); a.click(); a.remove();
    URL.revokeObjectURL(url);
  } else {
    let msg = '下载失败';
    try { const j = await r.json(); msg = j.error || msg; } catch (_) {}
    alert(msg);
  }
}

// 友好的子主题 id 显示（"G01_xxx_people" 截成"xxx·people"）
function subLabel(subId) {
  if (!subId) return '';
  return subId.split('_').slice(1).join('·').slice(0, 16) || '子主题';
}

// 时间格式化（YYYY-MM-DD HH:mm）
function fmtTime(iso) {
  if (!iso) return '';
  try {
    const d = new Date(iso);
    const pad = n => (n < 10 ? '0' + n : '' + n);
    return d.getFullYear() + '-' + pad(d.getMonth()+1) + '-' + pad(d.getDate())
         + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
  } catch (_) { return String(iso); }
}

// 拉详情（/api/docs/{id}/detail）
async function loadDetail() {
  if (!props.id) { loading.value = false; return; }
  loading.value = true;
  try {
    const r = await fetch('/api/docs/' + encodeURIComponent(props.id) + '/detail');
    const j = await r.json();
    data.value = j && j.ok ? j : null;
    // 进入详情后：把当前主题 / 子主题填到切换器（仅在还没设置时）
    if (data.value && data.value.file) {
      if (!filter.value.topicId && data.value.file.topicId) {
        filter.value.topicId = data.value.file.topicId;
      }
      // 拉子主题
      if (filter.value.topicId && subTopics.value.length === 0) {
        await onTopicChange(filter.value.topicId);
        if (data.value.file.subTopicId) filter.value.subTopicId = data.value.file.subTopicId;
      }
      // 拉候选文档
      refreshDocSwitch();
    }
  } catch (e) {
    console.error('[DocDetailView] loadDetail failed:', e);
    data.value = null;
  } finally {
    loading.value = false;
  }
}

// 路由 id 变化（极少触发）也重拉
watch(() => props.id, (v) => { if (v) loadDetail(); });

// 进入页面立刻拉 + 解析 URL 上的 ?tab= 参数（用户最新要求"原文按钮跳原文页签"）
onMounted(() => { resolveTabFromUrl(); loadTopics(); loadDetail(); });

// 子主题下拉变化时刷新候选文档
watch(() => filter.value.subTopicId, () => refreshDocSwitch());
</script>

<style scoped>
/* ============================================================
 * 样式区：科技感设计（用户要求"太素太白，要有科技感，与 topic 页配色协调"）
 * 页面背景与首页/主题页同款三层渐变；卡片带彩色描边/光晕。
 * ============================================================ */
.dd-page {
  padding: 14px 20px 22px; height: 100%; overflow: auto; box-sizing: border-box;
  /* 与首页/主题页统一的三层渐变背景（风格协调） */
  background:
    radial-gradient(1200px 600px at 50% -6%, #c9dcf2 0%, rgba(201, 220, 242, 0) 68%),
    radial-gradient(900px 680px at 100% 104%, #c9e2d3 0%, rgba(201, 226, 211, 0) 62%),
    radial-gradient(840px 560px at 0% 102%, #dccdf0 0%, rgba(220, 205, 240, 0) 60%),
    linear-gradient(135deg, #e6edf7 0%, #e4e2f3 48%, #ece5f0 100%);
}
/* ===== 第一行：菜单工具栏（图谱页同款深色 chrome 风格，用户要求"bar 做好，参考图谱页"） ===== */
.dd-toolbar {
  display: flex; align-items: center; gap: 10px;
  margin-bottom: 0; padding: 10px 16px;
  background: linear-gradient(95deg, #1c2742 0%, #2c3e6b 60%, #354a7d 100%);
  border-radius: 14px 14px 0 0;
  color: #f4f7fc;
}
.dd-toolbar .lbl { font-size: 13px; color: #b6c4de; font-weight: 700; white-space: nowrap; }
.dd-toolbar .spacer { flex: 1; }
.dd-toolbar :deep(.el-select__wrapper) {
  background: rgba(255, 255, 255, .10) !important;
  box-shadow: 0 0 0 1px rgba(255, 255, 255, .22) inset !important;
}
.dd-toolbar :deep(.el-select__placeholder),
.dd-toolbar :deep(.el-select__selected-item) { color: #e8eefb !important; }

/* ===== 第二行：文件名 + 格式（白底卡，紧贴工具栏） ===== */
.dd-titlebar {
  display: flex; align-items: center; gap: 10px;
  margin-bottom: 12px; padding: 12px 16px;
  background: rgba(255, 255, 255, .92);
  border: 1px solid #c5d4e8; border-top: none;
  border-radius: 0 0 14px 14px;
  backdrop-filter: blur(6px);
}
.dd-titlebar .title-icon { font-size: 20px; }
.dd-titlebar .title-name {
  flex: 1; font-size: 17px; font-weight: 800; color: #0f1a2a;
  word-break: break-all; line-height: 1.4;
}
.fmt {
  display: inline-block; min-width: 34px; padding: 2px 8px; border-radius: 5px;
  font-size: 11px; font-weight: 800; letter-spacing: .4px; text-align: center;
  background: #f1f5f9; color: #475569; text-transform: uppercase;
}
.fmt-md   { background: #dbeafe; color: #1d4ed8; }
.fmt-pdf  { background: #fee2e2; color: #b91c1c; }
.fmt-docx { background: #dcfce7; color: #15803d; }
.fmt-txt  { background: #fef3c7; color: #b45309; }

/*
 * 顶部 4 列摘要 —— 用户最新要求：
 *   - "宽度应该一样，四等分屏幕宽度自适应"：grid-template-columns 改 repeat(4, 1fr)
 *   - "卡片太高，高度收窄一点，原来的 2/3 就够了"：padding 14x16 → 10x12
 *   - "鼠标悬停是卡片转深色"：hover 时背景加深 + 顶部光条变深
 */
.dd-summary {
  display: grid;
  /* 用户要求"四等分"：每格等宽 */
  grid-template-columns: repeat(4, 1fr);
  gap: 10px;
  margin-bottom: 14px;
}
.s-cell {
  /* 用户要求"高度收窄到原来的 2/3"：14x16 → 10x12 */
  background: rgba(255, 255, 255, .88);
  border-radius: 12px;
  padding: 10px 12px;
  border: 1px solid #c5d4e8;
  box-shadow: 0 4px 14px rgba(31, 45, 61, .08);
  backdrop-filter: blur(4px);
  position: relative; overflow: hidden;
  transition: background .2s, transform .15s, box-shadow .15s, border-color .15s;
}
/*
 * 可点击的摘要卡：用户要求"鼠标悬停是卡片转深色"
 *  → hover 时背景从白变深紫蓝色 + 顶部光条颜色加深
 *  + 整卡上浮 1px（微动效更明显）
 */
.s-cell.clickable:hover {
  background: linear-gradient(135deg, #1c2742 0%, #2c3e6b 100%);
  border-color: #2c3e6b;
  transform: translateY(-1px);
  box-shadow: 0 8px 22px rgba(28, 39, 66, .30);
}
.s-cell.clickable:hover .s-lbl { color: #d6e0f3; }
.s-cell.clickable:hover .s-val,
.s-cell.clickable:hover .s-sub { color: #e8eefb; }
.s-cell.clickable:hover .link { color: #7dd3fc !important; }
.s-cell.clickable:hover .dim { color: #94a3b8; }
.s-cell.clickable {
  cursor: pointer;
  transition: background .2s, transform .15s, box-shadow .15s, border-color .15s;
}
/* 每格顶部 3px 彩色渐变条（按列 index 上不同色） */
.s-cell::before {
  content: ''; position: absolute; top: 0; left: 0; right: 0; height: 3px;
  background: linear-gradient(90deg, #6366f1, #8b5cf6);
  transition: opacity .2s;
}
.s-cell.clickable:hover::before { opacity: 1.6; }
.dd-summary .s-cell:nth-child(2)::before { background: linear-gradient(90deg, #3ecf6a, #4dd0c4); }
.dd-summary .s-cell:nth-child(3)::before { background: linear-gradient(90deg, #ff9f43, #ffd257); }
.dd-summary .s-cell:nth-child(4)::before { background: linear-gradient(90deg, #1f6feb, #7dd3fc); }

/*
 * 摘要卡字号 —— 用户最新要求"文件、主题、子主题、抽取段落这些字太小，调大"
 *   - s-lbl：14 → 17
 *   - s-val：17 → 20
 *   - s-sub：13 → 14
 */
.s-lbl {
  font-size: 17px;
  color: #64748b;
  font-weight: 800;
  margin-bottom: 5px;
  transition: color .2s;
  letter-spacing: .3px;
}
.s-val {
  font-size: 20px;
  font-weight: 800;
  color: #1f2937;
  word-break: break-all;
  line-height: 1.4;
  transition: color .2s;
}
/* 可跳转的主题/子主题值（hover 蓝色下划线） */
.link { cursor: pointer; transition: color .15s; }
.link:hover { color: #7dd3fc !important; text-decoration: underline; }
.s-val .dim { color: #94a3b8; font-weight: 500; }
.s-sub {
  font-size: 14px;
  color: #64748b;
  margin-top: 4px;
  line-height: 1.6;
  transition: color .2s;
}

/* tabs：玻璃底 + 渐变激活态 */
.dd-tabs {
  display: flex; gap: 6px; margin-bottom: 10px;
  background: rgba(255, 255, 255, .78); border: 1px solid #c5d4e8; border-radius: 12px; padding: 6px;
  backdrop-filter: blur(4px);
}
/* 用户要求"页签标题字体调大"：13 → 15，padding 9px → 11px */
.tab {
  flex: 1; padding: 11px 14px; text-align: center;
  border-radius: 8px; cursor: pointer; font-size: 15px; color: #475569; font-weight: 700;
  transition: background 0.15s, color 0.15s, box-shadow 0.15s;
}
.tab:hover { background: #f1f5f9; }
.tab.active {
  background: linear-gradient(135deg, #4a3873 0%, #2c3e6b 55%, #1f6feb 100%);
  color: #fff; box-shadow: 0 4px 12px rgba(31, 111, 235, .30);
}

/* 主体 */
.dd-body {
  background: rgba(255, 255, 255, .92); border: 1px solid #c5d4e8; border-radius: 12px;
  padding: 12px; min-height: 320px;
  backdrop-filter: blur(4px);
}
.empty, .empty-mini { text-align: center; padding: 60px 0; color: #64748b; font-size: 14px; }
.empty-icon { font-size: 48px; margin-bottom: 8px; }
.empty-text { font-size: 14px; margin-bottom: 6px; font-weight: 600; }
.empty-hint { font-size: 12px; color: #94a3b8; }
.empty-mini { padding: 24px 0; color: #94a3b8; }

/* 块：每块一条卡片（浅蓝渐变底，与洞察页块卡同款） */
.chunk-list { display: flex; flex-direction: column; gap: 10px; }
.chunk-item {
  background: linear-gradient(135deg, #f8fafc 0%, #f0f9ff 100%);
  border-radius: 10px; border: 1px solid #e0f2fe;
  padding: 12px 14px;
}
.ci-head {
  display: flex; align-items: center; gap: 10px; margin-bottom: 6px;
}
.ci-idx {
  flex: 0 0 auto; min-width: 28px; text-align: center; font-size: 11px; color: #6366f1;
  background: #e0e7ff; border-radius: 999px; padding: 2px 8px; font-weight: 700;
}
.ci-id {
  flex: 1; font-family: ui-monospace, Menlo, Consolas, monospace; font-size: 11px; color: #475569;
  word-break: break-all; opacity: 0.7;
}
.ci-preview {
  font-size: 13px; color: #334155; line-height: 1.7;
  padding: 6px 0; border-top: 1px dashed #e5e7eb; margin-top: 4px;
  display: -webkit-box; line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
}
.ci-full {
  font-size: 13px; color: #1f2937; line-height: 1.8; white-space: pre-wrap;
  background: #fff; border: 1px solid #e5e7eb; border-radius: 6px;
  padding: 10px 12px; margin-top: 8px; max-height: 360px; overflow-y: auto;
}
.ci-empty { font-size: 12px; color: #94a3b8; padding: 6px 0; }

/* 实体：name + type + desc */
.ent-list { display: flex; flex-direction: column; gap: 8px; }
.ent-item {
  display: grid; grid-template-columns: 180px 110px 1fr; gap: 10px; align-items: start;
  padding: 8px 12px; background: #f8fafc; border-radius: 8px; border: 1px solid #eef2f7;
}
.ei-name { font-weight: 700; color: #1f2937; word-break: break-all; }
.ei-type {
  font-size: 11px; color: #4338ca; background: #e0e7ff; padding: 2px 8px;
  border-radius: 999px; font-weight: 700; align-self: start;
}
.ei-desc { font-size: 12px; color: #475569; line-height: 1.6; }

/* 关系：序号 + src — rel → tgt */
.rel-list { display: flex; flex-direction: column; gap: 6px; }
.rel-item {
  display: flex; align-items: center; flex-wrap: wrap; gap: 8px; padding: 8px 10px;
  background: #f8fafc; border-radius: 6px; border: 1px solid #eef2f7;
}
.ri-idx {
  flex: 0 0 auto; min-width: 22px; text-align: center; font-size: 11px; color: #94a3b8;
  background: #fff; border-radius: 999px; padding: 2px 6px;
}
.ri-src { font-weight: 700; color: #1d4ed8; max-width: 220px; word-break: break-all; }
.ri-rel {
  font-size: 11px; color: #b45309; background: #fef3c7; padding: 2px 8px;
  border-radius: 999px; font-weight: 700;
}
.ri-tgt { font-weight: 700; color: #15803d; max-width: 220px; word-break: break-all; }
.ri-desc {
  flex: 0 0 100%;
  font-size: 11px; color: #6b7280; line-height: 1.6;
  padding: 4px 0 4px 32px; opacity: 0.85;
}
/* ===== 原文 Markdown 渲染 ===== */
.origin-view { background: rgba(255,255,255,.88); border-radius: 12px; border: 1px solid #c5d4e8; padding: 18px 22px; box-shadow: 0 4px 14px rgba(31,45,61,.08); }
.origin-md { font-size: 14px; line-height: 1.9; color: #1f2937; }
.origin-md :deep(h1), .origin-md :deep(h2), .origin-md :deep(h3) { margin: 16px 0 8px; color: #0f1a2a; font-weight: 800; }
.origin-md :deep(h1) { font-size: 20px; } .origin-md :deep(h2) { font-size: 18px; } .origin-md :deep(h3) { font-size: 16px; }
.origin-md :deep(p) { margin: 6px 0; }
.origin-md :deep(ul), .origin-md :deep(ol) { padding-left: 24px; margin: 6px 0; }
.origin-md :deep(code) { background: #f1f5f9; padding: 1px 5px; border-radius: 4px; font-size: 13px; }
.origin-md :deep(pre) { background: #0f172a; color: #e2e8f0; padding: 12px 16px; border-radius: 8px; overflow-x: auto; }
.origin-md :deep(blockquote) { border-left: 3px solid #93b4e8; padding-left: 12px; color: #475569; margin: 8px 0; }
.origin-md :deep(table) { border-collapse: collapse; width: 100%; margin: 8px 0; }
.origin-md :deep(th), .origin-md :deep(td) { border: 1px solid #e2e8f0; padding: 6px 10px; text-align: left; }
.origin-md :deep(th) { background: #f1f5f9; font-weight: 700; }
.empty-mini { padding: 30px 0; color: #94a3b8; text-align: center; font-size: 14px; }

/* ===== 块详情弹窗样式（与主题洞察页同款） ===== */
.dlg-loading { text-align: center; padding: 30px 0; color: #64748b; }
.dlg-body { display: flex; flex-direction: column; gap: 14px; }
.dlg-lbl { font-size: 11px; color: #64748b; font-weight: 700; margin-bottom: 4px; text-transform: uppercase; letter-spacing: .5px; }
.dlg-mono { font-family: ui-monospace, Menlo, Consolas, monospace; font-size: 12px; color: #475569; word-break: break-all; }
.dlg-dim { font-size: 12px; color: #94a3b8; }
.dlg-text { font-size: 13px; color: #1f2937; line-height: 1.8; white-space: pre-wrap; background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 8px; padding: 10px 14px; max-height: 400px; overflow-y: auto; }
.dlg-doc { display: flex; align-items: center; gap: 8px; padding: 8px 10px; border-radius: 8px; background: #f8fafc; cursor: pointer; font-size: 13px; }
.dlg-doc:hover { background: #e0e7ff; }
.dd-name { font-weight: 700; color: #1f2937; flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dd-topic { font-size: 11px; color: #6366f1; }
.dd-sub { font-size: 11px; color: #8b5cf6; }
.dlg-ent { display: inline-flex; align-items: center; gap: 6px; margin: 0 8px 6px 0; }
.de-name { font-weight: 700; color: #1f2937; font-size: 12.5px; }
.de-type { font-size: 10px; color: #4338ca; background: #e0e7ff; padding: 1px 7px; border-radius: 999px; font-weight: 700; }
.dlg-rel { display: flex; align-items: center; gap: 8px; padding: 6px 10px; border-radius: 8px; background: #f8fafc; font-size: 13px; }
.dr-src { font-weight: 700; color: #1d4ed8; }
.dr-rel { font-size: 11px; color: #b45309; background: #fef3c7; padding: 1px 8px; border-radius: 999px; font-weight: 700; }
.dr-tgt { font-weight: 700; color: #15803d; }

</style>