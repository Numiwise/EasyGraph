<!--
  TopicOverviewCards.vue —— 专题详情顶部"概览卡片"（v3 重构抽出）
  ------------------------------------------------------------
  原 TopicView.vue 的 <div class="overview"> ... </div>（行 30-47）。
  4 个数字卡片：维度数 / 已上传文件 / 工作区 / 实体。
-->
<template>
  <div class="overview">
    <div class="overview-card">
      <div class="ov-num">{{ dimCount }}</div>
      <div class="ov-lbl">维度数</div>
    </div>
    <div class="overview-card">
      <div class="ov-num">{{ totalFiles }}</div>
      <div class="ov-lbl">已上传文件</div>
    </div>
    <div class="overview-card">
      <div class="ov-num">{{ wsCount }}</div>
      <div class="ov-lbl">工作区</div>
    </div>
    <div class="overview-card">
      <div class="ov-num">{{ entityCount }}</div>
      <div class="ov-lbl">实体</div>
    </div>
  </div>
</template>

<script setup>
defineProps({
  dimCount:    { type: Number, default: 0 },
  totalFiles:  { type: Number, default: 0 },
  wsCount:     { type: Number, default: 0 },
  entityCount: { type: Number, default: 0 },
});
</script>

<style scoped>
/* 样式沿用 TopicView.vue 原 .overview / .overview-card（v3 重构 0 改动） */
.overview {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 14px;
  margin-bottom: 22px;
}
.overview-card {
  background: #ffffff;
  border-radius: 12px;
  box-shadow: 0 4px 14px rgba(20, 30, 55, .06);
  padding: 18px 16px;
  text-align: center;
}
.ov-num {
  font-size: 28px;
  font-weight: 800;
  color: var(--text-1);
  letter-spacing: -.5px;
  line-height: 1.2;
}
.ov-lbl {
  font-size: 12px;
  color: #6c7d9c;
  margin-top: 6px;
}
</style>