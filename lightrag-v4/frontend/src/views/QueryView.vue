<!--
  ============================================================================
  src/views/QueryView.vue —— V4 流式聊天页
  ============================================================================
  V3 完整版是 2480 行的 ChatView（含 history/conversation/references bubble/citation）。
  V4 简化：直接调 /api/chat/stream，左右分栏（左侧历史 + 当前会话）。
  真正复杂的历史管理后续可加；本版本重点是把 RAG 接通。
============================================================================
-->
<template>
  <div class="query-page" v-if="topic">
    <div class="bar">
      <el-button size="small" @click="goHome">‹ 首页</el-button>
      <h2 class="title">💬 聊天 — {{ topic.title }}</h2>
      <div class="spacer" />
      <el-radio-group v-model="mode" size="small">
        <el-radio-button label="rag">RAG</el-radio-button>
        <el-radio-button label="llm">纯 LLM</el-radio-button>
      </el-radio-group>
    </div>

    <div class="chat-wrap">
      <div ref="chatBox" class="chat-msgs">
        <div v-for="(m, i) in messages" :key="i" class="msg"
             :class="{ fromUser: m.role === 'user', fromAi: m.role === 'ai' }">
          <div class="bubble">{{ m.text || '...' }}</div>
        </div>
      </div>
      <div class="input-row">
        <el-input
          v-model="query"
          type="textarea"
          :rows="2"
          placeholder="Ctrl+Enter 发送"
          @keydown.ctrl.enter="send" />
        <el-button type="primary" :loading="sending" @click="send">发送</el-button>
      </div>
    </div>
  </div>
  <div v-else class="loading">加载中...</div>
</template>

<script setup>
import { ref, onMounted, nextTick } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { getTopic } from '../composables/useTopics.js';
import { streamRag } from '../api/chat.js';

const route = useRoute();
const router = useRouter();
const topic = ref(null);
const query = ref('');
const mode = ref('rag');
const messages = ref([]);
const sending = ref(false);
const chatBox = ref(null);

// 从 query string 拿 topicId（如果直接 /query?topicId=xxx 进入）
onMounted(async () => {
  const id = route.query.topicId || route.params.topicId;
  if (id) {
    const r = await getTopic(id);
    topic.value = r.topic || r;
  }
});

async function send() {
  if (!query.value.trim() || !topic.value) return;
  const text = query.value.trim();
  messages.value.push({ role: 'user', text });
  query.value = '';
  sending.value = true;
  const ai = { role: 'ai', text: '' };
  messages.value.push(ai);
  try {
    let acc = '';
    await streamRag(topic.value.id, text, { mode: mode.value }, (delta, full) => {
      acc = full;
      ai.text = full;
    });
    if (!acc) ai.text = '[空响应]';
  } catch (e) {
    ai.text = '[ERROR] ' + e.message;
  } finally {
    sending.value = false;
    await nextTick();
    chatBox.value?.scrollTo({ top: 99999, behavior: 'smooth' });
  }
}

function goHome() { router.push('/'); }
</script>

<style scoped>
.query-page { height: 100%; display: flex; flex-direction: column; background: #f7f8fa; }
.loading { padding: 80px 20px; text-align: center; color: #888; }
.bar { display: flex; align-items: center; gap: 12px; padding: 12px 20px; background: #fff; border-bottom: 1px solid #e6e8eb; }
.title { margin: 0; font-size: 16px; color: #2a4365; }
.spacer { flex: 1; }
.chat-wrap { flex: 1; display: flex; flex-direction: column; padding: 16px 22px; gap: 12px; overflow: hidden; }
.chat-msgs { flex: 1; overflow-y: auto; background: #fff; border-radius: 8px; padding: 16px; }
.msg { margin-bottom: 12px; display: flex; }
.msg.fromUser { justify-content: flex-end; }
.msg.fromAi { justify-content: flex-start; }
.bubble { max-width: 70%; padding: 10px 14px; border-radius: 12px; font-size: 14px; line-height: 1.55; white-space: pre-wrap; word-break: break-word; }
.fromUser .bubble { background: #2a4365; color: #fff; }
.fromAi .bubble { background: #f1f3f7; color: #222; }
.input-row { display: flex; gap: 8px; align-items: flex-start; }
.input-row .el-textarea { flex: 1; }
</style>
