<!--
  AdminLogsView.vue —— 日志中心 · 运行台账
  路由：/logs/runtime（LogsLayout 子路由）
  用途：所有 Java + Python LLM 服务的日志集中查询
  功能：
    - 时间范围筛选（默认 1h）
    - 按 module / event / level 过滤
    - 全文检索（message + payload）
    - 单条详情抽屉（含完整 payload + 错误堆栈）
    - "按 requestId 追溯"按钮：在抽屉内展示该 requestId 的事件时间线
    - 进入统计视图（左侧导航"汇总统计"）
-->
<template>
  <!-- 整页根节点：背景由 LogsLayout 提供，这里只管内容排版与内部滚动 -->
  <div class="log-root">
    <!-- 页头：标题 + 管线监控入口 + 右侧统计 chips -->
    <header class="log-header">
      <h2>📋 运行台账</h2>
      <!-- 跳管线监控页：编程式跳转，同页签保持语境 -->
      <el-button size="small" type="primary" plain :icon="'Connection'"
                 class="pipe-entry" @click="$router.push('/logs/pipeline')">
        管线监控
      </el-button>
      <!-- 统计 chips：遍历 summary 对象（key=指标名 value=数值），margin-left:auto 推到最右 -->
      <div class="log-stat-chips">
        <el-tag v-for="(v, k) in summary" :key="k" effect="plain" size="small">
          {{ k }}: {{ v }}
        </el-tag>
      </div>
    </header>

    <!-- 过滤栏：inline 表单；各 v-model 双向绑定 filter 字段，点查询才生效 -->
    <el-form :inline="true" class="log-filter" size="small">
      <!-- 时间范围：value-format="x" 让 v-model 直接拿毫秒时间戳 -->
      <el-form-item label="时间">
        <el-date-picker v-model="range" type="datetimerange" range-separator="至"
            value-format="x" :shortcuts="shortcuts" style="width:340px" />
      </el-form-item>
      <!-- 模块下拉：数据源 modules 来自当前页结果去重（后端不提供枚举接口） -->
      <el-form-item label="模块">
        <el-select v-model="filter.module" clearable placeholder="全部" style="width:160px">
          <el-option v-for="m in modules" :key="m" :value="m" :label="m" />
        </el-select>
      </el-form-item>
      <!-- 事件下拉：filterable 可输入过滤，事件种类多时快速定位 -->
      <el-form-item label="事件">
        <el-select v-model="filter.event" clearable filterable placeholder="全部" style="width:200px">
          <el-option v-for="e in events" :key="e" :value="e" :label="e" />
        </el-select>
      </el-form-item>
      <!-- 级别下拉：写死四档，后端按精确值过滤 -->
      <el-form-item label="级别">
        <el-select v-model="filter.level" clearable placeholder="全部" style="width:100px">
          <el-option v-for="l in ['INFO','WARN','ERROR','DEBUG']" :key="l" :value="l" :label="l" />
        </el-select>
      </el-form-item>
      <!-- 关键字：后端对 message + payload 做全文匹配 -->
      <el-form-item label="关键字">
        <el-input v-model="filter.keyword" placeholder="prompt/response/LLM..." clearable style="width:200px" />
      </el-form-item>
      <!-- 操作按钮：查询/刷新同调 load；统计跳汇总页 -->
      <el-form-item>
        <el-button type="primary" :icon="'Search'" @click="load">查询</el-button>
        <el-button :icon="'Refresh'" @click="load">刷新</el-button>
        <el-button :icon="'DataAnalysis'" @click="$router.push('/logs/stats')">统计</el-button>
      </el-form-item>
    </el-form>

    <!-- 列表：行点击开详情抽屉；cursor:pointer 提示可点 -->
    <el-table :data="rows" stripe border size="small" v-loading="loading"
              empty-text="暂无日志" @row-click="openDetail" style="cursor:pointer">
      <!-- 时间列：fmtTime 格式化 -->
      <el-table-column prop="createdAt" label="时间" width="170">
        <template #default="{row}">{{ fmtTime(row.createdAt) }}</template>
      </el-table-column>
      <!-- 级别列：tag 语义色（levelType 映射 ERROR→danger 等） -->
      <el-table-column prop="level" label="级别" width="80">
        <template #default="{row}">
          <el-tag :type="levelType(row.level)" size="small">{{ row.level }}</el-tag>
        </template>
      </el-table-column>
      <!-- 模块/事件：纯文本列 -->
      <el-table-column prop="module" label="模块" width="120" />
      <el-table-column prop="event" label="事件" width="150" />
      <!-- 主题列：可点跳主题页；@click.stop 防止触发行点击 -->
      <el-table-column label="主题" width="160" show-overflow-tooltip>
        <template #default="{row}">
          <el-link v-if="row.topicId" @click.stop="goTopic(row.topicId)">
            {{ row.topicTitle || row.topicId }}
          </el-link>
          <span v-else>—</span>
        </template>
      </el-table-column>
      <!-- 消息列：主内容区，超长省略 + tooltip -->
      <el-table-column prop="message" label="消息" min-width="240" show-overflow-tooltip />
      <!-- 耗时列：null 显示为空，避免出现 "nullms" -->
      <el-table-column prop="durationMs" label="耗时ms" width="90">
        <template #default="{row}">{{ row.durationMs != null ? row.durationMs : '' }}</template>
      </el-table-column>
      <!-- 操作列：详情 + 追溯（只有带 requestId 的行才显示追溯按钮） -->
      <el-table-column label="操作" width="120">
        <template #default="{row}">
          <el-button size="small" link @click.stop="openDetail(row)">详情</el-button>
          <el-button size="small" link v-if="row.requestId" @click.stop="trace(row.requestId)">追溯</el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 详情抽屉：两种模式（普通台账详情 / requestId 追溯时间线） -->
    <el-drawer v-model="detailVisible" :title="detailTitle" size="60%">
      <!-- 模式 A：追溯时间线 -->
      <div v-if="detail && detail._trace" class="log-detail">
        <el-empty v-if="detail._trace.length === 0" description="该 requestId 没有事件记录" />
        <el-timeline v-else>
          <el-timeline-item
            v-for="(ev, i) in detail._trace" :key="i"
            :timestamp="fmtTime(ev.at)"
            :type="levelType(ev.level)"
            placement="top">
            <div class="tl-head">
              <el-tag size="small" :type="levelType(ev.level)">{{ ev.level }}</el-tag>
              <strong>{{ ev.module }} / {{ ev.event }}</strong>
              <span v-if="ev.progress != null" class="tl-progress">{{ ev.progress }}%</span>
            </div>
            <div class="tl-msg">{{ ev.message }}</div>
            <el-collapse v-if="ev.payload">
              <el-collapse-item title="payload">
                <pre class="log-pre">{{ prettyJson(ev.payload) }}</pre>
              </el-collapse-item>
            </el-collapse>
          </el-timeline-item>
        </el-timeline>
      </div>

      <!-- 模式 B：单条台账详情 -->
      <div v-else-if="detail" class="log-detail">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="时间">{{ fmtTime(detail.createdAt) }}</el-descriptions-item>
          <el-descriptions-item label="级别"><el-tag :type="levelType(detail.level)">{{ detail.level }}</el-tag></el-descriptions-item>
          <el-descriptions-item label="模块">{{ detail.module }}</el-descriptions-item>
          <el-descriptions-item label="事件">{{ detail.event }}</el-descriptions-item>
          <el-descriptions-item label="主题">
            <el-link v-if="detail.topicId" @click="goTopic(detail.topicId)">
              {{ detail.topicTitle || detail.topicId }}
            </el-link>
            <span v-else>—</span>
          </el-descriptions-item>
          <el-descriptions-item label="文档">
            <el-link v-if="detail.id && detail.module === 'extract'" @click="goDoc(detail.id)">
              {{ detail.filename || detail.docId || detail.id }}
            </el-link>
            <span v-else>{{ detail.filename || detail.docId || '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="requestId" :span="2">
            <el-link v-if="detail.requestId" @click="trace(detail.requestId)">{{ detail.requestId }}</el-link>
            <span v-else>—</span>
          </el-descriptions-item>
          <el-descriptions-item label="耗时">{{ detail.durationMs != null ? detail.durationMs + 'ms' : '—' }}</el-descriptions-item>
          <el-descriptions-item label="缩略">
            <span v-if="detail.module === 'extract'">该文档抽取台账</span>
            <span v-else-if="detail.module === 'qa'">一次问答的检索路径</span>
            <span v-else-if="detail.module === 'ingest'">一次上传流水线</span>
            <span v-else>会话</span>
          </el-descriptions-item>
        </el-descriptions>
        <h4>消息</h4>
        <pre class="log-pre">{{ detail.message }}</pre>
        <template v-if="detail.extractPrompt">
          <h4>本次抽取使用的提示词（快照）</h4>
          <pre class="log-pre">{{ detail.extractPrompt }}</pre>
        </template>
        <h4>Payload（JSON）</h4>
        <pre class="log-pre">{{ prettyJson(detail.payload) }}</pre>
        <h4 v-if="detail.answer">AI 回答</h4>
        <pre v-if="detail.answer" class="log-pre">{{ detail.answer }}</pre>
        <h4 v-if="detail.errorStack">错误堆栈</h4>
        <pre v-if="detail.errorStack" class="log-pre error">{{ detail.errorStack }}</pre>
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
// ref 存列表/过滤/详情状态，reactive 存筛选条件（v-model 双向绑定需要）
import { ref, reactive, onMounted } from 'vue';
// 路由器：少数需要同页签跳转的场景用（其余走 openTab 新页签）
import { useRouter } from 'vue-router';
// 命令式 toast：加载/详情失败必须可见提示
import { ElMessage } from 'element-plus';
// 复用格式化与跳转工具：时间、JSON 美化、级别配色、新开页签
import { fmtTime, openTab, prettyJson, levelType } from '../../utils/format.js';

// 路由实例
const router = useRouter();
/*
 * 后端接口前缀 —— 必须带 /api。
 * 原因：frontend/nginx.conf 只把 `/api/` 反向代理到 backend:11450，
 * 其它路径一律 try_files 回落 index.html。若写成 '/admin/log'，
 * 浏览器拿到的是 HTML，`.json()` 会直接抛错。
 */
const API = '/api/admin/log';

// ===== 状态 =====
// 时间范围默认最近 1 小时（台账高频，太长窗口首屏慢）
const range = ref([Date.now() - 3600_000, Date.now()]);
// 快捷窗口选项：value 是函数，点击时才求值保证用"当前时刻"
// 每个选项的 value 都是"调用时才取 Date.now()"，避免页面开着久了窗口过期
const shortcuts = [
    // 最近 1 小时：默认窗口，台账高频时首屏最快
    { text: '最近 1 小时', value: () => [Date.now() - 3600_000, Date.now()] },
    // 最近 24 小时
    { text: '最近 24 小时', value: () => [Date.now() - 86_400_000, Date.now()] },
    // 最近 7 天
    { text: '最近 7 天', value: () => [Date.now() - 7 * 86_400_000, Date.now()] },
// 快捷选项数组结束，交给 el-date-picker 的 shortcuts
];
// 筛选条件（reactive 才能让各 v-model 双向绑定）
const filter = reactive({ module: '', event: '', level: '', keyword: '' });
// 台账行 / 加载态 / 统计 chips / 下拉枚举（由结果集去重得出）
const rows = ref([]);
// 表格加载遮罩，请求结束后必须在 finally 复位
const loading = ref(false);
// 顶部统计 chips：LLM 调用数 / Token 总数 / 错误数
const summary = ref({});
// 模块下拉选项：从本次结果集里去重收集
const modules = ref([]);
// 事件下拉选项：同样从结果集里去重收集
const events = ref([]);

// 详情
// 详情抽屉显隐
const detailVisible = ref(false);
// 当前详情对象：普通台账详情或追溯时间线都塞这里
const detail = ref(null);
/*
 * 标题必须是 ref 而不是 computed。
 * 之前写成 computed(() => detail.value ? ... : '详情')，
 * 但 trace() 里有 `detailTitle.value = ...` —— 给只读的 computed 赋值
 * 在运行时会被 Vue 警告并静默丢弃，导致"追溯"时标题永远显示旧内容。
 */
const detailTitle = ref('详情');

// ===== 加载 =====
// load —— 主查询：拼过滤参数拉台账列表 + 顺便拉统计 chips。
// 失败后果：弹错并保留旧数据；不 finally 复位 loading 会永久遮罩表格。
async function load() {
    // 设置加载状态，显示表格加载遮罩
    loading.value = true;
    // 请求与解析异常都要弹提示，因此整段包 try
    try {
        // 逐项追加非空过滤条件；limit 固定 200 控制响应体大小
        const params = new URLSearchParams();
        // 如果模块筛选有值，添加到查询参数
        if (filter.module) params.set('module', filter.module);
        // 如果事件筛选有值，添加到查询参数
        if (filter.event) params.set('event', filter.event);
        // 如果级别筛选有值，添加到查询参数
        if (filter.level) params.set('level', filter.level);
        // 如果关键字筛选有值，添加到查询参数
        if (filter.keyword) params.set('keyword', filter.keyword);
        // 如果时间范围有效（有两个值），添加时间参数
        if (range.value && range.value.length === 2) {
            // 设置起始时间
            params.set('fromMs', String(range.value[0]));
            // 设置结束时间
            params.set('toMs', String(range.value[1]));
        }
        // 限制返回条数为 200 条
        params.set('limit', '200');
        // 发送请求获取台账列表
        const resp = await fetch(`${API}?${params}`).then(r => r.json());
        // 请求成功则处理数据
        if (resp.ok) {
            // 更新台账行数据
            rows.value = resp.rows || [];
            // 收集所有出现过的 module / event
            // Set 去重 + filter(Boolean) 剔除空值，作为下拉数据源
            modules.value = [...new Set(rows.value.map(r => r.module).filter(Boolean))];
            // 同样处理事件列表
            events.value  = [...new Set(rows.value.map(r => r.event).filter(Boolean))];
        }
        // 顺便拉统计
        // range 可能被清空 → 兜底 1 小时窗口
        const st = await fetch(`${API}/stats?fromMs=${range.value?.[0] || Date.now() - 3600_000}`).then(r => r.json());
        // 统计请求成功则更新 chips
        if (st.ok) {
            // ?? 0 兜底：后端缺字段时 chips 显示 0 而不是 undefined
            summary.value = {
                // LLM 调用次数
                'LLM 调用': st.summary?.llmCallCount ?? 0,
                // Token 累计消耗
                'Token 总数': st.summary?.llmTokenSum ?? 0,
                // 错误条数，异常时用来判断要不要下钻
                '错误数': st.summary?.errorCount ?? 0,
            // 统计对象组装完，赋给 summary 触发 chips 刷新
            };
        }
    // 网络错误或解析失败
    } catch (e) {
        // 网络错误或解析失败，显示错误提示
        ElMessage.error('加载失败：' + e.message);
    // 收尾分支，必定执行
    } finally {
        // 无论成功失败，都关闭加载遮罩
        loading.value = false;
    }
}

// openDetail —— 按台账 id 拉完整记录（列表行是裁剪过的，payload 全文在详情接口）。
// 失败后果：不 catch 会静默失败，用户点行没反应误以为页面卡死。
async function openDetail(row) {
    // 单条详情请求失败要有提示，避免点行像没反应
    try {
        // 发送请求获取台账详情（payload 全文在详情接口）
        const resp = await fetch(`${API}/${row.id}`).then(r => r.json());
        // 请求成功则更新详情数据
        if (resp.ok) {
            // 保存详情记录
            detail.value = resp.entry;
            // 标题写 ref（见上方注释：computed 只读不可赋值）
            detailTitle.value = `台账详情 · ${resp.entry.module} · ${resp.entry.id}`;
            // 打开详情抽屉
            detailVisible.value = true;
        // 业务失败：记录可能已被清理
        } else {
            // 未找到该台账记录
            ElMessage.warning(resp.error || '未找到该台账记录');
        }
    // 网络或解析失败
    } catch (e) {
        // 网络错误或解析失败
        ElMessage.error('详情失败：' + e.message);
    }
}

// trace —— 在抽屉里渲染某 requestId 的全部事件时间线（复用 detail 的 _trace 标记区分模式）
function trace(rid) {
    // 空值检查
    if (!rid) return;
    // 在当前 drawer 里展示该 requestId 的所有事件（时间线）
    // 注意：这里没包 try/catch，网络异常时 Promise 拒绝 → unhandled rejection，
    // 表现为点击追溯无反应（依赖浏览器控制台才可见）。
    fetch(`${API}/trace/${encodeURIComponent(rid)}`).then(r => r.json()).then(resp => {
        // 请求成功则处理数据
        if (resp.ok) {
            // _trace 字段驱动模板走"模式 A：追溯时间线"分支
            detail.value = { requestId: rid, _trace: resp.events || [] };
            // 设置抽屉标题，显示事件数量
            detailTitle.value = `请求追溯: ${rid}（${resp.count} 条事件）`;
            // 打开抽屉
            detailVisible.value = true;
        // 后端没给事件或请求被拒
        } else {
            // 追溯失败
            ElMessage.warning(resp.error || '追溯失败');
        }
    });
}

// ===== 工具 =====
/*
 * 台账行 → 业务页面的跳转（用户需求："里面可以各种跳转看到"）。
 *   - 主题：台账 topicId → 主题详情页 /topic/{id}
 *   - 文档：extract 台账的 id 就是 topic_file 主键 → 文档详情页 /doc/{id}
 * 两处都用新页签打开，避免用户丢掉当前的筛选条件。
 */
function goTopic(topicId) {
    // 空值检查
    if (!topicId) return;
    // 跳转到主题详情页，新页签打开
    openTab('/topic/' + encodeURIComponent(topicId));
}
// 台账行 → 文档详情：extract 台账的 id 即 topic_file 主键
function goDoc(fileId) {
    // 空值检查
    if (!fileId) return;
    // 跳转到文档详情页，新页签打开
    openTab('/doc/' + encodeURIComponent(fileId));
}

// onMounted：进入页面按默认 1 小时窗口加载
onMounted(load);
</script>

<style scoped>
/* 背景由 LogsLayout 提供，这里只做内容排版 */
.log-root { padding: 16px 24px; height: 100%; overflow: auto; }
.log-header { display: flex; align-items: center; gap: 16px; margin-bottom: 12px; }
.log-header h2 { margin: 0; font-size: 18px; }
.log-header .pipe-entry { margin-left: -6px; }
.log-stat-chips { display: flex; gap: 8px; margin-left: auto; flex-wrap: wrap; }
.log-filter { background: #fafbfc; padding: 12px 16px; border-radius: 6px; margin-bottom: 12px; }
.log-pre {
    background: #1e293b; color: #e2e8f0; padding: 12px;
    border-radius: 4px; font-size: 12px; line-height: 1.6;
    white-space: pre-wrap; word-break: break-word; max-height: 400px; overflow: auto;
}
.log-pre.error { background: #4c1d1d; color: #fecaca; }
.log-detail h4 { margin: 16px 0 8px; font-size: 13px; color: #475569; }
/* 追溯时间线里每一步的小标题行 */
.tl-head { display: flex; align-items: center; gap: 8px; font-size: 13px; }
.tl-progress { color: #64748b; font-size: 12px; }
.tl-msg { margin: 4px 0 6px; color: #334155; font-size: 13px; line-height: 1.6; white-space: pre-wrap; }
</style>
