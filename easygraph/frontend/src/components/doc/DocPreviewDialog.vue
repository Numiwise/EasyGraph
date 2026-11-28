<!--
  ============================================================================
  DocPreviewDialog.vue —— 解析结果预览与人工订正弹窗（F4）
  ============================================================================
  业务用途：
    教师上传 PDF / PPTX 之后，正式入库（跑 LLM 抽取、消耗额度）之前，
    可以先看看"解析出来的 Markdown 长什么样"，并把明显的 OCR 错字改掉。
    订正后的内容才是真正进图谱的那份。

  布局（左预览 / 右编辑）：
    左侧 —— MarkdownView 渲染出的**最终效果预览**（教师看到的就是入库后的样子）
    右侧 —— el-input textarea 的**可编辑 Markdown 源码**（订正 OCR 错字）

  顶部 —— 准入 / 保真两份校验报告的摘要（el-tag + el-descriptions），
           风格对齐 DocDetailView 的「解析与校验」页签。

  底部 —— 「确认入库」/「取消」。确认时把编辑后的全文通过 confirm 事件抛给父级。

  Props：
    visible   —— 弹窗开关
    markdown  —— 转换后的 Markdown（左侧预览 + 右侧编辑框的初值）
    reports   —— { admission, fidelity, metrics, engine } 两道闸门的报告
    loading   —— 预览请求进行中（遮住内容，避免闪空壳）
    error     —— 预览失败原因（红条展示；不阻断"直接上传"这条路）

  Emits：
    update:visible —— 关闭弹窗
    confirm(editedMarkdown) —— 教师点了"确认入库"，带上订正后的全文
    cancel           —— 教师点了"取消"，回到上传弹窗（可继续走"直接上传"）

  注意：本组件是**跨页面复用件**（components/ 目录），只放可复用结构；
        页面私有逻辑留在 views/doc/DocView.vue 里。
  ============================================================================
-->
<template>
  <el-dialog :model-value="visible" title="解析预览与人工订正" width="1080px"
             :close-on-click-modal="false" class="preview-dialog"
             @update:model-value="onDialogVisibleChange">
    <!-- 失败提示：预览失败不阻断上传，这里只做说明 -->
    <div v-if="error" class="pv-error">
      <span class="pv-error-icon">⚠️</span>
      <span class="pv-error-text">{{ error }}</span>
    </div>

    <!-- 加载态：遮住内容，避免看到半截空白 -->
    <div v-if="loading" class="pv-loading">正在解析预览，请稍候…</div>

    <!-- 主体 -->
    <div v-else class="pv-body">
      <!-- 顶部：校验报告摘要 -->
      <div class="pv-reports">
        <!-- 使用的转换器 -->
        <el-tag v-if="reports && reports.engine" type="info" size="small" effect="dark">
          转换引擎：{{ reports.engine }}
        </el-tag>
        <!-- 准入校验结论 -->
        <el-tag v-if="admission" :type="verdictTagType(admission.verdict)" size="small">
          准入校验：{{ verdictLabel(admission.verdict) }}
        </el-tag>
        <!-- 保真校验结论 -->
        <el-tag v-if="fidelity" :type="verdictTagType(fidelity.verdict)" size="small">
          保真校验：{{ verdictLabel(fidelity.verdict) }}
        </el-tag>
        <!-- 转换指标（字符量 / 表格数 / 公式数…） -->
        <el-descriptions v-if="metricItems.length" :column="4" border size="small" class="pv-metrics">
          <el-descriptions-item v-for="m in metricItems" :key="m.key" :label="m.label">
            {{ m.value }}
          </el-descriptions-item>
        </el-descriptions>
      </div>

      <!-- 致命发现：准入被拒 / 保真未过时，顶部给一条醒目的说明 -->
      <div v-if="fatalFindings.length" class="pv-fatal">
        <div v-for="(f, i) in fatalFindings" :key="i" class="pv-fatal-row">
          <el-tag type="danger" size="small" effect="dark">{{ severityLabel(f.severity) }}</el-tag>
          <span class="pv-fatal-reason">{{ f.reason }}</span>
          <span class="pv-fatal-msg">{{ f.message }}</span>
          <div v-if="f.hint" class="pv-fatal-hint">💡 {{ f.hint }}</div>
        </div>
      </div>

      <!-- 左预览 / 右编辑 -->
      <div class="pv-split">
        <!-- 左：渲染预览（教师看到的就是入库后的样子） -->
        <div class="pv-pane">
          <div class="pv-pane-title">📄 渲染预览（入库后的效果）</div>
          <div class="pv-preview">
            <!-- 没有内容时给一句提示，不渲染空壳 -->
            <div v-if="!edited.trim()" class="pv-empty">转换后没有内容可供预览。</div>
            <MarkdownView v-else :source="edited" />
          </div>
        </div>

        <!-- 右：可编辑的 Markdown 源码 -->
        <div class="pv-pane">
          <div class="pv-pane-title">
            ✏️ 订正后的 Markdown
            <span class="pv-pane-hint">（可直接修改 OCR 错字；确认入库后以这份为准）</span>
          </div>
          <el-input v-model="edited" type="textarea" :rows="20" resize="none"
                    class="pv-editor" placeholder="转换后的 Markdown 会显示在这里，可直接编辑" />
        </div>
      </div>
    </div>

    <template #footer>
      <el-button size="small" @click="onCancel">取消</el-button>
      <!-- 确认入库：把编辑后的全文抛给父级 -->
      <el-button size="small" type="primary" :loading="loading" :disabled="loading || !edited.trim()"
                 @click="onConfirm">
        确认入库
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup>
/* ============================================================
 * Imports
 * ============================================================ */
// ref 存响应式状态；watch 负责"弹窗打开 / markdown 变化"时同步编辑框初值
import { ref, computed, watch } from 'vue';
// MarkdownView：全站统一的 Markdown 渲染容器（公式 / 表格 / 代码高亮一致）
import MarkdownView from '../common/MarkdownView.vue';

/* ============================================================
 * Props / Emits 契约
 * ============================================================ */
const props = defineProps({
  // 弹窗开关；父组件用 v-model:visible 绑定
  visible: { type: Boolean, default: false },
  // 转换后的 Markdown（左预览 + 右编辑的初值）
  markdown: { type: String, default: '' },
  // 两道闸门的报告：{ admission, fidelity, metrics, engine }
  reports: { type: Object, default: null },
  // 预览请求进行中
  loading: { type: Boolean, default: false },
  // 预览失败原因（红条展示，不阻断上传）
  error: { type: String, default: '' }
});

// 对外事件：关闭 / 确认入库 / 取消
const emit = defineEmits(['update:visible', 'confirm', 'cancel']);

/* ============================================================
 * 响应式状态
 * ============================================================ */
// 编辑框里的内容（教师改过的就是这份）
const edited = ref('');

// markdown 变化时同步编辑框初值。
// 直接 watch markdown 而不是只在 visible 变 true 时同步：父组件可能先设
// markdown 再开弹窗（分两步），只 watch visible 会漏掉前者。
watch(() => props.markdown, (v) => { edited.value = v || ''; }, { immediate: true });

/* ============================================================
 * 派生数据
 * ============================================================ */
// 准入报告（可能是 null）
const admission = computed(() => (props.reports && props.reports.admission) || null);
// 保真报告（可能是 null）
const fidelity = computed(() => (props.reports && props.reports.fidelity) || null);

// 转换指标：只取"用户看得懂"的那几项（字符量 / 表格 / 公式 / 标题 / 覆盖率）。
// 后端可能回传几十个内部指标，全塞进 el-descriptions 会把弹窗撑爆。
const metricItems = computed(() => {
  // metrics 可能是 undefined
  const m = (props.reports && props.reports.metrics) || {};
  // 展示白名单：键 → 中文标签
  const wanted = [
    ['markdown_chars', '转换字符数'],
    ['source_chars', '原文字符数'],
    ['coverage_ratio', '内容覆盖率'],
    ['tables', '表格数'],
    ['formulas', '公式数'],
    ['headings', '标题数'],
    ['blocks', '内容块数']
  ];
  const out = [];
  for (const [key, label] of wanted) {
    // 值存在才展示（undefined / null 跳过）
    if (m[key] === undefined || m[key] === null) continue;
    out.push({ key, label, value: formatMetric(m[key]) });
  }
  return out;
});

// 致命发现：准入 / 保真两份报告里 severity=fatal 的条目。
// 只把致命项顶到最上面：WARN 级不影响入库，放进 details 里就够了。
const fatalFindings = computed(() => {
  const out = [];
  for (const r of [admission.value, fidelity.value]) {
    // 报告可能没有 findings
    const list = (r && r.findings) || [];
    for (const f of list) {
      // severity 为 fatal 的才顶上来
      if (f && f.severity === 'fatal') out.push(f);
    }
  }
  return out;
});

/* ============================================================
 * 工具函数（纯函数，不依赖响应式状态）
 * ============================================================ */
// 判定结果 → el-tag 的 type
// pass/accept → 绿；warn → 橙；reject/fail → 红；没有结论 → 灰
function verdictTagType(verdict) {
  const v = String(verdict || '').toLowerCase();
  if (v === 'pass' || v === 'accept' || v === 'ok') return 'success';
  if (v === 'warn' || v === 'warning') return 'warning';
  if (v === 'reject' || v === 'fail' || v === 'failed') return 'danger';
  return 'info';
}

// 判定结果 → 中文
function verdictLabel(verdict) {
  const v = String(verdict || '').toLowerCase();
  if (v === 'pass' || v === 'accept' || v === 'ok') return '通过';
  if (v === 'warn' || v === 'warning') return '有告警';
  if (v === 'reject' || v === 'fail' || v === 'failed') return '未通过';
  return verdict || '未知';
}

// severity → 中文
function severityLabel(severity) {
  const s = String(severity || '').toLowerCase();
  if (s === 'fatal') return '致命';
  if (s === 'warn' || s === 'warning') return '告警';
  return severity || '提示';
}

// 指标值格式化：比率转百分比，其余按数字/原样显示
function formatMetric(v) {
  // 比率类：0.83 → 83%
  if (typeof v === 'number' && v > 0 && v <= 1 && !Number.isInteger(v)) {
    return (v * 100).toFixed(0) + '%';
  }
  // 整数：加千分位更好读
  if (typeof v === 'number' && Number.isInteger(v)) {
    return v.toLocaleString('zh-CN');
  }
  return String(v);
}

/* ============================================================
 * 动作
 * ============================================================ */
// 弹窗右上角 X / 点击遮罩关闭：只抛关闭事件，不当作"取消"
function onDialogVisibleChange(v) {
  emit('update:visible', v);
}

// 取消：父组件据此回到上传弹窗，并可选择"直接上传"
function onCancel() {
  emit('cancel');
  emit('update:visible', false);
}

// 确认入库：把编辑后的全文抛给父级（父级拿它当 markdownOverride 随上传一起提交）
function onConfirm() {
  // 空内容没有意义：按钮已禁用，这里再挡一道（防止父组件直接调 emit）
  if (!edited.value.trim()) return;
  emit('confirm', edited.value);
  emit('update:visible', false);
}
</script>

<style scoped>
/* ============================================================
 * 样式区（风格对齐 DocDetailView 的「解析与校验」页签）
 * ============================================================ */

/* 失败提示条 */
.pv-error {
  display: flex; align-items: flex-start; gap: 8px;
  background: #fef2f2; border: 1px solid #fecaca; color: #b91c1c;
  padding: 10px 12px; border-radius: 8px; margin-bottom: 12px;
  font-size: 13px; line-height: 1.6;
}
.pv-error-icon { flex: 0 0 auto; }
.pv-error-text { flex: 1; word-break: break-word; }

/* 加载态 */
.pv-loading { text-align: center; padding: 60px 0; color: #64748b; font-size: 14px; }

/* 主体容器 */
.pv-body { display: flex; flex-direction: column; gap: 12px; }

/* 顶部报告区 */
.pv-reports { display: flex; flex-wrap: wrap; align-items: flex-start; gap: 8px; }
.pv-metrics { width: 100%; margin-top: 4px; }
.pv-metrics :deep(.el-descriptions__label) { width: 100px; color: #475569; font-weight: 600; }
.pv-metrics :deep(.el-descriptions__content) { color: #1f2937; }

/* 致命发现区 */
.pv-fatal {
  background: #fef2f2; border: 1px solid #fecaca; border-radius: 8px;
  padding: 10px 12px; display: flex; flex-direction: column; gap: 8px;
}
.pv-fatal-row { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; font-size: 13px; }
.pv-fatal-reason { font-weight: 700; color: #b91c1c; }
.pv-fatal-msg { color: #7f1d1d; }
.pv-fatal-hint { width: 100%; color: #92400e; font-size: 12px; }

/* 左右分栏：左预览 / 右编辑 */
.pv-split { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }
@media (max-width: 1100px) {
  /* 窄屏下改成上下堆叠，避免两栏都太窄 */
  .pv-split { grid-template-columns: 1fr; }
}

/* 单栏 */
.pv-pane { display: flex; flex-direction: column; min-width: 0; }
.pv-pane-title {
  font-size: 13px; font-weight: 700; color: #0f1a2a; margin-bottom: 6px;
  padding-left: 8px; border-left: 3px solid #6366f1;
}
.pv-pane-hint { font-weight: 500; color: #64748b; font-size: 12px; }

/* 左侧预览：固定高度 + 滚动，避免长文档把弹窗撑到无限高 */
.pv-preview {
  border: 1px solid #e2e8f0; border-radius: 8px; background: #f8fafc;
  padding: 12px 14px; height: 460px; overflow-y: auto; font-size: 14px;
}
.pv-empty { color: #94a3b8; font-size: 13px; padding: 20px 0; text-align: center; }

/* 右侧编辑框 */
.pv-editor { height: 460px; }
.pv-editor :deep(.el-textarea__inner) {
  height: 100%; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 13px; line-height: 1.7;
}
</style>
