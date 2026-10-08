/**
 * useConversations —— 单 workspace 下的"对话历史"状态机（v3 重构）
 * --------------------------------------------------------------
 * 职责：把"历史对话"相关的状态、持久化、CRUD 操作集中此处。
 *   - 会话列表 / 当前会话 id / 抽屉展开 / 搜索关键词 / 重命名
 *   - 按 workspace 隔离的 localStorage key 命名（避免多 workspace 互串）
 *   - 持久化：localStorage 索引 + 每会话内容；可扩展接 ChatRecord 后端
 *
 * 历史背景：
 *   这套状态原本写在 QueryView.vue 里，约 400 行。这次拆出来
 *   让 HistoryDrawer.vue + QueryView.vue 各自只关心"展示"和"问答"。
 *
 * 设计要点：
 *   - 通过 wsKey（workspace 名）作为依赖；当 workspace 切换时
 *     自动 reload 列表与当前会话。
 *   - 所有操作都是同步的（localStorage 即时写）。
 *   - 增 / 删 / 改名 / 加载 都是纯函数式（不引入网络请求），
 *     未来要同步到 Neo4j ChatRecord 时在 saveConv() 加 remote patch。
 */
import { computed, ref, watch } from 'vue';


/* ============================================================
 * Key 命名约定（保持向后兼容 — 旧版 QueryView.vue 已经用同一规则）
 *   qchat_idx_<ws>          索引（会话 id 列表 + 摘要）
 *   qchat_cur_<ws>         当前会话 id
 *   qchat_<ws>_<convId>    单条对话的完整消息体
 * ============================================================ */
function listKey(ws)    { return 'qchat_idx_' + (ws || 'g00_master_all'); }
function curKey(ws)     { return 'qchat_cur_' + (ws || 'g00_master_all'); }
function convKey(ws, id){ return 'qchat_' + (ws || 'g00_master_all') + '_' + id; }


/* ============================================================
 * 工具
 * ============================================================ */
function genConvId() {
  return 'c_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 6);
}

function autoTitle(msgs) {
  const um = (msgs || []).find(m => m.role === 'user' && m.text);
  if (!um) return '新对话';
  return String(um.text).trim().split('\n')[0].slice(0, 24) || '新对话';
}

function fmtTime(ts) {
  const now = Date.now();
  const diff = now - ts;
  const d = new Date(ts);
  const today = new Date();
  const sameDay = d.toDateString() === today.toDateString();
  if (sameDay) {
    return d.getHours().toString().padStart(2, '0') + ':' + d.getMinutes().toString().padStart(2, '0');
  }
  const yest = new Date(today.getTime() - 86400000);
  if (d.toDateString() === yest.toDateString()) return '昨天';
  const yy = d.getFullYear() === today.getFullYear() ? '' : String(d.getFullYear()) + '/';
  return yy + (d.getMonth() + 1) + '/' + d.getDate();
}


/* ============================================================
 * 工厂：useConversations(wsRef)
 *   入参：响应式 workspace 名（ref<string> 或 computed）
 *   返回：状态 + 操作方法（详见下面注释）
 * ============================================================ */
export function useConversations(wsRef) {
  const conversations = ref([]);     // 左侧列表
  const currentConvId = ref(null);
  const showHistory    = ref(false);
  const historyFilter  = ref('');
  const renamingId     = ref(null);
  const renamingTitle  = ref('');

  /* 计算属性：按搜索词过滤后的会话（同时匹配 title 与 lastUserText） */
  const filteredConvs = computed(() => {
    const arr = conversations.value || [];
    const kw = (historyFilter.value || '').trim().toLowerCase();
    if (!kw) return arr;
    return arr.filter(c =>
      (c.title && String(c.title).toLowerCase().includes(kw)) ||
      (c.lastUserText && String(c.lastUserText).toLowerCase().includes(kw))
      || (c.title || '').toLowerCase().includes(kw)
    );
  });


  /* ---------- 持久化读取 / 写入 ---------- */
  function loadConvList() {
    try {
      const raw = localStorage.getItem(listKey(wsRef.value));
      return raw ? JSON.parse(raw) : [];
    } catch (e) { return []; }
  }
  function saveConvList() {
    try {
      localStorage.setItem(listKey(wsRef.value), JSON.stringify(conversations.value || []));
    } catch (e) {}
  }


  /* ---------- 核心 CRUD ---------- */
  function loadConv(id) {
    let d_raw = null;
    try { d_raw = localStorage.getItem(convKey(wsRef.value, id)); } catch (e) {}
    if (!d_raw) return null;
    let d = null;
    try { d = JSON.parse(d_raw); } catch (e) { return null; }
    currentConvId.value = id;
    try { localStorage.setItem(curKey(wsRef.value), id); } catch (e) {}
    return d;
  }

  /**
   * 把当前 messages 持久化到当前会话（不存在则新建）。
   * 返回写入后的会话 meta { id, title, ... }
   */
  function saveConv(messages) {
    const msgs = (messages || []).filter(m => m.role === 'user' || (m.role === 'ai' && m.html));
    const isNew = !currentConvId.value;
    if (isNew) currentConvId.value = genConvId();
    const now = Date.now();
    const payload = {
      id: currentConvId.value,
      title: autoTitle(msgs),
      messages: msgs,
      updatedAt: now,
      msgCount: msgs.length
    };
    try { localStorage.setItem(convKey(wsRef.value, currentConvId.value), JSON.stringify(payload)); } catch (e) {}

    // 维护 conversations 索引（同 id 替换，否则 unshift 到顶）
    const ix = (conversations.value || []).findIndex(c => c.id === currentConvId.value);
    const meta = {
      id: currentConvId.value,
      title: payload.title,
      updatedAt: now,
      msgCount: payload.msgCount
    };
    if (ix >= 0) {
      meta.createdAt = conversations.value[ix].createdAt || now;
      conversations.value.splice(ix, 1);
    } else {
      meta.createdAt = now;
    }
    conversations.value.unshift(meta);
    saveConvList();
    try { localStorage.setItem(curKey(wsRef.value), currentConvId.value); } catch (e) {}
    return meta;
  }

  function deleteConv(id) {
    try { localStorage.removeItem(convKey(wsRef.value, id)); } catch (e) {}
    const ix = conversations.value.findIndex(c => c.id === id);
    if (ix >= 0) conversations.value.splice(ix, 1);
    if (currentConvId.value === id) currentConvId.value = null;
    saveConvList();
  }

  function startRename(id) {
    const c = conversations.value.find(x => x.id === id);
    if (!c) return;
    renamingId.value = id;
    renamingTitle.value = c.title || '';
  }
  function commitRename() {
    const id = renamingId.value;
    if (!id) return;
    const t = (renamingTitle.value || '').trim();
    const ix = conversations.value.findIndex(c => c.id === id);
    if (ix >= 0) {
      conversations.value[ix].title = t || conversations.value[ix].title;
      conversations.value[ix].updatedAt = Date.now();
      saveConvList();
      // 同步到该会话的 JSON
      try {
        const raw = localStorage.getItem(convKey(wsRef.value, id));
        if (raw) {
          const d = JSON.parse(raw);
          d.title = conversations.value[ix].title;
          d.updatedAt = conversations.value[ix].updatedAt;
          localStorage.setItem(convKey(wsRef.value, id), JSON.stringify(d));
        }
      } catch (e) {}
    }
    cancelRename();
  }
  function cancelRename() {
    renamingId.value = null;
    renamingTitle.value = '';
  }

  function newChat() {
    currentConvId.value = null;
    try { localStorage.removeItem(curKey(wsRef.value)); } catch (e) {}
    cancelRename();
  }

  function toggleHistory() { showHistory.value = !showHistory.value; }
  function closeHistory()   { showHistory.value = false; }


  /* ---------- workspace 切换：重新载入列表与当前会话 ---------- */
  function reloadAll() {
    conversations.value = loadConvList();
    let cur = null;
    try { cur = localStorage.getItem(curKey(wsRef.value)); } catch (e) {}
    if (!cur) { currentConvId.value = null; return; }
    const meta = (conversations.value || []).find(c => c.id === cur);
    if (!meta) { currentConvId.value = null; return; }
    currentConvId.value = cur;
  }

  // 初始化 + 监听 workspace 变化
  reloadAll();
  if (wsRef && typeof wsRef === 'object' && 'value' in wsRef) {
    watch(wsRef, () => reloadAll());
  }

  return {
    /* 状态 */
    conversations, currentConvId, showHistory, historyFilter,
    renamingId, renamingTitle, filteredConvs,
    /* 操作 */
    loadConv, saveConv, deleteConv,
    startRename, commitRename, cancelRename,
    newChat, toggleHistory, closeHistory,
    /* 工具：fmtTime 由 QueryView 自身提供更强版本（带"刚刚/N分钟前"），
       HistoryDrawer 通过 prop 接收，故 composable 不导出。 */
    autoTitle,
  };
}
