<!--
  GraphView.vue —— 大图谱可视化主页面（路由 /graph/:ws）
  ------------------------------------------------------------
  业务用途：
    本页面是知识图谱的核心可视化入口。路由 /graph/:ws（:ws 是 workspace id）
    进入后，会：
      1) 连上 Neo4j 数据库（getDriver）
      2) 拿全部 entity_type 列表 → 渲染"实体类型图例"组件（可勾选筛选）
      3) 取该 workspace 的图数据（节点 + 关系），渲染到 vis-network
      4) 用户点击节点 → 右侧侧栏显示节点的描述、属性、原文片段、相关关系
    5) 整个动作都可以通过顶部工具条操作：跳数 / 显示关系名 / 适应视图 等

  Vue 3 涉及的概念（给初学者）：
    - defineProps({ ws0 })：从路由 props 拿到 workspace id（router 会自动传过来）
    - 响应式状态：ref（基本类型）/ reactive（对象）/ computed（派生）
    - watch(() => route.params.ws)：监听路由变化，自动切到对应 workspace
    - onMounted / onBeforeUnmount：生命周期钩子
    - vis-network：第三方图可视化库，通过 DataSet + Network + Canvas 渲染
-->
<template>
  <div class="graph-page">
    <!-- 顶部"工具条"：徽标 + 标题 + 各种按钮 / 下拉 -->
    <div id="bar">
      <span class="brand">
        <WorkspaceBadge :meta="currentMeta" />
        <span class="title">{{ currentMeta.name }}</span>
      </span>
      <!-- 用户要求：'导航'按钮改为'首页'，再加一个返回主题页的按钮 -->
      <el-button size="small" @click="goHome">‹ 首页</el-button>
      <el-button size="small" @click="goTopicPage">‹ 返回主题页</el-button>
      <el-button size="small" type="primary" @click="goQuery">智能问答</el-button>
      <label class="lbl">主题</label>
      <!-- EasyGraph 主题下拉：切换后子图下拉只剩该主题下的子图，默认选总图 -->
      <el-select v-model="topicSel" size="small" style="width:170px"
                 placeholder="选择主题" @change="onTopicChange">
        <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title"></el-option>
      </el-select>
      <label class="lbl">图谱</label>
      <!-- 图谱下拉：📊 总图（整主题并集）+ 各 📁 子主题；切换后自动重新渲染 -->
      <el-select v-model="graphSel" size="small" style="width:170px"
                 placeholder="选择图谱" @change="onGraphChange">
        <el-option :value="GRAPH_KIND_MASTER" label="📊 总图（并集）"></el-option>
        <el-option v-for="s in subs" :key="s.id" :value="s.id" :label="'📁 ' + s.name"></el-option>
      </el-select>
      <!-- 新增：QA 路径图选择（默认隐藏，没有 trace 时不显示） -->
      <label class="lbl" v-if="traceList.length">问答路径</label>
      <el-select v-if="traceList.length" v-model="traceSel" size="small" style="width:200px"
                 placeholder="选一份问答" @change="onTraceChange">
        <el-option v-for="t in traceList" :key="t.id" :value="t.id"
                   :label="(t.question ? t.question.slice(0,14) : '问答') + (t.mode ? ' [' + t.mode + ']' : '')"></el-option>
      </el-select>
      <label class="lbl">跳数</label>
      <el-select v-model="hops" @change="onHopsChange" style="width:78px">
        <el-option v-for="h in hopsOptions" :key="h" :value="h" :label="h + '跳'"></el-option>
      </el-select>
      <!--
        用户最新要求"显示关系名称按钮是蓝色，隐藏式灰色，两者调转了，换过来"：
          - 显示（showRel=true）  → 默认状态 → info（浅色）
          - 隐藏（showRel=false） → 激活态 → primary（主色高亮）
        这与"开关"的视觉语义更匹配（高亮 = 关闭）
      -->
      <el-button :type="showRel ? 'info' : 'primary'" @click="toggleRel">
        {{ showRel ? '隐藏关系名称' : '显示关系名称' }}
      </el-button>
      <el-button @click="showAll">显示全部</el-button>
      <el-button @click="fitView">适应视图</el-button>
      <span id="status"><span id="dot" :class="{ok: status.ok}"></span>{{ status.text }}</span>
    </div>

    <!-- 主体：左侧 vis-network 画布，右侧详情面板 -->
    <div id="main">
      <div id="net"></div>
      <!--
        右侧侧栏：点击节点/边时显示。
        内部有三个子组件：
          AttrTable —— 节点的非保留键属性表
          ChunkPanel —— 节点的原文片段列表（支持展开/折叠）
          （还有原生的 .descr / .attrs / .rels 区段）
      -->
      <div id="side" v-show="side.visible">
        <h3>{{ side.name }}</h3>
        <el-tag size="small" type="primary" class="tag">{{ side.type }}</el-tag>
        <el-tag size="small" type="success" class="tag" v-if="side.isCenter">展开中心</el-tag>
        <div class="hint">提示：点击图中任一节点，即按当前跳数直接展开其子图</div>

        <!-- 描述（来自 Neo4j properties.description） -->
        <div v-if="side.descr" class="descr">
          <SectionHead title="描述" :open="descrOpen" @toggle="descrOpen = !descrOpen" />
          <div v-show="descrOpen" class="descr-body">{{ side.descr }}</div>
        </div>

        <!-- 自定义属性表（Neo4j properties 中除保留键外的字段） -->
        <div v-if="side.extraProps && side.extraProps.length" class="attrs">
          <AttrTable
            :rows="side.extraProps"
            :open="attrsOpen"
            @toggle="attrsOpen = !attrsOpen" />
        </div>

        <!--
          ChunkPanel：节点的原文片段列表。
          用 v-if/v-else 让"有/无段落"分两个分支，保证 watch 能正确触发。
        -->
        <ChunkPanel
          v-if="side.segs && side.segs.length"
          :src-ids="side.srcIds"
          :file-paths="side.fps"
          :ws="ws"
          @open-original="openOriginalFile" />
        <ChunkPanel
          v-else
          :src-ids="[]"
          :file-paths="[]"
          :ws="ws"
          @open-original="openOriginalFile" />
      </div>
    </div>

    <!-- 左下"实体类型图例"：可勾选筛选多类型 -->
    <div id="legend" v-show="typeList.length">
      <TypeLegend
        title="实体类型（勾选筛选，选择会被记住）"
        :type-list="typeList"
        :type-colors="typeColors"
        :selected-types="selectedTypes"
        @toggle="toggleType"
        @select-all="selectAllTypes"
        @select-none="selectNoneTypes" />
    </div>

    <!-- 全屏加载遮罩：取数阶段 + vis-network 布局定位阶段都保持 -->
    <div id="loading" v-show="loading || stabilizing">
      <div class="loading-card">
        <el-icon class="loading-spin is-loading"><Loading /></el-icon>
        <div class="loading-title">{{ loadTitle }}</div>
        <div class="loading-sub">{{ loadSub }}</div>
      </div>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * 导入区
 * ============================================================ */
// 从 vue 引入组合式 API
import { ref, reactive, computed, watch, onMounted, onBeforeUnmount } from 'vue';
// vue-router 4：useRoute (响应式 route 对象) / useRouter (跳转)
import { useRoute, useRouter } from 'vue-router';
// Element Plus 消息组件（取代原生 alert）
import { ElMessage } from 'element-plus';

// 从 composables/useNeo4j.js 引入 wsMeta（展示元数据兜底；现 已不用 api 对象）
import { wsMeta } from '../../composables/useNeo4j.js';
// 从 composables/useLightragApi.js 引入 splitSep / openOriginal
import { splitSep, openOriginal } from '../../composables/useLightragApi.js';
// EasyGraph 主题/子图选择器要用的主题 API（列主题 + 列子图）+ 图端点
import { listTopics, listSubTopics, getTopicGraph } from '../../composables/useTopics.js';
// 图谱共用工具函数（与 QueryView 共享）：prettifyKey / extractExtraProps / formatPropValue /
// populateSegs / TECH_PALETTE / hashStr / colorFor
import {
  // 属性 key 美化、自定义属性抽取、属性值格式化、原文片段拉取
  prettifyKey, extractExtraProps, formatPropValue, populateSegs,
  // 按类型名做 hash 取色，保证同一实体类型颜色固定
  colorFor
// 以上都来自图谱页与问答页共用的工具模块
} from '../../composables/useGraphUtils.js';

// 引入几个组件
import WorkspaceBadge from '../../components/common/WorkspaceBadge.vue';
// 用"主题 + 图谱"两级下拉替代了 WorkspaceSelect（见模板顶栏）
import TypeLegend from '../../components/common/TypeLegend.vue';
// 侧栏的原文片段面板（支持展开/折叠、跳原文）
import ChunkPanel from '../../components/doc/ChunkPanel.vue';
// 侧栏的自定义属性表格（Neo4j properties 去掉保留键后的字段）
import AttrTable from '../../components/common/AttrTable.vue';
// 可折叠小区块的标题栏（描述/属性区共用）
import SectionHead from '../../components/common/SectionHead.vue';

/* ============================================================
 * vis-network 加载
 * ------------------------------------------------------------
 * vis-network 现在是 package.json 里的正式依赖，由 Vite 打包进产物，
 * 不再从 CDN 动态拉（离线/内网部署也能用图谱）。
 * 加载逻辑收敛到 utils/vis-loader.js，GraphView 和 QueryView 共用。
 * 用法不变：`const vis = await ensureVis()` 后 `new vis.Network(...)`。
 * ============================================================ */
import { ensureVis } from '../../utils/vis-loader.js';

/* ============================================================
 * 组件 props
 * ------------------------------------------------------------
 * 注：路由 /graph/:ws 的 props 函数会把 params.ws 转成 ws0 prop 传入。
 *   这是 router.js 里 { ... props: (route) => ({ ws0: route.params.ws }) }
 * ============================================================ */
const props = defineProps({
  // 路由传进来的 workspace 标识（老链接里是 neo4j label / topicId），空串表示没传
  ws0: { type: String, default: '' }
});

/* ============================================================
 * 路由（vue-router 4 hooks）
 * ============================================================ */
const route = useRoute();
// router 实例只负责跳转（goHome / goTopicPage 用），不参与状态监听
const router = useRouter();

/* ============================================================
 * 响应式状态（相当于 Vue 2 的 data()）
 * ============================================================ */
// 总图谱的固定标签：既是"主题总图"的默认值，也是 Neo4j 克隆库的主图 label。
// ：仍保留 'master' 这个语义；ws 在前端等价于"图谱视图"取值（master=<topicId> / sub_topic=<subId> / trace=<traceId>）。
const GRAPH_KIND_MASTER = 'master';
// 子图模式的标识值：graphKind 等于它时，ws 里存的是子图 id
const GRAPH_KIND_SUB = 'sub_topic';
// 问答路径图模式的标识值：graphKind 等于它时，ws 里存的是 trace id
const GRAPH_KIND_TRACE = 'qa_trace';
// 主题下拉的候选列表（用于顶栏"选择主题"下拉）
const topics = ref([]);
// 当前选中的主题 id（与 topicSel 联动，供切换子图时过滤）
const topicSel = ref('');
// 当前图谱类型（master / sub_topic / qa_trace）
const graphKind = ref(GRAPH_KIND_MASTER);
// 当前主题下的子图列表（图谱下拉的数据源：总图 + 该主题所有子图 + trace 选项）
const subs = ref([]);
// 图谱下拉的"key"（决定怎么调后端）：
//   graphKind=master  → graphSel = "" 或者 "master"
//   graphKind=sub_topic → graphSel = subTopicId
//   graphKind=qa_trace  → graphSel = qaTraceId
// 当前图谱值（默认 master；由 graphKind + graphSel 决定后端调图参数）
const graphSel = ref('');
// QA trace：列出该主题最近的问答；选中后弹到 GraphView 渲染"AI 走过的图"
const traceSel = ref('');
// trace 下拉的数据源：该主题最近 10 条问答记录，空数组时顶栏不显示这一组控件
const traceList = ref([]);

// 当前 workspace id（兼容老路由 /graph/:ws）：当前是 topicId（master）或 subTopicId（sub_topic）
const ws = ref(props.ws0 || GRAPH_KIND_MASTER);
// 全图模式的"节点上限"（固定值，搜索功能已移除）
const LIMIT = 300;
// 跳数（点击展开都用这个）
const hops = ref(1);
// 跳数下拉的可选值（1~5 跳，越大看到的邻居范围越广、节点越多）
const hopsOptions = [1, 2, 3, 4, 5];
// 连接状态：ok + text 两段（红/绿点 + 文字）
const status = reactive({ ok: false, text: '未连接' });
// 是否处于"加载中"（取数阶段）
const loading = ref(false);
// vis-network 内置 physics 布局还在跑（stabilization）时保持 loading 遮罩，
// 消除"提示消失 → 图谱要几秒才出来"的断裂感
const stabilizing = ref(false);

// 选中中心节点的光晕/连线脉冲动画句柄
let _pulseRaf = null;
// 动画期间被改过颜色的边 id（停止动画时还原为"原色"）
let _pulseEdges = [];
// 是否在连线上显示关系名称
//   默认关：图谱清爽，用户点击按钮才显示关系描述（用户要求"默认不显示连线关系"）
const showRel = ref(false);
// 连线文字样式（背景 + 边框 + 字号 + 字体）
const edgeFontBase = { size: 10, color: '#55637a', face: 'Microsoft YaHei', align: 'middle',
  // 描边 2px 浅蓝底，是为了让标签压在连线上也能看清；背景色与描边同色系
  strokeWidth: 2, strokeColor: '#dbe6f5', background: 'rgba(219,230,245,0.92)' };
// 最近一次"以节点为中心展开"的中心节点 id
const centerId = ref(null);
// hopsMode: 'all' 显示全图；'sub' 按 center+hops 隐藏
const hopsMode = ref('all');
// 全图邻接表（renderGraph 时存到 _adj），用于"按跳数隐藏远处节点"
let _adj = null;
// _distanceAdj(start, target)：用 _adj 做 BFS 计算 start→target 的最短跳数
//   用在 renderGraph 给新节点分配初始同心圆位置（避免 stabilization 重跑变圆盘）
function _distanceAdj(start, target) {
  // 邻接表还没建好、或起点/终点缺失时，按"1 跳"处理，避免 BFS 直接崩掉
  if (!_adj || start == null || target == null) return 1;
  // 起点就是终点 → 距离 0（同心圆半径也就是 0）
  if (start === target) return 0;
  // 记录已经访问过的节点，防止环状图里 BFS 来回绕死循环
  const seen = new Set([start]);
  // 当前这一层待扩散的节点列表，从起点开始
  let frontier = [start];
  // 已经扩散的层数，也就是最短跳数
  let hop = 0;
  // 只要这一层还有节点，就继续往外走一层
  while (frontier.length) {
    // 进入新的一层，跳数 +1
    hop++;
    // 收集下一层要访问的节点
    const next = [];
    // 遍历当前层的每个节点
    for (const id of frontier) {
      // 取该节点的邻居集合（Set 结构，查重快）
      const ns = _adj[id];
      // 孤立节点没有邻居，直接跳过
      if (!ns) continue;
      // 逐个检查邻居
      for (const nid of ns) {
        // 邻居正好是目标 → 当前层数就是最短距离，立刻返回
        if (nid === target) return hop;
        // 没访问过的邻居才入队，避免同一节点被反复推进队列
        if (!seen.has(nid)) { seen.add(nid); next.push(nid); }
      }
    }
    // 当前层处理完，整体推进到下一层
    frontier = next;
  }
  // 整张图都走完还没找到 → 返回 99 当作"极远/不可达"，调用方会把它排到最外圈
  return 99;
}

// vis-network 实例 / DataSet（受 Vue 状态管理会出错时用 ref 让其兼容）
let net = null;
// 节点数据集：所有节点都放这里，增删改由 vis-network 做差量比对
let nodesDS = null;
// 边数据集：所有连线都放这里，和 nodesDS 一起交给 Network
let edgesDS = null;
// 兜底定时器：万一 stabilization 事件没触发，10s 后强制关掉 loading 遮罩
let _stabTimer = null;
// 当前选中节点 id（用于"取消选中"时还原样式）
let _selectedId = null;

// 图例相关的三个 ref
// 该 workspace 全部 entity_type（如 ["人物","地点","组织"]）
const typeList = ref([]);
// 类型 → 颜色 hex 映射
const typeColors = ref({});
// 当前已勾选类型（默认全选，进入即全部可见）
const selectedTypes = ref([]);

// 侧栏状态（对象用 reactive 便于字段统一管理）
const side = reactive({ visible: false, id: 0, name: '', type: '', isCenter: false, descr: '',
  // props 原始属性 / extraProps 过滤后的属性 / srcIds+fps 溯源信息 / rels 相关关系 / segs 原文片段
  props: {}, extraProps: [], srcIds: [], fps: [], rels: [], segs: [] });

// 详情面板各分区的折叠状态
const descrOpen = ref(true);
// 属性表格默认也展开（有属性时 showNodeSide 会再重置一次）
const attrsOpen = ref(true);

/* ============================================================
 * 计算属性
 * ------------------------------------------------------------
 * 给 Cypher 用，方便传参
 */
const typeFs = computed(() => selectedTypes.value);
// 顶栏展示用的元数据（标题 / 徽标 / 描述 / 颜色），随主题和图谱下拉自动重算
const currentMeta = computed(() => {
  // ：根据当前图谱类型 + topicSel 给出展示元数据
  //   master → "主题名 · 总图"
  //   sub_topic → "主题名 · 子主题名"
  //   qa_trace → "主题名 · 问答 #xxx"
  const topic = topics.value.find(t => t.id === topicSel.value);
  // 主题名兜底：找不到就退回 topicId，至少标题栏不是空白
  const topicTitle = topic ? topic.title : (topicSel.value || '');
  // trace 模式且选了具体问答 → 标题显示"主题 · 问答路径图 (id 前 8 位)"
  if (graphKind.value === GRAPH_KIND_TRACE && traceSel.value) {
    // 返回 trace 模式元数据：紫色徽标"答"，表示这是 AI 回答走过的路径
    return { id: traceSel.value, name: topicTitle + ' · 问答路径图 (' + traceSel.value.slice(0, 8) + ')',
      // badge 是徽标文字，desc 是鼠标悬停/副标题说明，color 是徽标底色
      badge: '答', desc: 'AI 回答经历路径', color: '#b28dff' };
  }
  // 子图模式且选了具体子图 → 标题显示"主题 · 子图名"
  if (graphKind.value === GRAPH_KIND_SUB && graphSel.value) {
    // 到子图列表里找当前这条子图的记录（要取它的名字和描述）
    const sub = subs.value.find(s => s.id === graphSel.value);
    // 返回子图模式元数据：蓝色徽标
    return { id: graphSel.value, name: topicTitle + ' · ' + (sub ? sub.name : '子图'),
      // 找不到子图记录时徽标降级成"图"，描述留空
      badge: sub ? '子' : '图', desc: sub ? (sub.description || '') : '', color: '#4fa3ff' };
  }
  // 其余情况（master）→ 标题显示"主题 · 总图"，金色徽标
  return { id: topicSel.value, name: topicTitle + ' · 总图', badge: '图', desc: '', color: '#ffd257' };
});

// 加载遮罩的两段文案
const loadTitle = computed(() => (loading.value && !stabilizing.value) ? '图谱加载中…' : '正在铺展节点位置…');
// 遮罩副标题：进入 stabilization 阶段时换成"正在稳定布局"，告诉用户不是卡住
const loadSub = computed(() => stabilizing.value
  // 数据已到、物理引擎还在跑：提示正在动画定位
  ? '已取回节点与关系，正在稳定布局（动画定位），请稍候'
  // 还在取数阶段：提示稍等
  : '正在准备图谱内容，耐心等一下');

/* ============================================================
 * 工具方法
 * ============================================================ */
// 同时设置 ok 和 text
function setStatus(ok, text) {
  // 右上角状态点的颜色：true=绿点（正常），false=红点（异常）
  status.ok = ok;
  // 右上角状态文字，告诉用户当前图加载到了什么程度
  status.text = text;
}

/* ============================================================
 * 路由相关动作
 * ============================================================ */
// 页面级跳转统一新开页签（用户明确要求：所有页面跳转开新页签）
function openTab(path) {
  // 用"源站地址 + 当前路径 + #路由"拼出完整地址，新页签打开，当前图谱页状态不会被顶掉
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}
// 返回首页（"‹ 首页"按钮）
function goHome() { router.push('/'); }
// 返回主题页（"‹ 返回主题页"按钮；跳当前选中主题的主题详情页）
function goTopicPage() {
  // 还没解析出主题（URL 直接进来且主题列表为空）→ 回首页，避免跳成 /topic/undefined
  if (!topicSel.value) { router.push('/'); return; }
  // 跳到当前主题详情页；id 做 URI 编码，防止特殊字符把路由拼坏
  router.push('/topic/' + encodeURIComponent(topicSel.value));
}
// 跳到问答页（新开页签；把当前图谱所属主题 + 子主题 id 都带过去）
function goQuery() {
  // 用 URLSearchParams 攒 query 参数，自带编码，不用手拼 & 和转义
  const params = new URLSearchParams();
  // 主题 id 优先用下拉选中的值，其次退回 URL 里带的 topicId
  const tid = topicSel.value || route.query.topicId;
  // 拿到主题 id 才写进参数，空值不写（避免 ?topicId= 这种脏参数）
  if (tid) params.set('topicId', tid);
  // 当前选的是子图 → 把 subTopicId 也带过去，问答页可精确选中
  if (graphKind.value === GRAPH_KIND_SUB && graphSel.value) params.set('subTopicId', graphSel.value);
  // 当前选的是 trace → 把 qaTraceId 带过去，问答页可继续跟进
  if (traceSel.value) params.set('fromTraceId', traceSel.value);
  // 序列化成 topicId=xxx&subTopicId=yyy 这样的字符串
  const qs = params.toString();
  // 有参数就拼到问答页地址后面；没参数就走默认 /query
  openTab('/query/chat' + (qs ? '?' + qs : '/query'));
}

/* ============================================================
 * 主题 / 图谱两级选择（与问答页同一套交互逻辑）
 * ------------------------------------------------------------
 * 规则（用户要求）：
 *   1) 任何时候都允许切换主题和子图（总图）
 *   2) 切换主题后，子图只能选该主题下的；默认回到"总图（并集）"
 *   3) 首页进入（带 ?topicId）→ 该主题总图；子主题进入（带 ?subTopicId）→ 该子图
 *   4) 选中后自动重新渲染对应图谱（走 switchWorkspace）
 * ============================================================ */
/**
 * initTopicGraphSelection —— 首次进入页面时解析"该显示哪个主题的哪个图谱"。
 *
 * URL 参数优先级：
 *   qaTraceId > subTopicId > ws（兼容老 neo4j label）> 第一主题 + 总图
 *
 * 兼容：
 *   - 老 /graph/<neo4jLabel> URL（route.params.ws）→ 如果 ws 形如 g0X_<topicId> 则反查
 *   - ?topicId=xxx ?subTopicId=xxx ?ws=g0X_xxx
 */
async function initTopicGraphSelection() {
  // 拿到当前 URL 的 query 参数对象（?topicId= / ?subTopicId= / ?qaTraceId= / ?ws=）
  const q = route.query;
  // 老式路径参数 /graph/:ws；没有就当空串，后面做兜底反查用
  const urlWs = (route.params && route.params.ws) ? String(route.params.ws) : '';
  // 拉全部主题（图谱页也可能直接被 URL 打开，不依赖首页状态）
  try {
    // 请求主题列表接口
    const r = await listTopics();
    // 接口约定返回 { topics: [...] }；拿不到就退化成空数组
    topics.value = (r && r.topics) || [];
  // 接口异常（后端没起/网络断）→ 当作没有主题，页面显示空状态而不是白屏报错
  } catch (_) { topics.value = []; }
  // 没有任何主题时保持默认空状态，后面的反查和渲染都不用做了
  if (!topics.value.length) return;

  // ---- 1) 解析主题 ----
  // 先用 URL 上的 topicId，但必须确认这个 id 在当前主题列表里，防止脏链接指向不存在的主题
  let tid = q.topicId && topics.value.find(t => t.id === q.topicId) ? q.topicId : '';
  // 没给 topicId 但给了 subTopicId → 反查它归属哪个主题
  if (!tid && q.subTopicId) {
    // 逐个主题去问它的子图列表，看哪个主题包含这个子图
    for (const t of topics.value) {
      // 单个主题查失败不能中断整个循环，所以单独 try 包住
      try {
        // 拉该主题的子图列表
        const sr = await listSubTopics(t.id);
        // 列表里有这个 subTopicId → 认下这个主题并结束循环
        if ((sr.sub_topics || []).some(s => s.id === q.subTopicId)) { tid = t.id; break; }
      // 这个主题查不了就跳过，继续看下一个主题
      } catch (_) {}
    }
  }
  // 没给 topicId 但给了 ws（neo4j label 如 g0X_<topicId>，第一位 g01..g06 是子图）→ 反查它
  const wsHint = (q.ws || urlWs || '');
  // wsHint 只在完全没有 topicId 时才需要反查
  if (!tid && wsHint) {
    // 逐个主题比对子图的 neo4jLabel，或者直接比对主题 id 本身
    for (const t of topics.value) {
      // 单个主题查询异常不影响其它主题
      try {
        // 拉该主题的子图列表
        const sr = await listSubTopics(t.id);
        // 子图的 neo4jLabel 命中 → 主题就是这个
        if ((sr.sub_topics || []).some(s => s.neo4jLabel === wsHint)) {
          // 记下主题 id 并结束循环
          tid = t.id; break;
        }
        // 也可能是 topicId
        if (t.id === wsHint) { tid = t.id; break; }
      // 查询失败就换下一个主题继续试
      } catch (_) {}
    }
  }
  // 兜底：第一个主题
  if (!tid) tid = topics.value[0].id;
  // 写回响应式状态，顶部"主题"下拉会跟着显示这个名字
  topicSel.value = tid;

  // ---- 2) 拉该主题的子图列表 ----
  // 图谱下拉的候选（📊 总图 + 该主题下所有 📁 子图）就靠这一步填
  await loadSubsForSel(tid);

  // ---- 3) 解析图谱：trace > sub_topic > master ----
  // URL 带 qaTraceId → 直接进问答路径图模式
  if (q.qaTraceId) {
    // trace id 统一转字符串存进下拉绑定值
    traceSel.value = String(q.qaTraceId);
    // 强制走 trace 图（sub_topic/master 不动）
  // URL 带 subTopicId → 定位到该主题下的某个子图
  } else if (q.subTopicId) {
    // 在当前主题的子图列表里精确找这条记录
    const hit = subs.value.find(s => s.id === q.subTopicId);
    // 找到了才切到子图模式
    if (hit) {
      // 图谱类型标记为子图
      graphKind.value = GRAPH_KIND_SUB;
      // 下拉显示这条子图
      graphSel.value = hit.id;
      // ws 存子图 id，后面调图接口时当 subTopicId 传
      ws.value = hit.id;
    }
  // URL 只有老的 ws 参数 → 按 neo4j label 反查子图
  } else if (wsHint) {
    // 老 ws 链接：可能是 topicId 或 neo4j label
    const hit = subs.value.find(s => s.neo4jLabel === wsHint);
    // 命中了某条子图 → 按子图打开
    if (hit) {
      // 图谱类型标记为子图
      graphKind.value = GRAPH_KIND_SUB;
      // 下拉显示命中的子图
      graphSel.value = hit.id;
      // ws 存子图 id
      ws.value = hit.id;
    // 老 ws 链接但匹配不到任何子图
    } else {
      // 老 ws 链接但不能精确匹配 → 走 master
      graphKind.value = GRAPH_KIND_MASTER;
      // 总图下拉用 master 常量占位
      graphSel.value = GRAPH_KIND_MASTER;
      // ws 也回到 master，保证后面请求的是主题并集大图
      ws.value = GRAPH_KIND_MASTER;
    }
  // 既没有 traceId / subTopicId，也没有老 ws 参数
  } else {
    // 什么参数都没给 → 默认展示该主题的总图
    graphKind.value = GRAPH_KIND_MASTER;
    // 总图下拉用 master 常量占位
    graphSel.value = GRAPH_KIND_MASTER;
    // ws 也回到 master
    ws.value = GRAPH_KIND_MASTER;
  }
  // 拉 trace 列表（无论当前是否选中 trace，让用户能切换）
  await loadTraceList(tid);
}

/**
 * loadSubsForSel —— 拉某主题的子图列表（图谱下拉的数据源）。
 */
async function loadSubsForSel(tid) {
  // 没有主题 id（比如主题列表为空）→ 子图列表直接清空，下拉只剩"总图"
  if (!tid) { subs.value = []; return; }
  // 拉子图列表可能网络失败，用 try 包住，失败也不能让调用方中断
  try {
    // 向后端要该主题下的所有子主题
    const r = await listSubTopics(tid);
    // 接口约定 { sub_topics: [...] }；拿不到就退化成空数组
    subs.value = (r && r.sub_topics) || [];
  // 接口挂了 → 子图下拉清空，至少总图还能看
  } catch (_) { subs.value = []; }
}

/**
 * loadTraceList —— 拉某主题的最近 trace 列表（问答路径图下拉的数据源）。
 */
async function loadTraceList(tid) {
  // 没有主题 id → trace 列表清空，顶栏不显示"问答路径"这一组下拉
  if (!tid) { traceList.value = []; return; }
  // trace 接口属于"锦上添花"，失败也不能让图谱页初始化流程中断
  try {
    // 调 QA trace 列表接口：按主题 id 过滤，最多取最近 10 条
    const r = await fetch('/api/qa/trace/list?topicId=' + encodeURIComponent(tid) + '&limit=10');
    // 非 2xx（接口不存在 / 后端报错）→ 清空下拉，页面不显示问答路径入口
    if (!r.ok) { traceList.value = []; return; }
    // 解析响应体
    const j = await r.json();
    // 后端约定返回 { items: [...] }；同样的空值兜底
    traceList.value = (j && j.items) || [];
  // 网络异常 → 清空列表，不能让它把整个图谱页的初始化流程打断
  } catch (_) { traceList.value = []; }
}

/**
 * onTopicChange —— 用户切换主题：
 *   1) 重新拉该主题的子图（切换后只能选其下子图）+ 拉 trace 列表
 *   2) 图谱默认回到总图
 *   3) 同步 ws 并自动重新渲染
 */
async function onTopicChange(tid) {
  // 记录用户新选的主题 id
  topicSel.value = tid;
  // 重新拉该主题的子图列表（旧主题的子图不能留在下拉里）
  await loadSubsForSel(tid);
  // 重新拉该主题的 trace 列表（问答路径图也换了）
  await loadTraceList(tid);
  // 换主题后图谱默认回到"总图（并集）"
  graphKind.value = GRAPH_KIND_MASTER;
  // 下拉选中总图
  graphSel.value = GRAPH_KIND_MASTER;
  // ws 同步成 master，保证请求的是这个主题的并集大图
  ws.value = GRAPH_KIND_MASTER;
  // 清掉上一条 trace 的选择
  traceSel.value = '';
  // 销毁旧图 + 重新取数渲染（切换主题必须整张图重来）
  await switchWorkspace();
}

/**
 * onGraphChange —— 用户在当前主题下切换具体图谱（总图 ↔ 某子图）。
 */
async function onGraphChange(v) {
  // 下拉选中的是"📊 总图"
  if (v === GRAPH_KIND_MASTER) {
    // 图谱类型回到总图
    graphKind.value = GRAPH_KIND_MASTER;
    // ws 用 master 占位
    ws.value = GRAPH_KIND_MASTER;
    // 切回总图时清掉 trace 选择
    traceSel.value = '';
  // 选中的不是总图 → 那就是某条子图的 id
  } else {
    // 图谱类型切到子图
    graphKind.value = GRAPH_KIND_SUB;
    // 下拉绑定到这条子图
    graphSel.value = v;
    // ws 存子图 id，调图时当 subTopicId 传
    ws.value = v;
    // 切子图时也清掉 trace 选择
    traceSel.value = '';
  }
  // 重新销毁/创建 Network 并拉这套图的数据
  await switchWorkspace();
}

/**
 * onTraceChange —— 用户选择某条 trace 图（AI 走过的图）。
 */
async function onTraceChange(qaId) {
  // 空值（用户清空了下拉）直接忽略，不触发重绘
  if (!qaId) return;
  // 把 trace id 写到路由 query 上；让用户能复制 URL + 浏览器后退能保留状态
  router.replace({ query: Object.assign({}, route.query, { qaTraceId: qaId }) }).catch(() => {});
  // 让主题 / 主图谱下拉保持原状；只是图渲染切到 trace 视图
  await switchWorkspace();
}

/* ============================================================
 * 溯源：点击 chunk 旁的"查看原文"按钮 → 跳转该 chunk 所在文档的详情页
 * （用户最新要求"应该跳到块所在文档的文档详情，而不是文档列表"，
 *  且"跳到原文页签，而不是块页签"）
 * ============================================================
 * 流程：
 *   1) 用文件名（fp）查文档列表（pageSize=1 只取第一条匹配）
 *   2) 找到 → 跳 /doc/<id>?tab=origin（新页签，直接置原文页签）
 *   3) 找不到文档记录 → 降级用 openOriginal() 调后端透传文件
 *      （兜底不会到这，除非 lightrag-internal 这种文档未建库）
 * ============================================================ */
async function openOriginalFile(fp) {
  // 没传文件名（chunk 没有 fp 字段）→ 直接什么都不做
  if (!fp) return;
  // 查文档 + 打开原文的过程中任何一步都可能失败，统一在这里兜住
  try {
    // 用文件名查文档列表（pageSize=1 只取第一条匹配）
    const params = new URLSearchParams({ search: fp, pageSize: '1' });
    // 请求文档列表接口，用文件名做模糊搜索
    const r = await fetch('/api/docs?' + params.toString());
    // 解析响应体，后面取第一条匹配记录
    const j = await r.json();
    // 后端约定 { files: [...] }，这里只关心第一条
    const doc = j && j.files && j.files[0];
    // 真找到了文档记录（带 id 才算）
    if (doc && doc.id) {
      // 找到 → 跳文档详情页 + 原文页签（用户最新要求）
      //   DocDetailView 在 onMounted 时会读取 ?tab= 直接激活 origin 页签，
      //   用户不会看到从 chunks 闪到 origin 的过程。
      openTab('/doc/' + encodeURIComponent(doc.id) + '?tab=origin');
    // 文档库里没有这条记录
    } else {
      // 未找到文档记录 → 降级：用旧方式尝试打开原文
      const ok = await openOriginal(fp, ws.value);
      // 降级也失败 → 弹提示，告诉用户这个文件在文档库里没有记录
      if (!ok) ElMessage.warning('未找到该文件对应的文档记录');
    }
  // 网络/解析异常 → 弹错误提示，不能静默失败让用户以为按钮坏了
  } catch (e) {
    // 把后端或网络给的原因拼进提示，方便用户/开发判断
    ElMessage.error('查找文档失败：' + (e.message || e));
  }
}

/* ============================================================
 * 工作区切换
 * ============================================================ */
// 切换 workspace 时的"清理 + 重载"
async function switchWorkspace() {
  // 立刻打开全屏 loading 遮罩，避免用户看到"旧图消失、新图还没来"的空窗
  loading.value = true;
  // 清空中心节点：换图后不对任何节点做 N 跳裁剪
  centerId.value = '';
  // 停掉上一个 ws 残留的脉冲动画
  stopPulse();
  // 清掉旧图的 stabilization 兜底定时器；不清的话它到点会把新图的遮罩提前收掉
  if (_stabTimer) { clearTimeout(_stabTimer); _stabTimer = null; }
  // 彻底销毁旧 Network：不 destroy 会残留 canvas 事件监听和 RAF，反复切图会内存泄漏
  if (net) { try { net.destroy(); } catch (e) {} net = null; nodesDS = null; edgesDS = null; }
  // 页签名称 + 顶部标题（升级：去掉"妃子笑荔枝"专属字样，改为"知识图谱"通用名）
  document.title = currentMeta.value.name + ' · 知识图谱';
  // 取类型 + 取图数据，两步都可能抛错，统一在 finally 里收遮罩
  try {
    // 拿 entity_type 列表 + 颜色映射
    await loadTypes(ws.value);
    // 全图模式
    await loadGraph();
    // 第一次进入此 ws（net 是新创建的）：物理默认开启 → 渲染后会走 stabilizationIterationsDone
    //   → afterStabilize 自动切到极慢模式。这里不需要额外操作。
    // 再次进入同一 ws（net 是从 destroy() 后重建）：同上。
  // 无论成功失败都要收遮罩，否则报错时页面会一直卡在"加载中"
  } finally { loading.value = false; }
}

// loadTypes(label) —— 拿 label 这个 workspace 下所有 entity_type（按字母升序）
// 升级（用户要求"类型应该动态。视野下有才出现允许选和不选"）：
//   1) 先调后端 api.types(label) 拿"图谱全量类型列表"作为颜色映射兜底
//   2) 再用 renderGraph 后真正出现在视图里的节点 type 来过滤 typeList
//   3) 没在视野中的类型不显示在图例（避免误选干扰）
async function loadTypes(label) {
  // ：types 不再独立端点；改为从已渲染节点抽 type（视野驱动）
  let visTypes = [];
  // 抽类型过程中 DataSet 可能被并发重建，异常要吞掉，不能影响图例以外的主流程
  try {
    // DataSet 还没创建（首次渲染前）就没法抽类型，跳过整段
    if (nodesDS && typeof nodesDS.get === 'function') {
      // 把 DataSet 里所有节点取成普通数组快照
      const nodes = nodesDS.get();
      // 用 Set 去重：同一 entity_type 会在很多节点上重复出现
      const set = new Set();
      // 逐个节点提取类型
      nodes.forEach(n => {
        // n.raw.type / n.type 都可能存在；以 type 优先
        const t = (n && n.raw && n.raw.type) || (n && n.type);
        // 有值才收进集合，空类型不参与图例
        if (t) set.add(t);
      });
      // Set 转数组，得到"当前视野里真实存在的类型"列表
      visTypes = Array.from(set);
    }
  // 取节点快照时出异常也不能让图例功能把整页搞崩
  } catch (_) {}
  // 用视野里出现过的 type 当 typeList
  typeList.value = visTypes;
  // 默认全选：进入子图所有可见类型可见
  selectedTypes.value = typeList.value.slice();
  // colors 用来攒"类型 → 颜色"的映射表
  const colors = {};
  // 每个类型用 hash 算法固定分配一个颜色，保证同一类型每次进入颜色一致
  typeList.value.forEach(t => { colors[t] = colorFor(t); });
  // 写回响应式状态，图例组件立刻按颜色渲染
  typeColors.value = colors;
}

/* ============================================================
 * 类型多选筛选（侧栏图例）
 * ============================================================ */
function toggleType(t) {
  // 在已选类型数组里找这个类型的位置，-1 表示当前没勾选
  const i = selectedTypes.value.indexOf(t);
  // 已选 → 取消
  if (i >= 0) selectedTypes.value.splice(i, 1);
  // 未选 → 选中
  else selectedTypes.value.push(t);
  // 勾选状态变了 → 立刻重算节点/边的显示与隐藏
  applyTypeFilter();
}
// 全选所有实体类型（图例"全选"按钮）
function selectAllTypes() {
  // 用副本覆盖，保证和 typeList 不是同一个数组引用（后续 splice 不会污染 typeList）
  selectedTypes.value = typeList.value.slice();
  // 重算可见性：所有类型都放出来
  applyTypeFilter();
}
// 取消所有实体类型（图例"全不选"按钮）
function selectNoneTypes() {
  // 清空勾选列表 → 除中心节点外全部隐藏
  selectedTypes.value = [];
  // 重算可见性
  applyTypeFilter();
}
// 类型筛选变化 → 刷新节点/边可见性
function applyTypeFilter() { refreshVisibility(); }

// 统一可见性计算：实体类型筛选 AND 跳数隐藏（两者叠加生效）
function refreshVisibility() {
  // DataSet 还没建好（首次渲染前）没有可视性可算，直接返回
  if (!nodesDS || !edgesDS) return;
  // 1) 跳数可见集合（sub 模式 → BFS；all 模式 → 不做跳数限制）
  let hopKeep = null;
  // 只有"按节点展开"模式 + 有中心节点 + 邻接表已建好，才需要算 N 跳白名单
  if (hopsMode.value === 'sub' && centerId.value != null && centerId.value !== '' && _adj) {
    // 白名单先放入中心节点自己
    hopKeep = new Set([centerId.value]);
    // frontier 是当前这一层待扩散的节点
    let frontier = [centerId.value];
    // 逐层外扩，最多扩 hops 层（跳数由顶部下拉控制）
    for (let d = 0; d < hops.value && frontier.length; d++) {
      // 收集下一层要扩散的节点
      const next = [];
      // 遍历当前层
      for (const id of frontier) {
        // 取该节点的邻居集合
        const ns = _adj[id];
        // 没有邻居（孤立点）跳过
        if (!ns) continue;
        // 邻居不在白名单才加进去，并排到下一层
        for (const nid of ns) { if (!hopKeep.has(nid)) { hopKeep.add(nid); next.push(nid); } }
      }
      // 当前层处理完，推进到下一层
      frontier = next;
    }
  }
  // 2) 类型可见集合
  const visTypes = new Set(selectedTypes.value);
  // 3) 逐节点：选中中心节点豁免类型筛选（永远不能隐藏）；其余节点需要"已勾选"且"在跳数集合内"
  const nodeUpd = [];
  // visible 记录最终可见的节点 id，第 4 步算边的时候要用
  const visible = new Set();
  // 遍历 DataSet 中的每个节点判断显示/隐藏
  nodesDS.forEach(n => {
    // 中心节点豁免类型筛选：用户刚点的节点不能因为没勾类型就被藏起来
    const isCenter = (centerId.value != null && n.id === centerId.value);
    // group 在 vis 里就是 entity_type
    const okType = isCenter || visTypes.has(n.group);
    // 跳数条件：没有跳数限制（hopKeep=null）或节点在白名单里
    const okHop = !hopKeep || hopKeep.has(n.id);
    // 两个条件同时满足才显示
    const show = okType && okHop;
    // 记进可见集合，供边做判断
    if (show) visible.add(n.id);
    // 只在状态需要变时才往 DataSet 里写（vis-network 内部 diff）
    if ((n.hidden || false) === show) nodeUpd.push({ id: n.id, hidden: !show });
  });
  // 有改动才批量提交；空数组调用也会触发重绘，能省则省
  if (nodeUpd.length) nodesDS.update(nodeUpd);
  // 4) 边：两端都可见才显示
  const edgeUpd = [];
  // 逐条边判断：只要有一端被隐藏，边就必须一起藏起来，否则会出现"悬空边"
  edgesDS.forEach(e => {
    // 两端节点都在可见集合里，这条边才画
    const show = visible.has(e.from) && visible.has(e.to);
    // 状态确实要翻转才写回
    if ((e.hidden || false) === show) edgeUpd.push({ id: e.id, hidden: !show });
  });
  // 批量提交边的隐藏状态
  if (edgeUpd.length) edgesDS.update(edgeUpd);
}
// 跳数筛选变化 → 刷新可见性（委托给 refreshVisibility 统一处理）
function applyHopsFilter() { refreshVisibility(); }

/* ============================================================
 * 顶部工具栏动作
 * ============================================================ */
// 跳数变化 → 切到 sub 或 all 模式
function onHopsChange() {
  // 已经点过某个节点 → 按"以它为中心 N 跳"裁剪；还没点过 → 只能保持全图模式
  hopsMode.value = (centerId.value != null && centerId.value !== '') ? 'sub' : 'all';
  // 立即按新模式重算节点/边可见性
  applyHopsFilter();
  // 状态栏告诉用户这次跳数调整到底生没生效
  setStatus(true, hopsMode.value === 'sub'
    // 有中心节点：提示现在只显示中心节点周围 N 跳
    ? ('已显示「中心节点」' + hops.value + ' 跳邻居')
    // 没中心节点：提示跳数要等点击节点后才生效
    : ('跳数 ' + hops.value + '（点击节点后生效）'));
}
// 显示全部：清空中心节点 + 跳数，回到全图模式
//   物理引擎保持开启（极慢模式），刷新一次 visibility 后 fit 让节点重新分布在视野中央。
function showAll() {
  // 清空中心节点 → 退出"以某节点为中心"的裁剪模式
  centerId.value = '';
  // 模式切回全图
  hopsMode.value = 'all';
  // 把之前因跳数/类型被隐藏的节点按当前勾选状态重新放出来
  refreshVisibility();
  // 整张图重新居中 + 缩放到刚好铺满画布
  fitView();
}

// 适应视图（居中 + 缩放到合适大小）
function fitView() { if (net) net.fit({ animation: true }); }

/* ============================================================
 * 关系名称显示开关
 * ============================================================ */
/**
 * relLabel(ds, names, fallback) —— 边显示文本
 * 优先级（用户要求："显示关系描述而不是 directed"）：
 *   1) names（LightRAG 抽取的关键词数组首段）—— 例 ["喜爱", "赐予"] → "喜爱"
 *   2) ds（Neo4j 关系类型数组） → DIRECTED 已被 EasyGraph 后端丢弃，ds 现在就是 relDesc/keywords
 *   3) relDesc（详情描述首段）
 * 太长自动截断 14 字 + …
 */
function relLabel(ds, names) {
  // 优先 keywords（names）
  if (Array.isArray(names) && names.length) {
    // 取第一个关键词并去掉首尾空格
    const k = String(names[0]).trim();
    // 关键词非空才用；超过 14 字截断加省略号，否则长文本会糊住整条连线
    if (k) return k.length > 14 ? k.slice(0, 14) + '…' : k;
  }
  // 次之:ds 第一项（已经是 relDesc 文本）
  const s = (Array.isArray(ds) ? ds[0] : '') || '';
  // 两样都没有 → 返回空串，vis-network 就不会画标签
  if (!s) return '';
  // 同样做 14 字截断，保持画布清爽
  return s.length > 14 ? s.slice(0, 14) + '…' : s;
}
// 切换"显示关系名称"：三步同时改（数据 label + font size + 强制重绘）。
//   关键：仅改 label 字符串在某些 vis-network 版本下不会立刻清掉已渲染的标签缓存，
//   必须同时把 edges.font.size 设为 0（渲染层）才能彻底隐藏文字。
function toggleRel() {
  // 先翻转开关状态：true=显示，false=隐藏
  showRel.value = !showRel.value;
  // 图还没初始化好 → 只改状态，等下次渲染时自然带上正确 label
  if (!edgesDS || !net) return;
  // 先冻结物理引擎，让这个按钮与"运动"彻底解耦（业务上此按钮不需要任何运动）。
  //   根因：stabilization 后物理仍处"极慢模式"（enabled=true），下方
  //   setOptions/redraw 会顺带步进一帧物理导致节点位移。关掉后节点立即静止。
  try { net.setOptions({ physics: { enabled: false } }); } catch (e) {}
  // 1) 改每条边的 label（数据层）
  //    遍历 DataSet 里的边，逐条替换成新文本或空串，再整体写回（批量提交只触发一次重绘）
  edgesDS.update(edgesDS.get().map(e => ({ id: e.id, label: showRel.value ? relLabel(e.raw, e.names) : '' })));
  // 2) 改 edges.font.size（渲染层）：size:0 让 vis-network 不再画文字，
  //    仅改 label 字符串在某些版本下不会立刻清掉已渲染的标签缓存。
  const base = edgeFontBase;
  // 全局替换边的字体配置：这两种分支只差"要不要画字"
  net.setOptions({
    // edges 是 vis-network 里统一管理所有连线样式的命名空间
    edges: {
      // 显示时直接套用基础字体；隐藏时把字号/描边/背景全部归零
      font: showRel.value
        // 显示分支：用基础样式（字号 10、浅色底），与原效果一致
        ? { ...base }
        // 隐藏分支：size=0 + 透明底，等于让渲染层彻底放弃这段文字
        : { ...base, size: 0, strokeWidth: 0, background: 'rgba(0,0,0,0)' }
    }
  });
  // 3) 触发一次画布重绘，确保字号变化立即生效
  net.redraw();
  // 状态栏反馈当前是"已显示"还是"已隐藏"
  setStatus(true, showRel.value ? '已显示关系名称' : '已隐藏关系名称');
}

/* ============================================================
 * 图查询入口：全图模式，按度数取核心节点（api.graph）
 * 数据改由后端 api-bridge 从 Neo4j 查询，前端不再直连数据库。
 * ============================================================ */
async function loadGraph() {
  // 打开 loading 遮罩：从发请求到节点铺开到位都盖着，避免看到半张图
  loading.value = true;
  // 记录开始时间戳，最后用来算"加载耗时 xxx ms"
  const t0 = performance.now();
  // 取数 + 渲染整条链路都可能失败，统一在这里捕获并回报状态栏
  try {
    // 全图模式：按度数取前 N，数据由后端 api-bridge 查询
    centerId.value = null;
    // 全图模式不做跳数裁剪（否则会误把大部分节点藏起来）
    hopsMode.value = 'all';
    // ：调 /api/topics/{id}/graph 统一端点（带 subTopicId/qaTraceId 区分主题大图/子图/trace）
    //   topicSel: 当前主题 id；ws: 当前图谱下拉（master 总图或 sub_topic label 或 trace id）
    const result = await loadGraphChat();
    // 拿到原始数据后统一交给 renderGraph：建 DataSet、建 Network、灌物理参数
    await renderGraph(result.nodes, result.edges, result.centerIds || []);
    // 渲染完成后再调一次 loadTypes：从已渲染的节点抽类型（视野下有的才显示图例）
    try { await loadTypes(ws.value); } catch (_) {}
    // 算出这次取数 + 渲染一共花了多少毫秒
    const ms = Math.round(performance.now() - t0);
    // 有类型筛选时在状态栏前面加一段"已筛类型 N 种"，否则留空
    const tf = selectedTypes.value.length ? ('已筛类型 ' + selectedTypes.value.length + ' 种 · ') : '';
    // 状态栏汇总：筛了几个类型、多少节点、多少关系、加载耗时
    setStatus(true, tf + '节点 ' + result.nodes.length + ' · 关系 ' + result.edges.length + ' · 加载耗时 ' + ms + 'ms');
  // 取数或渲染抛错 → 记录原始错误 + 状态栏红字提示，页面不至于白屏
  } catch (err) {
    // 控制台保留完整堆栈，方便排查是接口挂了还是渲染炸了
    console.error(err);
    // 状态栏给出人能看懂的失败原因
    setStatus(false, '加载失败: ' + (err.message || err));
  // 不管成功失败都要收遮罩，否则失败后页面会永远卡在"加载中"
  } finally { loading.value = false; }
}

/* ============================================================
 * 后端调图（核心入口）
 * ------------------------------------------------------------
 * 把旧的 "按 neo4j label 直接查询" 改成 "按 topicId + subTopicId/qaTraceId 切图"。
 * 这是 主题/子主题视图架构的入口。
 *
 * 关键字段（统一约定）：
 *   topicId     当前主题 id（必）
 *   masterSel   "master" → 主题大图（不传 subTopicId）
 *   subTopicId  当前子主题 id（→ 子主题子图）
 *   qaTraceId   qa_trace id（→ 问答路径图）；同时清空 subTopicId
 *
 * 入参 path 参数：
 *   - path "/graph/:ws" — 老链接兼容：ws 是 Neo4j label / topicId
 *     （已不走 ws 直查；本函数忽略 ws，始终按 topicSel 切图）
 * ============================================================ */
async function loadGraphChat() {
  // 当前选中的主题 id，是后端切图的必传参数
  const topicId = topicSel.value;
  // 没有主题（主题列表还没拉到）→ 返回一份空图，别给后端发无意义请求
  if (!topicId) return { nodes: [], edges: [], centerIds: [] };
  // 决定 subTopicId：图谱下拉为 master 不传；为 sub_topic 走其 label（不过 现在 label 已是 topicId）
  //   用 subTopicId 列表里的 id 来过滤（前后端的 contract）
  let subTopicId = null;
  // qaTraceId 同理：只有 trace 模式才填
  let qaTraceId = null;
  // 总图模式：只发 topicId，后端会把该主题所有子图并起来
  if (graphKind.value === 'master') {
    // 明确置空，保证请求里不会误带子图参数
    subTopicId = null;
  // 子图模式且 ws 有值 → 把子图 id 作为 subTopicId 传下去
  } else if (graphKind.value === 'sub_topic' && ws.value) {
    // ws.value 当前是子主题的 id（前端约定：subTopicId 是 sub_topic.id 而不是 neo4j label）
    subTopicId = ws.value;
  // trace 模式且 ws 有值 → 把 trace id 作为 qaTraceId 传下去
  } else if (graphKind.value === 'trace' && ws.value) {
    // ws 里存的是选中那条问答的 trace id
    qaTraceId = ws.value;
  }
  // 调 统一端点
  const data = await getTopicGraph(topicId, {
    // 子图 id；总图模式下是 null，后端按"不传"处理
    subTopicId: subTopicId,
    // 问答 trace id；有值时后端返回"AI 走过的那部分子图"
    qaTraceId: qaTraceId,
    // 节点上限（LIMIT），防止超大主题把浏览器画卡死
    maxNodes: LIMIT
  });
  // 把 返回的 {id, type, src, fp, descr, sub_topic_id} → vis-network 期望 {id, name, type, desc, src, fp}
  const nodes = (data.nodes || []).map(n => ({
    // 节点 id：优先用后端给的 id，没有就退回实体名（id 重复会让边指向错误节点）
    id: n.id || n.name,
    // 展示名同样优先 id（实体名），图谱上画的就是它
    name: n.id || n.name,
    // 实体类型；缺失时归到"其他"，保证每个节点都有 group 能上色
    type: n.type || '其他',
    // 描述文本：后端可能用 descr 也可能用 desc，兼容两种字段名
    desc: n.descr || n.desc || '',
    // 原文 chunk id（SEP 分隔串），侧栏溯源要用
    src: n.src || '',
    // 原文文件路径（SEP 分隔串），点"查看原文"时要用
    fp:  n.fp  || '',
    // 归属子图 id，用于按子主题做区分/过滤
    sub_topic_id: n.sub_topic_id || ''
  // 节点对象结束，整个 map 返回节点数组
  }));
  // 把 边 {source, rel, relDesc, relKw, target, ...} → vis-network 期望 {s, t, ds, kws, srcs, fps}
  const edges = (data.edges || []).map(e => ({
    // 起点节点 id（必须能在 nodes 里找到，否则 vis-network 会报"边悬空"）
    s: e.source,
    // 终点节点 id
    t: e.target,
    // 关系描述数组：优先用 relDesc，其次关系类型 rel；放进数组是为了和侧栏展示格式统一
    ds: [e.relDesc || e.rel || ''],
    // 关系关键词：后端给的是逗号/顿号分隔的字符串，这里切成干净数组，边标签优先显示它
    kws: e.relKw ? String(e.relKw).split(/[,，;；、]/).map(x => x.trim()).filter(Boolean) : [],
    // 边关联的原文 chunk id（SEP 分隔串）切回数组
    srcs: splitSep(e.srcSrcId || ''),
    // 边关联的原文文件路径（SEP 分隔串）切回数组
    fps:  splitSep(e.srcFp || '')
  // 边对象结束，整个 map 返回边数组
  }));
  // 统一返回结构；centerIds 目前为空数组（后端还没标中心点），_raw 留着备用
  return { nodes, edges, centerIds: [], _raw: data };
}

/* ============================================================
 * vis-network 渲染
 *   设计目标（与用户体验对应）：
 *     - 首次加载：让物理引擎做一次完整 stabilization，几百节点从一团散开，
 *       然后切到"极慢模式"（弱弹簧 + 高阻尼）让节点只做轻微浮动（参考旧版本效果）。
 *     - 切换跳数 / 切换类型筛选 / 展开节点：
 *         * 关掉物理 → 节点位置完全保留
 *         * 新节点按"基于中心节点的 BFS 同心圆"显式指定 x, y（避免堆在 (0,0)）
 *       效果：图"纹丝不动"，新节点落在同心圆上，体验稳定。
 *     - 切换 ws / "显示全部"：物理开一次做布局，stabilization 完成立刻切回极慢模式。
 * ============================================================ */
async function renderGraph(nodes, edges, centerIds) {
  // 1) 确保 vis-network 可用（本地依赖，首次进入即就绪）
  let visLib;
  // ensureVis 内部要动态 import 库，失败会抛错，必须在这里接住
  try {
    // 动态加载/复用已加载的 vis-network 模块
    visLib = await ensureVis();
  // 库加载失败 → 后面所有 new DataSet / new Network 都没法做，只能停在这里
  } catch (err) {
    // 控制台留一条警告，方便判断是打包问题还是浏览器环境问题
    console.warn('[GraphView] vis-network 加载失败', err);
    // 状态栏红字告知用户，不然画布空白会让人以为没数据
    setStatus(false, 'vis-network 库加载失败');
    // 直接结束渲染，避免后面拿 null 调用报错
    return;
  }
  // 给库起个短名字，下面 new vis.DataSet / new vis.Network 都用它
  const vis = visLib;

  // 数据已就绪 → 进入布局定位阶段：保持 loading 遮罩直到 stabilization 完成
  stabilizing.value = true;
  // 兜底：10s 后强制收起遮罩（防止极端情况下 stabilizationIterationsDone 不触发）
  if (_stabTimer) clearTimeout(_stabTimer);
  // 起一个 10 秒延时任务：到点无条件把"正在铺展"遮罩关掉，避免用户被永久挡住
  _stabTimer = setTimeout(() => { stabilizing.value = false; }, 10000);

  // 关键：是否保留图谱物理布局？
  //   - 首次加载（net === null）：options 里 physics.enabled=true，让 vis 跑一次完整 stabilization。
  //   - 后续加载（net 已存在）：强制关物理，防止 stabilization 把已有节点拉散成"大圆盘"。
  //   - caller（loadGraph/showAll）不再需要关心开关物理。
  const isFirstLoad = !net;
  // 已有 Network 实例（切换子图/重新拉数据）→ 先把物理停掉
  if (!isFirstLoad) {
    // 关物理后节点坐标完全由我们给的 x/y 决定；不关的话 vis 会重排，老节点全被拉走
    try { net.setOptions({ physics: { enabled: false } }); } catch (e) {}
  }

  // 先算每个节点的度数（被多少条边连接）
  const deg = {};
  // 遍历所有边，给起点和终点各记一次度（这就是"连接数"）
  edges.forEach(e => { deg[e.s] = (deg[e.s] || 0) + 1; deg[e.t] = (deg[e.t] || 0) + 1; });
  // 节点大小按度数做"非线性拉伸"（用 sqrt 让大节点差距更明显，但不会出现"超大节点"）
  const maxDeg = Math.max(1, ...Object.values(deg));
  // 节点半径的上下限：太小看不见，太大互相遮挡
  const minSize = 8, maxSize = 38;

  // 把节点数组转成 vis-network 的节点对象
  //   关键（仅对非首次加载）：
  //     - 已有节点：位置 = DataSet 现有 x/y（不重置，避免图抖动）
  //     - 新节点：按"以中心为圆心的同心圆"分配初始 x, y（避免全部堆在 (0,0)）
  //   - 首次加载（net=null）：不显式指定 x, y，由 vis-network 物理引擎自由布局。
  const _posCache = isFirstLoad ? new Map() : (() => {
    // 位置缓存表：节点 id → 当前画布坐标
    const m = new Map();
    // 从旧 DataSet 里把每个节点的当前坐标抄下来（x/y 有值才抄）
    if (nodesDS) nodesDS.forEach(n => { if (n.x != null && n.y != null) m.set(n.id, { x: n.x, y: n.y }); });
    // 把抄好的表交给外层 _posCache
    return m;
  // 立即执行这个函数，拿到位置缓存表（首次加载时直接是空 Map）
  })();
  // 同心圆每一跳的半径（像素）：跳得越远，节点铺得越外
  const RADIUS_PER_HOP = 220;
  // 取后端给的第一个中心节点 id；没有就是 null
  const cid = (centerIds && centerIds.length) ? centerIds[0] : null;
  // 圆心坐标：优先用中心节点当前所在位置，拿不到就退到画布原点 (0,0)
  const centerPos = cid && _posCache.get(cid) ? _posCache.get(cid) : { x: 0, y: 0 };
  // 逐个把后端节点对象翻译成 vis-network 的节点结构
  const newNodes = nodes.map(n => {
    // 该节点的度数（连了几条边），没有边就是 0
    const d = deg[n.id] || 0;
    // 用 sqrt 做归一化：度数差距被压缩，避免超级节点大得离谱
    const ratio = Math.sqrt(d / maxDeg);
    // 按比例插值出节点半径
    const sz = minSize + ratio * (maxSize - minSize);
    // 是否后端标记的中心节点（中心节点会加星标和金色光晕）
    const isC = centerIds.indexOf(n.id) !== -1;
    // 非首次加载：给新节点显式指定初始位置（沿用旧节点的同心圆 BFS 距离）
    let explicitXY;
    // 只有非首次加载才需要我们算坐标（首次交给物理引擎）
    if (!isFirstLoad) {
      // 老节点：直接用它原来的坐标，保证图不抖
      if (_posCache.has(n.id)) {
        // 复用旧位置（保留用户视觉习惯）
        explicitXY = _posCache.get(n.id);
      // 新节点且不是中心节点 → 按 BFS 跳数摆到同心圆上
      } else if (cid && !isC) {
        // 新节点：按 BFS 跳数计算同心圆半径 + 用 id 决定角度（同一 id 落点稳定）
        const hop = (_adj ? _distanceAdj(cid, n.id) : 1);
        // 半径 = 跳数 × 每跳像素；至少 1 跳，避免和中心重叠
        const r = Math.max(1, hop) * RADIUS_PER_HOP;
        // 角度用 id 做伪随机但稳定的散列（137 是素数，能让点分布更均匀）
        const ang = ((n.id * 137) % 360) / 180 * Math.PI;
        // 极坐标转直角坐标，得到相对圆心的落点
        explicitXY = { x: centerPos.x + r * Math.cos(ang), y: centerPos.y + r * Math.sin(ang) };
      // 既不是老节点，也没有中心节点可以参照
      } else {
        // 中心节点（或没有圆心信息）→ 直接摆到圆心，不散在外面
        explicitXY = { x: centerPos.x, y: centerPos.y };
      }
    }
    // 组装 vis-network 认识的节点对象
    return {
      // 节点唯一 id；label 是画布上显示的文字，中心节点额外加 ★ 前缀
      id: n.id, label: (isC ? '★ ' : '') + n.name, group: n.type,
      // value 供 vis 内部做缩放参考（+1 防止 0 值节点被算成异常）
      value: d + 1,
      // 显式位置（仅非首次）；首次让 vis-network 自己布局
      ...(explicitXY ? { x: explicitXY.x, y: explicitXY.y } : {}),
      // 节点半径
      size: sz,
      // 节点文字大小：按度数轻微放大，最多 16 号，避免字压住整个节点
      font: { size: Math.min(16, 10 + Math.round(ratio * 8)), face: 'Microsoft YaHei' },
      // 中心节点加金色阴影，视觉上一眼能认出来
      shadow: isC ? { enabled: true, color: '#ffd257', size: 20 } : undefined,
      // 备份原始样式（选中/取消时用）
      _origSize: sz,
      // 备份原始阴影：取消选中时要把中心节点的金色光晕还原回去
      _origShadow: isC ? { enabled: true, color: '#ffd257', size: 20 } : undefined,
      // 备份原始边框宽度（当前设计无边框，记 0）
      _origBorder: 0,
      // 备份原始配色：颜色由实体类型 hash 决定，选中时会被临时改成橙色
      _origColor: { background: colorFor(n.type || '其他'), border: colorFor(n.type || '其他'),
        // highlight 是 hover/选中状态下的配色，边框统一用深蓝强调
        highlight: { background: colorFor(n.type || '其他'), border: '#1f6feb' } },
      // raw 存业务原始数据（name/type/desc/src/fp 等），侧栏展示和图例都从这里取
      raw: Object.assign({}, n, { isCenter: isC })
    // 单个节点对象结束（这是 map 回调的返回值）
    };
  });
  // 边对象
  //   label 优先用关键词（names/kws），没有就用关系描述（ds）；用户要求"显示关系描述而不是 DIRECTED"
  const newEdges = edges.map((e, i) => ({
    // 边 id 用数组下标；vis 要求边 id 唯一，重复会让某些边画不出来
    id: i, from: e.s, to: e.t, title: e.ds.join('\n'),
    // 只有开关打开时才给 label（关着就给 undefined，vis 不画字）
    label: showRel.value ? relLabel(e.ds, e.kws) : undefined,
    // 业务原始字段备份：关系描述、关键词、chunk id、文件名，侧栏点击边时要用
    raw: e.ds, names: e.kws || [], srcs: e.srcs || [], fps: e.fps || []
  // 边对象结束，整个 map 返回边数组
  }));

  // 还没有 DataSet（页面首次渲染）→ 新建
  if (!nodesDS) {
    // 首次创建：新建 DataSet，让 vis-network 用物理做一次完整 stabilization
    nodesDS = new vis.DataSet(newNodes);
    // 边也用 DataSet 托管，后续增删改都能自动触发差量重绘
    edgesDS = new vis.DataSet(newEdges);
  // 已有 DataSet（切换子图 / 重新拉数据）→ 复用并整体替换内容
  } else {
    // 后续调用：复用 DataSet，clear+add 是细粒度更新，
    //   已存在的节点位置/样式由 vis-network 保留；新节点由 x, y 显式指定（同心圆）。
    nodesDS.clear();
    // 边必须先清空，否则残留的旧边会指向已删除节点，vis 会画出一堆悬空线
    edgesDS.clear();
    // 灌入这一轮的新节点（带显式坐标）
    nodesDS.add(newNodes);
    // 再灌入新边，保证两端节点都已经存在
    edgesDS.add(newEdges);
  }

  // 科技感配色（每种 entity_type 一个组颜色）
  const techGroups = {};
  // 从节点里抽出所有出现过的 entity_type（去重后作为 vis 的 group 列表）
  const techTypeList = Array.from(new Set(nodes.map(n => n.type || '其他')));
  // 每个 group 配一个 hash 颜色，vis 会按 group 自动给节点上色
  techTypeList.forEach(t => { techGroups[t] = { color: colorFor(t) }; });

  // vis-network options：
  //   - physics.barnesHut 物理引擎：赫尔曼式引力 + 弹簧
  //   - stabilization.iterations 600：算法跑完自动停止
  //   - improvedLayout: true：vis 自家做的初始排布优化
  const options = {
    // 把"类型 → 颜色"的映射交给 vis，节点只要写 group 就会自动上色
    groups: techGroups,
    // 节点全局默认样式（单个节点没写到的属性都会落到这里）
    nodes: {
      // 统一用圆点，不用方块/图片，画大图性能最好
      shape: 'dot',
      // 缩放范围：半径 8~38，标签不参与缩放（避免字被放大到糊）
      scaling: { min: 8, max: 38, label: { enabled: false } },
      // 节点文字：深灰蓝 + 微软雅黑，保证浅色背景上看得清
      font: { color: '#1f2d3d', face: 'Microsoft YaHei' },
      // 默认不描边（描边只在选中时临时加）
      borderWidth: 0,
      // 默认不投影；中心节点的金色光晕在节点对象里单独开
      shadow: { enabled: false }
      // 不在 options.nodes.color 覆盖 → group 颜色接管
    },
    // 连线默认样式
    edges: {
      // 常规灰蓝、hover/选中变深蓝，opacity 0.7 让密集连线不至于糊成一片
      color: { color: '#94a3b8', highlight: '#1f6feb', hover: '#1f6feb', opacity: 0.7 },
      // 线宽：默认 1，hover 加粗到 1.6，选中 1.4，方便用户定位
      width: 1.0, hoverWidth: 1.6, selectionWidth: 1.4,
      // 曲线连线：continuous 平滑曲线 + 0.4 弧度，减少多条边重叠时的视觉混乱
      smooth: { enabled: true, type: 'continuous', roundness: 0.4 }
    },
    // 物理引擎：决定节点怎么"散开"
    physics: {
      // 首次渲染必须开，让 vis 把堆在一起的节点推开
      enabled: true,
      // 用 Barnes-Hut 近似算法，节点多时比精确计算快一个量级
      solver: 'barnesHut',
      // Barnes-Hut 的具体参数
      barnesHut: {
        // 负值 = 节点之间互相排斥，绝对值越大推得越开
        gravitationalConstant: -2400,
        // 向心引力：把整张图往中间收，避免散到视野外
        centralGravity: 0.3,
        // 弹簧自然长度（像素），即相连节点的理想距离
        springLength: 110,
        // 弹簧强度，越大越"硬"，节点越难被拉开
        springConstant: 0.04,
        // 阻尼：0.5 表示每轮速度衰减一半，越大越快静止
        damping: 0.5,
        // 防重叠系数，让节点别叠在一起
        avoidOverlap: 0.5
      },
      // 布局预热（stabilization）：先算 600 轮再展示，避免用户看到节点乱飞
      stabilization: { enabled: true, iterations: 600, fit: true,
        // 每 50ms 汇报一次进度；onlyDynamicEdges=false 表示所有边都参与
        updateInterval: 50, onlyDynamicEdges: false }
    },
    // 初始布局：improvedLayout 让 vis 先做一次聪明的初始摆位；randomSeed 固定随机种子让结果可复现
    layout: { improvedLayout: true, randomSeed: 2 },
    // 节点不能拖（仅点击）；view 仍可拖（拖动整个图）+ 缩放
    interaction: { hover: true, tooltipDelay: 150, navigationButtons: true, keyboard: false,
      // 禁止拖节点（防止用户把布局拖乱），允许拖动画布和滚轮缩放
      dragNodes: false, dragView: true, zoomView: true }
  // options 对象结束，下面拿它去创建/更新 Network
  };
  // 还没有 Network 实例（页面第一次进入）→ 创建
  if (!net) {
    // 用 #net 这个 div 当画布，绑上两个 DataSet 和上面那套 options
    net = new vis.Network(document.getElementById('net'),
      // Network 只认 DataSet 引用，后续改 DataSet 会自动同步到画布
      { nodes: nodesDS, edges: edgesDS }, options);
    // 单击回调：点节点 → 侧栏 + 跳数裁剪；点空白 → 收起侧栏
    net.on('click', p => onPick(p));
    // 双击回调：把双击的节点放大一点并居中，方便看清局部
    net.on('doubleClick', p => {
      // 只有真点到节点才 focus（点空白不做事）
      if (p.nodes.length) net.focus(p.nodes[0], { scale: 1.1 });
    });
    // 在顶层绘制层叠加"选中中心光晕 + 连线脉冲"（浅→深循环）
    net.on('afterDrawing', ctx => drawPulse(ctx));
  }
  // 注意：net 已存在时不要 net.setData（会触发 stabilization 让节点飞散）。
  //   数据更新已经通过 nodesDS.clear()+add() 完成，vis-network 自动通知渲染。

  // 把 group 颜色应用到每个节点（稳定填充色，跨版本兼容）
  const colorUpd = [];
  // 逐个节点算出它该有的颜色，攒成一批更新
  for (const n of nodes) {
    // 类型缺失时归到"其他"，保证一定有个颜色
    const t = n.type || '其他';
    // 用和 group 相同的 hash 规则取色，保证图例与画布颜色一致
    const c = colorFor(t);
    // 单条更新记录：背景、边框、高亮三处都用同一色系
    colorUpd.push({
      // 要更新的节点 id
      id: n.id,
      // 具体配色：hover/选中时边框换深蓝，其余保持类型色
      color: { background: c, border: c, highlight: { background: c, border: '#1f6feb' } }
    });
  }
  // 一次性提交，DataSet 内部做差量比对后只重绘变化的节点
  nodesDS.update(colorUpd);

  // 保存全图邻接表（用于按跳数隐藏远处节点）
  const adj = {};
  // 遍历每条边，把"谁和谁相连"记成无向邻接表
  for (const e of edges) {
    // 起点还没有邻接集合就先建一个
    if (!adj[e.s]) adj[e.s] = new Set();
    // 终点同理
    if (!adj[e.t]) adj[e.t] = new Set();
    // 起点集合里加入终点
    adj[e.s].add(e.t);
    // 终点集合里加入起点（无向）
    adj[e.t].add(e.s);
  }
  // 存到模块级变量，refreshVisibility / _distanceAdj 都要用
  _adj = adj;
  // 注意：hopsMode 不在这里强制重置！
  //   sub 模式由 onPick 切到；all 模式由 caller（loadGraph/switchWorkspace）切到。
  //   renderGraph 是纯渲染函数，把这个职责让出去能避免"刚设的 sub 被自己冲掉"。

  // vis-network 内置布局完成（stabilizationIterationsDone）后保留极慢的 physics
  //   弹簧调很弱、阻尼很大 → 节点只在自己周围轻微浮动（不会互相重叠）
  //   用户点击节点 → onPick 中 stopPhysics 关闭 → 完全静止
  // 注意：仅首次加载时会触发 stabilization（非首次物理已关，不会触发）。
  net.once('stabilizationIterationsDone', () => {
    // 事件回来时组件可能已经销毁/切图，net 为空就直接放弃后续操作
    if (!net) return;
    // 布局算完了 → 收起"正在铺展节点位置"的遮罩
    stabilizing.value = false;
    // 兜底定时器没用了，清掉避免它之后又操作一次状态
    if (_stabTimer) { clearTimeout(_stabTimer); _stabTimer = null; }
    // 切到极慢模式：弱弹簧 + 高阻尼，节点只做微幅摆动（参考旧版本效果）
    net.setOptions({
      // 物理仍然 enabled，但参数调到几乎拉不动，形成"轻微呼吸感"
      physics: {
        // 保持开启，节点才会有那种极轻微的浮动
        enabled: true,
        // 还是 Barnes-Hut 求解器，只是参数变弱
        solver: 'barnesHut',
        // 极慢模式的参数：排斥力、向心力、弹簧强度都大幅调小
        barnesHut: {
          // 排斥力从 -2400 降到 -400，节点之间不会再被猛推
          gravitationalConstant: -400,
          // 向心力几乎归零，图不再整体收缩
          centralGravity: 0.005,
          // 弹簧长度拉长到 240，节点之间更舒展
          springLength: 240,
          // 弹簧非常软，位置基本不动
          springConstant: 0.005,
          // 阻尼 0.92 → 速度衰减极快，表现为"几乎静止"
          damping: 0.92,
          // 更强的防重叠，避免大节点互相压住
          avoidOverlap: 0.8
        },
        // 关掉二次 stabilization，否则每次 setOptions 都可能重新排一次
        stabilization: { enabled: false }
      }
    });
    // 子图（有点击展开节点）：fit 到中心节点
    if (centerId.value != null && centerId.value !== '') {
      // try 包住：极端情况下节点已不在 DataSet 里，focus 会抛错，不能影响后续流程
      try {
        // 以中心节点为焦点，缩到 0.85 并做 400ms 缓动动画
        net.focus(centerId.value, { scale: 0.85, locked: false,
          // 动画时长和缓动曲线：先快后慢，视觉上更自然
          animation: { duration: 400, easingFunction: 'easeInOutQuad' } });
      // focus 失败就保持在当前视图，不影响其它逻辑
      } catch (e) {}
    }
  });

  // 兜底：非首次加载时物理已关，stabilizationIterationsDone 不会触发；
  //   此时直接关掉 loading 遮罩即可（不动物理，让用户看到稳定的图）。
  if (!isFirstLoad) {
    // 没有 stabilization 事件可等，这里直接把"铺展中"关掉
    stabilizing.value = false;
    // 同时清掉 10s 兜底定时器，避免它之后重复操作状态
    if (_stabTimer) { clearTimeout(_stabTimer); _stabTimer = null; }
    // fit 一次让新节点在视野中央
    try { net.fit({ animation: false }); } catch (e) {}
  }
}

/* ============================================================
 * 点节点/点边 → 侧栏
 * ============================================================ */
// onPick：点击节点 → 立刻关掉物理，节点永久静止（保留之前的设计意图）
//   注意：点击节点 → 图立即冻结到当前布局，不再浮动 → 这是用户预期的体验。
//   注意：刷新数据前先动物理 → 切跳数时不动。
//   关键：renderGraph 不会主动开物理，所以 onPick 之后再加载数据，物理保持关。
//   取消选中时也不开物理（用户已经选中过 → 节点位置稳定 → 不需要再浮动）。
async function onPick(params) {
  // 点击 → 立刻关掉 vis-network physics（节点永久静止，冻结到当前布局）
  if (net && (params.nodes.length || params.edges.length)) {
    // 只要点到东西就停物理，避免节点一直在用户手指下面飘
    net.setOptions({ physics: { enabled: false } });
  }
  // 高亮 + focus 屏幕中央
  if (net) {
    // 点到的是节点 → 做选中态
    if (params.nodes.length) {
      // vis 的回调参数里节点 id 是数组，取第一个（正常只会有一个）
      const id = params.nodes[0];
      // 记下当前中心节点，跳数裁剪和"显示全部"都依赖它
      centerId.value = id;
      // 点节点即进入"以它为中心的 N 跳"模式
      hopsMode.value = 'sub';
      // 按新中心节点重算可见性：只留 N 跳范围内的节点
      applyHopsFilter();
      // 从 DataSet 取这个节点的完整数据（要读它当前的 size 等）
      const n = nodesDS.get(id);
      // 节点可能刚被筛掉/重建，取不到就不改样式
      if (n) {
        // 把当前节点"暂时"放大、加上橙色光晕、加粗边框
        nodesDS.update({
          // 要改的节点 id
          id,
          // 放大到原来的 1.7 倍（原 size 缺失时按 14 兜底）
          size: (n.size || 14) * 1.7,
          // 橙色外发光，告诉用户"现在选中的是它"
          shadow: { enabled: true, color: '#fb923c', size: 28 },
          // 加粗边框，选中态更明显
          borderWidth: 4,
          // 填充与边框换成橙棕色；highlight 也同步，鼠标移开不会闪回原色
          color: { background: '#f59e0b', border: '#9a3412', highlight: { background: '#f59e0b', border: '#9a3412' } }
        });
      }
      // 取消上一个选中节点的样式（还原"原始"）
      if (_selectedId && _selectedId !== id) {
        // 把上一个选中节点的数据取出来（要读渲染时备份的原始样式）
        const prev = nodesDS.get(_selectedId);
        // 上一个节点可能已经不在图里，取不到就跳过
        if (prev) {
          // 用 _orig* 备份值把它还原成未选中的样子
          nodesDS.update({
            // 上一个选中节点的 id
            id: _selectedId,
            // 半径还原（没有备份就保留当前值）
            size: prev._origSize || prev.size,
            // 阴影还原（普通节点是 undefined，即无阴影）
            shadow: prev._origShadow,
            // 边框宽度还原
            borderWidth: prev._origBorder,
            // 配色还原成该实体类型的固定色
            color: prev._origColor
          });
        }
      }
      // 记住这次选中的节点，下次点击时才知道该还原谁
      _selectedId = id;
      // 居中节点
      net.focus(id, { scale: 1.0, locked: false,
        // 600ms 缓动过去，不要瞬移，视觉上更连贯
        animation: { duration: 600, easingFunction: 'easeInOutQuad' } });
      // 启动脉冲动画
      startPulse();
    // 点到的是边 → 这里不做选中态（走下面显示关系详情的分支）
    } else if (params.edges.length) {
      // 点边：不切换中心节点
    } else {
      // 点空白：取消选中 + 停止脉冲
      if (_selectedId) {
        // 取出上一个选中节点的数据
        const prev = nodesDS.get(_selectedId);
        // 节点还在就还原它的原始样式（放大、光晕、边框、颜色全部回退）
        if (prev) nodesDS.update({
          // 上一个选中节点的 id
          id: _selectedId,
          // 半径还原
          size: prev._origSize || prev.size,
          // 阴影还原
          shadow: prev._origShadow,
          // 边框宽度还原
          borderWidth: prev._origBorder,
          // 配色还原
          color: prev._origColor
        });
        // 清掉选中标记，脉冲动画也就没目标了
        _selectedId = null;
        // 停掉 RAF 循环并还原邻边颜色，否则画布会一直重绘烧 CPU
        stopPulse();
      }
      // 冻结视图：把当前的 viewPosition/scale 立刻回写，把焦点动画停掉
      if (net && net.getViewPosition) {
        // 个别版本的 net 没有这些 API，包 try 防止报错
        try {
          // 读当前视口中心
          const p = net.getViewPosition();
          // 读当前缩放比例
          const sc = net.getScale();
          // animation=false 立即落定，打断还没跑完的焦点动画
          net.moveTo({ position: p, scale: sc, animation: false });
        // 冻结失败也没关系，视图保持原样即可
        } catch (e) {}
      }
    }
  }
  // 点击节点 → 仅显示详情，不重新画图；点击边 → 显示"关系详情"；空白 → 隐藏侧栏
  if (params.nodes.length) {
    // 第二个参数 false = 这是用户点选，不是"展开中心"，侧栏不显示"展开中心"标记
    showNodeSide(params.nodes[0], false);
  // 点到边 → 侧栏展示这条关系的详情
  } else if (params.edges.length) {
    // 从 DataSet 里取这条边的完整数据
    const e = edgesDS.get(params.edges[0]);
    // DataSet 里找不到该边（刚被筛掉/重建）时直接忽略
    if (!e) return;
    // 取边两端节点，拼出"A → B"的标题
    const a = nodesDS.get(e.from), b = nodesDS.get(e.to);
    // 边上备份的 srcs/fps 是"SEP 分隔串"，转成数组给溯源面板用
    const edgeSrcIds = splitSep((e.srcs || []).find(x => x) || '');
    // 文件名同样从 SEP 串转成数组（只取第一个非空值）
    const edgeFps = splitSep((e.fps || []).find(x => x) || '');
    // 打开右侧侧栏
    side.visible = true;
    // 边没有实体 id，置 0
    side.id = 0;
    // 标题写成"起点名 → 终点名"，节点缺失时用 ? 占位
    side.name = (a ? a.raw.name : '?') + ' → ' + (b ? b.raw.name : '?');
    // 类型位显示关系关键词
    side.type = (e.names && e.names[0]) || '关系';
    // 边不是"展开中心"，标记为 false
    side.isCenter = false;
    // 多段描述拼成多行
    side.descr = e.raw.join('\n').replace(/<SEP>/g, '；');
    // 侧栏保存 chunk id 列表，ChunkPanel 靠它拉原文片段
    side.srcIds = edgeSrcIds;
    // 侧栏保存文件名列表，点"查看原文"时要用
    side.fps = edgeFps;
    // 边没有"相关关系"概念，清空
    side.rels = [];
    // 先清空旧片段，避免异步返回前还显示上一个节点的内容
    side.segs = [];
    // 异步拉关系关联的原文片段
    side.segs = await populateSegs(edgeSrcIds, edgeFps, ws.value);
  // 既没点节点也没点边 → 就是点的空白处
  } else {
    // 点空白 → 收起侧栏
    side.visible = false;
  }
}

/* ============================================================
 * 选中中心节点：从内向外辐射光晕 + 邻边稳定加深
 * ============================================================ */
function startPulse() {
  // 先清理旧循环
  stopPulse();
  // 一次性加深邻边（幂等）
  updateEdgeFlash();
  // 进入持续重绘循环：用 requestAnimationFrame 让 vis-network 反复调用 drawPulse
  const loop = () => {
    // 图被销毁或取消选中 → 结束循环，并把句柄置空，避免 RAF 泄漏
    if (!net || !_selectedId) { _pulseRaf = null; return; }
    // 主动请求重绘一帧，afterDrawing 钩子里的 drawPulse 才会被调用
    try { net.requestRedraw(); } catch (e) {}
    // 预约下一帧，形成持续动画（浏览器每帧约 60 次）
    _pulseRaf = requestAnimationFrame(loop);
  // 循环函数定义结束（注意这里只是在定义，真正的启动在下一行）
  };
  // 启动第一帧
  _pulseRaf = requestAnimationFrame(loop);
}
// 停止脉冲动画：取消 RAF + 还原被加深过的邻边颜色
function stopPulse() {
  // 取消还没执行的那一帧，不取消的话循环会一直跑下去
  if (_pulseRaf) { cancelAnimationFrame(_pulseRaf); _pulseRaf = null; }
  // 把之前加深过的边恢复成默认色（color: undefined 表示交回 vis 的全局配置）
  if (_pulseEdges.length && edgesDS) {
    // 批量写回，DataSet 内部 diff 后只重绘这些边
    edgesDS.update(_pulseEdges.map(id => ({ id, color: undefined })));
  }
  // 清空记录，下一轮重新收集
  _pulseEdges = [];
}
// 把"跟选中节点相邻的边"统一加深为深灰色（让用户看清关系）
function updateEdgeFlash() {
  // 当前选中的节点 id（也是辐射光晕的中心）
  const id = _selectedId;
  // 没有选中节点或边 DataSet 未就绪 → 无事可做
  if (id == null || !edgesDS) return;
  // 固定深灰
  const hex = '#64748b';
  // upd 收集需要改颜色的边（批量提交）
  const upd = [];
  // flashIds 记录这一轮被加深的边 id，stopPulse 时靠它还原
  const flashIds = [];
  // 遍历所有边，挑出与选中节点相连的那些
  edgesDS.forEach(e => {
    // 自环边（from===to===id）不算"相邻关系"，其余只要有一端是它就命中
    const rel = (e.from === id && e.to === id) ? false : (e.from === id || e.to === id);
    // 不相连的边跳过
    if (!rel) return;
    // 取另一端的节点 id（邻居）
    const nbId = e.from === id ? e.to : e.from;
    // 查邻居节点，用来判断它是不是被隐藏了
    const nbNode = nodesDS.get(nbId);
    // 跳过隐藏的邻居
    if (!nbNode || nbNode.hidden) return;
    // 读这条边当前的描边色，已经加深过就不重复写
    const cur = e.color && e.color.color;
    // 颜色不同才生成更新记录，避免每次都触发重绘
    if (cur !== hex) upd.push({
      // 要改的边 id
      id: e.id,
      // 深灰描边；hover/选中仍用深蓝，透明度调高让关系更醒目
      color: { color: hex, highlight: '#1f6feb', hover: '#1f6feb', opacity: 0.8 }
    });
    // 不管这次有没有改色，都记进"需要还原"的清单
    flashIds.push(e.id);
  });
  // 有改动才提交
  if (upd.length) edgesDS.update(upd);
  // 保存清单，取消选中时统一还原
  _pulseEdges = flashIds;
}
// 顶层叠加：中心节点"从内向外辐射"的呼吸光环
//   - ctx 是 vis-network 的 CanvasRenderingContext2D
//   - ctx.save / restore 保护上下文（不影响其它图层）
//   - globalCompositeOperation='lighter' 让叠加更亮
//   - 用 sin 函数做"呼吸"：相位 0..1 循环
function drawPulse(ctx) {
  // 图已销毁（切图/离开页面）→ 不再画
  if (!net) return;
  // 当前选中节点 id，没选中就没什么可画的
  const id = _selectedId;
  // 没有选中节点 → 直接返回，避免每帧做无用计算
  if (id == null) return;
  // pos 用来接节点在画布上的坐标
  let pos;
  // 拿节点坐标；取不到（节点刚被删）就直接结束这一帧
  try { pos = net.getPositions([id]); } catch (e) { return; }
  // 返回结构里没有这个 id → 也没法画
  if (!pos || !pos[id]) return;
  // 解构出节点在画布坐标系里的 x、y
  const { x, y } = pos[id];
  // 取节点数据，要知道它当前的半径
  const n = nodesDS && nodesDS.get(id);
  // 节点不在 DataSet 里 → 不画
  if (!n) return;
  // 基础半径：节点半径的 0.9 倍，光环从节点边缘附近起步
  const baseR = (n.size || 14) * 0.9;
  // 相位 0..1：半径从内圈外扩到更远，形成"从内向外辐射"的扩散光晕
  const p = (Math.sin(performance.now() / 260) + 1) / 2;
  // #f59e0b
  const amber = '255, 158, 27';
  // 保存画布状态（变换、透明度、合成模式），画完必须 restore
  ctx.save();
  // lighter 叠加模式：光晕叠在节点上会变亮而不是被遮住
  ctx.globalCompositeOperation = 'lighter';
  // 画两圈向外扩散的环
  for (let k = 0; k < 2; k++) {
    // 第 k 圈半径：越外圈随相位扩得越远
    const rr = baseR + k * (10 + p * 26);
    // 开始一条新路径，避免和上一圈的路径连起来
    ctx.beginPath();
    // 画整圆（0 到 2π）
    ctx.arc(x, y, rr, 0, Math.PI * 2);
    // 描边色：相位越大越亮，外圈比内圈暗
    ctx.strokeStyle = `rgba(${amber}, ${0.28 + p * 0.42 - k * 0.14})`;
    // 线宽：外圈更细，形成层次
    ctx.lineWidth = 2.4 - k * 0.8;
    // 真正描边
    ctx.stroke();
  }
  // 第三圈：近端柔光，强化"由内向外"的发光感
  ctx.beginPath();
  // 紧贴节点边缘的一圈，随相位轻微外扩
  ctx.arc(x, y, baseR + 6 + p * 4, 0, Math.PI * 2);
  // 很淡的琥珀色，只做起"柔光"作用
  ctx.strokeStyle = `rgba(${amber}, ${0.16 + p * 0.2})`;
  // 较粗的线宽 + 低透明度 = 柔和光晕
  ctx.lineWidth = 5;
  // 描边
  ctx.stroke();
  // 恢复画布状态，避免影响 vis 之后自己画的内容
  ctx.restore();
}

// showNodeSide(id, isCenter) —— 侧栏展示某个节点的详情与关系列表
async function showNodeSide(id, isCenter) {
  // DataSet 可能还没建好，先判空再从里面取节点数据
  const n = nodesDS && nodesDS.get(id);
  // 节点已被删除/筛掉时隐藏侧栏
  if (!n) { side.visible = false; return; }
  // 筛出与该节点相连的全部边（作为"相关关系"列表）
  const rels = edgesDS.get().filter(e => e.from === id || e.to === id);
  // 小工具函数：把节点 id 换成实体名，查不到就用 ? 占位
  const nameOf = x => { const o = nodesDS.get(x); return o ? o.raw.name : '?'; };
  // 节点携带的原文 chunk id 和文件路径都是 SEP 分隔串，这里拆成数组
  const srcIds = splitSep(n.raw.src || ''), fps = splitSep(n.raw.fp || '');
  // 取节点的自定义属性对象（Neo4j properties）
  const props = n.raw.props || {};
  // 过滤掉 name/type/descr 等保留键，只留用户自定义属性给表格展示
  const extraProps = extractExtraProps(props);
  // 每次切换节点都重置折叠态：描述/属性默认展开
  descrOpen.value = !!((n.raw.descr || '').replace(/<SEP>/g, '；').trim());
  // 有自定义属性才展开属性区，没有就收起（避免出现空表格）
  attrsOpen.value = extraProps.length > 0;
  // 打开右侧侧栏
  side.visible = true;
  // 记录节点 id，后续"查看原文"等操作要用
  side.id = id;
  // 标题显示实体名
  side.name = n.raw.name;
  // 类型标签显示实体类型
  side.type = n.raw.type;
  // isCenter 优先取调用方传入值，否则用渲染时备份的 raw.isCenter
  side.isCenter = isCenter !== undefined ? !!isCenter : !!n.raw.isCenter;
  // 描述文本里的 <SEP> 分隔符换成中文分号，直接展示更易读
  side.descr = (n.raw.descr || '').replace(/<SEP>/g, '；');
  // 原始属性对象交给 AttrTable 之外的逻辑使用
  side.props = props;
  // 过滤后的自定义属性交给 AttrTable 渲染
  side.extraProps = extraProps;
  // chunk id 列表交给 ChunkPanel
  side.srcIds = srcIds;
  // 文件名列表交给 ChunkPanel（点"查看原文"用）
  side.fps = fps;
  // 先清空旧片段，防止异步结果回来前还显示上一个节点的内容
  side.segs = [];
  // 最多展示 30 条相关关系
  side.rels = rels.slice(0, 30).map((e, i) => {
    // true=该节点是边的起点（出边）
    const dir = e.from === id;
    // 关系描述多段用 " / " 连接，并把 <SEP> 换成分号
    const d = (e.raw || []).join(' / ').replace(/<SEP>/g, '；');
    // 组装成侧栏"相关关系"列表项
    return {
      // key 用下标（列表渲染需要唯一 key）
      key: i, dir, other: nameOf(dir ? e.to : e.from),
      // 关系名：取第一个非空关键词，没有就留空
      name: (e.names && e.names.find(x => x)) || '',
      // 关系描述文本
      d,
      // 该关系关联的 chunk id 列表（点开可看原文）
      srcIds: splitSep((e.srcs || []).find(x => x) || ''),
      // 该关系关联的文件名列表
      fps: splitSep((e.fps || []).find(x => x) || '')
    // 单条相关关系对象结束
    };
  });
  // 拉该节点关联的原文片段（异步，回来后 ChunkPanel 自动刷新）
  side.segs = await populateSegs(srcIds, fps, ws.value);
}

/* ============================================================
 * 生命周期
 * ============================================================ */
onMounted(async () => {
  // 初始化图谱组件状态，不再持有 Neo4j driver（数据库访问已移至后端）
  net = null; nodesDS = null; edgesDS = null;
  // 挂载时的初始化（等库就绪 → 解析 URL → 首次渲染）任何一步失败都要兜住
  try {
    // 先确保 vis-network 可用（本地依赖，全组件复用同一份）
    await ensureVis();
    // 解析 URL → 该显示哪个主题的哪个图谱（topicSel/graphSel/ws 一并就位）
    await initTopicGraphSelection();
    // 主题解析完就把状态点切成绿色
    setStatus(true, '图谱数据已就绪');
    // 清空旧图 → 拉数据 → 建 Network（整个页面的主流程）
    await switchWorkspace();
  // 初始化任一步失败 → 状态栏红字提示，页面不白屏
  } catch (err) {
    // 把可读的错误原因写到状态栏
    setStatus(false, '加载失败: ' + (err.message || err));
  }
});

// 组件卸载前统一做清理：停掉逐帧动画、清掉兜底定时器
onBeforeUnmount(() => {
  // 清理 RAF / 兜底定时器（避免组件卸载后还在跑）
  stopPulse();
  // 页面要销毁了，10s 兜底定时器也必须清掉，否则它还会去改已卸载组件的状态
  if (_stabTimer) { clearTimeout(_stabTimer); _stabTimer = null; }
});

// 路由参数变化（旧链接直接打开某子图 URL，如 #/graph/g03_varieties）→ 切换图谱
// 这里处理"URL 是入口"的情形：同步 ws + 图谱下拉后重渲染
watch(() => route.params.ws, async (val) => {
  // 新参数存在且和当前图不一致才需要重载（否则会自己触发自己）
  if (val && val !== ws.value) {
    // 同步当前图标识
    ws.value = val;
    // 让顶栏"图谱"下拉跟着变（若是该主题下的子图）
    graphSel.value = val;
    // 按新参数重新拉图渲染
    await switchWorkspace();
  }
});
</script>

<style scoped>
/* ============================================================
 * GraphView 专属样式（统一内联在 <style scoped>，与组件内聚）
 * ============================================================ */
.graph-page {
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  position: relative;
  background: linear-gradient(135deg, #d9e4f5 0%, #d2def0 50%, #e0d6ee 100%);
}
#bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 14px;
  row-gap: 8px;
  background: linear-gradient(95deg, var(--chrome), var(--chrome-2));
  border-bottom: none;
  color: var(--chrome-text);
  flex-wrap: wrap;
  box-shadow: 0 2px 10px rgba(20, 30, 55, .28);
}
#bar .brand {
  display: flex;
  align-items: center;
  gap: 7px;
  margin-right: 4px;
}
#bar .bbadge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: 7px;
  color: #fff;
  font-weight: 800;
  font-size: 14px;
  box-shadow: 0 1px 4px rgba(31, 45, 61, .22);
}
#bar .title {
  font-size: 16px;
  font-weight: 700;
  color: var(--chrome-text);
  white-space: nowrap;
}
#status {
  margin-left: auto;
  font-size: 12px;
  color: var(--chrome-dim);
  white-space: nowrap;
}
#dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--danger);
  margin-right: 5px;
}
#dot.ok { background: var(--ok); }

/* 主体：左侧画布 flex:1，右侧栏 340px */
#main {
  display: flex;
  flex: 1;
  min-height: 0;
}
#net {
  flex: 1;
  background: linear-gradient(180deg, #f4f7fc, #e9eff8);
  border-right: 1px solid var(--border);
}
#side {
  width: 340px;
  background: var(--panel);
  border-left: 1px solid var(--border-2);
  color: var(--text-2);
  padding: 14px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  min-height: 0;
  box-shadow: inset 6px 0 14px -8px rgba(31, 45, 61, .18);
}
#side > .chunks { flex: 1 1 auto; min-height: 120px; }
#side > .rel { flex: 0 0 auto; }
#side h3 {
  color: var(--text-1);
  font-size: 15px;
  margin-bottom: 8px;
  word-break: break-all;
  padding-left: 9px;
  border-left: 4px solid var(--primary);
}
/* 实体类型/中心标记改用 el-tag，仅保留间距 */
#side .tag {
  margin: 2px 4px 8px 0;
}
#side p {
  font-size: 13px;
  line-height: 1.7;
  white-space: pre-wrap;
  color: var(--text-2);
}
#side .hint {
  font-size: 11.5px;
  color: var(--text-1);
  background: var(--tint-amber);
  border: 1px solid var(--tint-amber-bd);
  border-radius: 6px;
  padding: 6px 8px;
  margin: 8px 0;
  line-height: 1.5;
}
#side .rel {
  border-top: 1px dashed var(--border-2);
  margin-top: 10px;
  padding-top: 8px;
  font-size: 12.5px;
  line-height: 1.6;
}
#side .rel-item {
  border-top: 1px dashed var(--border-2);
  margin-top: 8px;
  padding-top: 8px;
}
#side .rel-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
#side .relname {
  font-size: 11px;
  color: var(--gold);
  background: var(--gold-soft);
  border: 1px solid var(--tint-amber-bd);
  border-radius: 4px;
  padding: 1px 6px;
}
#side .reldesc {
  font-size: 12.5px;
  color: var(--text-1);
  line-height: 1.65;
  margin-top: 4px;
  white-space: pre-wrap;
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 8px 10px;
}
#side .relsrc {
  display: flex;
  gap: 6px;
  margin-top: 6px;
}
#side .relsrc .isrc-open { font-size: 11.5px; }

/* 左下实体类型图例 */
#legend {
  position: absolute;
  left: 14px;
  bottom: 14px;
  background: linear-gradient(150deg, #1c2742 0%, #2c3e6b 60%, #3a4f80 100%);
  color: #f4f7fc;
  border: 1px solid #0f1a2a;
  border-radius: 10px;
  padding: 10px 12px;
  font-size: 12px;
  max-height: 46%;
  overflow-y: auto;
  z-index: 5;
  box-shadow: 0 8px 22px rgba(15, 26, 42, .40);
}
#legend .lhead {
  color: #b6c4de;
  margin-bottom: 4px;
  font-weight: 600;
}
#legend .item {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 3px 0;
  cursor: pointer;
  padding: 3px 6px;
  border-radius: 5px;
  color: #e8eefb;
  transition: background 0.15s;
}
#legend .item:hover { background: rgba(255, 255, 255, .10); }
#legend .item.on {
  background: rgba(255, 255, 255, .18);
  color: #ffffff;
  font-weight: 600;
}
#legend .item.all {
  color: #ffd257;
  font-weight: 600;
}
#legend .ck {
  width: 14px;
  font-size: 13px;
  color: #ffd257;
}
#legend .sw {
  width: 11px;
  height: 11px;
  border-radius: 3px;
  box-shadow: 0 0 0 1px rgba(255, 255, 255, .18);
  display: inline-block;
}

/* 全屏加载遮罩 */
#loading {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(180deg, rgba(244, 247, 252, .92), rgba(233, 239, 248, .95));
  z-index: 8;
  backdrop-filter: blur(2px);
}
#loading .loading-card {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 14px;
  padding: 22px 30px;
  min-width: 240px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  box-shadow: 0 18px 40px rgba(28, 39, 66, .22);
}
/* 旋转动画改用 Element Plus 的 el-icon is-loading */
#loading .loading-spin {
  width: 38px;
  height: 38px;
  font-size: 38px;
  color: var(--primary);
  margin-bottom: 4px;
}
#loading .loading-title {
  font-size: 15px;
  font-weight: 700;
  color: var(--text-1);
}
#loading .loading-sub {
  font-size: 11.5px;
  color: var(--text-3);
  text-align: center;
  line-height: 1.5;
}
</style>
