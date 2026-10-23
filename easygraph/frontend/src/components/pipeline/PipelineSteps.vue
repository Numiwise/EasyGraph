<!--
  PipelineSteps.vue —— 管线进度可视化（抽取 / 回答通用）
  ------------------------------------------------------------
  用途：把后端 PipelineStage 的阶段渲染成一条步骤进度条。

  为什么要可视化？
    LightRAG 内部的处理进度只在容器日志里，用户看不到。
    壳把"抽取"和"回答"两条流程显式建模成管线并上报阶段，
    这个组件就是把阶段画出来 —— 让用户知道"现在在做什么，还要多久"。

  数据来源：
    GET /api/pipeline/{runId}   当前阶段 + 已完成快照 + 总进度
    GET /api/pipeline/stages   阶段定义（key/label/progress）

  三种视觉状态：
    done     已完成（实心）
    current  当前阶段（高亮 + 呼吸动画）
    pending  未到达（灰）

  用法：
    <PipelineSteps :run-id="runId" kind="extract" />
-->
<template>
  <div class="pipeline-steps" v-if="runId">
    <!-- 总进度条 -->
    <div class="ps-head">
      <span class="ps-title">{{ title || '处理中' }}</span>
      <span class="ps-stage">{{ stageLabel || '排队中' }}</span>
      <span class="ps-pct">{{ progress }}%</span>
    </div>
    <el-progress
      :percentage="progress"
      :status="progressStatus"
      :stroke-width="6"
      :show-text="false"
    />

    <!-- 阶段步骤格 -->
    <ol class="ps-list">
      <li
        v-for="(s, i) in displayStages"
        :key="s.key"
        class="ps-item"
        :class="stateOf(s.key)"
      >
        <span class="ps-dot">{{ i + 1 }}</span>
        <span class="ps-label">{{ s.label }}</span>
        <span v-if="noteOf(s.key)" class="ps-note">{{ noteOf(s.key) }}</span>
      </li>
    </ol>

    <!-- 失败原因 -->
    <div v-if="failed" class="ps-error">✕ {{ error }}</div>
  </div>
</template>

<script setup>
/* ============================================================
 * PipelineSteps —— 管线步骤可视化（抽取 / 回答共用）
 * ------------------------------------------------------------
 * 被谁用：文档详情页（看抽取进度）和问答页（看回答进度）都挂这个组件，
 *   把后端上报的阶段画成一条步骤条 —— LightRAG 内部真正的进度只在容器
 *   日志里，不画出来用户就只能干等。
 * props 契约：runId（pipeline_run 主键，为空则整块不渲染）+ kind（extract /
 *   answer，决定用哪套阶段定义）；组件不 emit，状态由 usePipeline 轮询维护。
 * 空数据：runId 为空时模板 v-if 把整块收掉，页面上不留空框。
 * ============================================================ */
// 引入组合式 API：computed 派生展示状态，watch 处理 runId 换人，onMounted 处理首次启动
import { computed, watch, onMounted } from 'vue'
// 引入 pipeline 组合函数：内部负责轮询 GET /api/pipeline/{runId} 与阶段定义
import { usePipeline } from '../../composables/usePipeline'

// 声明对外 props；props 是单向数据流，子组件只读，所有状态变化都发生在 composable 里
const props = defineProps({
  // 管线运行 id；为空 = 这次没有可观测的运行，模板直接不渲染
  runId: { type: String, default: '' },
  // 管线类型：extract=抽取，answer=问答，决定拉哪一套阶段定义
  kind: { type: String, default: 'extract' },
// props 声明结束；默认值保证父组件少传也不会报错
})

// 解构 composable 的返回值；把 runId 交给它，它自己按 id 建立/维护轮询
const {
  // 状态类：当前阶段 key、阶段中文名、百分比、错误文案、标题
  status, stageLabel, progress, error, title,
  // 数据类：已完成阶段快照、完整阶段定义、是否完成、是否失败
  stages, stageDefs, done, failed,
  // 控制类：start / stop 用于 runId 变化和组件卸载时接管轮询
  start, stop,
// 传入 runId 建立这条管线的观测上下文
} = usePipeline(props.runId)

// 展示用阶段列表：优先用 /stages 的完整定义，拿不到就退回"已完成快照"
const displayStages = computed(() => {
  // 完整定义缺失时这里是空数组，下面据此决定要不要走兜底
  const defs = stageDefs.value || []
  // 有完整定义：阶段条能画出全部步骤（含还没到的灰色步骤）
  if (defs.length) return defs
  // 只有快照：至少把已完成的阶段画出来，总比一条空进度条强
  return stages.value || []
// computed 回调结束；依赖 stageDefs / stages，两者变化才重算（computed 自带缓存）
})

// 单个阶段的视觉状态：current 高亮 / done 实心 / pending 灰
function stateOf(key) {
  // 就是当前阶段：高亮 + 呼吸动画，告诉用户"卡在这一步"
  if (key === stage.value) return 'current'
  // 已完成快照里能找到这个 key，说明这一步跑过了
  const hit = (stages.value || []).some((s) => s.key === key)
  // 找到 → done；没找到 → pending（还没轮到）
  return hit ? 'done' : 'pending'
}

// 某阶段的备注（后端快照里的 note，例如"已抽取 120 个实体"）
function noteOf(key) {
  // find 只取第一条：同 key 重复上报时以第一条为准
  const hit = (stages.value || []).find((s) => s.key === key)
  // 没有备注就返回空串，模板的 v-if 会把这块省掉，不占位
  return hit && hit.note ? hit.note : ''
}

// 进度条状态色：失败红、完成绿、进行中用默认色
const progressStatus = computed(() => {
  // 失败优先：已经失败就别再显示"进行中"的蓝色，会误导用户以为还在跑
  if (failed.value) return 'exception'
  // 全部阶段完成：转绿，用户一眼知道结束了
  if (done.value) return 'success'
  // 其余情况返回空串，交给 el-progress 用主题色
  return ''
// computed 回调结束；failed / done 变化时自动重算
})

// runId 变化时重启轮询：同一页面切换文档/会话时会换 runId，组件被复用
watch(() => props.runId, (v) => {
  // 先停旧的：不停会留下一个定时器持续打旧 runId 的接口，浪费请求还会串数据
  stop()
  // 有新 id 才启动；空 id 保持停止，模板那边也不会渲染
  if (v) start(props.kind)
// 只监听 runId：同一 run 的阶段定义不会因 kind 改变而变
})

// 首次挂载：父组件常常一进来就带着 runId，watch 不会再触发，必须手动起一次
onMounted(() => {
  // 有 runId 才启动轮询；没有就什么都不做
  if (props.runId) start(props.kind)
// onMounted 回调结束
})
</script>

<style scoped>
.pipeline-steps {
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  background: var(--el-fill-color-blank);
}

.ps-head {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 8px;
  font-size: 13px;
}

.ps-title {
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.ps-stage {
  color: var(--el-color-primary);
}

.ps-pct {
  margin-left: auto;
  color: var(--el-text-color-secondary);
  font-variant-numeric: tabular-nums;
}

.ps-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 14px;
  margin: 12px 0 0;
  padding: 0;
  list-style: none;
}

.ps-item {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--el-text-color-placeholder);
}

.ps-dot {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 17px;
  height: 17px;
  border-radius: 50%;
  background: var(--el-fill-color);
  font-size: 10px;
  line-height: 1;
}

.ps-item.done {
  color: var(--el-color-success);
}
.ps-item.done .ps-dot {
  background: var(--el-color-success);
  color: #fff;
}

.ps-item.current {
  color: var(--el-color-primary);
  font-weight: 600;
}
.ps-item.current .ps-dot {
  background: var(--el-color-primary);
  color: #fff;
  animation: ps-pulse 1.2s ease-in-out infinite;
}

@keyframes ps-pulse {
  0%, 100% { box-shadow: 0 0 0 0 rgba(64, 158, 255, 0.5); }
  50% { box-shadow: 0 0 0 5px rgba(64, 158, 255, 0); }
}

.ps-note {
  color: var(--el-text-color-secondary);
  font-size: 11px;
}

.ps-error {
  margin-top: 10px;
  padding: 6px 8px;
  border-radius: 4px;
  background: var(--el-color-danger-light-9);
  color: var(--el-color-danger);
  font-size: 12px;
}
</style>