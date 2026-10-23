<!--
  ChunkTraceView.vue —— 日志中心 · LLM 交互流水
  路由：/logs/trace?rid=xxx
  用例：从运行台账点某条链路进入，或从左侧导航直接进入
  显示：全部与 LLM 交互的流水（service_log：workflow/retriever/chat 等节点）
      若带 ?rid=xxx，则收敛到该 requestId 的详细事件时间线
  调用 API：GET /api/admin/log/llm（全量流水）+ GET /api/admin/log/trace/{rid}（单条详情）
-->
<!-- 模板部分开始 -->
<template>
  <!-- 整页根节点：背景由 LogsLayout 父组件提供，这里只管内容排版 -->
  <div class="trace-root">
    <!-- 页头：左侧标题显示当前 requestId，右侧"返回"按钮路由跳转 -->
    <header class="trace-header">
      <!-- rid 是 computed（基于 route.query.rid），URL 变化时标题自动跟随更新 -->
      <h2>🧭 LLM 交互流水{{ rid ? '：' + rid : '' }}</h2>
      <!-- 编程式跳转回台账列表；不带参数直接推路由，丢失查询串属预期 -->
      <el-button @click="$router.push('/logs/runtime')">返回运行台账</el-button>
    </header>

    <!-- 过滤条：按 requestId / module / event / message 过滤流水 -->
    <div class="trace-toolbar">
      <!-- 关键词输入框 -->
      <el-input v-model="keyword" placeholder="过滤：requestId / module / event / message"
                clearable style="width: 360px" @keyup.enter="loadAll" @clear="loadAll" />
      <!-- 查询按钮 -->
      <el-button type="primary" @click="loadAll">查询</el-button>
      <!-- 查看全部流水按钮（有 rid 时显示） -->
      <el-button v-if="rid" @click="clearRid">查看全部流水</el-button>
    </div>

    <!-- 时间线主体：v-if 保证只有 events 非空才渲染，否则落到 el-empty -->
    <el-timeline v-if="events.length">
      <!-- 每条日志事件一个时间线节点；:key 用索引即可（数据只增不改、无需复用状态） -->
      <el-timeline-item
          v-for="(e, i) in events" :key="i"
          :timestamp="fmtTime(e.at)"
          :type="e.level === 'ERROR' ? 'danger' : (e.level === 'WARN' ? 'warning' : 'primary')">
        <!-- 单条事件卡片：头部元信息 + 可选 message/payload/堆栈 -->
        <div class="trace-event">
          <!-- 头部行：级别 tag、模块名、事件名、耗时、token 进出量（有值才显示） -->
          <div class="trace-head">
            <!-- levelType 把 ERROR/WARN/INFO 映射到 el-tag 的语义色 -->
            <el-tag size="small" :type="levelType(e.level)">{{ e.level }}</el-tag>
            <!-- 模块名 -->
            <span class="trace-module">{{ e.module }}</span>
            <!-- 事件名 -->
            <span class="trace-event-name">{{ e.event }}</span>
            <!-- 耗时（有值才显示） -->
            <span v-if="e.durationMs" class="trace-dur">{{ e.durationMs }}ms</span>
            <!-- 输入 token 数（有值才显示） -->
            <span v-if="e.tokensIn" class="trace-tok">↑{{ e.tokensIn }}</span>
            <!-- 输出 token 数（有值才显示） -->
            <span v-if="e.tokensOut" class="trace-tok">↓{{ e.tokensOut }}</span>
            <!-- requestId 可点：点了就把流水收敛到这一条链路 -->
            <el-link v-if="e.requestId" size="small" @click="focusRid(e.requestId)">#{{ e.requestId }}</el-link>
          </div>
          <!-- 纯文本消息：事件级的补充说明（如"命中 12 条 chunk"） -->
          <div v-if="e.message" class="trace-msg">{{ e.message }}</div>
          <!-- payload 折叠区：<details> 原生折叠，避免大 JSON 撑爆页面 -->
          <details v-if="e.payload">
            <!-- 折叠标题 -->
            <summary>payload</summary>
            <!-- prettyJson 缩进美化；pre 保留换行，超长靠 CSS 滚动 -->
            <pre class="trace-pre">{{ prettyJson(e.payload) }}</pre>
          </details>
          <!-- 错误堆栈折叠区：只有异常事件才有 errorStack 字段 -->
          <details v-if="e.errorStack">
            <!-- 折叠标题 -->
            <summary class="err">错误堆栈</summary>
            <!-- 错误堆栈内容 -->
            <pre class="trace-pre err">{{ e.errorStack }}</pre>
          </details>
        </div>
      </el-timeline-item>
    </el-timeline>

    <!-- 空态：请求太旧被清理、或该环节没有埋点时展示，避免用户以为页面坏了 -->
    <el-empty v-else description="暂无 LLM 交互记录（可能 LLM 服务未推送日志，或被清理）" />
  </div>
</template>

<!-- 脚本部分开始 -->
<script setup>
// 导入 Vue 组合式 API
import { ref, onMounted, watch } from 'vue';
// 导入 Vue Router
import { useRoute, useRouter } from 'vue-router';
// 导入 Element Plus 消息组件
import { ElMessage } from 'element-plus';
// 导入工具函数
import { fmtTime, prettyJson, levelType } from '../../utils/format.js';

// 获取当前路由
const route = useRoute();
// 获取路由实例
const router = useRouter();
// 当前聚焦的 requestId
const rid = ref(route.query.rid || '');
// 过滤关键词
const keyword = ref('');
// 加载状态
const loading = ref(false);
// 事件列表
const events = ref([]);
// 原始行数据
const rows = ref([]);
// API 基础路径
const API = '/api/admin/log';

// 聚焦到指定 requestId
function focusRid(id) {
  // 空值检查
  if (!id) return;
  // 更新 rid
  rid.value = id;
  // 替换路由，带上 rid 参数
  router.replace({ path: '/logs/trace', query: { rid: id } });
  // 加载详情
  loadDetail();
}

// 清除 rid，查看全部流水
function clearRid() {
  // 清空 rid
  rid.value = '';
  // 替换路由，不带参数
  router.replace({ path: '/logs/trace' });
  // 加载全部流水
  loadAll();
}

// 加载指定 requestId 的详情
async function loadDetail() {
  // 没有 rid 则加载全部
  if (!rid.value) { loadAll(); return; }
  // 设置加载状态
  loading.value = true;
  // 请求与解析异常都要提示，所以包 try
  try {
    // 请求详情 API
    const resp = await fetch(`${API}/trace/${encodeURIComponent(rid.value)}`).then(r => r.json());
    // 成功则更新事件列表
    if (resp.ok) events.value = resp.events || [];
    // 失败则显示错误
    else ElMessage.error('加载失败：' + (resp.error || 'unknown'));
  // 网络层或解析异常
  } catch (e) {
    // 网络错误
    ElMessage.error('加载失败：' + e.message);
  // 收尾分支，必定执行
  } finally {
    // 结束加载状态
    loading.value = false;
  }
}

// 加载全部流水
async function loadAll() {
  // 设置加载状态
  loading.value = true;
  // 请求与解析异常都要提示，所以包 try
  try {
    // 构建查询参数
    const q = new URLSearchParams();
    // 限制 200 条
    q.set('limit', '200');
    // 关键词过滤
    if (keyword.value) q.set('keyword', keyword.value);
    // 请求全量流水 API
    const resp = await fetch(`${API}/llm?${q}`).then(r => r.json());
    // 成功则处理数据
    if (resp.ok) {
      // 提取行数据
      const list = resp.rows || [];
      // 映射为事件格式
      events.value = list.map(r => ({
        // 时间戳
        at: r.createdAt ? new Date(r.createdAt).getTime() : (r._ts || Date.now()),
        // 日志级别
        level: r.level || 'INFO',
        // 模块名
        module: r.module || 'service',
        // 事件名
        event: r.event || '',
        // 消息
        message: r.message || '',
        // 耗时
        durationMs: r.durationMs,
        // 请求 ID
        requestId: r.requestId,
        // 主题 ID
        topicId: r.topicId,
        // 文档 ID
        docId: r.docId,
        // 载荷
        payload: r.payload
      // 单条映射结束，map 收集成新数组
      }));
    // 业务失败分支
    } else {
      // 失败显示错误
      ElMessage.error(resp.error || '加载失败');
    }
  // 网络层或解析异常
  } catch (e) {
    // 网络错误
    ElMessage.error('加载失败：' + e.message);
  // 收尾分支，必定执行
  } finally {
    // 结束加载状态
    loading.value = false;
  }
}

// 监听路由参数 rid 变化
watch(() => route.query.rid, (v) => {
  // 更新 rid
  rid.value = v || '';
  // 有 rid 则加载详情
  if (rid.value) loadDetail();
  // 否则加载全部
  else loadAll();
});

// 组件挂载时加载数据
onMounted(() => {
  // 有 rid 则加载详情
  if (rid.value) loadDetail();
  // 否则加载全部
  else loadAll();
});
</script>

<!-- 样式部分开始 -->
<style scoped>
/* 背景由 LogsLayout 提供，这里只做内容排版 */
.trace-root { padding: 16px 24px; }
/* 页头：左右两端布局（标题 vs 返回按钮） */
.trace-header { display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px; }
/* 工具栏：横向排列 */
.trace-toolbar { display: flex; align-items: center; gap: 10px; margin-bottom: 16px; }
/* 单条事件卡片：浅底圆角，与时间线节点区分 */
.trace-event { background: #fafbfc; padding: 10px 14px; border-radius: 6px; }
/* 头部行：横向排列 tag/模块/事件名/耗时 */
.trace-head { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
/* 模块名样式 */
.trace-module { color: #6366f1; font-weight: 500; }
/* 事件名样式 */
.trace-event-name { color: #1e293b; }
/* 耗时与 token 数字：小号灰色弱化，避免喧宾夺主 */
.trace-dur, .trace-tok { color: #94a3b8; font-size: 12px; }
/* 消息样式 */
.trace-msg { color: #475569; font-size: 13px; margin: 6px 0; }
/* payload JSON 块：深底等宽字体，超长内容内部滚动 */
.trace-pre { background: #1e293b; color: #e2e8f0; padding: 10px; border-radius: 4px; font-size: 11.5px; max-height: 300px; overflow: auto; }
/* 错误堆栈块：红底红字，视觉上一眼识别为异常 */
.trace-pre.err { background: #4c1d1d; color: #fecaca; }
</style>
