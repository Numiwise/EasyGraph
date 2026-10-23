<!--
  ============================================================================
  SessionHistoryView.vue —— 历史会话列表页
  ============================================================================
  路由：/logs/sessions（日志中心子路由，侧边导航由 LogsLayout 提供）
  业务：
    首页"会话"统计点击进入本页。列出所有历史会话（AI 问答记录），
    包含所属主题、子主题、最后对话时间、创建时间。支持：
    - 点击"打开"→ 进入问答页查看该会话详情
    - 每行可展开 / 折叠，看到该会话的对话内容（气泡形式，见 SessionMsgList）
    - 删除单条会话
    - 按主题筛选 + 搜索
    - 0 条消息的会话不在此显示（没消息就是没有会话）
  数据来源：
    - GET /api/conversations                  会话列表
    - GET /api/conversations/{id}/messages    单条会话的消息
    - DELETE /api/conversations/{id}          删除会话
  ============================================================================
-->
<template>
  <div class="sh-page">
    <!-- 筛选工具栏 -->
    <div class="sh-bar">
      <span class="title">💬 历史会话</span>
      <el-select v-model="filterTopic" placeholder="全部主题" clearable size="small" style="width:180px">
        <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title" />
      </el-select>
      <el-input v-model="searchQ" placeholder="搜索会话标题…" clearable size="small" style="width:220px" />
      <span class="spacer"></span>
      <el-button size="small" type="primary" @click="loadSessions">刷新</el-button>
    </div>

    <!-- 加载 / 空态 -->
    <div v-if="loading" class="empty">
      <div class="empty-icon">⏳</div>
      <div class="empty-text">加载中…</div>
    </div>
    <div v-else-if="!filteredSessions.length" class="empty">
      <div class="empty-icon">💬</div>
      <div class="empty-text">{{ filterTopic || searchQ ? '没有匹配的会话' : '还没有历史会话' }}</div>
    </div>

    <!--
      会话列表：el-table + 展开行
      用户要求"历史会话页的记录，可以展开和折叠，看到对话内容"
      → type="expand" 展开列 + SessionMsgList 组件承载对话气泡
    -->
    <el-table
      v-else
      class="sh-table"
      :data="pagedSessions"
      :expand-row-keys="expandedKeys"
      row-key="id"
      size="default"
      @row-click="onRowClick"
      @expand-change="onExpandChange"
    >
      <!-- 展开列：对话内容 -->
      <el-table-column type="expand">
        <template #default="{ row }">
          <SessionMsgList :messages="msgsById[row.id] || []" :loading="!!loadingMsgs[row.id]" />
        </template>
      </el-table-column>

      <el-table-column prop="title" label="会话标题" min-width="220" show-overflow-tooltip>
        <template #default="{ row }">
          <span class="cell-title">{{ row.title || '（未命名会话）' }}</span>
        </template>
      </el-table-column>

      <el-table-column label="所属主题" min-width="180">
        <template #default="{ row }">
          <el-tag v-if="row.topicTitle" size="small" type="primary" effect="light">{{ row.topicTitle }}</el-tag>
          <el-tag v-if="row.subTopicName" size="small" type="warning" effect="light" class="ml6">{{ row.subTopicName }}</el-tag>
          <span v-if="!row.topicTitle && !row.subTopicName" class="cell-muted">—</span>
        </template>
      </el-table-column>

      <el-table-column label="消息数" width="100" align="center">
        <template #default="{ row }">
          <span v-if="row.messageCount != null" class="cell-num">{{ row.messageCount }} 条</span>
          <span v-else class="cell-muted">—</span>
        </template>
      </el-table-column>

      <el-table-column label="创建时间" width="170">
        <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
      </el-table-column>

      <el-table-column label="最后对话" width="170">
        <template #default="{ row }">{{ row.updatedAt ? fmtTime(row.updatedAt) : '—' }}</template>
      </el-table-column>

      <el-table-column label="操作" width="150" align="right">
        <template #default="{ row }">
          <el-button size="small" type="primary" link @click.stop="openSession(row)">打开</el-button>
          <el-button size="small" link @click.stop="toggleExpand(row)">
            {{ expanded[row.id] ? '收起' : '展开' }}
          </el-button>
          <el-button size="small" type="danger" link @click.stop="deleteSession(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 分页：el-pagination 取代手写分页条 -->
    <el-pagination
      v-if="filteredSessions.length > 0"
      class="sh-pagination"
      v-model:current-page="page"
      v-model:page-size="pageSize"
      :total="filteredSessions.length"
      :page-sizes="[10, 20, 30, 50]"
      layout="total, sizes, prev, pager, next, jumper"
      background
    />
  </div>
</template>

<script setup>
/* ============================================================
 * 导入区
 * ============================================================ */
// Vue 组合式 API：响应式数据 + 计算属性 + 生命周期
import { ref, computed, onMounted, watch } from 'vue';
// Element Plus 消息组件（取代原生 confirm/alert）
import { ElMessage, ElMessageBox } from 'element-plus';
// 拆出去的对话气泡组件 + 公共格式化工具
// 单个会话的对话气泡列表，展开行里渲染它
import SessionMsgList from '../../components/chat/SessionMsgList.vue';
// fmtTime 格式化时间，openTab 负责新页签跳到问答页
import { fmtTime, openTab } from '../../utils/format.js';

/* ============================================================
 * 响应式状态
 * ============================================================ */
// 加载中
const loading = ref(true);
// 全部会话列表
const sessions = ref([]);
// 主题列表（筛选下拉用）
const topics = ref([]);
// 按主题筛选
const filterTopic = ref('');
// 搜索关键词
const searchQ = ref('');
// 当前页码
const page = ref(1);
// 每页条数
const pageSize = ref(10);

/* ============================================================
 * 展开 / 折叠 + 消息缓存（可展开折叠看对话内容）
 * ------------------------------------------------------------
 *   expanded       —— id → bool，是否展开
 *   msgsById       —— id → messages[]，已加载的对话缓存
 *   loadingMsgs    —— id → bool，是否正在加载
 * 性能考量：消息按需加载（首次展开时 fetch 一次，缓存到 msgsById）
 * ============================================================ */
// 会话 id → 是否展开
const expanded = ref({});
// 会话 id → 消息数组
const msgsById = ref({});
// 会话 id → 是否加载中
const loadingMsgs = ref({});

// el-table 的展开行受控 key 列表
// 从 expanded 里筛出值为 true 的 id，交给表格控制哪几行展开
const expandedKeys = computed(() =>
  // Object.keys 只会列出被赋值过的 id，再按布尔值过滤掉收起的行
  Object.keys(expanded.value).filter(k => expanded.value[k])
);

/* ============================================================
 * 计算属性：筛选 + 分页
 * ============================================================ */
// 按主题和搜索词过滤后的会话列表（0 消息的会话不显示）
// 先把三层筛选串成一条链，再交给 pagedSessions 切片
const filteredSessions = computed(() => {
  // 从全量列表起手，下面每层筛选都重新赋值给 list
  let list = sessions.value;
  // 空会话没有对话内容，列表里直接滤掉，避免点开是空白
  list = list.filter(s => (s.messageCount || 0) > 0);
  // 选了主题就只留该主题下的会话
  if (filterTopic.value) {
    // 按 topicId 精确匹配，主题筛选是互斥单选
    list = list.filter(s => s.topicId === filterTopic.value);
  }
  // 有关键字就按标题做不区分大小写的包含匹配
  if (searchQ.value.trim()) {
    // 统一转小写再 contains，中英文混排也能命中
    const q = searchQ.value.trim().toLowerCase();
    // 标题可能为空，用空串兜底避免 toLowerCase 报错
    list = list.filter(s => (s.title || '').toLowerCase().includes(q));
  }
  // 返回过滤后的完整结果，分页在这一层之上做
  return list;
});
// 当前页的会话（切片）
// offset-limit 思路：start = (页码-1)*每页条数，取 start 到 start+pageSize
const pagedSessions = computed(() => {
  // 算出当前页第一条在数组里的下标
  const start = (page.value - 1) * pageSize.value;
  // slice 越界只会返回空数组，不会抛错，所以页码偏大时表格只是空着
  return filteredSessions.value.slice(start, start + pageSize.value);
});

/* ============================================================
 * 数据加载
 * ============================================================ */
// 拉会话列表 + 主题列表
async function loadSessions() {
  // 先亮加载态，防止期间渲染旧数据造成错觉
  loading.value = true;
  // 两个请求一起发，任一失败整个 catch，页面走空态
  try {
    // Promise.all 并发两个请求：串行会白白多等一个 RTT；任一失败整体进 catch
    // 解构出会话与主题两个响应体，顺序与下面两个 fetch 一一对应
    const [convRes, topicRes] = await Promise.all([
      // 会话列表：表格主数据
      fetch('/api/conversations').then(r => r.json()),
      // 主题列表：筛选下拉的选项来源
      fetch('/api/topics').then(r => r.json())
    // Promise.all 收拢两个响应，按声明顺序解构
    ]);
    // 兜底 || []：后端字段缺失时给空数组，避免后续 filter/slice 对 undefined 报错
    // 会话数组写进 ref，表格与筛选 computed 一起重算
    sessions.value = (convRes && convRes.conversations) || [];
    // 主题数组写进 ref，下拉立即有选项
    topics.value = (topicRes && topicRes.topics) || [];
  // 网络或解析失败走这里
  } catch (e) {
    // 网络失败：清空列表走空态；loading 必须在 finally 复位否则永久"加载中"
    console.error('[SessionHistory] 加载失败:', e);
    // 清空避免旧列表被当成本次结果
    sessions.value = [];
  // 收尾分支，必定执行
  } finally {
    // 无论成败都撤掉加载态，否则表格一直转圈
    loading.value = false;
  }
}

/* ============================================================
 * 展开 / 折叠 行为
 * ============================================================ */
// toggleExpand(s) —— 用户点"展开/收起"按钮
//   首次展开 → 拉一次消息（按需加载），后续直接切状态
async function toggleExpand(s) {
  // 入参防御：行对象或 id 缺失时静默返回，防止后续 fetch 拼 URL 报错
  if (!s || !s.id) return;
  // 把 id 取出来复用，下面多处按 id 读写缓存
  const id = s.id;
  // 记录展开前的状态，用于判断是"展开"还是"收起"
  const wasOpen = !!expanded.value[id];
  // 直接改对象的动态属性 → Vue3 Proxy 响应式自动追踪，无需 $set
  // 取反写回，展开/收起共用这一行
  expanded.value[id] = !wasOpen;
  // 只在"首次展开且无缓存"时拉消息（按需加载 + 缓存，重复展开不重复请求）
  if (!wasOpen && !msgsById.value[id]) {
    // per-id 的 loading 标记：展开行内 SessionMsgList 显示骨架/加载态
    loadingMsgs.value[id] = true;
    // 消息请求失败也要结束 loading，所以包 try
    try {
      // id encodeURIComponent 防特殊字符破坏 URL 路径
      const r = await fetch('/api/conversations/' + encodeURIComponent(id) + '/messages');
      // 解析响应体，取 messages 数组
      const j = await r.json();
      // 空数组兜底：组件对 undefined messages 会渲染异常
      msgsById.value[id] = (j && j.messages) || [];
    // 请求失败：保留展开状态但内容为空
    } catch (e) {
      // 失败置空数组：展开区显示"暂无消息"而非永久转圈
      msgsById.value[id] = [];
      // 留一条日志方便排查是哪个会话拉取失败
      console.error('[SessionHistory] load messages failed:', e);
    // 收尾分支，必定执行
    } finally {
      // 必须复位 per-id loading，否则该行气泡区永久加载态
      loadingMsgs.value[id] = false;
    }
  }
}

// el-table 展开状态变化 → 同步到本地 map（保证点表格自带箭头也走懒加载逻辑）
function onExpandChange(row, isExpanded) {
  // 展开且本地还没标记：复用 toggleExpand 的懒加载逻辑
  if (isExpanded && !expanded.value[row.id]) toggleExpand(row);
  // 收起：只把标记置 false，不动已缓存的消息，下次展开直接用缓存
  else if (!isExpanded) expanded.value[row.id] = false;
}

// 点表格行 → 切换展开（排除操作列的按钮，已用 @click.stop 阻断）
function onRowClick(row) { toggleExpand(row); }

/* ============================================================
 * 交互动作
 * ============================================================ */
// 打开会话 → 新页签跳到问答页
//   带 expandHistory=1 → QueryView 自动展开左侧历史会话抽屉
//   同时带 conversationId，问答页直接加载该会话上下文
function openSession(s) {
  // 无 id 的脏行直接返回，避免拼出 /query?conversationId=undefined
  if (!s || !s.id) return;
  // query 参数都做 URL 编码；expandHistory=1 是问答页约定的"自动展开历史抽屉"开关
  let path = '/query?conversationId=' + encodeURIComponent(s.id) + '&expandHistory=1';
  // 会话归属主题时带上 topicId，问答页可直达对应主题上下文
  if (s.topicId) path += '&topicId=' + encodeURIComponent(s.topicId);
  // openTab 新开页签，保留用户当前的会话列表页
  openTab(path);
}

// 删除会话（ElMessageBox 确认后调 DELETE 接口）
async function deleteSession(s) {
  // 脏行没有 id，直接忽略，避免发出错误的 DELETE
  if (!s || !s.id) return;
  // 确认框被取消会抛异常，这里单独接住
  try {
    // 弹确认框：点"删除"resolve，点"取消"/关闭 reject 走下面的 catch
    await ElMessageBox.confirm(
      // 文案里带上会话标题，让用户确认删的是哪一条
      '确认删除会话「' + (s.title || '未命名') + '」？\n删除后不可恢复。',
      // 弹窗标题
      '删除确认',
      // 警告图标 + 按钮文案
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    );
  // 用户点取消或关闭弹窗
  } catch {
    // 用户取消
    // 什么都不做，直接结束本次操作
    return;
  }
  // 确认删除后真正发请求
  try {
    // DELETE 请求体不需要参数；fetch 只有网络层失败才 reject，业务失败需检查响应
    await fetch('/api/conversations/' + encodeURIComponent(s.id), { method: 'DELETE' });
    // 删除时清掉缓存，避免下次再点该 id 时弹老消息
    // delete 动态属性同样被 Proxy 追踪 → 计算属性 expandedKeys 立即更新
    delete msgsById.value[s.id];
    // 同时清掉该行的加载标记，防止重新建同名 id 时误显示加载中
    delete loadingMsgs.value[s.id];
    // 清掉展开状态，行已不存在，留着只是脏数据
    delete expanded.value[s.id];
    // 成功提示；随后整表重拉保证分页 total 与数据一致
    ElMessage.success('已删除会话');
    // 重拉一次列表，分页总数和当前页数据才不会错位
    await loadSessions();
  // 删除请求失败
  } catch (e) {
    // 网络失败：不清缓存不重拉，保持界面原状，用户可重试
    ElMessage.error('删除失败：' + (e.message || e));
  }
}

/* ============================================================
 * 生命周期：进入页面自动加载
 * ============================================================ */
// 挂载后拉一次数据；本页没有定时器，不需要 onUnmounted 清理
onMounted(() => { loadSessions(); });

/* 监听筛选变化 → 重置到第一页 */
// 换主题后回到第一页，否则可能停在一个已经越界的页码上
watch(filterTopic, () => { page.value = 1; });
// 换搜索词同理回第一页，保证用户先看到结果头部
watch(searchQ, () => { page.value = 1; });
</script>

<style scoped>
/* ===== 页面容器 ===== */
.sh-page { padding: 14px 20px 22px; }
/* ===== 筛选工具栏 ===== */
.sh-bar {
  display: flex; align-items: center; gap: 10px;
  margin-bottom: 14px; padding: 10px 16px;
  background: rgba(255,255,255,.86);
  border: 1px solid #c5d4e8; border-radius: 12px;
}
.sh-bar .title { font-size: 16px; font-weight: 800; color: #0f1a2a; letter-spacing: .3px; }
.sh-bar .spacer { flex: 1; }
/* ===== 空态 ===== */
.empty { text-align: center; padding: 60px 0; color: #64748b; }
.empty-icon { font-size: 42px; margin-bottom: 8px; }
.empty-text { font-size: 15px; }
/* ===== 表格单元格细节 ===== */
.cell-title { font-weight: 600; color: #0f1a2a; }
.cell-muted { color: #94a3b8; }
.cell-num { color: #1f6feb; font-weight: 700; }
.ml6 { margin-left: 6px; }
/* 表格与分页贴合深色侧边导航的浅色卡片风格 */
.sh-table {
  background: rgba(255,255,255,.88);
  border-radius: 12px; border: 1px solid #c5d4e8;
}
.sh-pagination { margin-top: 12px; justify-content: flex-end; }
</style>
