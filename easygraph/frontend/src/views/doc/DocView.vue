<!--
  DocView.vue —— EasyGraph 文档管理页（ES 检索 + 详情）
  ------------------------------------------------------------
  路由：/doc
  行为：
    - 列所有 topic_file 记录（默认 list，可切到 search 结果）
    - 过滤：主题 / 状态 / 文件编号（share_key）
    - ES 多字段全文检索（文件名 / 实体标签 / 文件内容）
    - 复选框批量操作（删除）
    - 详情弹窗：主题 / 子主题 / 阶段 / 进度 / 事件流 / 跨主题共享列表
    - 软删（不真删，MinIO 里的本体不动）

  数据来源：
    - GET    /api/docs?topicId=&status=&shareKey=     列文档
    - GET    /api/docs/search?q=&topicId=&shareKey=    ES 多字段检索
    - GET    /api/docs/{id}/info                       单文档详情（含 track / references）
    - DELETE /api/docs/{id}                           软删
    - /api/topics                                      主题列表（filter 下拉）
-->
<template>
  <div class="doc-page">
    <!-- 顶部 -->
    <div class="docbar">
      <el-button size="small" @click="goBack">‹ 返回</el-button>
      <span class="title">📁 文档管理</span>
      <span class="hint">查看每个文档的所属、抽取进度、被哪些主题共享</span>
      <span class="spacer"></span>
      <!-- 来源徽章（已废弃：用户最新要求取消检索按钮，改"边输入边筛"后不再区分 mysql/es） -->
<!-- <span class="source-badge" :class="'src-' + lastSource">{{ lastSourceLabel }}</span> -->
      <el-button size="default" type="primary" plain @click="openUpload">＋ 新增文档</el-button>
      <el-button size="small" @click="goPipeline">⚙️ 管线监控</el-button>
      <!-- 解析能力矩阵：看当前部署到底支持哪些格式、这些格式走哪条解析链路 -->
      <el-button size="small" @click="goParserCapability">🧩 解析能力</el-button>
      <el-button size="small" type="primary" @click="refresh">🔄 刷新</el-button>
    </div>

    <!-- 抽取管线进度（上传后自动展示；壳侧管线的可视化入口） -->
    <div v-if="showPipeline && uploadRunId" class="pipeline-wrap">
      <PipelineSteps :run-id="uploadRunId" kind="extract" />
    </div>

    <!-- 搜索 + 过滤器（合并到一行，节省一屏） -->
    <div class="filter-bar">
      <!-- ES 检索框：宽度固定 280（用户要求"留点给其他内容"） -->
      <!-- 输入框边输入边筛选（debounce 300ms；用户最新要求"取消检索按钮，输入词边输入边筛选"） -->
      <el-input v-model="q" placeholder="按文件名 / 内容 / 标签筛选（边输入边筛）" clearable size="small"
                style="width: 300px" />
      <el-select v-model="filterTopic" placeholder="全部主题" clearable size="small" style="width: 150px">
        <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title" />
      </el-select>
      <!-- 子主题筛选（用户要求："增加一个筛选字主题的"） -->
      <el-select v-model="filterSubTopic" placeholder="全部子主题" clearable size="small" style="width: 150px" :disabled="!subs.length">
        <el-option v-for="s in subs" :key="s.id" :value="s.id" :label="s.name" />
      </el-select>
      <el-select v-model="filterStatus" placeholder="全部状态" clearable size="small" style="width: 110px">
        <el-option label="待处理" value="pending" />
        <el-option label="处理中" value="processing" />
        <el-option label="已抽取" value="extracted" />
        <el-option label="失败" value="failed" />
      </el-select>
      <span class="sort-label">排序</span>
      <el-select v-model="sortBy" size="small" style="width: 150px" @change="applySort">
        <el-option label="按更新时间（新→旧）" value="time_desc" />
        <el-option label="按更新时间（旧→新）" value="time_asc" />
        <el-option label="按文件名（A→Z）" value="name_asc" />
        <el-option label="按主题" value="topic" />
        <el-option label="按状态" value="status" />
      </el-select>
      <el-button size="small" type="danger" plain :disabled="!selected.length" @click="batchDelete">
        🗑 删除（{{ selected.length }}）
      </el-button>
    </div>

    <!-- 文档表：共享组件 DocTable（el-table + el-pagination） -->
    <div v-if="loading" class="empty">加载中…</div>
    <div v-else-if="docs.length === 0" class="empty">
      <div class="empty-icon">📄</div>
      <div class="empty-text">暂无文档</div>
      <div class="empty-hint">去某个主题页上传文件，文档会出现在这里。</div>
    </div>
    <DocTable
      v-else
      :rows="sortedDocs"
      :total="total"
      :page="page"
      :page-size="pageSize"
      :page-sizes="pageSizeOptions"
      :row-offset="(page - 1) * pageSize"
      selectable
      :selected="selected"
      :reextracting-ids="[...reextractingIds]"
      @update:page="v => { page = v; loadList(); }"
      @update:pageSize="v => { pageSize = v; page = 1; loadList(); }"
      @open-doc="openDetail"
      @open-info="openInfo"
      @download="downloadOne"
      @reextract="reextractOne"
      @delete="delOne"
      @open-topic="goTopic"
      @open-sub="goSub"
      @open-template="goTemplate"
      @toggle-one="toggleOne"
    />

    <!-- 单文档"概览"弹窗：抽成共享组件 DocInfoDialog（文档管理页 / 洞察页共用同一份美术） -->
    <DocInfoDialog v-model="infoDialogOpen" :doc-id="infoDocId" />

    <!--
      解析预览与人工订正弹窗（F4）
      ------------------------------------------------------------
      上传文件后先调 /api/docs/preview（只转换、不抽取），把转换后的 Markdown
      给教师看并允许订正；确认后才真正调 /api/docs/upload（带 markdownOverride）。
    -->
    <DocPreviewDialog
      v-model:visible="previewOpen"
      :markdown="previewMarkdown"
      :reports="previewReports"
      :loading="previewLoading"
      :error="previewError"
      @confirm="onPreviewConfirm"
      @cancel="onPreviewCancel"
    />

    <!-- 上传文档弹窗（用户要求："应该加个新增文档按钮"） -->
    <el-dialog v-model="uploadOpen" title="新增文档" width="540px" :close-on-click-modal="false">
      <div class="upload-form">
        <div class="up-row">
          <label class="up-lbl">主题</label>
          <el-select v-model="uploadTopic" placeholder="选择主题" filterable style="width: 320px">
            <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title" />
          </el-select>
        </div>
        <div class="up-row">
          <label class="up-lbl">子主题</label>
          <!--
            默认值 = 该主题的系统子主题「其他」（用户需求："子主题默认是其他，除非他修改"）。
            不给 clearable：清空就等于"没有子主题"，而后端会把它重新落到「其他」，
            让用户以为自己清掉了其实没清掉 —— 不如不给这个选项。
          -->
          <el-select v-model="uploadSubTopic" placeholder="选择子主题" filterable style="width: 320px" :disabled="!uploadTopic || !uploadSubs.length">
            <el-option v-for="s in uploadSubs" :key="s.id" :value="s.id" :label="s.name">
              <span>{{ s.name }}</span>
              <span v-if="s.isSystem" class="up-sub-tag">默认</span>
            </el-option>
          </el-select>
          <el-button size="small" :loading="uploadSuggestLoading" :disabled="!uploadTopic || !uploadFile" @click="aiSuggestSubTopic">
            ✨ AI 辅助定子主题
          </el-button>
        </div>
        <!-- 拖拽上传区 -->
        <div class="up-drop" @click="$refs.fileInput.click()" @drop="onDrop" @dragover="onDragOver">
          <!-- accept 绑后端白名单：文件选择器直接过滤掉不支持的格式 -->
          <input ref="fileInput" type="file" style="display:none" :accept="supportedFormatsAccept" @change="onFileChange" />
          <div v-if="!uploadFile" class="up-empty">
            <div class="up-icon">📤</div>
            <div class="up-tip">拖拽文件到此处 或 点击选择</div>
            <!-- 支持范围读自后端（=LightRAG 实际解析能力），不再写死一份清单 -->
            <div class="up-sub">支持 {{ supportedFormatsText }}</div>
          </div>
          <div v-else class="up-file">
            <div class="up-file-name">{{ uploadFile.name }}</div>
            <div class="up-file-size">{{ Math.round(uploadFile.size / 1024) }} KB</div>
            <el-button size="small" link @click.stop="uploadFile = null">重新选择</el-button>
          </div>
        </div>
        <!-- AI 推荐提示 -->
        <div v-if="uploadHint" class="up-hint">{{ uploadHint }}</div>
        <!--
          上传失败的诊断包（F7）
          ------------------------------------------------------------
          后端在响应里带 diagnostic 字段（结构化：reason/codes/message/hint），
          这里把它渲染成"原因 + 怎么改"两块，用户不用猜到底哪里出了问题。
          没有 diagnostic 时不显示这一块（普通错误走上面的 uploadHint）。
        -->
        <div v-if="uploadDiagnostic" class="up-diag">
          <div class="up-diag-title">
            <span class="up-diag-code">{{ uploadDiagnostic.reason || 'UNKNOWN' }}</span>
            <span class="up-diag-msg">{{ uploadDiagnostic.message }}</span>
          </div>
          <div v-if="uploadDiagnostic.hint" class="up-diag-hint">💡 {{ uploadDiagnostic.hint }}</div>
          <!-- 原因码列表：多个码说明不止一个问题 -->
          <div v-if="(uploadDiagnostic.codes || []).length > 1" class="up-diag-codes">
            全部原因码：{{ uploadDiagnostic.codes.join(' / ') }}
          </div>
        </div>
      </div>
      <template #footer>
        <el-button size="small" @click="uploadOpen = false">取消</el-button>
        <el-button size="small" type="primary" :loading="uploadSubmitting" @click="confirmUpload">开始上传</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
// Vue 响应式核心：ref 存单个可变状态、computed 派生排序结果、onMounted 首屏加载、watch 监听筛选变化
import { ref, computed, onMounted, watch } from 'vue';
// 路由：useRouter 做编程式跳转（返回首页 / 管线监控），useRoute 读取 URL 上带过来的筛选参数
import { useRouter, useRoute } from 'vue-router';
// Element Plus 消息组件（取代原生 confirm/alert）
import { ElMessage, ElMessageBox } from 'element-plus';
// 主题 / 子主题接口：主题下拉、子主题下拉、上传弹窗的子主题列表都从这两个方法取数
import { listTopics, listSubTopics } from '../../composables/useTopics.js';
// 共享"概览"弹窗组件（文档管理页 / 洞察页共用同一份美术与逻辑）
import DocInfoDialog from '../../components/doc/DocInfoDialog.vue';
// F4：解析预览与人工订正弹窗（跨页面复用件，放在 components/doc/）
import DocPreviewDialog from '../../components/doc/DocPreviewDialog.vue';
// 共享文档表格（el-table + el-pagination，洞察页文档 tab 也用它）
import DocTable from '../../components/doc/DocTable.vue';
// 抽取管线进度组件：上传成功后按 runId 轮询阶段，把"解析 → 抽取 → 入图"的进度画出来
import PipelineSteps from '../../components/pipeline/PipelineSteps.vue';
// 公共展示工具（新开页签；表格内的格式化已下沉到 DocTable）
import { openTab } from '../../utils/format.js';

// 路由器实例：返回首页、跳管线监控等编程式导航都走它（push 会压入 history 栈，可后退）
const router = useRouter();
// 当前路由对象：首屏从 query 里取 topicId / subTopicId / upload，实现"从主题页带着上下文跳过来"
const route = useRoute();
// 列表加载中标记：为 true 时模板只显示"加载中…"，避免首屏先闪一下"暂无文档"造成误解
const loading = ref(true);
// 主题下拉的候选集（/api/topics 的结果），筛选条与上传弹窗共用同一份
const topics = ref([]);
// 当前主题下的子主题（filter 下拉用）
const subs = ref([]);

// 搜索框关键词：输入即触发筛选（watch 里做 300ms 防抖），清空则回到全量列表
const q = ref('');
// 主题筛选值：空串 = 不按主题过滤（下拉 clearable 清空后就是空串）
const filterTopic = ref('');
// 子主题筛选值：空串 = 不按子主题过滤；未选主题时下拉整体禁用
const filterSubTopic = ref('');
// 状态筛选值：pending / processing / extracted / failed 之一，空串 = 全部状态
const filterStatus = ref('');
// mysql / elasticsearch
const lastSource = ref('mysql');
// 给徽章用：列表 / ES 检索
const lastSourceLabel = ref('列表');

// 分页状态（用户要求："一页 20 个文档，加页面跳转、下一页"）
const page = ref(1);
// 每页条数：与 page 一起作为请求参数发给后端；用户改它会触发回到第 1 页重拉
const pageSize = ref(10);
// 后端返回的总条数：交给 el-pagination 算总页数，不设置的话分页器只剩一页
const total = ref(0);
// 可选每页大小（用户要求：可选 20,30,40 等，每 10 一跳，上限 100）
const pageSizeOptions = [10, 20, 30, 40, 50, 60, 70, 80, 90, 100];

// 当前页的文档行数据：loadList / doSearch 写入，DocTable 拿它渲染表格
const docs = ref([]);
// 已勾选行的 id 数组：批量删除按钮的可用态（:disabled）与计数「删除（n）」都直接读它
const selected = ref([]);
// ：正在重抽取的文档 id 集合（行内按钮显示 loading 用）
const reextractingIds = ref(new Set());

// 排序方式：默认按更新时间倒序；只调整前端展示顺序，不会重新请求后端
const sortBy = ref('time_desc');
// 计算属性：根据 sortBy 对 docs 排序后的副本（不改原数组）
// computed 自带缓存：只有 docs 或 sortBy 变化时才重算，切换排序下拉即可立刻看到新顺序
const sortedDocs = computed(() => {
  // 先复制一份再排：数组原地 sort 会改动 docs.value，等于篡改了"原始数据"，容易被其它逻辑读到脏顺序
  const arr = docs.value.slice();
  // 状态优先级（排序里"按状态"按优先级排，未完成靠前）
  const statusRank = { processing: 0, pending: 1, extracted: 2, failed: 3 };
  // 文件名比较器：localeCompare 带 'zh' 让中文按拼音排，否则按码点排、看起来毫无规律
  const byName = (a, b) => String(a.filename || '').localeCompare(String(b.filename || ''), 'zh');
  // 主题比较器：主题标题缺失时退回 topicId，避免 undefined 参与比较导致顺序随机跳动
  const byTopic = (a, b) => String(a.topicTitle || a.topicId || '').localeCompare(String(b.topicTitle || b.topicId || ''), 'zh');
  // 时间比较器：后端给的是 ISO 时间字符串，字典序等价于时间先后，所以直接字符串比较
  const byTime = (a, b) => String(a.updatedAt || '').localeCompare(String(b.updatedAt || ''));
  // 旧→新
  // 注意下面这行的方向：升序用 -byTime(b, a) 实现（把参数对调再取负，等价于按时间正序）
  if (sortBy.value === 'time_asc')   arr.sort((a, b) => -byTime(b, a));
  // 按文件名 A→Z（中文按拼音）
  else if (sortBy.value === 'name_asc') arr.sort(byName);
  // 按主题名归堆，同主题的文档会挨在一起，便于核对归属
  else if (sortBy.value === 'topic')   arr.sort(byTopic);
  // 按状态：用优先级表把"处理中"顶到最前；未登记的状态值给 9，统一排到最后
  else if (sortBy.value === 'status')  arr.sort((a, b) => (statusRank[a.status] ?? 9) - (statusRank[b.status] ?? 9));
  // time_desc 默认
  // 兜底分支：任何未知排序值都按更新时间倒序，保证表格顺序永远可预期
  else                                   arr.sort(byTime);
  // 把排好序的新数组交给表格渲染（原 docs 保持不变，翻页/筛选数据不被污染）
  return arr;
});
// 占位函数：排序已由上面的 computed 自动完成，这里只承接排序下拉的 @change，暂无额外逻辑
function applySort() { }

// 概览弹窗（共享组件 DocInfoDialog 自己管加载；这里只管开关 + 当前文档 id）
const infoDialogOpen = ref(false);
// 当前要查看概览的文档 id：它一变，DocInfoDialog 内部的 watch 会重新拉 /api/docs/{id}/info
const infoDocId = ref('');

// 上传弹窗（用户要求："现在文档管理列表页，应该加个新增文档按钮"）
// v-model 控制 el-dialog 显隐；true 时弹窗挂载、false 时销毁
const uploadOpen = ref(false);

/*
 * 监听路由 ?upload=1 → 自动打开上传弹窗
 * 用户最新要求"从主题页跳转过来，要自动弹出上传文档框，且主题写好"
 * 配合下面的 onMounted 处理：
 *   - 解析 URL topicId / subTopicId
 *   - 触发上传主题 → 字段同步 → 打开 uploadOpen
 */
// 标记 URL 里的 ?upload=1 是否已经处理过，防止重复触发弹窗（避免第二次加载又弹一遍）
const uploadOpenTriggered = ref(false);
// 待上传的文件对象（input/drag 后设置）
const uploadFile = ref(null);
// 预选主题
const uploadTopic = ref('');
// 预选子主题
const uploadSubTopic = ref('');
// 当前主题的子主题列表
const uploadSubs = ref([]);
// LLM 推荐的子主题 id
const uploadSuggest = ref('');
// AI 推荐说明
const uploadHint = ref('');
// "AI 辅助定子主题"按钮的 loading：true 时按钮转圈并禁止连点，防止一次点击触发多次 LLM 调用
const uploadSuggestLoading = ref(false);
// "开始上传"按钮的 loading：true 时按钮转圈，防止双击造成同一文件被重复入队两次
const uploadSubmitting = ref(false);
// 上传失败时的结构化诊断包（F7）：{reason, codes, message, hint}
// 后端在失败响应里带 diagnostic 字段；没有它说明失败不是上游拒绝（磁盘满等），
// 那时只显示 uploadHint 就够了。
const uploadDiagnostic = ref(null);

// ===== F4：解析预览与人工订正 =====
// 预览弹窗开关
const previewOpen = ref(false);
// 预览请求进行中（弹窗内显示"正在解析预览…"并禁用按钮）
const previewLoading = ref(false);
// 预览返回的 Markdown（弹窗左侧预览 / 右侧编辑的初值）
const previewMarkdown = ref('');
// 预览返回的两道闸门报告：{ admission, fidelity, metrics, engine }
const previewReports = ref(null);
// 预览失败原因（红条展示；**不阻断上传** —— 预览只是可选的辅助步骤）
const previewError = ref('');
// 教师在弹窗里确认入库时带回来的订正稿（随后随 upload 提交为 markdownOverride）
const confirmedMarkdown = ref('');
// 上传时是否带上订正稿（false = 走原件直传路径）
const useConfirmedMarkdown = ref(false);

// 受支持的后缀白名单（带前导点，如 ['.docx', '.pdf']）
//
// 这份清单**不写死在前端**：后端从 LightRAG 的 /documents/supported_file_types
// 取实际解析能力（受装了哪些解析引擎、什么 LIGHTRAG_PARSER 路由影响），
// 前端只负责展示与预检。以前这里硬编码 '.docx/.pdf/.md/.txt'，
// 装了 docling 之后界面还在说"暂不支持"，就是这个漂移。
//
// 取不到时用 null 表示"还不知道"，此时不做后缀预检（让后端裁决），
// 而不是用一份可能过期的本地清单把合法的文件挡在门外。
const supportedExtensions = ref(null);

/**
 * 支持格式的展示文案。
 * 白名单还没拉到时显示一句中性提示。
 * 注意：这里**不能**再写一份本地兜底清单（如 '.pdf / .docx / .md / .txt'）——
 * 那正是本次改动要消灭的那份"可能过期的清单"：装了解析引擎后界面仍在说旧格式，
 * 用户会以为不支持而放弃。拿不到就说"以后端为准"，让后端裁决。
 */
const supportedFormatsText = computed(() => {
  if (!supportedExtensions.value || !supportedExtensions.value.length) {
    return '范围以后端为准';
  }
  return supportedExtensions.value.join(' / ');
});

/**
 * 文件选择器的 accept 属性值。
 * 白名单未拉到时不设 accept（不过滤），让后端裁决。
 */
const supportedFormatsAccept = computed(() => {
  if (!supportedExtensions.value || !supportedExtensions.value.length) return '';
  return supportedExtensions.value.join(',');
});

/**
 * 拉取后端的白名单。
 * @returns {Promise<void>} 无返回值，失败时保持 null（跳过前端预检）
 */
async function loadSupportedExtensions() {
  try {
    const r = await fetch('/api/docs/supported-formats');
    const j = await r.json();
    // 后端返回 {ok, extensions:[...], engines:{...}}
    if (j && j.ok && Array.isArray(j.extensions) && j.extensions.length) {
      // 统一小写并保留后端给的顺序
      supportedExtensions.value = j.extensions.map((e) => String(e).toLowerCase());
    }
  } catch (_) {
    // 拉取失败：保持 null，预检跳过（后端仍会校验）
  }
}

// 管线进度（上传后展示抽取阶段）
// 后端 /api/upload 返回 runIds，这里取第一个展示。
// 一次上传多个文件时会在日志中心 · 管线监控看到全部（/logs/pipeline）。
const uploadRunId = ref('');
// 是否展示页面顶部的管线进度条：上传成功拿到 runId 后置 true，PipelineSteps 会按它轮询阶段
const showPipeline = ref(false);

// 编程式导航回首页（vue-router：push 进 history 栈，可后退）
function goBack() { router.push('/'); }

/** 跳到日志中心 · 管线监控（运维视角：队列积压 + 全部任务进度）。 */
function goPipeline() { router.push('/logs/pipeline'); }

/**
 * 跳到解析能力矩阵页（当前部署实际支持哪些后缀、各走哪条解析链路）。
 * 新开页签：它是"查资料"的页面，不该把当前正在筛选的文档列表冲掉。
 */
function goParserCapability() { openTab('/parser/capability'); }

// 打开文档详情页（新页签；用户要求"点击某个文件，可以跳转到详情"）
// tab 可选：点击实体/关系/段落数字时带对应页签（DocDetailView ?tab= 约定）
function openDetail(d, tab) {
  // 入参来自 DocTable 的行数据；id 缺失说明数据不完整，直接忽略防脏跳转
  if (!d || !d.id) return;
  // encodeURIComponent 编码 id 后拼路径 —— id 若含特殊字符不编码会破坏 URL 路由匹配
  openTab('/doc/' + encodeURIComponent(d.id) + (tab ? '?tab=' + tab : ''));
}

// 点"主题"按钮 → 进入该主题页（用户最新要求："主题、子主题的值做成按钮，可跳转到那个主题的页"）
function goTopic(d) {
  // 无主题归属的行（历史脏数据）防呆
  if (!d || !d.topicId) return;
  // 新开页签进主题详情页；id 编码后再拼，防止特殊字符把路由打断
  openTab('/topic/' + encodeURIComponent(d.topicId));
}
// 点"子主题"按钮 → 直接进入该子图（subTopicLabel = 子主题的图谱标识）
function goSub(d) {
  // 没有主题归属就无从定位子图，直接放弃
  if (!d || !d.topicId) return;
  // 只有拿到子图标识才可能打开对应子图
  if (d.subTopicLabel) {
    // 有子图标识 → 打开图谱页，topicId 作为 query 带过去（图谱页用它回源主题）
    openTab('/graph/' + encodeURIComponent(d.subTopicLabel) + '?topicId=' + encodeURIComponent(d.topicId));
  // 老数据可能没有子主题标识（NULL 归属），不能拼出 /graph/undefined 这种坏路由
  } else {
    // 没有子主题（NULL 归属）→ 退而求其次进主题页
    openTab('/topic/' + encodeURIComponent(d.topicId));
  }
}

// 点"模板"列的徽章 → 跳到该主题的抽取模板页（主题设置抽屉的"抽取提示词"tab）
// 用户要求："文档记录里面，增加一个模板列，点击值可跳转到抽取模板页"
function goTemplate(d) {
  // 模板归属在主题上，没有 topicId 就没法定位到具体提示词
  if (!d || !d.topicId) return;
  // ?settings=prompt 是 TopicView 的约定 query：路由后自动打开设置抽屉并定位 prompt tab
  openTab('/topic/' + encodeURIComponent(d.topicId) + '?settings=prompt');
}

// 拉主题列表（filter 主题下拉的数据源）；listTopics 来自 composable，失败给空数组兜底
async function loadTopics() {
  // try 包住网络请求：composable 内部抛错时不要冒泡打断首屏流程
  try {
    // 请求主题列表；await 让后面读 r 时数据已经回来
    const r = await listTopics();
    // || [] 防后端返回 null 时 v-for 报错
    topics.value = (r && r.topics) || [];
  // 主题下拉拿不到只是筛选项缺失，不该阻塞整页
  } catch (_) { topics.value = []; }
}

/**
 * 加载某主题的子主题列表（filter 子主题下拉）。
 * 用户要求："文档管理列表页增加一个筛选字主题的"。
 */
async function loadSubs() {
  // 先清空旧子主题：换主题时不能残留上一个主题的选项，否则会筛出空结果
  subs.value = [];
  // 同时清空已选子主题：旧值在新主题下根本不存在，留着会让请求带上无效 subTopicId
  filterSubTopic.value = '';
  // 还没选主题就没必要发请求（下拉此时也是 disabled 状态）
  if (!filterTopic.value) return;
  // 网络异常只降级成空下拉，不影响主列表加载
  try {
    // 按当前主题 id 拉子主题；await 等接口返回
    const r = await listSubTopics(filterTopic.value);
    // sub_topics 可能缺失，兜底成空数组以免下游 map / v-for 崩
    subs.value = (r && r.sub_topics) || [];
  // 接口失败时保持空列表，页面仍可继续按主题筛选
  } catch (_) { subs.value = []; }
}

/*
 * loadList —— 文档列表的主数据源（列表态）。
 * 业务位置：首屏、翻页、改每页条数、改任一筛选条件、增删文档之后，都会走这里重新取数。
 * 与 doSearch 的分工：本函数打的是 /api/docs（按 topic/子主题/状态/文件编号过滤 + 分页），
 * 检索词 q 在这里只当"文件编号（shareKey）"精确过滤用，真正的全文检索在 doSearch 里。
 */
async function loadList() {
  // v-if="loading" 切到骨架文案；finally 里必须复位，否则失败后永远"加载中"
  loading.value = true;
  // 记录数据来自 MySQL 列表接口（供页面上的来源徽章区分"列表"还是"ES 检索"）
  lastSource.value = 'mysql';
  // 徽章文案同步为"列表"
  lastSourceLabel.value = '列表';
  // 网络请求整体包 try：任何异常都要走到 finally 复位 loading
  try {
    // URLSearchParams 拼查询串：自动做 URL 编码（中文筛选词不会坏 URL），避免手拼字符串
    const params = new URLSearchParams();
    // 空值不 set：后端把空串当无过滤，但显式不传更干净
    if (filterTopic.value) params.set('topicId', filterTopic.value);
    // 子主题过滤：只有选中了具体子主题才带，空串会让后端把它当成"筛 NULL 归属"
    if (filterSubTopic.value) params.set('subTopicId', filterSubTopic.value);
    // 状态过滤：待处理/处理中/已抽取/失败，用于快速捞卡住的任务
    if (filterStatus.value) params.set('status', filterStatus.value);
    // 文件编号搜索
    if (q.value && q.value.trim()) params.set('shareKey', q.value.trim());
    // 分页参数必须是字符串（URLSearchParams 只收字符串）
    params.set('page', String(page.value));
    // 每页条数同样是字符串，后端据此切片
    params.set('pageSize', String(pageSize.value));
    // fetch 是两步式：第一步拿到 Response（网络层错误才 reject，HTTP 500 不会！），
    // 第二步 .json() 解析 body —— 所以服务端报错要靠下面 j 字段判断而不是靠 try
    const r = await fetch('/api/docs?' + params.toString());
    // 解析响应体：真正的业务数据（files / total / page）都在这层
    const j = await r.json();
    // || [] 兜底：后端异常返回 {files:null} 时，docs.value 是数组模板才能 v-for
    docs.value = (j && j.files) || [];
    // el-pagination 总条数
    total.value = j.total || 0;
    // 后端可能是权威（如越界被拉回末页），以前端为准回填
    page.value = j.page || page.value;
    // 每页条数同理回填：后端可能按上限裁剪，前端要跟它保持一致否则页码算错
    pageSize.value = j.pageSize || pageSize.value;
    // 换页/换筛选后清空勾选（旧勾选的行可能已不在当前页）
    selected.value = [];
  // 网络层异常（断网/后端宕机）才进这里；HTTP 4xx/5xx 不会抛
  } catch (e) {
    // 控制台留痕便于排查，避免只看到空白列表无从下手
    console.error('[DocView] loadList failed:', e);
    // 失败给空列表，页面显示"暂无文档"而不是卡死
    docs.value = [];
  // finally 保证成功与失败两条路径都会复位 loading
  } finally {
    // 无论成败都复位 loading，成功/失败路径都要走
    loading.value = false;
  }
}

/*
 * doSearch —— ES 全文检索（检索态）。
 * 业务位置：目前搜索框改成了"边输入边筛"，走的是 loadList（文件编号精确过滤）；
 * 本函数保留完整的 ES 检索能力（文件名 / 实体标签 / 文件内容多字段命中），供需要全文命中时调用。
 * 与 loadList 的差别：结果一次返回、不分页，命中后 total 直接取数组长度。
 */
async function doSearch() {
  // 关键词为空说明用户想看全量，不该去调 ES（空 query 会命中全库、拖慢响应）
  if (!q.value || !q.value.trim()) {
    // 搜索框为空 → 回退到列表
    return loadList();
  }
  // 检索也走同一个 loading，模板的"加载中…"对两种数据源一视同仁
  loading.value = true;
  // 标记来源为 ES，便于排障时确认数据到底出自哪个接口
  lastSource.value = 'elasticsearch';
  // 徽章文案切成"ES 检索"
  lastSourceLabel.value = 'ES 检索';
  // 检索同样是异步网络请求，必须用 try 兜住异常
  try {
    // 组装 ES 检索参数：q 是检索词，其余是可叠加的过滤条件
    const params = new URLSearchParams({ q: q.value.trim() });
    // 主题/状态筛选有值才传（空串传给后端会干扰 ES query 构建）
    if (filterTopic.value) params.set('topicId', filterTopic.value);
    // 状态过滤同上：只有选了状态才把条件叠加进 ES 查询
    if (filterStatus.value) params.set('status', filterStatus.value);
    // ES 检索不分页，一次最多取 100 条
    params.set('limit', '100');
    // 发起 ES 检索请求；await 挂起等待后端转发 Elasticsearch 查询
    const r = await fetch('/api/docs/search?' + params.toString());
    // 解析命中结果：ES 的 hits 数组在 body 里，不在 HTTP 状态码里
    const j = await r.json();
    // ES 命中列表放 docs；|| [] 兜底防止后端异常时 v-for 报错
    docs.value = (j && j.hits) || [];
    // ES 一次性返回，总数 = 当前条数
    total.value = docs.value.length;
    // 检索结果换了一批，旧勾选必须清空
    selected.value = [];
  // 检索失败（ES 未启动 / 网络断）只降级成空结果，不抛到页面上
  } catch (e) {
    // 控制台留痕，方便区分"真没命中"和"ES 不可用"
    console.error('[DocView] search failed:', e);
    // 失败时清空列表，避免展示上一次的旧命中造成误判
    docs.value = [];
  // 无论成功失败都要把 loading 放掉
  } finally {
    // 复位加载态，否则整页一直停在"加载中…"
    loading.value = false;
  }
}

// 监听筛选变化（用户要求：切换主题/子主题/状态自动重拉）
watch(filterTopic, () => { loadSubs(); page.value = 1; loadList(); });
// 换子主题：页码回 1，否则第 5 页配新条件大概率越界返回空
watch(filterSubTopic, () => { page.value = 1; loadList(); });
// 换状态：同样回第 1 页再重拉，保证用户看到的是新条件下的首页数据
watch(filterStatus, () => { page.value = 1; loadList(); });

// 搜索框边输入边筛选（debounce 300ms；用户最新要求"取消检索按钮，输入词边输入边筛选，清空也跳"）
// 定时器句柄放在组件作用域：每次输入都要能 cancel 上一次，否则连打 5 个字会发 5 次请求
let _searchTimer = null;
// watch 监听输入词：不立即请求，先攒够 300ms 不输入再发，减少无效查询
watch(q, () => {
  // 有未执行的定时器先清掉，只保留最后一次输入对应的那次请求
  if (_searchTimer) clearTimeout(_searchTimer);
  // 300ms 后才真正触发，这就是防抖（debounce）的核心
  _searchTimer = setTimeout(() => {
    // 关键词变了，旧页码已无意义，回到第 1 页
    page.value = 1;
    // 空 q → loadList 走 mysql 全表（满足"清空自动跳"）
    loadList();
  // 300ms 的防抖窗口到此结束，期间若又有输入会被上面的 clearTimeout 取消
  }, 300);
});

// 顶部"刷新"按钮：不重置筛选与页码，只按当前条件重新取一次数据
function refresh() { loadList(); }

/*
 * openUpload —— 打开上传弹窗
 * 用户最新要求"如果从文档管理页点击上传文档，里面的主题，子主题应该默认写上当前筛选情况"
 *   - 优先使用外部传参 uploadTopic / uploadSubTopic（从 URL 或父组件预设）
 *   - 否则用筛选条上当前选的主题
 *   - 同时拉子主题列表（保证下拉显示对应子主题）
 *
 * 子主题默认值（用户需求："文档上传后，用户选主题后，子主题默认是其他，除非他修改"）：
 *   没给预设值时落到该主题的系统子主题「其他」。用户可以直接改，也可以点 AI 辅助改。
 */
async function openUpload() {
  // 先把弹窗打开：即使后面拉子主题失败，用户也看得见表单，可以自己重试
  uploadOpen.value = true;
  // 清空上一次选的文件，避免用户以为选了新文件、实际传的仍是旧文件
  uploadFile.value = null;
  // 优先用预设（来自 URL 参数），其次用筛选条
  uploadTopic.value = presetUploadTopic.value || filterTopic.value || '';
  // 子主题预设同样从 URL 带过来；没带就留空，等子主题列表回来再落到「其他」
  uploadSubTopic.value = presetUploadSubTopic.value || '';
  // 清掉上一次的 AI 推荐结论，防止新文档沿用旧推荐被误归属
  uploadSuggest.value = '';
  // 清掉上一次的提示文案（成功/失败提示都不该跨次残留）
  uploadHint.value = '';
  // 清掉上一次的失败诊断包（F7）：新一次上传不该看到旧文件的诊断
  uploadDiagnostic.value = null;
  // 拉子主题列表
  uploadSubs.value = [];
  // 只有已知主题才值得拉子主题（无主题时下拉本来就是 disabled）
  if (uploadTopic.value) {
    // 网络异常只让下拉空着，不阻断上传主流程
    try {
      // 按主题取子主题候选；await 等接口返回后再决定默认值
      const r = await listSubTopics(uploadTopic.value);
      // 兜底成空数组：后端返回 null 时直接给下拉赋值会报错
      uploadSubs.value = (r && r.sub_topics) || [];
      // 没有显式预设 → 默认「其他」
      if (!uploadSubTopic.value) uploadSubTopic.value = defaultSubTopicId();
    // 拉取失败就保留空下拉，用户仍可手动选或直接上传（后端会兜底归入「其他」）
    } catch (_) {}
  }
  // 一次性预设：用完即清，避免下次手动点上传还残留主题
  presetUploadTopic.value = '';
  // 子主题预设同样只生效一次，否则后续上传会被上次的跳转上下文误导
  presetUploadSubTopic.value = '';
}

/**
 * defaultSubTopicId —— 该主题的系统子主题「其他」的 id；没有则返空串。
 *
 * 判据用 isSystem 字段（后端 V11 起随 sub_topic 一起下发），不看名字：
 * 名字只是给人看的，逻辑识别必须靠字段，否则将来允许改名就失效了。
 */
function defaultSubTopicId() {
  // 在已拉到的子主题里找系统子主题（后端保证每个主题都有且仅有一个「其他」）
  const hit = uploadSubs.value.find(s => s && s.isSystem);
  // 找到就返回它的 id；找不到返回空串，让调用方走"不预设"的分支
  return hit ? hit.id : '';
}

// 从 URL 预填的上传主题/子主题（由 onMounted 解析）
const presetUploadTopic = ref('');
// 同上：URL 带过来的预选子主题 id，仅在本次自动弹窗时生效
const presetUploadSubTopic = ref('');

// 监听上传弹窗里的主题切换
// 作用：用户换主题后，旧子主题列表全部作废，必须重新拉一遍并回到「其他」默认值
watch(uploadTopic, async (nv) => {
  // 换主题即清掉 AI 推荐结论，否则会显示"建议归到 A 主题某子主题"这种跨主题的错提示
  uploadSuggest.value = '';
  // 清空子主题候选，避免下拉短暂展示上一个主题的子主题
  uploadSubs.value = [];
  // 清空已选子主题，防止提交时带上别的主题的 subTopicId
  uploadSubTopic.value = '';
  // 只有新主题非空才需要拉子主题
  if (nv) {
    // 请求失败只让下拉为空，不打断用户填表
    try {
      // 按新主题拉子主题；await 保证后面读到的 uploadSubs 是本次结果
      const r = await listSubTopics(nv);
      // 兜底空数组，防止 null 直接参与下拉渲染
      uploadSubs.value = (r && r.sub_topics) || [];
      // 换主题后同样默认「其他」
      uploadSubTopic.value = defaultSubTopicId();
    // 拉取失败保持空下拉，用户可手动重选主题再试
    } catch (_) {}
  }
});

// 拖拽上传支持（用户要求："弹窗可以上传文档，或者拖拽上传"）
function onDrop(e) {
  // 不阻止默认行为，浏览器会直接打开被拖文件而不是触发 drop 事件
  e.preventDefault();
  // dataTransfer.files 是 FileList；取第一个（本上传区限单文件）
  const f = e.dataTransfer.files && e.dataTransfer.files[0];
  // 拖了非文件内容（如选中文字）时 f 为空，直接忽略
  if (f) {
    // 赋值给 ref → 模板里 up-file 区块的 v-else 分支随之切换显示文件名/大小
    uploadFile.value = f;
  }
}
// dragover 也必须 preventDefault：这是允许 drop 发生的前提（HTML5 拖放规范约定）
function onDragOver(e) { e.preventDefault(); }
// 隐藏 input[type=file] 的 change 事件：用户点开文件选择器选完文件后触发
function onFileChange(e) {
  // 用户在系统文件框点"取消"时 files 为空，用 && 短路避免读 [0] 报错
  const f = e.target.files && e.target.files[0];
  // 确实选了文件才写入状态，触发文件名/大小的展示切换
  if (f) uploadFile.value = f;
}

// AI 辅助决定子主题（用户要求："子主题可以 AI 辅助定"）
//
// 用户需求原文："他也可以让LLM决定归属" —— 所以这里不只是"给个建议"，
// AI 的结论必须**直接落到选择框**上，用户不用再手动点一下下拉去选。
// 用户点完之后仍可自由改成别的子主题（下拉没有被 disable）。
async function aiSuggestSubTopic() {
  // 前置校验：没有主题或文件时 LLM 无法判断归属，提示留在弹窗里
  if (!uploadTopic.value || !uploadFile.value) {
    // 在弹窗内的提示条给出下一步动作，而不是弹全局 toast
    uploadHint.value = '请先选择主题并上传文件';
    // 前置条件不满足，直接退出，不发起任何请求
    return;
  }
  // 点亮 AI 按钮 loading，防止连点多次调 LLM
  uploadSuggestLoading.value = true;
  // 清掉上一次的推荐结果，避免残留误导
  uploadSuggest.value = '';
  // 整体包 try：LLM 后端可能超时/报错，不能让它把上传流程带崩
  try {
    // 组装参数：LLM 依据主题 + 文件名判断文档该归到哪个子主题
    const params = new URLSearchParams({
      // 主题决定候选子主题范围，必传
      topicId: uploadTopic.value,
      // 文件名是 LLM 唯一的语义线索（此时还没解析正文），所以必须带上
      filename: uploadFile.value.name
    });
    // 调后端建议接口（后端再调 LLM）；await 挂起等待判定
    const r = await fetch('/api/docs/suggest-subtopic?' + params.toString());
    // 解析建议结果：suggested（子主题 id）、reason（理由）都在 body 里
    const j = await r.json();
    // suggested 为空说明 LLM 没给出可靠判定
    uploadSuggest.value = j.suggested || '';
    // 只有拿到有效子主题 id 才直接选中，空串不能往 v-model 上写（会变成"未选"）
    if (uploadSuggest.value) {
      // AI 决定归属：直接选中
      uploadSubTopic.value = uploadSuggest.value;
    }
    // reason 是 LLM 的判定理由，展示给用户增强可信度
    uploadHint.value = j.reason || (uploadSuggest.value ? '' : 'AI 未能判定归属，将归入「其他」');
  // 推荐失败（超时 / 配额 / 后端异常）走这里
  } catch (e) {
    // 推荐失败不阻塞上传主流程：只提示，用户可手动选
    uploadHint.value = 'AI 推荐失败：' + (e.message || e);
  // 无论成败都要关掉按钮 loading，否则按钮会一直转圈
  } finally {
    // 恢复 AI 按钮状态
    uploadSuggestLoading.value = false;
  }
}

/*
 * confirmUpload —— 上传主流程（弹窗"开始上传"）。
 * 顺序（F4）：必填校验 → 后缀白名单 → **解析预览** → FormData 组装 → POST multipart
 *             → 展示管线 → 重拉列表。
 * 关键：任何一步失败都要把提示写在弹窗内（uploadHint），并把 uploadSubmitting 复位，
 * 否则按钮会永久禁用、用户只能刷新页面。
 *
 * F4 的预览步骤是**可选的**：预览失败（PDF 未配百度 Key、某格式不支持预览、
 * 网络超时）时**不阻断上传** —— 只提示"预览不可用，是否仍直接上传？"，
 * 用户确认后照常走原件上传路径。
 */
async function confirmUpload() {
  // 主题/文件是必填，缺了直接在弹窗内提示（不 ElMessage，保持在弹窗上下文里）
  if (!uploadTopic.value) { uploadHint.value = '请选择主题'; return; }
  // 没选文件就提交会得到一个空 multipart，后端直接报错，不如前端先拦
  if (!uploadFile.value) { uploadHint.value = '请选择文件'; return; }
  // 格式校验：白名单读自后端（=LightRAG 实际解析能力），前端先拦一道省一次无效上传。
  // 白名单还没拉到时跳过这一步——让后端裁决，而不是用一份可能过期的本地清单
  // 把合法文件挡在门外。
  const name = uploadFile.value.name.toLowerCase();
  if (supportedExtensions.value && supportedExtensions.value.length) {
    // 取最后一个点之后的后缀（含点）；没有点则视为无后缀
    const dot = name.lastIndexOf('.');
    const suffix = dot >= 0 ? name.slice(dot) : '';
    // 后缀不在白名单就拦下
    if (!supportedExtensions.value.includes(suffix)) {
      // 明确告知当前支持范围，减少用户反复试错
      uploadHint.value = '暂不支持的格式，当前支持：' + supportedFormatsText.value;
      // 直接结束，不发起请求
      return;
    }
  }
  // ===== F4 第 1 步：解析预览（只转换、不抽取）=====
  // 预览成功 → 打开预览弹窗，等教师确认后才真正上传；
  // 预览失败 → 问用户"仍直接上传吗？"，不阻断上传。
  const previewOk = await runPreview();
  // 预览失败且用户不坚持 → 回到上传弹窗，用户可以重试或换文件
  if (!previewOk) return;
  // 预览成功但教师还没确认（弹窗还开着）→ 先不上传，等确认事件回来
  if (previewOpen.value) return;
  // 走到这里说明：预览失败但用户选择直接上传，或预览已被取消
  await doUpload();
}

/*
 * runPreview —— 调 /api/docs/preview 拿转换后的 Markdown 与两份校验报告。
 *
 * 返回值语义：
 *   true  —— 预览成功，弹窗已打开（此时 previewOpen=true，等教师确认）
 *   false —— 预览失败，且用户**没有**选择直接上传（流程中止）
 *
 * 失败不阻断上传：PDF 未配百度 Key、某格式不支持预览、网络超时都会走到这里，
 * 提示用户"预览不可用，是否仍直接上传？"后由用户决定。
 */
async function runPreview() {
  // 预览进行中：弹窗先开着，让用户看到"正在解析预览…"
  previewOpen.value = true;
  previewLoading.value = true;
  // 复位上一次的预览结果，避免旧内容闪一下
  previewMarkdown.value = '';
  previewReports.value = null;
  previewError.value = '';
  // 复位上一次的订正稿
  confirmedMarkdown.value = '';
  useConfirmedMarkdown.value = false;
  try {
    // 组 multipart：预览端点只收一个 file 字段
    const fd = new FormData();
    // 文件本体
    fd.append('file', uploadFile.value);
    // 调预览端点（后端再转给 LightRAG 的 /documents/preview）
    const r = await fetch('/api/docs/preview', { method: 'POST', body: fd });
    // 解析响应：ok / markdown / admission / fidelity / metrics / engine
    const j = await r.json();
    // 预览失败（后端已把上游的中文原因带回来）
    if (!j || !j.ok) {
      return await handlePreviewFailure(j && (j.error || j.message));
    }
    // 预览成功：把内容交给弹窗
    previewMarkdown.value = j.markdown || '';
    previewReports.value = {
      admission: j.admission || null,
      fidelity: j.fidelity || null,
      metrics: j.metrics || null,
      engine: j.engine || ''
    };
    // true：弹窗开着，等教师确认（confirmUpload 检测到 previewOpen 会停在这里）
    return true;
  // 网络异常（断网 / 后端 502）也走失败分支
  } catch (e) {
    return await handlePreviewFailure(e.message || String(e));
  // 无论成败都要收掉 loading，否则弹窗永远停在"正在解析预览…"
  } finally {
    previewLoading.value = false;
  }
}

/*
 * handlePreviewFailure —— 预览失败的处理：**不阻断上传**。
 *
 * 问用户"预览不可用，是否仍直接上传？"：
 *   - 确认 → 关掉预览弹窗、标记"直接上传"，返回 true 让流程继续；
 *   - 取消 → 保留上传弹窗，返回 false 让流程中止（用户可重试或换文件）。
 */
async function handlePreviewFailure(reason) {
  // 失败原因写在弹窗顶部红条里
  previewError.value = '解析预览不可用：' + (reason || '未知原因');
  // 按钮转圈结束（用户正在做决定）
  previewLoading.value = false;
  // try 包住 confirm：用户点"取消"时 confirm 会 reject，不接就是未捕获异常
  let goDirect = false;
  try {
    // 二次确认框：说清"预览只是辅助步骤，上传本身可能仍可用"
    await ElMessageBox.confirm(
      '解析预览不可用（' + (reason || '未知原因') + '）。\n预览只是辅助步骤，上传本身可能仍然可用。\n是否仍直接上传？',
      '预览失败',
      // warning 图标 + 明确的按钮文案
      { type: 'warning', confirmButtonText: '仍直接上传', cancelButtonText: '取消' }
    );
    // 用户点了"仍直接上传"
    goDirect = true;
  // 用户点了"取消" → Promise reject → 保持不upload
  } catch { goDirect = false; }
  if (goDirect) {
    // 关掉预览弹窗（它的内容对用户没用了）
    previewOpen.value = false;
    // 标记"直接上传"：不带走订正稿
    useConfirmedMarkdown.value = false;
    // 提示一句，让用户知道发生了什么
    uploadHint.value = '预览不可用，已按原文件直接上传';
    // true：流程继续走真正的上传
    return true;
  }
  // 关闭预览弹窗，回到上传弹窗
  previewOpen.value = false;
  // 提示留在上传弹窗里
  uploadHint.value = '预览不可用，已取消上传：' + (reason || '未知原因');
  // false：中止
  return false;
}

/*
 * onPreviewConfirm —— 教师在预览弹窗点了"确认入库"。
 * 订正稿存进 confirmedMarkdown，标记要带走它，然后真正执行上传。
 */
function onPreviewConfirm(editedMarkdown) {
  // 存订正稿（后续随 upload 作为 markdownOverride 提交）
  confirmedMarkdown.value = editedMarkdown || '';
  // 标记"带上订正稿"
  useConfirmedMarkdown.value = true;
  // 真正执行上传
  doUpload();
}

/*
 * onPreviewCancel —— 教师在预览弹窗点了"取消"。
 * 不上传，把用户带回上传弹窗（他可以改成"直接上传"或换个文件）。
 */
function onPreviewCancel() {
  // 标记不带订正稿
  useConfirmedMarkdown.value = false;
  // 提示留在上传弹窗里
  uploadHint.value = '已取消预览，未上传';
}

/*
 * doUpload —— 真正执行上传（FormData 组装 → POST /api/docs/upload → 展示管线 → 重拉列表）。
 * 从 confirmUpload 里拆出来，是因为 F4 引入了一个"等用户确认"的中间步骤。
 */
async function doUpload() {
  // 按钮进入 loading 态防重复点击（双击会重复入队两个任务）
  uploadSubmitting.value = true;
  // 复位上一次失败的诊断：新一轮上传不该带着旧的诊断包
  uploadDiagnostic.value = null;
  // 上传是网络 + 文件 IO，异常路径多，必须整体兜住
  try {
    // 浏览器上传文件的标准做法：FormData 会自动设置 multipart/form-data + boundary
    const fd = new FormData();
    // 文件本体是必传字段，后端按字段名 file 取
    fd.append('file', uploadFile.value);
    // 主题决定抽取用哪套提示词、文档归到哪张总图，必须随表单带上
    fd.append('topicId', uploadTopic.value);
    // 子主题必传（用户需求："所有记录必须有子主题，而不能是主题总图"）。
    // 前端兜底：下拉为空时用「其他」；万一连「其他」都拿不到（老数据），
    // 不传也行 —— 后端 upload 端点会自己 ensureSystemSubTopic 兜底，双保险。
    if (uploadSubTopic.value) fd.append('subTopicId', uploadSubTopic.value);
    // F4：带上人工订正后的 Markdown。后端会把它单独存成 .md 对象，
    // 抽取链路改读这一份（.md 走 native 引擎，最保真），原件仍完整保留。
    if (useConfirmedMarkdown.value && confirmedMarkdown.value) {
      // 字段名与后端 upload 端点的 @RequestParam("markdownOverride") 一致
      fd.append('markdownOverride', confirmedMarkdown.value);
    }
    // 发起 multipart 上传；await 挂起直到后端接收并返回入队结果
    const r = await fetch('/api/docs/upload', { method: 'POST', body: fd });
    // 解析入队结果：ok / runId / note / error / diagnostic 都在 body 里，HTTP 200 也可能表示失败
    const j = await r.json();
    // j.ok 为 false 说明后端校验/入库失败，文件没有入队，留在弹窗让用户重试
    if (!j.ok) {
      // F7：后端带回了结构化诊断（原因码 + 中文说明 + 修复建议），单独渲染一块
      if (j.diagnostic) uploadDiagnostic.value = j.diagnostic;
      // 把后端给的具体原因回显，避免用户只看到"上传失败"四个字
      uploadHint.value = '上传失败：' + (j.error || '');
      // 提前 return，后面的收起弹窗与刷新都不能执行
      return;
    }
    // 后端返回 runId（管线记录 id），用它展示管线进度
    if (j.runId) {
      // 记下本次上传的管线 id，PipelineSteps 依赖它去轮询
      uploadRunId.value = j.runId;
      // 点亮页面顶部的管线进度组件（PipelineSteps 按 runId 轮询）
      showPipeline.value = true;
    }
    // 向用户反馈入队状态（note 可能带去重/跳过说明）
    uploadHint.value = j.note || '已入队，正在抽取';
    // 上传成功收起弹窗
    uploadOpen.value = false;
    // 回到第一页：新文档大概率排在最前
    page.value = 1;
    // 重拉列表让新文档立即出现在表格里
    await loadList();
  // 网络层失败（断网、后端 502）才会进这里
  } catch (e) {
    // 网络层异常统一提示在弹窗内，用户的文件与主题选择都还在，可直接重试
    uploadHint.value = '上传失败：' + (e.message || e);
  // 无论成功失败都要把按钮放回可点状态
  } finally {
    // 复位上传按钮 loading，否则失败后按钮永久禁用
    uploadSubmitting.value = false;
    // 复位订正稿标记：下一次上传不该带着上一次的订正稿
    useConfirmedMarkdown.value = false;
    confirmedMarkdown.value = '';
  }
}

// 勾选/取消勾选单行（DocTable 的 checkbox 事件转发到这里）。
// selected 是 ref([]) 数组：push/filter 都会触发依赖 selected 的模板片段重渲染，
// 「删除（n）」按钮的计数与 :disabled 正是靠这个响应式联动实现的。
function toggleOne(id, v) {
  // v=true 表示这一行被勾上
  if (v) {
    // 勾选：includes 去重，防止 DocTable 复用行时重复事件导致计数虚高
    if (!selected.value.includes(id)) selected.value.push(id);
  // v=false 表示这一行被取消勾选
  } else {
    // 取消勾选：filter 生成新数组整体替换（直接 splice 也行，替换法保证引用变化更稳）
    selected.value = selected.value.filter(x => x !== id);
  }
}

/*
 * delOne —— 单条软删（行内"删除"按钮）。
 * 业务位置：文档管理页的删除入口之一（另一个是 batchDelete）。
 * 语义：后端只做软删标记 + 按引用计数决定是否真删抽取结果，MinIO 里的原始文件不动，
 * 所以误删后理论上还能从存储侧找回 —— 但前端仍必须二次确认，避免手滑。
 */
async function delOne(d) {
  // 二次确认包在 try 里：用户点"取消"时 confirm 会 reject，不接就是未捕获异常
  try {
    // 弹模态框问一遍；文案说明"单归属会彻底删、多引用只解绑"，让用户知道影响面
    await ElMessageBox.confirm(
      // 带上文件名，防止用户在长列表里点错行而不自知
      '确认删除文档 "' + d.filename + '"？\n如果该文档只归属一处将彻底删除；如果多处引用，只移除当前映射。',
      // 弹窗标题
      '删除确认',
      // warning 图标 + 明确的按钮文案（"删除"比"确定"更能提醒后果）
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    );
  // 用户点了「取消」→ Promise reject → 静默退出
  } catch { return; }
  // 用户确认后才真正发删除请求
  try {
    // DELETE /api/docs/{id}：后端做软删（标记 + 按 ref_count 决定是否真删 LightRAG 记录）
    await fetch('/api/docs/' + d.id, { method: 'DELETE' });
    // 给用户一个即时反馈，避免以为没点上又点一次
    ElMessage.success('已删除');
    // 刷新列表：被删行从当前页消失，total 同步减一
    await loadList();
  // 只有网络异常会进这里，业务失败要看后端返回体
  } catch (e) {
    // 网络层失败（后端宕机/断网）才走到这里；HTTP 4xx/5xx 不会抛异常，需后端返回 ok:false 判断
    ElMessage.error('删除失败：' + (e.message || e));
  }
}
// 批量删除：复选框选中 ≥1 条时按钮才可用（:disabled="!selected.length"）
async function batchDelete() {
  // 批量删除不可逆范围更大，同样必须二次确认
  try {
    // 确认框里带上条数，让用户对"删多少"有明确预期
    await ElMessageBox.confirm(
      // 条数直接取 selected 长度，与按钮上的计数保持一致
      '确认删除选中的 ' + selected.value.length + ' 条文档？',
      // 弹窗标题与单条删除区分开，便于用户确认自己触发的是批量的
      '批量删除确认',
      // warning 图标 + 危险操作按钮文案
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    );
  // 取消则不执行任何删除
  } catch { return; }
  // 失败计数器：循环里逐条累计，最后一次性汇总提示
  let fail = 0;
  // 逐条串行 DELETE（而非 Promise.all 并发）：删除是写操作，串行便于统计失败条数且对后端更温和
  for (const id of selected.value) {
    // 单条失败只计数不中断：一条删不掉不该拖累其余文档
    try { await fetch('/api/docs/' + id, { method: 'DELETE' }); } catch { fail++; }
  }
  // 清空勾选状态，避免残留已不存在的 id
  selected.value = [];
  // 重拉列表拿到删除后的真实分页
  await loadList();
  // 有失败就降级成 warning，提示用户复查；不做静默成功
  if (fail) ElMessage.warning('有 ' + fail + ' 条删除失败');
  // 全部成功才报 success，避免"看起来成功实际漏删"
  else ElMessage.success('批量删除完成');
}

/**
 * 批量下载（用户要求："在文档列表页也有批量勾选下载的功能"）。
 *
 * 限制（EasyGraph 现状）：
 *   - lightrag-internal/ 路径下的文档（荔枝这套）当前不开放下载接口（详情页 download 端点 404）
 *   - 对 暂存实现：在新页签逐条点 /api/docs/{id}/download；
 *     对返回成功的（200 + 文件流）浏览器自动开始下载；返回 404 + JSON 的就跳到一个提示页。
 *
 * 因为单 LightRAG 暂未开放文件透传，这里弹一个汇总提示：哪些文件"暂不可下载"。
 */
async function batchDownload() {
  // 没勾选任何行就直接返回，避免发一轮无意义的空请求
  if (!selected.value.length) return;
  // 分别统计成功/失败，最后给一条汇总提示（批量操作不适合逐条弹 toast）
  let okCount = 0, failCount = 0;
  // 逐条串行下载：串行能保证多个触发下载的 <a> 不互相打断，也便于统计
  for (const id of selected.value) {
    // 先探测响应状态；r.ok=false（如 404）说明该文件后端不提供下载
    const r = await fetch('/api/docs/' + encodeURIComponent(id) + '/download');
    // 200 才读文件流并触发浏览器另存
    if (r.ok) {
      // 拿到 blob → 触发下载
      const blob = await r.blob();
      // 从当前列表里反查文件名；查不到就退化成 id.bin，保证下载的文件名不为空
      const d = (docs.value.find(d => d.id === id) || {}).filename || (id + '.bin');
      // 把 blob 包成临时 URL，供 <a download> 使用
      const url = URL.createObjectURL(blob);
      // 造一个不可见的 a 标签来完成"点击即下载"
      const a = document.createElement('a');
      // href 指向 blob，download 指定另存文件名
      a.href = url; a.download = d;
      // 挂到 body 才能触发 click；点完立刻移除，避免 DOM 里堆垃圾节点
      document.body.appendChild(a); a.click(); a.remove();
      // 释放 blob URL，否则每下载一个就多占一份内存
      URL.revokeObjectURL(url);
      // 成功计数
      okCount++;
    // 非 200（多为 404：lightrag-internal 文件不开放下载）
    } else {
      // 失败计数，最后一起告知用户
      failCount++;
    }
  }
  // 批量场景只给一条汇总：成功多少、失败多少，并说明失败原因
  ElMessage.info('批量下载完成：成功 ' + okCount + ' 条，失败 ' + failCount + ' 条（EasyGraph 暂未透传 LightRAG 内部文件下载）');
}

// 单击某行的下载：fetch 拿文件流 → blob → 临时 <a download> 触发浏览器另存。
// fetch 的 URL 必须带 /api 前缀（nginx 只代理 /api/，少了会 404 落到前端路由）。
async function downloadOne(d) {
  // 请求下载端点：HTTP 404 也会正常 resolve，所以下一步必须显式判断 r.ok
  const r = await fetch('/api/docs/' + encodeURIComponent(d.id) + '/download');
  // 200 表示后端确实返回了文件流
  if (r.ok) {
    // blob() 把响应体读成二进制对象（异步，大文件会稍等）
    const blob = await r.blob();
    // createObjectURL 生成 blob: 临时链接；用完必须 revokeObjectURL 释放内存，否则长会话会累积泄漏
    const url = URL.createObjectURL(blob);
    // 临时锚点：无需渲染到可视区，只借用它的 click 能力
    const a = document.createElement('a');
    // download 属性让浏览器"另存为"而不是导航打开
    a.href = url; a.download = d.filename;
    // 必须挂到 DOM 才能 click
    document.body.appendChild(a); a.click(); a.remove();
    // 立刻释放 blob URL，防止内存泄漏
    URL.revokeObjectURL(url);
  // 非 200：把后端给的原因读出来提示用户
  } else {
    // 下载端点对 lightrag-internal/ 文件返回 404 + JSON 错误体，尝试读出后端给的原因
    let msg = '下载失败';
    // 解析错误体失败（比如返回的不是 JSON）就保留兜底文案，不能让提示逻辑本身报错
    try { const j = await r.json(); msg = j.error || msg; } catch (_) {}
    // 用 error 级别提示，让用户明确知道这次没下到文件
    ElMessage.error(msg);
  }
}

// 概览弹窗：把文档 id 交给共享组件 DocInfoDialog（它自己负责拉取 /api/docs/{id}/info）
function openInfo(d) {
  // 通过 prop 传 id，DocInfoDialog watch 它自行加载
  infoDocId.value = d.id;
  // v-model 双向绑定控制 el-dialog 显隐
  infoDialogOpen.value = true;
}

/* ============================================================================
 * ：用主题"当前"抽取提示词重抽取单篇文档
 * ============================================================================
 *
 * 用户需求（原文）：
 *   "旧文档也可以用新提示词重新抽取，不影响已抽取的。"
 *
 * 调用链：
 *   POST /api/docs/{id}/reextract
 *     → 后端取该主题当前 prompt（activateForTopic）
 *     → 先 DELETE LightRAG 旧的 doc（不删会 409 重复）
 *     → 重新 /documents/upload → LightRAG 用新 prompt 抽取 → 回写 Neo4j label + 台账
 *     → 立刻返回 trackId（异步）
 *
 * 前端轮询 GET /api/ingest/{trackId} 直到 stage=done/failed，然后刷新列表拿新计数。
 * ============================================================================ */

/**
 * reextractOne —— 单篇重抽取（带二次确认 + 进度轮询）。
 *
 * 为什么要二次确认：
 *   重抽取会删掉这篇文档在 LightRAG 里的旧抽取结果，如果这篇是某实体唯一来源，
 *   重抽期间（几十秒）前端点开图谱会看到该实体消失，容易误以为数据丢了。
 *   提前说清楚"影响范围仅这一篇"，用户才不会慌。
 */
async function reextractOne(d) {
  // 确认框里要显示"用哪套提示词"，所以先算出主题的可读名（没有标题就退化成 id）
  const topicLabel = d.topicTitle || d.topicId || '（未知主题）';
  // 确认步骤单独 try：用户取消会 reject，不接就是未捕获异常
  try {
    // 弹确认框，把影响范围（仅这一篇、旧结果会先删）逐条写清楚
    await ElMessageBox.confirm(
      // 正文：说明用哪个主题的提示词、哪份文件，以及三条风险提示
      '用「' + topicLabel + '」当前的抽取提示词重抽取这篇文档？\n\n'
      // 第二段：点名具体文件名，防止用户在长列表里点错行还不自知
      + '文件：' + d.filename + '\n\n'
      // 风险提示一：影响面仅这一篇，降低用户对"整主题数据被重跑"的担心
      + '· 只影响这一篇，同主题其它文档不受影响\n'
      // 风险提示二：旧结果会先删再重跑，因此抽取期间结果是不完整的
      + '· 会先删除它旧的抽取结果，再按新提示词重跑\n'
      // 风险提示三：抽取期间图谱里可能暂时看不到该文档贡献的实体，属预期现象
      + '· 抽取期间该文档贡献的实体可能暂时消失',
      // 弹窗标题
      '重抽取确认',
      // warning 图标；确认按钮写"开始重抽取"而不是"确定"，提醒这是耗时操作
      { type: 'warning', confirmButtonText: '开始重抽取', cancelButtonText: '取消' }
    );
  // 用户取消：什么都不做直接退出
  } catch { return; }

  // 行内 loading（用 Set 存正在重抽的 id，避免给每行都加一个字段）
  reextractingIds.value = new Set([...reextractingIds.value, d.id]);
  // 真正的重抽取流程：发请求 → 拿 trackId → 轮询 → 刷新列表
  try {
    // POST 触发后端重抽取；body 为空，参数都在 URL 里
    const r = await fetch('/api/docs/' + encodeURIComponent(d.id) + '/reextract', {
      // 重抽取会改动后端状态，必须是 POST 而不是 GET（GET 可能被浏览器缓存/预取）
      method: 'POST'
    });
    // 解析返回体：ok / trackId / error 都在 body 里
    const j = await r.json();
    // ok=false 表示后端拒绝（如主题提示词缺失、文件读不到），此时没有任务可轮询
    if (!j.ok) {
      // 把后端原因透出，避免用户只看到"失败"
      ElMessage.error('重抽取失败：' + (j.error || '未知错误'));
      // finally 会负责清掉行内 loading
      return;
    }
    // trackId 是这次管线的追踪号，后面靠它查阶段
    const trackId = j.trackId;
    // 没有 trackId 就没法轮询
    if (!trackId) {
      // 后端没给 trackId（理论上不会），退化为直接刷新
      await loadList();
      // 直接结束，不走轮询
      return;
    }
    // 轮询进度（最多约 3 分钟；超时不报错，只提示稍后刷新）
    await pollIngest(trackId);
    // 轮询结束后重拉列表：实体/关系/文档计数都已变化，必须重新取一次
    await loadList();
  // 网络层异常（后端宕机 / 请求超时）
  } catch (e) {
    // 提示用户请求本身失败，与"抽取失败"区分开
    ElMessage.error('重抽取请求失败：' + (e.message || e));
  // finally 保证无论成败都清掉该行的 loading 标记
  } finally {
    // 复制一份新 Set 再删：Set 的原地增删不会触发 Vue 的响应式更新
    const next = new Set(reextractingIds.value);
    // 把当前文档 id 从"重抽取中"集合里移除
    next.delete(d.id);
    // 整体替换引用，模板里的 :reextracting-ids 才会重新渲染、按钮停止转圈
    reextractingIds.value = next;
  }
}

/**
 * pollIngest —— 每 1.5s 拉一次 /api/ingest/{trackId}，直到 done / failed。
 *
 * 为什么不加弹窗进度条：
 *   抽取是后台异步的，用户可能立刻切去看别的行。开弹窗反而挡视线。
 *   这里只在结束时提示一次结果，安静地在后台跑完。
 */
async function pollIngest(trackId) {
  // 120 × 1.5s ≈ 3 分钟
  const MAX_TRIES = 120;
  // 轮询间隔 1.5 秒：太密会给后端加压力，太疏则用户等结果等得久
  const INTERVAL = 1500;
  // 有限次数轮询：不设上限的话任务卡死会形成无限循环，页面永远关不掉
  for (let i = 0; i < MAX_TRIES; i++) {
    // 先等一个间隔再查，避免刚提交就立刻查到"还没开始"的空状态
    await new Promise(res => setTimeout(res, INTERVAL));
    // 每次轮询的结果先置空，防止某轮解析失败时误用上一轮的数据
    let j = null;
    // 单次请求失败不能终止整个轮询，所以这里单独 try
    try {
      // 查管线阶段：后端返回 stage（或嵌套在 track.stage 里）
      const r = await fetch('/api/ingest/' + encodeURIComponent(trackId));
      // 解析阶段信息
      j = await r.json();
    // 网络抖动 / 后端瞬时 502
    } catch (_) {
      // 单次网络抖动跳过，继续轮询
      continue;
    }
    // 兼容两种返回结构：顶层 stage 或 track.stage
    const stage = j && (j.stage || (j.track && j.track.stage));
    // 抽取完成：提示一次成功并结束轮询（不必再刷新，调用方会处理列表）
    if (stage === 'done') { ElMessage.success('重抽取完成'); return; }
    // 抽取失败：把后端给的原因（error / note）透出来，终止轮询
    if (stage === 'failed') {
      // 没有具体原因时退化成"详见日志"，引导用户去看管线监控
      ElMessage.error('重抽取失败：' + ((j && (j.error || j.note)) || '详见日志'));
      // 失败也结束，不要继续空转
      return;
    }
  }
  // 超过 3 分钟仍未结束：不判失败（任务可能只是慢），提示用户稍后手动刷新
  ElMessage.info('重抽取仍在后台进行，稍后点「刷新」查看最新结果。');
}

/*
 * 页面首屏装载（顺序不能乱）：
 *   1) 主题下拉 → 2) URL 上的主题回填 → 3) 拉该主题的子主题 → 4) URL 上的子主题回填
 *   → 5) 拉第一页数据 → 6) 若 URL 带 upload=1，自动弹出上传弹窗并预填主题。
 * 为什么 await 串行：后一步依赖前一步的数据，比如 loadSubs 依赖 filterTopic、loadList 依赖子主题列表。
 */
onMounted(async () => {
  // 先拉主题下拉（筛选条渲染依赖它）
  await loadTopics();
  // 拉上传格式白名单（读自后端 = LightRAG 实际解析能力）
  // 不 await：白名单只影响上传弹窗的提示与预检，不该拖慢首屏
  loadSupportedExtensions();
  // 接受 URL 参数预选主题/子主题（从 TopicView "文档管理" 按钮带过来的）
  // route.query 是响应式对象：在 <script setup> 顶层拿一次即可（本页不监听 query 变化）
  const rq = route.query;
  // query 值可能是数组（同名参数重复），统一转字符串
  if (rq.topicId) filterTopic.value = String(rq.topicId);
  // 主题定了才能拉对应子主题列表（loadSubs 内部读 filterTopic）
  await loadSubs();
  // 子主题也要从 URL 回填：从主题页点某个子图的"文档管理"时会带上它
  if (rq.subTopicId) filterSubTopic.value = String(rq.subTopicId);
  // 注意：上面三处 ref 赋值各自也会触发 watch → loadList，这里再显式调一次是兜底
  // （URL 无参数时 watch 不会触发，必须手动拉首屏）
  await loadList();

  /*
   * URL ?upload=1 → 自动打开上传弹窗 + 预填主题
   * 用户最新要求"主题页点击下方上传文档按钮，跳转不对，不应该跳到主题页，
   *   而是跳到文档管理页，并弹出上传文档框，且主题写好从哪过主题跳过来的"
   *   + "如果从文档管理页点击上传文档，里面的主题，子主题应该默认写上当前筛选情况"
   *
   * 顺序：
   *   1) 把 URL 上的 topicId/subTopicId 同步到 presetUploadX
   *   2) 等 nextTick 让 uploadSubs 准备好（openUpload 内部拉子主题列表）
   *   3) 调 openUpload 让弹窗打开 + 主题预填
   */
  // 只有 URL 明确带 upload=1 才自动弹窗，普通进入文档管理页不该被打扰
  if (rq.upload) {
    // 把 URL 上的主题记为"一次性预设"，openUpload 会优先用它
    presetUploadTopic.value = rq.topicId ? String(rq.topicId) : '';
    // 子主题同样记为一次性预设，保证从子图跳过来时默认就落在那个子主题上
    presetUploadSubTopic.value = rq.subTopicId ? String(rq.subTopicId) : '';
    // 用 setTimeout 把"打开弹窗"放到 onMounted 之后，避免 DOM 还没挂载
    setTimeout(() => {
      // 借 openUpload 完成"打开弹窗 + 拉子主题 + 落到「其他」默认值"这一整套预填
      openUpload();
    // 延迟 100ms 再弹：等首屏渲染与筛选条状态稳定，否则弹窗里预填的主题可能被覆盖
    }, 100);
  }
});
</script>

<style scoped>
/* ============================================================
 * 页面根容器
 * ============================================================ */
.doc-page { padding: 14px 20px 22px; height: 100%; overflow: auto; box-sizing: border-box; font-size: 14px; }

/*
 * 顶部菜单条 —— 用户最新要求"行高太矮，稍微加高，且里面字体加大"
 *  + "查看每个文档的所属、抽取进度、被哪些主题共享"这个字调大
 *  - padding 12 → 18（行高加高）
 *  - title 20 → 22（让标题更醒目）
 *  - hint 14 → 16（用户要求"这个字调大"）
 *  - 全局按钮 size=default 已经够高，下面单独控制 el-select / el-input 高度
 */
.docbar {
  display: flex; align-items: center; gap: 12px;
  margin-bottom: 14px;
  padding: 12px 18px;
  background: rgba(255, 255, 255, .82);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  backdrop-filter: blur(4px);
}
.docbar .title {
  /* 用户要求"文档管理"主题大字号缩放：20 → 22 */
  font-size: 22px; font-weight: 800; color: #0f1a2a;
}
.docbar .hint {
  /* 用户要求"查看每个文档..."字调大：14 → 16 */
  font-size: 16px;
  color: #475569;
  font-weight: 500;
}
.docbar .spacer { flex: 1; }
/* 用户要求"行高太矮"：强制 element 表单控件行高 +4 */
.docbar :deep(.el-select__wrapper),
.docbar :deep(.el-input__wrapper) {
  min-height: 38px;
  font-size: 15px;
}
.docbar :deep(.el-button) {
  font-size: 15px;
}
.source-badge {
  font-size: 11px; padding: 2px 8px; border-radius: 999px; font-weight: 700;
  background: #f1f5f9; color: #64748b;
}
.source-badge.src-elasticsearch { background: #dbeafe; color: #1d4ed8; }
.source-badge.src-mysql { background: #f1f5f9; color: #475569; }

/*
 * 搜索 + 筛选条 —— 用户最新要求"上面菜单筛选框行高太矮，稍微加高，
 *   且里面字体加大"
 *   - padding 10x14 → 12x18 + background 玻璃感
 *   - 全局 :deep() 让里面的 el-select / el-input 行高加大
 */
.filter-bar {
  display: flex; gap: 10px; align-items: center; flex-wrap: wrap;
  margin-bottom: 12px;
  padding: 10px 18px;
  background: rgba(255, 255, 255, .82);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  backdrop-filter: blur(4px);
}

/* 管线进度条容器：与 filter-bar 视觉风格一致 */
.pipeline-wrap {
  margin-bottom: 12px;
}
.filter-bar :deep(.el-select__wrapper),
.filter-bar :deep(.el-input__wrapper) {
  min-height: 38px;
  font-size: 15px;
}
.filter-bar :deep(.el-select__placeholder),
.filter-bar :deep(.el-input__inner) {
  font-size: 15px;
}

.empty {
  text-align: center; padding: 60px 0; color: #64748b;
}
.empty-icon { font-size: 48px; margin-bottom: 8px; }
.empty-text { font-size: 14px; margin-bottom: 6px; }
.empty-hint { font-size: 12px; color: #94a3b8; }

/* ===== 上传弹窗 ===== */
.upload-form { display: flex; flex-direction: column; gap: 14px; padding: 4px 0; }
.up-row { display: flex; align-items: center; gap: 8px; }
.up-lbl { width: 70px; text-align: right; font-size: 13px; color: #475569; font-weight: 600; }
.up-drop {
  border: 2px dashed #c5d4e8; border-radius: 10px;
  background: #f8fafc; padding: 24px; text-align: center; cursor: pointer;
  transition: background 0.15s, border-color 0.15s;
}
.up-drop:hover { background: #eef2f8; border-color: #6366f1; }
.up-icon { font-size: 32px; margin-bottom: 6px; }
.up-tip { font-size: 14px; color: #1f2937; font-weight: 600; }
.up-sub { font-size: 11px; color: #94a3b8; margin-top: 4px; }
.up-file {
  display: flex; align-items: center; gap: 14px; justify-content: center;
  font-size: 13px;
}
.up-file-name { font-weight: 700; color: #1f2937; }
.up-file-size { color: #64748b; font-size: 11px; }
.up-hint {
  font-size: 12px; color: #1f6feb; background: #dbeafe;
  border-radius: 6px; padding: 8px 12px; line-height: 1.5;
}
/* 上传失败的诊断包（F7）：原因码 + 中文说明 + 修复建议 */
.up-diag {
  font-size: 12px; line-height: 1.7;
  background: var(--el-color-danger-light-9);
  border: 1px solid var(--el-color-danger-light-5);
  border-radius: 6px; padding: 10px 12px;
}
.up-diag-title { display: flex; align-items: baseline; gap: 8px; flex-wrap: wrap; }
/* 原因码：等宽字体，机器可读的那一串 */
.up-diag-code {
  font-family: ui-monospace, Menlo, Consolas, monospace;
  font-weight: 700; color: var(--el-color-danger);
  background: var(--el-color-danger-light-8);
  border-radius: 4px; padding: 1px 6px;
}
/* 中文说明 */
.up-diag-msg { color: var(--el-color-danger-dark-2); font-weight: 600; }
/* 修复建议：橙色，与"哪里错了"区分开 */
.up-diag-hint { margin-top: 4px; color: #b45309; }
/* 全部原因码 */
.up-diag-codes { margin-top: 4px; font-size: 11px; color: #64748b; }
/* 「其他」选项右侧的"默认"小标签 */
.up-sub-tag {
  float: right; margin-left: 12px;
  font-size: 11px; color: #94a3b8;
  background: #f1f5f9; border-radius: 4px; padding: 0 6px;
}
</style>
