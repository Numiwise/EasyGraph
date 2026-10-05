<!--
  InitTrashList.vue —— 回收站列表（v3 重构抽出）
  ------------------------------------------------------------
  原 InitView.vue 的"回收站模式"块（行 27-56），独立组件。
  数据来自父组件（InitView 通过 props 传入）：
    - props: trashList / trashLoading / formatDate
    - emit: refresh / restore(row)
-->
<template>
  <div class="step-card">
    <h2>回收站（30 天内的软删除专题）</h2>
    <p class="hint">
      软删除的专题会在这里保留 30 天，过期后将由清理任务彻底删除。
      点击"恢复"可让专题重新出现在首页。
    </p>
    <el-button size="small" type="primary" :loading="trashLoading" @click="$emit('refresh')">刷新</el-button>
    <div v-if="trashList.length === 0 && !trashLoading" class="empty-trash">
      🎉 回收站是空的
    </div>
    <el-table v-else :data="trashList" stripe style="margin-top: 16px;">
      <el-table-column prop="appTitle" label="专题名" min-width="180" />
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag type="info" size="small">已删除</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="dimCount" label="维度" width="80" />
      <el-table-column prop="createdAt" label="创建时间" width="220">
        <template #default="{ row }">
          <span style="font-family: monospace;">{{ formatDate(row.createdAt) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="180" fixed="right">
        <template #default="{ row }">
          <el-button size="small" type="primary" @click="$emit('restore', row)">恢复</el-button>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<script setup>
defineProps({
  trashList:    { type: Array, required: true },
  trashLoading: { type: Boolean, default: false },
  formatDate:   { type: Function, required: true },
});

defineEmits(['refresh', 'restore']);
</script>

<style scoped>
/* 样式沿用 InitView 原 .step-card / .hint / .empty-trash（v3 重构 0 改动） */
.step-card {
  background: #ffffff;
  border-radius: 12px;
  box-shadow: 0 6px 24px rgba(20, 30, 55, .08);
  padding: 26px 28px;
  margin-bottom: 24px;
  flex: 0 0 auto;
}
.step-card h2 {
  margin: 0 0 12px;
  font-size: 17px;
  font-weight: 700;
  color: var(--text-1);
}
.step-card .hint {
  margin: 0 0 18px;
  font-size: 13px;
  color: #4a5c80;
  line-height: 1.6;
}
.step-card .empty-trash {
  text-align: center;
  padding: 60px 0;
  color: #6c7d9c;
  font-size: 16px;
  background: #f8fafd;
  border-radius: 10px;
  margin-top: 16px;
}
</style>