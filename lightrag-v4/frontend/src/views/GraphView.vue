<!--
  ============================================================================
  src/views/GraphView.vue —— V4 简化版图谱浏览
  ============================================================================
  V3 用 vis-network 画 1327 行的复杂力导向图（含搜索/筛选/统计）。
  V4 改为：直接列 workspace + 采样实体 + 关系列表，方便管理员看
  数据已经被 spring boot 后端塞到 Neo4j 了。
============================================================================
-->
<template>
  <div class="graph-page">
    <div class="bar">
      <el-button size="small" @click="goHome">‹ 首页</el-button>
      <h2 class="title">🌐 图谱浏览</h2>
      <div class="spacer" />
      <el-button size="small" @click="loadWorkspaces">🔄 刷新</el-button>
    </div>

    <el-tabs v-model="tab" class="tabs">
      <el-tab-pane label="所有 workspaces" name="ws">
        <el-table :data="workspaces" stripe>
          <el-table-column prop="label" label="workspace label" />
          <el-table-column prop="count" label="节点数" width="120" />
          <el-table-column label="操作" width="200">
            <template #default="{row}">
              <el-button size="small" link @click="inspect(row.label)">查看实体</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane :label="currentLabel || '采样实体'" name="entities" :disabled="!currentLabel">
        <p v-if="!currentLabel" style="color:#888">先在「所有 workspaces」选一个再回来查看</p>
        <div v-else>
          <h3>{{ currentLabel }} — 采样前 {{ entities.length }} 个实体</h3>
          <el-tag v-for="(e, i) in entities" :key="i" style="margin:4px">
            {{ e.name }} <small style="color:#888">({{ e.type }})</small>
          </el-tag>
        </div>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue';
import { useRouter } from 'vue-router';
import { api } from '../composables/useNeo4j.js';

const router = useRouter();
const tab = ref('ws');
const workspaces = ref([]);
const entities = ref([]);
const currentLabel = ref('');

async function loadWorkspaces() {
  const r = await api.listWorkspaces();
  workspaces.value = r.workspaces || [];
}
async function inspect(label) {
  currentLabel.value = label;
  tab.value = 'entities';
  const r = await api.sampleEntities(label, 50);
  entities.value = r.entities || [];
}
function goHome() { router.push('/'); }

onMounted(loadWorkspaces);
</script>

<style scoped>
.graph-page { height: 100%; overflow: auto; padding: 18px 22px; background: #f7f8fa; }
.bar { display: flex; align-items: center; gap: 12px; margin-bottom: 12px; }
.title { margin: 0; font-size: 18px; color: #2a4365; }
.spacer { flex: 1; }
.tabs { background: #fff; border-radius: 8px; padding: 12px 16px 20px; }
</style>
