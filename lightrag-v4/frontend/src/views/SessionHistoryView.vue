<!--
  ============================================================================
  SessionHistoryView.vue —— 历史会话列表页（V4 新增）
  ============================================================================
  路由：/sessions
  业务：
    首页"会话"统计点击进入本页。列出所有历史会话（AI 问答记录），
    包含所属主题、子主题、最后对话时间、创建时间。支持：
    - 点击"打开"→ 进入问答页查看该会话详情
    - 每条记录可展开 / 折叠，看到该会话的对话内容（用户最新要求）
    - 删除单条会话
    - 按主题筛选 + 搜索
    - 0 条消息的会话不在此显示（用户最新要求："0消息不应该存在，没消息就是没有会话"）
  数据来源：
    - GET /api/conversations                  会话列表
    - GET /api/conversations/{id}/messages    单条会话的消息
    - DELETE /api/conversations/{id}          删除会话
  ============================================================================
-->
<template>
  <div class="sh-page">
    <!-- 顶部工具栏 -->
    <div class="sh-bar">
      <el-button size="small" @click="goBack">‹ 返回首页</el-button>
      <span class="title">💬 历史会话</span>
      <el-select v-model="filterTopic" placeholder="全部主题" clearable size="small" style="width:180px">
        <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title" />
      </el-select>
      <el-input v-model="searchQ" placeholder="搜索会话标题…" clearable size="small" style="width:220px" />
      <span class="spacer"></span>
      <el-button size="small" type="primary" @click="loadSessions">🔄 刷新</el-button>
    </div>

    <!-- 加载 / 空态 -->
    <div v-if="loading" class="empty">加载中…</div>
    <div v-else-if="!pagedSessions.length" class="empty">
      <div class="empty-icon">💬</div>
      <div class="empty-text">{{ filterTopic || searchQ ? '没有匹配的会话' : '还没有历史会话' }}</div>
    </div>

    <!--
      会话列表：每行 = 1 条会话（可展开看对话内容）
      用户最新要求"历史会话页的记录，可以展开和折叠，看到对话内容"
      数据展开 → 调 /api/conversations/{id}/messages，渲染到 .sh-msgs
    -->
    <div v-else class="sh-list">
      <div v-for="s in pagedSessions" :key="s.id" class="sh-row"
           :class="{ open: expanded[s.id] }">
        <!--
          行首的"展开 / 折叠"按钮（点击展开看对话内容）
          用户要求：可以展开折叠，看到对话内容
        -->
        <div class="sh-toggle" @click="toggleExpand(s)" :title="expanded[s.id] ? '收起对话内容' : '展开对话内容'">
          <span class="caret">{{ expanded[s.id] ? '▾' : '▸' }}</span>
        </div>

        <div class="sh-info" @click="toggleExpand(s)">
          <div class="sh-title" :title="s.title">{{ s.title || '（未命名会话）' }}</div>
          <div class="sh-meta">
            <span class="sh-topic" v-if="s.topicTitle">{{ s.topicTitle }}</span>
            <span class="sh-sub" v-if="s.subTopicName">{{ s.subTopicName }}</span>
            <span class="sh-time">创建：{{ fmtTime(s.createdAt) }}</span>
            <span class="sh-time" v-if="s.updatedAt">最后对话：{{ fmtTime(s.updatedAt) }}</span>
            <!-- 用户最新要求："统计多少轮问答，就是多少条消息" -->
            <span class="sh-msg" v-if="s.messageCount != null">{{ s.messageCount }} 条消息</span>
          </div>
        </div>

        <div class="sh-act" @click.stop>
          <!--
            打开按钮：跳 AI 问答页（新页签）
            用户最新要求"记录除了可以打开 AI 对话窗口" —— 默认行为
          -->
          <el-button size="small" type="primary" link @click="openSession(s)">打开</el-button>
          <!--
            展开 / 折叠按钮：与行首 ▸/▾ 同步
            用户最新要求"记录可以展开和折叠"
          -->
          <el-button size="small" link @click="toggleExpand(s)">
            {{ expanded[s.id] ? '收起' : '展开' }}
          </el-button>
          <el-button size="small" type="danger" link @click="deleteSession(s)">删除</el-button>
        </div>

        <!--
          展开区：显示该会话的所有消息
          仅在 expanded[s.id]=true 时挂载 + 拉取（按需加载，避免列表页一次性拉一堆）
        -->
        <div v-if="expanded[s.id]" class="sh-msgs" @click.stop>
          <div v-if="loadingMsgs[s.id]" class="sh-msgs-loading">加载对话中…</div>
          <div v-else-if="!msgsById[s.id] || !msgsById[s.id].length" class="sh-msgs-empty">该会话没有对话内容</div>
          <div v-else class="sh-msgs-list">
            <div v-for="(m, i) in msgsById[s.id]" :key="i" class="sh-msg-item" :class="m.role">
              <!-- 头像 -->
              <span class="sh-msg-avatar">{{ m.role === 'user' ? '你' : 'AI' }}</span>
              <!-- 内容：用户消息显示原文，AI 消息如果有 content 数组就拼一下 -->
              <div class="sh-msg-body">
                <div class="sh-msg-text">{{ msgText(m) }}</div>
                <div class="sh-msg-time">{{ fmtTime(m.ts || m.createdAt || m.position) }}</div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 分页 -->
    <div v-if="filteredSessions.length > 0" class="sh-pagination">
      <span class="pg-info">共 <b>{{ filteredSessions.length }}</b> 条</span>
      <el-button size="small" :disabled="page <= 1" @click="page = 1">« 首页</el-button>
      <el-button size="small" :disabled="page <= 1" @click="page--">‹ 上一页</el-button>
      <span class="pg-cur">{{ page }} / {{ totalPages }}</span>
      <el-button size="small" :disabled="page >= totalPages" @click="page++">下一页 ›</el-button>
      <el-button size="small" :disabled="page >= totalPages" @click="page = totalPages">末页 »</el-button>
      <span class="pg-jump">每页</span>
      <el-select v-model="pageSize" size="small" style="width:90px" @change="page = 1">
        <el-option v-for="n in [10,20,30,50]" :key="n" :value="n" :label="n + ' 条'" />
      </el-select>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * 导入区
 * ============================================================ */
// Vue 组合式 API：响应式数据 + 计算属性 + 生命周期
import { ref, computed, onMounted, watch } from 'vue';
// vue-router：编程式导航
import { useRouter } from 'vue-router';

const router = useRouter();

/* ============================================================
 * 响应式状态
 * ============================================================ */
const loading = ref(true);           // 加载中
const sessions = ref([]);            // 全部会话列表
const topics = ref([]);              // 主题列表（筛选下拉用）
const filterTopic = ref('');         // 按主题筛选
const searchQ = ref('');             // 搜索关键词
const page = ref(1);                 // 当前页码
const pageSize = ref(10);            // 每页条数

/* ============================================================
 * 展开 / 折叠 + 消息缓存（用户最新要求"可展开折叠看对话内容"）
 * ------------------------------------------------------------
 *   expanded       —— id → bool，是否展开
 *   msgsById       —— id → messages[]，已加载的对话缓存
 *   loadingMsgs    —— id → bool，是否正在加载
 * 性能考量：消息按需加载（首次展开时 fetch 一次，缓存到 msgsById）
 * ============================================================ */
const expanded = ref({});            // 会话 id → 是否展开
const msgsById = ref({});            // 会话 id → 消息数组
const loadingMsgs = ref({});        // 会话 id → 是否加载中

/* ============================================================
 * 计算属性：筛选 + 分页
 * ============================================================ */
// 按主题和搜索词过滤后的会话列表
//   用户最新要求"0 消息不应该存在" → 过滤掉 messageCount=0 的会话
const filteredSessions = computed(() => {
  let list = sessions.value;
  // 用户最新要求"0 消息的会话不显示"
  list = list.filter(s => (s.messageCount || 0) > 0);
  // 按主题筛选
  if (filterTopic.value) {
    list = list.filter(s => s.topicId === filterTopic.value);
  }
  // 按标题搜索（不区分大小写）
  if (searchQ.value.trim()) {
    const q = searchQ.value.trim().toLowerCase();
    list = list.filter(s => (s.title || '').toLowerCase().includes(q));
  }
  return list;
});
// 总页数
const totalPages = computed(() => Math.max(1, Math.ceil(filteredSessions.value.length / pageSize.value)));
// 当前页的会话（切片）
const pagedSessions = computed(() => {
  const start = (page.value - 1) * pageSize.value;
  return filteredSessions.value.slice(start, start + pageSize.value);
});

/* ============================================================
 * 数据加载
 * ============================================================ */
// 拉会话列表 + 主题列表
async function loadSessions() {
  loading.value = true;
  try {
    // 并发拉两个接口
    const [convRes, topicRes] = await Promise.all([
      fetch('/api/conversations').then(r => r.json()),
      fetch('/api/topics').then(r => r.json())
    ]);
    // 会话列表：后端返回 {ok, conversations:[...]}
    sessions.value = (convRes && convRes.conversations) || [];
    // 主题列表：用于筛选下拉
    topics.value = (topicRes && topicRes.topics) || [];
  } catch (e) {
    console.error('[SessionHistory] 加载失败:', e);
    sessions.value = [];
  } finally {
    loading.value = false;
  }
}

/* ============================================================
 * 展开 / 折叠 行为
 * ============================================================ */
// toggleExpand(s) —— 用户点行首 ▸/▾ 或"展开/收起"按钮
//   首次展开 → 拉一次消息（按需加载），后续直接切状态
async function toggleExpand(s) {
  if (!s || !s.id) return;
  const id = s.id;
  const wasOpen = !!expanded.value[id];
  expanded.value[id] = !wasOpen;
  // 首次展开（wasOpen=false）且还没缓存 → 拉消息
  if (!wasOpen && !msgsById.value[id]) {
    loadingMsgs.value[id] = true;
    try {
      const r = await fetch('/api/conversations/' + encodeURIComponent(id) + '/messages');
      const j = await r.json();
      msgsById.value[id] = (j && j.messages) || [];
    } catch (e) {
      msgsById.value[id] = [];
      console.error('[SessionHistory] load messages failed:', e);
    } finally {
      loadingMsgs.value[id] = false;
    }
  }
}

/* ============================================================
 * 交互动作
 * ============================================================ */
// 返回首页
function goBack() { router.push('/'); }

// 打开会话 → 跳到问答页（带会话 id，问答页自动加载该会话历史）
//   用户最新要求"打开后，进入 AI 问答页，左侧窗口显示历史会话列表"：
//   跳过去时带 expandHistory=1 → QueryView 进入页面会自动展开左侧抽屉
//   同时带 conversationId，问答页直接加载该会话上下文
function openSession(s) {
  if (!s || !s.id) return;
  // 新页签打开问答页
  const u = new URL(window.location.origin + window.location.pathname);
  u.hash = '#/query?conversationId=' + encodeURIComponent(s.id)
         + '&expandHistory=1';
  if (s.topicId) u.hash += '&topicId=' + encodeURIComponent(s.topicId);
  window.open(u.toString(), '_blank');
}

// 删除会话（confirm 确认后调 DELETE 接口）
async function deleteSession(s) {
  if (!s || !s.id) return;
  if (!confirm('确认删除会话「' + (s.title || '未命名') + '」？\n（删除后不可恢复）')) return;
  try {
    await fetch('/api/conversations/' + encodeURIComponent(s.id), { method: 'DELETE' });
    // 删除时清掉缓存，避免下次再点该 id 时弹老消息
    delete msgsById.value[s.id];
    delete loadingMsgs.value[s.id];
    delete expanded.value[s.id];
    await loadSessions();
  } catch (e) {
    alert('删除失败：' + (e.message || e));
  }
}

/* ============================================================
 * 工具函数
 * ============================================================ */
// 格式化时间（ISO 字符串 → "2026-10-12 18:50"）
function fmtTime(ts) {
  if (!ts) return '';
  const d = new Date(ts);
  if (isNaN(d.getTime())) return String(ts);
  const pad = n => String(n).padStart(2, '0');
  return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) +
         ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
}
// 消息文本显示：user 直接显示文本；ai 若 content 是数组（流式分段）则拼接
function msgText(m) {
  if (!m) return '';
  if (m.role === 'user') return m.text || m.content || '';
  // AI 消息：text 优先（QueryView 本地存储格式）；content 是数组时拼起来
  if (m.text) return m.text;
  if (Array.isArray(m.content)) return m.content.join('\n');
  if (typeof m.content === 'string') return m.content;
  return '';
}

/* ============================================================
 * 生命周期：进入页面自动加载
 * ============================================================ */
onMounted(() => { loadSessions(); });

/* 监听筛选变化 → 重置到第一页 */
watch(filterTopic, () => { page.value = 1; });
watch(searchQ, () => { page.value = 1; });
</script>

<style scoped>
/* ===== 页面容器 ===== */
.sh-page {
  padding: 14px 20px 22px;
  height: 100%; overflow: auto; box-sizing: border-box;
  background:
    radial-gradient(1200px 600px at 50% -6%, #c9dcf2 0%, rgba(201,220,242,0) 68%),
    radial-gradient(900px 680px at 100% 104%, #c9e2d3 0%, rgba(201,226,211,0) 62%),
    linear-gradient(135deg, #e6edf7 0%, #e4e2f3 48%, #ece5f0 100%);
}
/* ===== 工具栏 ===== */
.sh-bar {
  display: flex; align-items: center; gap: 10px;
  margin-bottom: 14px; padding: 10px 16px;
  background: linear-gradient(95deg, #1c2742 0%, #2c3e6b 60%, #354a7d 100%);
  border-radius: 14px; color: #f4f7fc;
}
.sh-bar .title { font-size: 16px; font-weight: 800; letter-spacing: .5px; }
.sh-bar .spacer { flex: 1; }
/* ===== 空态 ===== */
.empty { text-align: center; padding: 60px 0; color: #64748b; }
.empty-icon { font-size: 42px; margin-bottom: 8px; }
.empty-text { font-size: 15px; }
/* ===== 会话列表 ===== */
.sh-list { display: flex; flex-direction: column; gap: 8px; }
/*
 * 会话行：flex-wrap 让展开区可换行到第二行
 * 用户最新要求"可展开折叠看对话内容"：
 *   - 默认 display: flex, align-items: center
 *   - 展开时 wrap，第一行 = 主信息，第二行 = 对话内容
 */
.sh-row {
  display: flex; flex-wrap: wrap; align-items: center; gap: 12px;
  background: rgba(255,255,255,.88); border: 1px solid #c5d4e8;
  border-radius: 12px; padding: 12px 16px;
  transition: box-shadow .15s, border-color .15s;
}
.sh-row:hover { box-shadow: 0 6px 16px rgba(31,45,61,.10); border-color: #93b4e8; }
/* 展开态：边框加深 + 阴影更明显，让用户清楚看到这一行展开了 */
.sh-row.open { border-color: #6366f1; box-shadow: 0 8px 22px rgba(99,102,241,.18); }

/* 行首 ▸/▾ 切换按钮 */
.sh-toggle {
  flex: 0 0 auto;
  display: flex; align-items: center; justify-content: center;
  width: 24px; height: 24px;
  border-radius: 6px;
  cursor: pointer;
  background: #eef2ff;
  color: #4338ca;
  font-size: 12px;
  font-weight: 700;
  user-select: none;
  transition: background .15s;
}
.sh-toggle:hover { background: #c7d2fe; }
.sh-info { flex: 1 1 auto; min-width: 0; cursor: pointer; }
.sh-title {
  /* 用户要求"字体调大"：15 → 16 */
  font-size: 16px; font-weight: 700; color: #0f1a2a;
  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
}
.sh-meta { display: flex; gap: 12px; margin-top: 4px; font-size: 13px; color: #64748b; flex-wrap: wrap; }
.sh-topic { color: #1f6feb; font-weight: 600; }
.sh-sub { color: #7e22ce; font-weight: 600; }
.sh-time { color: #94a3b8; }
.sh-msg { color: #475569; font-weight: 600; }
.sh-act { display: flex; gap: 6px; flex-shrink: 0; }

/* ===== 展开区 ===== */
.sh-msgs {
  flex: 1 0 100%;             /* 占满一整行（第二行） */
  margin-top: 8px;
  padding: 12px 14px;
  background: #f8fafc;
  border: 1px dashed #cbd5e1;
  border-radius: 8px;
  min-height: 60px;
}
.sh-msgs-loading, .sh-msgs-empty {
  text-align: center; color: #94a3b8;
  font-size: 13px; padding: 18px 0;
}
.sh-msgs-list { display: flex; flex-direction: column; gap: 10px; }
/*
 * 单条消息：头像 + 文本气泡
 * - user：右对齐 + 蓝色气泡
 * - ai：左对齐 + 灰色气泡
 */
.sh-msg-item {
  display: flex; gap: 8px; align-items: flex-start;
  font-size: 14px;
}
.sh-msg-item.user { flex-direction: row-reverse; }
.sh-msg-avatar {
  flex: 0 0 26px; width: 26px; height: 26px;
  border-radius: 50%;
  display: flex; align-items: center; justify-content: center;
  font-size: 11px; font-weight: 800; color: #fff;
}
.sh-msg-item.user .sh-msg-avatar { background: linear-gradient(135deg, #b45309, #ff9f43); }
.sh-msg-item.ai .sh-msg-avatar { background: linear-gradient(135deg, #1f6feb, #4a3873); }
.sh-msg-body {
  max-width: 80%;
  padding: 8px 12px; border-radius: 10px;
  background: #fff;
  border: 1px solid #e2e8f0;
}
.sh-msg-item.user .sh-msg-body {
  background: #e0e7ff; border-color: #c7d2fe;
  text-align: left;
}
.sh-msg-text {
  white-space: pre-wrap; word-break: break-word;
  color: #1f2937; line-height: 1.7;
}
.sh-msg-time {
  margin-top: 4px;
  font-size: 11px; color: #94a3b8;
}
/* ===== 分页 ===== */
.sh-pagination {
  display: flex; align-items: center; gap: 8px;
  padding: 10px 16px; margin-top: 10px;
  font-size: 13px; color: #475569;
  background: rgba(255,255,255,.82); border: 1px solid #c5d4e8; border-radius: 12px;
}
.sh-pagination .pg-info b { color: #1f6feb; font-size: 14px; }
.sh-pagination .pg-cur { font-weight: 700; color: #0f1a2a; min-width: 40px; text-align: center; }
.sh-pagination .pg-jump { color: #64748b; font-size: 12px; }
</style>
