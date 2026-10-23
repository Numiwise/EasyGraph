<!--
  ============================================================================
  TopicSettingsDrawer.vue —— 主题设置抽屉（从 TopicView 拆出）
  ============================================================================
  需求原文："进入主题页可改抽取提示词、子图数量、子图描述；可新增子图，对后续抽取生效。"

  三个 tab：
    1) 抽取提示词  —— 编辑 entity_type/{workspace}.yml 的实体类型说明，保存即热加载
    2) 子图管理    —— 调整子图数量（LLM 补/删）+ 新增子图 + 改子图中文名/描述
    3) 总图描述    —— 主题描述（等同主题页 Hero 下方的"编辑简介"）

  重要语义（界面上必须写清）：
    改提示词 / 加子图只影响"之后上传或重抽取"的文档；已抽取的文档保持原样。
    要刷新旧文档，去文档管理页点"用当前提示词重抽取"。

  --- 与父组件（TopicView）的数据契约 ---
  props:
    topic        —— 主题详情对象（读 title/description/id；saveDesc 用 id）
    subs         —— 子主题列表（**共享引用**：行内编辑直接改元素的 _name/_desc 等
                    草稿字段与 name/description 正式字段，父组件的卡片网格依赖同一数组）
    refreshSubs  —— 子图数量/新增发生变化后的刷新回调（父组件内部执行 loadSubs + loadStats）
  emits:
    desc-saved   —— 总图描述保存成功，回传后端返回的最新 topic，父组件据此更新 Hero 副标
  expose:
    open(targetTab?) —— 打开抽屉；targetTab 可选（prompt|subs|desc），不传则沿用当前 tab
  ============================================================================
-->
<template>
  <el-drawer v-model="visible" title="主题设置" size="720px" :destroy-on-close="false">
    <el-tabs v-model="tab">
      <!-- ============ tab 1：抽取提示词 ============
           用户需求："关于主题抽取 prompt，应该按照 lightrag 官方示例改写，
           然后又有占位符，这些占位符是根据主题填。主题的信息是创建时
           保存的，用户与 LLM 配合下得到的，如子主题、实体类型等。
           用到 prompt 时就注入到占位符，再找 LLM。"

           所以这个 tab 是三层结构：
             ① 素材区（用户 + LLM 敲定的东西）：实体类型 / 关系类型 / 抽取风格
             ② 骨架区（照抄 LightRAG 官方示例，含 {{...}} 占位符，高级用户可改）
             ③ 预览区（填充后的成品，只读——它才是 LightRAG 真正读的那份）
           日常只需要动 ①；点「保存并激活」时后端自动完成"填占位符 + 落盘"。
      -->
      <el-tab-pane label="抽取提示词" name="prompt">
        <div class="stp-tip">
          抽取提示词 = <b>LightRAG 官方示例骨架</b> + <b>本主题的占位符素材</b>。
          保存时后端把素材注入 <code>{{ PH_SAMPLE }}</code> 等占位符，
          生成成品写进 <code>entity_type/all_topics.yml</code>，
          <b>下一次抽取立即生效（无需重启 LightRAG 容器）</b>。
        </div>

        <!-- ① 素材区 -->
        <div class="stp-sec">
          <div class="stp-sec-title">① 占位符素材（本主题的本体）</div>
          <el-alert type="info" :closable="false" class="stp-alert">
            实体类型是抽取质量的关键：LightRAG 按这份清单给每个实体归类。
            点「✨ AI 重新生成」由 LLM 依据主题名与描述起草，你确认或修改后再保存。
          </el-alert>
          <div class="stp-row">
            <el-button size="small" @click="aiSuggestPrompt" :loading="promptBusy">✨ AI 重新生成实体类型</el-button>
            <span class="stp-hint">只填进下面的文本框，不自动保存</span>
          </div>
          <el-input v-model="mat.entityTypes" type="textarea" :rows="9" class="stp-code"
                    :placeholder="ENTITY_TYPES_PH" />

          <div class="stp-two">
            <div>
              <div class="stp-lab">关系类型偏好</div>
              <el-input v-model="mat.relationTypes" type="textarea" :rows="3" class="stp-code"
                        placeholder="- 关系类型：相关、引用、影响、属于、发生于" />
            </div>
            <div>
              <div class="stp-lab">抽取风格</div>
              <el-input v-model="mat.extractionStyle" type="textarea" :rows="3" class="stp-code"
                        placeholder="依据原文事实，不过度推断。" />
            </div>
          </div>
          <div class="stp-row">
            <span class="stp-lab">输出语言</span>
            <el-input v-model="mat.language" size="small" style="width:120px" placeholder="中文" />
          </div>
        </div>

        <div class="stp-actions">
          <span class="stp-warn">保存只对「之后上传 / 重抽取」的文档生效，已抽取的文档不受影响。</span>
          <el-button size="small" @click="loadPrompt" :loading="promptBusy">重新加载</el-button>
          <el-button size="small" type="primary" @click="savePrompt" :loading="promptSaving">保存并激活</el-button>
        </div>

        <!-- ② 骨架区（折叠，默认收起：99% 的用户不需要改它） -->
        <el-collapse v-model="tplOpen" class="stp-collapse">
          <el-collapse-item name="tpl">
            <template #title>
              <span class="stp-sec-title" style="display:inline">② 模板骨架（高级：照抄 LightRAG 官方示例，含占位符）</span>
            </template>
            <el-alert type="warning" :closable="false" class="stp-alert">
              骨架里 <code>{{ PH_SAMPLE }}</code> 会被素材替换；
              而 <code>{tuple_delimiter}</code> / <code>{completion_delimiter}</code>
              是 LightRAG 自己的占位符，<b>必须原样保留单花括号</b>，删掉会让整次抽取失败。
            </el-alert>
            <el-input v-model="tplText" type="textarea" :rows="16" class="stp-code" />
          </el-collapse-item>
        </el-collapse>

        <!-- ③ 预览区（填充后的成品 = LightRAG 真正读的那份） -->
        <div class="stp-sec">
          <div class="stp-sec-title">③ 填充结果预览（LightRAG 实际使用的提示词）</div>
          <pre class="stp-preview">{{ previewYml || '保存后显示填充结果' }}</pre>
        </div>
      </el-tab-pane>

      <!-- ============ tab 2：子图管理 ============ -->
      <el-tab-pane label="子图管理" name="subs">
        <div class="stp-tip">
          子图 = 主题下的分类。抽取时每篇文档会被归到其中一个子图，壳（Neo4j 额外 label）
          按子图切片出子图视图。<b>子图名称（中文）与描述可随时改；子图数量可调；可新增子图。</b>
          <br />
          每个主题自带一个 <b>🔒「其他」</b> 子图：上传文档时默认归到它（也可手动改或让 AI 定），
          它不计入下面的"子图数量"，名字不可改、不可删。
        </div>

        <!-- 数量调整 -->
        <div class="stp-row stp-count">
          <span>子图数量</span>
          <el-input-number v-model="subCount" :min="0" :max="12" size="small" />
          <el-button size="small" @click="applySubCount" :loading="subBusy">应用到目标数量</el-button>
          <span class="stp-hint">只计普通子图（不含「其他」）；变少时只删「没有文档」的子图；有文档的会保留，实际数量可能大于目标值</span>
        </div>

        <!-- 新增子图 -->
        <div class="stp-row">
          <el-button size="small" type="primary" plain @click="openAddSub">➕ 新增子图</el-button>
          <span class="stp-hint">新增后立即出现在下方列表，可被后续上传的文档选用</span>
        </div>

        <!-- 子图列表：逐行编辑 name / description -->
        <div class="stp-sub-list">
          <div v-for="s in subs" :key="s.id" class="stp-sub-item" :class="{ 'is-system': s.isSystem }">
            <div class="stp-sub-head">
              <span class="stp-sub-idx">{{ s.isSystem ? '🔒' : (s.orderIdx != null ? s.orderIdx : '') }}</span>
              <!-- 系统子主题：名字锁死（后端也拒绝改名，这里只是让用户一眼看出改不了） -->
              <el-input
                v-if="s.isSystem"
                :model-value="s.name"
                size="small" class="stp-sub-name"
                disabled />
              <el-input v-else v-model="s._name" size="small" class="stp-sub-name" placeholder="子图中文名" />
              <el-button
                v-if="!s.isSystem"
                size="small"
                :loading="s._saving"
                @click="saveSubRow(s)">保存</el-button>
              <el-button v-else size="small" text disabled>系统子图</el-button>
              <el-button v-if="!s.isSystem" size="small" text @click="aiSuggestSubRow(s)" :loading="s._aiBusy">✨ AI 描述</el-button>
            </div>
            <el-input
              v-model="s._desc"
              type="textarea" :rows="2"
              size="small"
              :disabled="false"
              :placeholder="s.isSystem ? '系统兜底子图的说明（可改）' : '这个子图关注什么（中文描述，会显示在卡片上）'" />
          </div>
          <div v-if="!subs.length" class="stp-empty">还没有子图</div>
        </div>
      </el-tab-pane>

      <!-- ============ tab 3：总图描述 ============ -->
      <el-tab-pane label="总图描述" name="desc">
        <div class="stp-tip">
          总图（主题大图）的简介，显示在主题页顶部与总图卡片上。
          <b>主题名称已锁定不可改</b>（避免与已抽取数据的归属脱节），描述可随时改。
        </div>
        <el-input
          v-model="descDraft"
          type="textarea" :rows="5"
          placeholder="简要描述这个主题关注什么 / 研究范围 / 意义" />
        <div class="stp-actions">
          <el-button size="small" @click="aiSuggestDesc" :loading="descBusy">✨ AI 改写</el-button>
          <div style="flex:1"></div>
          <el-button size="small" type="primary" @click="saveDesc" :loading="descSaving">保存</el-button>
        </div>
      </el-tab-pane>
    </el-tabs>
  </el-drawer>

  <!-- 新增子图弹窗 -->
  <el-dialog v-model="addSubVisible" title="新增子图" width="460px">
    <el-form label-width="72px">
      <el-form-item label="名称">
        <el-input v-model="addSubForm.name" placeholder="中文名，如「力学与运动学」" />
      </el-form-item>
      <el-form-item label="描述">
        <el-input v-model="addSubForm.description" type="textarea" :rows="3"
                  placeholder="选填；不填可用 AI 生成" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="addSubVisible = false">取消</el-button>
      <el-button type="primary" :loading="addSubBusy" @click="doAddSub">确定</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
/* ============================================================================
 * Imports
 * ============================================================================ */
import { ref, reactive, watch } from 'vue';
// Element Plus 轻提示：所有"成了/没成"都靠它即时反馈，不弹窗打断用户在抽屉里的操作
import { ElMessage } from 'element-plus';
// useTopics：抽屉用到的全部后端接口统一从这里取，换域名或加鉴权只需改一处
import {
  // tab3：改主题本身（这里只改 description，title 由后端锁定）
  patchTopic as apiPatchTopic,
  // tab2：改单个子图的名称与描述
  patchSubTopic as apiPatchSubTopic,
  // tab3「AI 改写」：让 LLM 重写主题描述
  suggestTopicDescription as apiSuggestTopicDesc,
  // tab2「AI 描述」：让 LLM 为某个子图起草描述
  suggestSubTopicDescription as apiSuggestSubDesc,
  // tab1：一次拿回素材 + 骨架 + 预览三层数据
  getPromptMaterials as apiGetMaterials,
  // tab1：保存素材四项，后端负责填占位符、落盘 yml、让 LightRAG 热加载
  savePromptMaterials as apiSaveMaterials,
  // tab1：只在用户改过骨架时才提交模板原文，避免覆盖服务端新版本
  savePromptTemplate as apiSaveTemplate,
  // tab1：让 LLM 起草实体类型清单，结果只填进文本框
  suggestExtractPrompt as apiSuggestPrompt,
  // tab2：新增一个子图
  addSubTopic as apiAddSub,
  // tab2：把普通子图数量补/删到目标值（可能要 LLM 起名，所以耗时）
  regenerateSubTopics as apiRegenSubs } from '../../composables/useTopics.js';

/* ============================================================================
 * Props / Emits —— 与父组件 TopicView 的数据契约
 * ============================================================================
 * 抽屉自己不持有主题数据，全部由父组件传进来（单向数据流）：
 *   topic       —— 主题详情（id/title/description）；id 缺失时所有请求直接放弃
 *   subs        —— 子主题列表，与父组件是同一个数组引用：行内编辑直接改元素
 *                  字段，父组件的卡片网格会自动跟着变，不必再回传一份
 *   refreshSubs —— 子图数量/新增变化后，请父组件重拉列表与统计的回调
 * 抽屉只往外发一个事件：
 *   desc-saved  —— 总图描述保存成功，带上最新 topic，父组件据此刷新 Hero 副标
 * ============================================================================ */
// defineProps：父 → 子的只读通道；子组件不改 props 本体，只改共享数组里的元素
const props = defineProps({
  // 主题详情对象；主题未加载完时为 null，所有接口调用前都要判空
  topic: { type: Object, default: null },
  // 子主题数组（共享引用）：抽屉行内编辑改的是元素上的 _name/_desc 草稿字段
  subs: { type: Array, default: () => [] },
  // 刷新回调：子图数量或列表变了以后，让父组件重新拉取并同步统计
  refreshSubs: { type: Function, default: null }
});
// defineEmits：子 → 父的事件通道，这里只有"总图描述保存成功"要通知父组件
const emit = defineEmits(['desc-saved']);

// 历史遗留占位：本抽屉从不自己拉子图列表，
// 真正的刷新一律走上面的 refreshSubs 回调，由父组件统一维护那份共享数组。
void apiListSubs;

/* ============================================================================
 * 状态 —— 全部是抽屉自己的 UI 状态，父组件不感知
 * ============================================================================ */
// 抽屉开关：el-drawer 用 v-model 双向绑定它，父组件通过 open() 把它置真来滑入
const visible = ref(false);
// 当前 tab：prompt | subs | desc，初始停在「抽取提示词」
const tab = ref('prompt');
// tab1 的三层数据分三处存，互不覆盖：
// ① 占位符素材：用户和 LLM 一起敲定的本体，保存时被注入骨架
const mat = reactive({
  // 实体类型清单：一行一个「类型：说明」，LightRAG 按它给每个实体归类
  entityTypes: '',
  // 关系类型偏好：引导模型抽取哪些关系
  relationTypes: '',
  // 抽取风格：一句话约束（要不要推断、粒度多细）
  extractionStyle: '',
  // 输出语言：抽取结果用哪种语言表达
  language: '中文'
});
// ② 模板骨架：照抄 LightRAG 官方示例，里面的 {{...}} 占位符保存时才被替换
const tplText = ref('');
// ③ 填充结果预览：后端拼好的成品 YAML，LightRAG 真正读的就是这一份
const previewYml = ref('');
// 骨架折叠面板当前展开的项；空数组 = 收起，绝大多数用户不需要看骨架
const tplOpen = ref([]);
// 骨架是否被用户动过：决定保存时要不要把骨架一并 PUT 上去。
// 没动过就不传，免得用浏览器里这份可能过期的副本覆盖服务端新版本。
const tplDirty = ref(false);
// 拉取素材 / AI 起草共用一个 loading：两个动作都短，按钮只需"忙就别点"
const promptBusy = ref(false);
// 保存并激活单独一个 loading，避免和上面两个按钮互相闪烁
const promptSaving = ref(false);
/*
 * 提示文案里要原样显示的占位符字面量。
 *
 * 为什么放在常量里而不在模板里写 {{ '{{entity_types}}' }}？
 *   Vue 模板编译器会把双花括号当作插值起点，那段字面量会在编译期
 *   被截断成 "Unterminated string constant"。绕开的办法是让模板只输出
 *   一个标识符，字面量由脚本侧提供。
 */
// 模板里只引用这个标识符，页面上就能原样显示 {{entity_types}} 这段字面量
const PH_SAMPLE = '{{entity_types}}';
// 实体类型 textarea 的 placeholder（含换行；用 JS 常量避免模板里写 &#10; 实体）
const ENTITY_TYPES_PH = '- 人物：真实或虚构的个人\n- 地点：地理位置';
// tab2 子图管理的三个状态
// 数量输入框的目标值；切到该 tab 时会被同步成真实普通子图数
const subCount = ref(4);
// 调整数量请求进行中：后端可能调 LLM 补子图，要等几秒，必须锁按钮防连点
const subBusy = ref(false);
// 「新增子图」弹窗开关
const addSubVisible = ref(false);
// 新增请求进行中，锁住弹窗的确定按钮
const addSubBusy = ref(false);
// 新增弹窗的表单草稿：只在弹窗里编辑，点确定才提交
const addSubForm = ref({ name: '', description: '' });
// tab3 总图描述的三个状态
// 描述草稿：和 props.topic.description 分开存，没点保存前不影响父组件显示
const descDraft = ref('');
// AI 改写进行中
const descBusy = ref(false);
// 保存描述进行中
const descSaving = ref(false);

/* ============================================================================
 * 派生值：主题 id / 普通子图计数
 * 这两个值被几乎所有函数用到，抽成函数避免每处重复写判空表达式。
 * ============================================================================ */
// 当前主题 id：父组件还没加载完主题时返回空串，调用方据此提前退出
function topicId() {
  // topic 可能是 null，先用 && 短路再读 id，最后用空串兜底
  return (props.topic && props.topic.id) || '';
}

/**
 * countNormalSubs —— 普通子图数量（不含系统子主题「其他」）。
 * 输入框展示的就是这个数：用户看到 N 个可编辑的子图，
 * 「其他」对它来说是个恒定存在的兜底桶，不该被算进"我能调几个"。
 */
function countNormalSubs() {
  // 过滤掉系统子图后数个数，与后端调整数量的口径保持一致
  return props.subs.filter(s => !s.isSystem).length;
}

/* ============================================================================
 * 打开抽屉（父组件通过 ref 调用）
 * 抽屉常驻在 DOM 里，只切显隐，所以"打开时该拉什么"必须在这里显式决定。
 * ============================================================================ */
/** 打开抽屉：按 tab 懒加载对应数据，避免每次进主题页都多打 3 个请求 */
function open(targetTab) {
  // 父组件指定了要看哪个 tab 就切过去，没指定就沿用上次停留的
  if (targetTab) tab.value = targetTab;
  // 置真后 el-drawer 的 v-model 收到变化，播放滑入动画
  visible.value = true;
  // 按当前 tab 加载一次：tab 值没变时下面的 watch 不会触发，所以这里手动补一发
  if (tab.value === 'prompt') loadPrompt();
  // 子图 tab：数量输入框同步成真实普通子图数
  else if (tab.value === 'subs') subCount.value = countNormalSubs();
  // 描述 tab：草稿同步成当前主题描述
  else descDraft.value = (props.topic && props.topic.description) || '';
}
// 暴露 open 给父组件：抽屉自己不决定何时出现，由父组件调 ref.open() 触发
defineExpose({ open });

/* ============================================================================
 * tab1：抽取提示词（素材 / 骨架 / 预览）
 * 三层数据一次拉齐：素材给用户改、骨架给高级用户改、预览只读。
 * 依赖 GET prompt_materials；失败时三层都保持上一次的值，不清空用户正在编辑的内容。
 * ============================================================================ */
/**
 * 拉取主题的「素材 + 骨架 + 预览」。
 *
 * 一个接口拿全三层（GET /api/topics/{id}/prompt_materials）：
 * 后端已经把模板填好了，previewYml 直接就是 LightRAG 会用的那份成品，
 * 前端不需要自己拼字符串——拼接规则只应该有一处实现（后端）。
 * 由 open() 打开抽屉、以及 tab 切回 prompt 时调用。
 */
async function loadPrompt() {
  // 没有主题 id 就没有查询目标，直接返回（父组件还没加载完主题时会走到这）
  if (!topicId()) return;
  // 先点亮 loading：拉取期间禁掉「重新加载 / AI 生成」两个按钮
  promptBusy.value = true;
  // 后面的 await 可能因断网或后端 500 抛异常，统一交给 catch 收口
  try {
    // 一个接口拿回素材 + 骨架 + 预览三层；await 期间界面仍可交互
    const r = await apiGetMaterials(topicId());
    // r.ok 为 false 说明读取失败，本地四份数据保持原样不动
    if (r && r.ok) {
      // 素材：实体类型清单（空值用 || 兜底成空串，textarea 才能正常受控）
      mat.entityTypes = r.entity_types || '';
      // 素材：关系类型偏好
      mat.relationTypes = r.relation_types || '';
      // 素材：抽取风格说明
      mat.extractionStyle = r.extraction_style || '';
      // 素材：输出语言（后端没存时回退默认中文）
      mat.language = r.language || '中文';
      // 骨架：带占位符的官方模板原文
      tplText.value = r.template || '';
      // 预览：后端已填好的成品 YAML，直接展示
      previewYml.value = r.yml || '';
      // tplText 的 watch 会因为这次程序性赋值触发，这里立刻清掉标记，
      // 否则"刚打开抽屉什么都没改"也会被当成"用户改了骨架"。
      tplDirty.value = false;
    // 业务失败（接口通了但返回 ok:false）：把后端错误原文透给用户
    } else {
      // 走轻提示，不打断用户在抽屉里的操作
      ElMessage.error('读取抽取提示词失败：' + ((r && r.error) || '未知错误'));
    }
  // 网络层异常（超时、CORS、后端进程挂了）都掉到这里
  } catch (e) {
    // 提示具体错误，本地数据保持上一次可用状态
    ElMessage.error('读取抽取提示词失败：' + (e.message || e));
  // finally 一定会跑：无论成功失败都不能让按钮永远转圈
  } finally {
    // 关掉 loading，恢复按钮可用
    promptBusy.value = false;
  }
}

/**
 * AI 起草一版实体类型清单，只填进素材区，不保存。
 *
 * 为什么不让 AI 直接改整份提示词？
 *   整份提示词里 {tuple_delimiter} 这些是 LightRAG 的格式契约，
 *   让 LLM 重写整份必然改坏。LLM 只该负责它擅长的部分——本体设计。
 * 由 tab1 的「✨ AI 重新生成实体类型」按钮触发；失败时素材区保持原值。
 */
async function aiSuggestPrompt() {
  // 缺主题 id 就无从生成（LLM 需要主题名/描述当输入）
  if (!topicId()) return;
  // 点亮 loading：LLM 调用慢，必须防连点重复调用
  promptBusy.value = true;
  // 网络或后端异常统一由 catch 兜底
  try {
    // 让 LLM 依据主题名/描述起草实体类型清单；第二个参数是额外指引，这里留空
    const r = await apiSuggestPrompt(topicId(), '');
    // r.guidance 为空说明 LLM 没给出建议，此时不动素材区，保留用户已写的内容
    if (r && r.ok && r.guidance) {
      // 只写进素材文本框，等用户确认后再手动点「保存并激活」
      mat.entityTypes = r.guidance;
      // 明确告知"尚未保存"，避免用户以为已经生效
      ElMessage.success('已生成建议，请检查后再点「保存并激活」。');
    }
  // LLM 超时/报错都走这里
  } catch (e) {
    // 提示失败原因，素材区保持原值
    ElMessage.error('AI 生成失败：' + (e.message || e));
  // 收尾必须恢复按钮，否则用户再也点不了
  } finally {
    // 关掉 loading
    promptBusy.value = false;
  }
}

/**
 * 保存：先存素材，后端顺带把模板填好落盘。
 *
 * 骨架区如果用户改过（与后端返回的不一致），一并 PUT 上去；
 * 没改过就不传，避免把服务端最新的骨架用旧副本覆盖掉。
 * 保存成功后只对"之后上传/重抽取"的文档生效，这句话靠 toast 传达给用户。
 */
async function savePrompt() {
  // 缺主题 id 无法落盘
  if (!topicId()) return;
  // 点亮保存 loading：提交期间禁掉按钮，防止重复提交
  promptSaving.value = true;
  // 提交过程中的网络异常统一由 catch 兜底
  try {
    // 提交素材四项；后端负责填占位符 + 落盘 + 激活 yml（前端不拼字符串）
    const r = await apiSaveMaterials(topicId(), {
      // 实体类型清单
      entity_types: mat.entityTypes,
      // 关系类型偏好
      relation_types: mat.relationTypes,
      // 抽取风格说明
      extraction_style: mat.extractionStyle,
      // 输出语言
      language: mat.language });
    // r.ok 为 false 说明素材没保存成功，界面保持用户刚填的内容
    if (!r || !r.ok) {
      // 透出后端错误信息
      ElMessage.error('保存失败：' + ((r && r.error) || '未知错误'));
      // 提前返回：素材都没成，单独存骨架没有意义
      return;
    }
    // 骨架被用户改过才单独保存；没改过就不传，避免覆盖服务端新版本
    if (tplDirty.value) {
      // PUT 用户改过的骨架原文，后端会据此重新渲染成品 YAML
      const tr = await apiSaveTemplate(topicId(), tplText.value);
      // 骨架失败只降级成警告：素材其实已经生效了，不能让用户以为整次保存失败
      if (!tr || !tr.ok) {
        // 明确说明"素材已成功、只有骨架没存上"，避免用户重复保存素材
        ElMessage.warning('素材已保存并激活，但模板骨架保存失败：' + ((tr && tr.error) || '未知错误'));
        // 直接结束：骨架没存上，预览保持旧内容，dirty 标记留着下次再试
        return;
      }
      // 用后端重渲染的成品刷新预览区
      previewYml.value = tr.yml || previewYml.value;
      // 骨架已同步到服务端，清掉 dirty，下次保存就不会再传
      tplDirty.value = false;
    // 骨架没改：直接用素材保存接口返回的成品刷新预览
    } else if (r.yml) {
      // r.yml 是后端按最新素材填充出来的成品
      previewYml.value = r.yml;
    }
    // 成功提示优先用后端文案，向用户强调"下一次抽取才生效"
    ElMessage.success(r.message || '已保存并激活。下一次上传/重抽取的文档将使用新提示词。');
  // 网络异常（超时、断网）落到这里
  } catch (e) {
    // 提示错误；已保存的部分不会回滚，用户可重新点保存重试
    ElMessage.error('保存失败：' + (e.message || e));
  // 无论成功失败都恢复按钮
  } finally {
    // 关掉保存 loading
    promptSaving.value = false;
  }
}

/* ============================================================================
 * tab2：子图管理
 * 依赖 regenerateSubTopics / addSubTopic / patchSubTopic 三个接口；
 * 每次写成功都要调 refreshSubs 让父组件重拉（抽屉自己只维护草稿字段）。
 * ============================================================================ */
/** 把子图数量调到目标值（后端可能补建或删除子图，耗时，所以有独立 loading） */
async function applySubCount() {
  // 缺主题 id 无法调整
  if (!topicId()) return;
  // 目标只针对普通子图（不含系统子主题「其他」）——与后端调整数量的口径一致
  const want = subCount.value != null ? Number(subCount.value) : countNormalSubs();
  // 点亮应用按钮 loading：请求可能几秒，防连点重复调整
  subBusy.value = true;
  // 网络/后端异常统一由 catch 兜底
  try {
    // 请求后端把普通子图补建/删除到目标数量
    const r = await apiRegenSubs(topicId(), want);
    // r.ok 为 false 说明调整失败，列表与统计保持原样
    if (r && r.ok) {
      // 重拉子主题列表（含统计），反映新增/删除结果
      if (props.refreshSubs) await props.refreshSubs();
      // 把输入框同步成调整后的真实数量
      subCount.value = countNormalSubs();
      // 再读一次真实数量，用于下面和目标值比较
      const normalNow = countNormalSubs();
      // 实际数 > 目标数：说明有子图因挂了文档被保留，向用户解释差异
      if (normalNow > want) {
        // 先报本次实际新增/删除的个数，再解释为什么没达到目标
        ElMessage.warning(`已调整：新增 ${(r.added || []).length} 个，删除 ${(r.removed || []).length} 个。`
          // 补一句原因，否则用户会以为数量调整没生效
          + `\n注意：有子图因为「已经挂载了文档」被保留，所以当前实际数量是 ${normalNow} 个（目标 ${want} 个）。`);
      }
    }
  // 调整请求抛错时走到这里
  } catch (e) {
    // 提示错误，子图列表保持不变（父组件没被通知刷新）
    ElMessage.error('调整失败：' + (e.message || e));
  // 收尾恢复按钮
  } finally {
    // 关闭 loading
    subBusy.value = false;
  }
}

/** 打开"新增子图"弹窗：每次打开都清空上次的草稿，避免误提交旧内容 */
function openAddSub() {
  // 重置表单为两个空字段
  addSubForm.value = { name: '', description: '' };
  // 置真后 el-dialog 的 v-model 收到变化，弹出弹窗
  addSubVisible.value = true;
}

/** 提交新增子图：成功后关弹窗并让父组件刷新列表 */
async function doAddSub() {
  // 缺主题 id 无法新增
  if (!topicId()) return;
  // 去掉首尾空白后再校验，纯空格也视为未填
  const name = (addSubForm.value.name || '').trim();
  // 名称为空：警告并终止，不发起请求
  if (!name) { ElMessage.warning('请填写子图名称'); return; }
  // 点亮确定按钮 loading，防止重复提交出重名子图
  addSubBusy.value = true;
  // 请求异常统一由 catch 兜底
  try {
    // POST 新子图：名称必填，描述选填（空则后端可让 AI 补）
    const r = await apiAddSub(topicId(), {
      // 已去掉首尾空白的名称
      name,
      // 描述没填就传空串，交给后端决定是否 AI 生成
      description: addSubForm.value.description || ''
    });
    // r.ok 为 false 说明创建失败（如重名），弹窗保持打开让用户改名
    if (r && r.ok) {
      // 成功才关弹窗
      addSubVisible.value = false;
      // 重拉列表让新子图卡片立即出现
      if (props.refreshSubs) await props.refreshSubs();
      // 同步子图数量输入框，保持与真实数量一致
      subCount.value = countNormalSubs();
    }
  // 网络异常落到这里
  } catch (e) {
    // 提示失败原因，弹窗不关，用户可改名重试
    ElMessage.error('新增失败：' + (e.message || e));
  // 收尾恢复确定按钮
  } finally {
    // 关闭 loading
    addSubBusy.value = false;
  }
}

/** 保存单个子图（名称 + 描述）：只提交这一行，行级 loading 互不影响 */
async function saveSubRow(s) {
  // 缺主题 id 无法保存
  if (!topicId()) return;
  // 点亮该行的保存按钮 loading（状态挂在行数据上，别的行不受影响）
  s._saving = true;
  // 请求异常统一由 catch 兜底
  try {
    // PATCH 该子主题：名字草稿去空格，空了就保留原值（|| 兜底防清空）
    const r = await apiPatchSubTopic(topicId(), s.id, {
      // 名称：草稿为空时回退成原名称，避免把名字保存成空
      name: (s._name || '').trim() || s.name,
      // 描述：允许清空
      description: s._desc || ''
    });
    // r.ok 为 false 说明后端校验失败（如重名），草稿保留供用户继续改
    if (r && r.ok) {
      // 同步回卡片显示用的正式字段（父组件的卡片网格读的是这两个字段）
      s.name = (r.sub_topic && r.sub_topic.name) || s._name;
      // 描述同理，以服务端为准
      s.description = (r.sub_topic && r.sub_topic.description) || s._desc;
    }
  // 保存异常走到这里
  } catch (e) {
    // 提示错误，行内草稿不动，用户可以改完再点一次
    ElMessage.error('保存失败：' + (e.message || e));
  // 收尾关闭该行 loading
  } finally {
    // 放开这一行的保存按钮
    s._saving = false;
  }
}

/** 为单个子图生成 AI 描述（只填草稿，用户点保存才落库） */
async function aiSuggestSubRow(s) {
  // 缺主题 id 无法生成
  if (!topicId()) return;
  // 点亮该行 AI 按钮 loading，防连点重复调 LLM
  s._aiBusy = true;
  // 请求异常统一由 catch 兜底
  try {
    // 请求 LLM 为该子主题生成描述；最后一个参数是额外指引，这里留空
    const r = await apiSuggestSubDesc(topicId(), s.id, '');
    // 只写草稿字段 _desc（不落库）；r.description 为空则不覆盖用户已有内容
    if (r && r.ok && r.description) s._desc = r.description;
  // 生成失败走到这里
  } catch (e) {
    // 提示错误，草稿保持原样
    ElMessage.error('AI 生成失败：' + (e.message || e));
  // 收尾恢复该行按钮
  } finally {
    // 放开这一行的 AI 按钮
    s._aiBusy = false;
  }
}

/* ============================================================================
 * tab3：总图描述
 * 依赖 suggestTopicDescription（AI 改写）与 patchTopic（保存）；
 * 保存成功后通过 desc-saved 把最新 topic 交回父组件，再关抽屉。
 * ============================================================================ */
/** 总图描述：AI 改写（只填草稿，用户点保存才落库） */
async function aiSuggestDesc() {
  // 主题未加载无从取 title（LLM 需要主题名当输入）
  if (!props.topic) return;
  // 点亮 AI 按钮 loading，防连点重复调 LLM
  descBusy.value = true;
  // 请求异常统一由 catch 兜底
  try {
    // 请求 LLM 基于主题标题改写总图描述；第二个参数是额外指引，这里留空
    const r = await apiSuggestTopicDesc(props.topic.title || '', '');
    // 生成结果只填草稿，r.description 为空则不覆盖用户已写的内容
    if (r && r.ok && r.description) descDraft.value = r.description;
  // LLM 超时/报错走到这里
  } catch (e) {
    // 提示错误，草稿不变
    ElMessage.error('AI 改写失败：' + (e.message || e));
  // 收尾恢复按钮
  } finally {
    // 关闭 loading
    descBusy.value = false;
  }
}

/** 总图描述：保存（成功后关抽屉并把最新 topic 回传父组件） */
async function saveDesc() {
  // 主题未加载无法 PATCH
  if (!props.topic) return;
  // 点亮保存按钮 loading，防重复提交
  descSaving.value = true;
  // 请求异常统一由 catch 兜底
  try {
    // PATCH 总图描述（title 由后端锁定，只传 description）
    const r = await apiPatchTopic(props.topic.id, { description: descDraft.value || '' });
    // r.ok 为 true 时把最新 topic 回传父组件（Hero 副标随之更新）
    if (r && r.ok && r.topic) emit('desc-saved', r.topic);
    // 收尾关抽屉；失败时后端已弹过 toast，这里不再额外提示
    visible.value = false;
  // 网络异常落到这里
  } catch (e) {
    // 提示错误，抽屉保持打开让用户重试
    ElMessage.error('保存失败：' + (e.message || e));
  // 无论成功失败都恢复按钮
  } finally {
    // 关闭 loading
    descSaving.value = false;
  }
}

/* ============================================================================
 * 监听
 * ============================================================================ */
/*
 * 抽屉 tab 切换时按需加载：
 *   - 切到"抽取提示词"：拉一次「素材 + 骨架 + 预览」
 *   - 切到"子图管理"：把数量输入框同步成当前子图数
 *   - 切到"总图描述"：把 textarea 同步成当前描述
 * 这样打开主题页本身不会多打 3 个请求，只有用户真的去看才加载。
 *
 * 提示词 tab 每次切回来都重新拉（不判"是否已加载"）：
 * 素材可能在别的页签被 AI 改过，本地那份不一定是权威值。
 */
watch(tab, (t) => {
  // 切到提示词 tab：重新拉三层数据，保证看到的是服务端最新值
  if (t === 'prompt') loadPrompt();
  // 切到子图 tab：数量输入框同步成真实普通子图数
  else if (t === 'subs') subCount.value = countNormalSubs();
  // 切到描述 tab：草稿同步成当前主题描述（丢弃未保存的旧草稿）
  else if (t === 'desc') descDraft.value = (props.topic && props.topic.description) || '';
});

/*
 * 骨架被改动 → 打 dirty 标记，保存时才会把它一起提交。
 * 用 watch 而不是 @input：骨架 textarea 在别处也会被程序性赋值
 * （loadPrompt 拉回来的那份），那种赋值不该被当成"用户改了"
 * ——所以 loadPrompt 里赋值后会立刻把标记清回 false。
 */
watch(tplText, (now, before) => {
  // 值真的变了才标记，避免同一内容重复赋值把 dirty 误置为真
  if (now !== before) tplDirty.value = true;
});
</script>

<style scoped>
/* ============ 主题设置抽屉内部样式 ============ */
/* 说明块：浅蓝底 + 左侧竖条，用来提醒"这项设置只影响后续抽取" */
.stp-tip {
  font-size: 13px;
  line-height: 1.75;
  color: #35507a;
  background: #f2f7ff;
  border-left: 3px solid #4fa3ff;
  border-radius: 6px;
  padding: 10px 12px;
  margin-bottom: 12px;
}
.stp-tip code {
  background: #e3edff;
  padding: 1px 5px;
  border-radius: 3px;
  font-family: Consolas, Monaco, monospace;
}

/* ---- 抽取提示词 tab 的三段式布局（① 素材 ② 骨架 ③ 预览） ---- */
.stp-sec {
  margin-bottom: 14px;
  padding-bottom: 12px;
  border-bottom: 1px dashed #e3e9f2;
}
.stp-sec-title {
  font-size: 13px;
  font-weight: 700;
  color: #0f1a2a;
  margin-bottom: 8px;
}
.stp-alert { margin-bottom: 8px; }
.stp-alert :deep(.el-alert__content) { font-size: 12.5px; line-height: 1.65; }
/* 「关系类型偏好 / 抽取风格」并排两列 */
.stp-two {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
  margin-top: 8px;
}
.stp-lab {
  font-size: 12px;
  color: #6b7a8f;
  margin-bottom: 4px;
}
.stp-collapse { margin-bottom: 12px; }
.stp-collapse :deep(.el-collapse-item__header) { font-size: 13px; }
/* 填充结果预览：深色代码块，和 LightRAG 实际读的那份长得一样 */
.stp-preview {
  background: #1e293b;
  color: #e2e8f0;
  padding: 12px;
  border-radius: 6px;
  font-size: 11.5px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 320px;
  overflow: auto;
  margin: 0;
  font-family: Consolas, Monaco, monospace;
}
/* 窄屏：并排两列改成一列，否则两个 textarea 各剩 150px 宽 */
@media (max-width: 720px) {
  .stp-two { grid-template-columns: 1fr; }
}
/* 一行操作区 */
.stp-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.stp-hint { font-size: 12px; color: #8894a8; }
/* 数量调整：稍微加点上下留白，跟其它行区分 */
.stp-count { padding: 8px 0; }
/* 提示词/代码 textarea：等宽字体，行高紧凑，方便对齐 YAML */
.stp-code :deep(textarea) {
  font-family: Consolas, Monaco, 'Courier New', monospace;
  font-size: 12.5px;
  line-height: 1.6;
}
/* 底部按钮行 */
.stp-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 12px;
}
.stp-warn { font-size: 12px; color: #d97706; flex: 1; }

/* 子图逐行编辑器 */
.stp-sub-list { margin-top: 6px; display: flex; flex-direction: column; gap: 10px; }
.stp-sub-item {
  border: 1px solid #e3e8f2;
  border-radius: 8px;
  padding: 10px 12px;
  background: #fbfcff;
}
/* 系统子图「其他」：灰底 + 虚线边，一眼看出它不是可编辑的普通子图 */
.stp-sub-item.is-system {
  background: #f8fafc;
  border-style: dashed;
  border-color: #cbd5e1;
}
.stp-sub-item.is-system .stp-sub-idx {
  background: #e2e8f0; color: #64748b;
  font-size: 11px;
}
.stp-sub-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.stp-sub-idx {
  width: 22px; height: 22px; line-height: 22px;
  text-align: center;
  border-radius: 50%;
  background: #e8eefb;
  color: #4a67a8;
  font-size: 12px; font-weight: 700;
  flex: 0 0 auto;
}
.stp-sub-name { flex: 1; }
.stp-empty { color: #98a3b6; font-size: 13px; padding: 16px 0; text-align: center; }
</style>
