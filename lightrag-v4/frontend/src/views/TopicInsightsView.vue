<!--
  ============================================================================
  TopicInsightsView.vue —— 主题洞察页（实体 / 关系 / 文档 / 块 四视图）
  ============================================================================
  路由：/topic/:id/insights?subTopicId=xxx
  数据：GET /api/topics/{id}/insights?subTopicId=&limit=300
  V4 升级（用户最新要求）：
    - 实体 / 关系 / 块 三类复用 DocDetailView 同款共享组件（EntityList / RelationGrid / ChunkList）
      用 matrix 模式（一行多条紧凑卡片），两边美术一致。
    - 文档 tab 复用 DocView 的字段（序号/文档/主题/子主题/格式/状态/实体/关系/段落/更新/操作）
      让"文档管理页"与"洞察页文档 tab"看起来一样。
  ============================================================================
-->
<template>
  <div class="ins-page">
    <!--
      顶部工具栏（用户要求"bar 调高 + 行高加 + 字大"）：
        - padding 10→14, font-size 16→18, label 12→14
        - 行间距收紧一些让"主题/范围/返回"更舒展
    -->
    <div class="ins-bar">
      <el-button size="small" @click="goBack">‹ 返回</el-button>
      <span class="title">🔍 主题洞察</span>
      <!-- 主题切换下拉（用户要求"允许切换主题来看"） -->
      <label class="lbl">主题</label>
      <el-select v-model="topicSel" size="small" style="width:190px"
                 placeholder="选择主题" filterable @change="onTopicChange">
        <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title"></el-option>
      </el-select>
      <!-- 子图范围下拉（总图=并集 / 单个子图） -->
      <label class="lbl">范围</label>
      <el-select v-model="subSel" size="small" style="width:170px"
                 placeholder="总图（并集）" @change="onSubChange">
        <el-option value="" label="总图（并集）"></el-option>
        <el-option v-for="s in subs" :key="s.id" :value="s.id" :label="s.name"></el-option>
      </el-select>
      <span class="spacer"></span>
      <el-button size="small" type="primary" @click="load">🔄 刷新</el-button>
    </div>

    <!--
      四个统计块（可点 = 切 tab；数字来自后端 stats）
      用户要求"统计方块中文字调大，描述文字调大"
      - 数字 24 → 30, 标签 12 → 15
      - padding 12 → 16
    -->
    <div class="ins-stats">
      <div v-for="t in tabs" :key="t.key" class="st" :class="{ active: activeTab === t.key }"
           @click="activeTab = t.key">
        <div class="num">{{ t.count }}</div>
        <div class="lbl">{{ t.label }}</div>
      </div>
    </div>

    <!-- 列表主体 -->
    <div class="ins-body">
      <div v-if="loading" class="empty">加载中…</div>
      <div v-else-if="loadError" class="empty">{{ loadError }}</div>

      <!-- ===== 实体列表（共享 InsightListView：默认10/页，可选页大小） ===== -->
      <div v-else-if="activeTab === 'entities'">
        <InsightListView :items="data.entities" :list-comp="EntityList" layout="matrix" empty-text="没有实体" />
      </div>

      <!-- ===== 关系列表（共享 InsightListView：默认10/页，可选页大小） ===== -->
      <div v-else-if="activeTab === 'relations'">
        <InsightListView :items="data.relations" :list-comp="RelationGrid" layout="matrix" empty-text="没有关系" />
      </div>

      <!-- ===== 文档列表：复用 DocView 同款表格（12 列：序号/文档/主题/子主题/格式/状态/实体/关系/段落/更新/操作） ===== -->
      <div v-else-if="activeTab === 'docs'">
        <div v-if="!data.docs.length" class="empty">没有文档</div>
        <div v-else>
        <div class="doc-table">
          <div class="t-head">
            <div class="c-idx">#</div>
            <div class="c-fn">文档</div>
            <div class="c-topic">主题</div>
            <div class="c-sub">子主题</div>
            <div class="c-fmt">格式</div>
            <div class="c-status">状态</div>
            <div class="c-ent">实体</div>
            <div class="c-rel">关系</div>
            <div class="c-cnt">段落</div>
            <div class="c-time">更新</div>
            <div class="c-act">操作</div>
          </div>
          <div v-for="(d, i) in pagedDocs" :key="d.id" class="t-row" @click="openDoc(d)">
            <div class="c-idx">{{ docPage * docPageSize - docPageSize + i + 1 }}</div>
            <div class="c-fn"><span class="filename">{{ d.filename }}</span></div>
            <div class="c-topic">
              <span class="t-title link" title="进入该主题" @click.stop="openTab('/topic/' + encodeURIComponent(d.topicId))">{{ d.topicTitle || d.topicId }}</span>
            </div>
            <div class="c-sub">
              <!-- 优先显示子主题名（后端已补）；点击 → 进入该子图 -->
              <span v-if="d.subTopicName" class="sub link" title="进入该子图"
                    @click.stop="d.subTopicLabel ? openTab('/graph/' + encodeURIComponent(d.subTopicLabel) + '?topicId=' + encodeURIComponent(d.topicId)) : openTab('/topic/' + encodeURIComponent(d.topicId))">{{ d.subTopicName }}</span>
              <span v-else class="dim">全部</span>
            </div>
            <div class="c-fmt">
              <span :class="['fmt', 'fmt-' + fileExt(d.filename)]">{{ fileExt(d.filename) }}</span>
            </div>
            <div class="c-status"><span :class="['status', 's-' + d.status]">{{ statusText(d.status) }}</span></div>
            <div class="c-ent num">{{ d.entityCount || 0 }}</div>
            <div class="c-rel num">{{ d.relationCount || 0 }}</div>
            <div class="c-cnt num">{{ d.chunksCount || 0 }}</div>
            <div class="c-time">{{ fmtTime(d.updatedAt) }}</div>
            <div class="c-act" @click.stop>
              <el-button size="small" link @click="openInfo(d)">概览</el-button>
              <el-button size="small" link @click="openDoc(d)">详情</el-button>
              <el-button size="small" link @click="downloadDoc(d)">下载</el-button>
              <el-button size="small" link type="danger" @click="delDoc(d)">删除</el-button>
            </div>
          </div>
        </div>
        <!-- 文档列表分页（用户要求"默认10行，可选择一页多少行"） -->
        <div class="doc-pagination">
          <span class="pg-info">共 <b>{{ data.docs.length }}</b> 条</span>
          <el-button size="small" :disabled="docPage <= 1" @click="docPage = 1">« 首页</el-button>
          <el-button size="small" :disabled="docPage <= 1" @click="docPage--">‹ 上一页</el-button>
          <span class="pg-cur">{{ docPage }} / {{ docTotalPages }}</span>
          <el-button size="small" :disabled="docPage >= docTotalPages" @click="docPage++">下一页 ›</el-button>
          <el-button size="small" :disabled="docPage >= docTotalPages" @click="docPage = docTotalPages">末页 »</el-button>
          <span class="pg-jump">每页</span>
          <el-select v-model="docPageSize" size="small" style="width: 90px" @change="docPage = 1">
            <el-option v-for="n in [10,20,30,50]" :key="n" :value="n" :label="n + ' 条'" />
          </el-select>
        </div>
        </div>
      </div>

      <!-- ===== 块列表（共享 InsightListView：默认10/页，可选页大小） ===== -->
      <div v-else-if="activeTab === 'chunks'">
        <InsightListView v-if="data.chunkItems.length" :items="data.chunkItems" :list-comp="ChunkList" layout="matrix" empty-text="没有块" />
        <div v-else class="empty">没有块</div>
      </div>
    </div>

    <!-- 块详情弹窗：全文 + 所属文档 + 该块的实体/关系（用户要求"点击块进入块详情"） -->
    <!-- close-on-click-modal=true 让点两侧空白关闭弹窗（用户最新要求） -->
    <el-dialog v-model="chunkDlgOpen" title="块详情" width="760px" :close-on-click-modal="true">
      <div v-if="chunkLoading" class="dlg-loading">加载中…</div>
      <div v-else-if="chunkInfo" class="dlg-body">
        <!-- 块 id -->
        <div class="dlg-sec">
          <div class="dlg-lbl">块编号</div>
          <div class="dlg-mono">{{ chunkInfo.chunkId }}</div>
        </div>
        <!-- 所属文档（可点跳文档详情） -->
        <div class="dlg-sec">
          <div class="dlg-lbl">所属文档</div>
          <div v-if="!chunkInfo.docs || !chunkInfo.docs.length" class="dlg-dim">未匹配到文档记录</div>
          <div v-for="doc in chunkInfo.docs" :key="doc.id" class="dlg-doc" @click="openDoc(doc)">
            <span class="dd-name">{{ doc.filename }}</span>
            <span class="dd-topic">{{ doc.topicTitle }}</span>
            <span v-if="doc.subTopicName" class="dd-sub">{{ doc.subTopicName }}</span>
            <span class="dd-go">文档详情 →</span>
          </div>
        </div>
        <!-- 原文全文 -->
        <div class="dlg-sec">
          <div class="dlg-lbl">原文内容</div>
          <div class="dlg-text">{{ chunkInfo.content || '（暂无文本）' }}</div>
        </div>
        <!-- 该块贡献的实体 -->
        <div class="dlg-sec">
          <div class="dlg-lbl">该块涉及的实体（{{ (chunkInfo.entities || []).length }}）</div>
          <div v-if="!chunkInfo.entities || !chunkInfo.entities.length" class="dlg-dim">无</div>
          <div v-for="(e, i) in (chunkInfo.entities || [])" :key="i" class="dlg-ent">
            <span class="de-name">{{ e.name }}</span>
            <span class="de-type">{{ e.type }}</span>
          </div>
        </div>
        <!-- 该块贡献的关系 -->
        <div class="dlg-sec">
          <div class="dlg-lbl">该块涉及的关系（{{ (chunkInfo.relations || []).length }}）</div>
          <div v-if="!chunkInfo.relations || !chunkInfo.relations.length" class="dlg-dim">无</div>
          <div v-for="(r, i) in (chunkInfo.relations || [])" :key="i" class="dlg-rel">
            <span class="dr-src">{{ r.source }}</span>
            <span class="dr-rel">{{ relLabel(r) }}</span>
            <span class="dr-tgt">{{ r.target }}</span>
          </div>
        </div>
      </div>
    </el-dialog>

    <!-- 文档"概览"弹窗：复用共享组件 DocInfoDialog（与文档管理页同一份美术） -->
    <DocInfoDialog v-model="infoDialogOpen" :doc-id="infoDocId"
                   @open-doc="id => openTab('/doc/' + encodeURIComponent(id))" />
  </div>
</template>

<script setup>
/* ============================================================
 * 导入区
 * ============================================================ */
// Vue 组合式 API + 路由
import { ref, computed, onMounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
// 跨视图共享组件（用户最新要求：洞察页 + 文档详情页统一美术）
import EntityList from '../components/EntityList.vue';
import RelationGrid from '../components/RelationGrid.vue';
import ChunkList from '../components/ChunkList.vue';
// 共享"矩阵+分页"容器（用户要求"块、实体、关系都设置为10行默认"）
import InsightListView from '../components/InsightListView.vue';
// 共享"概览"弹窗组件（与文档管理页同一份美术）
import DocInfoDialog from '../components/DocInfoDialog.vue';

const route = useRoute();
const router = useRouter();

/* ============================================================
 * 响应式状态
 * ============================================================ */
// 后端 /insights 响应原样保存（topic / subTopics / scope / stats / entities / relations / docs / chunkItems）
const data = ref({ entities: [], relations: [], docs: [], chunkItems: [], chunks: [], stats: {}, subTopics: [] });
// 加载态 / 错误文案
const loading = ref(true);
const loadError = ref('');
// 主题下拉候选 + 当前选中
const topics = ref([]);
const topicSel = ref('');
// 子图列表 + 当前范围（'' = 总图并集）
const subs = ref([]);
const subSel = ref('');
// 文档列表分页（用户要求"默认10行，可选择一页多少行"）
const docPage = ref(1);
const docPageSize = ref(10);
const docTotalPages = computed(() => Math.max(1, Math.ceil((data.value.docs || []).length / docPageSize.value)));
const pagedDocs = computed(() => {
  const list = data.value.docs || [];
  const start = (docPage.value - 1) * docPageSize.value;
  return list.slice(start, start + docPageSize.value);
});
// 当前激活的 tab（entities/relations/docs/chunks）
const activeTab = ref('entities');
// 块详情弹窗（用户要求"点击块进入块详情"）
const chunkDlgOpen = ref(false);
const chunkLoading = ref(false);
const chunkInfo = ref(null);

/* ============================================================
 * 派生：四个统计块（可点切 tab）
 * ============================================================ */
const tabs = computed(() => [
  { key: 'entities',  label: '实体', count: data.value.stats?.entities  || data.value.entities.length },
  { key: 'relations', label: '关系', count: data.value.stats?.relations || data.value.relations.length },
  { key: 'docs',      label: '文档', count: data.value.stats?.docs      || data.value.docs.length },
  { key: 'chunks',    label: '块',   count: data.value.stats?.chunks    || data.value.chunkItems.length }
]);

/* ============================================================
 * 工具函数
 * ============================================================ */
// 页面级跳转统一新开页签（用户明确要求）
function openTab(path) {
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}
// 返回：原地跳回主题详情页
function goBack() {
  router.push('/topic/' + encodeURIComponent(topicSel.value || ''));
}
// 文档状态文案（用户语言，不显示英文枚举）
function statusText(s) {
  return s === 'extracted' ? '已抽取'
       : s === 'processing' ? '处理中'
       : s === 'pending' ? '待处理'
       : s === 'failed' ? '失败' : (s || '未知');
}
// 时间格式化 YYYY-MM-DD HH:mm
function fmtTime(iso) {
  if (!iso) return '';
  try {
    const d = new Date(iso);
    const pad = n => (n < 10 ? '0' + n : '' + n);
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
         + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
  } catch (_) { return String(iso); }
}
// 关系显示名：优先 keywords 首个 → description 短句 → Neo4j type 兜底（不用 DIRECTED）
function relLabel(r) {
  if (!r) return '';
  if (r.relKeywords) {
    const k = String(r.relKeywords).split(/[,，;；]/).map(s => s.trim()).filter(Boolean);
    if (k.length) return k[0];
  }
  if (r.relDesc) {
    const d = String(r.relDesc).trim();
    return d.length > 16 ? d.substring(0, 14) + '…' : d;
  }
  return r.rel || '相关';
}
// 点文档行 → 新页签打开文档详情
function openDoc(d) { openTab('/doc/' + encodeURIComponent(d.id)); }

// 文档"概览"弹窗（共享组件 DocInfoDialog 自己管加载；这里只管开关 + 当前文档 id）
const infoDialogOpen = ref(false);
const infoDocId = ref('');
function openInfo(d) {
  infoDocId.value = d.id;
  infoDialogOpen.value = true;
}

// 从文件名取扩展名（无后缀 → 'BIN'）
function fileExt(name) {
  if (!name) return 'BIN';
  const m = String(name).toLowerCase().match(/\.([a-z0-9]+)$/);
  return m ? m[1].toUpperCase() : 'BIN';
}

// 文档行"下载"按钮：调用后端 /api/docs/{id}/download 拉字节流，文件名取 Content-Disposition
async function downloadDoc(d) {
  if (!d || !d.id) return;
  try {
    const r = await fetch('/api/docs/' + encodeURIComponent(d.id) + '/download');
    if (!r.ok) { let m = '下载失败'; try { m = (await r.json()).error || m; } catch (_) {} alert(m); return; }
    const blob = await r.blob();
    let fileName = d.filename || (d.id + '.bin');
    const cd = r.headers.get('Content-Disposition') || '';
    const m = cd.match(/filename\*=UTF-8''([^;]+)/i) || cd.match(/filename="?([^";]+)"?/i);
    if (m && m[1]) { try { fileName = decodeURIComponent(m[1]); } catch (_) {} }
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url; a.download = fileName;
    document.body.appendChild(a); a.click(); a.remove();
    URL.revokeObjectURL(url);
  } catch (e) {
    alert('下载失败：' + (e.message || e));
  }
}

// 文档行"删除"按钮（用户要求"文档列表每条记录右侧缺了删除按钮，只剩下批量"）：
// 与 DocView.delOne 一致 —— confirm 后软删，刷新当前主题洞察数据
async function delDoc(d) {
  if (!d || !d.id) return;
  if (!confirm('确认删除文档 "' + d.filename + '"？\n（软删，文件本体仍在对象存储）')) return;
  try {
    await fetch('/api/docs/' + encodeURIComponent(d.id), { method: 'DELETE' });
    await load();
  } catch (e) {
    alert('删除失败：' + (e.message || e));
  }
}

/**
 * 块列表点击转发：因为 ChunkList 没自带点击回调（自己管展开），
 * 这里用 capture 阶段拦截点击：点"展开/收起"按钮不触发块详情；点卡片其它位置触发。
 */
function onChunkClick(e) {
  // 展开按钮在 ChunkList 内部，是 <button> 元素 → 放过
  if (e.target.closest('button')) return;
  const card = e.target.closest('.cl-item');
  if (!card) return;
  const idx = Array.from(card.parentNode.children).indexOf(card);
  const item = data.value.chunkItems && data.value.chunkItems[idx];
  if (item) openChunk(item);
}

/**
 * openChunk —— 点块卡片 → 拉块详情并弹窗（用户要求"点击块进入块详情，
 * 知道属于哪个文档，有哪些实体和关系"）。数据来自 /api/chunks/{chunkId}/detail。
 */
async function openChunk(c) {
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

/* ============================================================
 * 数据加载
 * ============================================================ */
// 拉主题列表（供顶部下拉切换）
async function loadTopics() {
  try {
    const r = await fetch('/api/topics');
    const j = await r.json();
    topics.value = (j && j.topics) || [];
  } catch (_) { topics.value = []; }
}

// 拉洞察数据（带当前 topicSel + subSel 范围）
async function load() {
  if (!topicSel.value) return;
  loading.value = true;
  loadError.value = '';
  try {
    const params = new URLSearchParams();
    if (subSel.value) params.set('subTopicId', subSel.value);
    params.set('limit', '300');
    const r = await fetch('/api/topics/' + encodeURIComponent(topicSel.value) + '/insights?' + params.toString());
    const j = await r.json();
    if (!j.ok) { loadError.value = '加载失败'; return; }
    // 补默认空数组，避免模板里出现 undefined
    data.value = {
      ...j,
      entities: j.entities || [],
      relations: j.relations || [],
      docs: j.docs || [],
      chunkItems: j.chunkItems || [],   // 新：带内容的块列表（{chunkId, content, preview}）
      chunks: j.chunks || [],
      stats: j.stats || {},
      subTopics: j.subTopics || []
    };
    subs.value = data.value.subTopics;
  } catch (e) {
    loadError.value = '加载失败：' + (e.message || e);
  } finally {
    loading.value = false;
  }
}

/* 切主题：清范围 → 重拉（范围下拉由返回的 subTopics 重建） */
async function onTopicChange(tid) {
  topicSel.value = tid;
  subSel.value = '';
  subs.value = [];
  await load();
}
/* 切范围（总图并集 / 某子图）：直接重拉 */
async function onSubChange() { await load(); }

/* ============================================================
 * 生命周期：URL 参数解析优先级
 *   ?topicId（入口带的） → URL :id 路由参数 → 第一个主题
 *   ?subTopicId → 预选范围
 *   ?tab → 预选 tab（主题页数字块/统计按钮点过来时带 tab=entities|relations|docs|chunks）
 * ============================================================ */
onMounted(async () => {
  await loadTopics();
  const q = route.query;
  // 主题：URL query 优先，其次路由 :id，最后第一个主题
  let tid = q.topicId || route.params.id || (topics.value[0] && topics.value[0].id) || '';
  // 若 tid 不在列表里（比如被删了），回落第一个
  if (tid && topics.value.length && !topics.value.some(t => t.id === tid)) {
    tid = topics.value[0].id;
  }
  topicSel.value = tid;
  // 范围：URL 预选的子图
  if (q.subTopicId) subSel.value = String(q.subTopicId);
  // tab：URL 预选的视图（只接受已知的 4 个）
  if (q.tab && ['entities', 'relations', 'docs', 'chunks'].includes(String(q.tab))) {
    activeTab.value = String(q.tab);
  }
  await load();
});
</script>

<style scoped>
/* ============================================================
 * 页面根容器：与首页/主题页同款三层渐变背景（风格统一）
 * ============================================================ */
.ins-page {
  height: 100%;
  overflow: auto;
  padding: 14px 20px 22px;
  box-sizing: border-box;
  background:
    radial-gradient(1200px 600px at 50% -6%, #c9dcf2 0%, rgba(201, 220, 242, 0) 68%),
    radial-gradient(900px 680px at 100% 104%, #c9e2d3 0%, rgba(201, 226, 211, 0) 62%),
    radial-gradient(840px 560px at 0% 102%, #dccdf0 0%, rgba(220, 205, 240, 0) 60%),
    linear-gradient(135deg, #e6edf7 0%, #e4e2f3 48%, #ece5f0 100%);
}

/* 顶部工具栏（用户要求"bar 调高 + 行高加 + 字大"） */
.ins-bar {
  display: flex; align-items: center; gap: 10px;
  margin-bottom: 14px; padding: 14px 18px;
  background: rgba(255, 255, 255, .78);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  backdrop-filter: blur(6px);
  /* 用户要求"行高高一点"：行高 1.6 让按钮 / label 看着不挤 */
  line-height: 1.6;
}
.ins-bar .title {
  /* 用户要求"里面的字大一点"：16 → 18 */
  font-size: 18px; font-weight: 800; color: #1f2937; margin-right: 6px;
}
.ins-bar .lbl {
  /* 用户要求"label 字大"：12 → 14 */
  font-size: 14px; color: #475569; font-weight: 700;
}
.ins-bar .spacer { flex: 1; }

/* 四个统计块（可点切 tab；active 时深紫渐变高亮） */
.ins-stats {
  display: grid; grid-template-columns: repeat(4, 1fr); gap: 12px;
  margin-bottom: 14px;
}
.ins-stats .st {
  background: rgba(255, 255, 255, .78);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  /* padding 12 → 16：方块更大，数字 / 标签更舒展 */
  padding: 16px 18px; text-align: center;
  cursor: pointer;
  backdrop-filter: blur(6px);
  transition: transform .15s, box-shadow .15s, border-color .15s;
}
.ins-stats .st:hover { transform: translateY(-2px); box-shadow: 0 8px 20px rgba(99, 102, 241, .18); }
/* 选中态：深紫渐变 + 白字（与 V2 卡片同色系） */
.ins-stats .st.active {
  background: linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%);
  border-color: #2c3e6b;
}
.ins-stats .num {
  /* 用户要求"中文字调大"：24 → 30 */
  font-size: 30px; font-weight: 900;
  background: linear-gradient(92deg, #1f6feb, #9333ea);
  -webkit-background-clip: text; background-clip: text;
  -webkit-text-fill-color: transparent;
  line-height: 1.15;
}
.ins-stats .st.active .num { background: linear-gradient(92deg, #ffd257, #ff9f43); -webkit-background-clip: text; background-clip: text; }
/* 用户要求"描述文字字体调大"：12 → 15 */
.ins-stats .lbl { font-size: 15px; color: #475569; font-weight: 700; margin-top: 4px; letter-spacing: .5px; }
.ins-stats .st.active .lbl { color: #e2e8f5; }

/* 列表主体（白底大卡） */
.ins-body {
  background: rgba(255, 255, 255, .92);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  padding: 10px;
  min-height: 320px;
  backdrop-filter: blur(4px);
}
.empty { text-align: center; padding: 40px 0; color: #64748b; }

/* 通用行：序号 + 内容（grid 布局，各类行用不同列模板） */
.list { display: flex; flex-direction: column; gap: 6px; }
.row {
  display: flex; align-items: center; gap: 10px;
  padding: 7px 10px;
  background: #f8fafc;
  border: 1px solid #eef2f7;
  border-radius: 8px;
  font-size: 13px;
}
.row .idx {
  flex: 0 0 30px; text-align: center;
  font-size: 11px; font-weight: 700; color: #6366f1;
  background: #e0e7ff; border-radius: 999px; padding: 2px 6px;
}

/* 实体行：名 + 类型胶囊 + 描述 */
.row.ent .name { flex: 0 0 160px; font-weight: 700; color: #1f2937; word-break: break-all; }
.row.ent .type {
  flex: 0 0 auto; font-size: 11px; color: #4338ca; background: #e0e7ff;
  padding: 2px 8px; border-radius: 999px; font-weight: 700;
}
.row.ent .desc { flex: 1; color: #475569; line-height: 1.6; min-width: 0; }

/* ============================================================
 * 关系三元组网格：一行 3 个，紧凑等距（用户要求）
 * 三元组 = 起点（蓝）—关系名（橙胶囊）→ 终点（绿），
 * 三段 1fr 等宽居中，一眼看出"谁是三元组"。
 * ============================================================ */
.rel-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; }
.rel-grid .empty { grid-column: 1 / -1; }
.tri {
  display: grid;
  grid-template-columns: 26px 1fr auto 1fr;
  align-items: center; gap: 6px;
  padding: 8px 10px;
  background: linear-gradient(135deg, #f8fafc 0%, #eef2ff 100%);
  border: 1px solid #e0e7ff;
  border-radius: 10px;
  font-size: 12.5px;
  min-width: 0;
}
.tri-idx {
  flex: 0 0 auto; text-align: center;
  font-size: 10px; font-weight: 700; color: #6366f1;
  background: #fff; border: 1px solid #c7d2fe; border-radius: 999px; padding: 1px 5px;
}
/* 起点：蓝色，超长省略 */
.tri-src {
  font-weight: 700; color: #1d4ed8;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  text-align: right;
}
/* 关系名：橙色胶囊（视觉焦点，让人一眼看出三元组中间是什么关系） */
.tri-rel {
  font-size: 11px; color: #b45309; background: #fef3c7; border: 1px solid #fde68a;
  padding: 2px 10px; border-radius: 999px; font-weight: 800;
  max-width: 130px;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
/* 终点：绿色，超长省略 */
.tri-tgt {
  font-weight: 700; color: #15803d;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  text-align: left;
}

/* 文档行：可点 → 进详情 */
.row.doc { cursor: pointer; transition: background .15s, border-color .15s; }
.row.doc:hover { background: #eef2ff; border-color: #c7d2fe; }
.row.doc .fname { flex: 1; font-weight: 600; color: #1f2937; word-break: break-all; }
.row.doc .chunks { flex: 0 0 auto; color: #64748b; font-size: 12px; }
.row.doc .time { flex: 0 0 auto; color: #94a3b8; font-size: 12px; }
.row.doc .go { flex: 0 0 auto; color: #6366f1; font-weight: 700; font-size: 12px; opacity: 0; transition: opacity .15s; }
.row.doc:hover .go { opacity: 1; }
/* 状态胶囊（与文档管理页同款配色） */
.status {
  display: inline-block; padding: 2px 8px; border-radius: 999px;
  font-size: 11px; font-weight: 700; background: #f1f5f9; color: #475569;
}
.status.s-extracted { background: #dcfce7; color: #15803d; }
.status.s-processing { background: #fef3c7; color: #b45309; }
.status.s-pending { background: #e0e7ff; color: #4338ca; }
.status.s-failed { background: #fee2e2; color: #b91c1c; }

/* ============================================================
 * 块列表：两列卡片（id + 内容预览），点击弹块详情（用户要求）
 * ============================================================ */
.chunk-list { display: grid; grid-template-columns: repeat(2, 1fr); gap: 8px; }
.chunk-list .empty { grid-column: 1 / -1; }
.chunk-card {
  background: linear-gradient(135deg, #f8fafc 0%, #f0f9ff 100%);
  border: 1px solid #e0f2fe;
  border-radius: 10px;
  padding: 10px 12px;
  cursor: pointer;
  transition: border-color .15s, box-shadow .15s, transform .15s;
  min-width: 0;
}
.chunk-card:hover {
  border-color: #38bdf8;
  box-shadow: 0 6px 16px rgba(56, 189, 248, .18);
  transform: translateY(-1px);
}
.cc-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.cc-id {
  flex: 1; font-family: ui-monospace, Menlo, Consolas, monospace;
  font-size: 11px; color: #0369a1; word-break: break-all; min-width: 0;
}
.cc-go { flex: 0 0 auto; font-size: 11px; color: #0284c7; font-weight: 700; opacity: 0; transition: opacity .15s; }
.chunk-card:hover .cc-go { opacity: 1; }
.cc-preview {
  font-size: 12px; color: #334155; line-height: 1.6;
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
}

/* ============================================================
 * 块详情弹窗内部排版
 * ============================================================ */
.dlg-loading { text-align: center; padding: 30px 0; color: #64748b; }
.dlg-body { display: flex; flex-direction: column; gap: 14px; }
.dlg-sec {}
.dlg-lbl {
  font-size: 12px; font-weight: 800; color: #1f2937;
  margin-bottom: 6px; padding-left: 8px;
  border-left: 3px solid #6366f1;
}
.dlg-mono { font-family: ui-monospace, Menlo, Consolas, monospace; font-size: 12px; color: #475569; word-break: break-all; }
.dlg-dim { font-size: 12px; color: #94a3b8; }
/* 原文全文：浅底大块，可滚动 */
.dlg-text {
  background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 8px;
  padding: 12px; font-size: 13px; line-height: 1.8; color: #1f2937;
  white-space: pre-wrap; max-height: 280px; overflow-y: auto;
}
/* 所属文档行（可点跳文档详情） */
.dlg-doc {
  display: flex; align-items: center; gap: 10px;
  padding: 7px 10px; margin-bottom: 4px;
  background: #eef2ff; border: 1px solid #c7d2fe; border-radius: 8px;
  cursor: pointer; font-size: 13px;
  transition: background .15s;
}
.dlg-doc:hover { background: #e0e7ff; }
.dd-name { font-weight: 700; color: #1f2937; flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dd-topic { font-size: 11px; color: #6366f1; }
.dd-sub { font-size: 11px; color: #8b5cf6; }
.dd-go { font-size: 11px; color: #4f46e5; font-weight: 700; }
/* 实体胶囊组 */
.dlg-ent { display: inline-flex; align-items: center; gap: 6px; margin: 0 8px 6px 0; }
.de-name { font-weight: 700; color: #1f2937; font-size: 12.5px; }
.de-type { font-size: 10px; color: #4338ca; background: #e0e7ff; padding: 1px 7px; border-radius: 999px; font-weight: 700; }
/* 关系行 */
.dlg-rel {
  display: flex; align-items: center; gap: 8px;
  padding: 5px 8px; margin-bottom: 4px;
  background: #f8fafc; border-radius: 6px; font-size: 12.5px;
}
.dr-src { font-weight: 700; color: #1d4ed8; }
.dr-rel { font-size: 11px; color: #b45309; background: #fef3c7; padding: 1px 8px; border-radius: 999px; font-weight: 700; }
.dr-tgt { font-weight: 700; color: #15803d; }

/* ============================================================
 * 文档 tab：复用 DocView 的 12 列表格（同款美术 + 字段）
 * ============================================================ */
.doc-table { background: #fff; border-radius: 10px; border: 1px solid #e5e7eb; overflow: hidden; }
.doc-table .t-head,
.doc-table .t-row {
  display: grid;
  /* 11 列：序号 + 文档 + 主题 + 子主题 + 格式 + 状态 + 实体 + 关系 + 段落 + 更新 + 操作
     （洞察页文档 tab 无勾选列） */
  grid-template-columns:
    30px            /* # */
    220px            /* 文档（约15字宽，不够放第二行） */
    100px            /* 主题（~10字宽，居中） */
    100px            /* 子主题（~10字宽，居中） */
    50px             /* 格式 */
    76px             /* 状态 */
    48px 48px 48px   /* 实体/关系/段落 */
    130px            /* 更新（一行放下） */
    220px;           /* 操作（概览/详情/下载/删除 四按钮一行） */
  align-items: center; gap: 8px;
  padding: 12px 16px; font-size: 14px;
  text-align: center;
}
.doc-table .t-head {
  background: #f1f5f9; color: #475569; font-weight: 700; font-size: 13px;
}
.doc-table .t-row { border-top: 1px solid #f1f5f9; cursor: pointer; }
.doc-table .t-row:hover { background: #f8fafc; }
/* 名称类列：最多 2 行折行（用户要求"太长就第二行"，把空间让给其他字段） */
.doc-table .c-fn, .doc-table .c-topic, .doc-table .c-sub {
  min-width: 0; overflow: hidden;
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical;
  word-break: break-all; line-height: 1.45;
}
/* 更新时间：一行放下 */
.doc-table .c-time { white-space: nowrap; font-size: 13px; }
.doc-table .c-fmt { display: flex; justify-content: center; }
.doc-table .c-idx { color: #94a3b8; font-size: 12px; text-align: center; font-weight: 600; }
.doc-table .filename { font-weight: 700; color: #0f1a2a; font-size: 14px; }
/* 三个名称(文档/主题/子主题)统一字体颜色 + 统一字号 + 统一字重 —— 用户要求"一致" */
.doc-table .t-title { color: #0f1a2a; font-weight: 700; font-size: 14px; }
.doc-table .sub { color: #0f1a2a; font-weight: 700; font-size: 14px; }
.doc-table .c-sub .dim { font-size: 11px; color: #94a3b8; }
/* 可跳转的主题/子主题按钮样式（默认与名称同色,hover 蓝色下划线） */
.doc-table .link { cursor: pointer; transition: color .15s, text-decoration .15s; }
.doc-table .link:hover { color: #1f6feb !important; text-decoration: underline; }
.doc-table .c-act { display: flex; flex-wrap: nowrap; align-items: center; gap: 6px; white-space: nowrap; }
.doc-table .c-act :deep(.el-button) { padding: 0 6px; margin-left: 0; font-size: 12px; }
.doc-table .num { font-size: 14px; font-weight: 700; color: #0f1a2a; text-align: center; font-variant-numeric: tabular-nums; }
.doc-table .fmt {
  display: inline-block; min-width: 28px; padding: 1px 6px; border-radius: 4px;
  font-size: 11px; font-weight: 800; letter-spacing: .3px; text-align: center;
  background: #f1f5f9; color: #475569; text-transform: uppercase;
}
.doc-table .fmt-md   { background: #dbeafe; color: #1d4ed8; }
.doc-table .fmt-pdf  { background: #fee2e2; color: #b91c1c; }
.doc-table .fmt-docx { background: #dcfce7; color: #15803d; }
.doc-table .fmt-txt  { background: #fef3c7; color: #b45309; }
.doc-table .status {
  display: inline-block; padding: 2px 8px; border-radius: 999px;
  font-size: 11px; font-weight: 700; background: #f1f5f9; color: #475569;
}
.doc-table .status.s-extracted { background: #dcfce7; color: #15803d; }
.doc-table .status.s-processing { background: #fef3c7; color: #b45309; }
.doc-table .status.s-pending { background: #e0e7ff; color: #4338ca; }
.doc-table .status.s-failed { background: #fee2e2; color: #b91c1c; }

/* 块列表（matrix） */
.chunk-grid { display: flex; flex-direction: column; gap: 8px; }
.chunk-tip { font-size: 12px; color: #94a3b8; text-align: center; padding-top: 4px; }
.chunk-grid :deep(.cl-item) { cursor: pointer; transition: transform .15s, box-shadow .15s; }
.chunk-grid :deep(.cl-item:hover) { transform: translateY(-2px); box-shadow: 0 6px 14px rgba(31,45,61,.12); }/* 文档列表分页控件 */
.doc-pagination {
  display: flex; align-items: center; gap: 8px;
  padding: 10px 16px; font-size: 13px; color: #475569;
  background: #f8fafc; border: 1px solid #e5e7eb; border-top: none;
  border-radius: 0 0 10px 10px;
}
.doc-pagination .pg-info b { color: #1f6feb; font-size: 14px; }
.doc-pagination .pg-cur { font-weight: 700; color: #0f1a2a; min-width: 40px; text-align: center; }
.doc-pagination .pg-jump { color: #64748b; font-size: 12px; }

</style>
