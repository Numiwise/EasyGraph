<!--
  ============================================================================
  DocInfoDialog.vue —— 文档"概览"弹窗（跨视图复用）
  ============================================================================
  业务（用户最新要求）：
    "文档管理页……概览出来弹窗字体很小……只需要概览主题、子主题、段落、实体数、关系数"，
    且"主题洞察的文档列表……没了概览"。
    → 把 DocView 的概览弹窗抽成共享组件，文档管理页 / 主题洞察页共用同一份美术。

    进一步（用户要求"概览弹窗卡片能点击进入对应位置"）：
        - 主题  →  /topic/<id>
        - 子主题 →  /graph/<subNeo4jLabel>?topicId=<id>
        - 文档 →   /doc/<id>  (新页签,带 ?tab=origin 跳到"原文"页签)
        - 实体 →   /topic/<id>/insights?tab=entities
        - 关系 →   /topic/<id>/insights?tab=relations
        - 文件格式  →  /doc/<id>?tab=origin (跳到原文页签)

  数据：GET /api/docs/{id}/info
    - file / topic / subTopicName / subTopicDescription / subTopicLabel /
      entityCount / relationCount / track / references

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
  <!--
    el-dialog：Element Plus 弹窗容器
      :model-value 双向绑定打开状态
      title="文档概览" 固定标题
      width=640px 弹窗宽度（够展示三列 6 字段网格）
      :close-on-click-modal 点遮罩关闭弹窗（用户要求"点空白处关闭"）
      class="info-dialog"  用于 <style scoped> 加钩子
      @update:model-value="$emit('update:modelValue', $event)" 把关闭事件冒泡给父组件（v-model）
  -->
  <el-dialog :model-value="modelValue" title="文档概览" width="640px"
             :close-on-click-modal="true" class="info-dialog"
             @update:model-value="$emit('update:modelValue', $event)">
    <!--
      三种状态分支：
          ① loading=true → 加载提示
          ② info.file 存在 → 渲染完整概览（用户主要看的页面）
          ③ 否则 → 留空（理论上不会有，因为后端不存在会返回 error）
    -->
    <div v-if="loading" class="info-loading">加载中…</div>
    <div v-else-if="info && info.file" class="info-body">

      <!-- 顶部：文件名 + 状态胶囊（不可点；仅展示） -->
      <div class="info-head">
        <div class="info-name">{{ info.file.filename }}</div>
        <span :class="['status', 's-' + info.file.status]">{{ statusText(info.file.status) }}</span>
      </div>

      <!--
        主体：6 字段网格（主题 / 子主题 / 段落 / 实体 / 关系 / 格式）
        每格渐变顶边（按 nth-child 区分 6 种颜色）+ 顶部"可点击"鼠标 + hover 阴影
        用户要求"卡片能点击，进入主题、子图谱、文档详情的快、实体、关系，文件格式跳到原文"。
      -->
      <div class="info-cells">

        <!--
          1) 主题 ─ 点此跳转到该主题详情页
               info.topic.id 来自后端；info.topic.description 是后端补的描述字段
        -->
        <div class="ic-cell clickable"
             :title="info.topic ? '进入主题「' + info.topic.title + '」' : '进入主题'"
             @click="goTopic">
          <div class="ic-lbl">📂 主题</div>
          <div class="ic-val">{{ info.topic ? info.topic.title : info.file.topicId }}</div>
          <div v-if="info.topic && info.topic.description" class="ic-sub">{{ info.topic.description }}</div>
        </div>

        <!--
          2) 子主题 ─ 点此跳转到该子图图谱（或话题详情页）
               info.subTopicLabel 是后端提供的 neo4j label（g03_xxx），用于 /graph 路由
        -->
        <div class="ic-cell clickable"
             :title="info.subTopicLabel ? '进入子图谱' : '未细分'"
             @click="goSubGraph">
          <div class="ic-lbl">📑 子主题</div>
          <div class="ic-val">
            <span v-if="info.subTopicName">{{ info.subTopicName }}</span>
            <span v-else class="dim">未细分（主题总图）</span>
          </div>
          <div v-if="info.subTopicDescription" class="ic-sub">{{ info.subTopicDescription }}</div>
          <div v-else class="ic-sub">{{ info.subTopicName ? '点击进入子图图谱' : '并集（所有子图）' }}</div>
        </div>

        <!--
          3) 段落 ─ 点此跳转到文档详情页的"块"页签（chunks）
               这里数字 →  /doc/<id>?tab=chunks
        -->
        <div class="ic-cell ic-cnt clickable"
             title="查看抽取段落" @click="goTab('chunks')">
          <div class="ic-lbl">📝 段落</div>
          <div class="ic-val big">{{ info.file.chunksCount || 0 }}</div>
          <div class="ic-sub">抽取到的段落数</div>
        </div>

        <!--
          4) 实体 ─ 点此跳转到该主题的洞察页实体 tab
        -->
        <div class="ic-cell ic-cnt clickable"
             title="查看实体" @click="goEntities">
          <div class="ic-lbl">🧩 实体</div>
          <div class="ic-val big">
            <template v-if="(info.entityCount ?? info.file.entityCount) != null">{{ info.entityCount ?? info.file.entityCount }}</template>
            <template v-else><span class="ic-na">未抽取</span></template>
          </div>
          <div class="ic-sub">抽取出的实体数</div>
        </div>

        <!--
          5) 关系 ─ 点此跳转到该主题的洞察页关系 tab
        -->
        <div class="ic-cell ic-cnt clickable"
             title="查看关系" @click="goRelations">
          <div class="ic-lbl">🔗 关系</div>
          <div class="ic-val big">
            <template v-if="(info.relationCount ?? info.file.relationCount) != null">{{ info.relationCount ?? info.file.relationCount }}</template>
            <template v-else><span class="ic-na">未抽取</span></template>
          </div>
          <div class="ic-sub">抽取出的关系数</div>
        </div>

        <!--
          6) 文件格式 ─ 点此跳转到文档详情页的"原文"页签
               用户要求"文件格式跳到原文"
        -->
        <div class="ic-cell clickable"
             title="跳到原文" @click="goTab('origin')">
          <div class="ic-lbl">📄 文件格式</div>
          <div class="ic-val">
            <span :class="['fmt', 'fmt-' + fileExt(info.file.filename)]">{{ fileExt(info.file.filename) }}</span>
          </div>
          <div class="ic-sub">更新 {{ fmtTime(info.file.updatedAt) }}</div>
        </div>
      </div>

      <!-- 抽取事件流（仅在该文档有抽取历史时显示） -->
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

    <!--
      弹窗底部按钮：关闭 + "查看完整详情 →"
      点"查看完整详情" 跳文档详情页（默认页签 = 块；父组件 DocInfoDialog.goDetail 自己用 openDoc 事件）
    -->
    <template #footer>
      <el-button @click="$emit('update:modelValue', false)">关闭</el-button>
      <el-button type="primary" @click="goDetail">查看完整详情 →</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
/* ============================================================
 * Imports
 * ============================================================ */
// Vue 3 组合式 API：ref (响应式) + watch (监听)
import { ref, watch } from 'vue';

// 用户语言页面级跳转（全部新页签）—— 与父组件保持同一套跳转语义
function openTab(path) {
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}

/* ============================================================
 * Props / Emits
 * ============================================================
 *   modelValue — 弹窗开关（外部用 v-model）
 *   docId      — 文档主键
 *   事件:
 *     update:modelValue —— 关闭弹窗（v-model 默认）
 *     openDoc           —— 父组件决定跳的 /doc/:id 路径（这里没用，全留 goTab 自己处理）
 * ============================================================ */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  docId:      { type: String, default: '' }
});
const emit = defineEmits(['update:modelValue', 'openDoc']);

/* ============================================================
 * 响应式状态
 * ============================================================ */
// info：后端 /api/docs/{id}/info 的响应主体
//   结构: { ok, file:{id,filename,status,...}, topic:{id,title,description}, subTopicName, subTopicLabel, subTopicDescription, entityCount, relationCount, track:{events:[]}, references:[{id,topicTitle,subTopicName,isSelf}] }
// loading：加载中（true 时显示"加载中…"占位）
const info = ref(null);
const loading = ref(false);

/* ============================================================
 * 加载数据：弹窗打开 + 有 docId 时拉详情
 * ============================================================
 * 监听 [props.modelValue, props.docId] 元组：
 *     - 弹窗关闭 或 docId 为空 → 不拉
 *     - 弹窗打开 + docId 就位 → 拉详情
 *   immediate=true 保证首次挂载如果已经 open 也会触发一次
 * ============================================================ */
watch(() => [props.modelValue, props.docId], async ([open, id]) => {
  // 任一不满足 → 不做事（清空内容 + 退出）
  if (!open || !id) return;
  // 重置空态 → 避免上一份 info 残留
  info.value = null;
  loading.value = true;
  try {
    // 后端端点 GET /api/docs/{id}/info
    //   返回 { ok, file, topic, subTopicName, subTopicLabel, subTopicDescription, entityCount, relationCount, track, references }
    const r = await fetch('/api/docs/' + encodeURIComponent(id) + '/info');
    const j = await r.json();
    info.value = j && j.ok ? j : null;
  } catch (e) {
    // 网络错误打 console 即可，UI 不显示（用户能从外部刷新）
    console.error('[DocInfoDialog] load failed:', e);
  } finally {
    loading.value = false;
  }
}, { immediate: true });

/* ============================================================
 * 跳转动作（用户最新要求"卡片可点击跳转"）
 * ============================================================ */
// goDetail —— "查看完整详情 →" 按钮 → 跳文档详情页（默认块 tab）
function goDetail() {
  emit('openDoc', props.docId);
  emit('update:modelValue', false);
}
// goTab(tab) —— 跳文档详情页 + 指定 tab（origin / chunks）
//   用户要求"文件格式跳到原文" → goTab('origin')
function goTab(tab) {
  if (!props.docId) return;
  openTab('/doc/' + encodeURIComponent(props.docId) + '?tab=' + encodeURIComponent(tab));
  emit('update:modelValue', false);
}
// goTopic —— 跳主题详情页（新页签）
//   info.topic.id 是后端 Topic 主键
function goTopic() {
  const tid = info.value && info.value.topic && info.value.topic.id;
  if (!tid) return;
  openTab('/topic/' + encodeURIComponent(tid));
  emit('update:modelValue', false);
}
// goSubGraph —— 跳该子图图谱页
//   info.subTopicLabel 是后端提供的 neo4j label（例 g03_varieties）
//   没有子主题（subTopicName 为空）时，跳该主题详情页（兜底）
function goSubGraph() {
  const t = info.value && info.value.topic;
  const tid = t && t.id;
  const label = info.value && info.value.subTopicLabel;
  if (!tid) return;
  if (label) {
    openTab('/graph/' + encodeURIComponent(label) + '?topicId=' + encodeURIComponent(tid));
  } else {
    openTab('/topic/' + encodeURIComponent(tid));
  }
  emit('update:modelValue', false);
}
// goEntities —— 跳主题洞察页 + 实体 tab
function goEntities() {
  const tid = info.value && info.value.topic && info.value.topic.id;
  if (!tid) return;
  openTab('/topic/' + encodeURIComponent(tid) + '/insights?tab=entities');
  emit('update:modelValue', false);
}
// goRelations —— 跳主题洞察页 + 关系 tab
function goRelations() {
  const tid = info.value && info.value.topic && info.value.topic.id;
  if (!tid) return;
  openTab('/topic/' + encodeURIComponent(tid) + '/insights?tab=relations');
  emit('update:modelValue', false);
}

/* ============================================================
 * 工具函数（与 DocView 同款 —— 避免两份代码）
 * ============================================================ */
// fileExt —— 从文件名取扩展名（大写，无后缀 → 'BIN'）
function fileExt(name) {
  if (!name) return 'BIN';
  // 用正则捕获 .xxx 末尾段；无匹配返回 null → 兜底 BIN
  const m = String(name).toLowerCase().match(/\.([a-z0-9]+)$/);
  return m ? m[1].toUpperCase() : 'BIN';
}
// statusText —— 后端 status 枚举值 → 中文（用户要求"用用户语言，不出现英文"）
function statusText(s) {
  return s === 'extracted' ? '已抽取'
       : s === 'processing' ? '处理中'
       : s === 'pending' ? '待处理'
       : s === 'failed' ? '失败' : (s || '未知');
}
// stageText —— 抽取阶段英文 → 中文（用户需求）
function stageText(stage) {
  if (!stage) return '未开始';
  return ({
    init: '初始化', uploading: '上传中', reading: '读文件', classifying: '分类归属',
    uploading_to_lightrag: '抽取中', done: '完成', failed: '失败'
  })[stage] || stage;
}
// fmtTime —— ISO 时间串 → "YYYY-MM-DD HH:mm"
function fmtTime(iso) {
  if (!iso) return '';
  try {
    const d = new Date(iso);
    // pad 数字 0..9 → "0n"；其它直接 toString
    const pad = n => (n < 10 ? '0' + n : '' + n);
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
         + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
  } catch (_) { return String(iso); }
}
// fmtClock —— 时间戳(数字) → "HH:MM:SS"（用于抽取事件流）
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
/* ============================================================
 * 样式区（与 DocView 同款美术：6 字段渐变顶边卡片）
 * ============================================================
 * 用户最新要求"概览弹窗字体太小" → 这里整体放大字号 + 行高
 * （ic-lbl 13→14, ic-val 15→17, ic-val.big 28→30, ic-sub 12→13）
 * ============================================================ */

/* 加载提示：居中 + 字号 */
.info-loading { text-align: center; padding: 40px 0; color: #64748b; font-size: 14px; }
/* 主体容器：顶部文件名 + 状态 + 下方字段网格 */
.info-body { padding: 4px 0; }
/* 顶部条：文件名（弹窗主标题）+ 状态胶囊 */
.info-head {
  display: flex; align-items: center; gap: 12px;
  padding-bottom: 12px; border-bottom: 1px solid #e5e7eb; margin-bottom: 14px;
}
.info-name {
  /* 用户要求字体调大：17 → 19 */
  font-size: 19px; font-weight: 800; color: #0f1a2a; flex: 1;
  word-break: break-all; line-height: 1.4;
}

/* ============ 6 字段网格 ============ */
.info-cells {
  display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 10px; margin-bottom: 14px;
}
/* 单个字段卡：浅渐变底 + 圆角 + 描边 */
.ic-cell {
  background: linear-gradient(135deg, #f8fafc 0%, #f1f5f9 100%);
  border: 1px solid #e2e8f0; border-radius: 10px; padding: 12px 14px;
  position: relative; overflow: hidden;
}
/* 可点击的卡片：cursor: pointer + hover 上浮（用户要求"卡片能点击"） */
.ic-cell.clickable {
  cursor: pointer;
  transition: transform .15s, box-shadow .15s, border-color .15s;
}
.ic-cell.clickable:hover {
  transform: translateY(-2px);
  box-shadow: 0 6px 16px rgba(31, 111, 235, .15);
  border-color: #93b4e8;
}
/* 顶部 3px 渐变色带（按 nth-child 区分 6 种颜色） */
.ic-cell::before {
  content: ''; position: absolute; top: 0; left: 0; right: 0; height: 3px;
  background: linear-gradient(90deg, #6366f1, #8b5cf6);
}
.info-cells .ic-cell:nth-child(2)::before { background: linear-gradient(90deg, #3ecf6a, #4dd0c4); }
.info-cells .ic-cell:nth-child(3)::before { background: linear-gradient(90deg, #ff9f43, #ffd257); }
.info-cells .ic-cell:nth-child(4)::before { background: linear-gradient(90deg, #1f6feb, #7dd3fc); }
.info-cells .ic-cell:nth-child(5)::before { background: linear-gradient(90deg, #f43f5e, #fb7185); }
.info-cells .ic-cell:nth-child(6)::before { background: linear-gradient(90deg, #0ea5e9, #38bdf8); }

/* 字段标题（"📂 主题"等）—— 用户要求字体调大：13 → 15 */
.ic-lbl { font-size: 15px; color: #475569; font-weight: 700; margin-bottom: 6px; }
/* 字段值（数字 / 文本）—— 用户要求字体调大：15 → 17 */
.ic-val { font-size: 17px; font-weight: 800; color: #0f1a2a; line-height: 1.45; word-break: break-word; }
.ic-val .dim { color: #94a3b8; font-weight: 500; }
/* 数字型字段值（大数字）—— 用户要求调大：28 → 32 */
.ic-val.big { font-size: 32px; line-height: 1.2; color: #1f6feb; font-variant-numeric: tabular-nums; }
/* 未抽取占位 */
.ic-na { font-size: 18px; color: #94a3b8; font-weight: 600; letter-spacing: 1px; }
/* 字段副标题（描述 / 更新时间）—— 用户要求调大：12 → 13 */
.ic-sub { font-size: 13px; color: #64748b; margin-top: 4px; line-height: 1.55; }

/* ============ 文件格式 胶囊 ============ */
.fmt {
  display: inline-block; min-width: 34px; padding: 2px 8px; border-radius: 5px;
  font-size: 11px; font-weight: 800; letter-spacing: .4px; text-align: center;
  background: #f1f5f9; color: #475569; text-transform: uppercase;
}
.fmt-md   { background: #dbeafe; color: #1d4ed8; }
.fmt-pdf  { background: #fee2e2; color: #b91c1c; }
.fmt-docx { background: #dcfce7; color: #15803d; }
.fmt-txt  { background: #fef3c7; color: #b45309; }

/* ============ 状态胶囊（顶部右侧） ============ */
.status {
  display: inline-block; padding: 3px 10px; border-radius: 999px;
  font-size: 12px; font-weight: 700; background: #f1f5f9; color: #475569;
}
.status.s-extracted { background: #dcfce7; color: #15803d; }
.status.s-processing { background: #fef3c7; color: #b45309; }
.status.s-pending { background: #e0e7ff; color: #4338ca; }
.status.s-failed { background: #fee2e2; color: #b91c1c; }

/* ============ 抽取事件流 / 跨主题引用 ============ */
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