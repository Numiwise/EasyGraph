<!--
  ============================================================================
  src/views/DocView.vue —— V4 占位（原文回看待补）
  ============================================================================
  V3 DocView 是"在浏览器打开原文 PDF/HTML"（依赖 /kb/_origin/ 静态目录）。
  V4 改了：文件由 Spring Boot 后端管，原文回看通过 /api/documents/{id} 等端点（暂未实现）。
  保留路由占位 + 简单提示。
============================================================================
-->
<template>
  <div class="empty-page">
    <div class="empty-card">
      <h2>原文回看（暂未实现）</h2>
      <p>V4 上传的文件由 Spring Boot 后端管，原文浏览接口待补。</p>
      <p>短期方案：在 TopicView「上传文件」tab 上传后，进入 LightRAG 容器
        <code>/app/data/rag_storage/&#123;workspace&#125;/__parsed__/</code> 目录。</p>
      <el-button @click="goBack">返回</el-button>
    </div>
  </div>
</template>

<script setup>
import { useRouter } from 'vue-router';
const router = useRouter();
function goBack() { router.back(); }
</script>

<style scoped>
.empty-page { display: flex; justify-content: center; align-items: center; height: 100%; background: #f7f8fa; }
.empty-card { background: #fff; border-radius: 10px; padding: 32px 40px; max-width: 540px; box-shadow: 0 4px 14px rgba(20, 30, 55, .08); }
.empty-card h2 { margin: 0 0 12px 0; color: #2a4365; }
.empty-card p { color: #555; line-height: 1.6; }
.empty-card code { background: #f1f3f7; padding: 1px 6px; border-radius: 3px; }
</style>
