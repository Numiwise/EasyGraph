<!--
  TopicView.vue —— 专题详情管理页（路由 /topic/:id 或 /topic）
  ================================================================
  v3.0 P11 新增页面。设计目的：
    用户需求 #2：「文件列表放在哪里设计好看」
    行业实践（Notion / Obsidian / Confluence / 飞书文档）：
      - 把"专题详情"放在和"建图"并列的位置（不是藏在 InitView 内）
      - 文件列表是专题的"核心资产"，必须有一览表
      - 文件维度的二级 tab 按 ws 分组（master / 维度1 / 维度2 ...）
      - 每条文件显示：文件名 / 大小 / 上传时间 / sha256 / docId / 跨专题复用次数
      - 顶部"上传文件"按钮可快速追加（v2.0 InitView 走建图流程，本页走追加流程）

  路由：
    /topic                  → 当前激活专题（默认路由 fallback）
    /topic/:id              → 专题详情
    /topic/:id/files/:wsId  → 单一维度的文件列表（备用，暂不实现，列表页内可切换 ws）
-->
<template>
  <div class="topic-page">
    <div class="bar">
      <span class="brand">
        <span class="title">{{ topicMeta?.appTitle || '专题详情' }}</span>
        <el-tag v-if="topicMeta?.status" size="small" :type="statusTagType">{{ statusText }}</el-tag>
      </span>
      <el-button size="small" @click="goHome">‹ 首页</el-button>
      <el-button size="small" type="primary" @click="showUploadDialog">📤 追加文件</el-button>
    </div>

    <!-- 概览卡片 -->
    <div class="overview">
      <div class="overview-card">
        <div class="ov-num">{{ topicMeta?.dimCount || 0 }}</div>
        <div class="ov-lbl">维度数</div>
      </div>
      <div class="overview-card">
        <div class="ov-num">{{ totalFiles }}</div>
        <div class="ov-lbl">已上传文件</div>
      </div>
      <div class="overview-card">
        <div class="ov-num">{{ topicMeta?.wsIds?.length || 0 }}</div>
        <div class="ov-lbl">工作区</div>
      </div>
      <div class="overview-card">
        <div class="ov-num">{{ topicMeta?.entityCount || 0 }}</div>
        <div class="ov-lbl">实体</div>
      </div>
    </div>

    <!-- 文件列表（按 ws 分组，可切换 Tab） -->
    <div class="files-section">
      <div class="section-title">
        📂 文件清单
        <span class="hint">按维度分组显示 · sha256 去重 · 跨专题复用自动标记</span>
      </div>
      <el-tabs v-model="activeWs" v-if="wsList.length > 0">
        <el-tab-pane
          v-for="(w, idx) in wsList"
          :key="w"
          :label="`${idx === 0 ? '总图' : '维度 ' + idx} (${wsFileCount(w)})`"
          :name="w">
          <div v-if="loading" class="loading-tip">加载中…</div>
          <el-empty v-else-if="filesByWs[w]?.length === 0" description="还没有文件，去右上角追加吧" />
          <el-table v-else :data="filesByWs[w]" stripe>
            <el-table-column label="文件名" min-width="220">
              <template #default="{ row }">
                <span class="fname">📄 {{ row.filename }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="size" label="大小" width="100">
              <template #default="{ row }">{{ formatSize(row.size) }}</template>
            </el-table-column>
            <el-table-column prop="sha256" label="sha256" min-width="160">
              <template #default="{ row }">
                <code class="sha">{{ row.sha256.slice(0, 12) }}…</code>
              </template>
            </el-table-column>
            <el-table-column prop="uploadedAt" label="上传时间" width="180">
              <template #default="{ row }">{{ formatDate(row.uploadedAt) }}</template>
            </el-table-column>
            <el-table-column label="复用" width="120">
              <template #default="{ row }">
                <el-tag v-if="row.globalUploadCount && row.globalUploadCount > 1"
                        type="success" size="small">
                  ✨ {{ row.globalUploadCount }} 个专题
                </el-tag>
                <span v-else class="dim-text">仅本专题</span>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="100">
              <template #default="{ row }">
                <el-tag v-if="row.docId" type="success" size="small">已抽取</el-tag>
                <el-tag v-else type="info" size="small">未抽取</el-tag>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
      </el-tabs>
      <el-empty v-else description="没有维度数据" />
    </div>

    <!-- 跨专题复用候选（行业做法：明示"其他专题已抽过这些文件，要不要复用"） -->
    <div v-if="reuseCandidates.length > 0" class="reuse-section">
      <div class="section-title">
        ✨ 跨专题复用候选
        <span class="hint">这些文件在其他专题已经抽取过；如本专题需要可点击复用（避免重复抽取）</span>
      </div>
      <el-table :data="reuseCandidates" stripe>
        <el-table-column prop="filename" label="文件名" min-width="220" />
        <el-table-column prop="size" label="大小" width="100">
          <template #default="{ row }">{{ formatSize(row.size) }}</template>
        </el-table-column>
        <el-table-column prop="uploadedByTopicId" label="来源专题" min-width="180" />
        <el-table-column prop="uploadCount" label="复用次数" width="100" />
        <el-table-column prop="firstUploadedAt" label="首次上传" width="180">
          <template #default="{ row }">{{ formatDate(row.firstUploadedAt) }}</template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 上传对话框 -->
    <el-dialog v-model="uploadDialogVisible" title="追加文件到维度" width="540px">
      <el-form label-width="100px">
        <el-form-item label="目标维度">
          <el-select v-model="uploadDimIdx" placeholder="选择维度">
            <el-option
              v-for="(w, idx) in wsList"
              :key="w"
              :value="idx"
              :label="idx === 0 ? '总图（汇总所有维度）' : `维度 ${idx} · ${w.slice(-6)}`" />
          </el-select>
        </el-form-item>
        <el-form-item label="选择文件">
          <el-upload
            :auto-upload="false"
            multiple
            accept=".md"
            :on-change="(f) => uploadFiles.push(f)"
            :on-remove="(f) => uploadFiles.splice(uploadFiles.indexOf(f), 1)"
            :file-list="uploadFiles"
            drag>
            <div style="padding: 12px 0;">
              <em>点击或拖入 .md 文件</em>
              <div class="el-upload__tip">仅 markdown，多选；上传后立即推 LightRAG</div>
            </div>
          </el-upload>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="uploadDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="uploading" @click="submitUpload">
          提交 ({{ uploadFiles.length }} 个)
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import {
  getTopic, listTopicFiles, listReuseCandidates,
  uploadDimFiles,
} from '../composables/useTopics.js';

const route = useRoute();
const router = useRouter();

const topicMeta = ref(null);
const filesByWs = ref({});
const reuseCandidates = ref([]);
const loading = ref(false);
const activeWs = ref('');

const uploadDialogVisible = ref(false);
const uploadDimIdx = ref(1);
const uploadFiles = ref([]);
const uploading = ref(false);

const wsList = computed(() => topicMeta.value?.wsIds || []);
const totalFiles = computed(() => {
  let n = 0;
  for (const arr of Object.values(filesByWs.value)) n += arr.length;
  return n;
});

const statusText = computed(() => {
  const m = topicMeta.value;
  if (!m) return '';
  return ({
    draft: '草稿',
    building: '建图中',
    ready: '已就绪',
    deleted: '已删除',
  })[m.status] || m.status;
});
const statusTagType = computed(() => {
  return ({
    draft: 'info',
    building: 'warning',
    ready: 'success',
    deleted: 'danger',
  })[topicMeta.value?.status] || '';
});

function wsFileCount(wsId) {
  return (filesByWs.value[wsId] || []).length;
}

async function load() {
  const tid = route.params.topicId || route.params.id;
  if (!tid) {
    ElMessage.warning('请从专题列表进入');
    router.push('/');
    return;
  }
  loading.value = true;
  try {
    const meta = await getTopic(tid);
    topicMeta.value = meta;
    // 默认 tab = 总图
    activeWs.value = meta.wsIds[0];
    // 并行拉每个 ws 的文件 + 复用候选
    await Promise.all([
      loadFiles(tid, meta.wsIds),
      loadReuse(tid),
    ]);
  } catch (err) {
    ElMessage.error('加载失败：' + (err.message || err));
  } finally {
    loading.value = false;
  }
}

async function loadFiles(tid, wsIds) {
  const result = {};
  await Promise.all(wsIds.map(async (w) => {
    const r = await listTopicFiles(tid, w);
    result[w] = r.files || [];
  }));
  filesByWs.value = result;
}

async function loadReuse(tid) {
  try {
    const r = await listReuseCandidates(tid);
    reuseCandidates.value = r.candidates || [];
  } catch {
    reuseCandidates.value = [];
  }
}

function showUploadDialog() {
  uploadDialogVisible.value = true;
  uploadFiles.value = [];
  uploadDimIdx.value = 1;  // 默认维度 1（跳过 master）
}

async function submitUpload() {
  if (uploadFiles.value.length === 0) {
    ElMessage.warning('请先选择文件');
    return;
  }
  if (uploadDimIdx.value === null || uploadDimIdx.value === undefined) {
    ElMessage.warning('请选择维度');
    return;
  }
  uploading.value = true;
  try {
    const tid = route.params.topicId;
    const r = await uploadDimFiles(tid, uploadDimIdx.value, uploadFiles.value);
    const okCt = (r.files || []).filter(f => f.status === 'ok').length;
    const dupCt = (r.files || []).filter(f => f.status === 'duplicate').length;
    ElMessage.success(`上传完成：${okCt} 成功${dupCt ? `，${dupCt} 重复跳过` : ''}`);
    uploadDialogVisible.value = false;
    await loadFiles(tid, wsList.value);
  } catch (err) {
    ElMessage.error('上传失败：' + (err.message || err));
  } finally {
    uploading.value = false;
  }
}

function goHome() { router.push('/'); }

function formatSize(b) {
  if (!b) return '';
  if (b < 1024) return b + ' B';
  if (b < 1024 * 1024) return Math.round(b / 1024) + ' KB';
  return (b / 1024 / 1024).toFixed(1) + ' MB';
}

function formatDate(iso) {
  if (!iso) return '';
  try {
    const d = new Date(iso);
    const pad = (n) => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${pad(d.getMonth()+1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  } catch { return iso; }
}

watch(() => route.params.topicId, () => load(), { immediate: true });
onMounted(() => {
  document.title = '专题详情';
});
</script>

<style scoped>
.topic-page {
  width: 100%;
  height: 100%;
  overflow-y: auto;
  background: linear-gradient(135deg, #d9e4f5 0%, #d2def0 50%, #e0d6ee 100%);
}
.bar {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 16px;
  background: linear-gradient(95deg, var(--chrome, #1f2d3d), var(--chrome-2, #2a4365));
  color: #fff;
  box-shadow: 0 2px 10px rgba(20, 30, 55, .28);
}
.bar .brand { display: flex; align-items: center; gap: 8px; flex: 1; }
.bar .title { font-size: 16px; font-weight: 700; }

.overview {
  max-width: 1280px;
  margin: 16px auto;
  padding: 0 16px;
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 12px;
}
.overview-card {
  background: rgba(255, 255, 255, .85);
  border: 1px solid var(--border, #dbe6f5);
  border-radius: 12px;
  padding: 16px;
  text-align: center;
  box-shadow: 0 6px 14px rgba(28, 39, 66, .10);
}
.ov-num {
  font-size: 26px;
  font-weight: 900;
  background: linear-gradient(92deg, #1f6feb, #9333ea);
  -webkit-background-clip: text; background-clip: text;
  -webkit-text-fill-color: transparent;
}
.ov-lbl {
  font-size: 12px;
  color: var(--text-2, #4a5876);
  margin-top: 2px;
  letter-spacing: .3px;
}

.files-section, .reuse-section {
  max-width: 1280px;
  margin: 16px auto;
  padding: 0 16px;
}
.section-title {
  font-size: 14px;
  font-weight: 800;
  color: var(--text-1, #1f2d3d);
  margin-bottom: 12px;
  display: flex;
  align-items: baseline;
  gap: 8px;
}
.section-title .hint {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-3, #8590a3);
}
.loading-tip {
  text-align: center;
  padding: 32px 0;
  color: var(--text-3);
}
.fname { font-weight: 600; }
.sha {
  font-family: 'Consolas', 'Courier New', monospace;
  font-size: 11px;
  color: var(--text-3);
}
.dim-text {
  font-size: 11.5px;
  color: var(--text-3);
}
</style>