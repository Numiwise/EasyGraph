<!--
  ============================================================================
  DocInfoDialog.vue —— 文档"概览"弹窗（跨视图复用）
  ============================================================================
  业务（用户最新要求）：
    "文档管理页……概览出来弹窗字体很小……只需要概览主题、子主题、段落、实体数、关系数"，
    且"主题洞察的文档列表……没了概览"。
    → 把 DocView 的概览弹窗抽成共享组件，文档管理页 / 主题洞察页共用同一份美术。

  数据：GET /api/docs/{id}/info
    - file / topic / subTopicName / subTopicDescription / entityCount / relationCount / track / references

  用法：
    <DocInfoDialog v-model="open" :doc-id="currentDocId" />

  Props：
    modelValue —— 弹窗开关（v-model）
    docId      —— 文档 id（topic_file 主键）
  Emits：
    update:modelValue —— 关闭弹窗
    openDoc           —— 点了文档详情（父组件决定跳转）
  ============================================================================
-->
<template>
  <el-dialog :model-value="modelValue" title="文档概览" width="640px"
             :close-on-click-modal="false" class="info-dialog"
             @update:model-value="$emit('update:modelValue', $event)">
    <div v-if="loading" class="info-loading">加载中…</div>
    <div v-else-if="info && info.file" class="info-body">
      <!-- 顶部：文件名 + 状态胶囊 -->
      <div class="info-head">
        <div class="info-name">{{ info.file.filename }}</div>
        <span :class="['status', 's-' + info.file.status]">{{ statusText(info.file.status) }}</span>
      </div>

      <!-- 主体：6 字段网格（主题 / 子主题 / 段落 / 实体 / 关系 / 格式），每格渐变顶边 -->
      <div class="info-cells">
        <div class="ic-cell">
          <div class="ic-lbl">📂 主题</div>
          <div class="ic-val">{{ info.topic ? info.topic.title : info.file.topicId }}</div>
          <div v-if="info.topic && info.topic.description" class="ic-sub">{{ info.topic.description }}</div>
        </div>
        <div class="ic-cell">
          <div class="ic-lbl">📑 子主题</div>
          <div class="ic-val">
            <span v-if="info.subTopicName">{{ info.subTopicName }}</span>
            <span v-else class="dim">未细分（主题总图）</span>
          </div>
          <div v-if="info.subTopicDescription" class="ic-sub">{{ info.subTopicDescription }}</div>
        </div>
        <div class="ic-cell ic-cnt">
          <div class="ic-lbl">📝 段落</div>
          <div class="ic-val big">{{ info.file.chunksCount || 0 }}</div>
          <div class="ic-sub">抽取到的段落数</div>
        </div>
        <div class="ic-cell ic-cnt">
          <div class="ic-lbl">🧩 实体</div>
          <div class="ic-val big">
            <template v-if="(info.entityCount ?? info.file.entityCount) != null">{{ info.entityCount ?? info.file.entityCount }}</template>
            <template v-else><span class="ic-na">未抽取</span></template>
          </div>
          <div class="ic-sub">抽取出的实体数</div>
        </div>
        <div class="ic-cell ic-cnt">
          <div class="ic-lbl">🔗 关系</div>
          <div class="ic-val big">
            <template v-if="(info.relationCount ?? info.file.relationCount) != null">{{ info.relationCount ?? info.file.relationCount }}</template>
            <template v-else><span class="ic-na">未抽取</span></template>
          </div>
          <div class="ic-sub">抽取出的关系数</div>
        </div>
        <div class="ic-cell">
          <div class="ic-lbl">📄 文件格式</div>
          <div class="ic-val">
            <span :class="['fmt', 'fmt-' + fileExt(info.file.filename)]">{{ fileExt(info.file.filename) }}</span>
          </div>
          <div class="ic-sub">更新 {{ fmtTime(info.file.updatedAt) }}</div>
        </div>
      </div>

      <!-- 抽取事件流 -->
      <div v-if="info.track && info.track.events && info.track.events.length" class="info-section">
        <div class="s-lbl">📋 抽取过程</div>
        <div class="events">
          <div v-for="(ev, i) in info.track.events" :key="i" class="event">
            <span class="ev-time">{{ fmtClock(ev.at) }}</span>
            <span class="ev-stage">{{ stageText(ev.stage) }}</span>
            <span class="ev-note">{{ ev.note }}</span>
          </div>
        </div>
      </div>

      <!-- 跨主题共享列表（仅当被多主题收录时显示） -->
      <div v-if="info.references && info.references.length > 1" class="info-section">
        <div class="s-lbl">🔗 同时被这些主题收录</div>
        <div class="refs">
          <div v-for="r in info.references" :key="r.id" class="ref-item" :class="{ self: r.isSelf }">
            <span class="ref-topic">{{ r.topicTitle || r.topicId }}</span>
            <span v-if="r.subTopicName" class="ref-sub">{{ r.subTopicName }}</span>
            <span v-if="r.isSelf" class="ref-self">本记录</span>
          </div>
        </div>
      </div>
    </div>
    <template #footer>
      <el-button @click="$emit('update:modelValue', false)">关闭</el-button>
      <el-button type="primary" @click="goDetail">查看完整详情 →</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { ref, watch } from 'vue';

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  docId:      { type: String, default: '' }
});
const emit = defineEmits(['update:modelValue', 'openDoc']);

const info = ref(null);
const loading = ref(false);

// 弹窗打开且有 docId 时拉详情
watch(() => [props.modelValue, props.docId], async ([open, id]) => {
  if (!open || !id) return;
  info.value = null;
  loading.value = true;
  try {
    const r = await fetch('/api/docs/' + encodeURIComponent(id) + '/info');
    const j = await r.json();
    info.value = j && j.ok ? j : null;
  } catch (e) {
    console.error('[DocInfoDialog] load failed:', e);
  } finally {
    loading.value = false;
  }
}, { immediate: true });

// 查看完整详情 → 通知父组件跳转
function goDetail() {
  emit('openDoc', props.docId);
  emit('update:modelValue', false);
}

// 从文件名取扩展名
function fileExt(name) {
  if (!name) return 'BIN';
  const m = String(name).toLowerCase().match(/\.([a-z0-9]+)$/);
  return m ? m[1].toUpperCase() : 'BIN';
}
function statusText(s) {
  return s === 'extracted' ? '已抽取'
       : s === 'processing' ? '处理中'
       : s === 'pending' ? '待处理'
       : s === 'failed' ? '失败' : (s || '未知');
}
function stageText(stage) {
  if (!stage) return '未开始';
  return ({
    init: '初始化', uploading: '上传中', reading: '读文件', classifying: '分类归属',
    uploading_to_lightrag: '抽取中', done: '完成', failed: '失败'
  })[stage] || stage;
}
function fmtTime(iso) {
  if (!iso) return '';
  try {
    const d = new Date(iso);
    const pad = n => (n < 10 ? '0' + n : '' + n);
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
         + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
  } catch (_) { return String(iso); }
}
function fmtClock(ms) {
  if (!ms) return '';
  try {
    const d = new Date(ms);
    const pad = n => (n < 10 ? '0' + n : '' + n);
    return pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
  } catch (_) { return ''; }
}
</script>

<style scoped>
/* ===== 概览弹窗（与 DocView 同款美术：6 字段渐变顶边卡片） ===== */
.info-loading { text-align: center; padding: 40px 0; color: #64748b; font-size: 14px; }
.info-body { padding: 4px 0; }
.info-head {
  display: flex; align-items: center; gap: 12px;
  padding-bottom: 12px; border-bottom: 1px solid #e5e7eb; margin-bottom: 14px;
}
.info-name { font-size: 17px; font-weight: 800; color: #0f1a2a; flex: 1; word-break: break-all; line-height: 1.4; }

.info-cells {
  display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 10px; margin-bottom: 14px;
}
.ic-cell {
  background: linear-gradient(135deg, #f8fafc 0%, #f1f5f9 100%);
  border: 1px solid #e2e8f0; border-radius: 10px; padding: 12px 14px;
  position: relative; overflow: hidden;
}
.ic-cell::before {
  content: ''; position: absolute; top: 0; left: 0; right: 0; height: 3px;
  background: linear-gradient(90deg, #6366f1, #8b5cf6);
}
.info-cells .ic-cell:nth-child(2)::before { background: linear-gradient(90deg, #3ecf6a, #4dd0c4); }
.info-cells .ic-cell:nth-child(3)::before { background: linear-gradient(90deg, #ff9f43, #ffd257); }
.info-cells .ic-cell:nth-child(4)::before { background: linear-gradient(90deg, #1f6feb, #7dd3fc); }
.info-cells .ic-cell:nth-child(5)::before { background: linear-gradient(90deg, #f43f5e, #fb7185); }
.info-cells .ic-cell:nth-child(6)::before { background: linear-gradient(90deg, #0ea5e9, #38bdf8); }
.ic-lbl { font-size: 13px; color: #475569; font-weight: 700; margin-bottom: 6px; }
.ic-val { font-size: 15px; font-weight: 800; color: #0f1a2a; line-height: 1.4; word-break: break-word; }
.ic-val .dim { color: #94a3b8; font-weight: 500; }
.ic-val.big { font-size: 28px; line-height: 1.2; color: #1f6feb; font-variant-numeric: tabular-nums; }
.ic-na { font-size: 16px; color: #94a3b8; font-weight: 600; letter-spacing: 1px; }
.ic-sub { font-size: 12px; color: #64748b; margin-top: 4px; line-height: 1.5; }

.fmt {
  display: inline-block; min-width: 34px; padding: 2px 8px; border-radius: 5px;
  font-size: 11px; font-weight: 800; letter-spacing: .4px; text-align: center;
  background: #f1f5f9; color: #475569; text-transform: uppercase;
}
.fmt-md   { background: #dbeafe; color: #1d4ed8; }
.fmt-pdf  { background: #fee2e2; color: #b91c1c; }
.fmt-docx { background: #dcfce7; color: #15803d; }
.fmt-txt  { background: #fef3c7; color: #b45309; }

.status {
  display: inline-block; padding: 3px 10px; border-radius: 999px;
  font-size: 12px; font-weight: 700; background: #f1f5f9; color: #475569;
}
.status.s-extracted { background: #dcfce7; color: #15803d; }
.status.s-processing { background: #fef3c7; color: #b45309; }
.status.s-pending { background: #e0e7ff; color: #4338ca; }
.status.s-failed { background: #fee2e2; color: #b91c1c; }

.info-section { margin-top: 12px; }
.s-lbl {
  font-size: 13px; font-weight: 800; color: #0f1a2a; margin-bottom: 6px;
  padding-left: 8px; border-left: 3px solid #6366f1;
}
.events { display: flex; flex-direction: column; gap: 4px; max-height: 160px; overflow-y: auto; }
.event { display: flex; gap: 10px; font-size: 13px; color: #34465c; padding: 4px 6px; background: #f8fafc; border-radius: 6px; }
.ev-time { color: #94a3b8; font-variant-numeric: tabular-nums; }
.ev-stage { color: #4338ca; font-weight: 700; }

.refs { display: flex; flex-wrap: wrap; gap: 6px; }
.ref-item {
  display: flex; align-items: center; gap: 6px;
  padding: 5px 10px; background: #eef2ff; border: 1px solid #c7d2fe; border-radius: 8px;
  font-size: 13px;
}
.ref-item.self { background: #dcfce7; border-color: #86efac; }
.ref-topic { font-weight: 700; color: #1f2937; }
.ref-sub { font-size: 11px; color: #6366f1; }
.ref-self { font-size: 11px; color: #15803d; font-weight: 700; }
</style>