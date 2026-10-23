<!--
  ============================================================================
  LogsExtractView.vue —— 日志中心 · 抽取时间
  ============================================================================
  路由：/logs/extract（LogsLayout 子路由，左侧导航可切换到其它查询页）

  用户需求原文：
    "日志里面最重要记录的是，两个时间，抽取和 AI 提问两种时间。
     汇报进度、主题、文档、等相关字段。两个时间应该分两个页面表达。"

  这一页就是"抽取时间"的专页。核心是**两个时间戳**：
    · 上传时间   —— 文件进系统
    · 抽取完成时间 —— 实体/关系跑完
  两者之差就是这次抽取的耗时（后端算好直接给 durationMs）。

  其余字段按用户点名的"进度、主题、文档等"逐项落地：
    进度 = pipeline_run.progress + stage（阶段）
    主题 = topic_title
    文档 = filename + doc_id
    附带实体数 / 关系数 / 块数，以及"这次用的哪版提示词"

  数据来源：GET /api/admin/log/extract（列表）
            GET /api/admin/log/extract/{fileId}（详情抽屉）
  ============================================================================
-->
<template>
  <div class="lx-page">
    <!-- 标题栏（导航切换交给左侧 LogsLayout，本页只留标题 + 快捷跳转） -->
    <div class="lx-bar">
      <span class="lx-title">🧬 抽取时间</span>
      <span class="lx-hint">上传 → 抽取完成，两个时间戳 + 耗时</span>
      <span style="flex:1"></span>
      <el-button size="small" round @click="goQa">💬 看提问时间 →</el-button>
    </div>

    <!-- 筛选栏：inline 表单，任一条件变化即触发 load() 重查 -->
    <el-form :inline="true" size="small" class="lx-filter">
      <!-- 主题下拉：v-model 双向绑定 filter.topicId，clearable 清空后 @change 也会重查 -->
      <el-form-item label="主题">
        <el-select v-model="filter.topicId" clearable placeholder="全部主题" style="width:180px" @change="load">
          <el-option v-for="t in topics" :key="t.topicId" :value="t.topicId" :label="t.title || t.topicId" />
        </el-select>
      </el-form-item>
      <el-form-item label="状态">
        <el-select v-model="filter.status" clearable placeholder="全部" style="width:120px" @change="load">
          <el-option value="extracted" label="抽取完成" />
          <el-option value="processing" label="抽取中" />
          <el-option value="pending" label="排队中" />
          <el-option value="failed" label="抽取失败" />
        </el-select>
      </el-form-item>
      <el-form-item label="文档">
        <el-input v-model="filter.keyword" clearable placeholder="文件名 / docId"
                  style="width:200px" @keyup.enter="load" @clear="load" />
      </el-form-item>
      <el-form-item>
        <el-button type="primary" :loading="loading" @click="load">查询</el-button>
        <el-button :loading="loading" @click="load">刷新</el-button>
        <el-button @click="resetFilter">重置</el-button>
      </el-form-item>
    </el-form>

    <!-- 列表 -->
    <div class="lx-table-wrap">
      <el-table :data="rows" stripe size="small" v-loading="loading"
                empty-text="没有符合条件的抽取记录" style="width:100%" @row-click="openDetail">
        <!-- ① 两个时间（页面主角，放最前） -->
        <el-table-column label="上传时间" width="150" sortable :sort-by="(r) => r.uploadedAtMs">
          <template #default="{row}">{{ fmtTime(row.uploadedAt) }}</template>
        </el-table-column>
        <el-table-column label="抽取完成时间" width="150" sortable :sort-by="(r) => r.extractedAtMs">
          <template #default="{row}">
            <span v-if="row.extractedAt">{{ fmtTime(row.extractedAt) }}</span>
            <span v-else class="dim">未完成</span>
          </template>
        </el-table-column>
        <el-table-column label="耗时" width="80" align="right">
          <template #default="{row}">
            <span v-if="row.durationMs != null" :class="durClass(row.durationMs)">{{ fmtDur(row.durationMs) }}</span>
            <span v-else class="dim">—</span>
          </template>
        </el-table-column>

        <!-- ② 进度 -->
        <el-table-column label="进度" width="130">
          <template #default="{row}">
            <div class="prog-cell">
              <el-progress :percentage="row.progress || 0" :stroke-width="6"
                           :show-text="false"
                           :status="progStatus(row)" />
              <span class="prog-text">
                {{ row.progress != null ? row.progress + '%' : '—' }}
                <em v-if="row.stageText && row.stageText !== '—'">· {{ row.stageText }}</em>
              </span>
            </div>
          </template>
        </el-table-column>

        <!-- ③ 状态 -->
        <el-table-column label="状态" width="88">
          <template #default="{row}">
            <el-tag size="small" :type="statusType(row.status)">{{ row.statusText }}</el-tag>
          </template>
        </el-table-column>

        <!-- ④ 主题 / 子主题 / 文档 -->
        <el-table-column label="主题" width="110" show-overflow-tooltip>
          <template #default="{row}">
            <el-link v-if="row.topicId" @click.stop="goTopic(row.topicId)">
              {{ row.topicTitle || row.topicId }}
            </el-link>
            <span v-else class="dim">—</span>
          </template>
        </el-table-column>
        <el-table-column label="子主题" width="110" show-overflow-tooltip>
          <template #default="{row}">{{ row.subTopicTitle || '—' }}</template>
        </el-table-column>
        <el-table-column label="文档" min-width="150" show-overflow-tooltip>
          <template #default="{row}">{{ row.filename || '（未命名）' }}</template>
        </el-table-column>

        <!-- ⑤ 抽取产物统计：点击数字进文档详情对应页 -->
        <el-table-column label="实体" width="62" align="center">
          <template #default="{row}">
            <el-link v-if="row.entityCount > 0" type="primary"
                     @click.stop="openDocInsight(row, 'entities')">
              {{ row.entityCount }}
            </el-link>
            <span v-else class="dim">{{ row.entityCount ?? '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="关系" width="62" align="center">
          <template #default="{row}">
            <el-link v-if="row.relationCount > 0" type="primary"
                     @click.stop="openDocInsight(row, 'relations')">
              {{ row.relationCount }}
            </el-link>
            <span v-else class="dim">{{ row.relationCount ?? '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="块" width="62" align="center">
          <template #default="{row}">
            <el-link v-if="row.chunksCount > 0" type="primary"
                     @click.stop="openDocDetail(row)">
              {{ row.chunksCount }}
            </el-link>
            <span v-else class="dim">{{ row.chunksCount ?? '—' }}</span>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="140" fixed="right">
          <template #default="{row}">
            <el-button size="small" link type="primary" @click.stop="openDetail(row)">详情</el-button>
            <el-button size="small" link v-if="row.hasPrompt" @click.stop="openPrompt(row)">提示词</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 详情抽屉：两个时间 + 进度事件流 + 提示词快照全文 -->
    <el-drawer v-model="detailVisible" title="抽取台账详情" size="62%">
      <div v-if="detail" class="lx-detail">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="文档">{{ detail.filename }}</el-descriptions-item>
          <el-descriptions-item label="主题">{{ detail.topicTitle || '—' }}</el-descriptions-item>
          <el-descriptions-item label="上传时间">{{ fmtTime(detail.uploadedAt) }}</el-descriptions-item>
          <el-descriptions-item label="抽取完成时间">{{ fmtTime(detail.extractedAt) }}</el-descriptions-item>
          <el-descriptions-item label="耗时">{{ fmtDur(detail.durationMs) }}</el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag size="small" :type="statusType(detail.status)">{{ detail.statusText }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="实体 / 关系">
            {{ detail.entityCount ?? '—' }} / {{ detail.relationCount ?? '—' }}
          </el-descriptions-item>
          <el-descriptions-item label="块数">{{ detail.chunksCount ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="docId" :span="2">
            <code class="mono">{{ detail.docId || '—' }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="备注" :span="2">{{ detail.note || '—' }}</el-descriptions-item>
        </el-descriptions>

        <!-- 进度事件流：抽取每一步都发生了什么 -->
        <template v-if="Array.isArray(detail.events) && detail.events.length">
          <h4>进度流水</h4>
          <el-timeline>
            <el-timeline-item
              v-for="(ev, i) in detail.events" :key="i"
              :timestamp="fmtTime(ev.at)" placement="top">
              <div class="ev-line">
                <el-tag size="small" effect="plain"
                        :type="ev.progress >= 100 ? 'success' : ''">
                  {{ ev.progress != null ? ev.progress + '%' : ev.stage }}
                </el-tag>
                <span>{{ ev.note || ev.stage }}</span>
              </div>
            </el-timeline-item>
          </el-timeline>
        </template>

        <!-- 提示词快照：这篇文档当初用的是哪版提示词 -->
        <template v-if="detail.extractPrompt">
          <h4>本次抽取使用的提示词（快照）</h4>
          <pre class="lx-pre">{{ detail.extractPrompt }}</pre>
        </template>
      </div>
    </el-drawer>

    <!-- 提示词快照弹窗 -->
    <el-dialog v-model="promptVisible" :title="'抽取提示词快照 · ' + promptDoc" width="720px" top="6vh">
      <pre class="lx-pre">{{ promptText }}</pre>
    </el-dialog>
  </div>
</template>

<script setup>
/* ============================================================
 * 抽取日志层：日志中心里"抽取时间"这一页。
 * 一条记录 = 一次文档抽取，页面主角是"上传时间 → 抽取完成时间"两个戳。
 * 数据流：
 *   loadTopics() 只喂主题下拉，挂了不影响主表
 *   load()       按主题/状态/文档三项筛选拉台账
 *   openDetail() 点行时按 id 再拉完整记录（含事件流与提示词快照）
 * 本页不轮询，进度百分比是后端台账里的快照值，刷新靠手动"刷新"。
 * ============================================================ */

// ref 存列表/加载态，reactive 存筛选条件（字段要被 v-model 双向绑定，必须响应式）
import { ref, reactive, onMounted } from 'vue';
// route 读 URL 查询串回填筛选；router 做同页签跳转
import { useRoute, useRouter } from 'vue-router';
// 命令式错误 toast：加载失败必须提示，否则空表会误导用户"没有记录"
import { ElMessage } from 'element-plus';
// fmtTime 两个时间戳格式化；fmtDur 耗时格式化；openTab 新开页签跳转
import { fmtTime, fmtDur, openTab } from '../../utils/format.js';

/* 必须带 /api 前缀：nginx 只代理 /api/。 */
// 本页请求路径的公共前缀，后端路由改了只改这一处
const API = '/api/admin/log';

// 路由实例：读 query.topicId 做初始筛选
const route = useRoute();
// 路由器实例：同页签切到"提问时间"页
const router = useRouter();

// 加载态：请求期间盖住表格，同时禁用查询按钮防连点
const loading = ref(false);
// 台账行数组，每次 load 成功整体替换
const rows = ref([]);
// 主题下拉（从总览接口顺带取）
// 下拉候选，来自 overview 接口的 extract/qa 两侧合并
const topics = ref([]);
// 三个筛选项：主题 / 状态 / 文件名或 docId 关键字
const filter = reactive({ topicId: '', status: '', keyword: '' });
/* 从日志首页点主题行跳过来时带了 topicId，这里初始化筛选条件。 */
// 只在初始化时回填一次，之后用户改下拉不受 URL 影响
if (route.query.topicId) filter.topicId = String(route.query.topicId);

// 详情抽屉显隐，false 时不渲染内容防闪空
const detailVisible = ref(false);
// 当前详情记录，点行并请求成功后才赋值
const detail = ref(null);

/* 主题下拉的候选：复用总览接口的 topics 分组，避免再写一个列主题的接口。 */
async function loadTopics() {
  // 下拉失败要静默，主列表还得能查
  try {
    // 拉总览接口：一次请求同时带 extract / qa 两侧的主题分组，省一个后端接口
    const r = await fetch(`${API}/overview`).then(x => x.json());
    // 用 Map 按 topicId 去重（两侧可能都出现同一主题，Map 的 key 天然去重）
    const seen = new Map();
    // 遍历 extract、qa 两侧的 topics 数组，合并成一份候选列表
    for (const side of ['extract', 'qa']) {
      // 该侧没有 topics 字段时按空数组遍历，避免取 undefined 报错
      for (const t of ((r[side] && r[side].topics) || [])) {
        // 首次出现的主题才收进 Map；title 缺失时下拉里会显示 undefined，故只存原值由 label 兜底
        if (!seen.has(t.topicId)) seen.set(t.topicId, { topicId: t.topicId, title: t.title });
      }
    }
    // 展开成数组赋给 ref → 模板的 el-option v-for 立即重渲染
    topics.value = [...seen.values()];
  // 总览接口异常统一落这里
  } catch (_) {
    // 总览接口挂了只影响下拉候选，不能影响主列表，静默置空即可
    topics.value = [];
  }
}

/* 加载抽取台账列表：把 filter 三项拼成 query string 请求后端。 */
async function load() {
  // 打开 el-table 的 v-loading 遮罩，防重复点击
  loading.value = true;
  // 请求与解析异常都落到 catch，保证有提示
  try {
    // URLSearchParams 自动做 URL 编码，避免 keyword 里的特殊字符破坏请求
    const q = new URLSearchParams();
    // 三个筛选项：有值才带，空值等于"全部"，后端按缺失处理
    // 主题：不选就不带，后端返回所有主题的记录
    if (filter.topicId) q.set('topicId', filter.topicId);
    // 状态：抽取完成 / 抽取中 / 排队中 / 失败，空值不筛
    if (filter.status) q.set('status', filter.status);
    // 关键字：文件名或 docId 模糊匹配
    if (filter.keyword) q.set('keyword', filter.keyword);
    // 兜底 limit：台账可能无限增长，不带 limit 有拖垮页面渲染的风险
    q.set('limit', '200');
    // 发起列表请求；fetch 网络层失败会走 catch，业务失败（ok:false）走 else 分支
    const resp = await fetch(`${API}/extract?${q}`).then(r => r.json());
    // 后端以 ok 字段标记业务成功与否
    if (resp.ok) {
      // 赋给 ref → 表格响应式刷新
      rows.value = resp.rows || [];
    // 业务失败分支：后端返回了明确错误
    } else {
      // 后端明确报错（如日志文件损坏）时提示具体原因并清空列表
      ElMessage.error(resp.error || '加载失败');
      // 清空防止旧数据被当成本次筛选结果
      rows.value = [];
    }
  // 网络层异常
  } catch (e) {
    // 网络异常 / JSON 解析失败：不清 loading 会永久遮罩，所以 finally 必须复位
    ElMessage.error('加载失败：' + e.message);
    // 同上，清空避免误读
    rows.value = [];
  // 收尾分支，必定执行
  } finally {
    // 无论成败都关掉 loading，否则 v-loading 遮罩卡死页面
    loading.value = false;
  }
}

/* 打开详情抽屉：先拉完整记录（列表行字段是裁剪过的，不含 events / extractPrompt）。 */
async function openDetail(row) {
  // 单条请求失败也要给用户提示，不静默
  try {
    // id 可能含特殊字符，encodeURIComponent 防止破坏 URL 路径
    const resp = await fetch(`${API}/extract/${encodeURIComponent(row.id)}`).then(r => r.json());
    // 业务成功：把完整记录塞进抽屉
    if (resp.ok) {
      // 先赋值再开抽屉，避免抽屉渲染时 detail 还是 null 导致的空白闪动
      detail.value = resp.entry;
      // 置 true → el-drawer 的 v-model 双向绑定触发滑出动画
      detailVisible.value = true;
    // 业务失败：记录可能已被清理
    } else {
      // 记录被清理等业务性失败：warning 而非 error，属于可预期的场景
      ElMessage.warning(resp.error || '未找到该记录');
    }
  // 网络异常：抽屉保持关闭
  } catch (e) {
    // 网络失败：抽屉不打开，用户可重试
    ElMessage.error('详情失败：' + e.message);
  }
}

/* 重置筛选并立即重查，让表格回到默认视图。 */
function resetFilter() {
  // reactive 对象的属性逐个清空 → v-model 绑定的控件自动回显为空
  // 清主题筛选
  filter.topicId = '';
  // 清状态筛选
  filter.status = '';
  // 清文档关键字
  filter.keyword = '';
  // 复用 load()：条件清空后等同于查全部
  load();
}

/* 日志中心内同页签切换。 */
// 切到"提问时间"页，router.push 让左侧导航高亮跟着变
function goQa() { router.push('/logs/qa'); }

/* 跳主题新开页签，别把用户从日志里带走。 */
function goTopic(topicId) {
  // 编码后拼路径，主题 id 里的特殊字符不会拼坏 URL
  openTab('/topic/' + encodeURIComponent(topicId));
}

/* 实体 / 关系数 → 主题洞察页对应 tab（entities / relations），新开页签。 */
function openDocInsight(row, tab) {
  // 没有主题归属就无从跳洞察页，提示一句后返回
  if (!row.topicId) { ElMessage.warning('该记录没有主题归属，无法跳转'); return; }
  // tab 由调用点传 entities / relations 决定落在哪个面板
  openTab('/topic/' + encodeURIComponent(row.topicId) + '/insights?tab=' + tab);
}

/* 块数 → 文档详情页（row.id 即 topic_file 主键），新开页签。 */
function openDocDetail(row) {
  // row.id 是 topic_file 主键，直接拼文档详情路由
  openTab('/doc/' + encodeURIComponent(row.id));
}

/* 操作列"提示词"按钮：拉详情接口，弹窗展示当初抽取用的提示词快照。 */
// 提示词弹窗显隐
const promptVisible = ref(false);
// 弹窗标题里的文档名
const promptDoc = ref('');
// 弹窗正文：提示词快照全文
const promptText = ref('');
// 操作列"提示词"按钮的点击处理：取到快照再决定是否弹窗
async function openPrompt(row) {
  // 请求失败要提示，否则点了按钮像没反应
  try {
    // 复用详情接口取 extractPrompt，避免为提示词再开一个后端接口
    const resp = await fetch(`${API}/extract/${encodeURIComponent(row.id)}`).then(r => r.json());
    // 三个条件都满足才有内容可弹
    if (resp.ok && resp.entry && resp.entry.extractPrompt) {
      // 标题优先用后端文件名，其次列表行，最后退回 id
      promptDoc.value = resp.entry.filename || row.filename || row.id;
      // 正文就是这个文件当初用的提示词快照
      promptText.value = resp.entry.extractPrompt;
      // 内容就绪后开弹窗，避免空白闪一下
      promptVisible.value = true;
    // 后端有记录但没存提示词（老数据）走这里
    } else {
      // 老记录没存快照时只提示，不弹空窗
      ElMessage.warning('该记录没有提示词快照');
    }
  // 网络异常
  } catch (e) {
    // 读取失败提示具体原因，用户可重试
    ElMessage.error('读取提示词失败：' + e.message);
  }
}

/* ---------- 展示辅助：纯函数，不碰响应式状态，方便复用与测试 ---------- */

/* 状态 → el-tag 的 type 颜色映射：完成绿 / 失败红 / 进行中黄 / 排队灰。 */
function statusType(s) {
  // 查表法：新增状态未映射时返回空串（默认色），不会渲染报错
  return { extracted: 'success', failed: 'danger', processing: 'warning', pending: 'info' }[s] || '';
}
/* 进度条颜色：失败 → exception 红条，完成 → success 绿条，其余默认蓝。 */
function progStatus(row) {
  // 失败的抽取画红条，一眼能看出异常
  if (row.status === 'failed') return 'exception';
  // 抽取完成画绿条，表示这条已走到 100%
  if (row.status === 'extracted') return 'success';
  // 其余状态返回空串，用 el-progress 默认色
  return '';
}
/* 耗时超过 2 分钟标红（.slow 样式），帮用户一眼定位慢抽取。 */
function durClass(ms) {
  // 数字分隔符 120_000 等价 120000，纯可读性写法
  // 超过两分钟返回 slow 类名，模板据此把耗时染红
  return ms > 120_000 ? 'slow' : '';
}

/* 挂载后拉一次下拉候选 + 列表；两者并行（不 await），互不阻塞。 */
onMounted(() => {
  // onMounted 只在客户端执行，可安全发请求；失败各自内部兜底
  // 先拉主题下拉，慢一点不影响表格出数
  loadTopics();
  // 主表立即发起，首屏尽快有内容
  load();
});
</script>

<style scoped>
.lx-page { padding: 14px 20px 24px; height: 100%; overflow: auto; box-sizing: border-box; }

.lx-bar { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; }
.lx-title { font-size: 18px; font-weight: 700; color: #0f1a2a; }
.lx-hint { font-size: 12.5px; color: #7b8899; }

.lx-filter {
  background: rgba(255, 255, 255, 0.72);
  padding: 10px 14px; border-radius: 10px; margin-bottom: 12px;
  border: 1px solid rgba(255, 255, 255, 0.9);
}
.lx-table-wrap {
  background: rgba(255, 255, 255, 0.82);
  border-radius: 12px;
  border: 1px solid rgba(255, 255, 255, 0.9);
  padding: 6px;
}

/* 进度格：条 + 文字两行，避免数字被条挤掉 */
.prog-cell { display: flex; flex-direction: column; gap: 3px; }
.prog-text { font-size: 11.5px; color: #64748b; }
.prog-text em { font-style: normal; color: #94a3b8; }

.dim { color: #cbd5e1; }
.slow { color: #dc2626; font-weight: 600; }
.mono { font-family: ui-monospace, Consolas, monospace; font-size: 12px; }

/* ---------- 详情抽屉 ---------- */
.lx-detail h4 { margin: 16px 0 8px; font-size: 13px; color: #475569; }
.ev-line { display: flex; align-items: center; gap: 8px; font-size: 13px; color: #334155; }
.lx-pre {
  background: #1e293b; color: #e2e8f0; padding: 12px;
  border-radius: 6px; font-size: 12px; line-height: 1.6;
  white-space: pre-wrap; word-break: break-word;
  max-height: 420px; overflow: auto;
}
</style>