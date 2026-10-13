<!--
  ============================================================================
  SessionHistoryView.vue —— 历史会话列表页（V4 新增）
  ============================================================================
  路由：/sessions
  业务：
    首页"会话"统计点击进入本页。列出所有历史会话（AI 问答记录），
    包含所属主题、子主题、最后对话时间、创建时间。支持：
    - 点击"打开"→ 进入问答页查看该会话详情
    - 删除单条会话
    - 按主题筛选 + 搜索
  数据来源：
    - GET /api/conversations          会话列表
    - DELETE /api/conversations/{id}  删除会话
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

    <!-- 会话列表 -->
    <div v-else class="sh-list">
      <div v-for="s in pagedSessions" :key="s.id" class="sh-row">
        <div class="sh-info">
          <div class="sh-title" :title="s.title">{{ s.title || '（未命名会话）' }}</div>
          <div class="sh-meta">
            <span class="sh-topic" v-if="s.topicTitle">{{ s.topicTitle }}</span>
            <span class="sh-sub" v-if="s.subTopicName">{{ s.subTopicName }}</span>
            <span class="sh-time">创建：{{ fmtTime(s.createdAt) }}</span>
            <span class="sh-time" v-if="s.updatedAt">最后对话：{{ fmtTime(s.updatedAt) }}</span>
            <span class="sh-msg" v-if="s.messageCount != null">{{ s.messageCount }} 条消息</span>
          </div>
        </div>
        <div class="sh-act">
          <el-button size="small" type="primary" link @click="openSession(s)">打开</el-button>
          <el-button size="small" type="danger" link @click="deleteSession(s)">删除</el-button>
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
import { ref, computed, onMounted } from 'vue';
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
 * 计算属性：筛选 + 分页
 * ============================================================ */
// 按主题和搜索词过滤后的会话列表
const filteredSessions = computed(() => {
  let list = sessions.value;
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
 * 交互动作
 * ============================================================ */
// 返回首页
function goBack() { router.push('/'); }

// 打开会话 → 跳到问答页（带会话 id，问答页自动加载该会话历史）
function openSession(s) {
  if (!s || !s.id) return;
  // 新页签打开问答页，带 conversationId 参数
  const u = new URL(window.location.origin + window.location.pathname);
  u.hash = '#/query?conversationId=' + encodeURIComponent(s.id);
  if (s.topicId) u.hash += '&topicId=' + encodeURIComponent(s.topicId);
  window.open(u.toString(), '_blank');
}

// 删除会话（confirm 确认后调 DELETE 接口）
async function deleteSession(s) {
  if (!s || !s.id) return;
  if (!confirm('确认删除会话「' + (s.title || '未命名') + '」？\n（删除后不可恢复）')) return;
  try {
    await fetch('/api/conversations/' + encodeURIComponent(s.id), { method: 'DELETE' });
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

/* ============================================================
 * 生命周期：进入页面自动加载
 * ============================================================ */
onMounted(() => { loadSessions(); });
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
.sh-row {
  display: flex; align-items: center; gap: 12px;
  background: rgba(255,255,255,.88); border: 1px solid #c5d4e8;
  border-radius: 12px; padding: 12px 16px;
  transition: box-shadow .15s, border-color .15s;
}
.sh-row:hover { box-shadow: 0 6px 16px rgba(31,45,61,.10); border-color: #93b4e8; }
.sh-info { flex: 1; min-width: 0; }
.sh-title { font-size: 15px; font-weight: 700; color: #0f1a2a; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.sh-meta { display: flex; gap: 12px; margin-top: 4px; font-size: 12px; color: #64748b; flex-wrap: wrap; }
.sh-topic { color: #1f6feb; font-weight: 600; }
.sh-sub { color: #7e22ce; font-weight: 600; }
.sh-time { color: #94a3b8; }
.sh-msg { color: #475569; font-weight: 600; }
.sh-act { display: flex; gap: 6px; flex-shrink: 0; }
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
