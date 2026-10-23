<!--
  ============================================================================
  TopicInsightsView.vue —— 主题洞察页（实体 / 关系 / 文档 / 块 四视图）
  ============================================================================
  路由：/topic/:id/insights?subTopicId=xxx
  数据：GET /api/topics/{id}/insights?subTopicId=&limit=300
  升级（用户最新要求）：
    - 实体 / 关系 / 块 三类复用 DocDetailView 同款共享组件（EntityList / RelationGrid / ChunkList）
      用 matrix 模式（一行多条紧凑卡片），两边美术一致。
    - 文档 tab 复用 DocView 的字段（序号/文档/主题/子主题/格式/状态/实体/关系/段落/更新/操作）
      让"文档管理页"与"洞察页文档 tab"看起来一样。
  ============================================================================
-->
<template>
  <div class="ins-page">
    <!--
      顶部工具栏（用户要求"bar 调高 + 行高加 + 字大"）：
        - padding 10→14, font-size 16→18, label 12→14
        - 行间距收紧一些让"主题/范围/返回"更舒展
    -->
    <div class="ins-bar">
      <el-button size="small" @click="goBack">‹ 返回</el-button>
      <span class="title">🔍 主题洞察</span>
      <!-- 主题切换下拉（用户要求"允许切换主题来看"） -->
      <label class="lbl">主题</label>
      <el-select v-model="topicSel" size="small" style="width:190px"
                 placeholder="选择主题" filterable @change="onTopicChange">
        <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title"></el-option>
      </el-select>
      <!-- 子图范围下拉（总图=并集 / 单个子图） -->
      <label class="lbl">范围</label>
      <el-select v-model="subSel" size="small" style="width:170px"
                 placeholder="总图（并集）" @change="onSubChange">
        <el-option value="" label="总图（并集）"></el-option>
        <el-option v-for="s in subs" :key="s.id" :value="s.id" :label="s.name"></el-option>
      </el-select>
      <span class="spacer"></span>
      <!--
        🏠 首页按钮：本页原有"‹ 返回"只回主题页；
        用户要求所有页面都能一键回首页 —— 本页之前没有，补在最右。
      -->
      <el-button size="small" @click="goHome">🏠 首页</el-button>
      <el-button size="small" type="primary" @click="load">🔄 刷新</el-button>
    </div>

    <!--
      四个统计块（可点 = 切 tab；数字来自后端 stats）
      用户要求"统计方块中文字调大，描述文字调大"
      - 数字 24 → 30, 标签 12 → 15
      - padding 12 → 16
    -->
    <div class="ins-stats">
      <div v-for="t in tabs" :key="t.key" class="st" :class="{ active: activeTab === t.key }"
           @click="activeTab = t.key">
        <div class="num">{{ t.count }}</div>
        <div class="lbl">{{ t.label }}</div>
      </div>
    </div>

    <!-- 列表主体 -->
    <div class="ins-body">
      <div v-if="loading" class="empty">加载中…</div>
      <div v-else-if="loadError" class="empty">{{ loadError }}</div>

      <!-- ===== 实体列表（共享 InsightListView：默认10/页，可选页大小）
            实体类型筛选：工具行内下拉复选框（用户要求与"共 N 条"一行融为一体） ===== -->
      <div v-else-if="activeTab === 'entities'">
        <InsightListView :items="filteredEntities" :list-comp="EntityList" layout="matrix" empty-text="没有实体">
          <template #toolbarExtra>
            <span class="type-lbl">实体类型</span>
            <!--
              实体类型下拉复选框（用户要求更直观的展示方式）：
                - bar 上平铺显示全部已选 tags（不用 collapse-tags 折叠）
                - 全选时只显示一个"全选" tag（用 __ALL__ 哨兵值实现）
            -->
            <el-select
              v-if="entityTypes.length"
              :model-value="displaySelectValue"
              multiple
              filterable
              placeholder="按类型筛选"
              size="small"
              collapse-tags="false"
              class="type-select"
              @update:model-value="setSelectedTypes">
              <!-- "全选"哨兵选项：勾选它 = 选中全部类型 -->
              <el-option value="__ALL__" label="全选">
                <span class="type-all-opt">✦ 全选</span>
              </el-option>
              <el-option v-for="t in entityTypes" :key="t" :value="t" :label="t">
                <span class="type-opt">
                  <span class="sw" :style="{ background: typeColors[t] || '#888' }"></span>{{ t }}
                </span>
              </el-option>
              <!-- 下拉底部的 全选 / 全不选 快捷键 -->
              <template #footer>
                <div class="type-select-foot">
                  <el-button size="small" text type="primary" @click="selectAllTypes">全选</el-button>
                  <el-button size="small" text @click="selectNoneTypes">全不选</el-button>
                </div>
              </template>
            </el-select>
          </template>
        </InsightListView>
      </div>

      <!-- ===== 关系列表（共享 InsightListView：默认10/页，可选页大小） ===== -->
      <div v-else-if="activeTab === 'relations'">
        <InsightListView :items="data.relations" :list-comp="RelationGrid" layout="matrix" empty-text="没有关系" />
      </div>

      <!-- ===== 文档列表：复用共享组件 DocTable（el-table + el-pagination，与文档管理页同款） ===== -->
      <div v-else-if="activeTab === 'docs'">
        <div v-if="!data.docs.length" class="empty">没有文档</div>
        <DocTable
          v-else
          :rows="pagedDocs"
          :total="data.docs.length"
          :page="docPage"
          :page-size="docPageSize"
          :row-offset="(docPage - 1) * docPageSize"
          @update:page="v => { docPage = v; }"
          @update:pageSize="v => { docPageSize = v; docPage = 1; }"
          @open-doc="openDoc"
          @open-info="openInfo"
          @download="downloadDoc"
          @delete="delDoc"
          @open-topic="openTopic"
          @open-sub="openSub"
          @open-template="openTemplate"
        />
      </div>

      <!-- ===== 块列表（共享 InsightListView：默认10/页，可选页大小） ===== -->
      <div v-else-if="activeTab === 'chunks'">
        <InsightListView v-if="data.chunkItems.length" :items="data.chunkItems" :list-comp="ChunkList" layout="matrix" empty-text="没有块" />
        <div v-else class="empty">没有块</div>
      </div>
    </div>

    <!-- 块详情弹窗：全文 + 所属文档 + 该块的实体/关系（用户要求"点击块进入块详情"） -->
    <!-- close-on-click-modal=true 让点两侧空白关闭弹窗（用户最新要求） -->
    <el-dialog v-model="chunkDlgOpen" title="块详情" width="760px" :close-on-click-modal="true">
      <div v-if="chunkLoading" class="dlg-loading">加载中…</div>
      <div v-else-if="chunkInfo" class="dlg-body">
        <!-- 块 id -->
        <div class="dlg-sec">
          <div class="dlg-lbl">块编号</div>
          <div class="dlg-mono">{{ chunkInfo.chunkId }}</div>
        </div>
        <!-- 所属文档（可点跳文档详情） -->
        <div class="dlg-sec">
          <div class="dlg-lbl">所属文档</div>
          <div v-if="!chunkInfo.docs || !chunkInfo.docs.length" class="dlg-dim">未匹配到文档记录</div>
          <div v-for="doc in chunkInfo.docs" :key="doc.id" class="dlg-doc" @click="openDoc(doc)">
            <span class="dd-name">{{ doc.filename }}</span>
            <span class="dd-topic">{{ doc.topicTitle }}</span>
            <span v-if="doc.subTopicName" class="dd-sub">{{ doc.subTopicName }}</span>
            <span class="dd-go">文档详情 →</span>
          </div>
        </div>
        <!-- 原文全文：按 Markdown 渲染（表格 / 公式 / 代码块 / Mermaid） -->
        <div class="dlg-sec">
          <div class="dlg-lbl">原文内容</div>
          <MarkdownView v-if="chunkInfo.content" :source="chunkInfo.content" dense class="dlg-text" />
          <div v-else class="dlg-text dlg-dim">（暂无文本）</div>
        </div>
        <!-- 该块贡献的实体 -->
        <div class="dlg-sec">
          <div class="dlg-lbl">该块涉及的实体（{{ (chunkInfo.entities || []).length }}）</div>
          <div v-if="!chunkInfo.entities || !chunkInfo.entities.length" class="dlg-dim">无</div>
          <div v-for="(e, i) in (chunkInfo.entities || [])" :key="i" class="dlg-ent">
            <span class="de-name">{{ e.name }}</span>
            <span class="de-type">{{ e.type }}</span>
          </div>
        </div>
        <!-- 该块贡献的关系 -->
        <div class="dlg-sec">
          <div class="dlg-lbl">该块涉及的关系（{{ (chunkInfo.relations || []).length }}）</div>
          <div v-if="!chunkInfo.relations || !chunkInfo.relations.length" class="dlg-dim">无</div>
          <div v-for="(r, i) in (chunkInfo.relations || [])" :key="i" class="dlg-rel">
            <span class="dr-src">{{ r.source }}</span>
            <span class="dr-rel">{{ relLabel(r) }}</span>
            <span class="dr-tgt">{{ r.target }}</span>
          </div>
        </div>
      </div>
    </el-dialog>

    <!-- 文档"概览"弹窗：复用共享组件 DocInfoDialog（与文档管理页同一份美术） -->
    <DocInfoDialog v-model="infoDialogOpen" :doc-id="infoDocId"
                   @open-doc="id => openTab('/doc/' + encodeURIComponent(id))" />
  </div>
</template>

<script setup>
/* ============================================================
 * 导入区
 * ============================================================ */
// Vue 组合式 API + 路由
import { ref, computed, watch, onMounted } from 'vue';
// 路由钩子：useRoute 读 URL 参数，useRouter 做返回 / 首页的编程式跳转
import { useRoute, useRouter } from 'vue-router';
// Element Plus 消息组件（取代原生 confirm/alert）
import { ElMessage, ElMessageBox } from 'element-plus';
// 跨视图共享组件（用户最新要求：洞察页 + 文档详情页统一美术）
import EntityList from '../../components/graph/EntityList.vue';
// 关系列表组件：按三元组网格渲染，关系 tab 直接复用
import RelationGrid from '../../components/graph/RelationGrid.vue';
// 块列表组件：卡片形态展示块 id 与内容预览，自带展开/收起
import ChunkList from '../../components/doc/ChunkList.vue';
// 共享"矩阵+分页"容器（用户要求"块、实体、关系都设置为10行默认"）
import InsightListView from '../../components/common/InsightListView.vue';
// 共享"概览"弹窗组件（与文档管理页同一份美术）
import DocInfoDialog from '../../components/doc/DocInfoDialog.vue';
// 共享文档表格（el-table + el-pagination，与文档管理页同款）
import DocTable from '../../components/doc/DocTable.vue';
// 通用 Markdown 渲染组件：块详情弹窗里的原文按 Markdown 显示
import MarkdownView from '../../components/common/MarkdownView.vue';
// 实体类型筛选（用户要求：工具行内下拉复选框，不用大块图例）
import { entityTypeColor } from '../../utils/entityTypePalette';
// 公共展示格式化工具（新开页签 / 状态文案 / 扩展名）
import { openTab } from '../../utils/format.js';

// 当前路由对象：onMounted 里读 ?topicId / ?subTopicId / ?tab，决定进页时先看哪个主题、哪个页签
const route = useRoute();
// 路由器实例：返回按钮、首页按钮都靠它做原位跳转（不新开页签）
const router = useRouter();

/* ============================================================
 * 响应式状态
 * ============================================================ */
// 后端 /insights 响应原样保存（topic / subTopics / scope / stats / entities / relations / docs / chunkItems）
// 整个页面四个 tab 都渲染这一份数据，换主题 / 换范围时整体替换对象即可触发全量重算
const data = ref({ entities: [], relations: [], docs: [], chunkItems: [], chunks: [], stats: {}, subTopics: [] });
// 加载态 / 错误文案
// loading 控制列表区显示"加载中…"；loadError 有值时优先显示错误文案（覆盖空态）
const loading = ref(true);
// 请求失败时写这里的文案，模板 v-else-if 会把它显示在列表区
const loadError = ref('');
// 主题下拉候选 + 当前选中
// topics 来自 /api/topics；topicSel 是当前查看的主题 id，也是请求 /insights 的路径参数
const topics = ref([]);
// 当前主题 id：切主题下拉会改它，load() 用它拼接口路径
const topicSel = ref('');
// 子图列表 + 当前范围（'' = 总图并集）
// subs 由接口返回的 subTopics 回填；subSel 为空表示看总图（所有子图取并集）
const subs = ref([]);
// 当前范围：空串 = 总图并集，否则是某个子图的 id
const subSel = ref('');
// 实体类型筛选（用户要求：工具行内"下拉复选框"，与"共 N 条"一行融为一体；
// 每个主题/子图各自一套类型，有哪些显示哪些）
// typeColors：类型 → 色块颜色，下拉选项里的小方块用
const typeColors = ref({});
// selectedTypes：当前勾选的类型集合，空数组 = 全不选（实体列表也跟着空）
const selectedTypes = ref([]);
// 文档列表分页（用户要求"默认10行，可选择一页多少行"）
// docPage 是当前页码（1 基），docPageSize 是本页条数；由 DocTable 的 el-pagination 回写
const docPage = ref(1);
// 本页条数：用户可在分页条上切换（10 / 20 / 50 等），改动时页码会重置为 1
const docPageSize = ref(10);
/**
 * pagedDocs —— 文档 tab 当前页的数据切片，直接作为 el-table 的 rows。
 * 用 computed 而不是在事件里手动切片：页码或页大小一变，Vue 自动重算并重渲染表格。
 * 关键路径出错后果：切片下标算错会漏掉首条或末条文档，用户会以为文档丢了。
 */
const pagedDocs = computed(() => {
  // data.docs 是全量文档数组，这里按当前页码切出本页切片给 DocTable 渲染
  const list = data.value.docs || [];
  // (page-1)*pageSize = 本页第一条在数组里的下标（0 基）
  const start = (docPage.value - 1) * docPageSize.value;
  // slice 左闭右开，正好取 pageSize 条（末页不足时取剩余全部）
  return list.slice(start, start + docPageSize.value);
});
// 当前激活的 tab（entities/relations/docs/chunks）
// 点上方四个统计块或 URL 的 ?tab= 都会改它，模板按它决定渲染哪种列表
const activeTab = ref('entities');
// 块详情弹窗（用户要求"点击块进入块详情"）
// chunkDlgOpen 控制弹窗显隐；chunkLoading 显示"加载中"；chunkInfo 存 /api/chunks/{id}/detail 的返回
const chunkDlgOpen = ref(false);
// 详情请求进行中为 true，弹窗里显示"加载中…"而不是空白
const chunkLoading = ref(false);
// 当前块的详情对象（chunkId / docs / content / entities / relations），null 表示还没拿到
const chunkInfo = ref(null);

/* ============================================================
 * 派生：四个统计块（可点切 tab）
 * ============================================================ */
/**
 * tabs —— 页面顶部四个统计块的配置（文案 + 数字 + tab key）。
 * 数字优先用后端 stats（按当前范围聚合的权威值），缺失时退回数组长度兜底。
 * 关键路径：key 必须与模板 v-else-if 的分支名一致，写错会点了没反应。
 */
const tabs = computed(() => [
  // 实体块：stats 缺失时用实体数组长度顶上
  { key: 'entities',  label: '实体', count: data.value.stats?.entities  || data.value.entities.length },
  // 关系块：stats 缺失时用关系数组长度顶上
  { key: 'relations', label: '关系', count: data.value.stats?.relations || data.value.relations.length },
  // 文档块：stats 缺失时用文档数组长度顶上
  { key: 'docs',      label: '文档', count: data.value.stats?.docs      || data.value.docs.length },
  // 块块：stats 缺失时用带内容的块数组长度顶上
  { key: 'chunks',    label: '块',   count: data.value.stats?.chunks    || data.value.chunkItems.length }
// 四个统计块配置组装完毕，模板 v-for 直接渲染
]);

/* ============================================================
 * 实体类型筛选（与图谱页同款：每个主题/子图各自一套类型）
 *   - typeList：当前实体中实际出现的类型
 *   - typeColors：类型→颜色映射
 *   - selectedTypes：当前已勾选的类型（默认全选）
 *   - filteredEntities：按选中类型过滤后的实体，给 EntityList 渲染
 * ============================================================ */
/**
 * entityTypes —— 当前范围下实体里实际出现过的类型列表（去重 + 排序）。
 * 下拉筛选只展示这些类型，避免出现"选了某类型却一条实体都没有"的空选项。
 */
const entityTypes = computed(() => {
  // 用 Set 去重收集所有实体的 type，保证下拉里每个类型只出现一次
  const set = new Set();
  // 遍历实体数组，只把有 type 的塞进集合（脏数据里的空 type 直接跳过）
  (data.value.entities || []).forEach(e => { if (e.type) set.add(e.type); });
  // Set 转数组并排序，让筛选列表顺序稳定（不随实体顺序抖动）
  return Array.from(set).sort();
});

/**
 * watch(entityTypes) —— 实体类型集合一变（换主题 / 换范围 / 数据回填）就重置筛选状态。
 * 处理逻辑：按类型生成色块颜色，并把 selectedTypes 重置为"全选"，默认展示全部实体。
 * immediate: true 让首次数据为空时也先跑一遍，保证 typeColors / selectedTypes 有初值。
 * 关键路径：不重置会导致新主题沿用旧主题的勾选，出现"一条实体都看不到"。
 */
watch(entityTypes, (types) => {
  // 临时对象收集「类型 → 色块颜色」，一次写回 ref 只触发一次更新
  const colors = {};
  // 每个类型从统一调色板取背景色，保证与图谱页节点同色
  types.forEach(t => { colors[t] = entityTypeColor(t).bg; });
  // 整体替换颜色映射，模板里的色块小方块随即刷新
  typeColors.value = colors;
  // 默认全选：进入新范围时用户期望看到全部实体，而不是空列表
  selectedTypes.value = types.slice();
  // 第三个参数是 watch 选项：immediate 让回调在组件初始化时就先跑一次
}, { immediate: true });

/**
 * displaySelectValue —— 实体类型多选框的"读写代理"。
 * get：全选时压缩成哨兵值 ['__ALL__']，让工具条上只显示一个"全选"标签；
 *      部分选中时原样给已选数组，工具条上平铺成多个标签。
 * set：写入值带哨兵就展开成全选，否则只保留真实类型。
 * 关键路径：哨兵值漏过滤会被当成真实类型存进 selectedTypes，实体将全部被过滤掉。
 */
const displaySelectValue = computed({
  // getter：决定 el-select 的输入框里显示什么标签
  get() {
    // 有类型且勾选数量等于类型总数 = 全选态，用哨兵值呈现
    if (entityTypes.value.length && selectedTypes.value.length === entityTypes.value.length) {
      // 只返回哨兵，工具条上就只出现一个"全选"标签
      return ['__ALL__'];
    }
    // 非全选：原样返回已选类型数组，工具条上平铺成多个标签
    return selectedTypes.value;
  },
  // setter：el-select 每次勾选 / 取消都会把新数组写回来
  set(arr) {
    // 入参可能是 null，先兜成空数组，避免 includes 报错
    const list = arr || [];
    // 含哨兵 __ALL__ 说明用户点了"全选"选项，展开成全部类型
    if (list.includes('__ALL__')) {
      // slice 复制一份，避免把 computed 的返回值直接引用给 ref
      selectedTypes.value = entityTypes.value.slice();
    // 不含哨兵：把真实类型数组存下来（这里再补一次过滤，保持数据干净）
    } else {
      // 剔除可能混进来的哨兵值，只保留真实类型
      selectedTypes.value = list.filter(v => v !== '__ALL__');
    }
  }
});

/*
 * setSelectedTypes —— el-select multiple 的更新回调（用户要求更直观的交互）：
 *   - 点"全选" tag 的 ×（或勾选 __ALL__ 选项）→ 选中全部类型
 *   - 勾掉"全选" tag → 清空为"全不选"
 *   - 勾选/取消某个具体类型 → 正常增删该项
 *   全不选时列表为空（用户明确要求全不选隐藏全部实体）
 */
/**
 * setSelectedTypes —— el-select 多选的更新回调（不用 v-model，以便识别"全选哨兵"）。
 * 分支规则：带哨兵且原先没全选 → 全选；不带哨兵且原先全选但收到空数组 → 全不选；其余按实际增删。
 * 业务后果：全不选时一律返回空集合，模板据此隐藏全部实体（用户明确要求的行为）。
 */
function setSelectedTypes(arr) {
  // 入参可能是 undefined，兜成空数组
  const list = arr || [];
  // 传入含 __ALL__ 且原先未全选 → 视为"点了全选"
  if (list.includes('__ALL__') && selectedTypes.value.length !== entityTypes.value.length) {
    // 直接把全部类型灌进去（slice 复制，避免后续改到 computed 的返回值）
    selectedTypes.value = entityTypes.value.slice();
    // 处理完立刻返回，不再走下面的普通增删逻辑
    return;
  }
  // 传入不含 __ALL__ 且原先全选 → 视为"勾掉了全选" → 全不选
  if (!list.includes('__ALL__') && selectedTypes.value.length === entityTypes.value.length && list.length === 0) {
    // 空数组 = 一个类型都不选，实体列表随之清空
    selectedTypes.value = [];
    // 全不选场景处理完毕，提前返回
    return;
  }
  // 常规增删：剔除可能混进来的哨兵值，只保留真实类型
  selectedTypes.value = list.filter(v => v !== '__ALL__');
}
/**
 * selectAllTypes —— 下拉底部"全选"快捷键：一次性勾上当前所有实体类型。
 */
// 复制全部类型写回勾选集合，实体列表恢复完整
function selectAllTypes() { selectedTypes.value = entityTypes.value.slice(); }
/**
 * selectNoneTypes —— 下拉底部"全不选"快捷键：清空勾选，实体列表随之隐藏。
 */
// 置空勾选集合，filteredEntities 会立刻变成空数组
function selectNoneTypes() { selectedTypes.value = []; }

/**
 * filteredEntities —— 按勾选的类型过滤后的实体，交给 EntityList 渲染。
 * 用 Set 做包含判断（O(1)），实体上千条时也不会在筛选上卡顿。
 * 关键路径：若空勾选被当成"显示全部"，用户点"全不选"会看起来毫无反应，所以这里必须返回空数组。
 */
const filteredEntities = computed(() => {
  // 一个都没勾选 = 全部隐藏（而非显示全部），与 DocDetailView 行为一致
  if (!selectedTypes.value.length) return [];
  // Set.has 是 O(1)，比在 filter 里用 indexOf 快（实体多时不卡顿）
  const set = new Set(selectedTypes.value);
  // 只保留类型在勾选集合里的实体，filteredEntities 变化会自动触发重渲染
  return (data.value.entities || []).filter(e => set.has(e.type));
});

/* ============================================================
 * 工具函数
 * ============================================================ */
/**
 * goBack —— 顶部"‹ 返回"按钮：原地跳回当前主题的详情页。
 * 与 🏠 首页按钮的区别：这里回的是"主题页"，不是应用首页；主题 id 缺失时路由会拼成空串。
 */
function goBack() {
  // topicSel 为空时 encodeURIComponent('') 仍是空串，路由会落到 /topic/ 根路径
  router.push('/topic/' + encodeURIComponent(topicSel.value || ''));
}
// 🏠 首页按钮：一键回应用首页（主题卡片墙）
function goHome() { router.push('/'); }
/**
 * relLabel —— 关系三元组中间那段的显示文案（关系名）。
 * 优先级：关键词首个 → 描述截断 → Neo4j 关系 type → "相关"。
 * 关键路径：三段都取不到会让胶囊显示 DIRECTED 这类无意义标签，所以必须有中文兜底。
 */
function relLabel(r) {
  // 关系对象为空（脏数据）直接给空串，模板里就不会渲染出 undefined
  if (!r) return '';
  // 优先取关系关键词（relKeywords）：用正则兼容中英文逗号/分号分隔后取第一个
  if (r.relKeywords) {
    // 按中英文逗号 / 分号切开，去首尾空白并剔除空串，得到候选关键词数组
    const k = String(r.relKeywords).split(/[,，;；]/).map(s => s.trim()).filter(Boolean);
    // 至少有一个关键词就用第一个当显示名
    if (k.length) return k[0];
  }
  // 次选描述文本：超 16 字截断加省略号，防止胶囊被撑爆
  if (r.relDesc) {
    // 去首尾空白，避免显示成一串空格开头的句子
    const d = String(r.relDesc).trim();
    // 超过 16 字只留前 14 字 + 省略号，容器不至于被撑变形
    return d.length > 16 ? d.substring(0, 14) + '…' : d;
  }
  // 都没有则回退 Neo4j 关系 type（避免显示 DIRECTED 这类无意义标签）
  return r.rel || '相关';
}
// 点文档行 → 新页签打开文档详情（tab 可选：点计数数字时跳对应页签）
/**
 * openDoc —— 文档 tab 里点行 / 点块详情里的文档 → 新页签打开文档详情页。
 * tab 参数用来直达"原文 / 块 / 实体 / 关系"某个页签（点计数数字时带上）。
 */
function openDoc(d, tab) { openTab('/doc/' + encodeURIComponent(d.id) + (tab ? '?tab=' + tab : '')); }
// 点主题名 → 新页签打开该主题页
/**
 * openTopic —— 点文档行里的主题名 → 新页签打开该主题详情页。
 * 没有 topicId 的文档（未归主题）点了不跳，避免打开一个空主题页。
 */
function openTopic(d) {
  // 文档对象或主题 id 缺失 → 直接返回，按钮点击无副作用
  if (!d || !d.topicId) return;
  // 主题 id 转义后拼进 hash 路由
  openTab('/topic/' + encodeURIComponent(d.topicId));
}
// 点子主题名 → 有子图标识进子图，否则回退到主题页
/**
 * openSub —— 点文档行里的子主题名 → 新页签进对应子图。
 * 有 subTopicLabel（图数据库里的 label）就走图谱页；没有就退回主题页，
 * 因为没挂子图的文档本来就没有可画的子图。
 */
function openSub(d) {
  // 缺文档或缺主题 id 时不跳转
  if (!d || !d.topicId) return;
  // 有子图 label：进该子图的图谱视图，并带上 topicId 让后端知道在哪个主题下过滤
  if (d.subTopicLabel) {
    // 子图 label 作为路径段，topicId 作为 query，两者一起才能定位到这张子图
    openTab('/graph/' + encodeURIComponent(d.subTopicLabel) + '?topicId=' + encodeURIComponent(d.topicId));
  // 没有子图 label：退一步进主题页，至少能看到这个文档归属的主题
  } else {
    // 主题页地址：只带 topicId，落地后能看到该主题下所有子图与文档
    openTab('/topic/' + encodeURIComponent(d.topicId));
  }
}
// 点"模板"列的徽章 → 打开该主题的抽取模板页（主题设置抽屉的"抽取提示词"tab）
/**
 * openTemplate —— 点文档表格"模板"列的徽章 → 新页签打开该主题的抽取提示词设置。
 * 用 ?settings=prompt 让主题页进页后直接展开设置抽屉的"抽取提示词"分页。
 */
function openTemplate(d) {
  // 缺文档或缺主题 id 时不跳转（无归属主题就无模板可看）
  if (!d || !d.topicId) return;
  // settings=prompt 是主题页约定的入参，负责自动打开抽屉到指定分页
  openTab('/topic/' + encodeURIComponent(d.topicId) + '?settings=prompt');
}

// 文档"概览"弹窗（共享组件 DocInfoDialog 自己管加载；这里只管开关 + 当前文档 id）
// infoDialogOpen 控制弹窗显隐，infoDocId 是传给弹窗的文档主键
const infoDialogOpen = ref(false);
// 当前要预览的文档 id：DocInfoDialog 拿它去请求概览数据
const infoDocId = ref('');
/**
 * openInfo —— 点文档行"概览" → 打开共享的文档概览弹窗。
 * 弹窗内部自己去拉详情，这里只负责把 id 传进去并置为显示。
 */
function openInfo(d) {
  // 先记下要看哪条文档，弹窗挂载后按这个 id 发请求
  infoDocId.value = d.id;
  // 再打开弹窗：顺序反了会让弹窗先用旧 id 发一次请求
  infoDialogOpen.value = true;
}

/**
 * downloadDoc —— 文档行"下载"按钮：走后端 /api/docs/{id}/download 拉原始文件。
 * 框架原理：fetch 拿到 Response 后先判 r.ok（HTTP 层是否成功），再读 blob 触发浏览器保存；
 * 文件名优先用 Content-Disposition 里的（后端已按 UTF-8 编码，中文名不会乱码）。
 * 出错后果：不 revoke 临时 URL 会泄漏内存；不判 r.ok 会把错误页当成文件下载下来。
 */
async function downloadDoc(d) {
  // 没有文档或没有 id → 直接返回，避免请求 /api/docs/undefined/download
  if (!d || !d.id) return;
  // 整段网络 + 文件处理都可能抛错，统一 catch 弹提示
  try {
    // fetch 默认不发错误 reject，必须先看 r.ok 判断 HTTP 层是否成功
    const r = await fetch('/api/docs/' + encodeURIComponent(d.id) + '/download');
    // HTTP 层失败（文件被删 / 未授权）走这里，不往下读文件体
    if (!r.ok) {
      // r.ok 为 false 说明后端拒绝（如文件已删），弹出后端错误信息后终止
      let m = '下载失败';
      // 尝试读后端 JSON 里的 error 字段；body 不是 JSON 时静默保留默认文案
      try { m = (await r.json()).error || m; } catch (_) {}
      // 把后端原因直接告诉用户
      ElMessage.error(m);
      // 失败分支到此结束，不再生成下载链接
      return;
    }
    // 响应体转成 Blob（二进制大对象）才能触发浏览器保存文件
    const blob = await r.blob();
    // 文件名兜底：记录里的 filename 丢了就用 id + .bin，保证下载不中断
    let fileName = d.filename || (d.id + '.bin');
    // 从 Content-Disposition 响应头解析后端给的原始文件名
    const cd = r.headers.get('Content-Disposition') || '';
    // 先试 RFC 5987 的 filename*=UTF-8''xxx（支持中文），再退普通 filename="xxx"
    const m = cd.match(/filename\*=UTF-8''([^;]+)/i) || cd.match(/filename="?([^";]+)"?/i);
    // 命中则解码；解码失败（非法转义）保持上面的兜底文件名
    if (m && m[1]) { try { fileName = decodeURIComponent(m[1]); } catch (_) {} }
    // Blob 不能直接下载，先在内存里生成临时 URL，再用 <a download> 触发保存
    const url = URL.createObjectURL(blob);
    // 造一个隐藏的 <a> 元素充当"下载触发器"
    const a = document.createElement('a');
    // href 指向临时 URL，download 属性决定浏览器保存时的默认文件名
    a.href = url; a.download = fileName;
    // 挂到 body 上才能 click（部分浏览器要求元素在文档里），点完立刻移除
    document.body.appendChild(a); a.click(); a.remove();
    // 下载触发后立即 revoke 释放内存，避免 Blob 泄漏
    URL.revokeObjectURL(url);
  // 网络层异常（断网 / 跨域 / 读流失败）都会落到这里
  } catch (e) {
    // 把异常信息一起弹出来，方便用户反馈问题
    ElMessage.error('下载失败：' + (e.message || e));
  }
}

// 文档行"删除"按钮（用户要求"文档列表每条记录右侧缺了删除按钮，只剩下批量"）：
// 与 DocView.delOne 一致 —— 确认后软删，刷新当前主题洞察数据
/**
 * delDoc —— 文档行"删除"按钮：二次确认后调 DELETE 做软删，再重拉洞察数据。
 * 流程：ElMessageBox.confirm（取消会 reject）→ DELETE /api/docs/{id} → reload。
 * 出错后果：删除后不刷新会让四个 tab 仍然显示这条文档，用户以为没删掉。
 */
async function delDoc(d) {
  // 没有文档或 id 时直接返回，避免发出 DELETE /api/docs/undefined
  if (!d || !d.id) return;
  // 确认框单独 try：取消属于正常操作，不需要弹错误
  try {
    // ElMessageBox.confirm 点取消会 reject，所以必须 try/catch 捕获取消操作
    await ElMessageBox.confirm(
      // 提示文案里带文件名，避免用户删错行
      '确认删除文档 "' + d.filename + '"？\n（软删，文件本体仍在对象存储）',
      // 弹窗标题
      '删除确认',
      // 警告图标 + 明确按钮文案，确认键标"删除"而不是默认"确定"
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    );
  // 用户点了"取消"或关闭弹窗 → 直接结束，不发请求
  } catch { return; }
  // 确认后走真正的删除请求
  try {
    // DELETE 请求做软删（标记 deleted），fetch 网络异常才会走 catch
    await fetch('/api/docs/' + encodeURIComponent(d.id), { method: 'DELETE' });
    // 先给一个成功反馈，用户不用等重拉完成
    ElMessage.success('已删除');
    // 删除成功后重拉洞察数据，让该文档从四个视图里消失
    await load();
  // 网络层异常才进这里（HTTP 4xx/5xx 不会 reject，属于现有实现的盲点）
  } catch (e) {
    // 把失败原因提示给用户
    ElMessage.error('删除失败：' + (e.message || e));
  }
}

/**
 * onChunkClick —— 块列表点击转发：因为 ChunkList 没自带点击回调（自己管展开），
 * 这里用 capture 阶段拦截点击：点"展开/收起"按钮不触发块详情；点卡片其它位置触发。
 * 框架原理：事件从内向外冒泡，卡片是兄弟关系而非父子，只能用 DOM 位置反推数组下标。
 * 出错后果：下标算错会打开相邻块的详情，用户看到的内容与点击的卡片不一致。
 */
function onChunkClick(e) {
  // 展开按钮在 ChunkList 内部，是 <button> 元素 → 放过
  if (e.target.closest('button')) return;
  // 从点击目标向上找块卡片根节点；没找到说明点在卡片之间的空隙
  const card = e.target.closest('.cl-item');
  // 不在这张卡片范围内 → 不弹详情
  if (!card) return;
  // 卡片在父容器 children 里的序号 = chunkItems 数组下标（转成真数组才能用 indexOf）
  const idx = Array.from(card.parentNode.children).indexOf(card);
  // 用下标回查数据；下标越界（列表刚刷新）时拿不到就是 undefined
  const item = data.value.chunkItems && data.value.chunkItems[idx];
  // 确实拿到块对象才弹详情，避免空点击打开空弹窗
  if (item) openChunk(item);
}

/**
 * openChunk —— 点块卡片 → 拉块详情并弹窗（用户要求"点击块进入块详情，
 * 知道属于哪个文档，有哪些实体和关系"）。数据来自 /api/chunks/{chunkId}/detail。
 * 关键路径：先开弹窗再请求，用户立刻看到加载态；finally 复位 loading，失败不会永久卡住。
 */
async function openChunk(c) {
  // 没有块或没有 chunkId（脏数据）→ 直接返回，不发无效请求
  if (!c || !c.chunkId) return;
  // 先开弹窗再请求：让用户立刻看到加载态，而不是点完没反应
  chunkDlgOpen.value = true;
  // 打开"加载中"占位，等详情回来再切换成内容
  chunkLoading.value = true;
  // 清掉上一次的详情，防止弹窗先闪出旧块内容
  chunkInfo.value = null;
  // 请求本身可能断网 / 返回非 JSON，统一 catch
  try {
    // encodeURIComponent 转义 chunkId 里的特殊字符（如 + / =），防止 URL 被截断
    const r = await fetch('/api/chunks/' + encodeURIComponent(c.chunkId) + '/detail');
    // 解析 JSON；后端约定用 ok 字段表示这次查询是否命中
    const j = await r.json();
    // j.ok 为 false 说明该 chunkId 在库里不存在，详情置空只显示空白弹窗
    chunkInfo.value = j && j.ok ? j : null;
  // 网络 / 解析失败：置空让弹窗显示空态，而不是抛错中断整个页面
  } catch (e) {
    // 详情置空，模板会走"空态"分支而不是残留在上一次的数据上
    chunkInfo.value = null;
  // finally 无论成败都会执行
  } finally {
    // finally 复位 loading，请求失败也不会让弹窗永远卡在"加载中"
    chunkLoading.value = false;
  }
}

/* ============================================================
 * 数据加载
 * ============================================================ */
// 拉主题列表（供顶部下拉切换）
/**
 * loadTopics —— 只负责填顶部"主题"下拉的候选列表，与网页主体数据无关。
 * 失败时静默降级为空列表（下拉没选项，但不影响用 URL 上的 topicId 直接看内容）。
 */
async function loadTopics() {
  // 主题列表接口很短，请求/解析失败都统一兜底，不让页面整体崩
  try {
    // GET /api/topics 拿全部主题
    const r = await fetch('/api/topics');
    // 解析 JSON 响应体
    const j = await r.json();
    // 约定字段是 topics；缺失或为空时给空数组，模板 v-for 不会报错
    topics.value = (j && j.topics) || [];
  // 断网 / 返回非 JSON → 下拉降级为空，页面其他区域照常可用
  } catch (_) { topics.value = []; }
}

// 拉洞察数据（带当前 topicSel + subSel 范围）
/**
 * load —— 页面核心数据加载：按当前主题 + 范围拉四个 tab 的全部数据。
 * 流程：拼 query（subTopicId / limit）→ GET /api/topics/{id}/insights → 校验 j.ok → 整体替换 data。
 * 关键路径：data 是四个 tab 的唯一数据源，这里失败会让整页停留在错误态。
 */
async function load() {
  // 没有选中主题就不发请求（否则会请求 /api/topics//insights 这种非法路径）
  if (!topicSel.value) return;
  // 进入加载态，列表区显示"加载中…"，避免用户看到上一次主题的旧数据以为已切换
  loading.value = true;
  // 清掉上一次的错误，否则成功回来了错误条还挂着
  loadError.value = '';
  // 网络 + 解析都可能失败，统一 catch 转成页面上的错误文案
  try {
    // URLSearchParams 自动做 URL 编码，比手工拼字符串安全（子主题 id 含特殊字符也不怕）
    const params = new URLSearchParams();
    // 范围为空（总图并集）时不传 subTopicId，让后端聚合全部子图
    if (subSel.value) params.set('subTopicId', subSel.value);
    // limit 限制单类返回条数，防止大主题一次拉几万条把页面卡死
    params.set('limit', '300');
    // 主题 id 作为路径参数，必须转义；query 由 params 统一编码
    const r = await fetch('/api/topics/' + encodeURIComponent(topicSel.value) + '/insights?' + params.toString());
    // 解析响应体；后端统一用 ok 字段表示业务层成功与否
    const j = await r.json();
    // j.ok 为 false 说明后端校验失败（如主题不存在），显示错误并保留原数据
    if (!j.ok) { loadError.value = '加载失败'; return; }
    // 补默认空数组，避免模板里出现 undefined
    data.value = {
      // 先把后端原样字段铺开（topic / scope 等附加信息后续可能用到）
      ...j,
      // 实体列表：实体 tab 与类型筛选都读它
      entities: j.entities || [],
      // 关系列表：关系 tab 直接渲染
      relations: j.relations || [],
      // 文档列表：文档 tab 的 el-table 数据源
      docs: j.docs || [],
      // 带内容的块列表：块 tab 的卡片数据源（{chunkId, content, preview}）
      chunkItems: j.chunkItems || [],
      // 只有 chunk id 的旧字段，保留兼容
      chunks: j.chunks || [],
      // 统计数字：顶部四个统计块优先取它
      stats: j.stats || {},
      // 子图列表：顶部"范围"下拉的候选
      subTopics: j.subTopics || []
    // data 对象到此结束：四个 tab 的数据源已经全部补齐
    };
    // 用返回的子图列表重建范围下拉（切主题后这里会变成新主题的子图）
    subs.value = data.value.subTopics;
  // 断网 / 解析失败 / 后端 5xx：把原因写进 loadError，模板优先展示错误文案
  } catch (e) {
    // 错误文案里带上原始 message，方便用户 / 开发定位是哪一步失败
    loadError.value = '加载失败：' + (e.message || e);
  // 无论成败都要结束加载态
  } finally {
    // 复位 loading，让列表区从"加载中…"切到真实内容或错误提示
    loading.value = false;
  }
}

/* 切主题：清范围 → 重拉（范围下拉由返回的 subTopics 重建） */
/**
 * onTopicChange —— 顶部"主题"下拉变化时的处理。
 * 必须先清空范围：旧主题的子图 id 属于另一张图，带过去会让后端查出 0 条。
 */
async function onTopicChange(tid) {
  // 先记录新主题，再清空范围——旧主题的子图 id 对新主题无意义
  topicSel.value = tid;
  // 范围重置为"总图（并集）"
  subSel.value = '';
  // 先把下拉选项清空，避免新主题数据回来前还显示旧主题的子图
  subs.value = [];
  // 用新主题重新拉四个 tab 的数据
  await load();
}
/* 切范围（总图并集 / 某子图）：直接重拉 */
/**
 * onSubChange —— 顶部"范围"下拉变化：主题不变，只改子图范围。
 * 直接重拉即可，后端会按 subTopicId 过滤（空值表示总图并集）。
 */
async function onSubChange() { await load(); }

/* ============================================================
 * 生命周期：URL 参数解析优先级
 *   ?topicId（入口带的） → URL :id 路由参数 → 第一个主题
 *   ?subTopicId → 预选范围
 *   ?tab → 预选 tab（主题页数字块/统计按钮点过来时带 tab=entities|relations|docs|chunks）
 * ============================================================ */
onMounted(async () => {
  // 先把主题候选拉回来，后面才好在列表里校验 tid 是否还存在
  await loadTopics();
  // 当前 URL 的 query（?topicId / ?subTopicId / ?tab 都从这里取）
  const q = route.query;
  // 主题：URL query 优先，其次路由 :id，最后第一个主题
  let tid = q.topicId || route.params.id || (topics.value[0] && topics.value[0].id) || '';
  // 若 tid 不在列表里（比如被删了），回落第一个
  if (tid && topics.value.length && !topics.value.some(t => t.id === tid)) {
    // 用第一个可用主题兜底，避免页面停在一个已不存在的主题上
    tid = topics.value[0].id;
  }
  // 写回当前主题，顶部下拉随 v-model 显示成该主题
  topicSel.value = tid;
  // 范围：URL 预选的子图
  if (q.subTopicId) subSel.value = String(q.subTopicId);
  // tab：URL 预选的视图（只接受已知的 4 个）
  if (q.tab && ['entities', 'relations', 'docs', 'chunks'].includes(String(q.tab))) {
    // 白名单校验通过才切 tab，防止乱传参数把页面切到空白分支
    activeTab.value = String(q.tab);
  }
  // 主题与参数都定下来后，发第一次洞察数据请求
  await load();
});
</script>

<style scoped>
/* ============================================================
 * 页面根容器：与首页/主题页同款三层渐变背景（风格统一）
 * ============================================================ */
.ins-page {
  height: 100%;
  overflow: auto;
  padding: 14px 20px 22px;
  box-sizing: border-box;
  background:
    radial-gradient(1200px 600px at 50% -6%, #c9dcf2 0%, rgba(201, 220, 242, 0) 68%),
    radial-gradient(900px 680px at 100% 104%, #c9e2d3 0%, rgba(201, 226, 211, 0) 62%),
    radial-gradient(840px 560px at 0% 102%, #dccdf0 0%, rgba(220, 205, 240, 0) 60%),
    linear-gradient(135deg, #e6edf7 0%, #e4e2f3 48%, #ece5f0 100%);
}

/* 顶部工具栏（用户要求"bar 调高 + 行高加 + 字大"） */
.ins-bar {
  display: flex; align-items: center; gap: 10px;
  margin-bottom: 14px; padding: 14px 18px;
  background: rgba(255, 255, 255, .78);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  backdrop-filter: blur(6px);
  /* 用户要求"行高高一点"：行高 1.6 让按钮 / label 看着不挤 */
  line-height: 1.6;
}
.ins-bar .title {
  /* 用户要求"里面的字大一点"：16 → 18 */
  font-size: 18px; font-weight: 800; color: #1f2937; margin-right: 6px;
}
.ins-bar .lbl {
  /* 用户要求"label 字大"：12 → 14 */
  font-size: 14px; color: #475569; font-weight: 700;
}
.ins-bar .spacer { flex: 1; }

/* 四个统计块（可点切 tab；active 时深紫渐变高亮） */
.ins-stats {
  display: grid; grid-template-columns: repeat(4, 1fr); gap: 12px;
  margin-bottom: 14px;
}
.ins-stats .st {
  background: rgba(255, 255, 255, .78);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  /* padding 12 → 16：方块更大，数字 / 标签更舒展 */
  padding: 16px 18px; text-align: center;
  cursor: pointer;
  backdrop-filter: blur(6px);
  transition: transform .15s, box-shadow .15s, border-color .15s;
}
.ins-stats .st:hover { transform: translateY(-2px); box-shadow: 0 8px 20px rgba(99, 102, 241, .18); }
/* 选中态：深紫渐变 + 白字（与 卡片同色系） */
.ins-stats .st.active {
  background: linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%);
  border-color: #2c3e6b;
}
.ins-stats .num {
  /* 用户要求"中文字调大"：24 → 30 */
  font-size: 30px; font-weight: 900;
  background: linear-gradient(92deg, #1f6feb, #9333ea);
  -webkit-background-clip: text; background-clip: text;
  -webkit-text-fill-color: transparent;
  line-height: 1.15;
}
.ins-stats .st.active .num { background: linear-gradient(92deg, #ffd257, #ff9f43); -webkit-background-clip: text; background-clip: text; }
/* 用户要求"描述文字字体调大"：12 → 15 */
.ins-stats .lbl { font-size: 15px; color: #475569; font-weight: 700; margin-top: 4px; letter-spacing: .5px; }
.ins-stats .st.active .lbl { color: #e2e8f5; }

/* 实体类型筛选：工具行内的下拉复选框（用户要求与"共 N 条"一行融为一体，
   不再是大块深蓝图例）。浅色胶囊风格，与 InsightListView 工具条同底色。
   用户最新要求"横向铺开、保持高度"：宽度随内容伸展（有上限），
   tags 单行不换行 + 超出隐藏，选再多类型也不会把工具行撑高。 */
.type-select {
  width: auto;        /* 内容撑开宽度，不再固定死宽 */
  max-width: 440px;   /* 工具行内上限，避免挤压右侧按钮 */
  flex: 0 1 auto;
}
.type-select :deep(.el-select__wrapper) {
  background: #f1f5f9;
  border-radius: 999px;
  box-shadow: 0 0 0 1px #c5d4e8 inset;
  /* 固定高度：选很多类型也不会把工具行撑高（保持单行条） */
  min-height: 28px;
  max-height: 28px;
  flex-wrap: nowrap;
  font-size: 12px;
}
/* tags 容器单行 + 超出隐藏：横向铺开、保持高度 */
.type-select :deep(.el-select__selection) {
  flex-wrap: nowrap;
  overflow: hidden;
}
.type-select :deep(.el-select__selection .el-tag) { flex: 0 0 auto; }
.type-select :deep(.el-select__wrapper.is-hover),
.type-select :deep(.el-select__wrapper.is-focused) { box-shadow: 0 0 0 1px #1f6feb inset; }
/* 下拉选项里的类型色块（与图谱页节点同配色） */
.type-opt { display: inline-flex; align-items: center; gap: 6px; }
.type-opt .sw { width: 11px; height: 11px; border-radius: 3px; box-shadow: 0 0 0 1px rgba(0,0,0,.12); display: inline-block; }
/* 下拉面板底部：全选 / 全不选 快捷行 */
.type-select-foot { display: flex; gap: 4px; padding: 2px 8px 6px; }
.type-lbl {
  font-size: 13px; font-weight: 700; color: #475569; white-space: nowrap;
  margin-right: 6px;
}

.ins-body {
  background: rgba(255, 255, 255, .92);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  padding: 10px;
  min-height: 320px;
  backdrop-filter: blur(4px);
}
.empty { text-align: center; padding: 40px 0; color: #64748b; }

/* 通用行：序号 + 内容（grid 布局，各类行用不同列模板） */
.list { display: flex; flex-direction: column; gap: 6px; }
.row {
  display: flex; align-items: center; gap: 10px;
  padding: 7px 10px;
  background: #f8fafc;
  border: 1px solid #eef2f7;
  border-radius: 8px;
  font-size: 13px;
}
.row .idx {
  flex: 0 0 30px; text-align: center;
  font-size: 11px; font-weight: 700; color: #6366f1;
  background: #e0e7ff; border-radius: 999px; padding: 2px 6px;
}

/* 实体行：名 + 类型胶囊 + 描述 */
.row.ent .name { flex: 0 0 160px; font-weight: 700; color: #1f2937; word-break: break-all; }
.row.ent .type {
  flex: 0 0 auto; font-size: 11px; color: #4338ca; background: #e0e7ff;
  padding: 2px 8px; border-radius: 999px; font-weight: 700;
}
.row.ent .desc { flex: 1; color: #475569; line-height: 1.6; min-width: 0; }

/* ============================================================
 * 关系三元组网格：一行 3 个，紧凑等距（用户要求）
 * 三元组 = 起点（蓝）—关系名（橙胶囊）→ 终点（绿），
 * 三段 1fr 等宽居中，一眼看出"谁是三元组"。
 * ============================================================ */
.rel-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; }
.rel-grid .empty { grid-column: 1 / -1; }
.tri {
  display: grid;
  grid-template-columns: 26px 1fr auto 1fr;
  align-items: center; gap: 6px;
  padding: 8px 10px;
  background: linear-gradient(135deg, #f8fafc 0%, #eef2ff 100%);
  border: 1px solid #e0e7ff;
  border-radius: 10px;
  font-size: 12.5px;
  min-width: 0;
}
.tri-idx {
  flex: 0 0 auto; text-align: center;
  font-size: 10px; font-weight: 700; color: #6366f1;
  background: #fff; border: 1px solid #c7d2fe; border-radius: 999px; padding: 1px 5px;
}
/* 起点：蓝色，超长省略 */
.tri-src {
  font-weight: 700; color: #1d4ed8;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  text-align: right;
}
/* 关系名：橙色胶囊（视觉焦点，让人一眼看出三元组中间是什么关系） */
.tri-rel {
  font-size: 11px; color: #b45309; background: #fef3c7; border: 1px solid #fde68a;
  padding: 2px 10px; border-radius: 999px; font-weight: 800;
  max-width: 130px;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
/* 终点：绿色，超长省略 */
.tri-tgt {
  font-weight: 700; color: #15803d;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  text-align: left;
}

/* 文档行：可点 → 进详情 */
.row.doc { cursor: pointer; transition: background .15s, border-color .15s; }
.row.doc:hover { background: #eef2ff; border-color: #c7d2fe; }
.row.doc .fname { flex: 1; font-weight: 600; color: #1f2937; word-break: break-all; }
.row.doc .chunks { flex: 0 0 auto; color: #64748b; font-size: 12px; }
.row.doc .time { flex: 0 0 auto; color: #94a3b8; font-size: 12px; }
.row.doc .go { flex: 0 0 auto; color: #6366f1; font-weight: 700; font-size: 12px; opacity: 0; transition: opacity .15s; }
.row.doc:hover .go { opacity: 1; }
/* 状态胶囊（与文档管理页同款配色） */
.status {
  display: inline-block; padding: 2px 8px; border-radius: 999px;
  font-size: 11px; font-weight: 700; background: #f1f5f9; color: #475569;
}
.status.s-extracted { background: #dcfce7; color: #15803d; }
.status.s-processing { background: #fef3c7; color: #b45309; }
.status.s-pending { background: #e0e7ff; color: #4338ca; }
.status.s-failed { background: #fee2e2; color: #b91c1c; }

/* ============================================================
 * 块列表：两列卡片（id + 内容预览），点击弹块详情（用户要求）
 * ============================================================ */
.chunk-list { display: grid; grid-template-columns: repeat(2, 1fr); gap: 8px; }
.chunk-list .empty { grid-column: 1 / -1; }
.chunk-card {
  background: linear-gradient(135deg, #f8fafc 0%, #f0f9ff 100%);
  border: 1px solid #e0f2fe;
  border-radius: 10px;
  padding: 10px 12px;
  cursor: pointer;
  transition: border-color .15s, box-shadow .15s, transform .15s;
  min-width: 0;
}
.chunk-card:hover {
  border-color: #38bdf8;
  box-shadow: 0 6px 16px rgba(56, 189, 248, .18);
  transform: translateY(-1px);
}
.cc-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.cc-id {
  flex: 1; font-family: ui-monospace, Menlo, Consolas, monospace;
  font-size: 11px; color: #0369a1; word-break: break-all; min-width: 0;
}
.cc-go { flex: 0 0 auto; font-size: 11px; color: #0284c7; font-weight: 700; opacity: 0; transition: opacity .15s; }
.chunk-card:hover .cc-go { opacity: 1; }
.cc-preview {
  font-size: 12px; color: #334155; line-height: 1.6;
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
}

/* ============================================================
 * 块详情弹窗内部排版
 * ============================================================ */
.dlg-loading { text-align: center; padding: 30px 0; color: #64748b; }
.dlg-body { display: flex; flex-direction: column; gap: 14px; }
.dlg-sec {}
.dlg-lbl {
  font-size: 12px; font-weight: 800; color: #1f2937;
  margin-bottom: 6px; padding-left: 8px;
  border-left: 3px solid #6366f1;
}
.dlg-mono { font-family: ui-monospace, Menlo, Consolas, monospace; font-size: 12px; color: #475569; word-break: break-all; }
.dlg-dim { font-size: 12px; color: #94a3b8; }
/* 原文全文：浅底大块，可滚动 */
.dlg-text {
  background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 8px;
  padding: 12px; font-size: 13px; line-height: 1.8; color: #1f2937;
  max-height: 280px; overflow-y: auto;
}
/* 所属文档行（可点跳文档详情） */
.dlg-doc {
  display: flex; align-items: center; gap: 10px;
  padding: 7px 10px; margin-bottom: 4px;
  background: #eef2ff; border: 1px solid #c7d2fe; border-radius: 8px;
  cursor: pointer; font-size: 13px;
  transition: background .15s;
}
.dlg-doc:hover { background: #e0e7ff; }
.dd-name { font-weight: 700; color: #1f2937; flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dd-topic { font-size: 11px; color: #6366f1; }
.dd-sub { font-size: 11px; color: #8b5cf6; }
.dd-go { font-size: 11px; color: #4f46e5; font-weight: 700; }
/* 实体胶囊组 */
.dlg-ent { display: inline-flex; align-items: center; gap: 6px; margin: 0 8px 6px 0; }
.de-name { font-weight: 700; color: #1f2937; font-size: 12.5px; }
.de-type { font-size: 10px; color: #4338ca; background: #e0e7ff; padding: 1px 7px; border-radius: 999px; font-weight: 700; }
/* 关系行 */
.dlg-rel {
  display: flex; align-items: center; gap: 8px;
  padding: 5px 8px; margin-bottom: 4px;
  background: #f8fafc; border-radius: 6px; font-size: 12.5px;
}
.dr-src { font-weight: 700; color: #1d4ed8; }
.dr-rel { font-size: 11px; color: #b45309; background: #fef3c7; padding: 1px 8px; border-radius: 999px; font-weight: 700; }
.dr-tgt { font-weight: 700; color: #15803d; }
</style>
