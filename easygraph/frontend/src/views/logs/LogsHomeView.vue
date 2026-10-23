<!--
  ============================================================================
  LogsHomeView.vue —— 日志中心 · 总览页
  ============================================================================
  路由：/logs（LogsLayout 的子路由）

  用户需求原文：
    "日志里面最重要记录的是，两个时间，抽取和 AI 提问两种时间。
     汇报进度、主题、文档、等相关字段。两个时间应该分两个页面表达。
     日志首页显示总览统计和进入按钮。"

  因此这一页刻意做得很薄：只回答"系统最近怎么样"，然后把人送到两个子页。
  明细字段（进度 / 主题 / 文档 / 实体数…）全部留给子页，
  首页塞明细会让它从"入口页"退化成"又一张大表"。

  数据来源：GET /api/admin/log/overview
  ============================================================================
-->
<template>
  <div class="logs-home">
    <!-- 顶部栏：标题 + 数据截止时间 + 刷新 -->
    <header class="lh-bar">
      <div class="lh-title-wrap">
        <h2>📊 运行日志 · 总览</h2>
        <span class="lh-sub">两个关键时间：<b>抽取时间</b> 与 <b>AI 提问时间</b></span>
      </div>
      <div class="lh-actions">
        <span class="lh-updated">数据截止：{{ fmtTime(data.updatedAt) }}</span>
        <el-button size="small" :loading="loading" @click="load">刷新</el-button>
      </div>
    </header>

    <div v-if="loading && !loaded" class="lh-loading">加载中…</div>

    <!-- ============ 两个入口卡（核心） ============ -->
    <div class="lh-entries">
      <!-- 抽取时间入口 -->
      <button class="entry entry-extract" @click="go('/logs/extract')">
        <div class="entry-head">
          <span class="entry-icon">🧬</span>
          <div class="entry-titles">
            <div class="entry-name">抽取时间</div>
            <div class="entry-desc">上传 → 抽取完成，两个时间戳 + 耗时 + 进度</div>
          </div>
          <span class="entry-arrow">→</span>
        </div>
        <div class="entry-stats">
          <div class="stat">
            <div class="stat-v">{{ data.extract.total ?? '—' }}</div>
            <div class="stat-k">文档总数</div>
          </div>
          <div class="stat">
            <div class="stat-v ok">{{ data.extract.extracted ?? '—' }}</div>
            <div class="stat-k">已完成</div>
          </div>
          <div class="stat">
            <div class="stat-v" :class="{ bad: (data.extract.failed ?? 0) > 0 }">
              {{ data.extract.failed ?? '—' }}
            </div>
            <div class="stat-k">失败</div>
          </div>
          <div class="stat">
            <div class="stat-v">{{ fmtDur(data.extract.avgDurationMs) }}</div>
            <div class="stat-k">平均耗时</div>
          </div>
        </div>
        <div class="entry-foot">最近一次：{{ fmtTime(data.extract.lastAt) }}</div>
      </button>

      <!-- AI 提问时间入口 -->
      <button class="entry entry-qa" @click="go('/logs/qa')">
        <div class="entry-head">
          <span class="entry-icon">💬</span>
          <div class="entry-titles">
            <div class="entry-name">AI 提问时间</div>
            <div class="entry-desc">提问时间 + 问题 / 回答 + 命中实体与引用数</div>
          </div>
          <span class="entry-arrow">→</span>
        </div>
        <div class="entry-stats">
          <div class="stat">
            <div class="stat-v">{{ data.qa.total ?? '—' }}</div>
            <div class="stat-k">提问总数</div>
          </div>
          <div class="stat">
            <div class="stat-v">{{ data.qa.today ?? '—' }}</div>
            <div class="stat-k">今日提问</div>
          </div>
          <div class="stat">
            <div class="stat-v">—</div>
            <div class="stat-k">平均耗时</div>
          </div>
          <div class="stat">
            <div class="stat-v">{{ topicCountOf('qa') }}</div>
            <div class="stat-k">涉及主题</div>
          </div>
        </div>
        <div class="entry-foot">最近一次：{{ fmtTime(data.qa.lastAt) }}</div>
      </button>

      <!-- 管线监控入口 -->
      <button class="entry entry-pipeline" @click="go('/logs/pipeline')">
        <div class="entry-head">
          <span class="entry-icon">⚙️</span>
          <div class="entry-titles">
            <div class="entry-name">管线监控</div>
            <div class="entry-desc">抽取 / 回答两条管线的队列积压、阶段进度与失败原因</div>
          </div>
          <span class="entry-arrow">→</span>
        </div>
        <div class="entry-stats">
          <div class="stat">
            <div class="stat-v">{{ data.pipeline?.running ?? '—' }}</div>
            <div class="stat-k">运行中</div>
          </div>
          <div class="stat">
            <div class="stat-v">{{ data.pipeline?.queued ?? '—' }}</div>
            <div class="stat-k">排队中</div>
          </div>
          <div class="stat">
            <div class="stat-v ok">{{ data.pipeline?.done ?? '—' }}</div>
            <div class="stat-k">已完成</div>
          </div>
          <div class="stat">
            <div class="stat-v" :class="{ bad: (data.pipeline?.failed ?? 0) > 0 }">
              {{ data.pipeline?.failed ?? '—' }}
            </div>
            <div class="stat-k">失败</div>
          </div>
        </div>
        <div class="entry-foot">队列积压与阶段进度 · 点行展开看详情</div>
      </button>
    </div>

    <!-- ============ 按主题分布 ============ -->
    <div class="lh-breakdown">
      <!-- 抽取侧 -->
      <div class="bd-card">
        <div class="bd-title">🧬 抽取 · 按主题</div>
        <div v-if="(data.extract.topics || []).length === 0" class="bd-empty">还没有抽取记录</div>
        <div v-else class="bd-rows">
          <div v-for="t in data.extract.topics" :key="'e-' + t.topicId" class="bd-row"
               @click="goExtractOf(t.topicId)">
            <span class="bd-name">{{ t.title || t.topicId }}</span>
            <span class="bd-bar">
              <span class="bd-fill" :style="{ width: barWidth(t.count, data.extract.topics) }"></span>
            </span>
            <span class="bd-count">{{ t.count }}</span>
          </div>
        </div>
      </div>

      <!-- 提问侧 -->
      <div class="bd-card">
        <div class="bd-title">💬 提问 · 按主题</div>
        <div v-if="(data.qa.topics || []).length === 0" class="bd-empty">还没有提问记录</div>
        <div v-else class="bd-rows">
          <div v-for="t in data.qa.topics" :key="'q-' + t.topicId" class="bd-row"
               @click="goQaOf(t.topicId)">
            <span class="bd-name">{{ t.title || t.topicId }}</span>
            <span class="bd-bar">
              <span class="bd-fill qa" :style="{ width: barWidth(t.count, data.qa.topics) }"></span>
            </span>
            <span class="bd-count">{{ t.count }}</span>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
// ref 存加载态；reactive 存总览数据（入口卡直接绑定其字段）
import { ref, reactive, onMounted } from 'vue';
// 路由器：日志中心各子页之间同页签切换
import { useRouter } from 'vue-router';
// 命令式错误 toast：总览拉取失败必须提示，否则入口卡全是"—"无从判断原因
import { ElMessage } from 'element-plus';
// fmtTime 截止时间格式化；fmtDur 平均耗时格式化
import { fmtTime, fmtDur } from '../../utils/format.js';

/* 必须带 /api 前缀：nginx 只代理 /api/，否则会拿到 SPA 的 index.html。 */
const API = '/api/admin/log';

// 路由实例：所有跳转都复用它
const router = useRouter();
// loading 驱动刷新按钮转圈；loaded 区分"从未加载成功"和"已加载"（控制首屏 loading 文案）
const loading = ref(false);
// 是否已经成功加载过一次：为 false 时首屏显示加载文案，而不是一片"—"
const loaded = ref(false);
/*
 * 总览数据。初始值全空字符串而不是 0 —— 这样"还没加载"和"真的是 0"
 * 在界面上能区分开（0 会渲染成数字 0，空串渲染成"—"）。
 */
// pipeline 存管线状态计数（单独异步拉，失败时保持 null → 模板显示 "—"）
const data = reactive({ extract: {}, qa: {}, pipeline: null, updatedAt: null });

// load —— 拉总览接口：填充 extract/qa 数据；管线计数再单独拉一次（不属于 admin/log 域）。
// 失败后果：不提示的话入口卡全显示"—"，用户无法分辨"没数据"还是"加载坏了"。
async function load() {
  // 先亮加载态，刷新按钮立刻转圈
  loading.value = true;
  // 请求与解析异常都要提示，否则入口卡全是"—"看不出原因
  try {
    // 拉总览接口，一次拿抽取/问答两侧的统计与主题分布
    const resp = await fetch(`${API}/overview`).then(r => r.json());
    // 业务失败：后端会带 error 文案
    if (!resp.ok) {
      // 提示失败原因，没给就用通用文案
      ElMessage.error(resp.error || '总览加载失败');
      // 提前结束，不要让后面的赋值把空数据当成有效结果
      return;
    }
    // Object.assign 整体替换字段；|| {} 兜底防后端字段缺失导致模板取值报错
    Object.assign(data, { extract: resp.extract || {}, qa: resp.qa || {}, updatedAt: resp.updatedAt });
    // 标记已成功加载：首屏"加载中"文案切走
    loaded.value = true;
    // 管线状态计数：单独从 /api/pipeline/queue 拉（不属于 admin/log 域）
    // 独立 fire-and-forget：失败静默（catch 空），不影响主数据展示
    fetch('/api/pipeline/queue').then(r => r.json()).then(d => {
      // 只在这个附属请求成功且带 statusCounts 时才覆盖，避免把已有计数清空
      if (d && d.statusCounts) data.pipeline = d.statusCounts;
    // 附属请求失败静默：管线卡片保持"—"，不影响主数据
    }).catch(() => {});
  // 网络或解析失败
  } catch (e) {
    // 带上异常信息，方便判断是网络还是后端问题
    ElMessage.error('总览加载失败：' + e.message);
  // 收尾分支，必定执行
  } finally {
    // finally 保证 loading 复位，否则刷新按钮永久转圈
    loading.value = false;
  }
}

/* 页面内跳转（日志中心子路由之间同页签切换，保持"在日志里"的连续感）。 */
function go(path) {
  // router.push 走 history API，不整页刷新，左侧导航高亮跟着路由走
  router.push(path);
}
// 带主题过滤跳抽取明细页（点击"按主题"行触发）
function goExtractOf(topicId) {
  // query 里带 topicId，明细页 setup 时回填到筛选条件
  router.push({ path: '/logs/extract', query: { topicId } });
}
// 带主题过滤跳提问明细页
function goQaOf(topicId) {
  // 同上，落到问答台账并按主题预筛
  router.push({ path: '/logs/qa', query: { topicId } });
}

// 某侧（extract/qa）涉及主题数：topics 数组长度，未加载时返回 0
function topicCountOf(side) {
  // 该侧或 topics 缺失时按空数组算长度，避免取 length 报错
  return ((data[side] && data[side].topics) || []).length;
}

/* 条形图宽度：按当前列表里的最大值归一化，最长那根占满。 */
// max 兜底 1 防除零；count 也兜底防 undefined 传入产生 NaN%
function barWidth(count, list) {
  // 先找出列表里最大计数（至少为 1，避免全 0 时除以 0）
  const max = Math.max(1, ...(list || []).map(t => t.count || 0));
  // 换算成百分比字符串，直接绑到条形的 width 样式
  return Math.round(((count || 0) / max) * 100) + '%';
}

// onMounted：进入页面即拉一次总览（之后只能手动点刷新）
onMounted(load);
</script>

<style scoped>
/* 背景由 LogsLayout 提供（三层径向渐变），这里只做内容排版 */
.logs-home {
  width: 100%; height: 100%;
  overflow: auto;
  padding: 18px 28px 32px;
  box-sizing: border-box;
}

/* ---------- 顶部栏 ---------- */
.lh-bar {
  max-width: 1280px; margin: 0 auto 16px;
  display: flex; align-items: center; justify-content: space-between; gap: 16px;
}
.lh-title-wrap { display: flex; align-items: baseline; gap: 12px; }
.lh-bar h2 { margin: 0; font-size: 22px; color: #0f1a2a; }
.lh-sub { font-size: 13px; color: #6b7a8f; }
.lh-sub b { color: #1f6feb; font-weight: 600; }
.lh-actions { display: flex; align-items: center; gap: 12px; }
.lh-updated { font-size: 12px; color: #7b8899; }

.lh-loading { text-align: center; padding: 60px 0; color: #64748b; }

/* ---------- 两个入口卡 ---------- */
.lh-entries {
  max-width: 1280px; margin: 0 auto 16px;
  display: grid; grid-template-columns: repeat(auto-fit, minmax(420px, 1fr)); gap: 14px;
}
.entry {
  display: block; width: 100%; text-align: left; cursor: pointer;
  padding: 18px 20px 14px;
  background: rgba(255, 255, 255, 0.86);
  border: 1px solid rgba(255, 255, 255, 0.95);
  border-radius: 16px;
  box-shadow: 0 8px 24px rgba(15, 26, 42, 0.08);
  transition: transform .16s ease, box-shadow .16s ease;
}
.entry:hover {
  transform: translateY(-2px);
  box-shadow: 0 14px 32px rgba(15, 26, 42, 0.14);
}
.entry-extract { border-top: 4px solid #9333ea; }
.entry-qa { border-top: 4px solid #1f6feb; }
.entry-pipeline { border-top: 4px solid #f59e0b; }

.entry-head { display: flex; align-items: center; gap: 12px; margin-bottom: 14px; }
.entry-icon { font-size: 26px; }
.entry-titles { flex: 1; min-width: 0; }
.entry-name { font-size: 18px; font-weight: 800; color: #0f1a2a; }
.entry-desc { font-size: 12.5px; color: #7b8899; margin-top: 2px; }
.entry-arrow { font-size: 20px; color: #94a3b8; }

.entry-stats { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; }
.stat { text-align: center; padding: 8px 4px; background: rgba(255, 255, 255, 0.7); border-radius: 10px; }
.stat-v { font-size: 22px; font-weight: 700; color: #0f1a2a; font-variant-numeric: tabular-nums; }
.stat-v.ok { color: #059669; }
.stat-v.bad { color: #dc2626; }
.stat-k { font-size: 11.5px; color: #7b8899; margin-top: 2px; }

.entry-foot {
  margin-top: 12px; padding-top: 10px;
  border-top: 1px dashed #e3e9f2;
  font-size: 12px; color: #94a3b8;
}

/* ---------- 按主题分布 ---------- */
.lh-breakdown {
  max-width: 1280px; margin: 0 auto;
  display: grid; grid-template-columns: repeat(auto-fit, minmax(380px, 1fr)); gap: 14px;
}
.bd-card {
  padding: 16px 18px;
  background: rgba(255, 255, 255, 0.8);
  border: 1px solid rgba(255, 255, 255, 0.9);
  border-radius: 14px;
  box-shadow: 0 6px 18px rgba(15, 26, 42, 0.06);
}
.bd-title {
  font-size: 14px; font-weight: 700; color: #0f1a2a;
  padding-left: 9px; position: relative; margin-bottom: 12px;
}
.bd-title::before {
  content: ''; position: absolute; left: 0; top: 2px; bottom: 2px;
  width: 4px; border-radius: 2px;
  background: linear-gradient(180deg, #1f6feb, #9333ea);
}
.bd-empty { font-size: 12.5px; color: #94a3b8; padding: 14px 0; text-align: center; }
.bd-rows { display: flex; flex-direction: column; gap: 8px; }
.bd-row {
  display: grid; grid-template-columns: 130px 1fr 42px;
  align-items: center; gap: 10px;
  cursor: pointer; padding: 4px 6px; border-radius: 8px;
}
.bd-row:hover { background: rgba(255, 255, 255, 0.9); }
.bd-name {
  font-size: 12.5px; color: #334155;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.bd-bar { height: 8px; background: #eef2f7; border-radius: 4px; overflow: hidden; }
.bd-fill { display: block; height: 100%; background: linear-gradient(90deg, #9333ea, #d946ef); border-radius: 4px; }
.bd-fill.qa { background: linear-gradient(90deg, #1f6feb, #38bdf8); }
.bd-count { font-size: 12.5px; font-weight: 700; color: #0f1a2a; text-align: right; }

@media (max-width: 900px) {
  .entry-stats { grid-template-columns: repeat(2, 1fr); }
}
</style>