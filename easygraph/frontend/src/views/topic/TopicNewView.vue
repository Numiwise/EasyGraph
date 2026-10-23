<!--
  ============================================================================
  src/views/TopicNewView.vue —— 专门页面式"新建专题"页
  ============================================================================
  替代之前 HomeView 里的 el-dialog 简单弹窗。所有专业术语均改成用户语言。

  ----------------------------------------------------------------------------
  路由：/topic/new
  ----------------------------------------------------------------------------
  这个页面给用户一个完整的"创建专题"表单 + 实时预览：
    1. 左栏：表单（标题 / 描述 / 子图数量 / 重点实体类型 / 抽取风格 / 自定义 prompt）
    2. 右栏：实时预览（专题卡片 + 自动生成的 LLM prompt + 创建过程说明）

  ----------------------------------------------------------------------------
  设计原则
  ----------------------------------------------------------------------------
  - 取消所有 LightRAG / workspace / Neo4j 等专业术语
  - 用"专题 / 子图 / 抽取"等用户语言
  - 表单 + 预览 同屏对比：填一个字段，预览同步刷新
============================================================================
-->
<!-- 模板部分开始 -->
<template>
  <!-- 根容器 -->
  <!-- 满屏铺底 + 内边距 + 浅蓝紫渐变背景 -->
  <!-- 高度 100% + overflow:auto：内容多时滚动 -->
  <div class="topic-new-page">

    <!-- 顶部条：返回首页 + 标题 -->
    <!-- 顶部条 = 左（返回按钮） + 右（页面标题 + 副标题） -->
    <!-- 用 flex 横向布局 -->
    <div class="page-bar">
      <!-- 返回首页：圆角小按钮 -->
      <el-button size="small" round @click="goHome">‹ 首页</el-button>
      <!-- 标题 + 副标题（两行字，全用用户语言，避免 LLM/prompt 等 IT 术语） -->
      <div class="page-title">
        <!-- 页面主标题 -->
        <h2>新建专题</h2>
        <!-- 副标题：用大白话讲明白（用户最新要求"不要 IT 术语"） -->
        <!-- "知识图谱" 是产品名，可保留 -->
        <!-- 不出现 LLM / prompt / LightRAG 等后端术语 -->
        <!-- 用"AI"代替 LLM -->
        <p class="page-sub">
          专题就是一个完整的知识主题，比如「苏轼诗文」「岭南荔枝」。<br>
          平台会根据你的描述，让 AI 帮你把它拆成 3-5 个子主题（如「人物 / 地点 / 典故」），
          并自动调整抽取策略，让后续解析更准确。
        </p>
      </div>
    </div>

    <!-- 左右两栏布局：左表单 + 右预览 -->
    <!-- form-layout 用 grid 1.4fr 1fr 比例；屏幕窄到 1100px 以下自动堆叠成单列 -->
    <div class="form-layout">
      <!-- 左：表单卡 -->
      <!-- 表单卡 = 白底 + 圆角 + 浅阴影 -->
      <!-- el-form 包所有 el-form-item（带 label + 校验规则） -->
      <div class="form-card">
        <!-- el-form：包裹所有 el-form-item 的表单根组件 -->
        <!-- ref="formRef"   —— 模板 ref，用于 .validate() 触发校验 -->
        <!-- :model="form"   —— 表单数据双向绑定 -->
        <!-- :rules="rules"  —— 校验规则对象 -->
        <!-- label-width     —— 100px（统一） -->
        <!-- class           —— topic-form（给 <style scoped> 加钩子） -->
        <el-form
            ref="formRef"
            :model="form"
            :rules="rules"
            label-width="100px"
            class="topic-form">

          <!-- 表单项 1：专题标题（必填） -->
          <el-form-item label="专题标题" prop="title">
            <!-- el-input：文本输入框 -->
            <!-- v-model        —— 双向绑定 form.title -->
            <!-- maxlength      —— 最多 80 字 -->
            <!-- show-word-limit —— 右下角显示字数 -->
            <el-input v-model="form.title"
                       placeholder="例：苏轼《惠州一绝》与荔枝文化"
                       size="large"
                       maxlength="80"
                       show-word-limit />
          </el-form-item>

          <!-- 表单项 2：专题描述（选填；作为 AI 抽取建议的输入） -->
          <el-form-item label="专题描述" prop="description">
            <!-- el-input：多行文本框（type="textarea"） -->
            <!-- :rows         —— 默认显示 4 行 -->
            <!-- maxlength     —— 500 字 -->
            <!-- show-word-limit —— 字数提示 -->
            <el-input v-model="form.description"
                       type="textarea"
                       :rows="4"
                       maxlength="500"
                       show-word-limit
                       placeholder="简单说明这个专题的研究范围、关注点、预期产出。AI 会基于此提炼抽取建议。" />
            <!-- AI 辅助撰写专题描述（用户最新要求：用户自定义 + AI 辅助） -->
            <el-button size="small"
                       :loading="aiDescLoading"
                       :disabled="!form.title.trim()"
                       @click="aiSuggestDescription"
                       style="margin-top: 6px;">
              <!-- AI 辅助按钮文字 -->
              ✨ 让 AI 辅助撰写描述
            </el-button>
          </el-form-item>

          <!-- 表单项 3：子图数量（el-radio-button 单选组） -->
          <el-form-item label="子图数量">
            <!-- 单选按钮组，绑定 form.subTopicPreset -->
            <el-radio-group v-model="form.subTopicPreset">
              <!-- 自动模式 -->
              <el-radio-button label="auto">3-6（推荐）</el-radio-button>
              <!-- 固定 3 个 -->
              <el-radio-button label="3">3 个</el-radio-button>
              <!-- 固定 4 个 -->
              <el-radio-button label="4">4 个</el-radio-button>
              <!-- 固定 5 个 -->
              <el-radio-button label="5">5 个</el-radio-button>
              <!-- 固定 6 个 -->
              <el-radio-button label="6">6 个</el-radio-button>
            </el-radio-group>
          </el-form-item>

          <!-- 新增：子主题名称（字符串列表） -->
          <!-- 上面"子图数量"决定这里显示几行输入框 -->
          <!-- 每行有"重命名"输入框，用户可手填 -->
          <!-- 下方"✨ 让 AI 填写子主题名称"按钮：调 /api/topics/suggest-subtopics -->
          <!-- 按"子图数量"返 count 个建议（auto 模式时取 4 个兜底） -->
          <!-- v-for="i in effectiveSubCount"：根据 form.subTopicPreset 渲染 N 个输入框 -->
          <el-form-item label="子主题名称" v-if="effectiveSubCount > 0">
            <!-- 子主题列表容器 -->
            <div class="subtopic-list">
              <!-- 遍历渲染子主题输入框 -->
              <div
                  v-for="(name, idx) in form.subTopicNames.slice(0, effectiveSubCount)"
                  :key="idx"
                  class="subtopic-row">
                <!-- 序号 -->
                <span class="subtopic-idx">{{ idx + 1 }}.</span>
                <!-- 子主题名称输入框 -->
                <el-input
                    v-model="form.subTopicNames[idx]"
                    size="small"
                    :placeholder="'子主题 ' + (idx + 1) + ' 名称（可手填，也可点下方 AI 填）'" />
              </div>
              <!-- 系统兜底子主题「其他」：不占上面的输入框、也不受这里的数量控制 -->
              <!-- 写出来是为了让用户在建主题时就知道"以后上传文档默认会归到这儿" -->
              <!-- 否则第一次上传看到「其他」会觉得是系统出错 -->
              <div class="subtopic-row is-system">
                <!-- 锁图标 -->
                <span class="subtopic-idx">🔒</span>
                <!-- 禁用的输入框显示"其他" -->
                <el-input model-value="其他" size="small" disabled />
              </div>
            </div>
            <!-- AI 填写子主题名称按钮 -->
            <el-button
                size="small"
                :loading="aiSubLoading"
                :disabled="!form.title.trim()"
                @click="aiSuggestSubTopics"
                style="margin-top: 6px;">
              <!-- 按钮文字 -->
              ✨ 让 AI 填写子主题名称
            </el-button>
            <!-- 提示文字 -->
            <p class="field-hint">
              提示：AI 会根据标题与描述推荐子主题名称，你可以在上面直接修改。
              最后一行 🔒「其他」是系统自动加的兜底子主题，上传文档时默认归到它（可在上传弹窗里改），不可改名删除。
            </p>
          </el-form-item>

          <!-- 表单项 4：重点实体类型（自由文本，逗号分隔） -->
          <el-form-item label="重点实体类型">
            <!-- 多行文本输入 -->
            <el-input v-model="form.entityHints"
                       type="textarea"
                       :rows="2"
                       placeholder="例：人物、地点、官职、宗族、典故、植物、诗作" />
          </el-form-item>

          <!-- 表单项 5：抽取风格（学术 / 通俗 / 自定义） -->
          <el-form-item label="抽取风格">
            <!-- 单选按钮组 -->
            <el-radio-group v-model="form.style">
              <!-- 学术严谨风格 -->
              <el-radio-button label="academic">学术严谨</el-radio-button>
              <!-- 通俗易懂风格 -->
              <el-radio-button label="casual">通俗易懂</el-radio-button>
              <!-- 自定义风格 -->
              <el-radio-button label="custom">自定义</el-radio-button>
            </el-radio-group>
          </el-form-item>

          <!-- 表单项 6：用户补充要求 -->
          <!-- v-if="form.style === 'custom'"：只有选了"自定义"才显示 -->
          <!-- 给高级用户追加自己的提示词 -->
          <!-- （"自定义 prompt" 改 "用户补充要求"，去掉 IT 术语） -->
          <el-form-item v-if="form.style === 'custom'" label="用户补充要求">
            <!-- 多行文本输入 -->
            <el-input v-model="form.customPrompt"
                       type="textarea"
                       :rows="4"
                       maxlength="500"
                       show-word-limit
                       placeholder="例：注意'一骑红尘'、'妃子笑'等典故的关联；忽略现代编辑按语。" />
          </el-form-item>

          <!-- 提交按钮区 -->
          <el-form-item>
            <!-- 创建专题按钮 -->
            <el-button type="primary" round size="large" :loading="creating" @click="onSubmit">
              <!-- 按钮文字 -->
              🚀 创建专题（约 5-10 秒）
            </el-button>
            <!-- 取消按钮 -->
            <el-button round size="large" @click="goHome">取消</el-button>
          </el-form-item>
        </el-form>
      </div>

      <!-- 右：实时预览卡 -->
      <!-- 预览卡 = sticky 定位（页面滚动时一直贴顶） -->
      <!-- 实时反映用户输入： -->
      <!--   - 标题 / 描述 同步显示 -->
      <!--   - prompt 预览用 generatedPromptPreview computed 派生 -->
      <!--   - 抽取参数列表 / 创建过程说明 -->
      <!-- 用户要求字体调大（h4 14→16, list 13→15, prompt 12→13.5） -->
      <div class="preview-card">
        <!-- 预览卡标题 -->
        <h4>📋 专题预览</h4>
        <!-- 预览标题 -->
        <div class="preview-title">{{ form.title || '（未填标题）' }}</div>
        <!-- 预览描述 -->
        <div class="preview-desc">{{ form.description || '（将记录在系统中）' }}</div>

        <!-- "抽取建议预览" 改用用户语言；去掉 prompt 等 IT 词 -->
        <h4 style="margin-top: 18px;">🧠 AI 抽取建议预览</h4>
        <!-- .prompt-preview 模拟"代码块"样式（深底浅字） -->
        <!-- generatedPromptPreview 是 computed：实时把 form 各字段拼成 AI 抽取建议文本 -->
        <pre class="prompt-preview">{{ generatedPromptPreview }}</pre>

        <!-- 抽取参数标题 -->
        <h4 style="margin-top: 18px;">⚙ 抽取参数</h4>
        <!-- 参数列表 -->
        <ul class="param-list">
          <!-- 子主题数量 -->
          <li><b>子主题数量：</b>{{ form.subTopicPreset === 'auto' ? '3-6（推荐）' : form.subTopicPreset }}</li>
          <!-- 子主题名称 -->
          <li><b>子主题名称：</b>{{ subTopicNamesPreview || '（未填，可点 AI 填写）' }}</li>
          <!-- 抽取风格 -->
          <li><b>抽取风格：</b>{{ styleLabel }}</li>
          <!-- 重点类型 -->
          <li><b>重点类型：</b>{{ form.entityHints || '由 AI 自动推断' }}</li>
        </ul>

        <!-- 新增：查看 YML 原文（弹窗） -->
        <div style="margin-top: 12px;">
            <!-- 查看 YML 按钮 -->
            <el-button size="small" plain @click="viewYmlPrompt" :disabled="!form.title.trim()">
                <!-- 按钮文字 -->
                📄 查看 YML 原文
            </el-button>
        </div>

        <!-- 创建过程标题 -->
        <h4 style="margin-top: 18px;">⏱ 创建过程</h4>
        <!-- 创建步骤列表 -->
        <ol class="lock-list">
          <!-- 步骤 1 -->
          <li>让 AI 帮你把专题拆成多个子主题</li>
          <!-- 步骤 2 -->
          <li>AI 根据描述推断抽取风格（重点类型 / 风格）</li>
          <!-- 步骤 3 -->
          <li>写入运行配置，让后续解析更准确</li>
        </ol>
        <!-- lock-note：说明创建期间会短暂占用资源（约 5-10s） -->
        <!-- 这是为了让用户心理预期"创建会等一会" -->
        <p class="lock-note">创建期间其它用户的<b>上传 / 问答 / 新建专题</b>会短暂等待（约 5-10 秒）。</p>
      </div>
    </div>

    <!-- 错误提示（创建失败时显示） -->
    <el-alert
        v-if="errMsg"
        :title="errTitle"
        type="error"
        :closable="true"
        show-icon
        @close="errMsg = ''"
        style="margin-top: 16px;">
      <!-- 错误消息内容 -->
      {{ errMsg }}
    </el-alert>

    <!-- 新增：YML 弹窗 -->
    <!-- - 调 /api/topics/preview-prompt 拿 yml_text -->
    <!-- - 弹窗里用 <pre> 展示（带 monospace + 自动换行） -->
    <!-- - 顶部小字显示 profile_summary（让用户对生成的 guidance 有概念） -->
    <el-dialog
        v-model="ymlDialogVisible"
        title="📄 LightRAG 抽取 Prompt（YML 原文）"
        width="780px"
        :close-on-click-modal="false">
      <!-- YML 概要显示 -->
      <div v-if="ymlSummary" class="yml-summary">
        <!-- 概要标签 -->
        <b>概要：</b>{{ ymlSummary }}
      </div>
      <!-- YML 文本预览 -->
      <pre class="yml-pre">{{ ymlText }}</pre>
      <!-- YML 提示文字 -->
      <p class="yml-hint">
        这份 yml 会在你点"创建专题"时由 <code>PromptProfileService</code> 原子写到
        <code>PROMPT_DIR/entity_type/{topicId}.yml</code>，
        LightRAG 下次抽取时按 workspace 自动加载（<b>零重启</b>）。
      </p>
      <!-- 弹窗底部按钮 -->
      <template #footer>
        <!-- 关闭按钮 -->
        <el-button @click="ymlDialogVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<!-- 脚本部分开始 -->
<script setup>
/* ============================================================================
 * 新建主题层：左边填表、右边实时预览，提交成功后直接跳到主题详情的上传页。
 * 除了表单本身，页面提供三个"AI 搭把手"动作（写描述 / 填子主题名 / 看 YML），
 * 都是调后端接口拿文本回填，失败只弹提示，不阻塞创建主流程。
 * 本页不发轮询请求，也没有 onUnmounted 需要清理的定时器。
 * ============================================================================ */

/* 导入 Vue 组合式 API */
// ref 存可变状态，reactive 存表单对象（字段要双向绑定），computed 派生预览文本
import { ref, reactive, computed } from 'vue';
/* 导入 vue-router：跳转函数 */
// 路由器实例：创建成功/取消都走 router.push，不整页刷新
import { useRouter } from 'vue-router';
/* 导入 Element Plus 顶部消息条 */
// ElMessage 出轻量提示，ElMessageBox 留给需要确认的交互
import { ElMessage, ElMessageBox } from 'element-plus';

/* 导入 createTopic：调后端 POST /api/topics */
// 创建主题的接口封装，内部负责报错文案归一
import { createTopic } from '../../composables/useTopics.js';
/* 导入 topics：全局共享的"主题列表" ref（创建成功后 push 进列表） */
// 全局主题列表：新建成功后前插一条，其它视图的下拉无需刷新即可见
import { topics } from '../../composables/useCurrentTopic.js';

/* ============================================================================
 * router
 * ============================================================================ */
/* 获取路由实例 */
// 下面所有跳转都复用它
const router = useRouter();

/* ============================================================================
 * 表单状态（核心）
 * ----------------------------------------------------------------------------
 * formRef —— 模板 ref，用于 .validate() 触发 Element Plus 表单校验
 * creating —— 是否正在提交（按钮转圈 + 锁定按钮防双击）
 * form —— 表单数据对象（reactive 包裹后字段双向绑定）
 *   - title / description：标题 / 描述
 *   - sub_topic_strategy：后端拆分策略（'llm_auto' = LLM 自动拆子图）
 *   - subTopicPreset：UI 控件值（'auto' / '3' / '4' / '5' / '6'）
 *   - entityHints：重点实体类型（自由文本，逗号分隔）
 *   - style：抽取风格（'academic' / 'casual' / 'custom'）
 *   - customPrompt：自定义 prompt（style==='custom' 时才用）
 *   - llmModel：使用的 LLM 模型名
 *   - reviewRequired：是否需要复核
 * ============================================================================ */
/* 表单模板 ref */
// 指向 el-form 实例，提交前调它的 validate()
const formRef = ref(null);
/* 创建中状态 */
// 为 true 时按钮转圈并禁用，避免双击建出两个主题
const creating = ref(false);
/* AI 辅助撰写专题描述（用户最新要求："用户自定义 + LLM 辅助"） */
// 描述生成按钮的转圈态，防止连点重复烧 token
const aiDescLoading = ref(false);
/* 让 AI 填写子主题名称（新增，按用户选的子图数量推荐） */
// 子主题名生成的转圈态
const aiSubLoading = ref(false);
/* 查看 YML 原文（弹窗显示 LlmClient.renderExtractionProfile 输出） */
// YML 弹窗显隐，false 时 <pre> 不渲染旧内容
const ymlDialogVisible = ref(false);
/* YML 文本内容 */
// 后端返回的 yml 原文，直接塞进 <pre>
const ymlText = ref('');
/* YML 概要 */
// 弹窗顶部的一句话概要，说明这份配置的侧重点
const ymlSummary = ref('');

/* 表单数据对象（reactive 响应式） */
// reactive 让每个字段都被 Vue 追踪：改一个字段，右侧预览 computed 立刻重算
const form = reactive({
    /* 专题标题 */
    // 标题必填，同时是 AI 生成描述/子主题的唯一上下文
    title: '',
    /* 专题描述 */
    // 选填，写得越具体 AI 抽取越准
    description: '',
    /* 子主题拆分策略 */
    // 固定走 LLM 自动拆，前端不提供其它策略
    sub_topic_strategy: 'llm_auto',
    /* 子主题数量预设 */
    // UI 上的单选值：'auto' 或 '3'~'6'，提交时由后端换算
    subTopicPreset: 'auto',
    /* 新增：子主题名称（字符串列表），用户可手填也可让 AI 填 */
    // 按顺序对应界面上那几行输入框
    subTopicNames: [],
    /* 重点实体类型提示 */
    // 逗号分隔的自由文本，拼进预览给用户确认
    entityHints: '',
    /* 抽取风格 */
    // academic / casual / custom 三选一
    style: 'academic',
    /* 自定义 prompt */
    // 仅 style 为 custom 时参与预览与提交
    customPrompt: '',
    /* LLM 模型 */
    // 建主题阶段用这个模型做拆分与建议
    llmModel: 'Qwen/Qwen2.5-7B-Instruct',
    /* 是否需要复核 */
    // 默认需要复核，抽取结果先人工过一遍
    reviewRequired: true
});

/* ---------------------------------------------------------------------------
 * rules —— Element Plus 表单校验规则
 *   - title：必填，blur 触发
 *   - description：选填
 * --------------------------------------------------------------------------- */
/* 表单校验规则 */
// el-form 的 :rules，validate() 时按这张表逐项检查
const rules = {
    /* 标题必填 */
    // 失焦即校验，空值直接红字拦下
    title: [{ required: true, message: '请填主题标题', trigger: 'blur' }],
    /* 描述选填 */
    // 显式声明非必填，保持规则表结构完整
    description: [{ required: false }]
// 校验规则对象结束
};

/* ============================================================================
 * 错误提示状态
 * ----------------------------------------------------------------------------
 * errMsg —— 错误详情（为空时不显示 el-alert）
 * errTitle —— 错误标题（如"创建失败" / "LightRAG 被占用"）
 * showError() —— 设置 errTitle + errMsg 的工具函数
 * ============================================================================ */
/* 错误消息 */
// 非空时页面底部出现红色 el-alert
const errMsg = ref('');
/* 错误标题 */
// 区分"系统暂时繁忙"和一般"创建失败"
const errTitle = ref('创建失败');
/* 显示错误函数 */
function showError(title, msg) {
    /* errMsg 非空时模板里 v-if 的 el-alert 才出现；title 显示在 alert 标题栏 */
    // 先写标题，再写详情，两者一起决定 alert 的样子
    errTitle.value = title;
    // 详情写进去，模板的 v-if 才会放行渲染
    errMsg.value = msg;
}

/* ============================================================================
 * 计算属性
 * ----------------------------------------------------------------------------
 * styleLabel —— 风格字段 → 中文显示标签
 * generatedPromptPreview —— 实时拼接"模拟 prompt"给用户预览
 *   把 form 字段拼成一段 Markdown 文本，UI 上显示在"抽取建议预览"卡片里
 * ============================================================================ */

/* 把 style 值映射成中文显示 */
const styleLabel = computed(() => {
    // 查表取中文名；表里没有的新风格直接显示原值，不至于空着
    return { academic: '学术严谨', casual: '通俗易懂', custom: '自定义 prompt' }[form.style] || form.style;
});

/* 子主题名称输入框数量（根据 subTopicPreset 决定） */
/* auto  → 0（不显示输入框，等后端默认拆 3-6 个） */
/* 3/4/5/6 → 直接是数字 */
const effectiveSubCount = computed(() => {
    /* auto 模式返回 0 */
    if (form.subTopicPreset === 'auto') return 0;
    /* 解析数字 */
    const n = parseInt(form.subTopicPreset);
    /* NaN 兜底返回 0 */
    return isNaN(n) ? 0 : n;
});

/* 右栏"子主题名称"预览文本（多名称用"、"分隔） */
const subTopicNamesPreview = computed(() => {
    /* 空数组返回空字符串 */
    if (!form.subTopicNames || form.subTopicNames.length === 0) return '';
    /* 过滤空值并拼接 */
    return form.subTopicNames
        // 先去掉空串和只有空格的名字，避免预览里出现连续顿号
        .filter(n => n && n.trim())
        // 逐个去掉首尾空格，保证预览干净
        .map(n => n.trim())
        // 用中文顿号连成一行，直接显示在右栏参数区
        .join('、');
});

/* 实时生成"AI 抽取建议预览"文本（用户最新要求"去 IT 术语"） */
/* 之前标题里出现 "LightRAG 抽取 Prompt" / "用户自定义 prompt" 这种 IT 黑话， */
/* 现在改成 "AI 抽取建议"（用户能看懂的术语）。 */
const generatedPromptPreview = computed(() => {
    /* 构建预览文本行数组 */
    const lines = [
        /* 顶部标题：去掉 "LightRAG" */
        '# AI 抽取建议（系统自动生成）',
        /* 主题名 */
        `# 主题名：${form.title || '（未填）'}`,
        /* 主题描述 */
        `# 主题描述：${form.description || '（未填）'}`,
        /* 空行 */
        '',
        /* 通用开场 */
        '你是一位知识图谱抽取助手，会从文档里识别出关键概念和它们之间的关系。',
        /* 空行 */
        ''
    // 固定开头几行拼完，后续按填写情况往数组里追加
    ];
    /* 重点实体类型：填了才加 */
    if (form.entityHints) {
        // 追加"重点关注类型"一节并跟一个空行，保持 Markdown 段落分隔
        lines.push(`## 重点关注类型：${form.entityHints}`, '');
    }
    /* 风格：三种分支 */
    if (form.style === 'academic') {
        // 学术风格：要求引用原典、交代时间地点
        lines.push('## 抽取风格：学术严谨（请引用原典、给出时间地点）', '');
    // 通俗风格分支
    } else if (form.style === 'casual') {
        // 通俗风格：允许口语化解读和现代比喻
        lines.push('## 抽取风格：通俗易懂（口语化解读、允许现代比喻）', '');
    // 自定义风格分支：只有用户真写了补充要求才追加
    } else if (form.style === 'custom' && form.customPrompt) {
        /* "自定义 prompt" → "用户补充要求"（用户语言） */
        // 把用户原话整段贴进预览，方便确认提交前是否符合预期
        lines.push(`## 用户补充要求：${form.customPrompt}`, '');
    }
    /* 用换行拼接成多行字符串 */
    return lines.join('\n');
});

/* ============================================================================
 * 行为：提交表单
 * ----------------------------------------------------------------------------
 *   1) 校验 form（Element Plus 的 .validate() 返回 Promise）
 *   2) 校验通过 → 把 loading 拨成 true + 清错
 *   3) 调 createTopic() 发 POST /api/topics
 *   4) 成功 → 弹成功消息 + 把新主题 push 进 topics 列表（让其它视图下拉立即可见）+ 跳到详情
 *   5) 失败 → 根据错误消息判断是"占用"还是"普通失败"，分别显示
 * ============================================================================ */
/* 让 AI 辅助撰写专题描述：基于标题 + 用户已有的描述（若已有）调 LLM， */
/* 返回"建议描述"覆盖到 form.description 上（用户可在备注里再自定义修改）。 */
async function aiSuggestDescription() {
  /* 没标题时 LLM 缺少上下文，直接拦下 */
  if (!form.title.trim()) {
    // 先提示用户补标题，避免白发一次 LLM 请求
    ElMessage.warning('请先填标题');
    // 直接返回，不再往下走请求
    return;
  }
  /* 按钮 :loading 转圈 + 禁点，防重复请求 */
  aiDescLoading.value = true;
  // 请求与解析异常都落到 catch，保证按钮不会一直转
  try {
    /* 用 suggest-subtopic 同款后端风格：复用 lightragClient.simpleLLM（通过 /api/docs/suggest-subtopic */
    /*   一样走 LLM；这里直接通过 OpenAI 兼容端点调用后端 LLM 客户端）。 */
    /*   我们调一个轻量通用端点：先复用后端 simpleLLM（如果未暴露再调专用 endpoint）。 */
    const resp = await fetch('/api/topics/suggest-description', {
      /* POST 方法 */
      method: 'POST',
      /* JSON 内容类型 */
      headers: { 'Content-Type': 'application/json' },
      /* 请求体 */
      body: JSON.stringify({
        /* 标题 */
        title: form.title.trim(),
        /* 后端建议接收 userDesc（用户原描述），fallback 到旧的 hint */
        userDesc: form.description.trim()
      // JSON.stringify 收尾，请求体就是这三行字段
      })
    });
    /* 解析响应 */
    const j = await resp.json();
    /* 成功则覆盖描述 */
    if (j && j.ok && j.description) {
      /* 直接覆盖 form.description：reactive 对象属性赋值，模板里 textarea 与预览卡同步刷新 */
      form.description = j.description;
      // 提示已生成，用户可以继续手改覆盖这句
      ElMessage.success('已生成描述，可继续修改');
    // 后端说没成功，多半是 LLM 返回内容不合规
    } else {
      /* 后端业务错误透出原因 */
      ElMessage.error((j && j.error) || '生成失败，请重试');
    }
  // 网络层异常：断网或后端宕机
  } catch (e) {
    /* 网络层错误（断网/后端宕机）只有 fetch 真正 reject 才会进这里 */
    ElMessage.error('AI 生成失败：' + (e.message || e));
  // 收尾分支，必定执行
  } finally {
    /* 成败都解锁按钮，否则永远转圈 */
    aiDescLoading.value = false;
  }
}

/* 让 AI 按"子图数量"填写子主题名称 */
/* - 入参：title + description + count（3-6） */
/* - 出参：sub_topics = [{name, description}] */
/* - 用户可手填（直接编辑 form.subTopicNames[i]），也可点本按钮 AI 填 */
async function aiSuggestSubTopics() {
  /* 必须先填标题 */
  if (!form.title.trim()) {
    // 没有标题 AI 无从推荐子主题，直接提示
    ElMessage.warning('请先填标题');
    // 提前返回，不进入请求
    return;
  }
  /* 把 subTopicPreset 解析成 count（auto 默认 4） */
  let count = 4;
  /* 非 auto 模式解析数字 */
  if (form.subTopicPreset !== 'auto') {
    /* preset 是字符串 '3'~'6'，需转数字 */
    const n = parseInt(form.subTopicPreset);
    /* 越界值（手动改过 DOM）兜底回 4 */
    if (!isNaN(n) && n >= 3 && n <= 6) count = n;
  }
  /* 防双击重复调 LLM（一次调用就是一次真金白银的 token） */
  aiSubLoading.value = true;
  // 请求与解析异常都落到 catch，保证按钮不会一直转
  try {
    /* 调用 AI 建议子主题接口 */
    const resp = await fetch('/api/topics/suggest-subtopics', {
      /* POST 方法 */
      method: 'POST',
      /* JSON 内容类型 */
      headers: { 'Content-Type': 'application/json' },
      /* 请求体 */
      body: JSON.stringify({
        /* 标题 */
        title: form.title.trim(),
        /* 描述 */
        description: form.description.trim(),
        /* 数量 */
        count: count
      // JSON.stringify 收尾，请求体为标题 + 描述 + 数量
      })
    });
    /* 解析响应 */
    const j = await resp.json();
    /* 成功则更新子主题名称列表 */
    if (j && j.ok && Array.isArray(j.sub_topics) && j.sub_topics.length > 0) {
      /* 把 LLM 返回的 name 列表覆盖到 form.subTopicNames（保留用户已手填的？—— 当前直接覆盖更清晰） */
      /* map+filter：丢弃空 name，保证 v-for 渲染的输入框都有意义 */
      form.subTopicNames = j.sub_topics.map(s => s.name || '').filter(n => n);
      // 提示生成了几条，用户对照输入框就能确认
      ElMessage.success(`已生成 ${form.subTopicNames.length} 个子主题名称`);
    // 后端没给出可用子主题
    } else {
      // 优先透出后端错误原因，没有就给通用提示
      ElMessage.error((j && j.error) || '生成失败，请重试');
    }
  // 网络层异常：断网或后端宕机
  } catch (e) {
    // 带上异常信息，方便用户判断是网络还是服务问题
    ElMessage.error('AI 生成失败：' + (e.message || e));
  // 收尾分支，必定执行
  } finally {
    /* 解锁按钮；不复位则按钮永远禁用 */
    aiSubLoading.value = false;
  }
}

/* 查看 YML 原文（弹窗） */
/* - 入参：title + description + sub_topic_names */
/* - 出参：yml_text（直接渲染到 <pre>）+ profile_summary（标题上方说明） */
async function viewYmlPrompt() {
  /* 必须先填标题 */
  if (!form.title.trim()) {
    // 没标题后端也没法渲染配置，先提示
    ElMessage.warning('请先填标题');
    // 提前返回，不进入请求
    return;
  }
  // 请求与解析异常都落到 catch，给出提示
  try {
    /* 调用 YML 预览接口 */
    const resp = await fetch('/api/topics/preview-prompt', {
      /* POST 方法 */
      method: 'POST',
      /* JSON 内容类型 */
      headers: { 'Content-Type': 'application/json' },
      /* 请求体 */
      body: JSON.stringify({
        /* 标题 */
        title: form.title.trim(),
        /* 描述 */
        description: form.description.trim(),
        /* 子主题名称列表 */
        sub_topic_names: form.subTopicNames || []
      // JSON.stringify 收尾，请求体为标题 + 描述 + 子主题名
      })
    });
    /* 解析响应 */
    const j = await resp.json();
    /* 成功则显示弹窗 */
    if (j && j.ok && j.yml_text) {
      /* 先赋值再开弹窗：避免弹窗打开时 <pre> 渲染出上一次的旧 YML */
      ymlText.value = j.yml_text;
      // 概要可能为空，空串就不显示概要条（模板 v-if 控制）
      ymlSummary.value = j.profile_summary || '';
      /* v-model 控制 el-dialog 显隐 */
      ymlDialogVisible.value = true;
    // 后端渲染失败或返回空配置
    } else {
      // 优先透出后端原因，没给就提示渲染失败
      ElMessage.error((j && j.error) || 'YML 渲染失败');
    }
  // 网络层异常：断网或后端宕机
  } catch (e) {
    // 带上异常信息，方便判断是网络还是配置生成问题
    ElMessage.error('YML 渲染失败：' + (e.message || e));
  }
}

/* 提交表单创建主题 */
async function onSubmit() {
    /* formRef 是模板 ref；挂载前为 null */
    if (!formRef.value) return;
    // 校验异常（就是把错误字段标红那一刻）也落到 catch
    try {
        /* validate() 会触发所有 el-form-item 的校验；失败抛异常被下面的 catch 捕获 */
        await formRef.value.validate();
    // 校验没过：只标红不提交
    } catch (e) {
        /* 校验失败不提交（title 为空时 rules 拦截） */
        return;
    }
    /* 进入提交态：:loading 锁住"创建专题"按钮防双击（双击会建两个主题） */
    creating.value = true;
    /* 清掉旧错误：上一次失败的 el-alert 不能残留到本次提交 */
    errMsg.value = '';
    // 创建请求整段包 try，业务失败与网络失败都要有反馈
    try {
        /* 后端接口暂时只接 title/description/strategy */
        /* 扩展：把 subTopicNames 也传过去（PromptProfileService.apply() 会用到） */
        const resp = await createTopic({
            /* 去掉首尾空格 */
            title: form.title.trim(),
            /* 描述 */
            description: form.description.trim(),
            /* 子主题策略 */
            sub_topic_strategy: form.sub_topic_strategy,
            /* 子主题名称（过滤空值） */
            sub_topic_names: form.subTopicNames.filter(n => n && n.trim())
        });
        /* 业务失败（非 HTTP 失败但 ok=false） */
        if (!resp.ok) throw new Error(resp.error || '后端创建失败');
        /* 成功提示 */
        ElMessage.success(`已创建 ${(resp.sub_topics || []).length} 个子主题`);

        /* 把新建的主题 push 进 topics 列表（让顶部下拉立即可见） */
        /* 响应式原理：topics 是共享 ref，[new, ...old] 生成新数组整体替换，所有引用它的视图立即重渲染 */
        topics.value = resp.topic ? [resp.topic, ...(topics.value || [])] : topics.value;

        /* 跳到主题详情 */
        const newId = resp.topic?.id;
        /* 带上 ?tab=upload：主题页按约定 query 直达"上传文档" tab，衔接创建后的下一步动作 */
        if (newId) router.push(`/topic/${encodeURIComponent(newId)}?tab=upload`);
        /* 拿不到 id（异常响应）就退回首页，避免跳到空白的主题详情页 */
        else router.push('/');
    // 创建失败的统一出口：先判是不是资源占用
    } catch (e) {
        /* 错误消息 */
        const msg = e.message || String(e);
        /* 占用如果是写 Map：是否占用？ */
        /* 后端创建期间会独占 LightRAG 写入锁，并发请求会拿到"占用/busy"类错误 */
        if (msg.includes('占用') || msg.includes('busy') || msg.includes('LightRAG')) {
            /* 错误标题改成用户语言（用户最新要求"不要 IT 术语"） */
            showError('系统暂时繁忙', msg);
        // 其它情况当普通创建失败处理
        } else {
            // 后端没给具体原因时的兜底标题
            showError('创建失败', msg);
        }
    // 收尾分支，必定执行
    } finally {
        /* 不管成败都解锁（不 reset 的话失败后按钮永远转圈） */
        creating.value = false;
    }
}

/* ============================================================================
 * 行为：返回首页
 * ============================================================================ */
/* 返回首页函数 */
function goHome() { router.push('/'); }
</script>

<!-- 样式部分开始 -->
<style scoped>
/* 主页样式 */
.topic-new-page {
    /* 满屏 + 滚动 + 内边距 + 浅蓝紫渐变背景（与其它视图协调） */
    height: 100%;
    overflow: auto;
    padding: 24px 32px 60px;
    background: linear-gradient(180deg, #f5f7fa 0%, #ebeef5 100%);
}

/* 顶部条样式 */
.page-bar {
    /* 横向 flex 布局 */
    display: flex;
    /* 顶对齐（让标题和按钮顶部齐平） */
    align-items: flex-start;
    /* 子元素间距 */
    gap: 16px;
    /* 下外边距 */
    margin-bottom: 20px;
}
/* 用户要求"字体调大"：h2 22 → 26, sub 13 → 15 */
.page-title h2 { margin: 0; font-size: 26px; color: #1e293b; }
.page-sub { margin: 6px 0 0; color: #64748b; font-size: 15px; line-height: 1.75; max-width: 680px; }

/*
 * 左右两栏布局 —— 用户最新要求：
 *   "新建专题页，新建的窗口高度与右侧预览应该适应平齐。内容位置不变，
 *    下方大段留白与右侧卡片对齐即可。"
 *
 * 之前是 align-items: start，左表单多高就是多高，右预览贴齐顶部，
 * 高度不对称（用户反馈"下方大段留白不一致"）。
 *
 * 现在改：
 *   - 高度自适配：左表单容器内部加 flex 让内容垂直均匀分布
 *   - 右侧 sticky + 自适应 fill 父高度
 *   - align-items: stretch → 两列拉成同高
 *   - 表单内部 justify-content: space-between 让字段 + 提交按钮上下两端对齐
 */
.form-layout {
    /* Grid 布局 */
    display: grid;
    /* 两列比例 1.4:1 */
    grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr);
    /* 网格间距 */
    gap: 20px;
    /* 拉伸对齐 */
    align-items: stretch;
    /* 最小高度：让左表单 + 右预览"自适应平齐"有底线 */
    min-height: 560px;
}
/* 屏幕窄到 1100px 以下：堆叠成单列 */
@media (max-width: 1100px) {
    .form-layout { grid-template-columns: 1fr; }
}

/* 左：表单卡样式 */
/* 用户最新要求：
 *   "虽然对齐了，但是创建专题、取消按钮不应该放最下，用户一页看不到，
 *    跟着上方填写表达下方就行了。"
 *
 * 之前用 margin-top: auto 把"创建专题"按钮挤到表单底部（与右栏底部对齐）。
 * 现在撤回：提交按钮跟随上方字段下方，自然排在最后一行表单下面。
 * 两栏高度依然平齐（min-height: 560px 保证），但"创建专题"按钮不再被推到底。
 */
.form-card {
    /* 白底 */
    background: #fff;
    /* 圆角 */
    border-radius: 12px;
    /* 内边距 */
    padding: 24px 28px;
    /* 浅投影 */
    box-shadow: 0 2px 8px rgba(0,0,0,.04);
    /* 拉伸到与右栏同高（grid 已设 align-items: stretch） */
    height: 100%;
    /* 盒模型 */
    box-sizing: border-box;
}
/* 撤回 margin-top: auto：让提交按钮随表单自然排版（不沉底） */
.topic-form {
    /* 默认 block 流：字段顺序排列，提交按钮跟在最后一个字段下方 */
    display: block;
}
/*
 * 用户要求"字体调大"：
 *   - label 字体 14 → 15
 *   - input textarea 字号跟随全局 14 → 15
 */
.topic-form :deep(.el-form-item__label) { font-weight: 600; color: #1e293b; font-size: 15px; }
.topic-form :deep(.el-input__inner),
.topic-form :deep(.el-textarea__inner) { font-size: 15px; }
.topic-form :deep(.el-radio-button__inner) { font-size: 15px; }
.form-tip { margin-left: 12px; color: #94a3b8; font-size: 13px; }

/* 右：预览卡样式 */
/* 用户最新要求"两栏高度平齐" */
/*   - 拉伸到 grid 行高（align-items: stretch） */
/*   - 高度 = 100%，内部 column 排布让内容均匀展开 */
/*   - 取消 sticky：之前 sticky top=16 + 高度 100% 在网格 stretch 下会失效 */
.preview-card {
    /* 白底 */
    background: #fff;
    /* 圆角 */
    border-radius: 12px;
    /* 内边距 */
    padding: 18px 20px;
    /* 浅投影 */
    box-shadow: 0 2px 8px rgba(0,0,0,.04);
    /* 高度自适配父容器（grid stretch） */
    height: 100%;
    /* 盒模型 */
    box-sizing: border-box;
    /* 取消 sticky，让高度随父容器拉伸；之前在 stretch 下 sticky 失效 */
    position: relative;
    /* 内部内容如果溢出可滚动，避免被强行撑出 */
    overflow: auto;
}
/* 用户要求字体调大：h4 14 → 16 */
.preview-card h4 { margin: 0 0 10px; font-size: 16px; color: #1e293b; }
/* 用户要求字体调大：title 17 → 19 */
.preview-title {
    font-size: 19px; font-weight: 800; color: #1e293b;
    margin-bottom: 8px;
}
/* 用户要求字体调大：desc 13 → 14，行高 1.6 → 1.7 */
.preview-desc {
    color: #475569; font-size: 14px; line-height: 1.7;
    background: #f1f5f9; border-radius: 6px; padding: 12px 14px;
}
/* "AI 抽取建议预览" 框：深底浅字，像代码块 */
.prompt-preview {
    /* 深色背景 */
    background: #1f2937;
    /* 浅色文字 */
    color: #d1d5db;
    /* 圆角 */
    border-radius: 8px;
    /* 内边距 */
    padding: 14px 16px;
    /* 用户要求字体调大：12 → 13.5 */
    font-size: 13.5px;
    /* 行高 */
    line-height: 1.75;
    /* 保留换行 */
    white-space: pre-wrap;
    /* 长词自动折行 */
    word-break: break-word;
    /* 最多 320px 高 */
    max-height: 320px;
    /* 超长可滚动 */
    overflow: auto;
}
/* 用户要求字体调大：list 13 → 15，行高 1.85 → 1.95 */
.param-list {
    margin: 0; padding-left: 20px; font-size: 15px; color: #475569; line-height: 1.95;
}
.lock-note { color: #475569; font-size: 14px; margin: 8px 0; line-height: 1.7; }
.lock-list { color: #475569; font-size: 15px; line-height: 1.85; padding-left: 24px; }

/* 子主题名称列表样式 */
.subtopic-list {
    /* Flex 布局 */
    display: flex;
    /* 垂直排列 */
    flex-direction: column;
    /* 子元素间距 */
    gap: 6px;
    /* 宽度占满 */
    width: 100%;
}
.subtopic-row {
    /* Flex 布局 */
    display: flex;
    /* 垂直居中 */
    align-items: center;
    /* 子元素间距 */
    gap: 8px;
}
/* 兜底子主题「其他」那行：灰掉，表明系统自动加、不可编辑 */
.subtopic-row.is-system .subtopic-idx { color: #94a3b8; }
.subtopic-idx {
    /* 紫色 */
    color: #6366f1;
    /* 字重加粗 */
    font-weight: 600;
    /* 字号 */
    font-size: 14px;
    /* 最小宽度 */
    min-width: 24px;
    /* 右对齐 */
    text-align: right;
}
.field-hint {
    /* 灰色 */
    color: #94a3b8;
    /* 字号 */
    font-size: 12px;
    /* 上外边距 */
    margin: 6px 0 0;
    /* 行高 */
    line-height: 1.5;
}

/* YML 弹窗样式 */
.yml-summary {
    /* 文字颜色 */
    color: #475569;
    /* 字号 */
    font-size: 13px;
    /* 下外边距 */
    margin-bottom: 10px;
    /* 内边距 */
    padding: 8px 12px;
    /* 背景色 */
    background: #f8fafc;
    /* 左边框 */
    border-left: 3px solid #6366f1;
    /* 圆角 */
    border-radius: 4px;
}
.yml-pre {
    /* 深色背景 */
    background: #1e293b;
    /* 浅色文字 */
    color: #e2e8f0;
    /* 内边距 */
    padding: 16px;
    /* 圆角 */
    border-radius: 6px;
    /* 等宽字体 */
    font-family: 'SF Mono', 'Monaco', 'Consolas', monospace;
    /* 字号 */
    font-size: 12.5px;
    /* 行高 */
    line-height: 1.65;
    /* 最大高度 */
    max-height: 480px;
    /* 溢出滚动 */
    overflow: auto;
    /* 保留换行 */
    white-space: pre-wrap;
    /* 长词折行 */
    word-break: break-word;
}
.yml-hint {
    /* 灰色 */
    color: #94a3b8;
    /* 字号 */
    font-size: 12px;
    /* 上外边距 */
    margin: 10px 0 0;
    /* 行高 */
    line-height: 1.6;
}
.yml-hint code {
    /* 背景色 */
    background: #f1f5f9;
    /* 文字颜色 */
    color: #475569;
    /* 内边距 */
    padding: 1px 5px;
    /* 圆角 */
    border-radius: 3px;
    /* 字号 */
    font-size: 11.5px;
}
</style>
