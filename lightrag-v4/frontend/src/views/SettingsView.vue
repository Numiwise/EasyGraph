<!--
  ============================================================================
  src/views/SettingsView.vue —— V4 系统状态页
  ============================================================================
  V3 SettingsView 593 行管 LLM/Embedding/FERNET_KEY/Rerank 等配置 + Fernet 加密 + 显隐 key。
  V4 配置挪到 application.yml + 环境变量（服务端管理），前端看不到 key。
  这里改成"系统状态"页：调 /api/orch/status + /api/health 看所有组件。

  ----------------------------------------------------------------------------
  关键点
  ----------------------------------------------------------------------------
  (1) Promise.all 并发：两个端点互不依赖，同时发
  (2) <pre> 显示 JSON 字符串。white-space: pre-wrap 让换行也保留
  (3) {{ health }} / {{ status }} 都会被自动 JSON.stringify 序列化
============================================================================
-->
<template>
  <div class="settings-page">
    <div class="bar">
      <el-button size="small" @click="goHome">‹ 首页</el-button>
      <h2 class="title">⚙ 系统状态</h2>
      <div class="spacer" />
      <el-button size="small" @click="loadAll" :loading="loading">🔄 刷新</el-button>
    </div>

    <div class="grid">
      <el-card class="status-card">
        <template #header>后端健康</template>
        <pre>{{ health }}</pre>
      </el-card>

      <el-card class="status-card">
        <template #header>编排 (docker / 中间件)</template>
        <pre>{{ statusText }}</pre>
      </el-card>

      <el-card class="status-card wide">
        <template #header>完整状态 JSON</template>
        <pre style="max-height:400px;overflow:auto">{{ statusText }}</pre>
      </el-card>
    </div>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue';
import { useRouter } from 'vue-router';

const router = useRouter();
const health = ref('');
const status = ref(null);
const statusText = ref('');
const loading = ref(false);

/**
 * 并发拉 /api/health + /api/orch/status。
 * Promise.all 让两个请求同时发出（比 await await await 串行快一倍）。
 */
async function loadAll() {
  loading.value = true;
  try {
    const [h, s] = await Promise.all([
      fetch('/api/health').then(r => r.json()),
      fetch('/api/orch/status').then(r => r.json())
    ]);
    // JSON.stringify(null, 2) 给前端模板用，因为 ref(null) 在模板里就是 null
    health.value = JSON.stringify(h, null, 2);
    status.value = s;
    statusText.value = JSON.stringify(s, null, 2);
  } catch (e) {
    health.value = 'Error: ' + e.message;
  } finally {
    loading.value = false;
  }
}
function goHome() { router.push('/'); }
onMounted(loadAll);
</script>

<style scoped>
.settings-page { height: 100%; overflow: auto; padding: 18px 22px; background: #f7f8fa; }
.bar { display: flex; align-items: center; gap: 12px; margin-bottom: 12px; }
.title { margin: 0; font-size: 18px; color: #2a4365; }
.spacer { flex: 1; }
.grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); gap: 14px; }
.status-card pre { background: #f7f8fa; padding: 10px 12px; border-radius: 6px; margin: 0; font-size: 12px; white-space: pre-wrap; word-break: break-all; }
.status-card.wide { grid-column: 1 / -1; }
</style>
