<!--
  ============================================================================
  AdminStatsView.vue —— 日志中心 · 汇总统计
  ============================================================================
  路由：/logs/stats（LogsLayout 子路由）
  数据来源：GET /api/admin/log/stats?fromMs=&toMs=
    - 后端 AdminLogController 把四张业务台账（ingest_track / topic_file /
      qa_trace / conversation）投影成统一的"日志行"后做分组聚合
  显示：
    - 4 张卡：台账总条数 / 模型调用次数（问答 + 抽取）/ 错误数 / 涉及模块数
    - 按 module+event 分组表：次数、平均耗时、错误次数
  设计说明（诚实原则）：
    本系统没有逐次记录 LLM token 用量，所以这里**不显示 token 数**，
    避免给用户一个恒为 0 的假指标。
  ============================================================================
-->
<template>
  <!-- 整页根节点：高度 100% + 内部滚动，外层滚动交给 LogsLayout -->
  <div class="stat-root">
    <!-- 页头：标题 + 时间范围选择 + 刷新/跳明细按钮 -->
    <header class="stat-header">
      <h2>📈 运行台账 · 汇总</h2>
      <div class="stat-actions">
        <!-- 日期范围选择器：value-format="x" 让 v-model 直接拿到毫秒时间戳（数字），免手工转换 -->
        <el-date-picker v-model="range" type="datetimerange" range-separator="至"
            value-format="x" :shortcuts="shortcuts" size="small" style="width:340px" />
        <!-- 手动刷新：重新调 load()；服务端数据更新后不自动同步，必须点这里 -->
        <el-button size="small" @click="load">刷新</el-button>
        <!-- 跳到台账明细页：只 push 路由，不携带当前时间窗（明细页有自己的过滤） -->
        <el-button size="small" @click="$router.push('/logs/runtime')">查看台账明细</el-button>
      </div>
    </header>

    <!-- 指标卡片区：4 列等分（el-col span=6），gutter 是列间距 -->
    <el-row :gutter="16" class="stat-cards">
      <!-- 卡 1：台账总条数；?? '—' 空值兜底，避免渲染成 NaN/undefined -->
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-label">台账总条数</div>
          <div class="stat-value">{{ summary.totalRows ?? '—' }}</div>
        </el-card>
      </el-col>
      <!-- 卡 2：模型调用次数（问答 + 抽取两类事件相加，后端已聚合好） -->
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-label">模型调用次数<span class="hint">问答 + 抽取</span></div>
          <div class="stat-value">{{ summary.llmCallCount ?? '—' }}</div>
        </el-card>
      </el-col>
      <!-- 卡 3：错误数（errCnt > 0 的事件聚合）；红色强调告警感 -->
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-label">错误数</div>
          <div class="stat-value error">{{ summary.errorCount ?? '—' }}</div>
        </el-card>
      </el-col>
      <!-- 卡 4：涉及模块数；moduleCount 是 computed，由 rows 去重派生 -->
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-label">涉及模块</div>
          <div class="stat-value">{{ moduleCount }}</div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 分组表：按 module+event 聚合的明细行；表头动态显示当前时间窗 -->
    <h3>按 module + event 分组（时间窗：{{ fromTime }} ~ {{ toTime }}）</h3>
    <el-table :data="rows" stripe size="small" empty-text="该时间窗内没有台账记录">
      <!-- 三个基础列：模块 / 事件 / 次数（sortable 走 el-table 前端排序） -->
      <el-table-column prop="module" label="模块" width="180" />
      <el-table-column prop="event" label="事件" width="220" />
      <el-table-column prop="cnt" label="次数" width="100" sortable />
      <el-table-column prop="avgMs" label="平均耗时ms" width="140" sortable />
      <!-- 错误次数列：自定义单元格，>0 红色加粗，方便扫视定位异常模块 -->
      <el-table-column prop="errCnt" label="错误次数" width="120" sortable>
        <!-- 作用域插槽：解构拿到当前行 row，按条件加 err 类 -->
        <template #default="{row}">
          <span :class="{ err: row.errCnt > 0 }">{{ row.errCnt }}</span>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<script setup>
// ref 存汇总与分组行，computed 派生只读值，onMounted 触发首次加载
import { ref, computed, onMounted } from 'vue';
// useRouter 用于按钮跳转明细页（模板里 $router.setup 环境也可用）
import { useRouter } from 'vue-router';
// fmtMs 把毫秒时间戳格式化成"MM-DD HH:mm"供表头展示
import { fmtMs } from '../../utils/format.js';

// 路由实例（当前仅模板内使用；保留以备编程式跳转）
const router = useRouter();

/*
 * 必须带 /api 前缀：nginx 只代理 /api/，否则请求会落到 SPA 的 index.html。
 */
const API = '/api/admin/log';

// 汇总指标对象 { totalRows, llmCallCount, errorCount }
const summary = ref({});
// 按 module+event 分组的行数组 [{ module, event, cnt, avgMs, errCnt }]
const rows = ref([]);

/*
 * 默认时间窗取「最近 7 天」而不是「最近 1 小时」：
 * 台账是低频业务事件（上传一次、抽取一次、问一次），1 小时窗口大概率是空的，
 * 用户打开统计页只会看到一片空白，误以为功能没做好。
 */
// range 是 [起始毫秒, 结束毫秒]；el-date-picker value-format="x" 直接回填数字
const range = ref([Date.now() - 7 * 86_400_000, Date.now()]);
// 快捷选项：点一下就把 range 换算成对应窗口（value 是函数，点击时才求值，保证用"当前时刻"）
const shortcuts = [
    // 1 小时窗口
    { text: '最近 1 小时', value: () => [Date.now() - 3600_000, Date.now()] },
    // 24 小时窗口
    { text: '最近 24 小时', value: () => [Date.now() - 86_400_000, Date.now()] },
    // 7 天窗口
    { text: '最近 7 天', value: () => [Date.now() - 7 * 86_400_000, Date.now()] },
    // 30 天窗口
    { text: '最近 30 天', value: () => [Date.now() - 30 * 86_400_000, Date.now()] },
// 快捷选项数组结束，交给 el-date-picker 的 shortcuts
];

// 表头展示用：起始/结束时间格式化；computed 依赖 range，变化自动重算并缓存
// 起始时间格式化；range 被清空时 fmtMs 内部负责兜底显示
const fromTime = computed(() => fmtMs(range.value?.[0]));
// 结束时间格式化，表头右侧展示"数据截止到什么时候"
const toTime = computed(() => fmtMs(range.value?.[1]));
// 涉及模块数：Set 去重 module 字段；rows 未加载时为 0
const moduleCount = computed(() => new Set(rows.value.map(r => r.module)).size);

// load —— 拉统计接口：把 range 拼成查询串，成功后同时更新汇总与分组表。
// 失败后果：未捕获异常会让页面停留在旧数据（首次为空卡），且无任何提示。
async function load() {
    // URLSearchParams 负责编码；range 可能被用户清空（length !== 2 时不传时间参数）
    const params = new URLSearchParams();
    // 检查时间范围是否有效（必须有两个值）
    if (range.value && range.value.length === 2) {
        // 设置起始时间参数
        params.set('fromMs', String(range.value[0]));
        // 设置结束时间参数
        params.set('toMs', String(range.value[1]));
    }
    // 模板串展开查询串；fetch + json 两步链式，解析失败会抛异常
    const st = await fetch(`${API}/stats?${params}`).then(r => r.json());
    // ok=false 通常是时间参数非法或后端聚合异常；这里静默保留旧数据
    if (st.ok) {
        // 更新汇总指标对象
        summary.value = st.summary || {};
        // 更新分组表数据
        rows.value = st.byModuleEvent || [];
    }
}

// onMounted：首次进入页面即按默认 7 天窗口加载
onMounted(load);
</script>

<style scoped>
/* 背景由 LogsLayout 提供，这里只做内容排版 */
.stat-root { padding: 16px 24px; height: 100%; overflow: auto; }
/* 页头：标题左、操作区右的两端对齐 */
.stat-header { display: flex; align-items: center; justify-content: space-between; margin-bottom: 16px; }
.stat-header h2 { margin: 0; font-size: 18px; }
.stat-actions { display: flex; align-items: center; gap: 8px; }
/* 卡片区与下方表格的垂直间隔 */
.stat-cards { margin-bottom: 24px; }
.stat-card { text-align: center; padding: 12px 0; }
/* 指标标签：灰色小字弱化，突出下方大数字 */
.stat-label { color: #94a3b8; font-size: 13px; margin-bottom: 8px; }
.stat-label .hint { display: block; font-size: 11px; color: #cbd5e1; }
/* 大数字：32px 加重，是卡片的视觉主体 */
.stat-value { font-size: 32px; font-weight: 600; color: #1e293b; }
/* 错误数专用红色，告警语义 */
.stat-value.error { color: #dc2626; }
/* 表格内错误次数 >0 的红色强调 */
.err { color: #dc2626; font-weight: 600; }
</style>
