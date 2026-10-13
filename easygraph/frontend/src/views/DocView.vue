<!--
  DocView.vue —— EasyGraph 文档管理页（ES 检索 + 详情）
  ------------------------------------------------------------
  路由：/doc
  行为：
    - 列所有 topic_file 记录（默认 list，可切到 search 结果）
    - 过滤：主题 / 状态 / 文件编号（share_key）
    - ES 多字段全文检索（文件名 / 实体标签 / 文件内容）
    - 复选框批量操作（删除）
    - 详情弹窗：主题 / 子主题 / 阶段 / 进度 / 事件流 / 跨主题共享列表
    - 软删（不真删，MinIO 里的本体不动）

  数据来源：
    - GET    /api/docs?topicId=&status=&shareKey=     列文档
    - GET    /api/docs/search?q=&topicId=&shareKey=    ES 多字段检索
    - GET    /api/docs/{id}/info                       单文档详情（含 track / references）
    - DELETE /api/docs/{id}                           软删
    - /api/topics                                      主题列表（filter 下拉）
-->
<template>
  <div class="doc-page">
    <!-- 顶部 -->
    <div class="docbar">
      <el-button size="small" @click="goBack">‹ 返回</el-button>
      <span class="title">📁 文档管理</span>
      <span class="hint">查看每个文档的所属、抽取进度、被哪些主题共享</span>
      <span class="spacer"></span>
      <!-- 来源徽章（已废弃：用户最新要求取消检索按钮，改"边输入边筛"后不再区分 mysql/es） -->
<!-- <span class="source-badge" :class="'src-' + lastSource">{{ lastSourceLabel }}</span> -->
      <el-button size="default" type="primary" plain @click="openUpload">＋ 新增文档</el-button>
      <el-button size="small" type="primary" @click="refresh">🔄 刷新</el-button>
    </div>

    <!-- 搜索 + 过滤器（合并到一行，节省一屏） -->
    <div class="filter-bar">
      <!-- ES 检索框：宽度固定 280（用户要求"留点给其他内容"） -->
      <!-- 输入框边输入边筛选（debounce 300ms；用户最新要求"取消检索按钮，输入词边输入边筛选"） -->
      <el-input v-model="q" placeholder="按文件名 / 内容 / 标签筛选（边输入边筛）" clearable size="small"
                style="width: 300px" />
      <el-select v-model="filterTopic" placeholder="全部主题" clearable size="small" style="width: 150px">
        <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title" />
      </el-select>
      <!-- 子主题筛选（用户要求："增加一个筛选字主题的"） -->
      <el-select v-model="filterSubTopic" placeholder="全部子主题" clearable size="small" style="width: 150px" :disabled="!subs.length">
        <el-option v-for="s in subs" :key="s.id" :value="s.id" :label="s.name" />
      </el-select>
      <el-select v-model="filterStatus" placeholder="全部状态" clearable size="small" style="width: 110px">
        <el-option label="待处理" value="pending" />
        <el-option label="处理中" value="processing" />
        <el-option label="已抽取" value="extracted" />
        <el-option label="失败" value="failed" />
      </el-select>
      <span class="sort-label">排序</span>
      <el-select v-model="sortBy" size="small" style="width: 150px" @change="applySort">
        <el-option label="按更新时间（新→旧）" value="time_desc" />
        <el-option label="按更新时间（旧→新）" value="time_asc" />
        <el-option label="按文件名（A→Z）" value="name_asc" />
        <el-option label="按主题" value="topic" />
        <el-option label="按状态" value="status" />
      </el-select>
      <el-button size="small" type="danger" plain :disabled="!selected.length" @click="batchDelete">
        🗑 删除（{{ selected.length }}）
      </el-button>
    </div>

    <!-- 文档表 -->
    <div v-if="loading" class="empty">加载中…</div>
    <div v-else-if="docs.length === 0" class="empty">
      <div class="empty-icon">📄</div>
      <div class="empty-text">暂无文档</div>
      <div class="empty-hint">去某个主题页上传文件，文档会出现在这里。</div>
    </div>
    <template v-else>
      <div class="doc-table">
      <div class="t-head">
        <div class="c-idx">#</div>
        <div class="c-check"><el-checkbox v-model="allSelected" @change="toggleAll" /></div>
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
      <!-- 渲染的是 sortedDocs（按 sortBy 现排的副本），序号按当前顺序 -->
      <div v-for="(d, i) in sortedDocs" :key="d.id" class="t-row" @click="openDetail(d)">
        <div class="c-idx">{{ i + 1 }}</div>
        <div class="c-check" @click.stop><el-checkbox :model-value="selected.includes(d.id)" @change="v => toggleOne(d.id, v)" /></div>
        <div class="c-fn">
          <span class="filename">{{ d.filename }}</span>
        </div>
        <!-- 主题和子主题是两个独立字段（主题 → 子主题 一对多）
             用户最新要求："主题、子主题的值做成按钮，可跳转到那个主题的页" -->
        <div class="c-topic">
          <span class="t-title link" title="进入该主题" @click.stop="goTopic(d)">{{ d.topicTitle || d.topicId }}</span>
        </div>
        <div class="c-sub">
          <!-- 优先用后端返回的 sub_topic.name（如"荔枝品种"）；点击 → 进入该子图 -->
          <span v-if="d.subTopicName" class="sub link" title="进入该子图" @click.stop="goSub(d)">{{ d.subTopicName }}</span>
          <!-- 兜底：subTopicName 缺失但有 id（兜底显示"未细分"） -->
          <span v-else-if="d.subTopicId" class="sub dim">未细分</span>
          <span v-else class="dim">全部</span>
        </div>
        <div class="c-fmt">
          <span :class="['fmt', 'fmt-' + fileExt(d.filename)]">{{ fileExt(d.filename) }}</span>
        </div>
        <div class="c-status"><span :class="['status', 's-' + d.status]">{{ statusText(d.status) }}</span></div>
        <div class="c-ent num" :class="{ 'is-na': d.entityCount == null }">
          <template v-if="d.entityCount != null">{{ d.entityCount }}</template>
          <template v-else><span class="na-tag">—</span></template>
        </div>
        <div class="c-rel num" :class="{ 'is-na': d.relationCount == null }">
          <template v-if="d.relationCount != null">{{ d.relationCount }}</template>
          <template v-else><span class="na-tag">—</span></template>
        </div>
        <div class="c-cnt num">{{ d.chunksCount || 0 }}</div>
        <!--
          更新时间 —— 用户最新要求"概览按钮与更新时间值距离自适应，
          根据值最后一个字符位置 + 与概览按钮拉开"
          用 c-time-spacer 包裹：时间文字固定宽度（够放最长 "2026-10-12 18:50" 14 字）
          + 右 padding 24px 让"概览"按钮距离最后一个字符固定 24px
        -->
        <div class="c-time">
          <span class="c-time-text">{{ fmtTime(d.updatedAt) }}</span>
          <span class="c-time-spacer"></span>
        </div>
        <!-- 操作列：4 个按钮必须一行放下（用户要求"删除按钮不能挤到第二行"）；
             CSS 里给按钮减 padding + nowrap 保证单行 -->
        <div class="c-act" @click.stop>
          <el-button size="small" link @click="openInfo(d)">概览</el-button>
          <el-button size="small" link @click="openDetail(d)">详情</el-button>
          <el-button size="small" link @click="downloadOne(d)">下载</el-button>
          <el-button size="small" link type="danger" @click="delOne(d)">删除</el-button>
        </div>
      </div>
      </div>

      <!-- 分页条（用户要求："加页面跳转、下一页"） -->
      <div class="pagination-bar">
        <span class="pg-info">共 <b>{{ total }}</b> 条</span>
        <el-button size="small" :disabled="page <= 1" @click="goPage(1)">« 首页</el-button>
        <el-button size="small" :disabled="page <= 1" @click="goPage(page - 1)">‹ 上一页</el-button>
        <span class="pg-cur">{{ page }} / {{ totalPages }}</span>
        <el-button size="small" :disabled="page >= totalPages" @click="goPage(page + 1)">下一页 ›</el-button>
        <el-button size="small" :disabled="page >= totalPages" @click="goPage(totalPages)">末页 »</el-button>
        <!-- 跳页 -->
        <span class="pg-jump">跳到第</span>
        <el-input-number v-model="page" :min="1" :max="totalPages" size="small" style="width: 90px" @change="goPage(page)" />
        <span class="pg-jump">页</span>
        <!-- 每页大小（用户要求：可选 20,30,40 等，每 10 一跳，上限 100） -->
        <span class="pg-jump">每页</span>
        <el-select v-model="pageSize" size="small" style="width: 90px" @change="(v) => { pageSize = v; page = 1; loadList(); }">
          <el-option v-for="n in pageSizeOptions" :key="n" :value="n" :label="n + ' 条'" />
        </el-select>
      </div>
    </template>

    <!-- 单文档"概览"弹窗：抽成共享组件 DocInfoDialog（文档管理页 / 洞察页共用同一份美术） -->
    <DocInfoDialog v-model="infoDialogOpen" :doc-id="infoDocId" />

    <!-- 上传文档弹窗（用户要求："应该加个新增文档按钮"） -->
    <el-dialog v-model="uploadOpen" title="新增文档" width="540px" :close-on-click-modal="false">
      <div class="upload-form">
        <div class="up-row">
          <label class="up-lbl">主题</label>
          <el-select v-model="uploadTopic" placeholder="选择主题" filterable style="width: 320px">
            <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title" />
          </el-select>
        </div>
        <div class="up-row">
          <label class="up-lbl">子主题</label>
          <el-select v-model="uploadSubTopic" placeholder="选择子主题（可选）" clearable filterable style="width: 320px" :disabled="!uploadTopic || !uploadSubs.length">
            <el-option v-for="s in uploadSubs" :key="s.id" :value="s.id" :label="s.name" />
          </el-select>
          <el-button size="small" :loading="uploadSuggestLoading" :disabled="!uploadTopic || !uploadFile" @click="aiSuggestSubTopic">
            ✨ AI 辅助定子主题
          </el-button>
        </div>
        <!-- 拖拽上传区 -->
        <div class="up-drop" @click="$refs.fileInput.click()" @drop="onDrop" @dragover="onDragOver">
          <input ref="fileInput" type="file" style="display:none" @change="onFileChange" />
          <div v-if="!uploadFile" class="up-empty">
            <div class="up-icon">📤</div>
            <div class="up-tip">拖拽文件到此处 或 点击选择</div>
            <div class="up-sub">支持 .docx / .pdf / .md / .txt</div>
          </div>
          <div v-else class="up-file">
            <div class="up-file-name">{{ uploadFile.name }}</div>
            <div class="up-file-size">{{ Math.round(uploadFile.size / 1024) }} KB</div>
            <el-button size="small" link @click.stop="uploadFile = null">重新选择</el-button>
          </div>
        </div>
        <!-- AI 推荐提示 -->
        <div v-if="uploadHint" class="up-hint">{{ uploadHint }}</div>
      </div>
      <template #footer>
        <el-button size="small" @click="uploadOpen = false">取消</el-button>
        <el-button size="small" type="primary" :loading="uploadSubmitting" @click="confirmUpload">开始上传</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, watch } from 'vue';
import { useRouter, useRoute } from 'vue-router';
import { listTopics, listSubTopics } from '../composables/useTopics.js';
// 共享"概览"弹窗组件（文档管理页 / 洞察页共用同一份美术与逻辑）
import DocInfoDialog from '../components/DocInfoDialog.vue';

const router = useRouter();
const route = useRoute();
const loading = ref(true);
const topics = ref([]);
const subs = ref([]);   // 当前主题下的子主题（filter 下拉用）

const q = ref('');
const filterTopic = ref('');
const filterSubTopic = ref('');
const filterStatus = ref('');
const lastSource = ref('mysql');   // mysql / elasticsearch
const lastSourceLabel = ref('列表');  // 给徽章用：列表 / ES 检索

// 分页状态（用户要求："一页 20 个文档，加页面跳转、下一页"）
const page = ref(1);
const pageSize = ref(10);
const total = ref(0);
const totalPages = ref(1);
// 可选每页大小（用户要求：可选 20,30,40 等，每 10 一跳，上限 100）
const pageSizeOptions = [10, 20, 30, 40, 50, 60, 70, 80, 90, 100];

const docs = ref([]);
const selected = ref([]);
const allSelected = ref(false);

// 排序方式：默认按更新时间倒序（用户要求"按主题/按文件名等"）
const sortBy = ref('time_desc');
// 计算属性：根据 sortBy 对 docs 排序后的副本（不改原数组）
const sortedDocs = computed(() => {
  const arr = docs.value.slice();
  // 状态优先级（排序里"按状态"按优先级排，未完成靠前）
  const statusRank = { processing: 0, pending: 1, extracted: 2, failed: 3 };
  const byName = (a, b) => String(a.filename || '').localeCompare(String(b.filename || ''), 'zh');
  const byTopic = (a, b) => String(a.topicTitle || a.topicId || '').localeCompare(String(b.topicTitle || b.topicId || ''), 'zh');
  const byTime = (a, b) => String(a.updatedAt || '').localeCompare(String(b.updatedAt || ''));
  if (sortBy.value === 'time_asc')   arr.sort((a, b) => -byTime(b, a));      // 旧→新
  else if (sortBy.value === 'name_asc') arr.sort(byName);
  else if (sortBy.value === 'topic')   arr.sort(byTopic);
  else if (sortBy.value === 'status')  arr.sort((a, b) => (statusRank[a.status] ?? 9) - (statusRank[b.status] ?? 9));
  else                                   arr.sort(byTime);                     // time_desc 默认
  return arr;
});
function applySort() { /* computed 自动重算；这里仅占位以便未来加埋点 */ }

// 概览弹窗（共享组件 DocInfoDialog 自己管加载；这里只管开关 + 当前文档 id）
const infoDialogOpen = ref(false);
const infoDocId = ref('');

// 上传弹窗（用户要求："现在文档管理列表页，应该加个新增文档按钮"）
const uploadOpen = ref(false);

/*
 * 监听路由 ?upload=1 → 自动打开上传弹窗
 * 用户最新要求"从主题页跳转过来，要自动弹出上传文档框，且主题写好"
 * 配合下面的 onMounted 处理：
 *   - 解析 URL topicId / subTopicId
 *   - 触发上传主题 → 字段同步 → 打开 uploadOpen
 */
const uploadOpenTriggered = ref(false);
const uploadFile = ref(null);           // 待上传的文件对象（input/drag 后设置）
const uploadTopic = ref('');             // 预选主题
const uploadSubTopic = ref('');          // 预选子主题
const uploadSubs = ref([]);              // 当前主题的子主题列表
const uploadSuggest = ref('');           // LLM 推荐的子主题 id
const uploadHint = ref('');              // AI 推荐说明
const uploadSuggestLoading = ref(false);
const uploadSubmitting = ref(false);

function goBack() { router.push('/'); }

// 页面级跳转统一新开页签（用户要求：所有页面跳转开新页签）
function openTab(path) {
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}
// 打开文档详情页（新页签；用户要求"点击某个文件，可以跳转到详情"）
function openDetail(d) {
  if (!d || !d.id) return;
  openTab('/doc/' + encodeURIComponent(d.id));
}

// 点"主题"按钮 → 进入该主题页（用户最新要求："主题、子主题的值做成按钮，可跳转到那个主题的页"）
function goTopic(d) {
  if (!d || !d.topicId) return;
  openTab('/topic/' + encodeURIComponent(d.topicId));
}
// 点"子主题"按钮 → 直接进入该子图（subTopicLabel = 子主题的图谱标识）
function goSub(d) {
  if (!d || !d.topicId) return;
  if (d.subTopicLabel) {
    openTab('/graph/' + encodeURIComponent(d.subTopicLabel) + '?topicId=' + encodeURIComponent(d.topicId));
  } else {
    openTab('/topic/' + encodeURIComponent(d.topicId));
  }
}

function statusText(s) {
  return s === 'extracted' ? '已抽取'
       : s === 'processing' ? '处理中'
       : s === 'pending' ? '待处理'
       : s === 'failed' ? '失败' : (s || '未知');
}

// 从文件名取扩展名（不含点，统一大写）；无扩展名 → 'BIN'
function fileExt(name) {
  if (!name) return 'BIN';
  const m = String(name).toLowerCase().match(/\.([a-z0-9]+)$/);
  return m ? m[1].toUpperCase() : 'BIN';
}

// 阶段文本：UI 友好（不直接显示"uploading_to_lightrag"）
function stageText(stage) {
  if (!stage) return '未开始';
  return ({
    init: '初始化',
    uploading: '上传中',
    reading: '读文件',
    classifying: '分类归属',
    uploading_to_lightrag: '抽取中',
    done: '完成',
    failed: '失败'
  })[stage] || stage;
}

// 把 g01_xxx → 用户语言（已废弃：后端现在直接返 sub_topic.name 中文）
//   保留为空函数兼容旧调用（如有）；新代码请用 d.subTopicName。

function fmtTime(iso) {
  if (!iso) return '';
  try {
    const d = new Date(iso);
    const pad = n => (n < 10 ? '0' + n : '' + n);
    return d.getFullYear() + '-' + pad(d.getMonth()+1) + '-' + pad(d.getDate())
         + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
  } catch (_) { return String(iso); }
}

function fmtClock(ms) {
  if (!ms) return '';
  try {
    const d = new Date(ms);
    const pad = n => (n < 10 ? '0' + n : '' + n);
    return pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
  } catch (_) { return ''; }
}

async function loadTopics() {
  try {
    const r = await listTopics();
    topics.value = (r && r.topics) || [];
  } catch (_) { topics.value = []; }
}

/**
 * 加载某主题的子主题列表（filter 子主题下拉）。
 * 用户要求："文档管理列表页增加一个筛选字主题的"。
 */
async function loadSubs() {
  subs.value = [];
  filterSubTopic.value = '';
  if (!filterTopic.value) return;
  try {
    const r = await listSubTopics(filterTopic.value);
    subs.value = (r && r.sub_topics) || [];
  } catch (_) { subs.value = []; }
}

// 列表（不带搜索词 = 全表过滤 + 分页）
async function loadList() {
  loading.value = true;
  lastSource.value = 'mysql';
  lastSourceLabel.value = '列表';
  try {
    const params = new URLSearchParams();
    if (filterTopic.value) params.set('topicId', filterTopic.value);
    if (filterSubTopic.value) params.set('subTopicId', filterSubTopic.value);
    if (filterStatus.value) params.set('status', filterStatus.value);
    if (q.value && q.value.trim()) params.set('shareKey', q.value.trim());  // 文件编号搜索
    params.set('page', String(page.value));
    params.set('pageSize', String(pageSize.value));
    const r = await fetch('/api/docs?' + params.toString());
    const j = await r.json();
    docs.value = (j && j.files) || [];
    total.value = j.total || 0;
    totalPages.value = j.totalPages || 1;
    page.value = j.page || page.value;
    pageSize.value = j.pageSize || pageSize.value;
    selected.value = [];
    allSelected.value = false;
  } catch (e) {
    console.error('[DocView] loadList failed:', e);
    docs.value = [];
  } finally {
    loading.value = false;
  }
}

// ES 检索（用户要求："搜索框关键词空了，应该自动跳转到全部列表"）
async function doSearch() {
  if (!q.value || !q.value.trim()) {
    // 搜索框为空 → 回退到列表
    return loadList();
  }
  loading.value = true;
  lastSource.value = 'elasticsearch';
  lastSourceLabel.value = 'ES 检索';
  try {
    const params = new URLSearchParams({ q: q.value.trim() });
    if (filterTopic.value) params.set('topicId', filterTopic.value);
    if (filterStatus.value) params.set('status', filterStatus.value);
    params.set('limit', '100');
    const r = await fetch('/api/docs/search?' + params.toString());
    const j = await r.json();
    docs.value = (j && j.hits) || [];
    total.value = docs.value.length;
    totalPages.value = 1;
    selected.value = [];
    allSelected.value = false;
  } catch (e) {
    console.error('[DocView] search failed:', e);
    docs.value = [];
  } finally {
    loading.value = false;
  }
}

// 监听筛选变化（用户要求：切换主题/子主题/状态自动重拉）
watch(filterTopic, () => { loadSubs(); page.value = 1; loadList(); });
watch(filterSubTopic, () => { page.value = 1; loadList(); });
watch(filterStatus, () => { page.value = 1; loadList(); });

// 搜索框边输入边筛选（debounce 300ms；用户最新要求"取消检索按钮，输入词边输入边筛选，清空也跳"）
let _searchTimer = null;
watch(q, () => {
  if (_searchTimer) clearTimeout(_searchTimer);
  _searchTimer = setTimeout(() => {
    page.value = 1;
    loadList();   // 空 q → loadList 走 mysql 全表（满足"清空自动跳"）
  }, 300);
});

function refresh() { loadList(); }

// 分页动作（用户要求："加页面跳转、下一页"）
function goPage(n) {
  if (!n || n < 1 || n > totalPages.value) return;
  page.value = n;
  loadList();
}

/*
 * openUpload —— 打开上传弹窗
 * 用户最新要求"如果从文档管理页点击上传文档，里面的主题，子主题应该默认写上当前筛选情况"
 *   - 优先使用外部传参 uploadTopic / uploadSubTopic（从 URL 或父组件预设）
 *   - 否则用筛选条上当前选的主题
 *   - 同时拉子主题列表（保证下拉显示对应子主题）
 */
async function openUpload() {
  uploadOpen.value = true;
  uploadFile.value = null;
  // 优先用预设（来自 URL 参数），其次用筛选条
  uploadTopic.value = presetUploadTopic.value || filterTopic.value || '';
  uploadSubTopic.value = presetUploadSubTopic.value || '';
  uploadSuggest.value = '';
  uploadHint.value = '';
  // 拉子主题列表
  uploadSubs.value = [];
  if (uploadTopic.value) {
    try {
      const r = await listSubTopics(uploadTopic.value);
      uploadSubs.value = (r && r.sub_topics) || [];
    } catch (_) {}
  }
  // 一次性预设：用完即清，避免下次手动点上传还残留主题
  presetUploadTopic.value = '';
  presetUploadSubTopic.value = '';
}

// 从 URL 预填的上传主题/子主题（由 onMounted 解析）
const presetUploadTopic = ref('');
const presetUploadSubTopic = ref('');

// 监听上传弹窗里的主题切换
watch(uploadTopic, async (nv) => {
  uploadSubTopic.value = '';
  uploadSuggest.value = '';
  uploadSubs.value = [];
  if (nv) {
    try {
      const r = await listSubTopics(nv);
      uploadSubs.value = (r && r.sub_topics) || [];
    } catch (_) {}
  }
});

// 拖拽上传支持（用户要求："弹窗可以上传文档，或者拖拽上传"）
function onDrop(e) {
  e.preventDefault();
  const f = e.dataTransfer.files && e.dataTransfer.files[0];
  if (f) {
    uploadFile.value = f;
  }
}
function onDragOver(e) { e.preventDefault(); }
function onFileChange(e) {
  const f = e.target.files && e.target.files[0];
  if (f) uploadFile.value = f;
}

// AI 辅助决定子主题（用户要求："子主题可以 AI 辅助定"）
async function aiSuggestSubTopic() {
  if (!uploadTopic.value || !uploadFile.value) {
    uploadHint.value = '请先选择主题并上传文件';
    return;
  }
  uploadSuggestLoading.value = true;
  uploadSuggest.value = '';
  try {
    const params = new URLSearchParams({
      topicId: uploadTopic.value,
      filename: uploadFile.value.name
    });
    const r = await fetch('/api/docs/suggest-subtopic?' + params.toString());
    const j = await r.json();
    uploadSuggest.value = j.suggested || '';
    uploadHint.value = j.reason || '';
  } catch (e) {
    uploadHint.value = 'AI 推荐失败：' + (e.message || e);
  } finally {
    uploadSuggestLoading.value = false;
  }
}

// 确认上传
async function confirmUpload() {
  if (!uploadTopic.value) { uploadHint.value = '请选择主题'; return; }
  if (!uploadFile.value) { uploadHint.value = '请选择文件'; return; }
  // 格式校验
  const name = uploadFile.value.name.toLowerCase();
  if (!name.endsWith('.docx') && !name.endsWith('.pdf') && !name.endsWith('.md') && !name.endsWith('.txt')) {
    uploadHint.value = '暂不支持的格式，仅支持 .docx/.pdf/.md/.txt';
    return;
  }
  uploadSubmitting.value = true;
  try {
    const fd = new FormData();
    fd.append('file', uploadFile.value);
    fd.append('topicId', uploadTopic.value);
    if (uploadSubTopic.value) fd.append('subTopicId', uploadSubTopic.value);
    const r = await fetch('/api/docs/upload', { method: 'POST', body: fd });
    const j = await r.json();
    if (!j.ok) {
      uploadHint.value = '上传失败：' + (j.error || '');
      return;
    }
    if (j.note && j.note.indexOf('已存在') >= 0) {
      // 用户要求："如果该子主题已有该文，应该弹出提示"
      alert('已提示：该文档在「' + (j.subTopicId || '所选主题') + '」中已存在，已为你跳过重复入库。\n（不会重复抽取、也不会重复占用存储）');
    } else {
      uploadHint.value = '上传成功，LightRAG 正在抽取';
    }
    uploadOpen.value = false;
    page.value = 1;
    await loadList();
  } catch (e) {
    uploadHint.value = '上传失败：' + (e.message || e);
  } finally {
    uploadSubmitting.value = false;
  }
}

function toggleAll(v) {
  allSelected.value = !!v;
  if (v) selected.value = docs.value.map(d => d.id);
  else selected.value = [];
}
function toggleOne(id, v) {
  if (v) {
    if (!selected.value.includes(id)) selected.value.push(id);
  } else {
    selected.value = selected.value.filter(x => x !== id);
  }
  allSelected.value = selected.value.length === docs.value.length;
}

async function delOne(d) {
  if (!confirm('确认删除文档 "' + d.filename + '"？\n（如果该文档只归属一处，将彻底删除；如果多处引用，只移除当前映射）')) return;
  await fetch('/api/docs/' + d.id, { method: 'DELETE' });
  await loadList();
}
async function batchDelete() {
  if (!confirm('确认删除选中的 ' + selected.value.length + ' 条文档？')) return;
  for (const id of selected.value) {
    await fetch('/api/docs/' + id, { method: 'DELETE' });
  }
  selected.value = [];
  await loadList();
}

/**
 * 批量下载（用户要求："在文档列表页也有批量勾选下载的功能"）。
 *
 * 限制（EasyGraph 现状）：
 *   - lightrag-internal/ 路径下的文档（荔枝这套）当前不开放下载接口（详情页 download 端点 404）
 *   - 对 V4 暂存实现：在新页签逐条点 /api/docs/{id}/download；
 *     对返回成功的（200 + 文件流）浏览器自动开始下载；返回 404 + JSON 的就跳到一个提示页。
 *
 * 因为单 LightRAG 暂未开放文件透传，这里弹一个汇总提示：哪些文件"暂不可下载"。
 */
async function batchDownload() {
  if (!selected.value.length) return;
  let okCount = 0, failCount = 0;
  for (const id of selected.value) {
    const r = await fetch('/api/docs/' + encodeURIComponent(id) + '/download');
    if (r.ok) {
      // 拿到 blob → 触发下载
      const blob = await r.blob();
      const d = (docs.value.find(d => d.id === id) || {}).filename || (id + '.bin');
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url; a.download = d;
      document.body.appendChild(a); a.click(); a.remove();
      URL.revokeObjectURL(url);
      okCount++;
    } else {
      failCount++;
    }
  }
  alert('批量下载完成：\n成功 ' + okCount + ' 条，失败 ' + failCount + ' 条（EasyGraph 暂未透传 LightRAG 内部文件下载）');
}

// 单击行某行的下载（用户要求："应该有文档下载的功能"）
async function downloadOne(d) {
  const r = await fetch('/api/docs/' + encodeURIComponent(d.id) + '/download');
  if (r.ok) {
    const blob = await r.blob();
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url; a.download = d.filename;
    document.body.appendChild(a); a.click(); a.remove();
    URL.revokeObjectURL(url);
  } else {
    let msg = '下载失败';
    try { const j = await r.json(); msg = j.error || msg; } catch (_) {}
    alert(msg);
  }
}

// 概览弹窗：把文档 id 交给共享组件 DocInfoDialog（它自己负责拉取 /api/docs/{id}/info）
function openInfo(d) {
  infoDocId.value = d.id;
  infoDialogOpen.value = true;
}

onMounted(async () => {
  await loadTopics();
  // 接受 URL 参数预选主题/子主题（从 TopicView "文档管理" 按钮带过来的）
  const rq = route.query;
  if (rq.topicId) filterTopic.value = String(rq.topicId);
  await loadSubs();
  if (rq.subTopicId) filterSubTopic.value = String(rq.subTopicId);
  await loadList();

  /*
   * URL ?upload=1 → 自动打开上传弹窗 + 预填主题
   * 用户最新要求"主题页点击下方上传文档按钮，跳转不对，不应该跳到主题页，
   *   而是跳到文档管理页，并弹出上传文档框，且主题写好从哪过主题跳过来的"
   *   + "如果从文档管理页点击上传文档，里面的主题，子主题应该默认写上当前筛选情况"
   *
   * 顺序：
   *   1) 把 URL 上的 topicId/subTopicId 同步到 presetUploadX
   *   2) 等 nextTick 让 uploadSubs 准备好（openUpload 内部拉子主题列表）
   *   3) 调 openUpload 让弹窗打开 + 主题预填
   */
  if (rq.upload) {
    presetUploadTopic.value = rq.topicId ? String(rq.topicId) : '';
    presetUploadSubTopic.value = rq.subTopicId ? String(rq.subTopicId) : '';
    // 用 setTimeout 把"打开弹窗"放到 onMounted 之后，避免 DOM 还没挂载
    setTimeout(() => {
      openUpload();
    }, 100);
  }
});
</script>

<style scoped>
/* ============================================================
 * 页面根容器
 * ============================================================ */
.doc-page { padding: 14px 20px 22px; height: 100%; overflow: auto; box-sizing: border-box; font-size: 14px; }

/*
 * 顶部菜单条 —— 用户最新要求"行高太矮，稍微加高，且里面字体加大"
 *  + "查看每个文档的所属、抽取进度、被哪些主题共享"这个字调大
 *  - padding 12 → 18（行高加高）
 *  - title 20 → 22（让标题更醒目）
 *  - hint 14 → 16（用户要求"这个字调大"）
 *  - 全局按钮 size=default 已经够高，下面单独控制 el-select / el-input 高度
 */
.docbar {
  display: flex; align-items: center; gap: 12px;
  margin-bottom: 14px;
  padding: 12px 18px;
  background: rgba(255, 255, 255, .82);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  backdrop-filter: blur(4px);
}
.docbar .title {
  /* 用户要求"文档管理"主题大字号缩放：20 → 22 */
  font-size: 22px; font-weight: 800; color: #0f1a2a;
}
.docbar .hint {
  /* 用户要求"查看每个文档..."字调大：14 → 16 */
  font-size: 16px;
  color: #475569;
  font-weight: 500;
}
.docbar .spacer { flex: 1; }
/* 用户要求"行高太矮"：强制 element 表单控件行高 +4 */
.docbar :deep(.el-select__wrapper),
.docbar :deep(.el-input__wrapper) {
  min-height: 38px;
  font-size: 15px;
}
.docbar :deep(.el-button) {
  font-size: 15px;
}
.source-badge {
  font-size: 11px; padding: 2px 8px; border-radius: 999px; font-weight: 700;
  background: #f1f5f9; color: #64748b;
}
.source-badge.src-elasticsearch { background: #dbeafe; color: #1d4ed8; }
.source-badge.src-mysql { background: #f1f5f9; color: #475569; }

/*
 * 搜索 + 筛选条 —— 用户最新要求"上面菜单筛选框行高太矮，稍微加高，
 *   且里面字体加大"
 *   - padding 10x14 → 12x18 + background 玻璃感
 *   - 全局 :deep() 让里面的 el-select / el-input 行高加大
 */
.filter-bar {
  display: flex; gap: 10px; align-items: center; flex-wrap: wrap;
  margin-bottom: 12px;
  padding: 10px 18px;
  background: rgba(255, 255, 255, .82);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  backdrop-filter: blur(4px);
}
.filter-bar :deep(.el-select__wrapper),
.filter-bar :deep(.el-input__wrapper) {
  min-height: 38px;
  font-size: 15px;
}
.filter-bar :deep(.el-select__placeholder),
.filter-bar :deep(.el-input__inner) {
  font-size: 15px;
}

.empty {
  text-align: center; padding: 60px 0; color: #64748b;
}
.empty-icon { font-size: 48px; margin-bottom: 8px; }
.empty-text { font-size: 14px; margin-bottom: 6px; }
.empty-hint { font-size: 12px; color: #94a3b8; }

.doc-table {
  background: #fff; border-radius: 10px;
  border: 1px solid #e5e7eb; overflow: hidden;
}
.t-head, .t-row {
  display: grid;
  /* 12 列：序号 + 勾选 + 文档 + 主题 + 子主题 + 格式 + 状态 + 实体 + 关系 + 段落 + 更新 + 操作
     用户最新要求"更新时间列太窄加宽一行显示；名称列可以适当让空间、太长第二行；
     其他字段一行显示清晰；删除按钮不能丢"：
       - 三个名称列 minmax(0, fr) 可压缩 + 最多 2 行折行（把空间让给其他列）
       - 更新 130px 保证 "2026-10-12 18:50" 一行放下
       - 操作 210px 固定放 4 个按钮（表格最小宽 ~800px，任何屏幕都不裁切） */
  grid-template-columns:
    30px 30px               /* 序号 / 勾选 */
    220px                    /* 文档（约15字宽，不够放第二行） */
    100px                     /* 主题（~10字宽，居中） */
    100px                     /* 子主题（~10字宽，居中） */
    50px                     /* 格式 */
    76px                     /* 状态 */
    48px 48px 48px           /* 实体 / 关系 / 段落 */
    130px                    /* 更新（一行放下） */
    220px;                   /* 操作（概览/详情/下载/删除 一行+留白） */
  align-items: center; gap: 8px;
  padding: 12px 16px;
  text-align: center;        /* 全表居中 */
}
.c-cnt .cnt-row { display: flex; align-items: baseline; gap: 4px; line-height: 1.5; }
.c-cnt .cnt-row b { font-size: 14px; color: #0f1a2a; }
.c-cnt .cnt-row span { font-size: 12px; color: #64748b; }
.num { font-size: 14px; font-weight: 700; color: #0f1a2a; text-align: center; font-variant-numeric: tabular-nums; }
.num.is-na { color: #94a3b8; font-weight: 500; }
.na-tag { font-size: 14px; color: #94a3b8; font-weight: 500; }
.c-fmt { display: flex; justify-content: center; }
.fmt {
  display: inline-block; min-width: 28px; padding: 1px 6px; border-radius: 4px;
  font-size: 11px; font-weight: 800; letter-spacing: .3px; text-align: center;
  background: #f1f5f9; color: #475569; text-transform: uppercase;
}
.fmt-md   { background: #dbeafe; color: #1d4ed8; }
.fmt-pdf  { background: #fee2e2; color: #b91c1c; }
.fmt-docx { background: #dcfce7; color: #15803d; }
.fmt-txt  { background: #fef3c7; color: #b45309; }
.c-idx { color: #94a3b8; font-size: 12px; text-align: center; font-weight: 600; }
/* 名称类列：最多 2 行折行显示（用户要求"太长就第二行"，把空间让给其他字段） */
.c-fn, .c-topic, .c-sub {
  min-width: 0; overflow: hidden;
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical;
  word-break: break-all; line-height: 1.45;
}
/* 文档名左对齐（全表居中但文档名左对齐更易读） */
.c-fn { text-align: left; }
/* 更新时间：详细定义见后文 .c-time { display: flex; ... } 自适应距离布局 */
/* 操作列：详细定义见后文 .c-act { padding-left: 18px ... }（与更新时间拉开距离） */
.c-act :deep(.el-button) { padding: 0 6px; margin-left: 0; font-size: 12px; }
.t-head {
  background: #f1f5f9; color: #475569; font-weight: 700; font-size: 13px;
}
/*
 * 用户要求"操作列名居中在四个按钮中间"：
 *   操作列宽 220px / 4 个 link 按钮（无内边距文字宽度）+ gap 6px ≈ 180px，
 *   居中显示"操作"列头即可让人眼看到它正好在按钮之间。
 * 配合 .c-act justify-content: center 后，列头与列内按钮位置对齐。
 */
.c-act, .t-head .c-act { text-align: center; }
/*
 * 文档表格行 —— 行业优秀实践 hover "突出悬浮"效果
 * 用户最新要求"就像有些 app 选省份时放到突出像靠近观众一样，你看行业实践如何做美观"
 * 实现思路：
 *   1. 整行背景从浅灰渐变到浅蓝（视觉上"被选中"）
 *   2. 左侧 4px 蓝条 + 整行轻微上浮 1px（"靠近观众"感）
 *   3. 文档名字体色变蓝 + 加粗 + 字微微放大（"被聚焦"）
 *   4. 整体阴影变深（"悬浮"）
 *   5. 顶层 z-index 提高（盖住相邻行）
 * 之前是 .t-row:hover { background: #f8fafc; } 效果太弱（用户反馈）
 */
.t-row {
  border-top: 1px solid #f1f5f9;
  font-size: 14px;
  cursor: pointer;
  position: relative;
  transition: background .18s ease, box-shadow .18s ease, transform .18s ease, font-weight .18s;
  z-index: 1;
}
.t-row:hover {
  /* 整行背景：浅蓝渐变（行业实践：被聚焦行色调变化） */
  background: linear-gradient(95deg, #eff6ff 0%, #f0f9ff 70%, #ffffff 100%);
  /* 左侧 4px 蓝条 */
  box-shadow: inset 4px 0 0 0 #1f6feb, 0 6px 18px rgba(31, 111, 235, .18);
  /* 整行轻微上浮 1px（"靠近观众"感） */
  transform: translateY(-1px);
  border-color: #c7d2fe;
  /* 悬浮行 z-index 提高（盖住相邻行） */
  z-index: 2;
}
/* 文档名 hover 强调：变蓝 + 加粗 + 字微微放大 */
.t-row:hover .t-title,
.t-row:hover .sub {
  color: #1f6feb;
  font-weight: 800;
}
.t-row:hover .filename {
  color: #1f6feb;
}
/*
 * "更新时间"和"概览"按钮距离自适应：
 *   - 用户最新要求"根据值最后一个字符位置 + 与概览按钮拉开"
 *   - c-time 内部 c-time-text 固定宽度（容下 14 字 "2026-10-12 18:50"）
 *     + c-time-spacer 占满剩余空间（flex: 1）→ 时间文本右对齐、贴列右
 *     时间后留 24px 间距 → c-act 第一个按钮"概览"距离时间最后字符 24px（自适应）
 *   - c-act 内部按钮 gap = 6px
 *   - 实现后无论时间文本多长，"概览"按钮位置始终距离最后一个字符 24px
 */
.c-time {
  display: flex;
  align-items: center;
  gap: 0;
}
.c-time-text {
  flex: 0 0 auto;
  min-width: 124px;          /* 够放 "2026-10-12 18:50" 14 字 */
  white-space: nowrap;
  font-size: 13px;
  color: #34465c;
}
.c-time-spacer {
  flex: 1 1 auto;
  min-width: 24px;
}

/* 操作列：4 个 link 按钮一行放下 */
.c-act {
  display: flex; flex-wrap: nowrap; align-items: center; gap: 6px;
  white-space: nowrap;
  /* 用户要求"操作列名居中在四个按钮中间" */
  justify-content: center;
}
.filename { font-weight: 700; color: #0f1a2a; font-size: 14px; }
/* 三个名称(文档/主题/子主题)统一字体颜色 + 统一字号 + 统一字重 —— 用户要求"一致" */
.t-title, .sub { color: #0f1a2a; font-weight: 700; font-size: 14px; transition: color .15s; }
/* 可跳转的主题/子主题按钮样式：hover 加蓝色 + 下划线(行业实践:链接带颜色,但默认是文档名同色) */
.link { cursor: pointer; transition: color .15s, text-decoration .15s; }
.link:hover { color: #1f6feb !important; text-decoration: underline; }
.c-sub .dim { font-size: 11px; color: #94a3b8; }

.status {
  display: inline-block; padding: 2px 8px; border-radius: 999px;
  font-size: 11px; font-weight: 700; background: #f1f5f9; color: #475569;
  white-space: nowrap;
}
.status.s-extracted { background: #dcfce7; color: #15803d; }
.status.s-processing { background: #fef3c7; color: #b45309; }
.status.s-pending { background: #e0e7ff; color: #4338ca; }
.status.s-failed { background: #fee2e2; color: #b91c1c; }

/* ============== 详情弹窗（用户最新要求：去 IT 词，5 字段+子主题描述，美术友好） ============== */
.info-loading { text-align: center; padding: 40px 0; color: #64748b; font-size: 14px; }
.info-body { padding: 4px 0; }
.info-head {
  display: flex; align-items: center; gap: 12px;
  padding-bottom: 12px; border-bottom: 1px solid #e5e7eb; margin-bottom: 14px;
}
.info-name { font-size: 17px; font-weight: 800; color: #0f1a2a; flex: 1;
                  word-break: break-all; line-height: 1.4; }

.info-main-grid { display: block; }
.info-cells {
  display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 10px;
  margin-bottom: 14px;
}
.ic-cell {
  background: linear-gradient(135deg, #f8fafc 0%, #f1f5f9 100%);
  border: 1px solid #e2e8f0; border-radius: 10px; padding: 12px 14px;
  position: relative; overflow: hidden;
}
/* 顶部 3px 渐变色带，按列 index 变化 */
.ic-cell::before {
  content: ''; position: absolute; top: 0; left: 0; right: 0; height: 3px;
  background: linear-gradient(90deg, #6366f1, #8b5cf6);
}
.info-cells .ic-cell:nth-child(2)::before { background: linear-gradient(90deg, #3ecf6a, #4dd0c4); }
.info-cells .ic-cell:nth-child(3)::before { background: linear-gradient(90deg, #ff9f43, #ffd257); }
.info-cells .ic-cell:nth-child(4)::before { background: linear-gradient(90deg, #1f6feb, #7dd3fc); }
.info-cells .ic-cell:nth-child(5)::before { background: linear-gradient(90deg, #f43f5e, #fb7185); }
.info-cells .ic-cell:nth-child(6)::before { background: linear-gradient(90deg, #0ea5e9, #38bdf8); }
.ic-lbl { font-size: 13px; color: #475569; font-weight: 700; margin-bottom: 6px; }
.ic-val { font-size: 15px; font-weight: 800; color: #0f1a2a; line-height: 1.4;
          word-break: break-word; }
.ic-val .dim { color: #94a3b8; font-weight: 500; }
.ic-val.big { font-size: 28px; line-height: 1.2; color: #1f6feb; font-variant-numeric: tabular-nums; }
.ic-sub { font-size: 12px; color: #64748b; margin-top: 4px; line-height: 1.5; }

.bar { height: 4px; background: #e5e7eb; border-radius: 2px; margin-top: 6px; overflow: hidden; }
.bar-fill { height: 100%; background: linear-gradient(90deg, #6366f1, #8b5cf6); transition: width 0.3s; }

.info-section { margin-top: 12px; }
.s-lbl { font-size: 12px; color: #475569; font-weight: 700; margin-bottom: 6px; }

.events {
  max-height: 180px; overflow-y: auto;
  background: #f8fafc; border-radius: 8px; padding: 8px 10px;
  font-size: 12px;
}
.event {
  display: flex; gap: 8px; padding: 3px 0; border-bottom: 1px dashed #e5e7eb;
}
.event:last-child { border-bottom: none; }
.ev-time { font-family: ui-monospace, Menlo, Consolas, monospace; color: #64748b; min-width: 56px; }
.ev-stage { color: #6366f1; font-weight: 700; min-width: 80px; }
.ev-note { color: #334155; flex: 1; }

.refs {
  background: #f8fafc; border-radius: 8px; padding: 8px 10px;
}
.ref-item {
  display: flex; align-items: center; gap: 8px; padding: 4px 0;
  border-bottom: 1px dashed #e5e7eb; font-size: 13px;
}
.ref-item:last-child { border-bottom: none; }
.ref-item.self { background: #fef3c7; margin: 0 -10px; padding: 4px 10px; border-radius: 4px; }
.ref-topic { font-weight: 600; color: #1f2937; }
.ref-sub { font-size: 11px; color: #6366f1; }
.ref-self { font-size: 11px; color: #b45309; font-weight: 700; }
.ref-hint { font-size: 11px; color: #94a3b8; margin-top: 4px; }

.store { font-size: 12px; }
.store > div { display: flex; gap: 12px; padding: 4px 0; }
.st-lbl { color: #94a3b8; min-width: 120px; }
.mono { font-family: ui-monospace, Menlo, Consolas, monospace; color: #1f2937; }
.mono.small { font-size: 11px; color: #64748b; word-break: break-all; }

/* ===== 分页条（用户要求："加页面跳转、下一页等"） ===== */
.pagination-bar {
  display: flex; align-items: center; gap: 10px;
  margin-top: 14px; padding: 10px 14px;
  background: #fff; border: 1px solid #e5e7eb; border-radius: 10px;
  font-size: 13px; color: #475569;
}
.pagination-bar .pg-info b { color: #1f6feb; font-size: 15px; }
.pagination-bar .pg-cur {
  display: inline-block; min-width: 60px; text-align: center;
  background: linear-gradient(180deg, #6366f1, #4f46e5); color: #fff;
  border-radius: 999px; padding: 4px 10px; font-weight: 700;
}
.pagination-bar .pg-jump { font-size: 12px; color: #64748b; }
.spacer2 { flex: 1; }

/* 排序 label（让用户知道这是控制排序的） */
.sort-label {
  font-size: 12px; color: #475569; font-weight: 700;
  padding: 0 4px;
}

/* ===== 上传弹窗 ===== */
.upload-form { display: flex; flex-direction: column; gap: 14px; padding: 4px 0; }
.up-row { display: flex; align-items: center; gap: 8px; }
.up-lbl { width: 70px; text-align: right; font-size: 13px; color: #475569; font-weight: 600; }
.up-drop {
  border: 2px dashed #c5d4e8; border-radius: 10px;
  background: #f8fafc; padding: 24px; text-align: center; cursor: pointer;
  transition: background 0.15s, border-color 0.15s;
}
.up-drop:hover { background: #eef2f8; border-color: #6366f1; }
.up-icon { font-size: 32px; margin-bottom: 6px; }
.up-tip { font-size: 14px; color: #1f2937; font-weight: 600; }
.up-sub { font-size: 11px; color: #94a3b8; margin-top: 4px; }
.up-file {
  display: flex; align-items: center; gap: 14px; justify-content: center;
  font-size: 13px;
}
.up-file-name { font-weight: 700; color: #1f2937; }
.up-file-size { color: #64748b; font-size: 11px; }
.up-hint {
  font-size: 12px; color: #1f6feb; background: #dbeafe;
  border-radius: 6px; padding: 8px 12px; line-height: 1.5;
}
</style>