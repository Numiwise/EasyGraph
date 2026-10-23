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
// 引入组合式 API：ref 存响应式状态，watch 负责"弹窗打开 / 换文档"时重新拉数据
import { ref, watch } from 'vue';

/* ============================================================
 * 页面级跳转工具 openTab
 * ------------------------------------------------------------
 * 弹窗里 6 张卡片都是"新页签打开"，不走父组件的 router，所以这里自己拼地址。
 * 关键：站点用 hash 路由，路径必须接在 # 后面；拼在 pathname 后面会被浏览器
 * 当成服务端路径去请求，刷新就 404。
 * ============================================================ */
// 打开新页签；path 形如 '/doc/xxx?tab=origin'（hash 内部的路径）
function openTab(path) {
  // 用当前 origin + pathname 保证部署在子路径下也正确；_blank 让原列表页保持原状
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}

/* ============================================================
 * Props / Emits 契约
 * ------------------------------------------------------------
 * 谁在用：文档管理页（DocView）与主题洞察页（TopicInsightsView）的文档列表，
 *   都挂 <DocInfoDialog v-model="open" :doc-id="currentDocId" />，
 *   所以全站只有这一份概览弹窗，美术和跳转规则不会走样。
 * 数据契约：v-model 收开关，docId 收文档主键；
 *   对外只抛两个事件 —— 关弹窗、以及"父组件自己决定打开详情"。
 * 空数据：docId 为空或接口失败时，模板落到空分支，一张卡片都不渲染。
 * ============================================================ */
// 声明对外 props；子组件只读，改值一律通过 emit 上抛（props 单向数据流）
const props = defineProps({
  // 弹窗开关，默认关闭；父组件用 v-model 绑定
  modelValue: { type: Boolean, default: false },
  // 当前要看的文档 id；为空时下面的 watch 会直接返回，不发请求
  docId:      { type: String, default: '' }
});
// 声明两个事件：update:modelValue 是 v-model 的约定名，openDoc 交给父页面做路由跳转
const emit = defineEmits(['update:modelValue', 'openDoc']);

/* ============================================================
 * 响应式状态
 * ------------------------------------------------------------
 * info 缓存接口返回的整包概览（文件 / 主题 / 子主题 / 计数 / 事件流 / 引用），
 *   模板里 6 张卡片都从它取值，避免每个字段再单独发请求。
 * loading 只在请求期间为 true，用来挡住"先闪一下空壳"的观感。
 * ============================================================ */
// null 表示还没有数据；模板用 info && info.file 判断，失败时不会误渲染
const info = ref(null);
// 请求开始置 true，成功/失败都在 finally 里复位；忘了复位弹窗会永久停在"加载中…"
const loading = ref(false);

/* ============================================================
 * 数据加载：弹窗打开 + 有 docId 才拉 /api/docs/{id}/info
 * ------------------------------------------------------------
 * watch 第一个参数写成"函数返回数组"，Vue 会逐项浅比较，
 * 任意一项变化就触发回调 —— 等价于同时监听 modelValue 与 docId。
 * immediate: true 让组件首次挂载（父组件可能已展开并给了 docId）也跑一次。
 * 失败后果：只打日志、弹窗保持空态，用户关掉再开即可重试。
 * ============================================================ */
// 监听 [开关, 文档 id] 元组：任一变化就重新判断要不要拉数据
watch(() => [props.modelValue, props.docId], async ([open, id]) => {
  // 弹窗没开或没有 id：什么都不做，也不清空，避免关窗瞬间内容闪空
  if (!open || !id) return;
  // 先清掉上一份数据：换文档时接口还没回来，模板不会拿旧文档的数字冒充新文档
  info.value = null;
  // 拉取期间打开加载态，模板显示"加载中…"占位
  loading.value = true;
  // try 包住网络请求与 JSON 解析，任一步失败都走 catch，不会把异常抛到渲染层
  try {
    // encodeURIComponent 防止 id 里出现 / 或 ? 把接口路径拼歪
    const r = await fetch('/api/docs/' + encodeURIComponent(id) + '/info');
    // 后端返回 JSON；解析失败会抛进 catch，不会污染已有状态
    const j = await r.json();
    // 只有 ok=true 才认这份数据；ok=false（文档不存在等）保持 null 走空态
    info.value = j && j.ok ? j : null;
  // 网络异常或解析失败：只记日志，UI 不弹错误，用户重开一次即可重试
  } catch (e) {
    // 打到控制台方便排查；前缀带上组件名，日志多时好筛
    console.error('[DocInfoDialog] load failed:', e);
  // finally 一定会执行：成功或失败都要收掉加载态
  } finally {
    // 不复位 loading 的话，弹窗会一直停在"加载中…"且没有任何卡片
    loading.value = false;
  }
// immediate 让首次挂载也跑一次：父组件常常是"先设 docId 再展开"，不会再有变化可监听
}, { immediate: true });

/* ============================================================
 * 跳转动作
 * ------------------------------------------------------------
 * 概览里 6 张卡片对应 6 个入口：主题 / 子图 / 段落 / 实体 / 关系 / 原文。
 * 统一套路：先取路由参数，缺了就什么都不做（避免拼出 /topic/undefined），
 * 然后开新页签，最后 emit 关弹窗 —— 关窗是为了不挡住父页面。
 * 出错后果：参数缺失时点击表现为"没反应"，比跳到 404 页更好排查。
 * ============================================================ */
// 底部"查看完整详情 →"：只抛事件让父组件决定路由，然后关窗
function goDetail() {
  // 父组件拿到 docId 后自己 router.push，弹窗不越权决定页面结构
  emit('openDoc', props.docId);
  // 不关窗的话，用户从详情页返回时弹窗还压在列表上
  emit('update:modelValue', false);
}

// 跳文档详情页的某个页签：段落卡片传 chunks，文件格式卡片传 origin
function goTab(tab) {
  // 没有 docId 就拼不出详情地址，直接返回（点击表现为无反应）
  if (!props.docId) return;
  // 两段都 encodeURIComponent，防止 id / tab 里带特殊字符把地址拼歪
  openTab('/doc/' + encodeURIComponent(props.docId) + '?tab=' + encodeURIComponent(tab));
  // 跳完关窗，避免新页签对应的原页面被弹窗挡住
  emit('update:modelValue', false);
}

// 跳主题详情页：主题卡片点击
function goTopic() {
  // 主题 id 藏在 info.topic.id；取不到说明后端没补主题信息
  const tid = info.value && info.value.topic && info.value.topic.id;
  // 没有主题 id：不跳，留在弹窗里（数据不全时宁可无反应）
  if (!tid) return;
  // hash 路由拼 /topic/<id>，由主题详情页自己再拉数据
  openTab('/topic/' + encodeURIComponent(tid));
  // 关窗，回到用户原来的列表位置
  emit('update:modelValue', false);
}

// 跳子图图谱页；子主题没细分（subTopicLabel 为空）时退化为跳主题详情页
function goSubGraph() {
  // 先取主题对象：后面既要用它的 id，也要判空
  const t = info.value && info.value.topic;
  // 主题 id 既是 /graph 的 topicId 参数，也是无子图时的兜底目标
  const tid = t && t.id;
  // subTopicLabel 是后端给的 neo4j label（如 g03_varieties），/graph 路由按它加载子图
  const label = info.value && info.value.subTopicLabel;
  // 连主题都没有：跳过去也是空图，直接放弃
  if (!tid) return;
  // 有 label 才走子图页，否则走 else 的主题详情兜底
  if (label) {
    // ?topicId= 让图谱页知道这批节点属于哪个主题，返回按钮才好定位
    openTab('/graph/' + encodeURIComponent(label) + '?topicId=' + encodeURIComponent(tid));
  // 没 label 的文档属于"未细分"，落到主题总图
  } else {
    // 没细分子主题：主题总图就是它的"子图"，退到主题详情页
    openTab('/topic/' + encodeURIComponent(tid));
  }
  // 两种分支都关窗
  emit('update:modelValue', false);
}

// 跳主题洞察页并停在"实体"页签
function goEntities() {
  // 洞察页地址依赖主题 id，没有就跳不了
  const tid = info.value && info.value.topic && info.value.topic.id;
  // 缺主题 id：不跳（洞察页没有独立的文档上下文）
  if (!tid) return;
  // ?tab=entities 让洞察页默认落在实体列表，而不是关系列表
  openTab('/topic/' + encodeURIComponent(tid) + '/insights?tab=entities');
  // 关窗
  emit('update:modelValue', false);
}

// 跳主题洞察页并停在"关系"页签
function goRelations() {
  // 同样先取主题 id，取不到就放弃
  const tid = info.value && info.value.topic && info.value.topic.id;
  // 缺主题 id：不跳
  if (!tid) return;
  // ?tab=relations 让洞察页默认落在关系网格
  openTab('/topic/' + encodeURIComponent(tid) + '/insights?tab=relations');
  // 关窗
  emit('update:modelValue', false);
}

/* ============================================================
 * 工具函数
 * ------------------------------------------------------------
 * 全部是纯函数：不依赖组件状态、不会被 computed 缓存，props 变化也不重算。
 * 它们只影响一个角标或一行文字，即使输入脏数据也不会阻断弹窗主体渲染。
 * ============================================================ */
// 取扩展名并转大写；没有文件名时给 'BIN' 兜底，保证格式胶囊永远有字显示
function fileExt(name) {
  // 后端字段缺失 / 空文件名：直接兜底，别让下面的正则拿到 undefined
  if (!name) return 'BIN';
  // 转小写后正则抓末尾的 .xxx；抓不到得到 null，交给下一行兜底
  const m = String(name).toLowerCase().match(/\.([a-z0-9]+)$/);
  // 命中就返回大写扩展名（模板拿它拼 fmt-md 之类的样式类），否则统一显示 BIN
  return m ? m[1].toUpperCase() : 'BIN';
}

// status 枚举 → 中文；未知值原样透出，至少不会显示成空白
function statusText(s) {
  // 三元链逐项匹配后端状态：extracted / processing / pending / failed
  return s === 'extracted' ? '已抽取'
    // 还在跑（模板里是黄色胶囊）
    : s === 'processing' ? '处理中'
    // 排队中
    : s === 'pending' ? '待处理'
    // 失败；其余未知值原样返回，s 为空时显示"未知"
    : s === 'failed' ? '失败' : (s || '未知');
}

// 抽取阶段英文 → 中文：抽取事件流里每一行的阶段名都靠它翻译
function stageText(stage) {
  // 没有阶段（文档还没开始处理）：显示"未开始"，比空字符串友好
  if (!stage) return '未开始';
  // 用查表映射；表里没有的阶段原样返回，后端新增阶段时不会显示空白
  return ({
    // 前四个阶段：初始化 → 上传 → 读文件 → 分类归属
    init: '初始化', uploading: '上传中', reading: '读文件', classifying: '分类归属',
    // 后三个阶段：抽取中 → 完成 / 失败
    uploading_to_lightrag: '抽取中', done: '完成', failed: '失败'
  // 查表命中就用中文，没命中就原样返回后端给的阶段 key
  })[stage] || stage;
}

// ISO 时间串 → 'YYYY-MM-DD HH:mm'；解析失败退回原始字符串，绝不抛错
function fmtTime(iso) {
  // 空值直接给空串，弹窗上显示为空白而不是 "Invalid Date"
  if (!iso) return '';
  // try 包住解析与格式化，防止极端输入把整块渲染打断
  try {
    // new Date 接受 ISO 串；非法串会得到 Invalid Date，后面取出来是 NaN
    const d = new Date(iso);
    // 补零小工具：个位数前面加 0，保证 09:05 这种格式对齐
    const pad = n => (n < 10 ? '0' + n : '' + n);
    // 日期部分：年-月-日（getMonth 从 0 开始，所以要 +1）
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
      // 时间部分：时:分；秒对概览没意义，故意不显示，让"更新时间"更短
      + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
  // 任何异常都退回原始字符串，用户至少能看到一个值，而不是一片空白
  } catch (_) { return String(iso); }
}

// 时间戳 → 'HH:MM:SS'，用于抽取事件流的时刻列
function fmtClock(ms) {
  // 空时间戳给空串：事件流该行只显示阶段和说明
  if (!ms) return '';
  // try 包住解析，避免脏数据把整个事件流渲染打挂
  try {
    // 毫秒时间戳直接构造 Date；非法值后续取到 NaN
    const d = new Date(ms);
    // 同样用补零函数，保证 08:03:07 这种对齐
    const pad = n => (n < 10 ? '0' + n : '' + n);
    // 时分秒三段拼起来；缺位补 0，列宽才稳定
    return pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
  // 解析失败宁可空着，也不把 NaN:NaN:NaN 打到页面上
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