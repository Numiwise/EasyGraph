<!--
  PipelineView.vue —— 日志中心 · 管线监控
  ------------------------------------------------------------
  路由：/logs/pipeline（LogsLayout 子路由）

  作用：运维视角的"壳侧管线总览"。回答三个问题：
    1. 现在有几件事在排队？（队列积压）
    2. 有没有失败的任务？（红色一眼看到）
    3. 每条任务卡在哪一步？（展开看阶段）

  数据来源：
    GET /api/pipeline/queue    队列长度 + 各状态计数（每 3 秒自动刷）
    GET /api/pipeline/list     最近的管线运行

  抽取 vs 回答的展示差异（两条管线建模不同，详情也分别呈现）：
    extract —— 列里显示"首次抽取 / 重抽取"模式；展开显示抽取阶段步骤格 + 关联文档链接
    answer  —— 列里显示提问内容（title 即问题）；展开显示回答阶段步骤格
                （理解问题 → 图谱检索 → 召回 → 去重 → 重排 → 生成 → 落库）

  展开实现说明：el-table 的 type="expand" 列负责渲染展开内容，但"点行展开"
  必须显式调 tableRef.toggleRowExpansion(row) —— 只改自己的变量不会触发展开，
  这是之前"点任何一条都没反应"的根因。
-->
<template>
  <div class="pipe-page">
    <div class="pipe-bar">
      <span class="title">⚙️ 管线监控</span>
      <span class="hint">抽取 / 回答两条管线 + 队列积压，每 3 秒自动刷新</span>
      <span class="spacer"></span>
      <el-button size="small" :icon="Refresh" @click="loadAll">刷新</el-button>
    </div>

    <!-- 队列积压统计卡：el-row + el-col + el-card -->
    <el-row :gutter="12" class="cards">
      <el-col :xs="12" :sm="12" :md="6">
        <el-card shadow="hover" class="card" :body-style="{ padding: '14px 16px' }">
          <div class="k">抽取队列</div>
          <div class="v" :class="{ hot: queueSizes.extract > 0 }">{{ queueSizes.extract ?? 0 }}</div>
          <div class="s">等待处理的文档数</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="12" :md="6">
        <el-card shadow="hover" class="card" :body-style="{ padding: '14px 16px' }">
          <div class="k">运行中</div>
          <div class="v">{{ statusCounts.running ?? 0 }}</div>
          <div class="s">正在执行</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="12" :md="6">
        <el-card shadow="hover" class="card" :body-style="{ padding: '14px 16px' }">
          <div class="k">已完成</div>
          <div class="v ok">{{ statusCounts.done ?? 0 }}</div>
          <div class="s">成功结束</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="12" :md="6">
        <el-card shadow="hover" class="card" :body-style="{ padding: '14px 16px' }">
          <div class="k">失败</div>
          <div class="v" :class="{ bad: (statusCounts.failed ?? 0) > 0 }">
            {{ statusCounts.failed ?? 0 }}
          </div>
          <div class="s">需人工介入</div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 过滤 -->
    <div class="filters">
      <el-radio-group v-model="kind" size="small" @change="loadList">
        <el-radio-button label="">全部</el-radio-button>
        <el-radio-button label="extract">抽取</el-radio-button>
        <el-radio-button label="answer">回答</el-radio-button>
      </el-radio-group>
      <el-select v-model="status" size="small" style="width: 130px" @change="loadList">
        <el-option label="全部状态" value="" />
        <el-option label="排队中" value="queued" />
        <el-option label="运行中" value="running" />
        <el-option label="已完成" value="done" />
        <el-option label="失败" value="failed" />
      </el-select>
      <span class="filter-hint">点击任意一行展开阶段详情</span>
    </div>

    <!-- 列表：el-table，点行展开看阶段详情 -->
    <el-table
      ref="tableRef"
      :data="items"
      row-key="id"
      stripe
      size="small"
      v-loading="loading"
      empty-text="还没有管线运行记录（上传文档或提问后这里会显示进度）"
      style="width:100%"
      @row-click="toggle"
      @expand-change="onExpandChange">

      <el-table-column type="expand">
        <template #default="{ row }">
          <div class="detail">
            <!-- 阶段步骤格：PipelineSteps 按 kind 自动选 extract / answer 那套阶段 -->
            <PipelineSteps :run-id="row.id" :kind="row.kind" />

            <!-- 元信息：按管线类型展示各自关心的字段 -->
            <div class="detail-meta">
              <span>管线 ID：<code>{{ row.id }}</code></span>
              <span>类型：{{ row.kind === 'extract' ? '抽取' : '回答' }}</span>
              <span v-if="row.kind === 'extract' && modeText(row.mode)">
                模式：{{ modeText(row.mode) }}
              </span>
              <span v-if="row.startedAt">开始：{{ fmtTime(row.startedAt) }}</span>
              <span v-if="row.finishedAt">结束：{{ fmtTime(row.finishedAt) }}</span>
              <span v-if="durationMs(row) != null">耗时：{{ fmtDur(durationMs(row)) }}</span>
              <span v-if="row.error" class="meta-error">错误：{{ row.error }}</span>
            </div>

            <!-- 关联跳转：抽取 → 文档详情；回答 → 问答时间（带 qa 定位） -->
            <div class="detail-links" v-if="row.kind === 'extract' && row.refId">
              <el-button size="small" link type="primary" @click="openDoc(row.refId)">
                查看文档详情 →
              </el-button>
            </div>
          </div>
        </template>
      </el-table-column>

      <el-table-column label="类型" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="row.kind === 'extract' ? 'primary' : 'success'" effect="plain">
            {{ row.kind === 'extract' ? '抽取' : '回答' }}
          </el-tag>
        </template>
      </el-table-column>

      <el-table-column label="任务" min-width="220" show-overflow-tooltip>
        <template #default="{ row }">
          {{ row.title || '（无标题）' }}
          <el-tag v-if="row.kind === 'extract' && row.mode === 'reextract'"
                  size="small" type="warning" effect="plain" class="mode-tag">重抽</el-tag>
        </template>
      </el-table-column>

      <el-table-column label="状态" width="150">
        <template #default="{ row }">
          <el-tag size="small" :type="statusType(row.status)" effect="dark">
            {{ statusText(row.status) }}
          </el-tag>
          <span class="stage-label">{{ row.stageLabel }}</span>
        </template>
      </el-table-column>

      <el-table-column label="进度" width="130">
        <template #default="{ row }">
          <el-progress
            :percentage="row.progress || 0"
            :status="row.status === 'failed' ? 'exception' : (row.status === 'done' ? 'success' : '')"
            :stroke-width="5"
            :show-text="false"
          />
        </template>
      </el-table-column>

      <el-table-column label="主题" width="120" show-overflow-tooltip>
        <template #default="{ row }">
          <el-link v-if="row.topicId" type="primary" @click.stop="openTopic(row.topicId)">
            {{ topicName(row.topicId) }}
          </el-link>
          <span v-else class="dim">—</span>
        </template>
      </el-table-column>

      <el-table-column label="耗时" width="90">
        <template #default="{ row }">
          <span :class="{ slow: isSlow(durationMs(row)) }">
            {{ fmtDur(durationMs(row)) }}
          </span>
        </template>
      </el-table-column>

      <el-table-column label="结束时间" width="150">
        <template #default="{ row }">
          <span v-if="row.finishedAt">{{ fmtTime(row.finishedAt) }}</span>
          <span v-else class="dim">未结束</span>
        </template>
      </el-table-column>

      <el-table-column label="创建时间" width="150">
        <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
      </el-table-column>
    </el-table>
  </div>
</template>

<script setup>
/*
 * 管线进度层：日志中心里的"管线监控"页，盯抽取/回答任务的排队与执行情况。
 * 三个数据源互不牵连：
 *   queue  → 顶部统计卡，useQueueStats 内部 3 秒轮询
 *   list   → 下方表格，切过滤或点刷新才拉
 *   单条   → 展开行由 PipelineSteps 自己轮询
 * 定时器都收在 composable 里，composable 自己注册了 onUnmounted 停表，
 * 所以本页卸载不会留下"幽灵轮询"继续打后端。
 */
// ref 存列表与过滤条件，onMounted 挂载后启动，nextTick 等 DOM 更新完再恢复展开态
import { ref, onMounted, nextTick } from 'vue'
// 路由器：站内跳文档/主题
import { useRouter } from 'vue-router'
// 顶栏刷新按钮的图标组件
import { Refresh } from '@element-plus/icons-vue'
// 队列统计 composable：自带 3 秒轮询与卸载停表
import { useQueueStats } from '../../composables/usePipeline'
// 展开行里的阶段步骤条组件，自己负责单条 run 的轮询
import PipelineSteps from '../../components/pipeline/PipelineSteps.vue'
// 时间/耗时格式化与"慢任务"判定
import { fmtTime, fmtDur, isSlow } from '../../utils/format.js'

// 路由实例，用于站内跳转
const router = useRouter()
// 从 composable 解构出响应式的队列统计 + 轮询启停函数；解构后仍是 ref，模板可直接用
const { queueSizes, statusCounts, startPoll, stop } = useQueueStats()

// 表格数据源：ref 数组，赋值后 el-table 的 :data 自动重渲染
const items = ref([])
// loading 状态驱动 v-loading 遮罩；请求失败必须复位否则页面卡死
const loading = ref(false)
// 过滤条件：'' 表示"全部"，改变时 @change 触发 loadList 重查
// 任务类型过滤：抽取 / 回答，空串不过滤
const kind = ref('')
// 状态过滤：排队 / 运行 / 完成 / 失败，空串不过滤
const status = ref('')
// 模板 ref：绑到 <el-table ref="tableRef">，拿到组件实例才能调 toggleRowExpansion
const tableRef = ref(null)
// 当前展开的行 id 集合（expand-change 事件同步，避免刷新列表后展开状态错乱）
const expandedIds = ref(new Set())

/* 拉取最近 50 条管线运行；带过滤条件，并在数据回来后恢复展开状态。 */
async function loadList() {
  // 先开遮罩防重复点击与闪烁
  loading.value = true
  // 请求 + 解析异常都落到 catch，保证遮罩最终能撤
  try {
    // URLSearchParams 自动编码，避免过滤值含特殊字符时请求变形
    const q = new URLSearchParams()
    // 有值才带上，'' 由后端按"不过滤"处理
    // 任务类型：只在用户选了具体类型时才拼进查询串
    if (kind.value) q.set('kind', kind.value)
    // 状态：同上，空串表示看全部状态
    if (status.value) q.set('status', status.value)
    // 限 50 条：管线运行记录会持续增长，全量拉取会拖慢渲染
    q.set('limit', '50')
    // fetch 分两步：先等 HTTP 响应，再等 body 解析成 JSON；任一步失败都进 catch
    const resp = await fetch(`/api/pipeline/list?${q}`)
    // 解析成对象，取里面的 items 数组
    const d = await resp.json()
    // 赋值触发响应式更新；兜底空数组防止 undefined 导致 el-table 报错
    items.value = d.items || []
    // 数据回来后恢复之前展开的行（运行中的任务轮询刷新时展开不丢）
    // nextTick 等 DOM 按 items 重新 patch 完，否则 tableRef 里还是旧行对象
    await nextTick()
    // tableRef 可能因空数据/卸载为 null，判一下再操作
    if (tableRef.value) {
      // 逐行检查是否在展开集合里，只恢复用户原本展开的那些
      for (const row of items.value) {
        // 只恢复仍存在于新数据中的行；第二参数 true 强制展开
        if (expandedIds.value.has(row.id)) tableRef.value.toggleRowExpansion(row, true)
      }
    }
  // 网络或解析失败
  } catch (e) {
    // 网络/解析失败：降级为空列表（空态文案会提示用户），不弹错误打断监控页
    console.warn('[PipelineView] 列表加载失败', e)
    // 清空避免旧数据被当成本次刷新结果
    items.value = []
  // 收尾分支，必定执行
  } finally {
    // 无论成败都复位 loading，防止遮罩永久卡住
    loading.value = false
  }
}

/* 手动刷新入口（顶栏按钮）：目前只刷列表，队列统计由轮询负责。 */
function loadAll() {
  // 复用 loadList，避免维护两套查询逻辑
  loadList()
}

/* 点行展开 / 收起：必须调 el-table 的 toggleRowExpansion，光改变量没用。 */
function toggle(row) {
  // tableRef 还没挂载（极端快速点击）时直接放弃，避免空指针
  if (!tableRef.value) return
  // 不传第二参数 = 切换展开态
  tableRef.value.toggleRowExpansion(row)
}

/* el-table 展开状态变化时同步到本地集合（含点箭头、点行两条路径）。 */
function onExpandChange(row, expandedRows) {
  // expandedRows 是当前全部展开的行数组；映射成 id 集合，刷新后用于恢复
  const s = new Set(expandedRows.map((r) => r.id))
  // 整体替换集合，赋值即触发响应式更新
  expandedIds.value = s
}

/* 状态码 → 中文文案；未知状态原样返回，避免表格显示 undefined。 */
function statusText(s) {
  // 查表命中就显示中文，后端新增状态则原样透出便于排查
  return { queued: '排队', running: '运行', done: '完成', failed: '失败' }[s] || s
}

/* 状态码 → el-tag 颜色类型；默认 info 灰色兜底。 */
function statusType(s) {
  // 未知状态统一灰色，不因为一个新状态值把标签渲染坏
  return { queued: 'info', running: 'warning', done: 'success', failed: 'danger' }[s] || 'info'
}

/* 抽取模式 → 人话（回答管线 mode 为空）。 */
function modeText(m) {
  // 三元链：new / reextract / 其它（含 undefined）都安全返回
  return m === 'new' ? '首次抽取' : m === 'reextract' ? '重抽取' : ''
}

/** 耗时：running 用 now-startedAt 实时算，done/failed 用 finishedAt-startedAt。 */
function durationMs(row) {
  // 没开始过就没有耗时概念，返回 null 让模板显示占位
  if (!row.startedAt) return null
  // 解析 ISO 时间串为毫秒数
  const start = new Date(row.startedAt).getTime()
  // 未结束时用 Date.now() 实时兜底 → 列表每次重渲染数值会"走动"
  const end = row.finishedAt ? new Date(row.finishedAt).getTime() : Date.now()
  // max(0) 防时钟回拨出现负数
  return Math.max(0, end - start)
}

/* 站内跳文档详情：router.push 走 history API，不整页刷新。 */
function openDoc(fileId) {
  // 拼文档详情路由，fileId 直接当路径段
  router.push('/doc/' + fileId)
}

/* 站内跳主题（新开页签，日志页不被带走）。 */
function openTopic(topicId) {
  // 主题 id 编码后拼 hash 路由，新页签打开
  window.open('/#/topic/' + encodeURIComponent(topicId), '_blank')
}

/* ---------- 主题名映射：从日志总览接口一次拉齐，避免逐行查 ---------- */
// topicId → 主题名，表格"主题"列直接查表显示
const topicNames = ref({})
// 拉一次总览接口，把两侧主题的 id→标题攒成映射
async function loadTopicNames() {
  // 映射失败只影响显示，不改表格数据
  try {
    // 总览接口一次给出抽取/问答两侧的主题分组
    const r = await fetch('/api/admin/log/overview').then((x) => x.json())
    // 临时表先攒起来，最后整体赋给 ref 只触发一次更新
    const m = {}
    // 扫两侧分组，把 topicId 到标题的映射补全
    for (const side of ['extract', 'qa']) {
      // 该侧没有 topics 时按空数组遍历
      for (const t of ((r[side] && r[side].topics) || [])) {
        // 没标题的条目跳过，避免把 undefined 写进映射
        if (t.title) m[t.topicId] = t.title
      }
    }
    // 整体替换映射表，表格主题列立即刷新
    topicNames.value = m
  // 接口挂了也不干扰主列表
  // 只影响主题列显示，静默降级
  } catch (_) { }
}
// 模板里查名字：拿不到就退回原始 id
function topicName(topicId) {
  // 查不到名字就显示原始 id，至少不会空白
  return topicNames.value[topicId] || topicId
}

/* 挂载即启动队列轮询（3 秒一次，内部自管定时器）+ 首次拉列表。 */
onMounted(() => {
  // 统计卡开始 3 秒轮询，composable 内部保证卸载时停表
  startPoll()
  // 表格先拉一次首屏数据
  loadList()
  // 主题名映射并行拉，慢一点只影响"主题"列显示
  loadTopicNames()
// onMounted 回调结束
})
</script>

<style scoped>
/* 背景由 LogsLayout 提供，这里只做内容排版 */
.pipe-page { padding: 16px; height: 100%; overflow: auto; }

.pipe-bar {
  display: flex; align-items: center; gap: 10px; margin-bottom: 14px;
}
.pipe-bar .title { font-size: 16px; font-weight: 600; }
.pipe-bar .hint { font-size: 12px; color: var(--el-text-color-secondary); }
.pipe-bar .spacer { flex: 1; }

.cards { margin-bottom: 16px; }
.card .k { font-size: 12px; color: var(--el-text-color-secondary); }
.card .v {
  font-size: 28px; font-weight: 700; line-height: 1.3;
  font-variant-numeric: tabular-nums;
}
.card .v.ok { color: var(--el-color-success); }
.card .v.bad { color: var(--el-color-danger); }
.card .v.hot { color: var(--el-color-warning); }
.card .s { font-size: 11px; color: var(--el-text-color-placeholder); }

.filters {
  display: flex; align-items: center; gap: 10px; margin-bottom: 12px;
}
.filter-hint { font-size: 11px; color: var(--el-text-color-placeholder); }

.mode-tag { margin-left: 6px; }
.stage-label { font-size: 12px; color: var(--el-text-color-secondary); margin-left: 6px; }
.slow { color: var(--el-color-danger); font-weight: 600; }
.dim { color: var(--el-text-color-placeholder); }

.detail {
  padding: 12px 14px;
  background: var(--el-fill-color-lighter);
  border-radius: 6px;
}
.detail-meta {
  margin-top: 10px;
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
.detail-meta code {
  background: var(--el-fill-color);
  padding: 1px 4px;
  border-radius: 3px;
}
.meta-error { color: var(--el-color-danger); }
.detail-links { margin-top: 6px; }

/* 行可点击的手型提示（展开列之外的区域） */
:deep(.el-table__row) { cursor: pointer; }

/* el-table 展开箭头那一列窄一点 */
:deep(.el-table__expand-column) { width: 40px; }
</style>
