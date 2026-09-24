<!--
  InitView.vue —— v3.0 通用化的"专题初始化向导"（三步）
  ================================================================
  业务用途：
    这是 v3.0 新增的核心入口。当教师想做新专题时，进入 /init 走完
    三步向导：
      步骤 1：基本信息（专题名 + 维度数）
      步骤 2：维度配置（每个维度的标题 + 上传文件）
      步骤 3：建图完成
    走完后跳到首页进入正常教学。

  Vue 3 基础概念（给初学者）：
    - reactive / ref：响应式状态
    - computed：派生状态
    - watch：监听 prop / 路由变化
    - onMounted：生命周期
-->
<template>
  <div class="init-page">
    <div id="bar">
      <span class="brand">
        <span class="title">专题初始化向导</span>
      </span>
      <el-button size="small" @click="goHome">‹ 返回首页</el-button>
    </div>

    <div class="steps-wrap">
      <el-steps :active="stepIdx - 1" finish-status="success" align-center>
        <el-step title="基本信息" />
        <el-step title="维度配置" />
        <el-step title="建图完成" />
      </el-steps>
    </div>

    <!-- 步骤 1 -->
    <div v-show="stepIdx === 1" class="step-card">
      <h2>第 1 步：基本信息</h2>
      <p class="hint">
        教师填写专题名 + 选择维度数。建议 4-8 维（每个维度资料太少会稀疏）。
      </p>
      <el-form :model="basicForm" label-width="120px" style="max-width: 540px; margin: 24px auto;">
        <el-form-item label="专题名" required>
          <el-input
            v-model="basicForm.appTitle"
            placeholder="例如：茶文化 / 红楼梦 / 三星堆"
            maxlength="64"
            show-word-limit
            clearable />
        </el-form-item>
        <el-form-item label="维度数" required>
          <el-radio-group v-model="basicForm.dimChoice" @change="onDimChoiceChange">
            <el-radio-button :value="4">4 维</el-radio-button>
            <el-radio-button :value="6">6 维（推荐）</el-radio-button>
            <el-radio-button :value="8">8 维</el-radio-button>
            <el-radio-button :value="'custom'">自定义</el-radio-button>
          </el-radio-group>
          <div v-if="basicForm.dimChoice === 'custom'" style="margin-top: 8px;">
            <el-input-number
              v-model="basicForm.dimCount"
              :min="2"
              :max="32"
              :step="1"
              size="small" />
            <span class="form-tip">维</span>
          </div>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="creating" @click="onCreate">
            下一步：配置维度
          </el-button>
        </el-form-item>
      </el-form>
    </div>

    <!-- 步骤 2 -->
    <div v-show="stepIdx === 2" class="step-card">
      <h2>第 2 步：维度配置</h2>
      <p class="hint">
        为每个维度起个名字 + 上传 .md 资料（仅 .md 文件，多选）。
        总图会自动汇总所有维度的文件，无需重复上传。
      </p>

      <div class="dim-list">
        <div v-for="(dim, i) in dimForms" :key="i" class="dim-card">
          <div class="dim-head">
            <span class="dim-badge" :style="{ background: dimColor(i) }">{{ dim.badge }}</span>
            <el-input
              v-model="dim.name"
              :placeholder="`维度 ${i + 1} 的标题（可选）`"
              size="small"
              style="flex: 1; margin: 0 12px;" />
            <span class="file-count">
              {{ dim.files.length }} 个文件
            </span>
          </div>

          <el-upload
            :auto-upload="false"
            :multiple="true"
            :on-change="(file) => onFileSelected(file, i)"
            :on-remove="(file) => onFileRemoved(file, i)"
            :file-list="dim.files"
            accept=".md"
            drag
            class="dim-upload">
            <div class="el-upload__text">
              <em>点击或拖入 .md 文件</em>（仅 markdown，多选）
            </div>
            <template #tip>
              <div class="el-upload__tip">
                文件仅暂存在前端（不落盘），点击"开始构建"时会流式推到后端。
              </div>
            </template>
          </el-upload>

          <ul v-if="dim.files.length" class="file-list">
            <li v-for="f in dim.files" :key="f.uid">
              <span class="fname">{{ f.name }}</span>
              <span class="fsize">{{ formatSize(f.size) }}</span>
            </li>
          </ul>
        </div>
      </div>

      <div class="action-bar">
        <el-button @click="stepIdx = 1">‹ 上一步</el-button>
        <el-button type="primary" :loading="building" @click="onBuild">
          开始构建图谱（{{ totalFileCount }} 个文件）
        </el-button>
      </div>
    </div>

    <!-- 步骤 3 -->
    <div v-show="stepIdx === 3" class="step-card">
      <h2>第 3 步：建图完成</h2>
      <div v-if="buildError" class="build-error">
        <h3>❌ 建图失败</h3>
        <p>{{ buildError }}</p>
        <el-button @click="stepIdx = 2">‹ 返回上一步</el-button>
      </div>
      <div v-else-if="buildReadyCount === buildTotalCount && buildTotalCount > 0" class="build-success">
        <div class="success-icon">✓</div>
        <p class="success-title">专题「{{ createdTopic.appTitle }}」已就绪</p>
        <p class="success-meta">
          维度数：{{ createdTopic.dimCount }} · 实体：{{ entityCount }} · 关系：{{ edgeCount }}
        </p>
        <el-button type="primary" size="large" @click="goHome">
          进入首页查看
        </el-button>
      </div>
      <div v-else class="build-progress">
        <div class="progress-icon">⏳</div>
        <p class="progress-title">正在等待 LightRAG 实例启动</p>
        <p class="progress-meta">
          已就绪 {{ buildReadyCount }} / {{ buildTotalCount }} 个实例
        </p>
        <pre v-if="buildScriptPath" class="progress-cmd">{{ buildScriptPath }}</pre>
        <p class="progress-hint">
          请在<strong>宿主机</strong>执行上面这个 bash 脚本启动 LightRAG 容器。<br>
          容器启动后状态会自动转为"已就绪"。
        </p>
        <el-button @click="stepIdx = 2">‹ 返回上一步</el-button>
      </div>
    </div>

    <el-alert
      v-if="globalError"
      :title="globalError"
      type="error"
      :closable="false"
      show-icon
      style="max-width: 600px; margin: 16px auto;" />
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';

import {
  createTopic,
  getTopic,
  setCurrentTopicId
} from '../composables/useTopics.js';

const route = useRoute();
const router = useRouter();

const stepIdx = ref(1);
const globalError = ref('');

const basicForm = reactive({
  appTitle: '',
  dimChoice: 6,
  dimCount: 6,
});

function onDimChoiceChange(v) {
  if (v === 'custom') {
    basicForm.dimCount = 6;
  }
}

const creating = ref(false);
async function onCreate() {
  globalError.value = '';
  const title = basicForm.appTitle.trim();
  if (!title) {
    ElMessage.warning('请填写专题名');
    return;
  }
  const dc = basicForm.dimChoice === 'custom' ? basicForm.dimCount : basicForm.dimChoice;
  if (!(dc >= 1 && dc <= 64)) {
    ElMessage.warning('维度数必须在 1-64 之间');
    return;
  }
  creating.value = true;
  try {
    const meta = await createTopic(title, dc);
    setCurrentTopicId(meta.id);
    router.replace({ path: `/init/${encodeURIComponent(meta.id)}/dims` });
  } catch (err) {
    globalError.value = '创建失败：' + (err.message || err);
    ElMessage.error(globalError.value);
  } finally {
    creating.value = false;
  }
}

const dimForms = ref([]);
const createdTopic = ref({ id: '', appTitle: '', dimCount: 0, wsIds: [] });

function onFileSelected(file, dimIdx) {
  dimForms.value[dimIdx].files.push(file);
}
function onFileRemoved(file, dimIdx) {
  const arr = dimForms.value[dimIdx].files;
  const i = arr.findIndex(f => f.uid === file.uid);
  if (i >= 0) arr.splice(i, 1);
}

const DIM_COLORS = ['#4fa3ff', '#3ecf6a', '#ff7eb6', '#b28dff', '#ff9f43', '#4dd0c4', '#ea580c', '#dc2626', '#9333ea', '#0891b2', '#65a30d', '#db2777'];
function dimColor(i) { return DIM_COLORS[i % DIM_COLORS.length]; }

const totalFileCount = computed(() =>
  dimForms.value.reduce((sum, d) => sum + d.files.length, 0)
);

function formatSize(b) {
  if (!b) return '';
  if (b < 1024) return b + ' B';
  if (b < 1024 * 1024) return Math.round(b / 1024) + ' KB';
  return (b / 1024 / 1024).toFixed(1) + ' MB';
}

const building = ref(false);
const buildError = ref('');
const entityCount = ref(0);
const edgeCount = ref(0);
const buildScriptPath = ref('');
const buildMessage = ref('');
const buildReadyCount = ref(0);
const buildTotalCount = ref(0);
let _buildPollTimer = null;

async function onBuild() {
  globalError.value = '';
  building.value = true;
  buildError.value = '';
  try {
    if (totalFileCount.value === 0) {
      throw new Error('至少要给一个维度上传 .md 文件');
    }
    // P4: 调真实 build API（P3 占位 setTimeout 已移除）
    const { startBuild, getBuildStatus } = await import('../composables/useTopics.js');
    const r = await startBuild(createdTopic.value.id);
    if (!r.ok) throw new Error(r.error || '启动建图失败');
    buildScriptPath.value = r.scriptPath || '';
    buildMessage.value = r.message || '';
    buildTotalCount.value = r.wsCount || 0;
    buildReadyCount.value = 0;
    router.replace({ path: `/init/${encodeURIComponent(createdTopic.value.id)}/build` });
  } catch (err) {
    buildError.value = (err.message || String(err));
    ElMessage.error(buildError.value);
  } finally {
    building.value = false;
  }
}

// 轮询 build 状态（步骤 3）
async function pollBuildStatus() {
  if (!createdTopic.value.id) return;
  try {
    const { getBuildStatus, getTopic } = await import('../composables/useTopics.js');
    const s = await getBuildStatus(createdTopic.value.id);
    if (s.ok) {
      buildReadyCount.value = s.readyCount || 0;
      buildTotalCount.value = s.totalCount || 0;
      if (s.allReady) {
        // 全 ready → 拉一次专题详情拿 entityCount 等
        const meta = await getTopic(createdTopic.value.id);
        if (meta) {
          entityCount.value = (meta.entityCount || 0);
          edgeCount.value = (meta.edgeCount || 0);
        }
        // 停掉轮询
        if (_buildPollTimer) { clearInterval(_buildPollTimer); _buildPollTimer = null; }
      }
    }
  } catch (e) {
    // 静默忽略
  }
}

// 监听路由：/init/:id/dims 自动恢复 dimForms
watch(() => route.params.topicId, async (newId) => {
  if (!newId) return;
  globalError.value = '';
  try {
    const meta = await getTopic(newId);
    createdTopic.value = {
      id: meta.id,
      appTitle: meta.appTitle,
      dimCount: meta.dimCount,
      wsIds: meta.wsIds || [],
    };
    while (dimForms.value.length < meta.dimCount) {
      dimForms.value.push({ name: '', files: [] });
    }
    while (dimForms.value.length > meta.dimCount) dimForms.value.pop();
    if (route.path.endsWith('/build')) {
      stepIdx.value = 3;
      // 进入步骤 3：启动 build 状态轮询
      if (_buildPollTimer) clearInterval(_buildPollTimer);
      pollBuildStatus(); // 立即查一次
      _buildPollTimer = setInterval(pollBuildStatus, 3000);
    } else {
      stepIdx.value = 2;
    }
  } catch (err) {
    globalError.value = '加载专题失败：' + (err.message || err);
  }
}, { immediate: true });

onMounted(() => {
  if (!route.params.topicId) stepIdx.value = 1;
});

function goHome() {
  router.push('/');
}
</script>

<style scoped>
.init-page {
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  background: linear-gradient(135deg, #d9e4f5 0%, #d2def0 50%, #e0d6ee 100%);
  overflow-y: auto;
  padding-bottom: 40px;
}
#bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 14px;
  background: linear-gradient(95deg, var(--chrome), var(--chrome-2));
  color: var(--chrome-text);
  box-shadow: 0 2px 10px rgba(20, 30, 55, .28);
}
#bar .title {
  font-size: 16px;
  font-weight: 700;
  color: var(--chrome-text);
  white-space: nowrap;
  margin-right: 12px;
}
.steps-wrap {
  padding: 24px 14px 8px;
  background: rgba(255, 255, 255, 0.6);
}
.step-card {
  max-width: 880px;
  margin: 24px auto;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 14px;
  padding: 28px 36px;
  box-shadow: 0 18px 40px rgba(28, 39, 66, .12);
}
.step-card h2 {
  font-size: 18px;
  font-weight: 700;
  color: var(--text-1);
  margin: 0 0 8px;
}
.step-card .hint {
  font-size: 13px;
  color: var(--text-2);
  margin: 0 0 16px;
  line-height: 1.6;
}
.form-tip {
  margin-left: 12px;
  font-size: 13px;
  color: var(--text-2);
}
.dim-list {
  display: flex;
  flex-direction: column;
  gap: 14px;
  margin: 16px 0;
}
.dim-card {
  border: 1px solid var(--border);
  border-radius: 10px;
  padding: 14px 16px;
  background: var(--panel);
  transition: box-shadow 0.18s;
}
.dim-card:hover {
  box-shadow: 0 4px 14px rgba(28, 39, 66, .08);
}
.dim-head {
  display: flex;
  align-items: center;
  margin-bottom: 10px;
}
.dim-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: 6px;
  color: #fff;
  font-weight: 800;
  font-size: 14px;
}
.file-count {
  font-size: 12px;
  color: var(--text-2);
  white-space: nowrap;
}
.dim-upload {
  width: 100%;
}
.dim-upload :deep(.el-upload-dragger) {
  padding: 14px 0;
}
.file-list {
  list-style: none;
  margin: 8px 0 0;
  padding: 0;
  font-size: 12.5px;
  color: var(--text-2);
}
.file-list li {
  display: flex;
  justify-content: space-between;
  padding: 3px 8px;
  background: var(--surface-2);
  border-radius: 4px;
  margin-bottom: 3px;
}
.file-list .fname {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.file-list .fsize {
  flex: 0 0 auto;
  margin-left: 8px;
  color: var(--text-3);
}
.action-bar {
  display: flex;
  justify-content: space-between;
  margin-top: 20px;
  padding-top: 16px;
  border-top: 1px dashed var(--border-2);
}
.build-success {
  text-align: center;
  padding: 20px 0;
}
.success-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 64px;
  height: 64px;
  border-radius: 50%;
  background: var(--tint-green);
  color: var(--ok);
  font-size: 38px;
  font-weight: 700;
  margin-bottom: 16px;
}
.success-title {
  font-size: 18px;
  font-weight: 700;
  color: var(--text-1);
  margin: 0 0 8px;
}
.success-meta {
  font-size: 13px;
  color: var(--text-2);
  margin: 0 0 20px;
}
.build-error {
  text-align: center;
  padding: 20px 0;
}
.build-error h3 {
  color: var(--danger);
}
.build-progress {
  text-align: center;
  padding: 20px 0;
}
.progress-icon {
  font-size: 38px;
  margin-bottom: 12px;
  animation: qspin 1.4s linear infinite;
}
.progress-title {
  font-size: 17px;
  font-weight: 700;
  color: var(--text-1);
  margin: 0 0 6px;
}
.progress-meta {
  font-size: 13px;
  color: var(--text-2);
  margin: 0 0 14px;
}
.progress-cmd {
  display: inline-block;
  text-align: left;
  background: #1f2d3d;
  color: #d3def0;
  padding: 10px 14px;
  border-radius: 6px;
  font-family: 'Consolas', 'Courier New', monospace;
  font-size: 12px;
  max-width: 100%;
  overflow-x: auto;
  white-space: pre-wrap;
  word-break: break-all;
  margin: 0 0 12px;
}
.progress-hint {
  font-size: 12.5px;
  color: var(--text-2);
  line-height: 1.6;
  margin: 0 0 16px;
}
@keyframes qspin {
  to { transform: rotate(360deg); }
}
</style>