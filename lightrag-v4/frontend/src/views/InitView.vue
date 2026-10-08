<!--
  ============================================================================
  src/views/InitView.vue —— V4 占位（建图向导已合并到首页"新建主题"）
  ============================================================================
  V3 是个 801 行的"建图向导"（建子主题、跑 build 命令、监控进度）。
  V4 把"建图"改成全自动：
    - 创建主题时 LLM 自动拆子主题
    - 给每个 sub_topic provisionLightRagInstance 一键起容器
  InitView 的功能全没了，保留路由占位跳首页。
============================================================================
-->
<template>
  <div class="empty-page">
    <div class="empty-card">
      <h2>V4 已全自动建图</h2>
      <p>V4 把"建子主题 + 启动容器"合并到「主题机器人」流程里：</p>
      <ol>
        <li>在首页点击"新建主题"，填标题/描述，选择 LLM 自动拆</li>
        <li>系统会拆出 3-6 个子主题</li>
        <li>进入主题后点"给所有子主题起 LightRAG 容器"</li>
        <li>上传文件 → LLM 自动归类 → 推到对应容器抽取</li>
      </ol>
      <el-button type="primary" @click="goHome">回到首页</el-button>
    </div>
  </div>
</template>

<script setup>
import { useRouter } from 'vue-router';
const router = useRouter();
function goHome() { router.push('/'); }
</script>

<style scoped>
.empty-page { display: flex; justify-content: center; align-items: center; height: 100%; background: #f7f8fa; }
.empty-card { background: #fff; border-radius: 10px; padding: 32px 40px; max-width: 520px; box-shadow: 0 4px 14px rgba(20, 30, 55, .08); }
.empty-card h2 { margin: 0 0 12px 0; color: #2a4365; }
.empty-card ol { padding-left: 22px; }
.empty-card li { margin: 8px 0; color: #555; }
</style>
