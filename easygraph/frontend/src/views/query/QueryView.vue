<!--
  QueryView.vue —— 智能问答页（路由 /query?ws=<workspace>）
  ------------------------------------------------------------
  业务用途：
    这是项目最核心的"问 AI"页面。路由 /query?ws=<workspace> 进入后，
    用户可以：
      1) 直接提问（也可点"推荐问题"chip 一键提问）
      2) 切换 workspace（图谱）和 mode（mix/local/global/hybrid/naive/bypass）
      3) 实时收到 AI 流式回答（打字机效果）
      4) 看到回答中 [1][2] 这种引用编号 → 鼠标悬停显示"原文片段"气泡
      5) 点击引用直接打开原文网页（_origin 优先）/ DocView 兜底
      6) 右侧"走过的子图"展示本次提问涉及的实体和关系
      7) 点击图节点 → 弹出该节点的属性、原文片段
      8) 历史对话：所有对话保存在 localStorage，可以切换 / 重命名 / 删除

  涉及的概念（给初学者）：
    - Composition API：所有逻辑都在 <script setup> 里通过函数组织。
    - localStorage：浏览器原生的小型持久化存储（key/value 字符串）。
    - 流式 NDJSON：composables/useLightragApi.js 的 streamRag() 已经处理了。
    - AbortController / EventTarget：暂未使用，未来可以加"取消生成"。
    - 键盘事件修饰符：@keydown.enter.exact.prevent 这种是 Vue 3 的修饰符连写。
-->
<template>
  <!-- 整页根节点。"started" 类用于区分"未提问 / 已提问"两种布局 -->
  <div class="q-page" :class="{ 'started': started }">

    <!-- 顶部工具栏：无论是否提问过都存在 -->
    <div id="qbar">
      <span class="brand">
        <WorkspaceBadge :meta="currentMeta" />
        <span class="title">智能问答</span>
      </span>
      <el-button size="small" @click="goHome">‹ 导航</el-button>
      <el-button size="small" @click="goGraph">图谱视图</el-button>
      <!-- + 新建对话：把当前对话归档到左侧列表，开启全新对话 -->
      <el-button size="small" type="primary" plain @click="newChat()" title="把当前对话归档到左侧列表，开启全新对话">+ 新建对话</el-button>
      <!-- 历史按钮：根据 showHistory 切换"展开 / 收起" -->
      <el-button size="small"
        :type="showHistory ? 'primary' : ''"
        @click="toggleHistory"
        :title="showHistory ? '收起历史对话' : '展开历史对话'">
        {{ showHistory ? '收起' : '历史' }}{{ showHistory ? '' : ' (' + conversations.length + ')' }}
      </el-button>
      <label class="lbl">主题（可多选）</label>
      <!-- EasyGraph 主题下拉：数据来自 /api/topics；multiple = 跨主题提问（后端 topicIds）。
           勾多个主题 = 跨主题检索；
           第一个选中主题是"主主题"（决定子图下拉 / 会话归属）。 -->
      <el-select v-model="topicSel" size="small" style="width:200px"
                 multiple collapse-tags collapse-tags-tooltip
                 placeholder="选择主题" @change="onTopicChange">
        <el-option v-for="t in topics" :key="t.id" :value="t.id" :label="t.title"></el-option>
      </el-select>
      <label class="lbl">图谱</label>
      <!-- EasyGraph 图谱下拉：总图固定值 + 当前主题下的所有子图（主题与子图是一对多）。
           跨主题（勾了多个主题）时禁选子图：子图从属于单个主题，跨主题没有意义。
           选中某个子图 = 本次提问按「该主题 ∩ 该子主题」收窄检索范围（后端 subTopicId 过滤）。 -->
      <el-select v-model="graphSel" size="small" style="width:160px"
                 :disabled="topicSel.length > 1"
                 :title="graphSelTitle"
                 placeholder="选择图谱" @change="onGraphChange">
        <el-option :value="MASTER_LABEL" label="总图"></el-option>
        <el-option v-for="s in subs" :key="s.id" :value="s.neo4jLabel" :label="s.name"></el-option>
      </el-select>
      <label class="lbl">模式</label>
      <el-select v-model="mode" style="width:170px">
        <el-option v-for="m in modes" :key="m.v" :value="m.v" :label="m.t"></el-option>
      </el-select>
      <!--
        模式说明按钮（用户要求："模式旁边加个小内容，鼠标指向后会弹窗，
        告诉别人那些模式分别是什么意思，做什么工作，有什么效果"）。
        行业实践：下拉旁放一个 "?"/ⓘ 图标，hover 弹出"全部模式一览 + 当前选中高亮"，
        用通俗语言讲每个模式干什么、适合什么问题。
        el-tooltip 的 content 槽支持富文本（多行列表）。
      -->
      <el-tooltip placement="bottom" :show-after="120" :hide-after="60" popper-class="mode-tip">
        <template #content>
          <div class="mt-wrap">
            <div class="mt-title">查询模式说明<span>（当前：<b>{{ currentModeText }}</b>）</span></div>
            <div class="mt-hint">按"用不用图谱 / 原文怎么召回 / 是否生成"区分，鼠标停在某行可看通俗解释：</div>
            <table class="mt-table">
              <thead>
                <tr>
                  <th>模式</th>
                  <th>检索流程（先做什么 → 再做什么）</th>
                  <th>图谱</th>
                  <th>原文召回</th>
                  <th>关键词匹配</th>
                  <th>生成回答</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="m in modes" :key="m.v" :class="{ cur: m.v === mode }" :title="m.tip">
                  <td class="mt-name">{{ m.t }}</td>
                  <td class="mt-how">{{ m.how }}</td>
                  <td>{{ m.graph }}</td>
                  <td>{{ m.chunks }}</td>
                  <td>{{ m.bm25 ? '✓' : '—' }}</td>
                  <td>{{ m.gen ? '✓' : '✗' }}</td>
                </tr>
              </tbody>
            </table>
            <div class="mt-hint">
              ✓ 使用 / — 不使用；「图谱关联」指原文是按命中的实体/关系取回，不是独立向量召回。
              BM25 关键词匹配由 llm-service 用 bm25s（持久化倒排索引）+ jieba 完成（模式名带 bm25 时启用）。
            </div>
          </div>
        </template>
        <span class="mode-help" title="各查询模式是什么意思？鼠标悬停查看">ⓘ</span>
      </el-tooltip>
      <!-- 生成参数：历史轮数 / 温度 / Top-K，改动即时生效并本地保存 -->
      <ChatSettings v-model="chatParams" />
      <span id="qstatus">
        <span id="qdot" :class="{ok: status.ok}"></span>{{ status.text }}
        <!-- 等待计时：回答慢时给用户"系统还在跑"的确定感 -->
        <em v-if="loading" class="q-wait">已等 {{ waitSec }}s</em>
      </span>
    </div>

    <div class="q-row">

      <!-- 左侧抽屉：历史对话列表（子组件 HistoryDrawer） -->
      <HistoryDrawer
        :conversations="conversations"
        :current-conv-id="currentConvId"
        :current-meta="currentMeta"
        :show-history="showHistory"
        @toggle-history="toggleHistory"
        @new-chat="newChat"
        @load-conv="loadConv"
        @delete-conv="deleteConv"
        @rename-commit="saveChat" />

      <div class="q-body">

        <!-- 处理进度：本轮提问后常驻（完成也保留），整条横跨按下方的对话区 + 证据子图 -->
        <div v-if="progressVisible" class="q-progress">
          <!-- 进度条：横向 7 段，全部用户语言 -->
          <ProgressSteps :steps="steps" :active="stepIdx"
                         :events="stageEvents" :elapsed="waitSec"
                         :loading="loading" />
          <!-- 右侧实时数字：已找到多少实体 / 关系 -->
          <div class="q-progress-nums">
            <span>实体 <b>{{ entities.length }}</b></span>
            <span>关系 <b>{{ relationships.length }}</b></span>
          </div>
        </div>

        <!-- 初始居中布局：未提问时 -->
        <div id="qcenter" v-if="!started">
          <div class="chat-card">
            <div class="chat-head">
              <WorkspaceBadge :meta="currentMeta" />
              <span class="chat-title">智能问答 · {{ currentMeta.name }}</span>
            </div>
            <!-- 推荐问题：未提问时显示，点击直接提问（runQuery 内部会发送该问题） -->
            <div v-if="messages.length === 0" class="presets-inline">
              <div class="pc-lbl">推荐问题（点击直接提问）</div>
              <div class="pc-list">
                <span v-for="p in presets" :key="p" class="pc-chip" @click="runQuery(p)">{{ p }}</span>
              </div>
            </div>
            <!-- 聊天气泡 + 底部输入区（子组件 ChatPane；鼠标/滚动事件转给父组件） -->
            <ChatPane ref="chatPaneRef" v-model="query"
              :messages="messages" :loading="loading"
              :rewriting="rewriting"
              placeholder="输入问题，回车发送（Shift+Enter 换行）"
              @send="runQuery()"
              @rewrite="onRewriteQuestion()"
              @trace="openTraceGraph"
              @chat-click="onChatClick"
              @chat-over="onChatOver"
              @chat-move="onChatMove"
              @chat-leave="onChatLeave"
              @chat-scroll="onChatScroll" />
          </div>
        </div>

        <!-- 已提问后布局：左对话 + 右子图，中间用 Element Plus 分栏器拖动调宽 -->
        <el-splitter v-else id="qmain" class="q-main"
                     :class="{ 'chat-max': maximizedPane === 'chat', 'sub-max': maximizedPane === 'sub' }"
                     @resize="onSplitResize" @resize-end="onSplitResizeEnd">
          <!-- 对话面板：宽度受控 leftWidth，最小 360px，最多占 70% -->
          <el-splitter-panel v-model:size="leftWidth" :min="360" :max="'70%'">
            <div id="qleft">
              <div class="chat-head sub">
                <WorkspaceBadge :meta="currentMeta" />
                <span class="chat-title">智能问答 · {{ currentMeta.name }}</span>
              </div>
              <!-- 聊天气泡 + 底部输入区（子组件 ChatPane；v-if/v-else 与初始态互斥，复用同一 ref） -->
              <ChatPane ref="chatPaneRef" v-model="query"
                :messages="messages" :loading="loading"
                :rewriting="rewriting"
                placeholder="继续提问，回车发送（Shift+Enter 换行）"
                :allow-max="true"
                :maximized="maximizedPane === 'chat'"
                @toggle-max="toggleMax('chat')"
                @send="runQuery()"
                @rewrite="onRewriteQuestion()"
                @trace="openTraceGraph"
                @chat-click="onChatClick"
                @chat-over="onChatOver"
                @chat-move="onChatMove"
                @chat-leave="onChatLeave"
                @chat-scroll="onChatScroll" />
            </div>
          </el-splitter-panel>

          <!-- 子图面板：全屏对话时由 CSS 隐藏，但 DOM 保留，画布实例不会丢 -->
          <el-splitter-panel :min="360">
            <div id="qright">
              <!-- "子图生长中"全屏遮罩（第一次才显示，被 hideOnLoaded 自动消失） -->
              <div v-if="loading && entities.length === 0" class="grow-overlay">
                <div class="grow-card">
                  <el-icon class="grow-spin is-loading"><Loading /></el-icon>
                  <div class="grow-title">子图生长中…</div>
                  <div class="grow-step">{{ steps[stepIdx] }}</div>
                  <div class="grow-hint">正在把找到的内容整理成关系图谱</div>
                </div>
              </div>

              <div class="rh">
                走过的子图
                <span class="rsub">实体 {{ entities.length }} · 关系 {{ relationships.length }}</span>
                <span class="rgrow">
                  <el-button v-show="entities.length" size="small" :type="showRel ? 'info' : 'primary'" @click="toggleRel">
                    {{ showRel ? '隐藏关系名称' : '显示关系名称' }}
                  </el-button>
                  <el-button v-show="entities.length" size="small" @click="fitView">适应视图</el-button>
                  <!-- 全屏子图：让子图占满整行；再点一次恢复对话区宽度 -->
                  <el-tooltip :content="maximizedPane === 'sub' ? '恢复对话' : '全屏子图'"
                              placement="top" :show-after="150">
                    <el-button size="small" circle class="sub-max-btn"
                               :title="maximizedPane === 'sub' ? '恢复对话' : '全屏子图'"
                               @click="toggleMax('sub')">
                      <el-icon>
                        <Close v-if="maximizedPane === 'sub'" />
                        <FullScreen v-else />
                      </el-icon>
                    </el-button>
                  </el-tooltip>
                </span>
              </div>
              <div id="qnet"></div>

            <!-- 节点/关系详情面板（点击子图节点时显示） -->
            <div v-if="sel.visible" id="qside">
              <h3>{{ sel.title }}</h3>
              <el-tag size="small" type="primary" class="tag">{{ sel.type }}</el-tag>
              <el-tag v-if="sel.kind === 'rel'" size="small" type="info" class="tag">关系</el-tag>
              <div class="hint">提示：点击子图中其他节点或关系查看详情</div>

              <div v-if="sel.descr" class="descr">
                <SectionHead title="描述" :open="descrOpen" @toggle="descrOpen = !descrOpen" />
                <div v-show="descrOpen" class="descr-body">{{ sel.descr }}</div>
              </div>

              <div v-if="sel.extraProps && sel.extraProps.length" class="attrs">
                <AttrTable
                  :rows="sel.extraProps"
                  :open="attrsOpen"
                  @toggle="attrsOpen = !attrsOpen" />
              </div>

              <ChunkPanel
                v-if="sel.segs && sel.segs.length"
                :src-ids="sel.srcIds"
                :file-paths="sel.fps"
                :ws="ws"
                @open-original="openOriginalFile" />
              <ChunkPanel
                v-else
                :src-ids="[]"
                :file-paths="[]"
                :ws="ws"
                @open-original="openOriginalFile" />
            </div>

            <!-- 图例（用通用 TypeLegend 组件） -->
            <div v-show="typeList.length" id="qlegend" class="legend-host">
              <TypeLegend
                :type-list="typeList"
                :type-colors="typeColors"
                :selected-types="selectedTypes"
                @toggle="toggleType"
                @select-all="selectAllTypes"
                @select-none="selectNoneTypes" />
            </div>
            </div>
          </el-splitter-panel>
        </el-splitter>
      </div>
    </div>

    <!-- 引用悬浮气泡（用通用 CiteHoverBubble 组件） -->
    <CiteHoverBubble
      :visible="hover.visible"
      :x="hover.x" :y="hover.y"
      :title="hover.title" :content="hover.content"
      :sources="hover.sources"
      @enter="onBubbleEnter" @move="onBubbleMove" @leave="onBubbleLeave" />

    <!--
      提问润色确认弹窗：把"原问题"与"改写后的问题"并排摆出来，由用户拍板。
      为什么不直接替换输入框：润色后的措辞会进入检索链路，措辞不当会拉低召回质量，
      所以必须让用户看见改写结果、并保留"保留原问题"这条退路。
    -->
    <el-dialog v-model="rewriteDlgOpen" title="✨ 提问润色结果" width="760px"
               :close-on-click-modal="false">
      <!-- 保守文案：明确"仅供参考"与"可保留原问题"，避免用户误以为润色一定更好 -->
      <el-alert type="info" :closable="false" class="rw-tip">
        润色结果仅供参考：它只调整措辞、不改变你的问题，也不代表检索结果一定更好。
        请自行判断是否采用；也可以直接保留原问题提问。
      </el-alert>
      <div class="rw-compare">
        <!-- 左栏：用户原话 -->
        <div class="rw-col">
          <div class="rw-col-title rw-old">原问题</div>
          <div class="rw-text">{{ rewriteOriginal }}</div>
        </div>
        <!-- 右栏：AI 改写结果 -->
        <div class="rw-col">
          <div class="rw-col-title rw-new">改写后的问题</div>
          <div class="rw-text rw-rewritten">{{ rewriteResult }}</div>
        </div>
      </div>
      <template #footer>
        <el-button size="small" @click="keepOriginal">保留原问题</el-button>
        <el-button size="small" type="primary" @click="applyRewritten">用改写后的提问</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
/* ============================================================
 * QueryView 业务逻辑（Composition API）
 * ============================================================ */

// 从 vue 引入组合式 API
import { ref, reactive, computed, watch, onMounted, onBeforeUnmount, nextTick } from 'vue';
// useRoute 用来读地址栏参数（?ws= / ?topicId= / ?conversationId=），useRouter 用来做页内跳转
import { useRoute, useRouter } from 'vue-router';
// Element Plus 命令式消息（提问润色成功/失败的即时反馈）
import { ElMessage } from 'element-plus';
// vis-network 由 utils/vis-loader.js 提供（本地依赖，非 CDN）
import { wsMeta, api } from '../../composables/useNeo4j.js';
// 问答链路的四个主力函数：streamRag 负责流式回答（打字机效果），queryData 一次性拉实体+关系给右侧子图，
// splitSep 把后端用 <SEP> 拼接的多值字段拆成数组，openOriginal 打开原文（优先原始网页）
import {
  // 分别是：一次性检索、流式问答、拆多值字段、打开原始文件、提问润色
  queryData, streamRag, splitSep, openOriginal, rewriteQuestion
// 从问答接口模块导出（具体实现见 composables/useLightragApi.js）
} from '../../composables/useLightragApi.js';
// EasyGraph 主题/子图选择器要用的主题 API（列主题 + 列子图）
import { listTopics, listSubTopics } from '../../composables/useTopics.js';
// markdown 渲染只在本组件用（waitingHtml/streamCaretHtml 已随聊天区迁入 ChatPane）
import { mdToHtml } from '../../utils/markdown.js';
// 检索模式定义（下拉 / 说明表 / 回答气泡标签共用同一份）
import { MODES, usesGraph } from '../../utils/queryModes.js';

// 图谱共用工具函数（与 GraphView 共享）：prettifyKey / extractExtraProps / formatPropValue /
// populateSegs / TECH_PALETTE / hashStr / colorFor
import {
  // 属性名美化、过滤系统字段、属性值格式化、按 source_id + file_path 并发取原文片段
  prettifyKey, extractExtraProps, formatPropValue, populateSegs,
  // 按实体类型名算一个稳定颜色，保证同一类型在本页和 GraphView 颜色一致
  colorFor
// 从图谱工具模块导出（GraphView 与问答页共用这一份实现）
} from '../../composables/useGraphUtils.js';

// 引入子组件
import WorkspaceBadge from '../../components/common/WorkspaceBadge.vue';
// 用主题/图谱两个下拉替代了 WorkspaceSelect（见模板头部）
// 实体类型图例：点一下就能隐藏/显示某一类节点
import TypeLegend from '../../components/common/TypeLegend.vue';
// 原文片段面板：列出本次回答引用到的原文段落，点击可打开原件
import ChunkPanel from '../../components/doc/ChunkPanel.vue';
// 引用悬浮气泡：鼠标停在正文里的 [1] 上时显示这条引用的原文
import CiteHoverBubble from '../../components/chat/CiteHoverBubble.vue';
// 属性表格：把节点/关系的 properties 渲染成中文键值表
import AttrTable from '../../components/common/AttrTable.vue';
// 通用小标题：右侧详情面板里分段用（如"属性""原文依据"）
import SectionHead from '../../components/common/SectionHead.vue';
// 4 步进度条：解析问题 → 图谱检索 → 取回原文 → 组织答案
import ProgressSteps from '../../components/chat/ProgressSteps.vue';
// 生成参数面板：历史轮数 / 温度 / Top-K
import ChatSettings from '../../components/chat/ChatSettings.vue';
// 参数的默认值与持久化
import { loadChatParams } from '../../composables/useChatParams.js';
// 左侧历史对话抽屉：列出/切换/重命名/删除历史会话
import HistoryDrawer from '../../components/chat/HistoryDrawer.vue';
// 聊天主体（消息列表 + 输入框）：对外 expose 滚动容器和聚焦输入框的方法
import ChatPane from '../../components/chat/ChatPane.vue';
// 由文件路径反查文档 id：引用角标与"查看原文"共用同一套定位逻辑
import { resolveDocIdByPath } from '../../utils/docLink.js';

/* ============================================================
 * vis-network 异步加载
 * ------------------------------------------------------------
 * vis-network 已是 package.json 里的正式依赖，由 Vite 打包进产物，
 * 不再从 CDN 动态拉（离线/内网部署也能用图谱）。
 * 加载逻辑收敛到 utils/vis-loader.js，GraphView 和 QueryView 共用。
 * ============================================================ */
import { ensureVis } from '../../utils/vis-loader.js';

/* ============================================================
 * 路由
 * ============================================================ */
const route = useRoute();
// 路由实例：goHome 等函数用它做页内跳转（页面级跳转另走 openTab 新开页签）
const router = useRouter();

/* ============================================================
 * 响应式状态（data() 等价物）
 * ============================================================ */
// 当前 workspace（默认总图谱）；从 URL 读 ?ws=
const ws = ref('g00_master_all');

/* ============================================================
 * EasyGraph 主题 / 图谱 选择器（用户任何时候都能切换主题和子图）
 * ------------------------------------------------------------
 * 默认规则（用户明确要求）：
 *   - 首页进入        → 第一个主题的总图
 *   - 某主题进入      → 该主题的总图
 *   - 某子主题进入    → 该主题 + 该子图
 *   - 切换主题后      → 图谱下拉只剩主主题下的子图，默认选总图
 * 字段关系：
 *   topicSel（主题 id 数组） 一对多 →  subs（主主题的子图列表）
 *   多选 = 跨主题提问（后端 topicIds）；单选/默认 = 普通主题问答。
 *   graphSel（图谱值）   = 总图固定值 'g00_master_all' 或某子图的 neo4jLabel
 *   ws（遗留）      跟随 graphSel（WorkspaceBadge / 会话 key / 右侧子图仍用它）
 * ============================================================ */
// 总图固定值（前端约定：所有主题的"总图"都用这个名字）
const MASTER_LABEL = 'g00_master_all';
// 主题列表 / 当前选中主题（数组：单选 = 普通主题问答，多选 = 跨主题提问）
const topics = ref([]);
// 已经勾选的主题 id 数组：它一变，primaryTopicId 计算属性会自动重算（ref 响应式）
const topicSel = ref([]);
// 当前主题的子图列表 / 当前选中图谱（总图或子图 neo4jLabel）
const subs = ref([]);
// 图谱下拉的绑定值，默认总图；单独改它不会联动 ws，需要调用方自己同步
const graphSel = ref(MASTER_LABEL);
// 主主题 = 多选中的第一个（与后端 ChatController 的 primaryTopicId 口径一致）：
//   决定子图下拉内容、currentMeta 徽章、推荐问题措辞；多选时其余主题只参与跨主题检索。
const primaryTopicId = computed(() => topicSel.value[0] || '');

/**
 * initTopicGraphSelection —— 按 URL 解析默认主题 + 图谱。
 *
 * 解析优先级（从 URL 进入的场景）：
 *   1) ?topicId=xxx&subTopicId=yyy → 该主题 + 该子图（从子主题入口进来的）
 *   2) ?topicId=xxx               → 该主题 + 总图（从主题入口进来的）
 *   3) ?ws=g0X_...                 → 按 ws 找归属主题（GraphView 的"智能问答"跳过来）
 *   4) 全都没有                    → 第一个主题 + 总图（首页进入的默认）
 */
async function initTopicGraphSelection() {
  // 从 URL 里取出查询参数（?topicId=…&subTopicId=…&ws=…），下面靠它决定默认选中哪个主题、哪张图谱
  const q = route.query;
  // 整段包 try：拉主题接口一旦失败也不能让页面白屏，要退化成"无主题"的默认状态继续跑
  try {
    // 调后端 /api/topics 拉取所有主题
    const r = await listTopics();
    // 把返回的主题数组写进响应式 ref；接口没返回就兜底成空数组，避免 undefined 引发后续报错
    topics.value = (r && r.topics) || [];
  // 主题接口失败就把列表清空，页面退化成"无主题"状态继续能用，不至于整页白屏
  } catch (_) { topics.value = []; }
  // 没有任何主题时保持默认，后续用户创建主题即可
  if (!topics.value.length) return;

  // ---- 1) 解析主题（支持 ?topicId=a,b,c 多主题）----
  // 拆分 + 去空白 + 过滤空串 → 再做"主题真实存在"校验，防脏 URL 带进不存在的 id
  const rawIds = String(q.topicId || '').split(',').map(x => x.trim()).filter(Boolean);
  // 再过滤一遍：只保留 topics 列表里真实存在的 id；不校验的话脏 URL 会带进不存在的主题，导致后面查不到任何数据
  let ids = rawIds.filter(id => topics.value.some(t => t.id === id));
  // URL 没带 topicId 时，尝试从 ws 反查（ws 是某子图的 neo4jLabel）
  if (!ids.length && q.ws && q.ws !== MASTER_LABEL) {
    // 逐个主题去问它的子图列表里有没有这个 ws，命中就锁定该主题（最坏情况会发 N 次请求）
    for (const t of topics.value) {
      // 单个主题查子图失败不能中断整体反查，所以每一次都单独包 try
      try {
        // 调后端拉这个主题下的子图列表
        const sr = await listSubTopics(t.id);
        // 在子图里找 neo4jLabel 等于 URL ws 的那条；找到就说明这个 ws 属于当前主题
        const hit = (sr.sub_topics || []).find(s => s.neo4jLabel === q.ws);
        // 命中就锁定该主题并立刻跳出循环，省掉剩下的请求
        if (hit) { ids = [t.id]; break; }
      // 这个主题查失败就当没命中，继续试下一个主题，别让一次失败打断整轮反查
      } catch (_) {}
    }
  }
  // 兜底：第一个主题
  if (!ids.length) ids = [topics.value[0].id];
  // 把最终确定的主题 id 数组写进下拉绑定值，UI 上这几个主题立即呈勾选态
  topicSel.value = ids;

  // ---- 2) 解析图谱（拉"主主题"即第一个主题的子图列表后再定）----
  // 按主主题（多选里的第一个）拉一次子图列表，图谱下拉的候选项要靠它填充
  await loadSubsForSel(primaryTopicId.value);
  // 默认总图
  let graph = MASTER_LABEL;
  // URL 里显式带了 subTopicId 时（= 用户从某个子主题入口点进来的）
  if (q.subTopicId) {
    // URL 显式给了 subTopicId（从子主题入口进来）
    const hit = subs.value.find(s => s.id === q.subTopicId);
    // 找到且这条子图有 neo4jLabel，就用它当默认图谱；否则维持总图
    if (hit && hit.neo4jLabel) graph = hit.neo4jLabel;
  // 另一种情况：URL 只带 ws（没带 subTopicId），此时靠 ws 自己判断是总图还是本主题下的子图
  } else if (q.ws) {
    // URL 只给了 ws：是总图就用总图，是该主题下的子图就用子图
    if (q.ws === MASTER_LABEL || subs.value.some(s => s.neo4jLabel === q.ws)) graph = q.ws;
  }
  // 图谱下拉 + 的 ws 同步
  graphSel.value = graph;
  // 同步老字段 ws（会话 key、标题徽章、右侧子图都还在用它）；两处必须一致，否则会话会串到别的图谱
  ws.value = graph;
}

/**
 * loadSubsForSel —— 拉某主题的子图列表（图谱下拉的数据源）。
 */
async function loadSubsForSel(tid) {
  // 没有主题 id 就没法查子图：把子图列表清空并直接返回（防止发一个空 id 的无效请求）
  if (!tid) { subs.value = []; return; }
  // 查子图接口可能失败，包 try 避免整个交互流程被打断
  try {
    // 调后端拉该主题下的子图列表
    const r = await listSubTopics(tid);
    // 写进响应式 ref，图谱下拉的候选项立即刷新；取不到就兜底空数组
    subs.value = (r && r.sub_topics) || [];
  // 子图接口失败就清空候选，图谱下拉只剩"总图"一项，不影响继续提问
  } catch (_) { subs.value = []; }
}

/**
 * onTopicChange —— 用户切换主题（多选下拉，tid 是 id 数组）：
 *   1) 按主主题（第一个选中）重新拉子图列表（子图从属于单个主题）
 *   2) 图谱默认回到总图（用户要求）
 *   3) 同步 ws（会话列表 / 徽章随之切换）
 */
async function onTopicChange(tids) {
  // el-select 多选 change 有时给数组有时给单值：统一规范化成数组（单值包成数组并滤掉空值）
  topicSel.value = Array.isArray(tids) ? tids : [tids].filter(Boolean);
  // 按"主主题"（多选里的第一个）重新拉子图列表，因为子图只从属于单个主题
  await loadSubsForSel(primaryTopicId.value);
  // 切主题后图谱默认回到总图（用户明确要求），避免停留在上一个主题的子图上
  graphSel.value = MASTER_LABEL;
  // ws 的 watch 会自动保存旧对话 + 拉新会话列表
  // 同步 ws 触发上面的 watch：自动把旧会话存档并加载新主题的会话列表
  ws.value = MASTER_LABEL;
}

/**
 * onGraphChange —— 用户切换图谱（总图 ↔ 子图）。
 * 只同步 ws，主题不变。
 */
function onGraphChange(v) {
  // 把用户在下拉里选中的图谱值（总图固定值或某子图的 neo4jLabel）写回绑定值
  graphSel.value = v;
  // 同步 ws：会话列表、标题徽章、右侧子图都会跟着切到这张图谱
  ws.value = v;
}

/**
 * subTopicIdForGraph —— 图谱值 → subTopicId（总图返空 = 不细分）。
 * 传给后端 /api/chat 用于会话归属。
 */
function subTopicIdForGraph(g) {
  // 总图（或空值）不细分：直接返回空串，表示"没有子图归属"
  if (!g || g === MASTER_LABEL) return '';
  // 在当前主题的子图列表里按 neo4jLabel 反查，找到对应的子图记录
  const hit = subs.value.find(s => s.neo4jLabel === g);
  // 返回子图的真实 id 给后端做会话归属；没找到就返回空串（宁可空也不能传错 id）
  return hit ? hit.id : '';
}

/**
 * openTab —— 页面级跳转统一新开页签（用户明确要求：所有页面跳转开新页签）。
 * hash 路由：origin + pathname + '#/xxx'
 */
function openTab(path) {
  // 拼出 hash 路由的完整地址（origin + pathname + '#/xxx'）并新开页签打开；用户明确要求所有页面跳转都开新页签
  window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}

/**
 * openTraceGraph —— "看 AI 走过的图"按钮的处理函数。
 *
 * 作用：把本轮问答的 qa_trace 主键带进图谱页，让 GraphView 进入问答路径图模式
 * （后端 GET /api/topics/{id}/graph?qaTraceId=xxx 只返回这次问答走过的实体/关系）。
 *
 * @param {string} qaId 本轮问答的 qa_trace 主键（ChatPane 从消息对象里取）
 */
function openTraceGraph(qaId) {
  // 没有 qaId 就没法定位问答路径图：直接返回，不做无效跳转
  if (!qaId) return;
  // 用 URLSearchParams 攒参数，自带编码
  const params = new URLSearchParams();
  // 主题 id：带上它，图谱页才能定位到这张大图
  const tid = primaryTopicId.value || (topicSel.value || [])[0] || '';
  // 有主题才写：空值写进去会让后端反查失败
  if (tid) params.set('topicId', tid);
  // 问答 trace id：图谱页据此切到"问答路径图"模式
  params.set('qaTraceId', String(qaId));
  // 序列化成查询串
  const qs = params.toString();
  // 新开页签跳到图谱页（页面级跳转统一走 openTab）
  openTab('/graph' + (qs ? '?' + qs : ''));
}
// 当前查询模式
const mode = ref('mix');
// 生成参数（历史轮数 / 温度 / Top-K）：从 localStorage 读取，没存过则用行业默认值
const chatParams = ref(loadChatParams());
// 查询模式共 7 种（定义见 utils/queryModes.js）：
//   前 5 种走 LightRAG 的检索式问答；'exact' 是壳的精确原文逐段；'llm' 是纯 AI 直答。
//   LightRAG 的 bypass 与 llm 语义重复且 /query/data 下返回空，前端不提供。
const modes = MODES;
// 当前选中模式的中文名（tooltip 标题里显示"当前：xxx"）
const currentModeText = computed(() => {
  // 在 modes 配置数组里找到当前选中模式对应的那条
  const m = modes.find(x => x.v === mode.value);
  // 找到就显示它的中文名；找不到（脏数据兜底）就显示原始值，避免 tooltip 标题空白
  return m ? m.t : mode.value;
});

// 当前主题对象 / 当前子图对象（从 topics / subs 里按当前选中值实时解析）
// 供 currentMeta（聊天标题）与 presets（推荐问题）动态使用。
// currentTopicObj 跟随主主题（多选时的第一个），用于徽章 / 推荐问题 / 总图名称展示
const currentTopicObj = computed(() => (topics.value || []).find(t => t.id === primaryTopicId.value) || null);
// 按当前图谱值反查子图对象；选的是"总图"时查不到，这里就是 null（模板靠这个 null 判断显示总图徽章）
const currentSubObj = computed(() => (subs.value || []).find(s => s.neo4jLabel === ws.value) || null);

/**
 * graphSelTitle —— 图谱下拉的悬浮提示。
 * 告诉用户"选子图 = 按子图检索"这个语义（后端会据此按 subTopicId 收窄召回范围）。
 */
const graphSelTitle = computed(() => {
  // 跨主题提问：子图从属于单个主题，跨主题没有意义
  if (topicSel.value.length > 1) return '跨主题提问不区分子图';
  // 选了某个子图：说明本次会按该子图收窄检索范围
  const sub = (subs.value || []).find(s => s.neo4jLabel === graphSel.value);
  // 命中子图：提示"按子图检索"
  if (sub) return `按子图「${sub.name}」检索：只保留该子主题下的内容`;
  // 总图：按整个主题检索
  return '总图：按整个主题检索';
});

// 已开始过对话的标志（用来切换初始布局 vs 提问后布局）
const started = ref(false);
// 输入框内容：ChatPane v-model 的绑定目标，也是 runQuery 的提问来源
// （拆分 ChatPane 时曾被误删，导致点击推荐问题/输入/提交全部失效）
const query = ref('');
// 正在跑查询（loading 期间输入框禁用、按钮转圈）
const loading = ref(false);
// 顶栏红/绿点 + 状态文字
const status = reactive({ ok: false, text: '' });
// 步骤索引（0..6，与后端 PipelineStage 一一对应，由 stage 帧驱动）
const stepIdx = ref(0);
// 6 步名称：全部用用户语言；最后一步"回答展示"与流式输出同步，答完才完成
const steps = ['理解问题', '查找资料', '筛选内容', '整理要点', '挑选依据', '回答展示'];
// 后端 stage key → 步骤下标（后端发什么，这里就跳到哪一步）
const STAGE_INDEX = {
  // 准备阶段（校验参数、建管线记录）对应第 0 步"理解问题"
  preparing: 0,
  // 图召回阶段对应第 1 步"查找资料"
  graph_retrieval: 1,
  // 四路召回阶段同样落在第 1 步，前端把两者合并显示为一个"查找资料"步
  recalling: 1,
  // llm-service 子管道接管：紧接着就是筛选
  subpipeline: 1,
  // BM25 关键词召回同样属于"查找资料"
  bm25: 1,
  // 主题白名单过滤对应第 2 步
  filtering: 2,
  // 多路结果去重合并对应第 3 步
  merging: 3,
  // LLM rerank 重排对应第 4 步
  reranking: 4,
  // 拼装提示词与逐字生成：都归到最后的"回答展示"，流式结束才算完成
  building_prompt: 5,
  // 流式生成阶段同属第 5 步，进度条不会提前走完
  generating: 5,
  // 落库发生在回答结束前后，也归到第 5 步，不再单独占一步
  persisting: 5
// 阶段映射表定义到此结束
};
// 阶段 → 顶部状态栏文案：全部用户语言，不在界面暴露内部技术名
const STAGE_STATUS_TEXT = {
  // 理解问题
  preparing: '正在理解你的问题…',
  // 查找资料（含多路召回、BM25 关键词召回与子流程）
  graph_retrieval: '正在查找相关资料…',
  recalling: '正在查找相关资料…',
  subpipeline: '正在查找相关资料…',
  // BM25 关键词召回
  bm25: '正在做关键词匹配…',
  // 筛选与整理
  filtering: '正在筛选相关内容…',
  merging: '正在整理资料要点…',
  // 挑选依据
  reranking: '正在挑选重要依据…',
  // 组织并生成回答（推理模型会先静默思考，正文随后逐字出现）
  building_prompt: '正在组织回答…',
  generating: '模型正在思考并生成回答…',
  persisting: '正在生成回答…'
};
// 本次问答已等待秒数：等待时每秒 +1，让用户知道系统还活着
const waitSec = ref(0);
// 计时器句柄（结束时必须清掉，否则页面切走后仍在计数）
let waitTimer = null;
// stage 帧历史：驱动顶部处理进度条
const stageEvents = ref([]);
// 顶部处理进度是否可见：本轮提问后常驻（回答完成也不消失），新建/切换会话时隐藏
const progressVisible = ref(false);
// 聊天记录：[{ role:'user'|'ai', text, html, ts, refs?, invalid? }, ...]
const messages = ref([]);
// 本次问答命中的实体 + 关系
const entities = ref([]);
// 本次问答命中的关系数组，和 entities 一起交给 buildGraph 画右侧子图
const relationships = ref([]);
// 图例相关
// 当前 workspace 涉及的 entity_type 列表
const typeList = ref([]);
// 类型 → 颜色
const typeColors = ref({});
// 当前勾选
const selectedTypes = ref([]);
// 右侧详情面板（节点 / 关系详情）
const sel = reactive({ visible: false, kind: '', title: '', type: '', descr: '',
  // 后五个字段：属性表两项 + 原文定位（source_id / file_path）+ 已切好的原文片段，点开节点时才填
  props: {}, extraProps: [], srcIds: [], fps: [], segs: [] });
// 折叠态
const descrOpen = ref(true);
// 属性表的默认展开状态：默认展开，用户收起后保持收起（切节点时不会强制改回去）
const attrsOpen = ref(true);
// 当前回答的引用列表（来自最后一次 streamRag 的 references）
const lastRefs = ref([]);
// 引用悬浮气泡的状态：sources 记录这段证据被哪几路召回（关键词/向量/图实体/图关系）
const hover = reactive({ visible: false, ref: '', x: 0, y: 0, title: '', content: '',
                         sources: { recallLabels: [], sourceType: '' } });

// 会话存档
// 左侧列表
const conversations = ref([]);
// 当前会话的 id
const currentConvId = ref(null);
// 历史面板展开
const showHistory = ref(false);

// vis-network 实例
let net = null;
// 节点数据集：vis-network 的画布数据源，改它就能增量刷新节点（不必整图重建）
let nodesDS = null;
// 边数据集：同理，维护关系连线；卸载/重建时必须一起置 null，否则旧实例会占着内存
let edgesDS = null;
// 是否在连线上显示关系名称（默认隐藏，与 GraphView 行为一致）
const showRel = ref(false);
// 连线文字样式（与 GraphView 同一套观感，便于两页看起来一致）
const EDGE_FONT = { size: 10, color: '#55637a', face: 'Microsoft YaHei', align: 'middle',
  // 浅色描边 + 半透明底：标签压在连线上也能看清
  strokeWidth: 2, strokeColor: '#dbe6f5', background: 'rgba(219,230,245,0.92)' };
// 对话区宽度（px）：默认 460，保证输入框占位文案能完整显示
const leftWidth = ref(460);
// 当前全屏的是哪一栏：null=正常分栏，'chat'=对话全屏，'sub'=子图全屏
const maximizedPane = ref(null);
// 是否是"因为选了不含图谱的模式"而自动全屏的：切回图谱模式时只撤销这种自动全屏
let autoFullscreen = false;
// 引用气泡的 timer id
let _hoverTimer = null;
// 卸载监听器句柄（用于清除事件监听）
let _onUnload = null;
// 聊天面板（ChatPane）ref：v-if/v-else 两处互斥复用同一 ref
// ChatPane expose：scrollEl（滚动容器 DOM）、focusInput()、scrollToBottom()
const chatPaneRef = ref(null);

/* ============================================================
 * 计算属性
 * ============================================================ */
// 聊天标题徽章的展示元数据：
//   子图 → 用子图真实中文名（subs 里按 neo4jLabel 反查），徽标取名首字；
//   总图 → 用主题名 + "总图"；都查不到再退回遗留 WS_META / 原始 id。
// 之前直接 wsMeta(ws)，而 ws 是子图 label（sub_xxx），静态表里没有 → 标题显示原始 id。
const currentMeta = computed(() => {
  // 当前选中的是某个子图：徽章信息全部以子图为准
  if (currentSubObj.value) {
    // 取子图名，取不到就兜底叫"子图"
    const n = currentSubObj.value.name || '子图';
    // 组装徽章元数据：name=子图名、badge=名字首字、desc=子图描述、color=蓝色
    return { id: ws.value, name: n, badge: n.slice(0, 1), desc: currentSubObj.value.description || '', color: '#4fa3ff' };
  }
  // 没选子图但选了主题：按"主题名 · 总图"展示
  if (currentTopicObj.value) {
    // 组装徽章元数据：badge 固定"总"字、desc=主题描述、color=黄色
    return { id: ws.value, name: `${currentTopicObj.value.title} · 总图`, badge: '总', desc: currentTopicObj.value.description || '', color: '#ffd257' };
  }
  // 都没匹配上：退回遗留的静态 WS_META 表，保证徽章至少有内容可显示
  return wsMeta(ws.value);
});
// 推荐问题：不再按遗留 workspace 硬编码，改成按"主题名/子图名"动态拼装，
// 让任何主题（大学物理、以后新加的任何主题）都能得到贴切的推荐问题。
const presets = computed(() => {
  // 推荐问题的"范围词"：有子图用子图名，没子图用主题名，都没有就笼统说"本主题"
  const scope = currentSubObj.value ? currentSubObj.value.name : (currentTopicObj.value ? currentTopicObj.value.title : '本主题');
  // 用范围词拼 4 条推荐问题；scope 变化时 computed 自动重算，切主题后推荐问题跟着换
  return [
    // 第一条：先要一份"这个范围里最核心的概念"清单，适合刚进入某个主题时摸底
    `${scope}里最核心的几个概念是什么？`,
    // 第二条：直接问概念之间的关联，能把图谱里的关系边充分利用起来
    `${scope}中哪些概念之间存在直接关联？`,
    // 第三条：让它梳理脉络，等于要一份由粗到细的知识结构
    `帮我梳理${scope}的知识脉络`,
    // 第四条：引导用户往下追问，覆盖前面几条没答到的部分
    `围绕${scope}，我可以深入问哪些问题？`
  // 推荐问题固定 4 条，模板里循环渲染成可点击的问题胶囊
  ];
});

/* ============================================================
 * 工具方法
 * ============================================================ */
// （escapeHtml / appendNewline / autoResize 已随聊天区迁入 ChatPane.vue）
// 设置状态（统一处理 ok/text）
function setStatus(ok, text) {
  // 把传入值强制转成布尔写进状态对象，顶部红/绿点立即变色
  status.ok = !!ok;
  // 状态文字强制转字符串；传 null/undefined 时兜底成空串，避免页面渲染出 "undefined"
  status.text = String(text || '');
}

// 错误文案组装：message + 兜底话术 + 管理员提示（按 audience 决定是否展示）
//   这样 Key 失效时普通用户看到"请联系管理员"，管理员能直接看到该改哪个环境变量。
function errorText(err) {
  if (!err) return '未知错误';
  const msg = err.message || String(err);
  const fb = err.fallback && err.fallback !== msg ? '\n' + err.fallback : '';
  const admin = (err.audience === 'admin' || err.audience === 'both') && err.adminHint
    ? '\n[管理员] ' + err.adminHint : '';
  return msg + fb + admin;
}

// 导航：回到首页（页面内"返回"按钮，原地跳）
function goHome() { router.push('/'); }
// 导航：跳到图谱视图（页面级跳转，新开页签——用户要求）
function goGraph() { openTab('/graph/' + ws.value); }

// 打开原文（chunk 旁的按钮）：优先打开该文档详情页的"原文"页签
async function openOriginalFile(fp) {
  // 没有文件路径就没法打开：直接返回，避免拼出无效链接
  if (!fp) return;
  // 1) 先按文件名反查文档台账 id：命中就打开这份文档的详情页，
  //    并用 ?tab=origin 直接落在"原文"页签（与正文 [n] 引用的跳转保持一致）
  const docId = await resolveDocIdByPath(fp, primaryTopicId.value);
  // 查到 id：新页签打开文档详情，用户看到的是原文而不是文档列表
  if (docId) {
    openTab('/doc/' + encodeURIComponent(docId) + '?tab=origin');
    return;
  }
  // 2) 台账里没有记录（文件未入库 / 路径异常）才退回原始网页
  const ok = await openOriginal(fp, ws.value);
  // 原始网页能打开就到此为止
  if (ok) return;
  // 3) 最后才退回文档管理页按文件名过滤，保证按钮不会点了没反应
  openDoc(fp);
}
// 新页签打开 DocView 预览（页面级跳转——用户要求全部开新页签）
function openDoc(fp) {
  // 没有文件路径就没法预览：直接返回
  if (!fp) return;
  // 新页签打开 DocView 预览页；encodeURIComponent 防止路径里的中文/特殊字符破坏 URL
  openTab('/doc?ws=' + encodeURIComponent(ws.value) + '&file=' + encodeURIComponent(fp));
}

// 提交前自检：mode / 历史轮数 / 温度 / Top-K 是否合法（先在前端挡掉脏参数）
function validateOpt(opt) {
  // 允许的模式直接从 MODES 派生：新增模式时不需要再改一处白名单
  const ALLOWED_MODES = MODES.map(m => m.v);
  // opt 不是对象说明上游传参出错：立刻返回错误文案，把问题挡在前端而不是等后端 422
  if (!opt || typeof opt !== 'object') return '参数不合法';
  // 取当前输入框里的问题并去掉首尾空格（纯空格不算有效内容）
  const q = (query.value || '').trim();
  // 问题太短（<3 字符）检索基本无意义：直接拦下并提示，省一次无效请求
  if (q.length < 3) return '请输入至少 3 个字符的问题';
  // mode 不在白名单里（可能是脏数据或前后端没同步）：拦下并提示刷新，否则后端会直接报错
  if (!ALLOWED_MODES.includes(opt.mode)) return '查询模式不支持，请刷新页面或换一个模式';
  // Top-K：最终进入提示词的片段条数，前后端范围保持一致（1~20）
  const tk = Number(opt.topK);
  // 非数字或越界都拦下，避免后端做无谓的夹紧/告警
  if (!Number.isFinite(tk) || tk < 1 || tk > 20) return 'Top-K 需在 1~20 之间';
  // 历史轮数：0 表示不带历史，20 是上限
  const ht = Number(opt.historyTurns);
  // 越界说明页面状态异常，提示刷新
  if (!Number.isFinite(ht) || ht < 0 || ht > 20) return '历史轮数需在 0~20 之间';
  // 温度：0~1.5，RAG 建议不超过 1.0
  const tp = Number(opt.temperature);
  // 非数字/NaN 都拦下
  if (!Number.isFinite(tp) || tp < 0 || tp > 1.5) return '温度需在 0~1.5 之间';
  // topicIds：多主题检索（数组，元素为非空字符串）。正常由 UI 生成，这里只做类型防御。
  // 传了 topicIds 才校验（null/undefined 表示用户没做多主题选择，合法）
  if (opt.topicIds != null) {
    // 必须是数组且每个元素都是非空字符串；不合法就拦下让用户重新勾选
    if (!Array.isArray(opt.topicIds) || opt.topicIds.some(x => typeof x !== 'string' || !x.trim())) {
      // 主题数组里混进了空串/非字符串，直接把错误文案返回给 runQuery 去提示用户
      return '主题选择不合法，请重新勾选主题';
    }
  }
  // 全部通过：返回空字符串表示"校验通过"
  return '';
}

/* ============================================================
 * 会话存档（localStorage）
 * ------------------------------------------------------------
 * 三类 key：
 *   qchat_idx_<ws>           ：会话列表（meta）
 *   qchat_<ws>_<convId>      ：单个会话内容（payload）
 *   qchat_cur_<ws>           ：当前活跃会话 id
 * ============================================================ */
// 会话列表的 localStorage key（按 workspace 隔离）
function listKey() { return 'qchat_idx_' + (ws.value || 'g00_master_all'); }
// 当前活跃会话 id 的 localStorage key
function curKey()  { return 'qchat_cur_' + (ws.value || 'g00_master_all'); }
// 单个会话内容的 localStorage key
function convKey(id) { return 'qchat_' + (ws.value || 'g00_master_all') + '_' + id; }
// 生成会话 id：c + 时间戳 base36 + 随机 base36
function genConvId() {
  // 时间戳保证大致有序、随机后缀防同一毫秒撞车；base36 让 id 更短，适合塞进 localStorage 的 key
  return 'c' + Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
}
// 自动标题：拿首条用户问题的前 24 字符
function autoTitle(arr) {
  // 从消息列表里找第一条有内容的用户提问，用它当会话标题的素材
  const um = (arr || []).find(m => m.role === 'user' && m.text);
  // 一条用户消息都没有（比如只有 AI 报错）时，退回通用标题
  if (!um) return '新对话';
  // 只取第一行并截到 24 个字符：标题栏窄，太长会被省略号切得莫名其妙
  const t = String(um.text).trim().split('\n')[0].slice(0, 24);
  // 截出来是空串（比如问题只有换行）时同样退回通用标题
  return t || '新对话';
}
// 读取左侧列表
function loadConvList() {
  // localStorage 可能被用户手动清掉或写坏，整段包 try 保证读失败时页面照样能起来
  try {
    // 按当前 ws 取会话列表的原始 JSON 字符串
    const raw = localStorage.getItem(listKey());
    // 从没存过就是 null，直接当空列表返回
    if (!raw) return [];
    // 反序列化：JSON.parse 遇到坏数据会抛错，由下面的 catch 兜住
    const arr = JSON.parse(raw);
    // 老数据可能不是数组（格式升级），类型不对就丢掉，避免后面 forEach 崩掉
    return Array.isArray(arr) ? arr : [];
  // 解析失败（存储被写坏）就当作没有历史列表，页面照常可用
  } catch (e) { return []; }
}
// 保存左侧列表
function saveConvList() {
  // 写 localStorage 可能因容量超限抛异常（QuotaExceededError），必须 try 住，否则会中断整个保存流程
  try {
    // 会话列表只是元数据（标题/时间/条数），序列化后体积很小，但仍统一按 JSON 存
    localStorage.setItem(listKey(), JSON.stringify(conversations.value || []));
  // 写失败（隐私模式禁用存储 / 容量满）就跳过，列表下次打开会退化成空，但不会中断问答
  } catch (e) {}
}
// 保存当前会话（含 messages / entities / 等）到 localStorage
function saveCurrentConv() {
  // 既没消息也没图谱数据 = 空白会话，没有存的价值，直接返回避免产生垃圾记录
  if (!messages.value.length && !entities.value.length) return;
  // 只留有内容的消息：用户消息全留，AI 消息必须已经渲染出 html（流式占位气泡不存）
  const msgs = messages.value.filter(m => m.role === 'user' || (m.role === 'ai' && m.html));
  // 还没有会话 id（第一次保存）就先造一个，后面所有 key 都靠它
  if (!currentConvId.value) currentConvId.value = genConvId();
  // 统一取一次当前时间，保证 payload 和列表里的 updatedAt 是同一个值
  const now = Date.now();
  // payload = 这条会话的完整快照，恢复会话时原样灌回各个 ref 就能还原现场
  const payload = {
    // 是否已经提过问：决定重新打开时是初始居中布局还是聊天布局
    started: started.value,
    // 消息正文（含 AI 已渲染好的 html），是恢复对话的核心数据
    messages: msgs,
    // 最后一次回答的引用列表，恢复后正文里的 [n] 仍然能点开原文
    lastRefs: lastRefs.value || [],
    // 本次问答的实体，恢复后能重画右侧子图
    entities: entities.value || [],
    // 本次问答的关系，和实体一起决定子图长什么样
    relationships: relationships.value || [],
    // 图例里的实体类型清单
    typeList: typeList.value || [],
    // 类型 → 颜色映射，恢复后节点配色保持一致
    typeColors: typeColors.value || {},
    // 图例的勾选状态，恢复后不该把用户筛掉的类型又全显示出来
    selectedTypes: selectedTypes.value || [],
    // 当时用的查询模式，切换回来时下拉要停在同一个模式
    mode: mode.value,
    // 这条会话属于哪张图谱，防止串到别的 ws 上
    ws: ws.value,
    // 更新时间：左侧列表按它排序/显示"最近"
    updatedAt: now
  // payload 组装完毕，接下来把这份快照写进 localStorage
  };
  // 写单条会话正文：JSON 序列化后体积可能较大（消息多时会顶到 localStorage 5MB 上限）
  try {
    // 以 "qchat_<ws>_<会话id>" 为 key 写入：同一张图谱下的会话互不覆盖
    localStorage.setItem(convKey(currentConvId.value), JSON.stringify(payload));
  // 写失败（容量超限）只丢这一次存档，不能把已经显示出来的回答搞崩
  } catch (e) {}
  // 取首条用户提问文本，存到列表里当"最近提问"摘要
  const lastUser = (msgs.find(m => m.role === 'user') || {}).text || '';
  // 在列表里找这条会话的下标：>=0 说明是覆盖保存，-1 说明是新会话
  const ix = (conversations.value || []).findIndex(c => c.id === currentConvId.value);
  // 关键：title 不再无脑覆盖为自动生成。
  //   - 如果会话已存在且标题非空（被用户改过或已有），保留旧标题。
  //   - 首次保存（无记录）或标题为空，才用 autoTitle(msgs) 自动生成。
  const existingTitle = (ix >= 0 ? conversations.value[ix].title : '') || '';
  // meta 是左侧列表里显示的"会话卡片"，只放轻量信息，正文另外存
  const meta = {
    // 会话唯一 id，列表项点击后靠它去取正文
    id: currentConvId.value,
    // 标题：用户改过 / 已有标题就沿用它，否则用首条提问自动生成
    title: existingTitle.trim() ? existingTitle : autoTitle(msgs),
    // 创建时间：新会话就是此刻
    createdAt: now,
    // 更新时间：每次保存都刷新，列表按它排序
    updatedAt: now,
    // 消息条数，列表里显示"共 N 条"
    msgCount: msgs.length,
    // 首条用户提问的原文，列表里做摘要展示
    lastUserText: lastUser
  // meta 组装完毕
  };
  // 如果这条会话已经在列表里，就先把它从原位置摘掉，再插到最前面（最近使用排最上）
  if (ix >= 0) {
    // 覆盖保存时保留原来的创建时间，否则每存一次"创建时间"都会被刷新成 now
    meta.createdAt = conversations.value[ix].createdAt || now;
    // 摘掉旧记录，避免同一个会话在列表里出现两次
    conversations.value.splice(ix, 1);
  }
  // 插到列表头部：splice/unshift 都是原地改动，Vue 能监听到数组变化并刷新抽屉
  conversations.value.unshift(meta);
  // 列表变了就立刻落盘，防止刷新页面后丢了这条记录
  saveConvList();
  // 记住"当前活跃会话"，下次进页面 restoreCurrent 直接恢复它
  try { localStorage.setItem(curKey(), currentConvId.value); } catch (e) {}
}
// saveChat 是 saveCurrentConv 的别名（更短）
function saveChat() { saveCurrentConv(); }

/**
 * restoreMessages —— 恢复历史消息，并给旧存档补上模式标签。
 * 旧版本存档没有逐条 mode，用会话级的最后一次 mode 兜底；
 * 新版本每条 AI 消息自带 mode，优先保留自己的值。
 */
function restoreMessages(d) {
  // 数组校验防老数据格式不对
  const arr = Array.isArray(d.messages) ? d.messages : [];
  // 会话级模式作为兜底
  const fallback = d.mode || '';
  return arr.map(m => (m.role === 'ai' && !m.mode && fallback) ? { ...m, mode: fallback } : m);
}

// 进入页面时恢复"列表 + 当前会话"
function restoreChat() {
  // 先把左侧列表读进响应式 ref，抽屉才有内容可渲染
  conversations.value = loadConvList();
  // 再按"当前活跃会话 id"把上一次的对话内容灌回页面（刷新后能接着看）
  restoreCurrent();
}

// 单独恢复当前会话（也用于切换 workspace 后重新载入）
function restoreCurrent() {
  // 当前活跃会话 id 先置空，读不到就保持"没有会话"的状态
  let cur = null;
  // 读 localStorage 可能被浏览器隐私模式禁用而抛错，包 try 防止整页初始化中断
  try { cur = localStorage.getItem(curKey()); } catch (e) {}
  // 没有记录说明是新用户/新图谱，清空当前 id 后直接结束
  if (!cur) { currentConvId.value = null; return; }
  // 再到列表里确认这条会话确实存在（可能已被删除，只剩残留的 cur 指针）
  const meta = (conversations.value || []).find(c => c.id === cur);
  // 列表里查不到就当作没有当前会话，避免后面按 id 读出脏数据
  if (!meta) { currentConvId.value = null; return; }
  // 待恢复的会话正文数据
  let d = null;
  // 会话正文是 JSON 字符串，解析失败（被清掉/写坏）不能让页面挂掉
  try {
    // 按 会话 id 取出正文原始字符串
    const raw = localStorage.getItem(convKey(cur));
    // 有内容才反序列化，没有就保持 null
    if (raw) d = JSON.parse(raw);
  // JSON 坏掉就保持 d=null，后面按"没有会话"处理，不让整页初始化失败
  } catch (e) {}
  // 正文拿不到（被清理过期）就退化成空会话，而不是白屏
  if (!d) { currentConvId.value = null; return; }
  // 确认数据可用后才把 id 写回，保证 id 和内容始终配套
  currentConvId.value = cur;
  // 恢复消息列表；旧存档的 AI 消息会补上会话级模式
  messages.value = restoreMessages(d);
  // 恢复引用列表，正文里的 [n] 才能再次点开原文
  lastRefs.value = d.lastRefs || [];
  // 恢复"是否已提问"标志，决定是初始居中布局还是聊天布局
  started.value = !!d.started;
  // 恢复实体，供右侧子图重建
  entities.value = Array.isArray(d.entities) ? d.entities : [];
  // 恢复关系，和实体一起决定子图的边
  relationships.value = Array.isArray(d.relationships) ? d.relationships : [];
  // 恢复图例的类型清单
  typeList.value = Array.isArray(d.typeList) ? d.typeList : [];
  // 恢复类型配色表
  typeColors.value = d.typeColors || {};
  // 恢复图例勾选状态，保持用户当时的筛选
  selectedTypes.value = Array.isArray(d.selectedTypes) ? d.selectedTypes : [];
  // 会话里存过模式、且是当前支持的模式，才把下拉切回去（防止老版本模式名导致下拉空白）
  if (d.mode && modes.find(m => m.v === d.mode)) mode.value = d.mode;
  // 有实体数据才需要重建右侧子图（空会话就不白跑一次可视化）
  if (entities.value && entities.value.length) {
    // 先丢掉旧的 Network 与 DataSet 引用，避免跟新画布抢同一个容器
    net = null;
    // 节点数据集置空：旧实例的数据不该继续被引用，否则内存泄漏
    nodesDS = null;
    // 边数据集同理，三个引用一起清干净
    edgesDS = null;
    // buildGraph 内部已经 await vis-network
    // nextTick 等聊天区 DOM 渲染完再画图：容器 #qnet 此时才有真实尺寸
    nextTick(() => buildGraph());
  }
  // 恢复完消息后强制滚到底（force=true 会重置"用户手动上滚"的旧标记）
  nextTick(() => scrollChatToBottom(true));
}

// 新建对话（skipArchive=true 时不归档老的）
function newChat(skipArchive) {
  // 默认先把当前对话存档再清空；skipArchive=true（删除会话时）跳过，避免又把刚删的存回来
  if (!skipArchive && (messages.value.length || entities.value.length)) saveCurrentConv();
  // 清掉当前会话指针，下一次保存会自动生成新 id
  currentConvId.value = null;
  // 回到"未提问"布局（居中大输入框）
  started.value = false;
  // 复位 loading：不复位的话遮罩/禁用状态会卡住，用户点不动输入框
  loading.value = false;
  // 清空消息列表，聊天区变回空白
  messages.value = [];
  // 清空引用列表，旧引用号不再能点
  lastRefs.value = [];
  // 清空实体，右侧子图没有内容
  entities.value = [];
  // 清空关系
  relationships.value = [];
  // 清空图例类型清单
  typeList.value = [];
  // 清空类型配色
  typeColors.value = {};
  // 清空图例勾选
  selectedTypes.value = [];
  // 关闭右侧详情面板并清空字段，否则新对话还挂着上一条的节点详情
  Object.assign(sel, { visible: false, kind: '', title: '', type: '', descr: '',
    // 属性、原文定位、原文片段一起清空，详情面板回到"未选中"状态
    props: {}, extraProps: [], srcIds: [], fps: [], segs: [] });
  // 关闭引用悬浮气泡并复位坐标，防止它停在屏幕中间
  Object.assign(hover, { visible: false, x: 0, y: 0, title: '', content: '' });
  // 步骤归零，下次提问重新从"理解问题"开始
  stepIdx.value = 0;
  // 隐藏上一轮的处理进度条
  progressVisible.value = false;
  // 删掉"当前活跃会话"记录，刷新后不会又跳回旧对话
  try { localStorage.removeItem(curKey()); } catch (e) {}
  // 销毁旧的 vis-network 实例：不销毁会继续监听 DOM 和定时器，越开新对话越卡
  if (net) { try { net.destroy(); } catch (e) {} net = null; }
  // 节点数据集引用置空，交给 GC 回收
  nodesDS = null;
  // 边数据集引用同样置空
  edgesDS = null;
}

// 加载某条历史对话
function loadConv(id) {
  // 没有会话 id（比如列表项数据不全）就什么都不做
  if (!id) return;
  // 点的就是当前正在看的会话：没必要重载，顺手收起历史抽屉即可
  if (id === currentConvId.value) { closeHistory(); return; }
  // 切走前先把当前对话存档，否则正在进行的这轮问答会丢
  if (messages.value.length || entities.value.length) saveCurrentConv();
  // 要加载的会话正文
  let d = null;
  // 会话正文是 JSON，可能已被清掉或写坏，解析失败不能崩页面
  try {
    // 按 id 取原始字符串
    const raw = localStorage.getItem(convKey(id));
    // 有内容才解析
    if (raw) d = JSON.parse(raw);
  // JSON 坏掉就保持 d=null，交给下面"数据损坏"的提示分支
  } catch (e) {}
  // 正文缺失：明确告诉用户"数据不在了"，不要显示一个空对话让人困惑
  if (!d) {
    // 顶部状态条转红并给出原因
    setStatus(false, '会话数据已损坏或被清除');
    // 直接结束，保持当前会话不变
    return;
  }
  // 数据可用，切换当前会话 id
  currentConvId.value = id;
  // 恢复消息列表（旧存档的 AI 消息会补上会话级模式）
  messages.value = restoreMessages(d);
  // 恢复引用列表，正文 [n] 还能点开原文
  lastRefs.value = d.lastRefs || [];
  // 恢复"是否已提问"标志，决定布局
  started.value = !!d.started;
  // 恢复实体（右侧子图数据源）
  entities.value = Array.isArray(d.entities) ? d.entities : [];
  // 恢复关系（右侧子图连线）
  relationships.value = Array.isArray(d.relationships) ? d.relationships : [];
  // 恢复图例类型清单
  typeList.value = Array.isArray(d.typeList) ? d.typeList : [];
  // 恢复类型配色
  typeColors.value = d.typeColors || {};
  // 恢复图例勾选状态
  selectedTypes.value = Array.isArray(d.selectedTypes) ? d.selectedTypes : [];
  // 模式也一并恢复，但必须是当前支持的模式，否则下拉会没有选中项
  if (d.mode && modes.find(m => m.v === d.mode)) mode.value = d.mode;
  // 关闭详情面板并清空旧节点信息，避免显示上一条会话的节点属性
  Object.assign(sel, { visible: false, kind: '', title: '', type: '', descr: '',
    // 属性、原文定位、原文片段一起清空，详情面板回到"未选中"状态
    props: {}, extraProps: [], srcIds: [], fps: [], segs: [] });
  // 关闭引用气泡并复位坐标
  Object.assign(hover, { visible: false, x: 0, y: 0, title: '', content: '' });
  // 历史会话没有本次处理过程，隐藏进度条
  progressVisible.value = false;
  // 记住这条会话为"当前活跃"，刷新后还能恢复
  try { localStorage.setItem(curKey(), id); } catch (e) {}
  // 在列表里定位这条会话，准备把它提到最前面
  const ix = (conversations.value || []).findIndex(c => c.id === id);
  // 找到才调整顺序
  if (ix >= 0) {
    // 刷新更新时间，列表显示"最近使用"
    conversations.value[ix].updatedAt = Date.now();
    // splice 返回被删掉的数组，取第 0 个就是这条记录本身
    const it = conversations.value.splice(ix, 1)[0];
    // 再插回头部，完成"最近打开的排最上"
    conversations.value.unshift(it);
    // 顺序变了要落盘，下次进页面顺序才一致
    saveConvList();
  }
  // 重新画图前先销毁旧 Network，避免两张画布叠在同一个容器里
  if (net) { try { net.destroy(); } catch (e) {} net = null; }
  // 节点数据集置空，等 buildGraph 重建
  nodesDS = null;
  // 边数据集置空，防止旧实例残留占内存
  edgesDS = null;
  // 有实体才需要重画右侧子图
  if (entities.value && entities.value.length) {
    // 等 DOM 更新完成再画，容器尺寸才是正确的
    nextTick(() => buildGraph());
  }
  // 强制滚到最新一条消息（切换会话时重置粘底状态）
  nextTick(() => scrollChatToBottom(true));
}

// 删除一条历史对话（带二次确认）
function deleteConv(id) {
  // 没有 id 就定位不到任何会话，直接返回
  if (!id) return;
  // 从左侧列表里找这条会话的元数据，只为拿标题做确认提示
  const meta = (conversations.value || []).find(c => c.id === id);
  // 找不到记录（脏数据）就用"该对话"当标题，保证弹窗文案完整
  const title = meta ? meta.title : '该对话';
  // 原生确认框是同步阻塞的：用户点"取消"就直接中止，避免误删无法恢复
  if (!window.confirm('确定删除「' + title + '」？删除后无法恢复。')) return;
  // 先删会话正文（key 由 ws + id 拼出）；删失败也不影响后面清列表
  try { localStorage.removeItem(convKey(id)); } catch (e) {}
  // 用 filter 生成新数组再整体赋值：Vue 3 对数组重新赋值最稳，抽屉立刻少一项
  conversations.value = (conversations.value || []).filter(c => c.id !== id);
  // 列表变了要落盘，刷新后不会又冒出来
  saveConvList();
  // 删的正是当前打开的那条：传 true 跳过归档，避免刚删的内容被 newChat 又存回去
  if (id === currentConvId.value) newChat(true);
}

// 展开/收起历史面板
function toggleHistory() {
  // 取反：点一次展开、再点一次收起（响应式 ref 一变，抽屉的 v-show/类名就跟着切）
  showHistory.value = !showHistory.value;
  // 抽屉开合会改变右侧画布宽度；等 DOM 更新完（nextTick）再让 vis-network 重新适配
  nextTick(() => {
    // 图还没建好时 net 为空，跳过；net.redraw 也做个存在性判断防版本差异
    if (net && net.redraw) {
      // 重绘/重排可能因容器已销毁而抛错，包 try 防止影响交互
      try {
        // 先重绘一帧，清掉尺寸变化留下的残影
        net.redraw();
        // 再关掉动画立即 fit：画布变窄后要让子图重新居中铺满
        net.fit({ animation: false });
      // 容器尺寸变化瞬间的异常（如画布已被销毁）直接吞掉，不影响后续操作
      } catch (e) {}
    }
  });
}
// 关闭历史面板并重绘子图（面板遮挡后 vis-network 需要重新 fit）
function closeHistory() {
  // 直接把面板置为关闭（这里不用取反，是"确保关闭"语义）
  showHistory.value = false;
  // 等 DOM 收起、画布恢复宽度后再调整视图
  nextTick(() => {
    // 没有图实例就没什么可重绘的
    if (net && net.redraw) {
      // 画布尺寸变化期间 fit/redraw 都可能抛错，包 try 保证不影响别的逻辑
      try { net.fit({ animation: false }); net.redraw(); } catch (e) {}
    }
  });
}

// 引用角标与"查看原文"按钮共用 utils/docLink.js 里的反查逻辑：
// 先带当前主主题查，再不带主题兜底；查到就打开文档详情页的原文页签。

// 点击 [n] 引用：打开这份文档的详情页，并直接落在"原文"页签
async function openRef(n) {
  // 正文里的编号从 1 开始，数组下标从 0 开始，所以要减 1
  const idx = Number(n) - 1;
  // 从最后一次回答的引用表里取对应条目（lastRefs 会被新提问覆盖）
  const ref = lastRefs.value && lastRefs.value[idx];
  // 引用不存在或没有文件路径：说明数据已被覆盖/清理，明确提示而不是静默失败
  if (!ref || !ref.file_path) {
    // 顶部状态条转红，告诉用户为什么点了没反应
    setStatus(false, '未找到引用 ' + n + ' 对应的资料（可能被新提问覆盖或本地存储过期）');
    // 结束，避免打开一个空链接
    return;
  }
  // 先把 file_path 反查成文档 id：查到就开"这份文档"的详情页
  const docId = await resolveDocIdByPath(ref.file_path, primaryTopicId.value);
  // 查到 id：新页签打开 /doc/{id}?tab=origin，进页即显示原文页签
  if (docId) {
    openTab('/doc/' + encodeURIComponent(docId) + '?tab=origin');
    return;
  }
  // 反查失败（文件未入台账 / 路径异常）：退回原逻辑（原始网页优先，其次文档管理页）
  await openOriginalFile(ref.file_path);
}

/* ============================================================
 * 引用悬浮气泡（hover）
 * ============================================================ */
// 延迟隐藏气泡（用户从引用号滑到气泡的窗口期）
function scheduleHoverHide(delay) {
  // 已经有待执行的隐藏任务就先取消，避免多次移动叠加出多个定时器（旧定时器可能提前把气泡关掉）
  if (_hoverTimer) clearTimeout(_hoverTimer);
  // 记下定时器 id 便于后续取消；delay 没传时默认 450ms，给用户把鼠标移进气泡的时间
  _hoverTimer = setTimeout(() => { hover.visible = false; _hoverTimer = null; }, delay != null ? delay : 450);
}
// 取消"延迟隐藏"（鼠标还在引用号/气泡上时调用）
function cancelHoverHide() {
  // 有定时器就清掉并置空；置空是为了让 scheduleHoverHide 里的判断准确
  if (_hoverTimer) { clearTimeout(_hoverTimer); _hoverTimer = null; }
}
// 立即隐藏气泡
function hideHover() { cancelHoverHide(); hover.visible = false; }
// 鼠标进入"引用号"时显示气泡
function onChatOver(ev) {
  // 事件冒泡到聊天容器时，ev.target 是最内层被指到的元素
  const t = ev.target;
  // 不是引用号（没有 .cite 祖先）就什么都不做，避免每次划过正文都算引用
  if (!t || !t.closest || !t.closest('.cite')) return;
  // 向上找到真正带 .cite 类的引用角标元素
  const cite = t.closest('.cite');
  // 角标上用 data-ref 存了引用编号（1 起）
  const n = cite.getAttribute('data-ref');
  // 同一个引用号的气泡已经显示着：只取消"待隐藏"，不重新计算位置（否则鼠标一动气泡会跳）
  if (hover.visible && hover.ref === n) {
    // 鼠标还停在同一个引用号上：把待执行的隐藏取消掉，气泡继续留着
    cancelHoverHide();
    // 阻止冒泡，避免外层再触发一次处理
    ev.stopPropagation();
    // 直接返回，不重新算位置也不重建气泡内容
    return;
  }
  // 编号转数组下标：引用 1 对应 lastRefs[0]
  const idx = Number(n) - 1;
  // 取这条引用的数据；取不到（引用被新回答覆盖）就放弃显示
  const ref = lastRefs.value && lastRefs.value[idx];
  // 这条引用没有数据（例如回答被新提问覆盖了），不弹空气泡
  if (!ref) return;
  // 气泡内容优先用原文片段数组（多段用空行拼接）；没有片段就退化成文件路径提示
  const content = (ref.content && ref.content.length)
    // 有原文片段：多段之间用空行隔开，读起来像分段的引文
    ? ref.content.join('\n\n')
    // 没有片段：退化成显示文件路径；路径也没有就给一句占位文案
    : (ref.file_path || '（无原文内容）');
  // 气泡定位：默认在鼠标右下角；超出视口则镜像翻转
  // 与鼠标保持的间距，避免气泡贴着指针抖动
  const pad = 16;
  // 视口宽高，用来判断气泡会不会被屏幕边缘切掉
  const vw = window.innerWidth, vh = window.innerHeight;
  // 气泡宽固定 400；高度最多 520 且不能超过视口（否则翻转后也放不下）
  const w = 400, h = Math.min(520, vh - 60);
  // 默认放在鼠标右下方
  let x = ev.clientX + pad, y = ev.clientY + pad;
  // 右边放不下就翻到鼠标左侧
  if (x + w > vw) x = ev.clientX - w - pad;
  // 下面放不下就往上翻，并保证顶部至少留 10px
  if (y + h > vh) y = Math.max(10, ev.clientY - h - pad);
  // 位置算好了，取消可能存在的隐藏任务
  cancelHoverHide();
  // 一次赋值把气泡状态写进 reactive 对象：模板里的定位/标题/正文立刻更新
  Object.assign(hover, { visible: true, ref: n, x, y,
    // 标题显示"来源 N · 文件名"，文件名从路径最后一段截出来
    title: '来源 ' + n + (ref.file_path ? ' · ' + String(ref.file_path).split('/').pop() : ''),
    // content 是上面算好的原文正文，模板直接渲染
    content,
    // 来源追踪：这段证据是被哪几路召回的（关键词 / 向量 / 图实体 / 图关系）
    sources: {
      // 召回路：bm25 / lightrag（多路共同命中时都有）
      recallLabels: Array.isArray(ref.recall_labels) ? ref.recall_labels : [],
      // 内核给出的细粒度来源：vector / entity / relationship
      sourceType: ref.source_type || ''
    } });
  // 阻止冒泡：不让外层再次处理同一次移动
  ev.stopPropagation();
}
// 鼠标在对话区移动：在引用号上取消隐藏，离开则延迟隐藏
function onChatMove(ev) {
  // 气泡没显示就不用处理，省掉无谓的 DOM 查询
  if (!hover.visible) return;
  // 当前指到的元素
  const t = ev.target;
  // 是否指在引用角标上
  const inCite = t && t.closest && t.closest('.cite');
  // 是否指在气泡本体上（气泡可能被渲染在聊天容器内部）
  const inBubble = t && t.closest && t.closest('.cite-hover');
  // 指在引用号或气泡上：立刻取消隐藏，用户正在读
  if (inCite || inBubble) { cancelHoverHide(); return; }
  // 移到了别处：安排 450ms 后隐藏，给用户折返回来的机会
  scheduleHoverHide(450);
}
// 鼠标离开对话区 → 延迟隐藏气泡
function onChatLeave() { scheduleHoverHide(450); }
// 鼠标进入气泡 → 取消隐藏
function onBubbleEnter() { cancelHoverHide(); }
// 鼠标在气泡上移动 → 取消隐藏
function onBubbleMove() { cancelHoverHide(); }
// 鼠标离开气泡 → 立即隐藏
function onBubbleLeave() { hideHover(); }

/* ============================================================
 * 提问润色（输入框旁的 ✦ 按钮）
 * ------------------------------------------------------------
 * 把用户写的口语化提问交给 LLM 改写成更适合检索的问句。
 *
 * 关键设计：**不直接替换输入框**，而是弹一个对比框让用户拍板。
 * 原因：润色后的措辞会进入检索链路，措辞不当反而拉低召回质量；
 * 自动替换等于替用户做了提问决策，且没有退路。
 * 所以流程是：润色 → 展示"原问题 / 改写后问题" → 用户选
 *   ·「用改写后的提问」→ 填回输入框并聚焦（不自动发送，用户自己点发送）
 *   ·「保留原问题」    → 输入框原样不动，直接关弹窗
 * 全程只改措辞，不发起检索、不消耗检索预算。
 * ============================================================ */
// 润色进行中标志：按钮转圈并禁用，防止连点重复调 LLM
const rewriting = ref(false);
// 对比弹窗显隐：润色成功后置 true，等用户拍板
const rewriteDlgOpen = ref(false);
// 弹窗左栏：用户原话（润色发起时的快照）
const rewriteOriginal = ref('');
// 弹窗右栏：AI 改写结果
const rewriteResult = ref('');

/**
 * onRewriteQuestion —— 点击"润色优化提问"按钮。
 * 调后端润色接口；成功后弹对比框让用户确认，失败给 ElMessage 提示。
 */
async function onRewriteQuestion() {
  // 已在润色中直接返回：避免连点打多发 LLM
  if (rewriting.value) return;
  // 取输入框内容；空内容没得润色
  const q = query.value.trim();
  if (!q) return;
  // 置标志：按钮进入 loading，同时禁止再次触发
  rewriting.value = true;
  try {
    // 调后端润色接口（Java → llm-service → LLM）；composable 里已封装好 fetch
    const r = await rewriteQuestion(q);
    // 后端业务失败返回 ok=false；网络异常会抛到下面的 catch
    if (!r || !r.ok) {
      // 失败用全局 toast 提示（比状态条更醒目），输入框内容保持不动
      ElMessage.error((r && (r.error || r.message)) || '提问润色失败');
      return;
    }
    // 润色结果为空：保持原输入不动，不让输入框被清空
    const rewritten = (r.rewritten || '').trim();
    if (!rewritten) {
      ElMessage.warning('AI 未返回润色结果，请稍后再试');
      return;
    }
    // 记录对比框两侧文本：左边用户原话，右边改写结果
    rewriteOriginal.value = q;
    rewriteResult.value = rewritten;
    // 打开对比弹窗，让用户先看清再决定
    rewriteDlgOpen.value = true;
  } catch (e) {
    // 网络/后端异常：toast 提示，不动输入框内容
    ElMessage.error('提问润色失败：' + (e && e.message ? e.message : e));
  } finally {
    // 无论成败都恢复按钮可用
    rewriting.value = false;
  }
}

/**
 * applyRewritten —— 用户点「用改写后的提问」。
 * 把改写文本填回输入框并聚焦；**不自动发送**，避免误操作直接发起检索。
 */
async function applyRewritten() {
  // 改写结果为空（理论上不会发生，防御一下）：不覆盖输入框
  if (!rewriteResult.value) {
    rewriteDlgOpen.value = false;
    return;
  }
  // 回填输入框
  query.value = rewriteResult.value;
  // 关掉对比弹窗
  rewriteDlgOpen.value = false;
  // 让输入框重新量高（内容变长后行数可能变了）
  await nextTick();
  // 取聊天面板实例：重新量高 + 把光标移到输入框末尾，用户可以接着改
  const pane = chatPaneRef.value;
  // autoResize：程序化写回长文本时高度得重新量一次（用户打字时 @input 已量过）
  if (pane && pane.autoResize) pane.autoResize();
  // 把焦点还给输入框
  if (pane && pane.focusInput) pane.focusInput();
  // 提示：改写已填入，用户自己决定何时发送
  ElMessage.success('已填入改写后的问题，确认无误后点击发送');
}

/**
 * keepOriginal —— 用户点「保留原问题」。
 * 输入框原样不动（用户可以改完原问题再发），直接关弹窗。
 */
function keepOriginal() {
  // 关弹窗即可；query 从未被改写过，不用回滚
  rewriteDlgOpen.value = false;
}

/* ============================================================
 * 主查询入口
 * ------------------------------------------------------------
 * 流程：
 *   1. validateOpt 自检（mode/topK 等）
 *   2. 推入用户消息 + AI 占位消息
 *   3. 同步发 queryData()、await streamRag()（带 onToken 增量更新）
 *   4. 把 entities/relationships/keywords 写到 ref，由 buildGraph() 渲染右子图
 *   5. 无论成功失败都把结果写进 localStorage（saveChat），刷新后能接着看
 * ============================================================ */
async function runQuery(preset) {
  // 从"推荐问题"胶囊点进来时，preload 的问题文本直接塞进输入框，统一走后面同一套流程
  if (preset != null) query.value = preset;
  // 取输入框内容并去掉首尾空格，纯空格不算有效提问
  const q = query.value.trim();
  // 空问题不发起请求，避免后端收到空串白跑一次
  if (!q) return;
  // 第一次提问时把布局从"居中大输入框"切成"对话流"（响应式 ref，模板立刻重排）
  if (!started.value) started.value = true;
  // 立刻打开 loading：输入框禁用、按钮转圈，防止用户连点重复发起
  loading.value = true;
  // 是否已收到"过滤后证据"帧：收到后不再用 sync 接口结果覆盖右图
  let gotEvidence = false;
  // 组装后端参数：ws 决定查哪张图谱，mode 决定召回策略，其余为用户可调生成参数
  const opt = { ws: ws.value, mode: mode.value,
                // 历史轮数：0 = 不带历史（只保留摘要）
                historyTurns: chatParams.value.historyTurns,
                // 采样温度：RAG 建议 0.2~0.5
                temperature: chatParams.value.temperature,
                // 最终进入提示词的片段条数
                topK: chatParams.value.topK,
                // EasyGraph：主主题（会话绑定，取多选第一个）+ 全部选中主题（跨主题检索）。
                //   topicIds 与 topicId 同时传，后端 topicIds 优先，缺省退化为 [topicId]。
                // 主主题 id：后端用它做会话归属，以及决定默认检索范围
                topicId: primaryTopicId.value,
                // 全部选中主题（slice 复制一份，避免把响应式数组原引用传给请求层后被外部改动）
                topicIds: (topicSel.value || []).slice(),
                // 当前子图 id（总图时是空串），传给后端做会话归属
                subTopicId: subTopicIdForGraph(graphSel.value),
                // 真实管线阶段：后端每推进一步回调一次
                //   stepIdx 跟着 stage key 跳（不再用假的固定 4 步）
                //   note 里带"过滤前 → 过滤后"这类计数，直接显示在状态栏
                onStage: (f) => {
                  // 记一条历史：三车道面板靠 source 分组、靠 note 显示计数
                  stageEvents.value.push({
                    stage: f.stage,
                    label: f.label || f.stage,
                    note: f.note || '',
                    source: f.source || 'java',
                    at: Date.now()
                  });
                  // 未知阶段（后端新增而前端未同步）不跳步，只更新文案
                  if (Object.prototype.hasOwnProperty.call(STAGE_INDEX, f.stage)) {
                    // 查到映射就把进度条拨到对应那一步，prop 变化会驱动步骤组件高亮
                    stepIdx.value = STAGE_INDEX[f.stage];
                  }
                  // 状态栏只用用户语言，不显示后端 label/note 里的内部术语
                  setStatus(true, STAGE_STATUS_TEXT[f.stage] || '正在处理…');
                  // 进入生成阶段：推理模型会先静默思考一段时间才吐正文，
                  //   这里先打开"思考中"提示，避免看起来像卡死。
                  if (f.stage === 'generating') aiMsg.thinking = true;
                },
                // 证据帧：右侧子图只画"过滤后真正进 LLM"的实体/关系
                //   gotEvidence 标记后，稍后不再用 sync 接口的结果覆盖它
                onEvidence: (ev) => {
                  // 打个标记：证明已经收到服务端权威证据，后续不再被兜底数据覆盖
                  gotEvidence = true;
                  // 用证据帧里的实体重建列表；字段缺失时给空数组，保证渲染不炸
                  entities.value = ev.entities || [];
                  // 用证据帧里的关系重建列表；字段缺失时同样兜底为空数组
                  relationships.value = ev.relations || [];
                  // 立刻重绘右侧子图，让用户看到"到底哪些实体被真正用上了"
                  buildGraph();
                // 回调对象字面量到此结束
                } };
  // 提交前自检：返回非空字符串就代表参数不合法，前端先挡掉，省一次必然失败的请求
  const vErr = validateOpt(opt);
  // 校验不通过：不发起请求，直接把错误当一轮"问答"呈现给用户
  if (vErr) {
    // 先复位 loading，否则输入框会一直处于禁用状态，用户改都改不了
    loading.value = false;
    // 顶栏红点：让用户一眼看到这次没成功
    status.ok = false;
    // 状态文字写具体原因（如"请输入至少 3 个字符的问题"）
    status.text = vErr;
    // 用户消息仍然入栈并标记 invalid，聊天记录里能看到"我问了什么"
    messages.value.push({ role: 'user', text: q, ts: Date.now(), invalid: true });
    // 再补一条 AI 消息解释错误：对齐正常问答的两条气泡结构，界面不会看起来错位
    messages.value.push({
      // role=ai 表示这条气泡显示在助手一侧
      role: 'ai',
      // text 是纯文本副本，导出/复制时用
      text: '⚠️ ' + vErr + '（请修正后再次提交）',
      // html 是真正渲染的内容，dim 类让它显示成灰色弱提示
      html: '<div class="dim">⚠️ ' + vErr + '（请修正后再次提交）</div>',
      // 时间戳：气泡下方显示提问时间
      ts: Date.now()
    });
    // 把问题放回输入框，用户只需要改一下就能重提
    query.value = q;
    // 等新气泡渲染完再滚到底，日志区才能看到刚插入的两条消息
    nextTick(() => scrollChatToBottom());
    // 提前结束：后面真正的请求逻辑一行都不执行
    return;
  }
  // 打开处理进度条：本轮结束后仍保留，用户能回看走了哪几步
  progressVisible.value = true;
  // 顶栏先转红（进行中），等回答成功再转绿
  status.ok = false;
  // 状态文字告诉用户当前阶段
  status.text = '正在为您查找资料…';
  // 步骤归零，进度条从第 1 步"解析问题"开始亮
  stepIdx.value = 0;

  // 用户消息先上屏（不需要等待任何接口），让用户立刻看到自己问的话被接收
  messages.value.push({ role: 'user', text: q, ts: Date.now() });
  // 清空输入框，方便用户接着问下一个问题
  query.value = '';

  // AI 占位消息（reactive 让流式回调里 push progress 也能触发 UI 更新）
  // streaming=true：让模板渲染时显示三圆点动画 + 末尾闪烁光标；
  //   流结束时设回 false，模板就会去掉 caret，只显示真正的 markdown。
  // 用 reactive 而不是普通对象：流式回调是异步的，只有响应式对象里的字段变化才能驱动重新渲染
  const aiMsg = reactive({
    // 消息身份与初始空内容：text 是纯文本，html 是渲染后的富文本
    role: 'ai', text: '', html: '',
    // streaming 控制"思考中/光标"动画；refs 预留给这次回答的引用列表
    streaming: true, ts: Date.now(), refs: [],
    // thinking：已进入生成阶段但还没收到任何正文（推理模型在静默思考）。
    //   为 true 时气泡显示"模型正在深入思考"，避免用户误以为卡死。
    thinking: false,
    // 本轮使用的检索模式：气泡下方展示模式标签，随消息一起存档
    mode: mode.value,
    // 本轮问答的 qa_trace 主键：流结束后由后端 stream_end 帧回带。
    // ChatPane 的"看 AI 走过的图"按钮靠它显示（v-if="m.qaId"），
    // 没有它这个按钮就永远不出现。
    qaId: ''
  });
  // 占位气泡推进消息数组：用户马上能看到"AI 正在回答"的空壳
  messages.value.push(aiMsg);
  // 等气泡真正渲染后再存档：此时消息已经进入 DOM，存下来的 html 才是完整的
  nextTick(() => saveChat());

  // 记录起始时间，用来在状态栏显示本次问答总耗时
  const t0 = performance.now();
  // 等待计时器：每秒 +1（结束时在 finally 里清掉，避免泄漏）
  waitSec.value = 0;
  // 先清掉上一轮可能残留的计时器，否则快速连问会叠加多个 setInterval，秒数跳得越来越快
  if (waitTimer) clearInterval(waitTimer);
  // 开一个 1 秒周期的计时器，回调里只做一件事：等待秒数加一
  waitTimer = setInterval(() => { waitSec.value++; }, 1000);
  // 阶段历史归零，避免上一轮的数据串到这一轮
  stageEvents.value = [];
  // 整段包 try/catch/finally：任何一步抛错都要给出可见反馈，并且一定要复位 loading
  try {
    // queryData() 与 streamRag() 并行：前者拉"实体 + 关系"，后者是流式生成。
    // queryData 是独立的 Promise，错误也要 catch 掉（不能让对侧失败被吞）
    // 这里不 await：先让它跑着，等流式回答结束再取结果，两个请求并行能省一半等待时间
    const dataP = queryData(ws.value, q, opt).catch(err => ({ entities: [], relationships: [], chunks: [], metadata: {}, _err: err.message || String(err) }));

    // 进度不再手写：由后端 stage 帧驱动（见 opt.onStage）
    // 流式问答：onToken 在每个 token 进来时调用，更新 aiMsg.text/html 并自动滚到底
    // streamRag 内部读 ReadableStream 并用 TextDecoder 解 NDJSON 帧；这里只关心累积后的全文 full
    const ans = await streamRag(ws.value, q, opt, (delta, full) => {
      // 把累积全文写回响应式字段：Vue 检测到变化就重渲染这一段 markdown
      aiMsg.text = full;
      // 已经收到正文 → 退出"思考中"提示，切回正常打字机动画
      if (full) aiMsg.thinking = false;
      // 每来一批 token 重新渲染 markdown（含 [n] 引用角标），实现打字机效果
      aiMsg.html = mdToHtml(full);
      // html 已非空 → 模板自动从 waitingHtml 切到真实 markdown + 闪烁 caret
      // 等文字渲染进 DOM 后滚到底，保证光标始终在视野内
      nextTick(() => scrollChatToBottom());
    });
    // 流结束：去掉闪烁光标，显示最终内容
    // streaming=false 后模板撤掉光标和"思考中"动画，只留干净的 markdown
    aiMsg.streaming = false;
    // 思考提示必须一并关掉，否则空回答会永远停在"思考中"
    aiMsg.thinking = false;
    // 空回答兜底：推理模型可能把输出预算吃光（finish_reason=length），
    //   此时一个 delta 都没有，气泡会永远停在等待动画上看起来像卡死。
    //   这里明确告诉用户发生了什么，并提示重试，而不是留一个无尽转圈。
    if (!String(aiMsg.text || '').trim()) {
      aiMsg.text = '⚠️ 模型这次没有返回任何内容：推理过程占满了输出长度上限，正文被截断了。请重试一次；若反复出现，请把「参数 → Top-K」调小或联系管理员调大输出上限。';
      aiMsg.html = mdToHtml(aiMsg.text);
      status.ok = false;
    }

    // 这时才等实体/关系那次请求：流式回答通常更慢，等它结束 dataP 基本已经完成
    const data = await dataP;

    // 存下本次回答的引用清单（点 [n] 时按它找原文）
    lastRefs.value = ans.references || [];
    // 同一条引用也挂到消息对象上：从 localStorage 恢复的历史消息仍能点引用
    aiMsg.refs = lastRefs.value;
    // 把本轮 qa_trace 主键挂到消息上：ChatPane 的"看 AI 走过的图"按钮靠它显示，
    // 点击时 emit('trace', m.qaId) 交回本页处理（跳转图谱页）
    aiMsg.qaId = ans.qaId || '';
    // 用最终全文再渲染一次 md：某些收尾标记（如代码块闭合）只有完整文本才能正确解析
    aiMsg.html = mdToHtml(aiMsg.text);

    // 把检索到的实体/关系填到 ref，buildGraph() 会异步渲染右子图
    // 优先用流里的 evidence 帧（过滤后真正进 LLM 的实体/关系，最准确）；
    // 没收到证据帧时才退回 sync 接口（/api/chat）的过滤结果。
    if (!gotEvidence) {
      // 实体是节点来源；没返回就兜底空数组，保证 buildGraph 里 forEach 不报错
      entities.value = data.entities || [];
      // 关系是连线来源；同理兜底空数组
      relationships.value = data.relationships || [];
      // 画右侧子图（内部会 await vis-network，失败只打印 warn 不影响文字回答）
      buildGraph();
    }

    // 算本次问答耗时（毫秒）
    const elapsed = performance.now() - t0;
    // 顶栏转绿：整轮问答成功
    status.ok = true;
    // 状态栏汇总：实体数 / 关系数 / 引用数 / 耗时，让用户对检索效果有个量化概念
    status.text = '回答完成 · 实体 ' + entities.value.length + ' · 关系 ' +
      // 关系条数 + 引用条数，两段字符串直接拼在后面
      relationships.value.length + ' · 引用 ' + lastRefs.value.length +
      // 最后拼耗时，保留 1 位小数并带秒为单位（performance.now 返回毫秒）
      ' · ' + (elapsed / 1000).toFixed(1) + 's';
    // 成功后立刻存档：这条会话的完整内容与元数据写进 localStorage
    saveChat();
  // 任何一步抛错（网络断开、后端 5xx、流中途断掉）都进这里：必须在界面上体现，不能静默
  } catch (err) {
    // 控制台留完整堆栈，方便开发排查（用户看不到）
    console.error(err);
    // 把错误追加到已经流出的回答后面，用户能看到"说到一半失败"的上下文
    // 用 errorText 组装：Key 失效时带管理员指引，普通错误只给一句可读的话
    aiMsg.text += '\n\n（查询失败：' + errorText(err) + '）';
    // 重新渲染 markdown，让错误文字也按段落显示
    aiMsg.html = mdToHtml(aiMsg.text);
    // 关掉 streaming：否则光标会一直闪，看起来像还在生成
    aiMsg.streaming = false;
    // 失败同样要关掉思考提示，否则气泡永远显示"模型正在深入思考"
    aiMsg.thinking = false;
    // 顶栏转红：这次问答失败
    status.ok = false;
    // 状态栏只放一句短提示，详细信息在气泡里
    status.text = '查询失败: ' + (err.message || err);
    // 失败内容也要存：用户刷新后仍能看到这次失败记录与已生成的部分答案
    saveChat();
  // finally 无论成功失败都会执行，用来做"兜底收尾"
  } finally {
    // 停掉等待计时器（否则页面切走后仍每秒 +1）
    if (waitTimer) { clearInterval(waitTimer); waitTimer = null; }
    // 无论如何都解除 loading：否则 streamRag 抛错时（buildGraph 未被调用）
    // loading 会永远停在 true，输入框被 :disabled="loading" 永久锁死。
    loading.value = false;
    // 最后再滚一次到底：错误提示是后插入的，要保证它在视野内
    nextTick(() => scrollChatToBottom());
  }
}

// 聊天容器滚到底（仅在用户处于"底部附近"时）
// 行业实践（ChatGPT / Claude）：
//   - 用户当前在底部（或离底部 < 80px）→ 自动滚到底（用户想看新消息）
//   - 用户向上滚动看历史 → 不要拉回（让用户继续看历史）
//   - 用滚动容器 dataset.stickToBottom 跟踪用户是否在底部
//     默认 '1'（粘底）；用户滚上去 → '0'；滚回到底 → '1'
// force=true：强制滚到底并重置粘底标记（用于切换/加载会话时，
//   避免沿用上一个会话"用户滚上去了"的旧状态，导致新会话开头不对齐底部）。
function scrollChatToBottom(force) {
  // ChatPane expose 的 scrollEl 即滚动容器 DOM（ref 自动 unwrap，无需 .value）
  const el = chatPaneRef.value?.scrollEl;
  // 聊天区可能还没挂载（v-if 分支未渲染），拿不到容器就直接放弃，避免空指针
  if (!el) return;
  // force=true（切会话/加载历史）时先把标记重置成"粘底"，不受上一个会话的滚动位置影响
  if (force) el.dataset.stickToBottom = '1';
  // 检查"是否粘底"标记：用户主动向上滚后我们设过 '0'，要尊重用户
  if (el.dataset.stickToBottom === '0') return;
  // 直接改 scrollTop 到 scrollHeight：一次性跳到底部，不做平滑动画（流式时每帧都调用，动画反而更卡）
  el.scrollTop = el.scrollHeight;
}
// 监听用户手动滚动：向上滚动时停止"粘底"，用户滚回底部后恢复
function onChatScroll(ev) {
  // 滚动事件的 target 就是滚动容器本身
  const el = ev.target;
  // 防呆：事件目标不存在直接忽略
  if (!el) return;
  // 判断是否在"底部附近"：总高度 - 已滚动 - 可视高度 < 80px 视为贴底
  const nearBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 80;
  // 写回标记：贴底恢复自动滚动，否则让 scrollChatToBottom 停止拉拽
  el.dataset.stickToBottom = nearBottom ? '1' : '0';
}
// 点击聊天内容：识别引用的 [n] 并打开
// 用事件委托而非给每个 .cite 单绑 listener：流式 markdown 频繁重建 DOM，委托更省
function onChatClick(ev) {
  // 从最内层被点的元素开始，逐级往上找引用角标
  let t = ev.target;
  // 从点击点向上最多找 4 层祖先，避免多层嵌套时漏掉引用角标
  for (let i = 0; t && i < 4; i++, t = t.parentElement) {
    // 该层是否带 cite 类（引用角标）；classList 可能不存在（SVG/文本节点）所以要判断
    if (t.classList && t.classList.contains('cite')) {
      // 取角标上记录的引用编号
      const n = t.getAttribute('data-ref');
      // 有编号才算有效引用
      if (n) {
        // 阻止默认行为（如链接跳转），改走 openRef
        // 默认行为可能是 <a> 跳转，这里必须拦掉，统一交给 openRef 决定打开哪个文件
        ev.preventDefault();
        // 按编号打开对应原文（内部会校验引用是否还存在）
        openRef(n);
      }
      // 命中引用就结束遍历：一次点击只处理一个引用
      return;
    }
  }
}

/* ============================================================
 * 子图构建（vis-network）
 * ------------------------------------------------------------
 * 节点来源：entities 数组（数组里每项都是 LightRAG 给的一个 entity 对象）；
 * 关系来源：relationships 数组（src/tgt 是 entity_name）。
 * 由于 src/tgt 可能指向 entities 外的其他节点（例如其他片段的关系），
 * buildGraph 内会把"关系里出现但不在 entity 里的"也补成节点（标记为 "(其他)"）。
 * ============================================================ */
// buildGraph —— 用 entities + relationships 渲染到 vis-network
async function buildGraph() {
  // 1) 确保 vis-network 可用（本地依赖，与 GraphView 共用同一份）
  let visLib;
  // 加载 vis-network 可能失败（打包产物缺失/浏览器不兼容），必须兜住，否则整页白屏
  try {
    // 动态等待可视化库就绪（打包版里其实已同步可用，这里仍统一走 await 接口）
    visLib = await ensureVis();
  // 库加载失败：这里不能抛，否则会中断 runQuery 后续的存档与状态更新
  } catch (err) {
    // 只在控制台提示，文字回答照样能用
    console.warn('[QueryView] vis-network 加载失败', err);
    // 直接放弃画图，保留已有的文字回答
    return;
  }
  // visLib 拿到的就是 vis-network 的模块对象（含 DataSet / Network 两个构造器）
  const vis = visLib;
  // 本次要画的实体数组；ref 可能为空的兜底，防止下面 forEach 直接报错
  const ents = entities.value || [];
  // 本次要画的关系数组；同样兜底空数组
  const rels = relationships.value || [];
  // 用 Map 存节点：key 是实体名，天然去重（同名实体只留一个节点）
  const nodeMap = new Map();
  // 用 Set 收集出现过的实体类型：后面要拿它做图例和配色
  const typeSet = new Set();
  // 先把所有实体转成节点
  ents.forEach(e => {
    // 没有实体名的脏数据直接跳过，否则会出现空标签节点
    if (!e.entity_name) return;
    // 实体类型缺省归到"其他"，保证每个节点都有分组（图例/配色都按 group 走）
    const t = e.entity_type || '其他';
    // 把类型登记到集合里，稍后转成图例条目
    typeSet.add(t);
    // 写入节点表：id/label 用实体名，group 决定颜色与图例归属
    nodeMap.set(e.entity_name, {
      // vis-network 要求每个节点有唯一 id；这里直接用实体名，便于按名字反查
      id: e.entity_name, label: e.entity_name, group: t,
      // raw 是挂给业务用的原始信息，点节点时详情面板从这里取
      raw: {
        // 名字、类型、描述：详情面板上半部分展示的内容
        name: e.entity_name, type: t, desc: e.description || '',
        // 后端用 <SEP> 拼接多个 source_id / file_path，这里拆成数组备用
        srcIds: splitSep(e.source_id), fps: splitSep(e.file_path)
      }
    });
  });
  // 再把关系两端出现、但实体列表里没有的名字补成节点
  rels.forEach(r => {
    // 一条关系有两个端点：起点 src_id 和终点 tgt_id，两边都要检查
    ['src_id', 'tgt_id'].forEach(k => {
      // 取出这个端点的名字；为空说明数据不全，跳过
      const nm = r[k]; if (!nm) return;
      // 只在节点表里没有时才补，已有就什么都不做（不能覆盖真实实体的类型和描述）
      if (!nodeMap.has(nm)) {
        // 补出来的节点统一归到"(其他)"这一组，用户一眼能看出它不是检索命中的实体
        typeSet.add('(其他)');
        // 补节点：没有描述和原文信息，srcIds/fps 给空数组，详情面板才能安全遍历
        nodeMap.set(nm, { id: nm, label: nm, group: '(其他)',
          // 补出来的节点没有业务信息：描述留空、原文定位给空数组
          raw: { name: nm, type: '', desc: '', srcIds: [], fps: [] } });
      }
    });
  });

  // 把关系转成 vis-network 的边：每条关系一条线
  const edges = rels.map((r, idx) => ({
    // 边 id 用序号拼出来：关系本身没有唯一 id，序号在同一张图里是唯一的
    id: 'e' + idx, from: r.src_id, to: r.tgt_id,
    // title 是鼠标悬停的原生 tooltip：优先显示关系描述，没有就显示关键词
    title: r.description || r.keywords || '',
    // label 是画在连线上的文字：默认隐藏，打开开关后显示关系关键词（太长截断）
    label: showRel.value ? relLabel(r.keywords) : '',
    // raw 存原始字段，点连线时详情面板显示"起点 → 终点 + 描述 + 原文"
    raw: { descr: r.description || '', src: r.source_id || '',
      // 文件路径与关键词：点连线时用来展示"依据出处"和简短标签
      fp: r.file_path || '', kw: r.keywords || '',
      // 起点/终点名字：详情面板标题要拼成"A → B"
      s: r.src_id, t: r.tgt_id }
  // map 收尾：最终得到与 relationships 一一对应的边数组
  }));

  // Set 转数组：图例组件和模板都按数组遍历
  const techTypes = Array.from(typeSet);
  // 写进响应式 typeList：左侧图例立刻按新类型重新渲染
  typeList.value = techTypes;
  // 已勾选的只在本次 type 集合里保留；空了就全选
  // 只保留本次仍然存在的类型：上一次勾的"物理"这次没有节点了，不该继续占着勾选态
  const next = selectedTypes.value.filter(t => techTypes.includes(t));
  // 一个都没剩下（首次画图 / 类型全变了）就默认全选，否则用户会看到一张空图
  if (!next.length) selectedTypes.value = techTypes.slice();
  // 还有交集就沿用过滤后的结果，尊重用户之前的筛选
  else selectedTypes.value = next;

  // 颜色映射（与 GraphView 共用 colorFor，保证颜色一致）
  // techGroups 给 vis-network 用：它按节点 group 自动上色
  const techGroups = {};
  // colors 给图例组件用：类型名 → 色值
  const colors = {};
  // 逐个类型算一次颜色
  techTypes.forEach((t) => {
    // 同一类型永远得到同一个颜色（colorFor 内部按名字做哈希）
    const c = colorFor(t);
    // 写成 vis-network 的 group 配置结构
    techGroups[t] = { color: c };
    // 同时存一份给图例
    colors[t] = c;
  });
  // 写进响应式 typeColors，图例圆点颜色随之更新
  typeColors.value = colors;

  // 本次真正要显示的节点 id 集合：先按图例勾选过滤
  const visibleIds = new Set();
  // 遍历全部节点，只把 group 被勾选的节点加进可见集合
  nodeMap.forEach(n => { if (selectedTypes.value.includes(n.group)) visibleIds.add(n.id); });
  // 节点数组按可见集合过滤
  const visNodes = Array.from(nodeMap.values()).filter(n => visibleIds.has(n.id));
  // 边也必须两端都可见才画，否则会出现指向隐藏节点的悬空线
  const visEdges = edges.filter(e => visibleIds.has(e.from) && visibleIds.has(e.to));

  // 统计每个节点的度数（连了几条线），用来决定节点大小
  const deg = {};
  // 遍历每条边，给两端节点各加 1
  visEdges.forEach(e => { deg[e.from] = (deg[e.from] || 0) + 1; deg[e.t] = (deg[e.t] || 0) + 1; });
  // 取最大度数当分母；没有边时兜底成 1，避免除以 0
  const maxDeg = Math.max(1, ...Object.values(deg));
  // 节点直径范围：最小的 9px、最大的 36px（视觉上既有层次又不会糊成一片）
  const minSize = 9, maxSize = 36;
  // 按度数给每个节点算尺寸和字号
  const sizedNodes = visNodes.map(n => {
    // 该节点的度数，孤立点为 0
    const d = deg[n.id] || 0;
    // 开平方压一下差距：真实度数可能差几十倍，直接线性映射会让大节点撑爆画布
    const ratio = Math.sqrt(d / maxDeg);
    // 复制节点对象（不能直接改原对象，否则 nodeMap 里的数据被污染）
    return Object.assign({}, n, {
      // 尺寸在 min~max 之间按 ratio 线性插值
      size: minSize + ratio * (maxSize - minSize),
      // 字号 10~16，最多 16 避免大节点上的文字过大；字体统一用微软雅黑
      font: { size: Math.min(16, 10 + Math.round(ratio * 8)), face: 'Microsoft YaHei' }
    });
  });

  // 真正画图：vis.DataSet（每次重建，让物理引擎做一次完整 stabilization 布局）
  // 重建 DataSet 而不是复用：本轮节点/边集合可能整体换了，增量对比反而更复杂
  nodesDS = new vis.DataSet(sizedNodes);
  // 边数据集同样重建，保证 id 序号与本次 edges 对应
  edgesDS = new vis.DataSet(visEdges);

  // 画布容器：模板里右侧子图的那个 div，id 固定 qnet
  const container = document.getElementById('qnet');
  // 同 GraphView 的物理引擎参数
  const options = {
    // 分组配置：vis-network 按节点 group 自动套颜色
    groups: techGroups,
    // 节点的全局默认样式
    nodes: {
      // 圆点形状：比方块更柔和，适合知识图谱
      shape: 'dot',
      // 尺寸缩放区间，与上面算好的 size 对应
      scaling: { min: 9, max: 36, label: { enabled: false } },
      // 标签深灰、微软雅黑，保证中文清晰
      font: { color: '#1f2d3d', face: 'Microsoft YaHei' },
      // 去掉描边和阴影，图谱密的时候更干净
      borderWidth: 0,
      // 阴影关闭：大量节点时阴影渲染很吃性能
      shadow: { enabled: false }
    },
    // 连线的默认样式
    edges: {
      // 常态浅灰、悬停/选中变蓝，透明度 0.7 让密集区域不至于糊死
      color: { color: '#94a3b8', highlight: '#1f6feb', hover: '#1f6feb', opacity: 0.7 },
      // 线宽 1.0，悬停 1.6、选中 1.4，靠加粗表达交互反馈
      width: 1.0, hoverWidth: 1.6, selectionWidth: 1.4,
      // 曲线连接：圆滑的弧线比直线更容易区分多条平行关系
      smooth: { enabled: true, type: 'continuous', roundness: 0.4 },
      // 关系是有向的，箭头指向目标
      arrows: 'to',
      // 关系文字：隐藏时字号归零（渲染层彻底不画），显示时套用与 GraphView 一致的样式
      font: showRel.value ? { ...EDGE_FONT } : { ...EDGE_FONT, size: 0, strokeWidth: 0, background: 'rgba(0,0,0,0)' }
    },
    // 物理引擎：让节点自动散开，形成好看又不重叠的布局
    physics: {
      // 开启物理模拟
      enabled: true,
      // 用 barnesHut：适合上百节点的近似斥力算法，速度快
      solver: 'barnesHut',
      // barnesHut 的具体参数
      barnesHut: {
        // 负值=节点互相排斥，绝对值越大散得越开
        gravitationalConstant: -2400, centralGravity: 0.3,
        // 弹簧自然长度与刚度：决定相连节点的距离手感
        springLength: 110, springConstant: 0.04, damping: 0.5,
        // 防重叠系数，避免节点叠在一起
        avoidOverlap: 0.5
      },
      // 初始化布局阶段：跑 600 次迭代再停，fit 让画布自动缩放到刚好放下全图
      stabilization: { enabled: true, iterations: 600, fit: true,
        // 每 50ms 刷新一次画面，纯视觉参数
        updateInterval: 50, onlyDynamicEdges: false }
    },
    // improvedLayout 用四叉树优化初始布局；固定随机种子让同一份数据布局稳定可复现
    layout: { improvedLayout: true, randomSeed: 2 },
    // 交互开关：悬停高亮、提示延迟 150ms、右下角缩放按钮；键盘/拖节点关掉防误操作，拖拽画布和缩放保留
    interaction: { hover: true, tooltipDelay: 150, navigationButtons: true, keyboard: false,
      // 禁止拖单个节点（会把布局拖乱），允许拖画布和滚轮缩放
      dragNodes: false, dragView: true, zoomView: true }
  // options 配置到此结束，下面把它交给 new vis.Network
  };
  // 每次都销毁旧 Network 重建，确保 stabilization 正常运行（避免白屏）
  // 旧实例不销毁的话，同一个容器上会叠两个画布，表现为"图闪一下然后空白"
  if (net) { try { net.destroy(); } catch (e) {} net = null; }
  // 销毁后必然为空，这里相当于"总是新建"，也说明上面的 destroy 是必经步骤
  if (!net) {
    // 传 DataSet 而不是数组：后续可以用 DataSet.update 做增量更新，不用整图重建
    net = new vis.Network(container, { nodes: nodesDS, edges: edgesDS }, options);
    // 单击画布：交给 onGraphPick 区分"点节点/点连线/点空白"
    net.on('click', p => onGraphPick(p));
    // 双击节点：以该节点为中心放大一点，方便看它的邻居
    net.on('doubleClick', p => {
      // 只有双击在节点上才处理；双击空白不做事
      if (p.nodes.length) net.focus(p.nodes[0], { scale: 1.1 });
    });
  }

  // 把每个节点的 group 颜色写到 DataSet，保证填充色稳定
  // 收集批量更新项：DataSet.update 支持一次传数组，比逐个更新少触发很多次重绘
  const colorUpd = [];
  // 逐个节点生成颜色更新项
  for (const n of sizedNodes) {
    // 节点分组，缺省"其他"
    const t = n.group || '其他';
    // 取分组颜色，取不到就用中性灰兜底
    const c = (techGroups[t] && techGroups[t].color) || '#94a3b8';
    // 一条更新项：背景色=分组色，边框同色，选中时边框变蓝提示
    colorUpd.push({
      // 指定要更新哪个节点
      id: n.id,
      // vis-network 的节点颜色结构：常态/高亮分别配置
      color: { background: c, border: c, highlight: { background: c, border: '#1f6feb' } }
    });
  }
  // 一次性提交颜色更新，DataSet 会合并通知、只重绘一次
  nodesDS.update(colorUpd);

  // 布局完成后切到极慢模式
  // once = 只监听一次：稳定事件触发后就解绑，避免反复改参数
  net.once('stabilizationIterationsDone', () => {
    // 等待期间用户可能切了会话/销毁了实例，这里再确认一次 net 还在
    if (!net) return;
    // 把物理参数调成"几乎静止"：斥力小、弹簧长、阻尼大，节点会缓慢漂移而不会乱跳
    net.setOptions({
      // 只覆盖 physics，其他配置（颜色/交互）保持不变
      physics: {
        // 保持开启：完全关闭的话窗口尺寸变化后节点不再自我调整
        enabled: true,
        // 仍用 barnesHut，参数换成温和版
        solver: 'barnesHut',
        // 温和参数：-400 的斥力、0.005 的中心引力、240 的弹簧长度、0.92 的高阻尼
        barnesHut: {
          // 温和版参数：弱斥力 + 极弱中心引力，节点几乎停在原地
          gravitationalConstant: -400, centralGravity: 0.005,
          // 弹簧拉长到 240、刚度降到 0.005、阻尼升到 0.92：连接关系松弛但不会乱晃
          springLength: 240, springConstant: 0.005, damping: 0.92,
          // 防重叠加强，节点不会挤成一团
          avoidOverlap: 0.8
        },
        // 关掉二次稳定计算：已经排好版了，不需要再跑 600 次迭代（否则画面会突然重排）
        stabilization: { enabled: false }
      }
    });
  });

  // 重置选中详情
  // 换了一张图，右侧详情面板里的旧节点信息就该清掉，否则显示的是上一轮的属性
  Object.assign(sel, { visible: false, kind: '', title: '', type: '', descr: '',
    // 属性、原文定位、原文片段一起清空，详情面板回到"未选中"状态
    props: {}, extraProps: [], srcIds: [], fps: [], segs: [] });
  // 画图完成才解除 loading：runQuery 里虽然 finally 也复位，这里保证"图出来前仍是加载中"
  loading.value = false;
}

// 类型筛选：和 GraphView 一样的实现
// 点击图例开关某个实体类型的显隐
function toggleType(t) {
  // 先看这个类型当前是否在勾选列表里：下标 >=0 表示已勾选
  const i = selectedTypes.value.indexOf(t);
  // 已勾选 → 取消勾选（隐藏该类节点）
  // splice 原地删除能触发 Vue 的数组变更拦截，图例和过滤逻辑立即同步
  if (i >= 0) selectedTypes.value.splice(i, 1);
  // 未勾选 → 勾选（显示该类节点）
  // push 同理，是 Vue 3 能监听到的数组变更方法
  else selectedTypes.value.push(t);
  // 勾选状态变了，立刻让画布上的节点/边跟着显隐
  applyTypeFilter();
}
// 全选所有类型
function selectAllTypes() { selectedTypes.value = typeList.value.slice(); applyTypeFilter(); }
// 取消所有类型
function selectNoneTypes() { selectedTypes.value = []; applyTypeFilter(); }
// 按已选类型刷新节点/边可见性
function applyTypeFilter() {
  // 图还没建好（首次进入/渲染中）时无图可筛
  if (!nodesDS || !edgesDS) return;
  // 把勾选数组转成 Set：后面每个节点都要判断"类型在不在勾选里"，Set 查表是 O(1)
  const visSet = new Set(selectedTypes.value);
  // 收集需要改 hidden 的节点，最后一次性提交
  const nodeUpd = [];
  // 遍历 DataSet 找"可见性将要变化"的节点，只 update 差异项，减少重绘
  nodesDS.forEach(n => {
    // 该节点所属类型是否被勾选
    const visible = visSet.has(n.group);
    // 只在"当前 hidden 状态"与"目标可见性"不一致时才更新，避免无意义的整图重绘
    if ((n.hidden || false) !== !visible) {
      // hidden 是 vis-network 的原生字段：true 表示不画这个节点，但仍保留在数据集里
      nodeUpd.push({ id: n.id, hidden: !visible });
    }
  });
  // 有差异才提交批量更新（空数组也会触发通知，所以先判断）
  if (nodeUpd.length) nodesDS.update(nodeUpd);
  // 再算一遍"当前真正可见"的节点 id，用来决定边的显隐
  const visibleNodes = new Set();
  // 遍历数据集里没被隐藏的节点
  nodesDS.forEach(n => { if (!n.hidden) visibleNodes.add(n.id); });
  // 收集需要改 hidden 的边
  const edgeUpd = [];
  // 边可见性 = 两端节点都可见；否则悬空边会指向被隐藏的节点
  edgesDS.forEach(e => {
    // 两端都在可见集合里，这条线才该显示
    const visible = visibleNodes.has(e.from) && visibleNodes.has(e.to);
    // 同样只在状态变化时更新，减少重绘
    if ((e.hidden || false) !== !visible) {
      // 隐藏悬空边，避免出现"连到一个看不见的点"的怪线
      edgeUpd.push({ id: e.id, hidden: !visible });
    }
  });
  // 批量提交边的显隐
  if (edgeUpd.length) edgesDS.update(edgeUpd);
}
// 适应视图：居中 + 缩放到合适大小
function fitView() { if (net) net.fit({ animation: { duration: 400 } }); }

/* ============================================================
 * 关系名称显示开关（与 GraphView 的行为保持一致）
 * ============================================================ */
/**
 * relLabel —— 把关系关键词压成一行短标签。
 * 超过 14 字截断加省略号，否则长文本会糊住整条连线。
 */
function relLabel(kw) {
  // 统一转字符串并去掉首尾空白；空值返回空串（vis 就不会画标签）
  const s = String(kw || '').trim();
  if (!s) return '';
  return s.length > 14 ? s.slice(0, 14) + '…' : s;
}

/**
 * toggleRel —— 切换"显示 / 隐藏关系名称"。
 * 数据层（边 label）与渲染层（edges.font.size）同时改，避免某些 vis 版本缓存标签。
 */
function toggleRel() {
  // 先翻状态：true=显示，false=隐藏
  showRel.value = !showRel.value;
  // 图还没画好：只记住状态，下次建图时会带上正确的 label
  if (!edgesDS || !net) return;
  // 冻结物理引擎：这个按钮不该引起任何节点位移（与 GraphView 同样的处理）
  try { net.setOptions({ physics: { enabled: false } }); } catch (e) {}
  // 1) 数据层：逐条改写边标签，批量提交只触发一次重绘
  edgesDS.update(edgesDS.get().map(e => ({
    id: e.id,
    // 打开时用建图时存下的关键词；关闭时置空
    label: showRel.value ? relLabel(e.raw && e.raw.kw) : ''
  })));
  // 2) 渲染层：隐藏时把字号/描边/背景归零，彻底不画文字
  net.setOptions({
    edges: {
      font: showRel.value
        ? { ...EDGE_FONT }
        : { ...EDGE_FONT, size: 0, strokeWidth: 0, background: 'rgba(0,0,0,0)' }
    }
  });
  // 3) 立即重绘，字号变化马上生效
  net.redraw();
}

/* ============================================================
 * 分栏拖拽与全屏对话
 * ============================================================ */
// 拖动节流句柄：每帧最多让画布重算一次尺寸
let splitRaf = 0;

/**
 * onSplitResize —— el-splitter 拖动过程中触发。
 * 右栏宽度一直在变，vis 画布需要跟着 setSize，否则会留白或拉伸。
 */
function onSplitResize() {
  if (splitRaf) return;
  splitRaf = requestAnimationFrame(() => {
    splitRaf = 0;
    if (net) { try { net.setSize('100%', '100%'); } catch (e) {} }
  });
}

/**
 * onSplitResizeEnd —— 松手后对齐一次画布尺寸，避免停在中间状态。
 */
function onSplitResizeEnd() {
  if (net) { try { net.setSize('100%', '100%'); } catch (e) {} }
}

/**
 * syncNetSize —— 布局切换后让 vis 画布按新容器尺寸重算并重绘。
 * 只 setSize 不 redraw 会留下空白画布，所以两步一起做。
 */
function syncNetSize() {
  // 等 DOM 更新完
  nextTick(() => {
    // 再等一帧：display:none → visible 切回时容器尺寸要下一帧才稳定
    requestAnimationFrame(() => {
      if (!net) return;
      try {
        net.setSize('100%', '100%');
        net.redraw();
      } catch (e) {}
    });
  });
}

/**
 * toggleMax —— 全屏指定栏 / 恢复分栏。
 * pane='chat' 时对话占满整行，'sub' 时子图占满整行；再点同一按钮恢复。
 * 隐藏的那一栏只 display:none，DOM 保留，vis 画布实例不会丢。
 */
function toggleMax(pane) {
  // 点同一个按钮 = 恢复；点另一栏 = 切到那一栏全屏
  maximizedPane.value = maximizedPane.value === pane ? null : pane;
  // 用户手动切换后，自动全屏标记失效，避免切模式时误恢复
  autoFullscreen = false;
  // 布局变了，同步画布尺寸
  syncNetSize();
}

/**
 * 不含图谱的模式（纯原文 / AI 直答）自动全屏对话：
 * 这两种模式不产出实体/关系，右侧子图没有意义，把空间让给对话。
 * 切回含图谱的模式时，只撤销"自动全屏"，不影响用户手动全屏。
 */
watch(mode, (v) => {
  // 当前模式不用图谱
  if (!usesGraph(v)) {
    // 已经是全屏就不重复处理
    if (maximizedPane.value !== 'chat') {
      maximizedPane.value = 'chat';
      autoFullscreen = true;
      syncNetSize();
    }
    return;
  }
  // 切回含图谱的模式：如果之前是自动全屏，恢复分栏
  if (autoFullscreen) {
    if (maximizedPane.value === 'chat') maximizedPane.value = null;
    autoFullscreen = false;
    syncNetSize();
  }
}, { immediate: true });

// 子图点击：节点 → 居中 focus + 显示详情 + 异步拉属性；边 → 显示关系详情；空白 → 收起
async function onGraphPick(params) {
  // 点了节点或连线就暂停物理引擎：否则刚聚焦过去，节点又会被力导向拉走
  if (net && (params.nodes.length || params.edges.length)) {
    // 只覆盖 physics，其他设置不变；重新画图时会再打开
    net.setOptions({ physics: { enabled: false } });
  }
  // 分支一：点到的是节点
  if (params.nodes.length) {
    // 从 DataSet 取节点完整数据（params 里只有 id）
    const n = nodesDS.get(params.nodes[0]);
    // 取不到（数据刚被替换）就直接放弃，避免后面读 raw 报错
    if (!n) return;
    // raw 是建图时挂上的业务数据（名字/类型/描述/原文定位）
    const r = n.raw || {};
    // 节点 id 后面 focus 要用
    const id = n.id;
    // 原文定位：source_id 列表 + 文件路径列表，取不到就给空数组
    const srcIds = r.srcIds || [], fps = r.fps || [];
    // 一次性写入详情面板状态：visible 打开抽屉，kind 决定显示"节点"还是"关系"版式
    Object.assign(sel, { visible: true, kind: 'node', title: r.name || '', type: r.type || '',
      // 描述里的 <SEP> 是后端多段落分隔符，显示前换成中文分号
      descr: (r.desc || '').replace(/<SEP>/g, '；'),
      // 属性表先清空，等 loadNodeAttrs 异步拉回来再填；segs 也先清空
      props: {}, extraProps: [], srcIds, fps, segs: [] });
    // 有描述才默认展开描述段，没描述就收起来，省得留一块空白
    descrOpen.value = !!sel.descr;
    // 按 source_id + file_path 并发取原文片段，填进详情面板（await 是因为要等网络）
    sel.segs = await populateSegs(srcIds, fps, ws.value);
    // 异步去 Neo4j 拉节点的 properties
    // 不 await：属性表可以慢一点回来，用户先看到名字和描述
    loadNodeAttrs(r.name);
    // 把视图移到这个节点上，让用户看清它周围的邻居
    try {
      // scale 1.0 保持原始缩放，locked:false 允许用户之后继续拖拽
      net.focus(id, { scale: 1.0, locked: false,
        // 500ms 缓动，视觉上平滑不突兀
        animation: { duration: 500, easingFunction: 'easeInOutQuad' } });
    // focus 在实例已销毁时会抛错（用户快速切图），忽略即可
    } catch (e) {}
  // 分支二：点到的是连线
  } else if (params.edges.length) {
    // 从边数据集取出完整数据
    const e = edgesDS.get(params.edges[0]);
    // 数据不存在（刚换过图）就退出
    if (!e) return;
    // raw 里有起点/终点/描述/关键词/原文定位
    const r = e.raw || {};
    // 关系两端的原文定位同样是 <SEP> 拼接，先拆成数组；没有就给空数组
    const srcIds = r.src ? splitSep(r.src) : [], fps = r.fp ? splitSep(r.fp) : [];
    // 写入详情面板：kind=rel 让模板显示"关系"版式（标题是 A → B）
    Object.assign(sel, {
      // 打开面板并标记 kind=rel：模板据此显示"关系"版式（没有属性表）
      visible: true, kind: 'rel',
      // 标题拼成"起点 → 终点"，一眼看出这条关系连的是谁
      title: (r.s || '') + ' → ' + (r.t || ''),
      // 类型位置显示关键词，没关键词就写"关系"；描述同样把 <SEP> 换成中文分号
      type: r.kw || '关系', descr: (r.descr || '').replace(/<SEP>/g, '；'),
      // 属性表对关系没有意义，给空对象；原文定位交给下面 populateSegs
      props: {}, extraProps: [], srcIds, fps, segs: []
    });
    // 有描述就展开描述段
    descrOpen.value = !!sel.descr;
    // 取这条关系对应的原文片段并填进面板
    sel.segs = await populateSegs(srcIds, fps, ws.value);
  // 分支三：点到了空白处
  } else {
    // 收起详情面板并清空内容，相当于"取消选中"
    Object.assign(sel, { visible: false, kind: '', title: '', type: '', descr: '',
      // 属性、原文定位、原文片段一起清空，详情面板回到"未选中"状态
      props: {}, extraProps: [], srcIds: [], fps: [], segs: [] });
    // 顺便把视图位置重设一次：有些版本的 vis-network 在取消选中后不会自动重绘
    if (net && net.getViewPosition) {
      // getViewPosition/getScale/moveTo 在销毁过程中可能抛错，包 try
      try {
        // 当前视图中心坐标
        const p = net.getViewPosition();
        // 当前缩放比例
        const sc = net.getScale();
        // 以相同的位置和比例"原地移动"一次，触发一次重绘（animation:false 不产生动画）
        net.moveTo({ position: p, scale: sc, animation: false });
      // 实例已销毁时会抛错，吞掉即可（取消选中本身已经生效）
      } catch (e) {}
    }
  }
}

// loadNodeAttrs —— 节点点击时通过后端 api 拉它的 properties（不再直连 Neo4j）
async function loadNodeAttrs(name) {
  // 没有节点名就查不到属性，直接返回
  if (!name) return;
  // 走 HTTP 接口取属性，网络/后端异常都要吞掉，不能让一次点击把页面打挂
  try {
    // api.node 按 ws + 节点名查这个节点的完整属性
    const result = await api.node(ws.value, name);
    // 后端没返回或没有 props 字段：说明这个节点没有额外属性，保持空表即可
    if (!result || !result.props) return;
    // 取出属性对象
    const props = result.props;
    // 写入详情面板：props 给主属性表，extractExtraProps 把其余杂项单独列出来
    Object.assign(sel, {
      // 主属性表：直接用后端返回的 props 对象渲染中文键值表
      props,
      // 过滤掉 name/type/description 这些已经在标题区展示过的字段，避免重复
      extraProps: extractExtraProps(props)
    });
  // 单次取值失败只影响属性表，保持空白即可，不能影响用户继续操作图谱
  } catch (err) {}
}

/* ============================================================
 * 生命周期
 * ============================================================ */
onMounted(() => {
  // 挂载时先把图和数据集引用清空：页面组件可能被复用，不能沿用上一次的实例
  net = null; nodesDS = null; edgesDS = null;
  // 浏览器标签页标题（用户侧可见）
  document.title = '智能问答';
  // EasyGraph：按 URL 解析默认主题 + 图谱（首页进入=第一个主题总图；主题进入=该主题总图；子主题进入=该主题该子图）
  //   它会把 ws.value 设好，后面的 restoreChat 按 ws 拉对应会话
  initTopicGraphSelection().then(() => {
    // 必须等主题/图谱解析完（ws 已确定）再恢复会话，否则会用默认 ws 读错会话
    restoreChat();
  });
  // 注册 beforeunload：刷新/关闭前自动存档
  // 定义成一个具名引用，卸载时才能把同一个函数从监听里移除
  _onUnload = () => { if (messages.value.length || entities.value.length) saveCurrentConv(); };
  // 绑定浏览器"即将离开页面"事件：刷新/关标签页前把当前对话写进 localStorage
  window.addEventListener('beforeunload', _onUnload);

  /*
   * 接收 ?expandHistory=1 自动展开左侧历史抽屉
   *   - 首页"会话"统计按钮跳进来触发
   *   - 历史会话列表点"打开"也会带这个参数（用户最新要求"打开后左侧窗口显示历史会话列表"）
   */
  // URLSearchParams 在极端环境下可能抛错（老浏览器/被改写），整段包 try 不影响页面其他初始化
  try {
    // hash 路由的参数在 # 后面，所以先取 search，没有再从 hash 的 ? 之后截取
    const usp = new URLSearchParams(window.location.search || window.location.hash.split('?')[1] || '');
    // 带了这个参数就把左侧历史抽屉默认展开
    if (usp.get('expandHistory')) {
      // 改成 true 触发抽屉显示
      showHistory.value = true;
    }
  // 解析 URL 失败也不影响页面使用，直接忽略这个可选参数
  } catch (_) {}
});

// 组件卸载钩子：离开这个页面时做最后一次存档并把所有外部资源拆掉
onBeforeUnmount(() => {
  // 组件卸载前也要存一次 + 清理监听和 vis-network
  // 用户点别的页面时可能还没来得及触发 beforeunload，这里补存一次防止丢对话
  if (messages.value.length || entities.value.length) saveCurrentConv();
  // 移除全局事件监听：不移除的话 window 上会一直挂着已销毁组件的闭包（内存泄漏）
  if (_onUnload) window.removeEventListener('beforeunload', _onUnload);
  // 清掉气泡的延时定时器，避免组件销毁后回调仍然去改 hover 状态
  if (_hoverTimer) { clearTimeout(_hoverTimer); _hoverTimer = null; }
  // 销毁 vis-network 实例，释放画布与事件监听；不销毁会导致画布内存与 rAF 循环残留
  if (net) { try { net.destroy(); } catch (e) {} }
});

// URL ?ws= 变化 → 切 workspace（保存老的 + 加载新 workspace 的会话）
watch(() => route.query.ws, (v) => {
  // 参数为空或与当前一致就不用处理（避免自己改 URL 又触发一轮）
  if (v && v !== ws.value) {
    // 切走前先存档当前会话，否则这一轮问答只存在内存里
    if (messages.value.length || entities.value.length) saveCurrentConv();
    // 切换到新的 workspace（ref 变化会触发下面那个 watch，但这里先同步设置以便立刻按新 key 读数据）
    ws.value = v;
    // 会话列表是按 ws 分 key 存的，必须重新读一遍
    conversations.value = loadConvList();
    // 再恢复这个 ws 下"上次活跃"的会话
    restoreCurrent();
  }
});
// ws 内部变化（用户选下拉时触发） → 也走同样流程
watch(ws, (v, ov) => {
  // 空值或没真正变化就跳过（防止重复加载）
  if (!v || v === ov) return;
  // 旧 ws 的对话先存档，避免切主题后找不回来
  if (messages.value.length || entities.value.length) saveCurrentConv();
  // 按新 ws 重新读会话列表
  conversations.value = loadConvList();
  // 恢复新 ws 下的当前会话（没有就显示空白新对话）
  restoreCurrent();
});

/*
 * URL ?conversationId=xxx 处理（用户最新要求"打开历史会话后左侧会话列表显示"）
 *   - 入口：如果 URL 带 conversationId，且匹配上 localStorage 的某条历史 → loadConv(id)
 *   - 监听：URL 上 conversationId 变化（如手动跳历史页回来）也走同样流程
 */
watch(() => route.query.conversationId, (id) => {
  // URL 没带会话 id（普通进入页面）就什么都不做
  if (!id) return;
  // 等会话列表就绪（conversations 是 onMounted 期间 loadConvList 填充的）
  // 直接用 loadConv 加载（若会话数据不在 localStorage 会自己报警）
  // immediate:true 保证首屏带参数进来时也会执行；String 包一层是因为 query 值可能被解析成数组
  loadConv(String(id));
// immediate：watch 创建时立刻执行一次，处理"带着 ?conversationId 直接打开页面"的场景
}, { immediate: true });
</script>

<style scoped>
/* ============================================================
 * QueryView 专属样式（统一内联在 <style scoped>，与组件内聚）
 * ============================================================ */
.q-page {
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: linear-gradient(135deg, #d3def1 0%, #cfd9ee 45%, #ddd0eb 100%);
}

#qbar {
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
#qbar .title {
  font-size: 16px;
  font-weight: 700;
  color: var(--chrome-text);
  white-space: nowrap;
}
#qstatus {
  margin-left: auto;
  font-size: 12px;
  color: var(--chrome-dim);
  white-space: nowrap;
}
/* 等待计时：小号等宽数字，弱于主状态文字，避免抢视线 */
#qstatus .q-wait {
  margin-left: 8px;
  padding: 1px 6px;
  border-radius: 8px;
  font-style: normal;
  font-variant-numeric: tabular-nums;
  background: rgba(255, 210, 87, .12);
  color: #ffd257;
}
#qdot {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--danger);
  margin-right: 5px;
}
#qdot.ok {
  background: var(--ok);
}

#qmain {
  display: flex;
  flex: 1;
  min-height: 0;
  animation: qmainGrow 0.55s ease-out;
}
@keyframes qmainGrow {
  from { opacity: 0; transform: translateX(-18px); }
  to   { opacity: 1; transform: translateX(0); }
}
#qcenter {
  flex: 1;
  min-height: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 26px;
  overflow-y: auto;
}
.chat-card {
  width: min(820px, 96%);
  height: min(85vh, 800px);
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 14px;
  box-shadow: 0 22px 56px rgba(28, 39, 66, .22);
  overflow: hidden;
  animation: chatCardIn 0.42s ease-out;
}
@keyframes chatCardIn {
  from { opacity: 0; transform: translateY(14px) scale(0.98); }
  to   { opacity: 1; transform: translateY(0) scale(1); }
}
.chat-head {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 18px;
  background: linear-gradient(95deg, #f4f7fc, #eef3fa);
  border-bottom: 1px solid var(--border);
  flex: 0 0 auto;
}
.chat-head.sub {
  padding: 10px 14px;
}
.chat-head .bbadge {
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
.chat-head .chat-title {
  font-size: 15px;
  font-weight: 700;
  color: var(--text-1);
}

/* 进度条 / 步骤条样式已迁移到 components/chat/ProgressSteps.vue */

/* 聊天滚动容器 / 气泡 / 输入区 / typing 动画样式已迁移到 components/chat/ChatPane.vue */

/* 推荐问题 */
.presets-inline {
  padding: 12px 18px 0;
}
.presets-inline .pc-lbl {
  font-size: 11.5px;
  color: var(--text-2);
  font-weight: 700;
  margin-bottom: 8px;
  letter-spacing: .5px;
}
.presets-inline .pc-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 8px;
}
.presets-inline .pc-chip {
  border: 1px solid var(--border-2);
  background: #ffffff;
  color: var(--text-1);
  border-radius: 999px;
  padding: 5px 12px;
  font-size: 12px;
  line-height: 1.4;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, transform 0.15s;
}
.presets-inline .pc-chip:hover {
  border-color: var(--primary);
  background: var(--primary-soft);
  color: var(--primary-strong);
  transform: translateY(-1px);
}

/* 已提问后布局 */
/* 分栏容器：Element Plus splitter 自带 flex 布局，这里只处理面板内容铺满 */
#qmain :deep(.el-splitter-panel) {
  display: flex;
  flex-direction: column;
  min-width: 0;
  /* 必须限高：面板高度不锁定的话，vis 画布 100% 高度会形成"画布撑父级"的自增长循环 */
  min-height: 0;
  height: 100%;
  overflow: hidden;
}
/* 分隔条悬停/拖动时用主题色，和页面其它交互保持一致的反馈 */
#qmain :deep(.el-splitter-bar__dragger:hover:before),
#qmain :deep(.el-splitter-bar__dragger-active:before) {
  background-color: var(--primary);
}
/* 全屏对话：对话面板占满整行，子图面板与分隔条隐藏（DOM 保留，画布实例不丢） */
#qmain.chat-max :deep(.el-splitter-panel:first-child) { flex-basis: 100% !important; }
#qmain.chat-max :deep(.el-splitter-panel:last-child) { display: none; }
#qmain.chat-max :deep(.el-splitter-bar) { display: none; }
/* 全屏子图：反向处理，子图占满整行，对话面板隐藏 */
#qmain.sub-max :deep(.el-splitter-panel:last-child) { flex-basis: 100% !important; }
#qmain.sub-max :deep(.el-splitter-panel:first-child) { display: none; }
#qmain.sub-max :deep(.el-splitter-bar) { display: none; }

/* 对话面板：填满 splitter 面板；宽度完全由面板尺寸控制 */
#qleft {
  flex: 1 1 0;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: var(--surface);
  box-shadow: inset 8px 0 14px -10px rgba(28, 39, 66, .18);
  animation: qleftIn 0.5s ease-out;
  overflow: hidden;
}
@keyframes qleftIn {
  from { opacity: 0; transform: translateX(-16px); }
  to   { opacity: 1; transform: translateX(0); }
}

#qright {
  flex: 1 1 0;
  min-width: 0;
  /* 与面板一样必须限高，否则子图容器会被 canvas 反向撑大 */
  min-height: 0;
  display: flex;
  flex-direction: column;
  position: relative;
  overflow: hidden;
  animation: qrightIn 0.55s ease-out;
}
@keyframes qrightIn {
  from { opacity: 0; transform: translateX(16px); }
  to   { opacity: 1; transform: translateX(0); }
}
#qright .rh {
  padding: 10px 14px;
  font-size: 14px;
  font-weight: 700;
  color: var(--text-1);
  border-bottom: 1px solid var(--border-2);
  display: flex;
  /* 居中而不是基线对齐：右侧有两个按钮，基线对齐会高低不齐 */
  align-items: center;
  gap: 10px;
  background: linear-gradient(95deg, #ffffff, #eef3fa);
  flex: 0 0 auto;
  /* 窄屏（分栏被拖窄）时允许换行：标题一行、按钮一行，避免按钮被挤出可视区 */
  flex-wrap: wrap;
  row-gap: 6px;
}
#qright .rh .rsub {
  font-size: 12px;
  color: var(--text-2);
  font-weight: 400;
}
/* 子图标题栏右侧动作区：按钮靠右排列；窄屏时整组换到下一行 */
#qright .rh .rgrow {
  margin-left: auto;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
}
/* 子图全屏按钮：圆形的标准 EP 按钮，和文字按钮排在同一行 */
.sub-max-btn { flex: 0 0 auto; }
#qnet {
  /* basis 用 0：高度只由剩余空间决定，绝不跟着 canvas 内容长高 */
  flex: 1 1 0;
  min-height: 0;
  overflow: hidden;
  background: linear-gradient(180deg, #f4f7fc, #e9eff8);
}

/* 子图生长中遮罩 */
.grow-overlay {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(180deg, rgba(244, 247, 252, .88), rgba(233, 239, 248, .92));
  z-index: 3;
}
.grow-card {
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
.grow-spin {
  width: 38px;
  height: 38px;
  font-size: 38px;
  color: var(--primary);
}
.grow-title { font-size: 15px; font-weight: 700; color: var(--text-1); }
.grow-step  { font-size: 13px; color: var(--primary-strong); font-weight: 600; }
.grow-hint  { font-size: 11.5px; color: var(--text-3); text-align: center; line-height: 1.5; }

#qside {
  position: absolute;
  top: 64px;
  right: 14px;
  bottom: 14px;
  width: 340px;
  max-height: calc(100% - 84px);
  background: var(--panel);
  border: 1px solid var(--border-2);
  color: var(--text-2);
  padding: 14px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  min-height: 0;
  border-radius: 10px;
  box-shadow: 0 14px 36px rgba(28, 39, 66, .22);
  z-index: 4;
  animation: qsideIn 0.3s ease-out;
}
@keyframes qsideIn {
  from { opacity: 0; transform: translateX(18px); }
  to   { opacity: 1; transform: translateX(0); }
}
#qside > .chunks { flex: 0 0 auto; }
#qside > .rel { flex: 0 0 auto; }
#qside h3 {
  color: var(--text-1);
  font-size: 15px;
  margin-bottom: 8px;
  word-break: break-all;
  padding-left: 9px;
  border-left: 4px solid var(--primary);
}
/* 实体类型/关系标签改用 el-tag，仅保留间距 */
#qside .tag {
  margin: 2px 4px 8px 0;
}
#qside .hint {
  font-size: 11.5px;
  color: var(--text-1);
  background: var(--tint-amber);
  border: 1px solid var(--tint-amber-bd);
  border-radius: 6px;
  padding: 6px 8px;
  margin: 8px 0;
  line-height: 1.5;
}
#qside .reldesc {
  font-size: 12.5px;
  color: var(--text-1);
  line-height: 1.7;
  white-space: pre-wrap;
  margin: 6px 0;
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 8px 10px;
}
#qside .rel-item {
  border-top: 1px dashed var(--border-2);
  margin-top: 8px;
  padding-top: 8px;
}
#qside .rel-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
#qside .relname {
  font-size: 11px;
  color: var(--gold);
  background: var(--gold-soft);
  border: 1px solid var(--tint-amber-bd);
  border-radius: 4px;
  padding: 1px 6px;
}
#qside .relsrc {
  display: flex;
  gap: 6px;
  margin-top: 6px;
}
#qside .relsrc .isrc-open { font-size: 11.5px; }

#qlegend {
  position: absolute;
  left: 14px;
  bottom: 14px;
  background: linear-gradient(150deg, #1c2742 0%, #2c3e6b 60%, #3a4f80 100%);
  color: #f4f7fc;
  border: 1px solid #0f1a2a;
  border-radius: 10px;
  padding: 10px 12px;
  font-size: 12px;
  max-height: 50%;
  overflow-y: auto;
  z-index: 4;
  box-shadow: 0 8px 22px rgba(15, 26, 42, .40);
  min-width: 168px;
}
#qlegend .lhead { color: #b6c4de; margin-bottom: 4px; font-weight: 600; }
#qlegend .sw {
  width: 11px;
  height: 11px;
  border-radius: 3px;
  box-shadow: 0 0 0 1px rgba(255, 255, 255, .18);
}

/* 引用气泡外观（备用样式，组件本身已有，但 scope 隔离后这里可以再设） */
.cite-hover {
  position: fixed;
  z-index: 1000;
  width: 400px;
  height: min(520px, 70vh);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: #fffdfa;
  color: #2a3548;
  border: 1px solid #e6d4b4;
  border-radius: 8px;
  box-shadow: 0 12px 34px rgba(40, 30, 10, .26);
  font-size: 13px;
  line-height: 1.75;
}
.cite-hover .ch-title {
  padding: 9px 14px;
  font-weight: 700;
  color: #8a6a2a;
  background: #faf4e6;
  border-bottom: 1px solid #efe4cb;
  flex: 0 0 auto;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.cite-hover .ch-body {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  padding: 11px 14px;
  white-space: pre-wrap;
}
.cite-hover .ch-hint {
  flex: 0 0 auto;
  padding: 7px 14px;
  color: #b28d5a;
  font-size: 11.5px;
  background: #f7f0e0;
  border-top: 1px solid #efe4cb;
}

/* 输入区"打字中"动画样式已迁移到 components/chat/ChatPane.vue */

/* 历史会话抽屉 */
.q-row {
  flex: 1 1 auto;
  min-height: 0;
  min-width: 0;
  display: flex;
  flex-direction: row;
  align-items: stretch;
  width: 100%;
  overflow: hidden;
}
.q-body {
  flex: 1 1 auto;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
}
/* 处理进度：整条横跨对话区与证据子图，只在处理期间出现（loading） */
.q-progress {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  gap: 20px;
  padding: 10px 20px 12px;
  background: var(--surface);
  border-bottom: 1px solid var(--border-2);
}
/* 进度条本体占满剩余宽度，右侧留给数字 */
.q-progress :deep(.pp) { flex: 1 1 auto; }
/* 右侧实时数字：实体 / 关系，处理中不断增长 */
.q-progress-nums {
  flex: 0 0 auto;
  display: flex;
  gap: 16px;
  font-size: 12px;
  color: var(--text-2);
  white-space: nowrap;
}
/* 数字比标签更醒目，方便一眼看到增长 */
.q-progress-nums b {
  color: var(--text-1);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
  margin-left: 2px;
}
/* 历史会话抽屉样式已迁移到 components/chat/HistoryDrawer.vue */

/* ============================================================
 * 提问润色对比弹窗
 * ------------------------------------------------------------
 * el-dialog 默认就 teleport 到 body 下，但它的内容仍由本页模板渲染、
 * 仍带本页的 scopeId，所以 scoped 样式规则依然生效。
 * ============================================================ */
/* 顶部保守提示条：告诉用户"仅供参考、可以保留原问题" */
.rw-tip { margin-bottom: 14px; }
.rw-tip :deep(.el-alert__content) { font-size: 13px; line-height: 1.7; }
/* 左右两栏并排；窄屏退化为上下堆叠 */
.rw-compare {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}
@media (max-width: 720px) {
  .rw-compare { grid-template-columns: 1fr; }
}
/* 单栏容器 */
.rw-col {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface);
  min-width: 0;
}
/* 栏标题：左侧色条 + 名称 */
.rw-col-title {
  font-size: 13px; font-weight: 700; color: var(--text-1);
  padding-left: 8px; position: relative; margin-bottom: 8px;
}
.rw-col-title::before {
  content: ''; position: absolute; left: 0; top: 2px; bottom: 2px;
  width: 3px; border-radius: 2px;
}
/* 原问题：中性灰蓝；改写结果：主色蓝 —— 视觉上区分"你的话"和"AI 的话" */
.rw-old::before { background: var(--border-2); }
.rw-new::before { background: var(--primary); }
/* 问题正文：保留换行 */
.rw-text {
  font-size: 14px; line-height: 1.8; color: var(--text-1);
  white-space: pre-wrap; word-break: break-word;
}
/* 改写结果给一层浅蓝底，读起来像"建议稿"而不是"已生效" */
.rw-rewritten {
  background: var(--primary-soft);
  border-radius: 8px;
  padding: 8px 10px;
  margin: -8px -10px;
}
</style>

<!--
  非 scoped 样式（必须）：
    el-tooltip 的浮层内容会被 teleport 到 <body> 之下，
    scoped 样式（带 data-v-xxx 属性选择器）够不着它，所以这里用全局样式。
  popper-class="mode-tip" 是给浮层容器加的自定义类名。
-->
<style>
/* 浮层容器：最多 920px（模式说明含"检索流程"长列，太窄会挤行），小屏按 94vw 收敛；
   模式变多后高度可能超出视口，这里允许内部滚动 */
.mode-tip {
  max-width: min(920px, 94vw) !important;
  max-height: 80vh;
  overflow-y: auto;
  background: #1e2a3d !important;
  border: 1px solid rgba(255, 255, 255, .14) !important;
  border-radius: 10px !important;
  box-shadow: 0 12px 32px rgba(0, 0, 0, .40) !important;
}
/* 箭头颜色跟随深色底 */
.mode-tip .popper__arrow::after {
  border-bottom-color: #1e2a3d !important;
  border-top-color: #1e2a3d !important;
}
/* 内部排版 */
.mode-tip .mt-wrap { display: flex; flex-direction: column; gap: 6px; }
.mode-tip .mt-title {
  font-size: 13px; font-weight: 800; color: #ffd257;
  letter-spacing: .3px;
}
.mode-tip .mt-title span { font-weight: 500; color: #a9b7cc; margin-left: 4px; }
.mode-tip .mt-title b { color: #7dd3fc; }
.mode-tip .mt-hint { font-size: 11.5px; color: #8fa1ba; margin-bottom: 2px; line-height: 1.5; }
/* 模式说明表：5 列，当前模式整行高亮 */
.mode-tip .mt-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 11.5px;
  line-height: 1.5;
}
.mode-tip .mt-table th {
  text-align: left;
  font-weight: 700;
  color: #8fa1ba;
  padding: 4px 8px;
  border-bottom: 1px solid rgba(255, 255, 255, .14);
  white-space: nowrap;
}
.mode-tip .mt-table td {
  padding: 4px 8px;
  color: #b9c6d9;
  border-bottom: 1px solid rgba(255, 255, 255, .06);
  white-space: nowrap;
}
/* 第一列模式名：深色加粗，宽度稳定 */
.mode-tip .mt-table td.mt-name {
  font-weight: 700;
  color: #e2e8f5;
  min-width: 132px;
}
/* 检索流程列：允许换行，是表格里唯一的长文本列 */
.mode-tip .mt-table td.mt-how {
  white-space: normal;
  min-width: 320px;
  max-width: 460px;
  line-height: 1.45;
}
/* 当前选中模式：整行浅蓝底 + 文字变亮 */
.mode-tip .mt-table tr.cur { background: rgba(125, 211, 252, .16); }
.mode-tip .mt-table tr.cur td { color: #7dd3fc; }
.mode-tip .mt-table tr.cur td.mt-name { color: #7dd3fc; }

/* ⓘ 图标：小圆形、灰蓝、hover 变亮（提示可悬停） */
.mode-help {
  display: inline-flex; align-items: center; justify-content: center;
  width: 18px; height: 18px; margin-left: 4px;
  border-radius: 50%;
  background: rgba(125, 211, 252, .18);
  color: #7dd3fc;
  font-size: 12px; font-weight: 800;
  cursor: help;
  user-select: none;
  transition: background .15s, transform .15s;
  vertical-align: middle;
}
.mode-help:hover { background: rgba(125, 211, 252, .34); transform: scale(1.12); }
</style>
