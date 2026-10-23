<!--
  ============================================================================
  DocTable.vue —— 文档表格（el-table + el-pagination，文档管理页 / 主题洞察页共用）
  ============================================================================
  为什么抽出来：
    DocView（/doc）和 TopicInsightsView（洞察页"文档"tab）以前各抄一份
    div+grid 自建表格 + 手写分页条，改一处要翻两个文件。
    现在统一收在这里，两边只传 props + 监听事件。

  两种使用形态（用 selectable 区分）：
    - selectable=true  文档管理页：序号 + 勾选列，支持批量选择
    - selectable=false 洞察页：纯列表，序号从 1 连续编号

  事件：
    - open-doc(d)        点击行 → 打开文档详情
    - open-info(d)       点"概览"
    - download(d)        点"下载"
    - reextract(d)       点"重抽取"（仅 selectable 页展示）
    - delete(d)          点"删除"
    - open-topic(d)      点主题名
    - open-sub(d)        点子主题名
    - open-template(d)   点「模板」列 → 打开该主题的抽取模板页

  列宽约定（重要，改列宽前先读这里）：
    - 左侧窄列（序号/勾选/格式/实体/关系/段落）按"内容刚好放下"定宽，
      省出的宽度整体让给右侧的「模板 / 更新 / 操作」三列；
    - 「更新」列文本不换行（.dt-time 的 white-space: nowrap），原本会折成
      "2026/10/21 + 06:22:38" 两行把行高撑高一倍；
    - 「更新时间」与「概览」按钮之间的间距改由「操作」列 cell 的 padding-left
      承担（.dt-col-op），比原来挂在「更新」列右侧内距更稳：更新列被压缩时
      时间文本右对齐就自然让开，不会贴到按钮上；
    - 操作列 cell 用 flex + nowrap，5 个按钮永远一行（不分页形态都适用）。
  ============================================================================
-->
<template>
  <div class="dt-wrap">
    <el-table
      class="dt-table"
      :data="rows"
      row-key="id"
      size="default"
      @row-click="onRowClick"
    >
      <!--
        序号 / 勾选 / 格式 / 三个计数列：这里刻意用"能放内容即可"的窄宽，
        把省下的宽度让给右侧的「更新」「模板」两列和操作列按钮。
        （以前按 56/48/76/72/72/72 定宽，宽屏不够分时 auto 布局会把
          「更新」列的时间文本挤到「概览」按钮上，两列贴死。）
      -->
      <el-table-column label="#" width="44" align="center">
        <template #default="{ $index }">{{ rowOffset + $index + 1 }}</template>
      </el-table-column>

      <!-- 勾选列（仅文档管理页） -->
      <el-table-column v-if="selectable" label="" width="40" align="center">
        <template #default="{ row }">
          <el-checkbox :model-value="selected.includes(row.id)" @change="v => $emit('toggle-one', row.id, v)" @click.stop />
        </template>
      </el-table-column>

      <!-- 文档：适度压缩（上一轮 170 太挤，回调到 190），长名在自己列内换行 -->
      <el-table-column label="文档" min-width="190" prop="filename" class-name="dt-col-wrap">
        <template #default="{ row }">
          <span class="dt-filename">{{ row.filename }}</span>
        </template>
      </el-table-column>

      <!-- 主题：压缩但保留可读性（"大学物理"这类标题 110 放得下） -->
      <el-table-column label="主题" min-width="110" class-name="dt-col-wrap">
        <template #default="{ row }">
          <span class="dt-link" @click.stop="$emit('open-topic', row)">{{ row.topicTitle || row.topicId }}</span>
        </template>
      </el-table-column>

      <!--
        子主题列 —— 只读文本（用户最新要求："子主题不要下拉框，而是固定值。
        不允许重新改变，除非抽更新抽取LLM或用户决定了另一个子主题"）。

        为什么退回只读：
          - 下拉的唯一价值是"上传时忘了选子主题 → 事后再改归属"。
            现在上传流程已经强制绑定子主题（默认落系统子主题「其他」），
            归属错了应该在上传弹窗里选，而不是在列表里事后调。
          - 列表是"看结果"的地方，一行五个下拉让人误以为随时能改；
            而且下拉比纯文本宽 30px 左右，直接把行高和总宽都撑大。
          - 真正要改归属时，走「详情」页或主题页的子主题管理，语义更清楚。

        注意：洞察页本来就是只读文本，现在两处行为一致。
      -->
      <el-table-column label="子主题" min-width="110" class-name="dt-col-wrap">
        <template #default="{ row }">
          <span v-if="row.subTopicName" class="dt-link" @click.stop="$emit('open-sub', row)">{{ row.subTopicName }}</span>
          <span v-else class="dt-dim">未归类</span>
        </template>
      </el-table-column>

      <el-table-column label="格式" width="68" align="center">
        <template #default="{ row }">
          <span :class="['dt-fmt', 'dt-fmt-' + fileExt(row.filename).toLowerCase()]">{{ fileExt(row.filename) }}</span>
        </template>
      </el-table-column>

      <el-table-column label="状态" width="96" align="center">
        <template #default="{ row }">
          <el-tag size="small" effect="light" :type="statusTagType(row.status)">{{ statusText(row.status) }}</el-tag>
        </template>
      </el-table-column>

      <!--
        实体/关系/段落三个计数列：数字可点击，跳到文档详情对应页签
        （实体 → entities / 关系 → relations / 段落 → chunks）。
        DocDetailView 支持 ?tab= query（origin/chunks/entities/relations）。
        值为 null 显示"—"不可点；段落为 0 也允许点（进去看块列表）。
      -->
      <el-table-column label="实体" width="64" align="center">
        <template #default="{ row }">
          <span v-if="row.entityCount != null" class="dt-num dt-num-link"
                title="查看实体列表" @click.stop="goTab(row, 'entities')">{{ row.entityCount }}</span>
          <span v-else class="dt-dim">—</span>
        </template>
      </el-table-column>

      <el-table-column label="关系" width="64" align="center">
        <template #default="{ row }">
          <span v-if="row.relationCount != null" class="dt-num dt-num-link"
                title="查看关系列表" @click.stop="goTab(row, 'relations')">{{ row.relationCount }}</span>
          <span v-else class="dt-dim">—</span>
        </template>
      </el-table-column>

      <el-table-column label="段落" width="64" align="center">
        <template #default="{ row }">
          <span class="dt-num dt-num-link" title="查看抽取段落" @click.stop="goTab(row, 'chunks')">{{ row.chunksCount || 0 }}</span>
        </template>
      </el-table-column>

      <!-- 模板：该文档抽取时用的提示词（已留档 / 内置默认），点值跳到抽取模板页 -->
      <el-table-column label="模板" width="92" align="center">
        <template #default="{ row }">
          <span class="dt-tpl" :class="row.extractPrompt ? 'has' : 'none'" @click.stop="$emit('open-template', row)">
            {{ row.extractPrompt ? '已留档' : '内置默认' }}
          </span>
        </template>
      </el-table-column>

      <!--
        更新：列宽压到 150（"2026/10/21 06:22:38" 单行放得下）。
        原来 160 也不够 —— fmtTime 用 toLocaleString 会输出 "2026/10/21 06:22:38"
        这种含空格的串，.cell 默认允许换行，于是时间折成两行、把整行高度撑高一倍。
        现在靠 .dt-time 的 white-space: nowrap 锁死单行。
        与「概览」按钮的间距改由「操作」列的 padding-left 承担（见 .dt-col-op）。
      -->
      <!--
        更新：150 + nowrap 在多数屏幕单行放得下，但上一轮被截断
        （"2026/10/21 06:22:..."），回调到 165 保证完整时间不截断。
      -->
      <el-table-column label="更新" width="165" class-name="dt-col-update">
        <template #default="{ row }"><span class="dt-time">{{ fmtTime(row.updatedAt) }}</span></template>
      </el-table-column>

      <!--
        操作：class-name="dt-col-op" 让样式能定位到这一列的 cell。
        按钮必须一行 —— 用户明确要求"操作几个按钮分了两行，放一行就行了，
        另起一行会导致一条记录高度太高"。真正的元凶不是列宽不够，而是全局样式
        main.css 里的 `.el-button { padding: 10px 18px !important }`：
        scoped 里的 `padding: 0 6px` 被 !important 盖掉，每个按钮左右各撑 36px，
        5 个按钮装进 300px 必然换行。这里用 !important 反向覆盖回去。
      -->
      <el-table-column label="操作" :width="opWidth" align="center" header-align="center" class-name="dt-col-op">
        <template #default="{ row }">
          <el-button size="small" link @click.stop="$emit('open-info', row)">概览</el-button>
          <el-button size="small" link @click.stop="$emit('open-doc', row)">详情</el-button>
          <el-button size="small" link @click.stop="$emit('download', row)">下载</el-button>
          <el-button v-if="selectable" size="small" link type="warning"
                     :loading="(reextractingIds || []).includes(row.id)"
                     @click.stop="$emit('reextract', row)">重抽取</el-button>
          <el-button size="small" link type="danger" @click.stop="$emit('delete', row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 分页：el-pagination 取代手写分页条 -->
    <el-pagination
      v-if="total > 0"
      class="dt-pagination"
      :current-page="page"
      :page-size="pageSize"
      :page-sizes="pageSizes"
      :total="total"
      layout="total, sizes, prev, pager, next, jumper"
      background
      @current-change="v => $emit('update:page', v)"
      @size-change="v => $emit('update:pageSize', v)"
    />
  </div>
</template>

<script setup>
/* ============================================================
 * 导入区
 * ============================================================ */
// 引入 computed 计算属性
import { computed } from 'vue';
// 引入工具函数
import { fmtTime, fileExt, statusText } from '../../utils/format.js';

/* ============================================================
 * Props
 * ============================================================ */
const props = defineProps({
  // 当前页数据
  // 表格行数据
  rows: { type: Array, default: () => [] },
  // 总数（用于分页）
  // 总记录数
  total: { type: Number, default: 0 },
  // 当前页码 / 每页条数（支持 v-model:page / v-model:pageSize）
  // 当前页码
  page: { type: Number, default: 1 },
  // 每页条数
  pageSize: { type: Number, default: 10 },
  // 每页条数选项
  pageSizes: { type: Array, default: () => [10, 20, 30, 40, 50, 60, 70, 80, 90, 100] },
  // 是否显示勾选列（文档管理页用）
  // 是否显示勾选列
  selectable: { type: Boolean, default: false },
  // 已勾选的 id 列表
  // 已选中的文档 id 列表
  selected: { type: Array, default: () => [] },
  // 正在重抽取的文档 id 列表（行内 loading）
  // 正在重抽取的文档 id
  reextractingIds: { type: Array, default: () => [] },
  // 序号起始偏移（分页时 = (page-1)*pageSize）
  // 行号偏移量
  rowOffset: { type: Number, default: 0 }
});
// defineEmits 的返回值是 emit 函数（throw：签名 (event, ...args) => void）。
// 编译器会同时把同名的常量注入 setup 上下文，所以在 <template> 里也能直接用 emit(...)。
// 但在 <script setup> 顶部声明一次并赋给常量最稳妥，这里用"函数表达式"避免被误为两次声明。
// 声明所有事件
const emit = defineEmits(['update:page', 'update:pageSize', 'open-doc', 'open-info', 'download', 'reextract', 'delete', 'open-topic', 'open-sub', 'open-template', 'toggle-one']);

/* ============================================================
 * 派生
 * ============================================================ */
// 操作列宽度：5 个按钮（概览/详情/下载/重抽取/删除）一行放下所需宽度。
// 按钮内距已在样式里用 !important 压回 0 6px（否则被全局 main.css 的
// `padding: 10px 18px !important` 覆盖，每个按钮左右 36px，5 个必然换行）。
// 根据是否可选计算操作列宽度（字号 13px 后 210 不够，回调）
const opWidth = computed(() => (props.selectable ? 240 : 180));

// 状态 → el-tag 配色
function statusTagType(s) {
  // 映射状态到标签类型
  return { extracted: 'success', processing: 'warning', pending: 'info', failed: 'danger' }[s] || 'info';
}

/* ============================================================
 * 行点击 / 计数点击跳转
 * ------------------------------------------------------------
 *  - 点行内任意位置（按钮/勾选框/主题名等已 @click.stop 拦截的除外）
 *    → 触发 open-doc 打开文档详情（用户要求"点击某一条的位置也能进入详情"）；
 *  - 点实体/关系/段落数字 → goTab 带 ?tab= 跳详情对应页签
 *    （DocDetailView 的 resolveTabFromUrl 支持 origin/chunks/entities/relations）。
 * ============================================================ */
// 整行点击：用户要求"点某一条的位置也能进详情"，所以行本身就是一个入口
function onRowClick(row) {
  // 行数据缺 id（骨架行 / 异常数据）：点了也没法拼详情地址，直接忽略
  if (!row || !row.id) return;
  // 只抛事件不自己跳转：路由归属父页面，表格不绑定具体页面结构
  emit('open-doc', row);
}

// 计数列点击（实体 / 关系 / 段落数字）：带页签跳详情
function goTab(row, tab) {
  // 没有 id 就跳不过去，静默返回，避免跳到 /doc/undefined
  if (!row || !row.id) return;
  // 第二个参数是页签名，父组件按它决定详情页打开哪个 tab
  emit('open-doc', row, tab);
}
</script>

<style scoped>
.dt-wrap { background: #fff; border-radius: 10px; border: 1px solid #e5e7eb; overflow: hidden; }
/*
  表格整体字号调大（用户要求"表格整体字体大一点"）：
  el-table 默认 14px，这里提到 15px；表头同步放大并加粗。
*/
.dt-wrap :deep(.el-table) { font-size: 15px; }
.dt-wrap :deep(.el-table th.el-table__cell) { font-size: 14px; font-weight: 700; }
.dt-filename { font-weight: 700; color: #0f1a2a; }
.dt-link { color: #0f1a2a; font-weight: 700; cursor: pointer; transition: color .15s; }
.dt-link:hover { color: #1f6feb; text-decoration: underline; }
.dt-dim { color: #94a3b8; font-size: 12px; }
.dt-num { font-weight: 700; color: #0f1a2a; font-variant-numeric: tabular-nums; }
/* 可点击的计数数字：hover 变蓝 + 下划线，暗示"这是个入口" */
.dt-num-link { cursor: pointer; transition: color .15s; }
.dt-num-link:hover { color: #1f6feb; text-decoration: underline; }
/*
  更新时间锁死单行：.cell 默认允许折行，而 fmtTime 用 toLocaleString 输出的是
  "2026/10/21 06:22:38"（中间有空格），列宽稍紧就折成两行、把行高撑高一倍。
*/
.dt-time { color: #34465c; font-size: 13px; white-space: nowrap; }
/*
  「模板」列：可点击徽章。
  已留档 = 文档抽取时固化了主题的提示词快照；内置默认 = 用的 LightRAG 默认提示词。
  语义与 DocDetailView 的徽章保持一致，点值跳抽取模板页。
*/
.dt-tpl {
  display: inline-block; min-width: 56px; padding: 1px 8px; border-radius: 4px;
  font-size: 12px; font-weight: 700; cursor: pointer; transition: all .15s;
}
.dt-tpl.has  { background: #ede9fe; color: #6d28d9; }
.dt-tpl.none { background: #f1f5f9; color: #64748b; }
.dt-tpl:hover { filter: brightness(.94); text-decoration: underline; }
/* 格式徽章：与旧版配色一致（md 蓝 / pdf 红 / docx 绿 / txt 黄） */
.dt-fmt {
  display: inline-block; min-width: 34px; padding: 1px 6px; border-radius: 4px;
  font-size: 11px; font-weight: 800; letter-spacing: .3px; text-align: center;
  background: #f1f5f9; color: #475569;
}
.dt-fmt-md   { background: #dbeafe; color: #1d4ed8; }
.dt-fmt-pdf  { background: #fee2e2; color: #b91c1c; }
.dt-fmt-docx { background: #dcfce7; color: #15803d; }
.dt-fmt-txt  { background: #fef3c7; color: #b45309; }
/*
  操作列三件事：
    1) cell 用 flex + nowrap —— 5 个按钮永远一行，不换行把行高撑高。
    2) padding-left 20px —— 「更新时间」与「概览」按钮之间的固定间距。
       原来是把 padding-right 挂在「更新」列上，但那一列左对齐、时间文本顶到最左，
       右边留白根本不起作用；换到操作列左侧才真正生效。
    3) 按钮 padding 必须带 !important —— 全局 main.css 里有
       `.el-button { padding: 10px 18px !important }`，会把 scoped 的 0 6px 覆盖掉，
       每个按钮左右各 18px，5 个按钮装进 210px 必然换行。
*/
.dt-wrap :deep(.dt-col-op .cell) {
  display: flex;
  flex-wrap: nowrap;
  align-items: center;
  justify-content: flex-end;
  padding-left: 20px;
}
.dt-wrap :deep(.dt-col-op .el-button) {
  padding: 0 6px !important;
  margin-left: 0 !important;
  font-size: 13px !important;
  line-height: 1.7 !important;
}
.dt-pagination { margin-top: 12px; justify-content: flex-end; }

/*
  长名只在各自列内换行（用户要求"都是一行，只有文档名/主题名/子主题名太长时
  才在他们自己列换行"）：dt-col-wrap 挂在文档/主题/子主题三列上。
  - word-break: break-all —— 无空格的长文件名/中文标题能在任意字符处断行；
  - 其他列（状态/计数/时间/操作）不挂此类，保持 nowrap 单行。
*/
.dt-wrap :deep(.dt-col-wrap .cell) { word-break: break-all; }
/*
  其余列（格式/状态/计数/模板/更新/操作）锁死单行 —— el-table 的 .cell
  默认允许折行，这里全局 nowrap，只有挂了 dt-col-wrap 的三列例外。
*/
.dt-wrap :deep(.el-table .cell) { white-space: nowrap; }
.dt-wrap :deep(.dt-col-wrap .cell) { white-space: normal; }

/*
  悬停行放大突出（V4 设计恢复）：
  - 悬停时整行轻微放大 + 抬升阴影 + 左侧品牌色边条，形成"选中即突出"的手感；
  - 必须把 .el-table 的 overflow 从 hidden 放开（clip 即可），否则 transform
    放大后的行会被表格容器裁掉边框；
  - z-index 抬高让阴影盖住相邻行；transition 用 transform/box-shadow 两个
    合成友好属性，滚动大表格不卡。
*/
.dt-wrap :deep(.el-table) { overflow: clip; }
.dt-wrap :deep(.el-table__row) {
  cursor: pointer;
  transition: transform .18s ease, box-shadow .18s ease, background-color .18s ease;
}
.dt-wrap :deep(.el-table__row:hover > td.el-table__cell) { background: #f5f9ff !important; }
.dt-wrap :deep(.el-table__row:hover) {
  transform: scale(1.012);
  box-shadow: 0 6px 18px rgba(31, 111, 235, .16);
  position: relative;
  z-index: 2;
}
/* 左侧高亮边条：用第一列 cell 的 ::before 画，不占布局宽度 */
.dt-wrap :deep(.el-table__row:hover > td.el-table__cell:first-child) { position: relative; }
.dt-wrap :deep(.el-table__row:hover > td.el-table__cell:first-child)::before {
  content: '';
  position: absolute;
  left: 0; top: 20%;
  width: 3px; height: 60%;
  border-radius: 2px;
  background: #1f6feb;
}
</style>
