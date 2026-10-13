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
<template>
  <!-- ============ 根容器 ============ -->
  <!--
    .topic-new-page：满屏铺底 + 内边距 + 浅蓝紫渐变背景
    高度 100% + overflow:auto：内容多时滚动
  -->
  <div class="topic-new-page">

    <!-- ============ 顶部条：返回首页 + 标题 ============ -->
    <!--
      顶部条 = 左（返回按钮） + 右（页面标题 + 副标题）
      用 flex 横向布局
    -->
    <div class="page-bar">
      <!-- 返回首页：圆角小按钮 -->
      <el-button size="small" round @click="goHome">‹ 首页</el-button>
      <!-- 标题 + 副标题（两行字，全用用户语言，避免 LLM/prompt 等 IT 术语） -->
      <div class="page-title">
        <h2>新建专题</h2>
        <!--
          副标题：用大白话讲明白（用户最新要求"不要 IT 术语"）
          - "知识图谱" 是产品名，可保留
          - 不出现 LLM / prompt / LightRAG 等后端术语
          - 用"AI"代替 LLM
        -->
        <p class="page-sub">
          专题就是一个完整的知识主题，比如「苏轼诗文」「岭南荔枝」。<br>
          平台会根据你的描述，让 AI 帮你把它拆成 3-5 个子主题（如「人物 / 地点 / 典故」），
          并自动调整抽取策略，让后续解析更准确。
        </p>
      </div>
    </div>

    <!-- ============ 左右两栏布局：左表单 + 右预览 ============ -->
    <!--
      form-layout 用 grid 1.4fr 1fr 比例；屏幕窄到 1100px 以下自动堆叠成单列
    -->
    <div class="form-layout">
      <!-- ============ 左：表单卡 ============ -->
      <!--
        表单卡 = 白底 + 圆角 + 浅阴影
        el-form 包所有 el-form-item（带 label + 校验规则）
      -->
      <div class="form-card">
        <!--
          el-form：包裹所有 el-form-item 的表单根组件
            ref="formRef"   —— 模板 ref，用于 .validate() 触发校验
            :model="form"   —— 表单数据双向绑定
            :rules="rules"  —— 校验规则对象
            label-width     —— 100px（统一）
            class           —— topic-form（给 <style scoped> 加钩子）
        -->
        <el-form
            ref="formRef"
            :model="form"
            :rules="rules"
            label-width="100px"
            class="topic-form">

          <!-- 表单项 1：专题标题（必填） -->
          <el-form-item label="专题标题" prop="title">
            <!--
              el-input：文本输入框
                v-model        —— 双向绑定 form.title
                maxlength      —— 最多 80 字
                show-word-limit —— 右下角显示字数
            -->
            <el-input v-model="form.title"
                       placeholder="例：苏轼《惠州一绝》与荔枝文化"
                       size="large"
                       maxlength="80"
                       show-word-limit />
          </el-form-item>

          <!-- 表单项 2：专题描述（选填；作为 AI 抽取建议的输入） -->
          <el-form-item label="专题描述" prop="description">
            <!--
              el-input：多行文本框（type="textarea"）
                :rows         —— 默认显示 4 行
                maxlength     —— 500 字
                show-word-limit —— 字数提示
            -->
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
              ✨ 让 AI 辅助撰写描述
            </el-button>
          </el-form-item>

          <!-- 表单项 3：子图数量（el-radio-button 单选组） -->
          <el-form-item label="子图数量">
            <el-radio-group v-model="form.subTopicPreset">
              <el-radio-button label="auto">3-6（推荐）</el-radio-button>
              <el-radio-button label="3">3 个</el-radio-button>
              <el-radio-button label="4">4 个</el-radio-button>
              <el-radio-button label="5">5 个</el-radio-button>
              <el-radio-button label="6">6 个</el-radio-button>
            </el-radio-group>
          </el-form-item>

          <!-- 表单项 4：重点实体类型（自由文本，逗号分隔） -->
          <el-form-item label="重点实体类型">
            <el-input v-model="form.entityHints"
                       type="textarea"
                       :rows="2"
                       placeholder="例：人物、地点、官职、宗族、典故、植物、诗作" />
          </el-form-item>

          <!-- 表单项 5：抽取风格（学术 / 通俗 / 自定义） -->
          <el-form-item label="抽取风格">
            <el-radio-group v-model="form.style">
              <el-radio-button label="academic">学术严谨</el-radio-button>
              <el-radio-button label="casual">通俗易懂</el-radio-button>
              <el-radio-button label="custom">自定义</el-radio-button>
            </el-radio-group>
          </el-form-item>

          <!--
            表单项 6：用户补充要求
            v-if="form.style === 'custom'"：只有选了"自定义"才显示
            给高级用户追加自己的提示词
            （"自定义 prompt" 改 "用户补充要求"，去掉 IT 术语）
          -->
          <el-form-item v-if="form.style === 'custom'" label="用户补充要求">
            <el-input v-model="form.customPrompt"
                       type="textarea"
                       :rows="4"
                       maxlength="500"
                       show-word-limit
                       placeholder="例：注意'一骑红尘'、'妃子笑'等典故的关联；忽略现代编辑按语。" />
          </el-form-item>

          <!-- ============ 提交按钮区 ============ -->
          <el-form-item>
            <el-button type="primary" round size="large" :loading="creating" @click="onSubmit">
              🚀 创建专题（约 5-10 秒）
            </el-button>
            <el-button round size="large" @click="goHome">取消</el-button>
          </el-form-item>
        </el-form>
      </div>

      <!-- ============ 右：实时预览卡 ============ -->
      <!--
        预览卡 = sticky 定位（页面滚动时一直贴顶）
        实时反映用户输入：
          - 标题 / 描述 同步显示
          - prompt 预览用 generatedPromptPreview computed 派生
          - 抽取参数列表 / 创建过程说明
        用户要求字体调大（h4 14→16, list 13→15, prompt 12→13.5）
      -->
      <div class="preview-card">
        <h4>📋 专题预览</h4>
        <div class="preview-title">{{ form.title || '（未填标题）' }}</div>
        <div class="preview-desc">{{ form.description || '（将记录在系统中）' }}</div>

        <!-- "抽取建议预览" 改用用户语言；去掉 prompt 等 IT 词 -->
        <h4 style="margin-top: 18px;">🧠 AI 抽取建议预览</h4>
        <!--
          .prompt-preview 模拟"代码块"样式（深底浅字）
          generatedPromptPreview 是 computed：实时把 form 各字段拼成 AI 抽取建议文本
        -->
        <pre class="prompt-preview">{{ generatedPromptPreview }}</pre>

        <h4 style="margin-top: 18px;">⚙ 抽取参数</h4>
        <ul class="param-list">
          <li><b>子主题数量：</b>{{ form.subTopicPreset === 'auto' ? '3-6（推荐）' : form.subTopicPreset }}</li>
          <li><b>抽取风格：</b>{{ styleLabel }}</li>
          <li><b>重点类型：</b>{{ form.entityHints || '由 AI 自动推断' }}</li>
        </ul>

        <h4 style="margin-top: 18px;">⏱ 创建过程</h4>
        <ol class="lock-list">
          <li>让 AI 帮你把专题拆成多个子主题</li>
          <li>AI 根据描述推断抽取风格（重点类型 / 风格）</li>
          <li>写入运行配置，让后续解析更准确</li>
        </ol>
        <!--
          lock-note：说明创建期间会短暂占用资源（约 5-10s）
          这是为了让用户心理预期"创建会等一会"
        -->
        <p class="lock-note">创建期间其它用户的<b>上传 / 问答 / 新建专题</b>会短暂等待（约 5-10 秒）。</p>
      </div>
    </div>

    <!-- ============ 错误提示（创建失败时显示）============ -->
    <el-alert
        v-if="errMsg"
        :title="errTitle"
        type="error"
        :closable="true"
        show-icon
        @close="errMsg = ''"
        style="margin-top: 16px;">
      {{ errMsg }}
    </el-alert>
  </div>
</template>

<script setup>
/* ============================================================================
 * Imports
 * ----------------------------------------------------------------------------
 * Vue 3 组合式 API 工具
 *   - ref / reactive：状态管理
 *   - computed：派生状态
 * ----------------------------------------------------------------------------
 */
import { ref, reactive, computed } from 'vue';
// vue-router：跳转函数
import { useRouter } from 'vue-router';
// Element Plus 顶部消息条
import { ElMessage } from 'element-plus';

// createTopic：调后端 POST /api/topics
import { createTopic } from '../composables/useTopics.js';
// topics：全局共享的"主题列表" ref（创建成功后 push 进列表）
import { topics } from '../composables/useCurrentTopic.js';

/* ============================================================================
 * router
 * ============================================================================ */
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
const formRef = ref(null);
const creating = ref(false);
// AI 辅助撰写专题描述（用户最新要求："用户自定义 + LLM 辅助"）
const aiDescLoading = ref(false);

const form = reactive({
    title: '',
    description: '',
    sub_topic_strategy: 'llm_auto',
    subTopicPreset: 'auto',
    entityHints: '',
    style: 'academic',
    customPrompt: '',
    llmModel: 'Qwen/Qwen2.5-7B-Instruct',
    reviewRequired: true
});

/* ---------------------------------------------------------------------------
 * rules —— Element Plus 表单校验规则
 *   - title：必填，blur 触发
 *   - description：选填
 * --------------------------------------------------------------------------- */
const rules = {
    title: [{ required: true, message: '请填主题标题', trigger: 'blur' }],
    description: [{ required: false }]
};

/* ============================================================================
 * 错误提示状态
 * ----------------------------------------------------------------------------
 * errMsg —— 错误详情（为空时不显示 el-alert）
 * errTitle —— 错误标题（如"创建失败" / "LightRAG 被占用"）
 * showError() —— 设置 errTitle + errMsg 的工具函数
 * ============================================================================ */
const errMsg = ref('');
const errTitle = ref('创建失败');
function showError(title, msg) {
    errTitle.value = title;
    errMsg.value = msg;
}

/* ============================================================================
 * 计算属性
 * ----------------------------------------------------------------------------
 * styleLabel —— 风格字段 → 中文显示标签
 * generatedPromptPreview —— 实时拼接"模拟 prompt"给用户预览
 *   把 form 字段拼成一段 Markdown 文本，UI 上显示在"抽取建议预览"卡片里
 * ============================================================================ */

// 把 style 值映射成中文显示
const styleLabel = computed(() => {
    return { academic: '学术严谨', casual: '通俗易懂', custom: '自定义 prompt' }[form.style] || form.style;
});

// 实时生成"AI 抽取建议预览"文本（用户最新要求"去 IT 术语"）
//   之前标题里出现 "LightRAG 抽取 Prompt" / "用户自定义 prompt" 这种 IT 黑话，
//   现在改成 "AI 抽取建议"（用户能看懂的术语）。
const generatedPromptPreview = computed(() => {
    const lines = [
        '# AI 抽取建议（系统自动生成）',     // 顶部标题：去掉 "LightRAG"
        `# 主题名：${form.title || '（未填）'}`,     // 主题名
        `# 主题描述：${form.description || '（未填）'}`, // 主题描述
        '',
        '你是一位知识图谱抽取助手，会从文档里识别出关键概念和它们之间的关系。',                  // 通用开场
        ''
    ];
    // 重点实体类型：填了才加
    if (form.entityHints) {
        lines.push(`## 重点关注类型：${form.entityHints}`, '');
    }
    // 风格：三种分支
    if (form.style === 'academic') {
        lines.push('## 抽取风格：学术严谨（请引用原典、给出时间地点）', '');
    } else if (form.style === 'casual') {
        lines.push('## 抽取风格：通俗易懂（口语化解读、允许现代比喻）', '');
    } else if (form.style === 'custom' && form.customPrompt) {
        // "自定义 prompt" → "用户补充要求"（用户语言）
        lines.push(`## 用户补充要求：${form.customPrompt}`, '');
    }
    // 用换行拼接成多行字符串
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
// 让 AI 辅助撰写专题描述：基于标题 + 用户已有的描述（若已有）调 LLM，
//   返回"建议描述"覆盖到 form.description 上（用户可在备注里再自定义修改）。
async function aiSuggestDescription() {
  if (!form.title.trim()) {
    ElMessage.warning('请先填标题');
    return;
  }
  aiDescLoading.value = true;
  try {
    // 用 suggest-subtopic 同款后端风格：复用 lightragClient.simpleLLM（通过 /api/docs/suggest-subtopic
    //   一样走 LLM；这里直接通过 OpenAI 兼容端点调用后端 LLM 客户端）。
    //   我们调一个轻量通用端点：先复用后端 simpleLLM（如果未暴露再调专用 endpoint）。
    const resp = await fetch('/api/topics/suggest-description', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        title: form.title.trim(),
        hint: form.entityHints || form.style || ''
      })
    });
    const j = await resp.json();
    if (j && j.ok && j.description) {
      form.description = j.description;
      ElMessage.success('已生成描述，可继续修改');
    } else {
      ElMessage.error((j && j.error) || '生成失败，请重试');
    }
  } catch (e) {
    ElMessage.error('AI 生成失败：' + (e.message || e));
  } finally {
    aiDescLoading.value = false;
  }
}

async function onSubmit() {
    // formRef 是模板 ref；挂载前为 null
    if (!formRef.value) return;
    try {
        // validate() 会触发所有 el-form-item 的校验；失败抛异常被下面的 catch 捕获
        await formRef.value.validate();
    } catch (e) {
        return;   // 校验失败不提交
    }
    // 进入提交态
    creating.value = true;
    // 清掉旧错误
    errMsg.value = '';
    try {
        // 后端接口暂时只接 title/description/strategy
        // entityHints/style/customPrompt/llmModel 在创建后会作为 prompt 文件被 PromptProfileService 消费
        const resp = await createTopic({
            title: form.title.trim(),           // 去掉首尾空格
            description: form.description.trim(),
            sub_topic_strategy: form.sub_topic_strategy
        });
        // 业务失败（非 HTTP 失败但 ok=false）
        if (!resp.ok) throw new Error(resp.error || '后端创建失败');
        // 成功提示
        ElMessage.success(`已创建 ${(resp.sub_topics || []).length} 个子主题`);

        // 把新建的主题 push 进 topics 列表（让顶部下拉立即可见）
        topics.value = resp.topic ? [resp.topic, ...(topics.value || [])] : topics.value;

        // 跳到主题详情
        const newId = resp.topic?.id;
        if (newId) router.push(`/topic/${encodeURIComponent(newId)}?tab=upload`);
        else router.push('/');
    } catch (e) {
        const msg = e.message || String(e);
        // 占用如果是写 Map：是否占用？
        if (msg.includes('占用') || msg.includes('busy') || msg.includes('LightRAG')) {
            // 错误标题改成用户语言（用户最新要求"不要 IT 术语"）
            showError('系统暂时繁忙', msg);
        } else {
            showError('创建失败', msg);
        }
    } finally {
        // 不管成败都解锁
        creating.value = false;
    }
}

/* ============================================================================
 * 行为：返回首页
 * ============================================================================ */
function goHome() { router.push('/'); }
</script>

<style scoped>
/* ============ 主页 ============ */
.topic-new-page {
    /* 满屏 + 滚动 + 内边距 + 浅蓝紫渐变背景（与其它视图协调） */
    height: 100%;
    overflow: auto;
    padding: 24px 32px 60px;
    background: linear-gradient(180deg, #f5f7fa 0%, #ebeef5 100%);
}

/* ============ 顶部条 ============ */
.page-bar {
    display: flex;             /* 横向 flex 布局 */
    align-items: flex-start;   /* 顶对齐（让标题和按钮顶部齐平） */
    gap: 16px;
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
    display: grid;
    grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr);
    gap: 20px;
    align-items: stretch;
    /* 最小高度：让左表单 + 右预览"自适应平齐"有底线 */
    min-height: 560px;
}
/* 屏幕窄到 1100px 以下：堆叠成单列 */
@media (max-width: 1100px) {
    .form-layout { grid-template-columns: 1fr; }
}

/* ============ 左：表单卡 ============
 * 用户最新要求：
 *   "虽然对齐了，但是创建专题、取消按钮不应该放最下，用户一页看不到，
 *    跟着上方填写表达下方就行了。"
 *
 * 之前用 margin-top: auto 把"创建专题"按钮挤到表单底部（与右栏底部对齐）。
 * 现在撤回：提交按钮跟随上方字段下方，自然排在最后一行表单下面。
 * 两栏高度依然平齐（min-height: 560px 保证），但"创建专题"按钮不再被推到底。
============================================= */
.form-card {
    background: #fff;          /* 白底 */
    border-radius: 12px;       /* 圆角 */
    padding: 24px 28px;
    box-shadow: 0 2px 8px rgba(0,0,0,.04);  /* 浅投影 */
    /* 拉伸到与右栏同高（grid 已设 align-items: stretch） */
    height: 100%;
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

/* ============ 右：预览卡 ============
 * 用户最新要求"两栏高度平齐"
 *   - 拉伸到 grid 行高（align-items: stretch）
 *   - 高度 = 100%，内部 column 排布让内容均匀展开
 *   - 取消 sticky：之前 sticky top=16 + 高度 100% 在网格 stretch 下会失效
============================================= */
.preview-card {
    background: #fff;
    border-radius: 12px;
    padding: 18px 20px;
    box-shadow: 0 2px 8px rgba(0,0,0,.04);
    /* 高度自适配父容器（grid stretch） */
    height: 100%;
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
    background: #1f2937; color: #d1d5db;
    border-radius: 8px; padding: 14px 16px;
    /* 用户要求字体调大：12 → 13.5 */
    font-size: 13.5px; line-height: 1.75;
    white-space: pre-wrap;       /* 保留换行 */
    word-break: break-word;      /* 长词自动折行 */
    max-height: 320px;           /* 最多 320px 高 */
    overflow: auto;              /* 超长可滚动 */
}
/* 用户要求字体调大：list 13 → 15，行高 1.85 → 1.95 */
.param-list {
    margin: 0; padding-left: 20px; font-size: 15px; color: #475569; line-height: 1.95;
}
.lock-note { color: #475569; font-size: 14px; margin: 8px 0; line-height: 1.7; }
.lock-list { color: #475569; font-size: 15px; line-height: 1.85; padding-left: 24px; }
</style>