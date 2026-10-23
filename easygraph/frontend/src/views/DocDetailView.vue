<!--
  DocDetailView.vue —— EasyGraph 文档详情页（新页签打开）
  ------------------------------------------------------------
  路由：/doc/:id（:id = topic_file 主键）?tab=origin|chunks|entities|relations
  数据：GET /api/docs/{id}/detail
  用途（用户要求）：点文档管理中某行后新开页签进入，能看到
    - 文档元数据（主题 / 子主题 / 阶段 / 进度）
    - 该文档在克隆图中产生的 实体列表 / 关系列表
    - 该文档涵盖的 块 列表（chunk id）
    - 块的正文文本（用户要求"应该是块文本而不是块名称"）
  设计：4 个并列页签（原文 / 块 / 实体 / 关系）
    - 块 / 实体 / 关系 三页签都用 InsightListView 共享组件（用户要求"统一布局"）
    - 默认每页 10 条，可选页大小（用户要求"10行默认，可选一页多少行"）
  字号：用户要求"字体太小，调大" → 摘要卡、页签标题、内容均放大
-->
<template>
  <div class="dd-page">
    <!-- 第一行：菜单工具栏（筛选 + 按钮），所有可操作元素都在一行 -->
    <div class="dd-toolbar">
      <el-button size="default" @click="goBack">‹ 返回文档管理</el-button>
      <div class="lbl">主题</div>
      <el-select v-model="filter.topicId" placeholder="全部主题" clearable filterable size="default" style="width:180px" @change="onTopicChange">
        <el-option v-for="t in topics" :key="t.id" :label="t.title" :value="t.id" />
      </el-select>
      <div class="lbl">子主题</div>
      <el-select v-model="filter.subTopicId" placeholder="全部子主题" clearable :disabled="!filter.topicId" size="default" style="width:180px">
        <el-option v-for="s in subTopics" :key="s.id" :label="s.name" :value="s.id" />
      </el-select>
      <div class="lbl">文档</div>
      <el-select :model-value="props.id" placeholder="切换文档" filterable size="default" style="width:320px" @change="switchDoc">
        <el-option v-for="d in docsForSwitch" :key="d.id" :label="d.filename" :value="d.id" />
      </el-select>
      <span class="spacer"></span>
      <!--
        回到首页：本页原有"返回文档管理"只回列表页；
        用户要求所有页面都要能一键回首页（已有跳首页按钮的页面不必重复加），
        本页之前缺，所以补一个 —— 放工具栏最右，与返回按钮分离不混淆。
      -->
      <el-button size="default" @click="goHome">🏠 首页</el-button>
      <el-button size="default" type="primary" @click="download">⬇ 下载原文</el-button>
      <el-button size="default" @click="loadDetail">🔄 刷新</el-button>
    </div>

    <!-- 第二行：文档名 + 文件格式 + 关键摘要 -->
    <div v-if="data && data.file" class="dd-titlebar">
      <span class="title-icon">📄</span>
      <span class="title-name">{{ data.file.filename }}</span>
      <span v-if="data.file && data.file.filename" :class="['fmt', 'fmt-' + fileExt(data.file.filename)]">{{ fileExt(data.file) }}</span>
    </div>

    <!-- 加载 / 错误 -->
    <div v-if="loading" class="empty">加载中…</div>
    <div v-else-if="!data" class="empty">
      <div class="empty-icon">📄</div>
      <div class="empty-text">未找到该文档</div>
      <div class="empty-hint">它可能已被删除，或文档 id 不正确</div>
    </div>

    <template v-else>

      <!--
        顶部摘要卡：4 列（文档 / 主题 / 子主题 / 抽取段落）
          - 文档卡 / 抽取段落卡 → 切页签 (origin / chunks)
          - 主题 / 子主题 → 跳主题页 / 子图谱
          - 全部可点击（用户要求"卡片能点击跳转"）
        用户最新要求：
          - "卡片太高，高度收窄一点，原来的 2/3 就够了"
          - "宽度应该一样，四等分屏幕宽度自适应"
          - "鼠标悬停是卡片转深色"
        实现：padding 14x16 → 10x12（约 2/3），grid-template-columns repeat(4, 1fr) 四等分
      -->
      <div class="dd-summary">
        <div class="s-cell clickable" title="点击查看原文" @click="activeTab = 'origin'">
          <div class="s-lbl">文档</div>
          <div class="s-val">{{ data.file.filename }}</div>
          <div class="s-sub">{{ fmtTime(data.file.updatedAt) }}</div>
        </div>
        <div class="s-cell clickable" title="进入该主题图谱" @click="goTopic">
          <div class="s-lbl">主题</div>
          <div class="s-val"><span class="link">{{ data.topic && data.topic.title || data.file.topicId }}</span></div>
          <div class="s-sub">{{ data.topic && data.topic.description || '（无描述）' }}</div>
        </div>
        <!--
          子主题摘要卡 —— 用户最新要求：
            - 描述文字"不要写点击进入子图图谱，写主题页里面子图的描述文字"
            - 字号"文件、主题、子主题、抽取段落这些字太小，调大"
          显示子主题描述（来自后端 /api/docs/{id}/info 的 subTopicDescription），
          没有描述时显示"该子主题未提供描述"。
        -->
        <div class="s-cell clickable" :title="data.subTopicName ? '进入该子图图谱' : ''" @click="data.subTopicName && goSubGraph()">
          <div class="s-lbl">子主题</div>
          <div class="s-val">
            <span v-if="data.subTopicName" class="link">{{ data.subTopicName }}</span>
            <span v-else class="dim">未细分（主题总图）</span>
          </div>
          <!--
            显示子主题的描述（不是"点击进入..."的操作提示）：
              优先用 data.subTopicDescription（来自 /api/docs/{id}/info）
              兜底：显示"该子主题暂未提供描述"
          -->
          <div class="s-sub">
            {{ data.subTopicDescription || (data.subTopicName ? '该子主题暂未提供描述' : '并集（所有子图）') }}
          </div>
        </div>
        <div class="s-cell clickable" title="点击查看抽取段落" @click="activeTab = 'chunks'">
          <div class="s-lbl">抽取段落</div>
          <div class="s-val">{{ data.chunkCount || 0 }} 段</div>
          <div class="s-sub">{{ data.entityCount || 0 }} 个实体 · {{ data.relationCount || 0 }} 条关系</div>
        </div>
      </div>

      <!--
        ============================================================
        抽取提示词快照（新增，用户需求原文：
          "记录每个被抽取的文档所对应的抽取提示词，在文档管理页有反馈"）
        ------------------------------------------------------------
        为什么是"快照"而不是"当前主题提示词"：
          主题页可以随时改抽取提示词（PromptProfileService 会热加载到 LightRAG）。
          如果详情页显示"当前提示词"，用户会误以为这篇文档就是按这版抽的。
          所以后端在抽取完成时把当时的 YAML 全文抄进 topic_file.extract_prompt，
          这里渲染的是那一刻的副本 —— 改提示词不会倒改历史。
        折叠面板默认收起：正文通常有几十行，全展开会把下面的页签挤出屏幕。
        ============================================================
      -->
      <div class="dd-prompt">
        <div class="dp-head" @click="promptOpen = !promptOpen">
          <span class="dp-arrow" :class="{ open: promptOpen }">▸</span>
          <span class="dp-title">本次抽取使用的提示词</span>
          <!-- 有快照 → 显示抽取时间；没有 → 明确提示用的是内置默认 -->
          <span v-if="data.file.extractedAt" class="dp-meta">
            抽取完成于 {{ fmtTime(data.file.extractedAt) }}
          </span>
          <span v-else class="dp-meta dim">（无抽取时间记录）</span>
          <span class="spacer"></span>
          <span class="dp-badge" :class="data.file.extractPrompt ? 'has' : 'none'">
            {{ data.file.extractPrompt ? '已留档' : '内置默认' }}
          </span>
        </div>
        <div v-show="promptOpen" class="dp-body">
          <div class="dp-tip">
            这是这篇文档<strong>被抽取那一刻</strong>使用的实体类型提示词快照。
            主题页改提示词只对「之后上传 / 重抽取」的文档生效，不会倒改这里的内容；
            想让这篇按新提示词重跑，请到「文档管理」页对点它的「重抽取」。
          </div>
          <pre v-if="data.file.extractPrompt" class="dp-code">{{ data.file.extractPrompt }}</pre>
          <div v-else class="dp-empty">
            这篇文档抽取时没有记录提示词快照，使用的是 LightRAG 内置默认提示词。
            （之前的存量文档都属于这种情况；重新上传或点「重抽取」后会补齐。）
          </div>
        </div>
      </div>

      <!--
        四个页签：原文 / 块 / 实体 / 关系
          - 块 / 实体 / 关系 三页签都用 InsightListView 共享组件
            （用户最新："块、实体、关系都设置为10行默认，可选一页多少行"）
        字号：用户要求"页签字体太小，调大"
      -->
      <div class="dd-tabs">
        <div
          v-for="t in tabs"
          :key="t.key"
          :class="['tab', { active: activeTab === t.key }]"
          @click="activeTab = t.key">
          {{ t.label }}<template v-if="t.count != null">（{{ t.count }}）</template>
        </div>
      </div>

      <div class="dd-body">
        <!--
          原文页签：Markdown 渲染（用户要求"用 Markdown 格式显示原文"）
          这是用户要求"图谱点击实体/关系右侧弹窗下面查看原文按钮"应该跳到的页签
        -->
        <div v-if="activeTab === 'origin'" class="origin-view">
          <div v-if="!data.rawContent" class="empty-mini">暂无原文内容</div>
          <div v-else class="origin-md" v-html="renderedOrigin"></div>
        </div>

        <!--
          块列表：复用 InsightListView 共享组件（默认10行/页，可选页大小）
            - 用户要求"块/实体/关系三页签布局应该复用"
            - 用户要求"默认10行，可选一页多少行"
          @item-click 透传点击事件（块卡片非按钮 → 弹块详情）
        -->
        <div v-else-if="activeTab === 'chunks'">
          <InsightListView
              :items="data.chunkItems"
              :list-comp="ChunkList"
              layout="matrix"
              empty-text="该文档没有块"
              @item-click="onChunkClick" />
        </div>

        <!-- 实体列表：复用 InsightListView 共享组件（无点击事件，仅展示）
             实体类型筛选（用户要求：不再是深蓝大块图例，
             改为工具行内的"下拉复选框"，与"共 N 条"一行融为一体） -->
        <div v-else-if="activeTab === 'entities'">
          <InsightListView
              :items="filteredEntities"
              :list-comp="EntityList"
              layout="matrix"
              empty-text="没有实体">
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
                <!-- 下拉底部的 全选 / 全不选 快捷键（与图谱页图例同语义） -->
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

        <!-- 关系列表：复用 InsightListView 共享组件（无点击事件，仅展示） -->
        <div v-else-if="activeTab === 'relations'">
          <InsightListView
              :items="data.relations"
              :list-comp="RelationGrid"
              layout="matrix"
              empty-text="没有关系" />
        </div>
      </div>

      <!-- 块详情弹窗（与主题洞察页同款） -->
      <el-dialog v-model="chunkDlgOpen" title="块详情" width="760px" :close-on-click-modal="true">
        <div v-if="chunkLoading" class="dlg-loading">加载中…</div>
        <div v-else-if="chunkInfo" class="dlg-body">
          <div class="dlg-sec">
            <div class="dlg-lbl">块编号</div>
            <div class="dlg-mono">{{ chunkInfo.chunkId }}</div>
          </div>
          <div class="dlg-sec">
            <div class="dlg-lbl">所属文档</div>
            <div v-if="!chunkInfo.docs || !chunkInfo.docs.length" class="dlg-dim">未匹配到文档记录</div>
            <div v-for="doc in chunkInfo.docs" :key="doc.id" class="dlg-doc">
              <span class="dd-name">{{ doc.filename }}</span>
              <span class="dd-topic">{{ doc.topicTitle }}</span>
              <span v-if="doc.subTopicName" class="dd-sub">{{ doc.subTopicName }}</span>
            </div>
          </div>
          <div class="dlg-sec">
            <div class="dlg-lbl">原文内容</div>
            <div class="dlg-text">{{ chunkInfo.content || '（暂无文本）' }}</div>
          </div>
          <div class="dlg-sec">
            <div class="dlg-lbl">该块涉及的实体（{{ (chunkInfo.entities || []).length }}）</div>
            <div v-if="!chunkInfo.entities || !chunkInfo.entities.length" class="dlg-dim">无</div>
            <div v-for="(e, i) in (chunkInfo.entities || [])" :key="i" class="dlg-ent">
              <span class="de-name">{{ e.name }}</span>
              <span class="de-type">{{ e.type }}</span>
            </div>
          </div>
          <div class="dlg-sec">
            <div class="dlg-lbl">该块涉及的关系（{{ (chunkInfo.relations || []).length }}）</div>
            <div v-if="!chunkInfo.relations || !chunkInfo.relations.length" class="dlg-dim">无</div>
            <div v-for="(r, i) in (chunkInfo.relations || [])" :key="i" class="dlg-rel">
              <span class="dr-src">{{ r.source }}</span>
              <span class="dr-rel">{{ r.rel || r.keywords || '' }}</span>
              <span class="dr-tgt">{{ r.target }}</span>
            </div>
          </div>
        </div>
      </el-dialog>
    </template>
  </div>
</template>

<script setup>
/* ============================================================
 * 导入区
 * ============================================================ */
// 从 vue 引入组合式 API
import { ref, computed, onMounted, watch } from 'vue';
// vue-router 4：路由 props（id 由路由 :id 注入）+ router 原地返回
import { useRoute, useRouter } from 'vue-router';
// Element Plus 消息组件（取代原生 alert）
import { ElMessage } from 'element-plus';
// 跨视图共享组件：实体/关系/块列表（用户要求 DocDetailView + TopicInsightsView 统一布局）
// 块列表：卡片形态展示块 id 与内容预览，自带展开 / 收起
import ChunkList from '../components/ChunkList.vue';
// 实体列表：一行多条紧凑卡片，实体页签直接复用
import EntityList from '../components/EntityList.vue';
// 关系列表：三元组网格渲染（起点—关系—终点）
import RelationGrid from '../components/RelationGrid.vue';
// 实体类型筛选（用户要求：工具行内下拉复选框，不用大块图例）
import { entityTypeColor } from '../utils/entityTypePalette';
// 共享"矩阵+分页"容器（用户要求"块/实体/关系都10行默认，可选页大小"）
import InsightListView from '../components/InsightListView.vue';
// 轻量 Markdown 渲染器（前端自写，不依赖第三方库）
import { renderMarkdown } from '../utils/markdown.js';
// 公共展示格式化工具（时间）
import { fmtTime } from '../utils/format.js';

// 路由器实例：返回文档管理 / 回首页 / 切页签都靠它做原地跳转
const router = useRouter();
// 当前路由对象：onMounted 里读 ?tab= 决定进页先看哪个页签
const route = useRoute();

/**
 * props.id —— 路由 /doc/:id 注入的文档主键（后端 topic_file 表主键）。
 * 用 defineProps 而不是读 route.params，是让路由配置里可以 props: true 直接注入，组件内更省事。
 * 关键路径：id 为空时整页走"未找到该文档"空态，所有请求都不该发出。
 */
// 路由 props 注入的 id（topic_file 主键）
const props = defineProps({ id: { type: String, default: '' } });

// 详情原始响应（file/topic/subTopicId/subTopicLabel/chunks/chunkItems/entities/relations + *_count）
// null 表示还没加载成功：模板用 v-else-if="!data" 显示"未找到该文档"
const data = ref(null);
// 加载态 / 错误态
// loading 为 true 时页面只显示"加载中…"，防止详情没回来先渲染空卡片
const loading = ref(true);
/*
 * 当前激活的 tab —— 用户最新要求"点击进去详情应该默认打开原文卡片"
 * 默认值从 'chunks' 改为 'origin'（原文页签）；URL 上的 ?tab= 参数仍然优先
 */
// 默认落在"原文"页签：用户点文档进来最想先看正文，而不是块 id 列表
const activeTab = ref('origin');
/*
 * 抽取提示词快照面板是否展开。
 * 默认收起：YAML 正文一般 40~80 行，展开会把下面的页签挤出首屏；
 * 但用户想核对时点标题栏一行即可展开（不额外打接口，数据已在 detail 响应里）。
 */
// 抽取提示词快照面板是否展开：默认 false，折叠时不占首屏高度
const promptOpen = ref(false);
// 块详情弹窗状态（与主题洞察页一致）
// chunkDlgOpen 控制显隐；chunkLoading 显示"加载中"；chunkInfo 存详情接口返回
const chunkDlgOpen = ref(false);
// 是否正在请求块详情，true 时弹窗里显示"加载中…"
const chunkLoading = ref(false);
// 当前块的详情对象，null 表示还没拿到或该块不存在
const chunkInfo = ref(null);
// 块"展开 / 收起"状态：key = chunkId
// 用对象当字典，记录每张块卡片当前是否展开全文，块多时比数组查找快
const expanded = ref({});
// 实体类型筛选（用户要求：工具行内"下拉复选框"，与"共 N 条"一行融为一体；
// 每个主题/文档各自一套类型，有哪些显示哪些）
// typeColors：类型 → 色块颜色；selectedTypes：当前勾选的类型（空 = 全不选）
const typeColors = ref({});
// 当前勾选的实体类型集合，空数组时实体列表整体隐藏
const selectedTypes = ref([]);

// ============== 文档切换器数据（主题 / 子主题 / 候选文档） ==============
// 主题列表（用于顶部下拉）
// 只用于"主题"筛选下拉的候选，失败时下拉为空但不影响详情主数据
const topics = ref([]);
// 当前筛选的 主题 / 子主题
// 这两个值同时喂给"切换文档"下拉，决定候选文档列表的范围
const filter = ref({ topicId: '', subTopicId: '' });
// 当前主题下的子主题列表
// 选主题后拉取，作为"子主题"下拉候选；切主题时必须清空重拉
const subTopics = ref([]);
// 候选文档列表（按筛选条件过滤）
// 作为"切换文档"下拉的 data，最多 100 条
const docsForSwitch = ref([]);

/**
 * loadTopics —— 填顶部"主题"筛选下拉的候选列表。
 * 与详情主数据无关，失败静默：下拉为空时用户仍能看当前文档的全部内容。
 */
// 进入页面后立刻取一次主题列表（默认全主题）
async function loadTopics() {
  // 网络 / 解析都可能失败，统一兜底，不让筛选器崩掉整个页面
  try {
    // /api 前缀必须带上（nginx 只代理 /api/）
    const r = await fetch('/api/topics');
    // fetch 两步式：先 Response 再解析 body
    const j = await r.json();
    // 字段名多形态兼容（topics/items/list），取到即填；失败静默——下拉空了不影响详情主数据
    if (j && j.ok) topics.value = j.topics || j.items || j.list || [];
  // 静默失败：下拉没选项，用户仍可正常看文档详情
  } catch (_) {}
}
/**
 * onTopicChange —— 顶部"主题"筛选变化：先清子主题，再拉该主题的子主题，最后刷新文档切换器。
 * 必须先清子主题：旧主题的子主题 id 放到新主题下必然对不上，会筛出 0 条文档。
 */
// 主题切换 → 拉子主题 + 默认把当前 doc 主题设置上
async function onTopicChange(val) {
  // 先清子主题选择和列表：换了主题旧子主题必然不匹配，不清会出现"子主题与主题不符"的脏筛选
  filter.value.subTopicId = '';
  // 清空子主题列表
  subTopics.value = [];
  // 清空主题（clearable）→ 候选文档也清空
  if (!val) { docsForSwitch.value = []; return; }
  // 拉子主题失败不影响详情，单独 try 兜住
  try {
    // 后端端点是 /sub_topics（下划线），响应字段是 sub_topics（snake_case）
    const r = await fetch('/api/topics/' + encodeURIComponent(val) + '/sub_topics');
    // 解析响应 JSON
    const j = await r.json();
    // 字段名多形态兼容（sub_topics/subTopics/items/list），取到即填
    if (j && j.ok) subTopics.value = j.sub_topics || j.subTopics || j.items || j.list || [];
  // 静默失败：子主题下拉为空，但主题筛选本身仍然生效
  } catch (_) {}
  // 刷新文档下拉列表
  refreshDocSwitch();
}
/**
 * refreshDocSwitch —— 按当前主题 / 子主题条件重拉"切换文档"下拉的候选。
 * 用 .then 链而不是 await：调用方都在同步上下文（下拉 change、loadDetail 内），
 * 不需要等结果；失败时清空候选，保证下拉不会显示过期文档。
 */
// 子主题或文子过滤变化时刷新文档下拉
function refreshDocSwitch() {
  // 自动 URL 编码，中文 id 安全
  const qs = new URLSearchParams();
  // 主题筛选有值才带 topicId 参数，避免空参数把后端结果过滤成 0 条
  if (filter.value.topicId) qs.set('topicId', filter.value.topicId);
  // 子主题筛选同理：有值才带上，让文档下拉只显示该子主题下的文档
  if (filter.value.subTopicId) qs.set('subTopicId', filter.value.subTopicId);
  // 切换器上限拉 100 条：够用且避免全量拉取拖慢
  qs.set('pageSize', '100');
  // 用 .then 链而非 await：本函数被多处同步调用，失败兜底空数组即可
  fetch('/api/docs?' + qs.toString())
    // fetch 第一步拿到的只是 Response 壳，.json() 才解析出真正的数据体
    .then(r => r.json())
    // 后端数据在 files 字段里，填给文档切换下拉；空数据兜底空数组
    .then(j => { docsForSwitch.value = (j && j.files) || []; })
    // 拉不到 → 切换器为空，但不影响主详情展示
    .catch(() => { docsForSwitch.value = []; });
}
/**
 * switchDoc —— 顶部"切换文档"下拉变化：新页签打开另一份文档。
 * 之所以新开页签而不是原地替换：用户常需要对照两份文档，保留原页更方便。
 */
// 切换文档（关掉原页 → 开新页签）
function switchDoc(newId) {
  // 没选 或 选了当前文档 → 不动，避免同 id 重复开页签
  if (!newId || newId === props.id) return;
  // 用 window.open 走 hash 路由（新页签）
  // 技巧：基于当前 URL 改 hash，自动继承 origin/port，部署在子路径也不会写死域名
  const u = new URL(window.location.href);
  // hash 路由：改 # 后部分不会触发整页刷新
  u.hash = '#/doc/' + encodeURIComponent(newId);
  // 新页签打开新文档页，原页签保留，方便用户切回对比
  window.open(u.toString(), '_blank');
}

// tab 列表（原文 / 块 / 实体 / 关系）—— 原文 tab 不显示数量
const tabs = computed(() => [
  // 原文页签：不统计数量（count 为 null 时模板不渲染括号）
  { key: 'origin',    label: '原文', count: null },
  // 块页签：优先用后端给的 chunkCount，没有就用数组长度兜底
  { key: 'chunks',    label: '块',     count: data.value?.chunkCount    || (data.value?.chunks    || []).length },
  // 实体页签：数量优先取后端 entityCount，?. 保证 data 未加载时不出错
  { key: 'entities',  label: '实体',   count: data.value?.entityCount  || (data.value?.entities  || []).length },
  // 关系页签：同理；computed 依赖 data，详情加载完成自动重算刷新徽标
  { key: 'relations', label: '关系',   count: data.value?.relationCount|| (data.value?.relations || []).length }
// 四个页签配置组装完毕，模板 v-for 渲染成页签条
]);

/* ============================================================
 * 实体类型筛选（与图谱页同款：每个主题/文档各自一套类型）
 *   - typeList：当前实体中实际出现的类型
 *   - typeColors：类型→颜色映射
 *   - selectedTypes：当前已勾选的类型（默认全选）
 *   - filteredEntities：按选中类型过滤后的实体，给 EntityList 渲染
 * ============================================================ */
/**
 * entityTypes —— 本文档实体里实际出现过的类型（去重 + 排序）。
 * 下拉筛选只列这些类型，避免出现选了却一条实体都没有的空选项。
 */
const entityTypes = computed(() => {
  // Set 去重：同一类型出现多次只留一个
  const set = new Set();
  // 遍历实体，只收集有 type 的（脏数据里的空 type 跳过）
  (data.value?.entities || []).forEach(e => { if (e.type) set.add(e.type); });
  // 转数组并排序，让筛选列表顺序稳定，不随实体顺序抖动
  return Array.from(set).sort();
});

/**
 * watch(entityTypes) —— 类型集合变化（详情加载完成 / 切文档）时重置筛选状态。
 * 按类型生成色块颜色，并把勾选重置为"全选"，默认展示全部实体。
 * immediate: true 让组件初始化时也跑一遍，保证颜色与勾选有初值。
 * 关键路径：不重置会让新文档沿用旧文档的勾选，实体列表看起来是空的。
 */
watch(entityTypes, (types) => {
  // 临时对象攒「类型 → 颜色」，最后整体赋值，只触发一次渲染
  const colors = {};
  // 每个类型从统一调色板取背景色，和图谱页节点保持同色
  types.forEach(t => { colors[t] = entityTypeColor(t).bg; });
  // 整体替换颜色映射，下拉里的小色块随之刷新
  typeColors.value = colors;
  // 默认全选：新文档进来应先看到全部实体
  selectedTypes.value = types.slice();
  // 第三个参数：immediate 让回调在初始化时立即执行一次
}, { immediate: true });

/**
 * displaySelectValue —— 实体类型多选框的"读写代理"。
 * get：全选时压缩成哨兵 ['__ALL__']，工具条上只显示一个"全选"标签；
 *      部分选中时原样返回数组，工具条上平铺多个标签。
 * set：写入值含哨兵就展开成全选，否则只保留真实类型。
 * 关键路径：哨兵值漏过滤会被当成真实类型，实体将被全部过滤掉。
 */
const displaySelectValue = computed({
  // getter：决定 el-select 输入框里显示哪些标签
  get() {
    // 有类型且勾选数等于类型总数 = 全选态
    if (entityTypes.value.length && selectedTypes.value.length === entityTypes.value.length) {
      // 用哨兵值呈现，只显示一个"全选"标签
      return ['__ALL__'];
    }
    // 非全选：原样给已选类型数组
    return selectedTypes.value;
  },
  // setter：每次勾选 / 取消，el-select 都会把新数组写回来
  set(arr) {
    // 入参可能是 null，先兜成空数组
    const list = arr || [];
    // 带哨兵说明用户点了"全选"选项
    if (list.includes('__ALL__')) {
      // 展开成全部类型（slice 复制，避免直接引用 computed 返回值）
      selectedTypes.value = entityTypes.value.slice();
    // 不带哨兵：只保留真实类型
    } else {
      // 过滤掉可能混进来的哨兵值
      selectedTypes.value = list.filter(v => v !== '__ALL__');
    }
  }
});

/**
 * setSelectedTypes —— el-select 多选的更新回调（不用 v-model，以便识别"全选哨兵"）。
 * 分支规则：带哨兵且原先没全选 → 全选；不带哨兵且原先全选但收到空数组 → 全不选；其余按实际增删。
 * 业务后果：全不选时返回空集合，模板据此隐藏全部实体（用户明确要求的行为）。
 */
function setSelectedTypes(arr) {
  // 入参可能是 undefined，兜成空数组再判断
  const list = arr || [];
  // 传入含 __ALL__ 且原先未全选 → 视为"点了全选"
  if (list.includes('__ALL__') && selectedTypes.value.length !== entityTypes.value.length) {
    // 全部类型一次灌进去
    selectedTypes.value = entityTypes.value.slice();
    // 处理完提前返回，不走普通增删
    return;
  }
  // 传入不含 __ALL__ 且原先全选 → 视为"勾掉了全选" → 全不选
  if (!list.includes('__ALL__') && selectedTypes.value.length === entityTypes.value.length && list.length === 0) {
    // 空数组 = 一个类型都不选，实体列表随之清空
    selectedTypes.value = [];
    // 全不选处理完提前返回
    return;
  }
  // 常规增删：剔除混进来的哨兵值，只保留真实类型
  selectedTypes.value = list.filter(v => v !== '__ALL__');
}
// 下拉底部"全选"快捷键：一次性勾上当前所有实体类型
function selectAllTypes() { selectedTypes.value = entityTypes.value.slice(); }
// 下拉底部"全不选"快捷键：清空勾选，实体列表随之隐藏
function selectNoneTypes() { selectedTypes.value = []; }

/**
 * filteredEntities —— 按勾选类型过滤后的实体，交给 EntityList 渲染。
 * 用 Set 做包含判断（O(1)），实体上千条也不会在筛选上卡顿。
 * 关键路径：空勾选必须返回空数组（而不是"显示全部"），否则"全不选"看起来毫无反应。
 */
const filteredEntities = computed(() => {
  // 一个都没勾选 = 全部隐藏，与主题洞察页行为保持一致
  if (!selectedTypes.value.length) return [];
  // 勾选集合转 Set，让每条实体的判断降到 O(1)
  const set = new Set(selectedTypes.value);
  // 只保留类型在勾选集合内的实体，返回值变化自动触发列表重渲染
  return (data.value?.entities || []).filter(e => set.has(e.type));
});

/* ============================================================
 * URL ?tab=xxx 解析（用户最新要求）
 * ------------------------------------------------------------
 *   用户要求"图谱右侧原文按钮应该跳到原文页签，而不是块页签"。
 *   后端/前端通过 ?tab=origin 跳转进来时，直接置 activeTab = 'origin'，
 *   用户看不到中间的"块"页签一闪而过。
 *
 *   允许值：origin / chunks / entities / relations（其它忽略）
 * ============================================================ */
/**
 * resolveTabFromUrl —— 进页时读 URL 上的 ?tab=，决定默认落在哪个页签。
 * 白名单校验（origin / chunks / entities / relations）：乱传的值直接忽略，
 * 否则 activeTab 会被设成模板里没有的分支名，整页列表区变空白。
 */
function resolveTabFromUrl() {
  // 没有 tab 参数就取空串，后面白名单校验自然不通过
  const q = (route.query && route.query.tab) ? String(route.query.tab) : '';
  // 合法页签名白名单，必须与模板里的 v-if 分支一一对应
  const allow = ['origin', 'chunks', 'entities', 'relations'];
  // 命中白名单才切页签，保证非法参数不会把页面切到空白
  if (allow.includes(q)) activeTab.value = q;
}

// 原文 Markdown 渲染（用户要求"用 Markdown 格式显示原文"；用前端自带 renderMarkdown）
/**
 * renderedOrigin —— 原文页签的渲染结果（Markdown → HTML 字符串）。
 * computed 依赖 data，详情加载完成自动重算；直接渲染 HTML 由模板 v-html 承接。
 * 关键路径：没做转义，原文里若含脚本标签会有 XSS 风险（只应由可信文档内容进入）。
 */
const renderedOrigin = computed(() => {
  // 取详情里的原始正文；data 还没回来时是 undefined
  const raw = data.value && data.value.rawContent;
  // 有正文才渲染，没有就返回空串让模板显示空态
  return raw ? renderMarkdown(raw) : '';
});

/**
 * openChunkDetail —— 点块卡片 → 拉块详情并弹窗（与主题洞察页的 openChunk 同一套逻辑）。
 * 先开弹窗再请求，用户立刻看到加载态；finally 复位 loading，失败也不会一直转圈。
 */
// 块详情弹窗（与主题洞察页 openChunk 一致）
async function openChunkDetail(c) {
  // 无 chunkId 的块（异常数据）防呆
  if (!c || !c.chunkId) return;
  // 先开弹窗再加载：用户立刻看到"加载中"反馈
  chunkDlgOpen.value = true;
  // 打开 loading 占位，等详情回来再切换内容
  chunkLoading.value = true;
  // 清掉上次弹窗的旧数据，避免闪现旧内容
  chunkInfo.value = null;
  // 请求 / 解析都可能失败，统一 catch 兜住
  try {
    // chunkId 必须转义，防止特殊字符把 URL 截断
    const r = await fetch('/api/chunks/' + encodeURIComponent(c.chunkId) + '/detail');
    // 解析 JSON；后端以 ok 字段表示是否命中
    const j = await r.json();
    // ok:false 视为无数据（弹窗显示空态）
    chunkInfo.value = j && j.ok ? j : null;
  // 网络异常时置空，弹窗显示空态而不是报错中断
  } catch (e) {
    // 详情置空，模板走空态分支而不是残留上一次的数据
    chunkInfo.value = null;
  // finally 一定执行，用来收尾 loading
  } finally {
    // 无论成败都关 loading，弹窗从"加载中"切到内容/空态
    chunkLoading.value = false;
  }
}
/**
 * onChunkClick —— 块卡片点击（捕获阶段拦截）。
 * InsightListView 把原生 DOM 事件透传出来，这里做两件事：
 * 1) 跳过"展开 / 收起"按钮，交给按钮自身逻辑；2) 点卡片其它区域 → 弹块详情。
 * 关键路径：用 DOM 位置反推数组下标，列表若被筛过就会错位，导致打开相邻块。
 */
// 块卡片点击（捕获阶段拦截）
//   InsightListView 把原生 DOM 事件透传出来 → @click="$emit('itemClick', $event)"
//   这里：跳过"展开 / 收起"按钮（用户最新要求块卡自带展开按钮，点了不弹块详情）
//   按卡片其它区域 → 弹块详情
function onChunkClick(e) {
  // closest('button') 向上找按钮祖先：命中说明点的是"展开/收起"，放行给按钮自身逻辑
  if (e && e.target && e.target.closest && e.target.closest('button')) return;
  // 再从点击目标向上找块卡片根节点（.cl-item），没找到说明点在卡片间隙
  const card = e.target.closest('.cl-item');
  // 不在任何块卡片内 → 不弹详情
  if (!card) return;
  // 用 DOM 位置反推数据索引：卡片在父容器 children 中的序号 = chunkItems 数组下标
  // （Array.from 把 HTMLCollection 转真数组才能用 indexOf）
  const idx = Array.from(card.parentNode.children).indexOf(card);
  // 取当前块数组；data 未加载时给 null，避免读 undefined 的属性
  const chunks = data.value && data.value.chunkItems;
  // 下标对应的块存在才弹详情，防止越界打开空弹窗
  if (chunks && chunks[idx]) openChunkDetail(chunks[idx]);
}

/**
 * goBack —— 顶部"‹ 返回文档管理"按钮：原位跳回文档管理列表页。
 * 与"🏠 首页"不同，这里回的是列表页而非应用首页。
 */
// "返回"是页面内的"‹ 返回"按钮，原地跳回文档管理
function goBack() { router.push('/doc'); }

/**
 * goHome —— 顶部"🏠 首页"按钮：一键回应用首页（主题卡片墙）。
 */
// "🏠 首页"按钮：一键回应用首页（主题卡片墙）
function goHome() { router.push('/'); }

/**
 * goTopic —— 点"主题"值 → 新页签进入该主题的完整图谱。
 * 路由首段放 topicId 只是占位（GraphView 靠 query 上的 ?topicId 决定画哪张图），
 * 这样刷新时路由也能匹配上，不会 404。
 */
function goTopic() {
  // 从详情里取主题 id；文档没归主题时是 undefined
  const tid = data.value && data.value.file && data.value.file.topicId;
  // 没有主题 id 就不跳，避免打开一张空白图
  if (!tid) return;
  // 基于当前地址改 hash，自动继承 origin / 子路径
  const u = new URL(window.location.href);
  // 路径段与 query 都放主题 id：路径段占位、query 才是真正的过滤条件
  u.hash = '#/graph/' + encodeURIComponent(tid) + '?topicId=' + encodeURIComponent(tid);
  // 新页签打开图谱，原详情页留着方便对照
  window.open(u.toString(), '_blank');
}
/**
 * goSubGraph —— 点"子主题"值 → 新页签直接进入该子图。
 * GraphView 靠 ?topicId + ?subTopicId 过滤出子图；subTopicLabel 只用于后端拼 label，
 * 不参与前端路由，所以这里传的是 subTopicId。
 * 文档没挂子主题时退回主题页，避免打开一个空子图。
 */
function goSubGraph() {
  // 取详情里的 file 对象（包含 topicId / subTopicId）
  const f = data.value && data.value.file;
  // 没有 file 或没有主题 id 就不跳
  if (!f || !f.topicId) return;
  // 基于当前地址改 hash，保持部署路径一致
  const u = new URL(window.location.href);
  // 有子主题：路径段用子图 id，query 同时带主题与子主题，图谱才能精确过滤
  if (f.subTopicId) {
    // 先拼图谱路由与子图占位段
    u.hash = '#/graph/' + encodeURIComponent(f.subTopicId)
      // 追加主题参数：GraphView 靠它定位到底画哪个主题的图
      + '?topicId=' + encodeURIComponent(f.topicId)
      // 再追加子主题参数：把图进一步过滤到这一张子图
      + '&subTopicId=' + encodeURIComponent(f.subTopicId);
  // 没有子主题：退一步进主题页
  } else {
    // 这个文档没挂子主题（只挂主题总图）→ 退回主题页
    u.hash = '#/topic/' + encodeURIComponent(f.topicId);
  }
  // 新页签打开，原详情页保留
  window.open(u.toString(), '_blank');
}

/**
 * fileExt —— 从文件名或 file 对象里取扩展名，用于标题栏的格式徽章。
 * 入参兼容两种形态：模板有时传字符串（data.file.filename），有时传整个 file 对象。
 * 无扩展名统一兜底 'BIN'，徽章样式 fmt-BIN 走灰色默认。
 */
// 从文件名取后缀（无扩展名 → 'BIN'）
function fileExt(nameOrFile) {
  // 入参为空直接给默认值，模板不会渲染出空徽章
  if (!nameOrFile) return 'BIN';
  // 入参兼容两种形态：字符串（模板里传 data.file）或文件对象（传 filename）
  const n = (nameOrFile && nameOrFile.filename) ? nameOrFile.filename : nameOrFile;
  // 正则捕获最后一个 . 后的扩展名；toLowerCase 统一后再 toUpperCase 输出徽章文案
  const m = String(n).toLowerCase().match(/\.([a-z0-9]+)$/);
  // 无扩展名兜底 'BIN'，徽章样式 fmt-BIN 走灰色默认
  return m ? m[1].toUpperCase() : 'BIN';
}

/**
 * download —— 顶部"⬇ 下载原文"按钮：拉原始 Markdown 文件并用浏览器保存。
 * 框架原理：fetch 只 reject 网络异常，业务失败要靠 r.ok 判断；文件名优先取
 * Content-Disposition（后端已按 RFC 5987 编码中文），兜底用详情里的 filename。
 * 出错后果：不 revoke 临时 URL 会让 Blob 常驻内存。
 */
// 下载原文（用户最新要求："下载文件是我提供的 Markdown 文件"）
//   - 后端 Content-Disposition 已带 UTF-8 filename，这里再读一遍 response headers 优先用后端给的。
//   - 兜底用 data.file.filename（用户主动选择）。
async function download() {
  // id 由路由注入，理论必有，防御一下
  if (!props.id) return;
  // 请求下载接口，响应体是文件的二进制流
  const r = await fetch('/api/docs/' + encodeURIComponent(props.id) + '/download');
  // HTTP 层成功才读文件体，失败走 else 弹错误
  if (r.ok) {
    // 响应体读成二进制（Markdown 原文）
    const blob = await r.blob();
    // 优先用 Content-Disposition 头里的文件名；否则用详情页上的 filename
    let fileName = (data.value && data.value.file && data.value.file.filename) || (props.id + '.bin');
    // RFC 5987 形式 filename*=UTF-8''xxx 支持中文文件名；普通 filename="xxx" 是兼容形式
    const cd = r.headers.get('Content-Disposition') || '';
    // 两种写法依次尝试，先命中哪种用哪种
    const m = cd.match(/filename\*=UTF-8''([^;]+)/i) || cd.match(/filename="?([^";]+)"?/i);
    // 正则命中且拿到了文件名才覆盖
    if (m && m[1]) {
      // decodeURIComponent 还原中文；编码异常就原样用（浏览器会显示转义串但不影响下载）
      try { fileName = decodeURIComponent(m[1]); } catch (_) { fileName = m[1]; }
    }
    // blob → 临时 <a download> → 点击 → 释放内存，与 DocView.downloadOne 同一套模板
    const url = URL.createObjectURL(blob);
    // 造一个隐藏 <a> 充当下载触发器
    const a = document.createElement('a');
    // href 指向临时 URL，download 决定浏览器保存的默认文件名
    a.href = url; a.download = fileName;
    // 挂到 body 上才能点击（部分浏览器要求元素在文档里），点完立刻移除
    document.body.appendChild(a); a.click(); a.remove();
    // 不 revoke 会在内存里一直挂着 blob
    URL.revokeObjectURL(url);
  // 后端拒绝（文件被删 / 无权限）：读错误信息提示用户
  } else {
    // 默认文案，后端给了 error 字段就覆盖
    let msg = '下载失败';
    // body 可能不是 JSON，解析失败就沿用默认文案
    try { const j = await r.json(); msg = j.error || msg; } catch (_) {}
    // 把原因弹给用户
    ElMessage.error(msg);
  }
}

/**
 * subLabel —— 把子主题 id 压成友好的短标签（"G01_xxx_people" → "xxx·people"）。
 * 只用于展示：去掉第一段前缀（G01 这类分组号），其余用 · 连接，超长截断防撑破布局。
 */
// 友好的子主题 id 显示（"G01_xxx_people" 截成"xxx·people"）
function subLabel(subId) {
  // 空值直接空串，调用处 v-if 判断
  if (!subId) return '';
  // 去掉第一段前缀、其余用 · 连接、截 16 字防止撑破布局；全截空兜底"子主题"
  return subId.split('_').slice(1).join('·').slice(0, 16) || '子主题';
}

/**
 * loadDetail —— 页面主数据加载：GET /api/docs/{id}/detail，并把筛选器初始化到位。
 * 流程：请求详情 → 校验 ok → 回填主题 / 子主题到切换器（不覆盖用户已选）→ 拉候选文档。
 * 关键路径：详情失败整页空态；筛选器初始化失败只影响"切换文档"下拉，不影响正文。
 */
// 拉详情（/api/docs/{id}/detail）
async function loadDetail() {
  // 无 id（路由异常）直接关 loading，页面走"未找到该文档"空态
  if (!props.id) { loading.value = false; return; }
  // 进入加载态，页面先显示"加载中…"
  loading.value = true;
  // 网络 / 解析异常统一 catch，保证不会白屏
  try {
    // 文档详情接口（含 file / 实体 / 关系 / 块 / 统计数）
    const r = await fetch('/api/docs/' + encodeURIComponent(props.id) + '/detail');
    // 解析响应体；后端以 ok 表示这条文档是否存在
    const j = await r.json();
    // ok:false 或已删除 → data=null，模板 v-else-if="!data" 显示空态
    data.value = j && j.ok ? j : null;
    // 进入详情后：把当前主题 / 子主题填到切换器（仅在还没设置时）
    if (data.value && data.value.file) {
      // 只在用户尚未手动选主题时回填，避免覆盖用户选择
      if (!filter.value.topicId && data.value.file.topicId) {
        // 用文档所属主题预选筛选器，下拉一进来就是正确主题
        filter.value.topicId = data.value.file.topicId;
      }
      // 拉子主题
      if (filter.value.topicId && subTopics.value.length === 0) {
        // 复用主题切换逻辑拉子主题列表
        await onTopicChange(filter.value.topicId);
        // 再把文档自己的子主题也预选上，用户不用手动找
        if (data.value.file.subTopicId) filter.value.subTopicId = data.value.file.subTopicId;
      }
      // 拉候选文档
      refreshDocSwitch();
    }
  // 网络 / 后端异常：打日志 + 置空，页面显示"未找到该文档"而不是白屏
  } catch (e) {
    // 控制台留痕，方便排查是接口挂了还是数据坏了
    console.error('[DocDetailView] loadDetail failed:', e);
    // 失败置空 → 模板显示"未找到该文档"而不是白屏
    data.value = null;
  // finally 一定执行，用来收尾 loading
  } finally {
    // 成败都要复位，否则页面卡在"加载中…"
    loading.value = false;
  }
}

/**
 * watch(props.id) —— 路由 id 变化时重拉详情。
 * 组件被复用时（/doc/a → /doc/b）onMounted 不会重跑，必须靠 watch 才能换数据。
 */
// 路由 id 变化（极少触发）也重拉
// watch getter 形式监听 props.id：组件复用（路由 /doc/a → /doc/b）时 onMounted 不会重跑，必须靠 watch
watch(() => props.id, (v) => { if (v) loadDetail(); });

/**
 * onMounted —— 进页三件事：解析 ?tab= 决定落哪个页签、拉主题候选、拉文档详情。
 * 顺序有讲究：先定页签再渲染，避免用户看到"块"页签闪一下再跳原文。
 */
// 进入页面立刻拉 + 解析 URL 上的 ?tab= 参数（用户最新要求"原文按钮跳原文页签"）
onMounted(() => { resolveTabFromUrl(); loadTopics(); loadDetail(); });

/**
 * watch(子主题筛选) —— 子主题一变就重拉"切换文档"候选，保证下拉里只剩该子图下的文档。
 */
// 子主题下拉变化时刷新候选文档
watch(() => filter.value.subTopicId, () => refreshDocSwitch());
</script>

<style scoped>
/* ============================================================
 * 样式区：科技感设计（用户要求"太素太白，要有科技感，与 topic 页配色协调"）
 * 页面背景与首页/主题页同款三层渐变；卡片带彩色描边/光晕。
 * ============================================================ */
.dd-page {
  padding: 14px 20px 22px; height: 100%; overflow: auto; box-sizing: border-box;
  /* 与首页/主题页统一的三层渐变背景（风格协调） */
  background:
    radial-gradient(1200px 600px at 50% -6%, #c9dcf2 0%, rgba(201, 220, 242, 0) 68%),
    radial-gradient(900px 680px at 100% 104%, #c9e2d3 0%, rgba(201, 226, 211, 0) 62%),
    radial-gradient(840px 560px at 0% 102%, #dccdf0 0%, rgba(220, 205, 240, 0) 60%),
    linear-gradient(135deg, #e6edf7 0%, #e4e2f3 48%, #ece5f0 100%);
}
/* ===== 第一行：菜单工具栏（图谱页同款深色 chrome 风格，用户要求"bar 做好，参考图谱页"） ===== */
.dd-toolbar {
  display: flex; align-items: center; gap: 10px;
  margin-bottom: 0; padding: 10px 16px;
  background: linear-gradient(95deg, #1c2742 0%, #2c3e6b 60%, #354a7d 100%);
  border-radius: 14px 14px 0 0;
  color: #f4f7fc;
}
.dd-toolbar .lbl { font-size: 13px; color: #b6c4de; font-weight: 700; white-space: nowrap; }
.dd-toolbar .spacer { flex: 1; }
.dd-toolbar :deep(.el-select__wrapper) {
  background: rgba(255, 255, 255, .10) !important;
  box-shadow: 0 0 0 1px rgba(255, 255, 255, .22) inset !important;
}
.dd-toolbar :deep(.el-select__placeholder),
.dd-toolbar :deep(.el-select__selected-item) { color: #e8eefb !important; }

/* ===== 第二行：文件名 + 格式（白底卡，紧贴工具栏） ===== */
.dd-titlebar {
  display: flex; align-items: center; gap: 10px;
  margin-bottom: 12px; padding: 12px 16px;
  background: rgba(255, 255, 255, .92);
  border: 1px solid #c5d4e8; border-top: none;
  border-radius: 0 0 14px 14px;
  backdrop-filter: blur(6px);
}
.dd-titlebar .title-icon { font-size: 20px; }
.dd-titlebar .title-name {
  flex: 1; font-size: 17px; font-weight: 800; color: #0f1a2a;
  word-break: break-all; line-height: 1.4;
}
.fmt {
  display: inline-block; min-width: 34px; padding: 2px 8px; border-radius: 5px;
  font-size: 11px; font-weight: 800; letter-spacing: .4px; text-align: center;
  background: #f1f5f9; color: #475569; text-transform: uppercase;
}
.fmt-md   { background: #dbeafe; color: #1d4ed8; }
.fmt-pdf  { background: #fee2e2; color: #b91c1c; }
.fmt-docx { background: #dcfce7; color: #15803d; }
.fmt-txt  { background: #fef3c7; color: #b45309; }

/*
 * 顶部 4 列摘要 —— 用户最新要求：
 *   - "宽度应该一样，四等分屏幕宽度自适应"：grid-template-columns 改 repeat(4, 1fr)
 *   - "卡片太高，高度收窄一点，原来的 2/3 就够了"：padding 14x16 → 10x12
 *   - "鼠标悬停是卡片转深色"：hover 时背景加深 + 顶部光条变深
 */
.dd-summary {
  display: grid;
  /* 用户要求"四等分"：每格等宽 */
  grid-template-columns: repeat(4, 1fr);
  gap: 10px;
  margin-bottom: 14px;
}
.s-cell {
  /* 用户要求"高度收窄到原来的 2/3"：14x16 → 10x12 */
  background: rgba(255, 255, 255, .88);
  border-radius: 12px;
  padding: 10px 12px;
  border: 1px solid #c5d4e8;
  box-shadow: 0 4px 14px rgba(31, 45, 61, .08);
  backdrop-filter: blur(4px);
  position: relative; overflow: hidden;
  transition: background .2s, transform .15s, box-shadow .15s, border-color .15s;
}
/*
 * 可点击的摘要卡：用户要求"鼠标悬停是卡片转深色"
 *  → hover 时背景从白变深紫蓝色 + 顶部光条颜色加深
 *  + 整卡上浮 1px（微动效更明显）
 */
.s-cell.clickable:hover {
  background: linear-gradient(135deg, #1c2742 0%, #2c3e6b 100%);
  border-color: #2c3e6b;
  transform: translateY(-1px);
  box-shadow: 0 8px 22px rgba(28, 39, 66, .30);
}
.s-cell.clickable:hover .s-lbl { color: #d6e0f3; }
.s-cell.clickable:hover .s-val,
.s-cell.clickable:hover .s-sub { color: #e8eefb; }
.s-cell.clickable:hover .link { color: #7dd3fc !important; }
.s-cell.clickable:hover .dim { color: #94a3b8; }
.s-cell.clickable {
  cursor: pointer;
  transition: background .2s, transform .15s, box-shadow .15s, border-color .15s;
}
/* 每格顶部 3px 彩色渐变条（按列 index 上不同色） */
.s-cell::before {
  content: ''; position: absolute; top: 0; left: 0; right: 0; height: 3px;
  background: linear-gradient(90deg, #6366f1, #8b5cf6);
  transition: opacity .2s;
}
.s-cell.clickable:hover::before { opacity: 1.6; }
.dd-summary .s-cell:nth-child(2)::before { background: linear-gradient(90deg, #3ecf6a, #4dd0c4); }
.dd-summary .s-cell:nth-child(3)::before { background: linear-gradient(90deg, #ff9f43, #ffd257); }
.dd-summary .s-cell:nth-child(4)::before { background: linear-gradient(90deg, #1f6feb, #7dd3fc); }

/*
 * 摘要卡字号 —— 用户最新要求"文件、主题、子主题、抽取段落这些字太小，调大"
 *   - s-lbl：14 → 17
 *   - s-val：17 → 20
 *   - s-sub：13 → 14
 */
.s-lbl {
  font-size: 17px;
  color: #64748b;
  font-weight: 800;
  margin-bottom: 5px;
  transition: color .2s;
  letter-spacing: .3px;
}
.s-val {
  font-size: 20px;
  font-weight: 800;
  color: #1f2937;
  word-break: break-all;
  line-height: 1.4;
  transition: color .2s;
}
/* 可跳转的主题/子主题值（hover 蓝色下划线） */
.link { cursor: pointer; transition: color .15s; }
.link:hover { color: #7dd3fc !important; text-decoration: underline; }
.s-val .dim { color: #94a3b8; font-weight: 500; }
.s-sub {
  font-size: 14px;
  color: #64748b;
  margin-top: 4px;
  line-height: 1.6;
  transition: color .2s;
}

/* ===== 抽取提示词快照面板（新增） ===== */
.dd-prompt {
  margin-bottom: 14px;
  background: rgba(255, 255, 255, .88);
  border: 1px solid #c5d4e8;
  border-radius: 12px;
  box-shadow: 0 4px 14px rgba(31, 45, 61, .08);
  backdrop-filter: blur(4px);
  overflow: hidden;
}
/* 标题栏：整行可点（点击展开/收起），左侧三角做旋转动效 */
.dp-head {
  display: flex; align-items: center; gap: 10px;
  padding: 11px 14px; cursor: pointer;
  transition: background .15s;
}
.dp-head:hover { background: #f1f5fb; }
.dp-arrow {
  font-size: 12px; color: #64748b;
  display: inline-block; transition: transform .18s;
}
.dp-arrow.open { transform: rotate(90deg); }
.dp-title { font-size: 15px; font-weight: 800; color: #0f1a2a; }
.dp-meta { font-size: 12.5px; color: #64748b; }
.dp-meta.dim { color: #94a3b8; }
.dp-head .spacer { flex: 1; }
/* 右侧状态徽章：已留档（绿） / 内置默认（灰） */
.dp-badge {
  font-size: 11px; font-weight: 800; padding: 2px 9px; border-radius: 999px;
  letter-spacing: .3px; white-space: nowrap;
}
.dp-badge.has { background: #dcfce7; color: #15803d; }
.dp-badge.none { background: #f1f5f9; color: #64748b; }

.dp-body { padding: 0 14px 14px; border-top: 1px dashed #dbe4ef; }
.dp-tip {
  margin: 10px 0;
  font-size: 12.5px; line-height: 1.75; color: #475569;
  background: #eff6ff; border-left: 3px solid #60a5fa;
  border-radius: 0 8px 8px 0; padding: 8px 12px;
}
.dp-tip strong { color: #1d4ed8; }
/* YAML 原文：等宽字体 + 保留缩进；限高滚动，避免超长提示词把页面撑爆 */
.dp-code {
  margin: 0; padding: 12px 14px;
  background: #0f172a; color: #e2e8f0;
  border-radius: 8px;
  font-family: ui-monospace, Menlo, Consolas, 'Courier New', monospace;
  font-size: 12.5px; line-height: 1.7;
  white-space: pre-wrap; word-break: break-word;
  max-height: 420px; overflow: auto;
}
.dp-empty {
  font-size: 13px; line-height: 1.8; color: #64748b;
  background: #f8fafc; border: 1px dashed #cbd5e1;
  border-radius: 8px; padding: 14px 16px;
}

/* tabs：玻璃底 + 渐变激活态 */
.dd-tabs {
  display: flex; gap: 6px; margin-bottom: 10px;
  background: rgba(255, 255, 255, .78); border: 1px solid #c5d4e8; border-radius: 12px; padding: 6px;
  backdrop-filter: blur(4px);
}
/* 用户要求"页签标题字体调大"：13 → 15，padding 9px → 11px */
.tab {
  flex: 1; padding: 11px 14px; text-align: center;
  border-radius: 8px; cursor: pointer; font-size: 15px; color: #475569; font-weight: 700;
  transition: background 0.15s, color 0.15s, box-shadow 0.15s;
}
.tab:hover { background: #f1f5f9; }
.tab.active {
  background: linear-gradient(135deg, #4a3873 0%, #2c3e6b 55%, #1f6feb 100%);
  color: #fff; box-shadow: 0 4px 12px rgba(31, 111, 235, .30);
}

/* 主体 */
.dd-body {
  background: rgba(255, 255, 255, .92); border: 1px solid #c5d4e8; border-radius: 12px;
  padding: 12px; min-height: 320px;
  backdrop-filter: blur(4px);
}
.empty, .empty-mini { text-align: center; padding: 60px 0; color: #64748b; font-size: 14px; }
.empty-icon { font-size: 48px; margin-bottom: 8px; }
.empty-text { font-size: 14px; margin-bottom: 6px; font-weight: 600; }
.empty-hint { font-size: 12px; color: #94a3b8; }
.empty-mini { padding: 24px 0; color: #94a3b8; }

/* 块：每块一条卡片（浅蓝渐变底，与洞察页块卡同款） */
.chunk-list { display: flex; flex-direction: column; gap: 10px; }
.chunk-item {
  background: linear-gradient(135deg, #f8fafc 0%, #f0f9ff 100%);
  border-radius: 10px; border: 1px solid #e0f2fe;
  padding: 12px 14px;
}
.ci-head {
  display: flex; align-items: center; gap: 10px; margin-bottom: 6px;
}
.ci-idx {
  flex: 0 0 auto; min-width: 28px; text-align: center; font-size: 11px; color: #6366f1;
  background: #e0e7ff; border-radius: 999px; padding: 2px 8px; font-weight: 700;
}
.ci-id {
  flex: 1; font-family: ui-monospace, Menlo, Consolas, monospace; font-size: 11px; color: #475569;
  word-break: break-all; opacity: 0.7;
}
.ci-preview {
  font-size: 13px; color: #334155; line-height: 1.7;
  padding: 6px 0; border-top: 1px dashed #e5e7eb; margin-top: 4px;
  display: -webkit-box; line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
}
.ci-full {
  font-size: 13px; color: #1f2937; line-height: 1.8; white-space: pre-wrap;
  background: #fff; border: 1px solid #e5e7eb; border-radius: 6px;
  padding: 10px 12px; margin-top: 8px; max-height: 360px; overflow-y: auto;
}
.ci-empty { font-size: 12px; color: #94a3b8; padding: 6px 0; }

/* 实体：name + type + desc */
.ent-list { display: flex; flex-direction: column; gap: 8px; }
.ent-item {
  display: grid; grid-template-columns: 180px 110px 1fr; gap: 10px; align-items: start;
  padding: 8px 12px; background: #f8fafc; border-radius: 8px; border: 1px solid #eef2f7;
}
.ei-name { font-weight: 700; color: #1f2937; word-break: break-all; }
.ei-type {
  font-size: 11px; color: #4338ca; background: #e0e7ff; padding: 2px 8px;
  border-radius: 999px; font-weight: 700; align-self: start;
}
.ei-desc { font-size: 12px; color: #475569; line-height: 1.6; }

/* 关系：序号 + src — rel → tgt */
.rel-list { display: flex; flex-direction: column; gap: 6px; }
.rel-item {
  display: flex; align-items: center; flex-wrap: wrap; gap: 8px; padding: 8px 10px;
  background: #f8fafc; border-radius: 6px; border: 1px solid #eef2f7;
}
.ri-idx {
  flex: 0 0 auto; min-width: 22px; text-align: center; font-size: 11px; color: #94a3b8;
  background: #fff; border-radius: 999px; padding: 2px 6px;
}
.ri-src { font-weight: 700; color: #1d4ed8; max-width: 220px; word-break: break-all; }
.ri-rel {
  font-size: 11px; color: #b45309; background: #fef3c7; padding: 2px 8px;
  border-radius: 999px; font-weight: 700;
}
.ri-tgt { font-weight: 700; color: #15803d; max-width: 220px; word-break: break-all; }
.ri-desc {
  flex: 0 0 100%;
  font-size: 11px; color: #6b7280; line-height: 1.6;
  padding: 4px 0 4px 32px; opacity: 0.85;
}
/* 实体类型筛选：工具行内的下拉复选框（用户要求与"共 N 条"一行融为一体，
   不再是大块深蓝图例）。样式与 InsightListView 工具条同底色，浅色描边。
   横向铺开：宽度随已选 tags 自适应（有上限），tags 单行不换行、高度恒定，
   选再多类型也不会把工具行往下撑高。 */
.type-select { width: auto; max-width: 440px; flex: 0 1 auto; }
.type-lbl {
  font-size: 13px; font-weight: 700; color: #475569; white-space: nowrap;
  margin-right: 6px;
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

.origin-view { background: rgba(255,255,255,.88); border-radius: 12px; border: 1px solid #c5d4e8; padding: 18px 22px; box-shadow: 0 4px 14px rgba(31,45,61,.08); }
.origin-md { font-size: 14px; line-height: 1.9; color: #1f2937; }
.origin-md :deep(h1), .origin-md :deep(h2), .origin-md :deep(h3) { margin: 16px 0 8px; color: #0f1a2a; font-weight: 800; }
.origin-md :deep(h1) { font-size: 20px; } .origin-md :deep(h2) { font-size: 18px; } .origin-md :deep(h3) { font-size: 16px; }
.origin-md :deep(p) { margin: 6px 0; }
.origin-md :deep(ul), .origin-md :deep(ol) { padding-left: 24px; margin: 6px 0; }
.origin-md :deep(code) { background: #f1f5f9; padding: 1px 5px; border-radius: 4px; font-size: 13px; }
.origin-md :deep(pre) { background: #0f172a; color: #e2e8f0; padding: 12px 16px; border-radius: 8px; overflow-x: auto; }
.origin-md :deep(blockquote) { border-left: 3px solid #93b4e8; padding-left: 12px; color: #475569; margin: 8px 0; }
.origin-md :deep(table) { border-collapse: collapse; width: 100%; margin: 8px 0; }
.origin-md :deep(th), .origin-md :deep(td) { border: 1px solid #e2e8f0; padding: 6px 10px; text-align: left; }
.origin-md :deep(th) { background: #f1f5f9; font-weight: 700; }
.empty-mini { padding: 30px 0; color: #94a3b8; text-align: center; font-size: 14px; }

/* ===== 块详情弹窗样式（与主题洞察页同款） ===== */
.dlg-loading { text-align: center; padding: 30px 0; color: #64748b; }
.dlg-body { display: flex; flex-direction: column; gap: 14px; }
.dlg-lbl { font-size: 11px; color: #64748b; font-weight: 700; margin-bottom: 4px; text-transform: uppercase; letter-spacing: .5px; }
.dlg-mono { font-family: ui-monospace, Menlo, Consolas, monospace; font-size: 12px; color: #475569; word-break: break-all; }
.dlg-dim { font-size: 12px; color: #94a3b8; }
.dlg-text { font-size: 13px; color: #1f2937; line-height: 1.8; white-space: pre-wrap; background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 8px; padding: 10px 14px; max-height: 400px; overflow-y: auto; }
.dlg-doc { display: flex; align-items: center; gap: 8px; padding: 8px 10px; border-radius: 8px; background: #f8fafc; cursor: pointer; font-size: 13px; }
.dlg-doc:hover { background: #e0e7ff; }
.dd-name { font-weight: 700; color: #1f2937; flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dd-topic { font-size: 11px; color: #6366f1; }
.dd-sub { font-size: 11px; color: #8b5cf6; }
.dlg-ent { display: inline-flex; align-items: center; gap: 6px; margin: 0 8px 6px 0; }
.de-name { font-weight: 700; color: #1f2937; font-size: 12.5px; }
.de-type { font-size: 10px; color: #4338ca; background: #e0e7ff; padding: 1px 7px; border-radius: 999px; font-weight: 700; }
.dlg-rel { display: flex; align-items: center; gap: 8px; padding: 6px 10px; border-radius: 8px; background: #f8fafc; font-size: 13px; }
.dr-src { font-weight: 700; color: #1d4ed8; }
.dr-rel { font-size: 11px; color: #b45309; background: #fef3c7; padding: 1px 8px; border-radius: 999px; font-weight: 700; }
.dr-tgt { font-weight: 700; color: #15803d; }

</style>