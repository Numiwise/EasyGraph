<!--
  TopicView.vue —— V4 主题详情页（路由 /topic/:id）
  ------------------------------------------------------------
  V4 单主题的 4 tab 页：
    子主题  —— 列表 + 给每个 sub_topic 起 LightRAG 容器
    上传    —— multipart + 抽取进度轮询
    聊天    —— 流式 SSE 问答（rag / llm）
    图谱    —— Neo4j 实体采样
-->
<template>
  <div class="topic-page" v-if="topic">
    <!-- 顶部条 -->
    <div class="topic-bar">
      <el-button size="small" @click="goHome">‹ 首页</el-button>
      <h2 class="topic-title">{{ topic.title }}</h2>
      <el-tag size="small" :type="statusType(topic.status)">{{ topic.status }}</el-tag>
      <div class="spacer" />
      <el-button size="small" @click="reload" :loading="loading">🔄 刷新</el-button>
    </div>

    <p class="topic-desc">{{ topic.description }}</p>

    <!-- Tabs -->
    <el-tabs v-model="tab" class="topic-tabs">
      <!-- ============ 子主题 ============ -->
      <el-tab-pane label="子主题" name="subs">
        <div class="tab-bar">
          <el-button type="success" size="small" @click="provisionAll" :loading="provisioning">
            🚀 给所有子主题起 LightRAG 容器
          </el-button>
        </div>
        <el-table :data="subs" stripe>
          <el-table-column prop="orderIdx" label="#" width="60" />
          <el-table-column prop="name" label="名称" />
          <el-table-column prop="description" label="说明" show-overflow-tooltip />
          <el-table-column label="状态" width="120">
            <template #default="{row}">
              <el-tag size="small" :type="row.status === 'extracted' ? 'success' : 'warning'">
                {{ row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="容器" width="160">
            <template #default="{row}">
              <el-tag v-if="row.port" type="success" size="small">: {{ row.port }}</el-tag>
              <el-button v-else link size="small" @click="provisionOne(row)">▶ 启动</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <!-- ============ 上传 ============ -->
      <el-tab-pane label="上传文件" name="upload">
        <el-upload
          :auto-upload="true"
          :http-request="uploadFile"
          :show-file-list="false"
          multiple>
          <el-button type="primary">📤 选择文件上传</el-button>
        </el-upload>
        <p class="hint">上传后 LLM 自动判断归到哪个子主题，进度见下方</p>
        <el-divider />
        <h4>📊 抽取进度</h4>
        <div v-for="t in tracks" :key="t.trackId" class="track-row">
          <div style="margin-bottom:4px;font-size:13px">
            <b>{{ t.filename }}</b> · {{ t.stage }} · {{ t.progress }}%
          </div>
          <el-progress
            :percentage="t.progress"
            :status="t.stage === 'failed' ? 'exception' : (t.stage === 'done' ? 'success' : '')" />
        </div>
      </el-tab-pane>

      <!-- ============ 聊天 ============ -->
      <el-tab-pane label="聊天" name="chat">
        <div class="chat-wrap">
          <div ref="chatBox" class="chat-msgs">
            <div v-for="(m, i) in messages" :key="i" class="chat-msg"
                 :class="{ fromUser: m.role === 'user', fromAi: m.role === 'ai' }">
              <div class="chat-bubble">{{ m.text }}</div>
            </div>
          </div>
          <div class="chat-input">
            <el-input
              v-model="query"
              type="textarea"
              :rows="2"
              placeholder="按 Ctrl+Enter 发送"
              @keydown.ctrl.enter="send" />
            <div class="chat-actions">
              <el-radio-group v-model="mode" size="small">
                <el-radio-button label="rag">RAG</el-radio-button>
                <el-radio-button label="llm">纯 LLM</el-radio-button>
              </el-radio-group>
              <el-button type="primary" @click="send" :loading="sending">发送</el-button>
            </div>
          </div>
        </div>
      </el-tab-pane>

      <!-- ============ 图谱 ============ -->
      <el-tab-pane label="图谱" name="graph">
        <div class="tab-bar">
          <el-button size="small" @click="loadWorkspaces">🔄 刷新 workspaces</el-button>
        </div>
        <el-table :data="workspaces" stripe>
          <el-table-column prop="label" label="workspace label" />
          <el-table-column prop="count" label="节点数" width="100" />
          <el-table-column label="操作" width="200">
            <template #default="{row}">
              <el-button size="small" link @click="loadEntities(row.label)">采样实体</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div v-if="entities.length" style="margin-top:16px">
          <h4>{{ selectedLabel }} 前 {{ entities.length }} 个实体</h4>
          <el-tag v-for="(e, i) in entities" :key="i" style="margin:4px">
            {{ e.name }} ({{ e.type }})
          </el-tag>
        </div>
      </el-tab-pane>
    </el-tabs>
  </div>

  <!-- 没有 topic 时的占位 -->
  <div v-else class="topic-loading">
    <p v-if="loading">加载中...</p>
    <p v-else>未找到主题，<el-button link @click="goHome">返回首页</el-button></p>
  </div>
</template>

<script setup>
import { ref, onMounted, watch, nextTick } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { api } from '../composables/useNeo4j.js';
import { getTopic } from '../composables/useTopics.js';
import { streamRag } from '../api/chat.js';

const route = useRoute();
const router = useRouter();

const topic = ref(null);
const subs = ref([]);
const loading = ref(false);
const tab = ref(route.query.tab || 'subs');

/* 子主题容器 */
const provisioning = ref(false);
const containerPorts = ref({}); // subTopicId -> port

/* 上传 */
const tracks = ref([]);

/* 聊天 */
const messages = ref([]);
const query = ref('');
const mode = ref('rag');
const sending = ref(false);
const chatBox = ref(null);

/* 图谱 */
const workspaces = ref([]);
const entities = ref([]);
const selectedLabel = ref('');

/* ============ 数据加载 ============ */
async function reload() {
  const id = route.params.id;
  if (!id) {
    goHome();
    return;
  }
  loading.value = true;
  try {
    const r = await getTopic(id);
    topic.value = r.topic || r;
    subs.value = (r.sub_topics || []).map(s => ({ ...s }));
    // 检查已起的容器
    for (const s of subs.value) {
      try {
        const r2 = await fetch(`/api/orch/provision?subTopicId=${s.id}`, { method: 'GET' }).then(r => r.ok ? r.json() : null);
        // GET 不存在，POST 才起；改用 inferring 已有：直接 queryData 健康检查
      } catch {}
    }
  } catch (e) {
    ElMessage.error(e.message);
  } finally {
    loading.value = false;
  }
}

watch(() => route.params.id, reload);
onMounted(reload);

/* ============ 子主题容器 ============ */
async function provisionOne(row) {
  try {
    const r = await fetch(`/api/orch/provision?subTopicId=${row.id}`, { method: 'POST' });
    const j = await r.json();
    if (!j.ok) throw new Error(j.error || 'provision 失败');
    row.port = j.hostPort;
    ElMessage.success(`容器已起 :${j.hostPort}`);
  } catch (e) {
    ElMessage.error(e.message);
  }
}
async function provisionAll() {
  provisioning.value = true;
  for (const s of subs.value) {
    if (!s.port) await provisionOne(s);
  }
  provisioning.value = false;
}

/* ============ 上传 ============ */
async function uploadFile(req) {
  if (!topic.value) return;
  const fd = new FormData();
  fd.append('files', req.file);
  const r = await fetch(`/api/upload?topicId=${topic.value.id}`, { method: 'POST', body: fd });
  const j = await r.json();
  if (!j.ok) { ElMessage.error(j.error); return; }
  ElMessage.success(`上传成功，pipeline 已启动`);
  for (const tid of j.trackIds || []) {
    tracks.value.push({ trackId: tid, filename: req.file.name, stage: 'init', progress: 0 });
    pollTrack(tid);
  }
}
async function pollTrack(tid) {
  for (let i = 0; i < 120; i++) {
    await new Promise(r => setTimeout(r, 2000));
    try {
      const r = await fetch(`/api/ingest/${tid}`).then(r => r.json());
      const t = tracks.value.find(x => x.trackId === tid);
      if (t) { t.stage = r.stage; t.progress = r.progress; }
      if (r.stage === 'done' || r.stage === 'failed') break;
    } catch {}
  }
}

/* ============ 聊天 ============ */
async function send() {
  if (!query.value.trim() || !topic.value) return;
  const userText = query.value.trim();
  messages.value.push({ role: 'user', text: userText });
  query.value = '';
  sending.value = true;
  const aiMsg = { role: 'ai', text: '' };
  messages.value.push(aiMsg);
  try {
    let acc = '';
    await streamRag(topic.value.id, userText, { mode: mode.value }, (delta, full) => {
      acc = full;
      aiMsg.text = full;
    });
    if (!acc) aiMsg.text = '[空响应]';
  } catch (e) {
    aiMsg.text = '[ERROR] ' + e.message;
  } finally {
    sending.value = false;
    await nextTick();
    chatBox.value?.scrollTo({ top: 99999, behavior: 'smooth' });
  }
}

/* ============ 图谱 ============ */
async function loadWorkspaces() {
  const r = await api.listWorkspaces();
  workspaces.value = r.workspaces || [];
}
async function loadEntities(label) {
  selectedLabel.value = label;
  const r = await api.sampleEntities(label, 10);
  entities.value = r.entities || [];
}

/* ============ helpers ============ */
function statusType(s) {
  return ({ ready: 'success', building: 'warning', draft: 'info', deleted: 'danger' })[s] || 'info';
}
function goHome() {
  router.push('/');
}
</script>

<style scoped>
.topic-page {
  height: 100%;
  overflow: auto;
  padding: 18px 22px;
  background: #f7f8fa;
}
.topic-loading {
  padding: 80px 20px;
  text-align: center;
  color: #888;
}

.topic-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 4px;
}
.topic-title {
  margin: 0;
  font-size: 18px;
  color: #2a4365;
}
.spacer { flex: 1; }
.topic-desc {
  margin: 4px 0 16px 0;
  color: #777;
  font-size: 13px;
}

.topic-tabs {
  background: #fff;
  border-radius: 8px;
  padding: 12px 16px 20px;
}

.tab-bar {
  margin-bottom: 10px;
}

.hint {
  margin: 8px 0 0 0;
  color: #888;
  font-size: 12px;
}

.track-row {
  margin-bottom: 12px;
}

/* chat */
.chat-wrap {
  display: flex;
  flex-direction: column;
  height: calc(100vh - 280px);
  min-height: 400px;
}
.chat-msgs {
  flex: 1;
  overflow-y: auto;
  background: #f7f8fa;
  border-radius: 8px;
  padding: 12px;
  margin-bottom: 12px;
}
.chat-msg {
  margin-bottom: 10px;
  display: flex;
}
.chat-msg.fromUser { justify-content: flex-end; }
.chat-msg.fromAi { justify-content: flex-start; }
.chat-bubble {
  max-width: 70%;
  padding: 10px 14px;
  border-radius: 12px;
  font-size: 14px;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-word;
}
.fromUser .chat-bubble {
  background: #2a4365;
  color: #fff;
}
.fromAi .chat-bubble {
  background: #fff;
  border: 1px solid #e6e8eb;
  color: #222;
}
.chat-input {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.chat-actions {
  display: flex;
  gap: 8px;
  align-items: center;
  justify-content: flex-end;
}
</style>
