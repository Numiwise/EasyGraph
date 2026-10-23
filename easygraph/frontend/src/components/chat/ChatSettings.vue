<!--
  ChatSettings.vue —— 对话生成参数面板（历史轮数 / 温度 / Top-K）

  放在问答页顶部工具条里，点击"⚙ 参数"展开：
    1) 历史轮数：控制带多少轮多轮记忆（0 = 不带历史，只保留摘要）；
    2) 温度：控制回答发散程度（RAG 建议 0.2~0.5）；
    3) Top-K：最终进入提示词的原文片段条数。
  参数保存在 localStorage，刷新页面后仍生效；请求时由页面透传给后端。
-->
<template>
  <!-- popover 点击展开：面板宽 300，右对齐，避免在窄屏上超出视口 -->
  <el-popover placement="bottom-end" :width="300" trigger="click" popper-class="cs-pop">
    <!-- 触发按钮：放一个齿轮图标 + 文案，用户一眼知道能调参 -->
    <template #reference>
      <el-button size="small" class="cs-trigger" title="调整历史轮数 / 温度 / Top-K">⚙ 参数</el-button>
    </template>

    <!-- 面板主体 -->
    <div class="cs-panel">
      <!-- 标题 + 生效说明 -->
      <div class="cs-title">
        生成参数
        <span class="cs-sub">（改动即时生效，本地保存）</span>
      </div>

      <!-- 历史轮数 -->
      <div class="cs-row">
        <div class="cs-line">
          <span>历史对话轮数</span>
          <!-- 当前值用高亮显示，拖动滑块时实时变化 -->
          <b>{{ modelValue.historyTurns }} 轮</b>
        </div>
        <!-- 滑块：范围与步长来自 CHAT_LIMITS，避免两处写死不一致 -->
        <el-slider
          :model-value="modelValue.historyTurns"
          :min="limits.historyTurns.min"
          :max="limits.historyTurns.max"
          :step="limits.historyTurns.step"
          :show-tooltip="false"
          @update:model-value="v => update('historyTurns', v)" />
        <!-- 说明：给非技术用户解释默认值与 0 的语义 -->
        <div class="cs-hint">默认 8 轮（行业常见值）；0 = 不带历史，只保留摘要</div>
      </div>

      <!-- 温度 -->
      <div class="cs-row">
        <div class="cs-line">
          <span>温度</span>
          <b>{{ modelValue.temperature.toFixed(1) }}</b>
        </div>
        <el-slider
          :model-value="modelValue.temperature"
          :min="limits.temperature.min"
          :max="limits.temperature.max"
          :step="limits.temperature.step"
          :show-tooltip="false"
          @update:model-value="v => update('temperature', v)" />
        <div class="cs-hint">越低越稳、越高越发散；知识问答建议 0.2 ~ 0.5</div>
      </div>

      <!-- Top-K -->
      <div class="cs-row">
        <div class="cs-line">
          <span>Top-K 证据条数</span>
          <b>{{ modelValue.topK }} 条</b>
        </div>
        <el-slider
          :model-value="modelValue.topK"
          :min="limits.topK.min"
          :max="limits.topK.max"
          :step="limits.topK.step"
          :show-tooltip="false"
          @update:model-value="v => update('topK', v)" />
        <div class="cs-hint">重排后最终送进 LLM 的片段数；越大越全，但更耗 token</div>
      </div>

      <!-- 底部操作：一键恢复行业默认值 -->
      <div class="cs-actions">
        <el-button text size="small" @click="reset">恢复默认</el-button>
      </div>
    </div>
  </el-popover>
</template>

<script setup>
// watch：参数变化时自动写 localStorage，父组件不用重复处理持久化
import { watch } from 'vue';
// 默认值、范围、保存函数：与其它页面共用同一套约定
import { CHAT_DEFAULTS, CHAT_LIMITS, saveChatParams } from '../../composables/useChatParams.js';

// 参数对象：父组件用 v-model 绑定，组件内只读 + emit 更新（单向数据流）
const props = defineProps({
  modelValue: { type: Object, required: true },
});
// 更新事件：父组件收到后替换整个对象，触发响应式更新
const emit = defineEmits(['update:modelValue']);

// 范围常量：模板里只读
const limits = CHAT_LIMITS;

/**
 * 更新单个字段：先合并再 emit，父组件拿到的是一份完整的新对象。
 * @param {string} key historyTurns / temperature / topK
 * @param {number} value 滑块给的新值
 */
function update(key, value) {
  emit('update:modelValue', { ...props.modelValue, [key]: value });
}

/** 恢复默认：直接 emit 一份默认值的浅拷贝，避免父组件引用被共享修改。 */
function reset() {
  emit('update:modelValue', { ...CHAT_DEFAULTS });
}

// 任何参数变化都落盘：deep 监听对象内部字段，刷新后仍是用户上次的选择
watch(() => props.modelValue, (v) => saveChatParams(v), { deep: true });
</script>

<style scoped>
/* 触发按钮：与顶部其它 small 按钮视觉一致 */
.cs-trigger {
  /* 不额外加背景，跟随 Element Plus 默认样式 */
}
/* 面板内边距与字号：信息密度适中，不挤在一起 */
.cs-panel { font-size: 12.5px; color: #303133; }
/* 标题行 */
.cs-title { font-weight: 600; margin-bottom: 10px; }
/* 标题右侧的弱提示 */
.cs-sub { font-weight: 400; color: #909399; font-size: 11.5px; }
/* 每一组参数之间的间距 */
.cs-row { margin-bottom: 12px; }
/* 标签 + 当前值：左右分布 */
.cs-line { display: flex; justify-content: space-between; align-items: center; }
/* 当前值高亮 */
.cs-line b { color: #409eff; font-weight: 600; }
/* 说明文字 */
.cs-hint { color: #909399; font-size: 11.5px; line-height: 1.4; margin-top: -2px; }
/* 底部操作右对齐 */
.cs-actions { display: flex; justify-content: flex-end; }
</style>
