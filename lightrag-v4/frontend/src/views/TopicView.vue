<!--
  ============================================================================
  src/views/TopicView.vue —— V4 主题详情页（路由 /topic/:id）
  ============================================================================
  这是 V4 最复杂的一页。进入一个主题后，所有操作都在这：
    - 子主题 tab：看所有子主题 + 给每个起 LightRAG 容器
    - 上传 tab：传文件 + 看进度
    - 聊天 tab：流式问答
    - 图谱 tab：列 workspace + 采样实体

  ----------------------------------------------------------------------------
  Vue 3 / Element Plus 关键概念（给初学者看）
  ----------------------------------------------------------------------------

  (1) <el-tabs> + <el-tab-pane>
      Tabs 组件。v-model="tab" 绑当前激活 tab（字符串名）。
      el-tab-pane name="xxx" 决定 tab 名；label 是显示文字。

  (2) <el-table> + <el-table-column>
      表格。:data="subs" 绑数据数组；每一列 <el-table-column>。
      prop="字段名" 直接取 row[field] 渲染。
      show-overflow-tooltip 太长时悬浮显示。
      <template #default="{row}">  作用域插槽（拿 row 自定义渲染）
        type="success" "warning" 等控制 el-tag 颜色

  (3) <el-upload :http-request="uploadFile"
      上传组件。:auto-upload="true" 自动开始；
      :http-request 覆盖默认 XHR，用我们自己的 fetch 逻辑。
      :show-file-list="false" 不显示 Element 自带的文件列表（我们用自定义的 tracks 数组）。

  (4) <el-progress>
      进度条。:percentage="0..100"；:status 接受 'success' | 'warning' | 'exception' | ''

  (5) <el-input type="textarea" :rows="2"
      多行输入；rows 是行高。@keydown.ctrl.enter="send" 绑快捷键。

  (6) <el-radio-group> v-model + <el-radio-button>
      单选组（按钮式）。v-model 绑当前选中的 label。

  (7) $event 修饰符
      @click.stop   阻止冒泡
      @keydown.ctrl.enter   组合键监听

  (8) ref="chatBox" + chatBox.value?.scrollTo
      ref 拿到 DOM 引用（拿到真实的 <div> 节点）。
      聊天窗口的 .scrollTo() 是原生 DOM API：滚到底部。

  (9) watch(() => route.params.id, reload)
      watch 监听"路由参数 id 变化"时跑 reload。
      当 App.vue 顶部下拉切到不同主题时，URL 变化 → 这函数被触发。
============================================================================
-->
<template>
  <!-- 整页容器；v-if="topic" 表示 topic 加载好了再渲染（避免初次空对象错误） -->
  <div class="topic-page" v-if="topic">

    <!-- ============ 顶部条 ============ -->
    <div class="topic-bar">
      <!-- @click 跳回首页 -->
      <el-button size="small" @click="goHome">‹ 首页</el-button>
      <h2 class="topic-title">{{ topic.title }}</h2>
      <!-- 状态标签：颜色按 statusType() 选 -->
      <el-tag size="small" :type="statusType(topic.status)">{{ topic.status }}</el-tag>
      <div class="spacer" />
      <!-- 刷新按钮：转圈时禁用 -->
      <el-button size="small" @click="reload" :loading="loading">🔄 刷新</el-button>
    </div>

    <p class="topic-desc">{{ topic.description }}</p>

    <!-- ============ 4 个 Tab ============ -->
    <el-tabs v-model="tab" class="topic-tabs">

      <!-- ========== Tab 1: 子主题 ========== -->
      <el-tab-pane label="子主题" name="subs">
        <div class="tab-bar">
          <!-- 一键给所有子主题起容器；provisioning=true 时按钮转圈 -->
          <el-button type="success" size="small" @click="provisionAll" :loading="provisioning">
            🚀 给所有子主题起 LightRAG 容器
          </el-button>
        </div>
        <el-table :data="subs" stripe>
          <!-- prop 直接取 row[字段] 显示 -->
          <el-table-column prop="orderIdx" label="#" width="60" />
          <el-table-column prop="name" label="名称" />
          <!-- show-overflow-tooltip 太长悬浮显示完整 -->
          <el-table-column prop="description" label="说明" show-overflow-tooltip />
          <el-table-column label="状态" width="120">
            <!-- 作用域插槽 #default 接 row（el-table 自动传入当前行） -->
            <template #default="{row}">
              <el-tag size="small" :type="row.status === 'extracted' ? 'success' : 'warning'">
                {{ row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="容器" width="160">
            <template #default="{row}">
              <!-- row.port 由 provisionOne 写回，true=已起，false=未起 -->
              <el-tag v-if="row.port" type="success" size="small">: {{ row.port }}</el-tag>
              <el-button v-else link size="small" @click="provisionOne(row)">▶ 启动</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <!-- ========== Tab 2: 上传文件 ========== -->
      <el-tab-pane label="上传文件" name="upload">
        <!-- :auto-upload=true   选中文件自动开始上传（不点"上传"按钮） -->
        <!-- :http-request 接管：Element 默认 XHR 不够用（要带 topicId），我们写自己的 fetch -->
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
        <!-- tracks 数组里每条对应一行进度（一个文件一条） -->
        <div v-for="t in tracks" :key="t.trackId" class="track-row">
          <div style="margin-bottom:4px;font-size:13px">
            <b>{{ t.filename }}</b> · {{ t.stage }} · {{ t.progress }}%
          </div>
          <!-- :status 三态：exception / '' (默认) / success -->
          <el-progress
            :percentage="t.progress"
            :status="t.stage === 'failed' ? 'exception' : (t.stage === 'done' ? 'success' : '')" />
        </div>
      </el-tab-pane>

      <!-- ========== Tab 3: 聊天 ========== -->
      <el-tab-pane label="聊天" name="chat">
        <div class="chat-wrap">
          <!-- ref="chatBox" 让我们能在代码里滚到底；v-for 渲染每条消息 -->
          <div ref="chatBox" class="chat-msgs">
            <!-- 动态 class：fromUser / fromAi 用对象语法绑 -->
            <div v-for="(m, i) in messages" :key="i" class="chat-msg"
                 :class="{ fromUser: m.role === 'user', fromAi: m.role === 'ai' }">
              <div class="chat-bubble">{{ m.text }}</div>
            </div>
          </div>
          <div class="chat-input">
            <!-- textarea 绑 v-model.query；@keydown.ctrl.enter 是组合键（Ctrl+回车） -->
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

      <!-- ========== Tab 4: 图谱 ========== -->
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
        <!-- v-if="entities.length" 拿到实体才显示 -->
        <div v-if="entities.length" style="margin-top:16px">
          <h4>{{ selectedLabel }} 前 {{ entities.length }} 个实体</h4>
          <!-- v-for 渲染每个实体为 el-tag -->
          <el-tag v-for="(e, i) in entities" :key="i" style="margin:4px">
            {{ e.name }} ({{ e.type }})
          </el-tag>
        </div>
      </el-tab-pane>
    </el-tabs>
  </div>

  <!-- topic 还没拿到时（首次加载）显示占位 -->
  <div v-else class="topic-loading">
    <p v-if="loading">加载中...</p>
    <p v-else>未找到主题，<el-button link @click="goHome">返回首页</el-button></p>
  </div>
</template>

<!--
  <script setup> 组合式 API 语法糖：
    - 所有 import / const / function 写在顶层
    - 模板里直接用 const 变量
    - this 不需要
-->
<script setup>
/* ============ Imports ============ */
import { ref, onMounted, watch, nextTick, onBeforeUnmount } from 'vue';
// useRoute 拿当前路由（route.params.id 是 :id 那段）
// useRouter 拿 router 实例（router.push 编程式跳转）
import { useRoute, useRouter } from 'vue-router';
// ElMessage 是 Element Plus 的全局消息
import { ElMessage } from 'element-plus';

// 图谱相关 API（在 useNeo4j.js 里定义的 api 对象）
import { api } from '../composables/useNeo4j.js';
// 主题详情 API
import { getTopic } from '../composables/useTopics.js';
// 流式 RAG 问答（api/chat.js 里的 streamRag 函数）
import { streamRag } from '../api/chat.js';

const route = useRoute();
const router = useRouter();

/* ============ 数据状态（响应式 ref） ============ */
// topic：当前主题详情
const topic = ref(null);
// subs：当前主题的子主题数组（每条带 .port 字段标记容器是否起了）
const subs = ref([]);
const loading = ref(false);
// tab：当前激活的 tab 名（从 URL ?tab= 读，默认 'subs'）
const tab = ref(route.query.tab || 'subs');

/* 子主题容器编排 */
const provisioning = ref(false);

/* 上传进度（每条 {trackId, filename, stage, progress}） */
const tracks = ref([]);
// setInterval 的 id 存这里，onBeforeUnmount 时清掉避免内存泄漏
const pollHandles = new Set();

/* 聊天 */
const messages = ref([]);           // [{role:'user'|'ai', text}]
const query = ref('');
const mode = ref('rag');             // 'rag' 或 'llm'
const sending = ref(false);
const chatBox = ref(null);           // 聊天窗口的 DOM 引用

/* 图谱 */
const workspaces = ref([]);         // [{label, count}, ...]
const entities = ref([]);
const selectedLabel = ref('');

/* ============ 数据加载 / 路由切换 ============ */

/**
 * 加载当前路由主题的详情 + sub_topics。
 * 被 onMounted 和 watch 触发。
 */
async function reload() {
  // route.params.id 是 URL 里 /topic/:id 那段
  const id = route.params.id;
  // 没有 id 就回首页（理论上不会发生）
  if (!id) { goHome(); return; }

  // 1) loading 状态开启
  loading.value = true;
  try {
    // 2) 调 GET /api/topics/{id}
    //    r.topic 拿主题对象，r.sub_topics 拿子主题数组
    const r = await getTopic(id);
    // 3) 后端有时候直接返 Topic 实体，有时候包了一层 {topic, sub_topics}
    //    用 || 兼容两种
    topic.value = r.topic || r;
    // 4) 用 .map 创建新数组（响应式友好，不直接修改后端返回的对象）
    //    元素 .port 默认 undefined，provisionOne() 成功后会写 row.port
    subs.value = (r.sub_topics || []).map(s => ({ ...s }));
  } catch (e) {
    // 5) 错误用 ElMessage 弹提示
    ElMessage.error(e.message);
  } finally {
    // 6) 无论成功失败都恢复 loading
    loading.value = false;
  }
}

// 路由参数变化时也重新加载（用户在 App.vue 顶部下拉切到不同主题时）
// watch(参数, 回调)：参数变化时跑回调
watch(() => route.params.id, reload);
// 组件挂载完跑一次
onMounted(reload);

/* ============ 子主题容器编排 ============ */

/**
 * 给一个子主题起 LightRAG 容器。
 * POST /api/orch/provision?subTopicId=xxx
 * 后端真去 docker run 一个 v4-lightrag-xxx 容器。
 *
 * @param {object} row 子主题行（来自 subs 数组）
 */
async function provisionOne(row) {
  try {
    // 1) 调后端 provision 端点
    const r = await fetch(`/api/orch/provision?subTopicId=${row.id}`, { method: 'POST' });
    const j = await r.json();
    // 2) 后端返 ok=false 时抛错（会跳到 catch 块）
    if (!j.ok) throw new Error(j.error || 'provision 失败');
    // 3) 写回 row.port，触发响应式更新（表格立刻显示 ": 9721"）
    row.port = j.hostPort;
    ElMessage.success(`容器已起 :${j.hostPort}`);
  } catch (e) {
    ElMessage.error(e.message);
  }
}

/**
 * 批量：所有没起容器的子主题都 provision 一遍。
 * 顺序执行（不并发）—— provision 要占端口，并发会端口冲突。
 */
async function provisionAll() {
  // 1) 按钮变转圈
  provisioning.value = true;
  // 2) 顺序 await 每个
  for (const s of subs.value) {
    if (!s.port) await provisionOne(s);
  }
  // 3) 转圈结束
  provisioning.value = false;
}

/* ============ 上传文件 ============ */

/**
 * Element Plus el-upload 的 :http-request 接管函数。
 * req.file 是 Element 给的 file 对象（form data 自动包）。
 *
 * 流程：
 *   1) fetch POST /api/upload?topicId=xxx  (multipart/form-data)
 *   2) 后端立刻返 trackIds
 *   3) 每个 trackId 开一个 2s 间隔的轮询
 */
async function uploadFile(req) {
  if (!topic.value) return;
  // 1) 构造 FormData（fetch multipart 上传的标准做法）
  const fd = new FormData();
  fd.append('files', req.file);
  // 2) 上传
  const r = await fetch(`/api/upload?topicId=${topic.value.id}`, {
    method: 'POST',
    body: fd
  });
  const j = await r.json();
  if (!j.ok) { ElMessage.error(j.error); return; }
  ElMessage.success(`上传成功，pipeline 已启动`);
  // 3) 给每个 trackId 开轮询
  for (const tid of j.trackIds || []) {
    // 先放本地一份"骨架"记录，UI 立刻显示"等待中"
    tracks.value.push({ trackId: tid, filename: req.file.name, stage: 'init', progress: 0 });
    // 开 setInterval 轮询
    pollTrack(tid);
  }
}

/**
 * 轮询单个 trackId 的进度。
 * 每 2s 调一次 GET /api/ingest/{trackId}，更新对应行；
 * 状态变为 done/failed 时 clearInterval 终止。
 */
async function pollTrack(tid) {
  // setInterval 周期性调用；返回 id 用于后面 clearInterval
  const h = setInterval(async () => {
    try {
      // 1) 拉一次
      const r = await fetch(`/api/ingest/${tid}`).then(r => r.json());
      // 2) 找到 tracks 里对应的那条，更新 stage / progress
      const t = tracks.value.find(x => x.trackId === tid);
      if (t) { t.stage = r.stage; t.progress = r.progress; }
      // 3) 终态 → 清掉这个 setInterval
      if (r.stage === 'done' || r.stage === 'failed') {
        clearInterval(h);
        pollHandles.delete(h);
      }
    } catch {}
  }, 2000);   // 2 秒一次
  // 4) 存起来，onBeforeUnmount 时统一清
  pollHandles.add(h);
}

// 离开页面时清掉所有 setInterval（避免内存泄漏 / 后台轮询）
onBeforeUnmount(() => {
  for (const h of pollHandles) clearInterval(h);
  pollHandles.clear();
});

/* ============ 聊天 ============ */

/**
 * 调 /api/chat/stream 流式问答。
 * onDelta(delta, full) 每收到一段就更新 aiMsg.text；Vue 自动重新渲染。
 */
async function send() {
  // 简单校验
  if (!query.value.trim() || !topic.value) return;
  const userText = query.value.trim();
  // 1) 用户消息推进 messages 数组
  messages.value.push({ role: 'user', text: userText });
  // 2) 清空输入框
  query.value = '';
  // 3) 按钮变转圈
  sending.value = true;
  // 4) 先放一个"骨架"AI 消息，streamRag 回调里累加
  const aiMsg = { role: 'ai', text: '' };
  messages.value.push(aiMsg);
  try {
    // 5) 调流式问答；onDelta 每收到一段就更新 aiMsg.text
    //    注意：streamRag 内部会读 SSE 流，每次 data: 帧回调一次
    let acc = '';
    await streamRag(topic.value.id, userText, { mode: mode.value }, (delta, full) => {
      acc = full;
      aiMsg.text = full;        // 直接改 aiMsg.text，Vue 自动重新渲染
    });
    // 6) 兜底：流结束还空就显示"空响应"
    if (!acc) aiMsg.text = '[空响应]';
  } catch (e) {
    aiMsg.text = '[ERROR] ' + e.message;
  } finally {
    sending.value = false;
    // 7) 滚到底（nextTick = 等 DOM 更新完）
    await nextTick();
    chatBox.value?.scrollTo({ top: 99999, behavior: 'smooth' });
  }
}

/* ============ 图谱 ============ */
/**
 * 拉所有 Neo4j workspace label + 节点数。
 * 调 useNeo4j.js 里的 listWorkspaces() → GET /api/graph/workspaces
 */
async function loadWorkspaces() {
  const r = await api.listWorkspaces();
  workspaces.value = r.workspaces || [];
}

/**
 * 点"采样实体"按钮触发：调 GET /api/graph/entities?label=xxx
 * 拿到 50 个实体后渲染成 el-tag 列表。
 */
async function loadEntities(label) {
  selectedLabel.value = label;
  const r = await api.sampleEntities(label, 10);
  entities.value = r.entities || [];
}

/* ============ helpers ============ */
/**
 * 状态字符串 → el-tag 的 type 颜色。
 * 抽到函数里（不直接写在模板）保持模板干净。
 */
function statusType(s) {
  return ({ ready: 'success', building: 'warning', draft: 'info', deleted: 'danger' })[s] || 'info';
}

/** 跳回首页 */
function goHome() { router.push('/'); }
</script>

<style scoped>
/* scoped = 样式只作用于本组件 */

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

/* 顶部条 */
.topic-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 4px;
}
.topic-title { margin: 0; font-size: 18px; color: #2a4365; }
.spacer { flex: 1; }             /* 撑开空间，把"刷新"推到右侧 */
.topic-desc { margin: 4px 0 16px 0; color: #777; font-size: 13px; }

.topic-tabs {
  background: #fff;
  border-radius: 8px;
  padding: 12px 16px 20px;
}

.tab-bar { margin-bottom: 10px; }
.hint { margin: 8px 0 0 0; color: #888; font-size: 12px; }
.track-row { margin-bottom: 12px; }

/* 聊天区域 */
.chat-wrap {
  display: flex;
  flex-direction: column;
  height: calc(100vh - 280px);   /* 视口高度减掉头部 + tabs + 描述 */
  min-height: 400px;
}
.chat-msgs {
  flex: 1;
  overflow-y: auto;            /* 内容多时滚动 */
  background: #f7f8fa;
  border-radius: 8px;
  padding: 12px;
  margin-bottom: 12px;
}
.chat-msg { margin-bottom: 10px; display: flex; }
.chat-msg.fromUser { justify-content: flex-end; }  /* 用户消息靠右 */
.chat-msg.fromAi { justify-content: flex-start; }  /* AI 消息靠左 */
.chat-bubble {
  max-width: 70%;
  padding: 10px 14px;
  border-radius: 12px;
  font-size: 14px;
  line-height: 1.55;
  white-space: pre-wrap;        /* 保留换行 */
  word-break: break-word;       /* 超长单词换行 */
}
.fromUser .chat-bubble { background: #2a4365; color: #fff; }       /* 蓝底白字 */
.fromAi .chat-bubble { background: #fff; border: 1px solid #e6e8eb; color: #222; }  /* 白底灰边 */
.chat-input { display: flex; flex-direction: column; gap: 8px; }
.chat-actions { display: flex; gap: 8px; align-items: center; justify-content: flex-end; }
</style>
