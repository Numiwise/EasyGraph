<!--
  ============================================================================
  LogsQaView.vue —— 日志中心 · AI 提问时间
  ============================================================================
  路由：/logs/qa（LogsLayout 子路由）

  与 LogsExtractView 的对称页：那边管"抽取时间"，这边管"提问时间"。
  这一页的字段围绕"用户问了什么、AI 答了什么、为此检索了多少东西"组织：
    askedAt       —— 提问时间（页面主角）
    question      —— 问题全文
    answer        —— 回答全文（抽屉里）
    mode          —— 检索模式（mix / local / global …）
    entityCount / relationCount / referenceCount / chunkCount —— 检索命中量
    conversation  —— 所属会话（可跳回会话继续问）

  关于耗时：qa_trace 只记提问时刻，没有结束时刻。
  这里刻意**不显示耗时**，也不拿 conversation.updated_at 去凑 ——
  多轮会话里那个字段会被后续提问刷新，填上去就是个会骗人的数字。

  数据来源：GET /api/admin/log/qa
  ============================================================================
-->
<template>
  <div class="lq-page">
    <!-- 标题栏（导航切换交给左侧 LogsLayout）；占位 span 把按钮推到最右 -->
    <div class="lq-bar">
      <span class="lq-title">💬 AI 提问时间</span>
      <span class="lq-hint">提问时刻 + 问题 / 回答 + 检索命中量</span>
      <span style="flex:1"></span>
      <!-- 同日志中心的对称页跳转（同页签 router.push，保持"在日志里"的语境） -->
      <el-button size="small" round @click="goExtract">🧬 看抽取时间 →</el-button>
    </div>

    <!-- 筛选栏：inline 表单，改变条件即重新 load() -->
    <el-form :inline="true" size="small" class="lq-filter">
      <!-- 主题下拉：v-model 双向绑定 filter.topicId，clear 后 @change 也会触发 load -->
      <el-form-item label="主题">
        <el-select v-model="filter.topicId" clearable placeholder="全部主题" style="width:180px" @change="load">
          <el-option v-for="t in topics" :key="t.topicId" :value="t.topicId" :label="t.title || t.topicId" />
        </el-select>
      </el-form-item>
      <!-- 关键字输入：回车或清空都触发查询；v-model 绑定 filter.keyword -->
      <el-form-item label="问题 / 回答">
        <el-input v-model="filter.keyword" clearable placeholder="关键字检索"
                  style="width:220px" @keyup.enter="load" @clear="load" />
      </el-form-item>
      <!-- 操作按钮：查询/刷新同调 load；重置清空过滤再 load -->
      <el-form-item>
        <el-button type="primary" :loading="loading" @click="load">查询</el-button>
        <el-button :loading="loading" @click="load">刷新</el-button>
        <el-button @click="resetFilter">重置</el-button>
      </el-form-item>
    </el-form>

    <!-- 列表：行点击打开详情抽屉；v-loading 由 loading 状态驱动 -->
    <div class="lq-table-wrap">
      <el-table :data="rows" stripe size="small" v-loading="loading"
                empty-text="还没有提问记录（去问答页问一次就会出现）" style="width:100%"
                @row-click="openDetail">
        <!-- ① 提问时间（页面主角）；sort-by 指向毫秒字段，保证按数值而非字符串排序 -->
        <el-table-column label="提问时间" width="170" sortable :sort-by="(r) => r.askedAtMs">
          <template #default="{row}">{{ fmtTime(row.askedAt) }}</template>
        </el-table-column>

        <!-- ② 问题：超长省略号 + 悬停 tooltip 全文 -->
        <el-table-column label="问题" min-width="260" show-overflow-tooltip>
          <template #default="{row}">{{ row.question || '（空）' }}</template>
        </el-table-column>

        <!-- ③ 主题：可点链接跳主题页；@click.stop 防止触发行点击的详情抽屉 -->
        <el-table-column label="主题" width="140" show-overflow-tooltip>
          <template #default="{row}">
            <el-link v-if="row.topicId" @click.stop="goTopic(row.topicId)">
              {{ row.topicTitle || row.topicId }}
            </el-link>
            <span v-else class="dim">—</span>
          </template>
        </el-table-column>

        <!-- ④ 检索模式：tag 着色便于快速区分 mix/local 等 -->
        <el-table-column label="模式" width="86">
          <template #default="{row}">
            <el-tag size="small" effect="plain" :type="modeType(row.mode)">{{ row.mode || '—' }}</el-tag>
          </template>
        </el-table-column>

        <!-- ⑤ 检索命中量：四项并排小标签，读作"实体12 关系30 引用5 块20" -->
        <el-table-column label="检索命中" width="190">
          <template #default="{row}">
            <span class="hit">
              <em class="hit-k">实体</em>{{ row.entityCount }}
              <em class="hit-k">关系</em>{{ row.relationCount }}
              <em class="hit-k">引用</em>{{ row.referenceCount }}
              <em class="hit-k">块</em>{{ row.chunkCount }}
            </span>
          </template>
        </el-table-column>

        <!-- ⑥ 回答长度：右对齐数字列；tabular-nums 保证数字等宽不跳动 -->
        <el-table-column label="回答" width="88" align="right">
          <template #default="{row}">
            <span class="num">{{ row.answerLength || 0 }}</span>
            <span class="dim"> 字</span>
          </template>
        </el-table-column>

        <!-- 操作列：fixed 右侧防横向滚动时被遮挡；.stop 防止冒泡触发行点击 -->
        <el-table-column label="操作" width="90" fixed="right">
          <template #default="{row}">
            <el-button size="small" link type="primary" @click.stop="openDetail(row)">详情</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 详情抽屉：完整问答 + 会话信息；v-model 控制显隐 -->
    <el-drawer v-model="detailVisible" title="提问详情" size="58%">
      <!-- detail 非空才渲染内容，避免首次打开闪烁空值 -->
      <div v-if="detail" class="lq-detail">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="提问时间">{{ fmtTime(detail.askedAt) }}</el-descriptions-item>
          <el-descriptions-item label="检索模式">{{ detail.mode || '—' }}</el-descriptions-item>
          <el-descriptions-item label="主题">{{ detail.topicTitle || '—' }}</el-descriptions-item>
          <el-descriptions-item label="会话">
            <span v-if="detail.conversationTitle">{{ detail.conversationTitle }}</span>
            <span v-else class="dim">—</span>
          </el-descriptions-item>
          <el-descriptions-item label="检索命中" :span="2">
            实体 {{ detail.entityCount }} · 关系 {{ detail.relationCount }}
            · 引用 {{ detail.referenceCount }} · 块 {{ detail.chunkCount }}
          </el-descriptions-item>
        </el-descriptions>

        <h4>问题</h4>
        <!-- 问题气泡：纯文本（pre-wrap 保留换行），无 XSS 风险 -->
        <div class="qa-bubble q">{{ detail.question }}</div>

        <!-- 回答气泡：markdown 渲染（AI 输出可能含列表/代码块） -->
        <template v-if="detail.answer">
          <h4>AI 回答</h4>
          <div class="qa-bubble a" v-html="renderAnswer(detail.answer)"></div>
        </template>

        <!-- ===== 证据链：这次回答到底看了什么 ===== -->
        <h4>证据链（过滤后真正进 LLM 的内容）</h4>
        <div class="ev-grid">
          <div class="ev-card">
            <div class="ev-h">实体 <em>{{ entityList.length }}</em></div>
            <div v-if="entityList.length" class="ev-chips">
              <span v-for="(e, i) in entityList.slice(0, 80)" :key="'e' + i" class="ev-chip">{{ e }}</span>
            </div>
            <div v-else class="ev-empty">无</div>
          </div>
          <div class="ev-card">
            <div class="ev-h">关系 <em>{{ relationList.length }}</em></div>
            <div v-if="relationList.length" class="ev-chips">
              <span v-for="(r, i) in relationList.slice(0, 60)" :key="'r' + i" class="ev-chip rel">{{ r }}</span>
            </div>
            <div v-else class="ev-empty">无</div>
          </div>
        </div>

        <!-- 原文片段：按来源文档分组，直接回答"来源哪个文档" -->
        <div class="ev-h" style="margin-top:14px">
          原文片段 <em>{{ chunkList.length }}</em>
          <span class="ev-sub">按来源文档分组</span>
        </div>
        <div v-if="chunkList.length" class="ev-docs">
          <div v-for="g in chunkGroups" :key="g.doc" class="ev-doc">
            <div class="ev-doc-head">
              📄 <span class="ev-doc-name">{{ g.doc }}</span>
              <span class="ev-doc-count">{{ g.items.length }} 段</span>
            </div>
            <div v-for="(c, i) in g.items" :key="'c' + i" class="ev-chunk">
              <div class="ev-chunk-id">{{ c.chunk_id || c.id || '—' }}</div>
              <div class="ev-chunk-text">{{ c.content || c.text || '（无正文）' }}</div>
            </div>
          </div>
        </div>
        <div v-else class="ev-empty">无原文片段</div>

        <!-- 引用文件清单：refs 里的 reference_id 便于回查 -->
        <div v-if="refList.length" class="ev-refs">
          <span class="ev-h" style="margin:0">引用文件</span>
          <el-tag v-for="(r, i) in refList" :key="'ref' + i" size="small" effect="plain" class="ev-ref">
            {{ r }}
          </el-tag>
        </div>

        <!-- 底部动作区：回原主题继续问 / 查看全部会话 -->
        <div class="lq-detail-actions">
          <el-button size="small" round type="primary" @click="goAskAgain(detail)">
            ↩ 就这个主题继续问
          </el-button>
          <el-button size="small" round @click="goSessions">💬 全部历史会话</el-button>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
/* ============================================================
 * 问答日志层：日志中心里"提问时间"这一页。
 * 页面只有两条数据流：
 *   1) loadTopics() —— 给筛选栏的主题下拉供数
 *   2) load()       —— 按过滤条件拉 qa 台账主列表
 * 详情不随列表返回（答案太长），点行时再按 id 单拉一次。
 * 本页没有轮询，不需要 onUnmounted 清理定时器。
 * ============================================================ */

// ref 存列表/主题，reactive 存过滤条件（字段绑定 v-model 必须响应式）
import { ref, reactive, computed, onMounted } from 'vue';
// route 读 URL 查询串，router 做日志中心内部的同页签跳转
import { useRoute, useRouter } from 'vue-router';
// 命令式错误 toast（加载失败时提示用户，而非静默白表）
import { ElMessage } from 'element-plus';
// 详情抽屉里渲染 AI 回答的 markdown
import { renderMarkdown } from '../utils/markdown.js';
// fmtTime 时间格式化；openTab 统一新开页签跳转
import { fmtTime, openTab } from '../utils/format.js';

/* 必须带 /api 前缀：nginx 只代理 /api/。 */
// 本页所有后端请求都以这个前缀拼路径，改前缀只改这一处
const API = '/api/admin/log';

// route 读 URL 查询串；router 做同页签跳转
// 路由实例：下面从 query 取 topicId 做初始筛选
const route = useRoute();
// 路由器实例：goExtract 用它 push 到对称页，保持同一页签
const router = useRouter();

// 表格加载态（v-loading 遮罩）；rows 是台账行数组；topics 是筛选下拉数据源
// 加载态：请求期间表格盖遮罩，防止用户以为没数据
const loading = ref(false);
// 主列表数据：每次 load 成功整体替换
const rows = ref([]);
// 主题下拉选项：由 loadTopics 从 overview 接口合并去重得到
const topics = ref([]);
// 过滤条件：reactive 对象让两个 v-model 都能双向绑定
const filter = reactive({ topicId: '', keyword: '' });
/* 从日志首页点主题行跳过来时带了 topicId。 */
// 初始化时一次性回填（route.query 非响应式依赖，只在 setup 里读一次即可）
// 只回填一次：后续用户改下拉不再被 URL 覆盖
if (route.query.topicId) filter.topicId = String(route.query.topicId);

// 详情抽屉显隐 + 当前详情数据（列表行与后端完整记录合并）
// 抽屉开关：false 时不渲染内容，避免首次打开闪空值
const detailVisible = ref(false);
// 当前详情对象：点行后才赋值，null 时抽屉里 v-if 不渲染
const detail = ref(null);

// loadTopics —— 拉主题下拉数据源：从 overview 接口的 extract+qa 两侧行合并去重。
// 失败后果：下拉为空但不影响主列表加载（catch 里置空数组）。
async function loadTopics() {
  // 解析失败会被下面的 catch 接住，下拉退化成空
  try {
    // overview 一次给出抽取/问答两侧的主题分布，省去两次请求
    const r = await fetch(`${API}/overview`).then(x => x.json());
    // Map 按 topicId 去重：同一主题在 extract 和 qa 两侧都会出现
    const seen = new Map();
    // 依次扫"抽取"和"问答"两侧，主题名以先出现的为准
    for (const side of ['extract', 'qa']) {
      // 某侧没有 topics 字段时按空数组遍历，避免 undefined 报错
      for (const t of ((r[side] && r[side].topics) || [])) {
        // 首次遇到该主题才写入，重复的直接跳过保证下拉不出现两条同名项
        if (!seen.has(t.topicId)) seen.set(t.topicId, { topicId: t.topicId, title: t.title });
      }
    }
    // Map 的 values 展开成数组给 el-select 用
    topics.value = [...seen.values()];
  // 接口挂了：下拉留空，用户仍可按关键字查主列表
  } catch (_) {
    // 清成空数组而不是保留脏值，避免下拉显示已失效的主题
    topics.value = [];
  }
}

// load —— 主查询：把过滤条件拼成查询串拉 qa 台账；错误必须提示（否则白表误导"没有数据"）。
async function load() {
  // 先开遮罩，查询期间禁止误以为列表已是最新
  loading.value = true;
  // 请求 + 解析整段包在 try 里，网络异常也能给出提示
  try {
    // 逐项追加过滤参数；limit 固定 200 防止一次拉爆响应体
    // URLSearchParams 负责转义，关键字里带 & 或中文都不会拼坏查询串
    const q = new URLSearchParams();
    // 选了主题才带 topicId，空值表示"全部主题"
    if (filter.topicId) q.set('topicId', filter.topicId);
    // 有关键字才带 keyword，后端在问题/回答两侧做模糊匹配
    if (filter.keyword) q.set('keyword', filter.keyword);
    // 固定上限 200 行：本页是台账浏览，不追求全量导出
    q.set('limit', '200');
    // 真正请求 qa 台账，后端用 ok 字段表示业务是否成功
    const resp = await fetch(`${API}/qa?${q}`).then(r => r.json());
    // 业务成功才替换列表
    if (resp.ok) {
      // rows 缺字段时兜底空数组，表格显示空态文案
      rows.value = resp.rows || [];
    // 业务失败：后端会带 error 文案
    } else {
      // 优先显示后端给的原因，没给就用通用"加载失败"
      ElMessage.error(resp.error || '加载失败');
      // 清空列表，避免旧数据被误读成本次筛选结果
      rows.value = [];
    }
  // 网络/解析异常（断网、非 JSON 响应）走这里
  } catch (e) {
    // 网络/解析错误：清空列表 + 弹错，避免展示过期旧数据
    ElMessage.error('加载失败：' + e.message);
    // 同上，清空避免误读
    rows.value = [];
  // finally 保证遮罩一定撤掉
  } finally {
    // finally 保证 loading 一定复位，否则表格遮罩永久卡住
    loading.value = false;
  }
}

/*
 * 列表行只带问题与统计，不带答案全文（答案可能上千字，200 行会撑爆响应）。
 * 所以点详情时再按 id 拉一次完整记录。
 */
async function openDetail(row) {
  // 单条详情失败也要能打开抽屉，所以整段包 try
  try {
    // 按 id 拉完整记录；encodeURIComponent 防 id 里的特殊字符破坏 URL
    const resp = await fetch(`/api/qa/trace/${encodeURIComponent(row.id)}`).then(r => r.json());
    // 后端有两种包法：{ok, entry:{...}} 或直接返回记录本身（含 id）。
    // 两种都兼容，避免"详情打开了但没有答案"这种静默缺字段。
    const entry = resp && (resp.entry || (resp.id ? resp : null));
    // 列表字段 + 完整记录合并（完整记录优先），抽屉里字段齐全
    detail.value = entry ? { ...row, ...entry } : row;
    // 数据就绪再开抽屉，避免先开再填充造成闪烁
    detailVisible.value = true;
  // 请求异常也保证抽屉能开
  } catch (_) {
    // 拉不到完整记录也不拦住用户：至少还能看到列表里那些字段
    detail.value = row;
    // 兜底同样打开抽屉，不让点击变成"没反应"
    detailVisible.value = true;
  }
}

/* ===== 证据链的计算属性：把 trace 里的 JSON 列变成可展示结构 ===== */

// 实体名列表（qa_trace.entity_ids_json）
const entityList = computed(() => {
  // 从详情对象里取实体 id 数组，详情还没加载时是 undefined
  const v = detail.value && detail.value.entityIds;
  // 只有真的是数组才过滤；filter(Boolean) 顺手剔掉 null/空串，避免渲染出空标签
  return Array.isArray(v) ? v.filter(Boolean) : [];
});
// 关系标识列表（qa_trace.relation_ids_json，格式 src|TYPE|tgt）
const relationList = computed(() => {
  // 从详情对象里取关系标识数组，详情未加载时为 undefined
  const v = detail.value && detail.value.relationIds;
  // 非数组直接给空列表，保证模板 v-for 不会因 undefined 报错
  return Array.isArray(v) ? v.filter(Boolean) : [];
});
// 引用文件清单：兼容字符串数组与对象数组
const refList = computed(() => {
  // 取出后端存的引用数组，字段缺失时为 undefined
  const v = detail.value && detail.value.referenceIds;
  // 不是数组就当作"没有引用"，返回空列表让页面显示占位
  if (!Array.isArray(v)) return [];
  // 逐个归一成字符串：字符串直接用，对象则优先取 file_path、退而取 reference_id
  return v.map(r => (typeof r === 'string' ? r : (r && (r.file_path || r.reference_id)) || '')).filter(Boolean);
});
// 原文片段：后端存的是 chunk 对象数组（含 content / file_path / chunk_id）
const chunkList = computed(() => {
  // 取出后端存的 chunk 数组，字段缺失时为 undefined
  const v = detail.value && detail.value.chunks;
  // 不是数组说明这条 trace 没有存证据片段，直接返回空
  if (!Array.isArray(v)) return [];
  // 只保留对象元素，过滤掉脏数据（null/字符串），避免后面取 .file_path 抛错
  return v.filter(c => c && typeof c === 'object');
});
// 按来源文档分组：让用户一眼看到"这句话来自哪几篇文档"
const chunkGroups = computed(() => {
  // 用 Map 做分组容器：key 是文件名，value 是这篇文档贡献的 chunk 列表
  const map = new Map();
  // 逐条遍历证据片段，把它们塞进各自文档的桶里
  for (const c of chunkList.value) {
    // 文件路径可能很长，只展示文件名；没有路径时归到"未知来源"
    const raw = c.file_path || c.filePath || '';
    // 按 / 或 \ 切分取最后一段当文件名，路径为空则统一落到"未知来源"桶
    const doc = raw ? String(raw).split(/[\\/]/).pop() : '未知来源';
    // 第一次见到这篇文档时先建一个空桶
    if (!map.has(doc)) map.set(doc, []);
    // 把当前片段追加进对应文档的桶
    map.get(doc).push(c);
  }
  // 把 Map 转成 [{ doc, items }] 数组，方便模板直接 v-for 两层渲染
  return [...map.entries()].map(([doc, items]) => ({ doc, items }));
});

// 重置过滤条件后立即重新查询
function resetFilter() {
  // 清主题筛选，回到"全部主题"
  filter.topicId = '';
  // 清关键字输入框
  filter.keyword = '';
  // 条件清空后立刻重查，列表跟着回到全量
  load();
}

/* 日志中心内同页签切换。 */
// 去对称页"抽取时间"：router.push 同页签切换，左侧导航高亮跟随路由
function goExtract() { router.push('/logs/extract'); }

// 新页签打开主题视图；空 topicId 直接短路
function goTopic(topicId) {
  // 没主题 id 就什么都不做，避免拼出 /topic/undefined
  if (!topicId) return;
  // 拼接并编码后新开页签，保留当前日志页
  openTab('/topic/' + encodeURIComponent(topicId));
}
// 跳回问答页：带 topicId 定位主题 + expandHistory 展开历史抽屉
function goAskAgain(row) {
  // 行里没有主题就无从定位，直接返回
  if (!row || !row.topicId) return;
  // 新开问答页并展开历史侧栏，用户可接着同一主题继续问
  openTab('/query?topicId=' + encodeURIComponent(row.topicId) + '&expandHistory=1');
}
// 新页签打开会话历史页
function goSessions() {
  // 会话列表走日志中心的 sessions 子路由
  openTab('/logs/sessions');
}

// renderAnswer —— markdown 渲染失败时降级为转义纯文本，避免整个抽屉白屏
function renderAnswer(md) {
  // 先试 markdown；抛错就转义成纯文本，v-html 拿到的仍是安全字符串
  try { return renderMarkdown(md); } catch (_) { return escapeHtml(md); }
}
// escapeHtml —— HTML 转义，防止 markdown 解析失败后原样注入造成 XSS
function escapeHtml(s) {
  // null/undefined 统一成空串，避免 String(null) 渲染出"null"字样
  return String(s == null ? '' : s)
    // 依次替换 & < >，顺序不能反（先转 & 才不会二次转义）
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

// modeType —— 检索模式 → el-tag 颜色映射（mix 蓝 / hybrid 绿 / global 橙 / naive 灰）
function modeType(m) {
  // 表里查不到的模式返回空串，el-tag 走默认色而不报错
  return { mix: 'primary', hybrid: 'success', local: '', global: 'warning', naive: 'info' }[m] || '';
}

// onMounted：同时拉主题下拉与主列表（两者互不依赖，可并行）
onMounted(() => {
  // 下拉数据单独跑，慢一点不影响表格出数
  loadTopics();
  // 主列表立即发起，首屏尽快有内容
  load();
});
</script>

<style scoped>
.lq-page { padding: 14px 20px 24px; height: 100%; overflow: auto; box-sizing: border-box; }

.lq-bar { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; }
.lq-title { font-size: 18px; font-weight: 700; color: #0f1a2a; }
.lq-hint { font-size: 12.5px; color: #7b8899; }

.lq-filter {
  background: rgba(255, 255, 255, 0.72);
  padding: 10px 14px; border-radius: 10px; margin-bottom: 12px;
  border: 1px solid rgba(255, 255, 255, 0.9);
}
.lq-table-wrap {
  background: rgba(255, 255, 255, 0.82);
  border-radius: 12px;
  border: 1px solid rgba(255, 255, 255, 0.9);
  padding: 6px;
}

/* 命中量：小标签 + 数字，连在一起读作"实体12 关系30 引用5 块20" */
.hit { font-size: 12px; color: #334155; font-variant-numeric: tabular-nums; }
.hit-k {
  font-style: normal; color: #94a3b8; font-size: 11px;
  margin: 0 3px 0 8px;
}
.hit-k:first-child { margin-left: 0; }

.num { font-variant-numeric: tabular-nums; }
.dim { color: #cbd5e1; }

/* ---------- 详情抽屉 ---------- */
.lq-detail h4 { margin: 16px 0 8px; font-size: 13px; color: #475569; }
.qa-bubble {
  padding: 12px 14px; border-radius: 10px;
  font-size: 13.5px; line-height: 1.7; white-space: pre-wrap; word-break: break-word;
}
.qa-bubble.q { background: #f1f5f9; color: #0f1a2a; border: 1px solid #e2e8f0; }
.qa-bubble.a { background: #faf5ff; color: #334155; border: 1px solid #e9d5ff; }

.lq-detail-actions { margin-top: 20px; display: flex; gap: 8px; }

/* ===== 证据链 ===== */
.ev-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
.ev-card {
  background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 8px;
  padding: 10px 12px; max-height: 200px; overflow: auto;
}
.ev-h { font-size: 13px; font-weight: 600; color: #334155; margin-bottom: 8px; }
.ev-h em { font-style: normal; color: #6366f1; }
.ev-sub { font-weight: 400; font-size: 12px; color: #94a3b8; margin-left: 6px; }
.ev-chips { display: flex; flex-wrap: wrap; gap: 6px; }
.ev-chip {
  font-size: 12px; padding: 2px 8px; border-radius: 10px;
  background: #eef2ff; color: #4338ca; border: 1px solid #e0e7ff;
}
.ev-chip.rel { background: #ecfeff; color: #0e7490; border-color: #cffafe; }
.ev-empty { font-size: 12px; color: #94a3b8; }
.ev-docs { display: flex; flex-direction: column; gap: 10px; }
.ev-doc { border: 1px solid #e2e8f0; border-radius: 8px; overflow: hidden; }
.ev-doc-head {
  display: flex; align-items: center; gap: 8px;
  background: #f1f5f9; padding: 6px 10px; font-size: 12px; color: #334155;
}
.ev-doc-name { font-weight: 600; }
.ev-doc-count { margin-left: auto; color: #64748b; }
.ev-chunk { padding: 8px 10px; border-top: 1px dashed #e2e8f0; }
.ev-chunk-id { font-size: 11px; color: #94a3b8; font-family: ui-monospace, monospace; margin-bottom: 4px; }
.ev-chunk-text {
  font-size: 12.5px; color: #1e293b; line-height: 1.6;
  white-space: pre-wrap; max-height: 120px; overflow: auto;
}
.ev-refs { margin-top: 14px; display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.ev-ref { max-width: 320px; overflow: hidden; text-overflow: ellipsis; }
</style>