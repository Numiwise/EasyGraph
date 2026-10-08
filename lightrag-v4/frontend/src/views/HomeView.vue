<!--
  HomeView.vue —— V4 主题列表页
  ------------------------------------------------------------
  V3 重构版遗留了一个"卡片矩阵 + 子图导航"，但大量绑定 wsIds/dims 字段。
  V4 改成最简单的主题列表：
    - 顶部一个"新建主题" CTA
    - 下面是所有主题的卡片（含子主题数、状态、上传/聊天按钮）
    - 点卡片进 TopicView（或直接进 GraphView 看图谱）

  设计要点：
    - 数据源：composables/useCurrentTopic.js 的 topics / currentSubs
    - 不再有 master 横卡（V4 没有总图概念，sub_topic 容器各自跑各自的）
    - 跳转：点主题卡片 → router.push('/topic/<id>')
-->
<template>
  <div class="home">
    <!-- ============ 顶部 hero + 新建 ============ -->
    <div class="home-hero">
      <h1 class="hero-title">📚 主题机器人</h1>
      <p class="hero-sub">
        为任意学科创建专属主题，上传资料，几分钟生成可向 AI 提问的知识库。
      </p>
      <div class="hero-actions">
        <el-button type="primary" size="large" round @click="showCreate = true">
          ➕ 新建主题
        </el-button>
        <el-button size="large" round @click="refresh" :loading="loading">
          🔄 刷新
        </el-button>
      </div>
    </div>

    <!-- ============ 主题卡片列表 ============ -->
    <div v-if="!topics.length" class="empty-block">
      <p style="font-size: 16px; color: #888;">尚无主题，点击"新建主题"开始</p>
    </div>

    <div v-else class="topic-grid">
      <div
        v-for="t in topics"
        :key="t.id"
        class="topic-card"
        @click="goTopic(t)">
        <div class="topic-card-h">
          <h3>{{ t.title || t.id }}</h3>
          <el-tag size="small" :type="statusType(t.status)">{{ t.status }}</el-tag>
        </div>
        <p class="topic-card-desc">{{ t.description || '—' }}</p>
        <div class="topic-card-meta">
          <span>📂 {{ t.subTopicCount || 0 }} 个子主题</span>
          <span v-if="t.createdAt">· {{ fmtDate(t.createdAt) }}</span>
        </div>
        <div class="topic-card-actions" @click.stop>
          <el-button size="small" link @click="goTopic(t, 'graph')">图谱</el-button>
          <el-button size="small" link @click="goTopic(t, 'upload')">上传</el-button>
          <el-button size="small" link type="primary" @click="goTopic(t, 'chat')">聊天</el-button>
        </div>
      </div>
    </div>

    <!-- ============ 新建主题对话框 ============ -->
    <el-dialog v-model="showCreate" title="新建主题" width="480">
      <el-form :model="form" label-width="80px">
        <el-form-item label="标题">
          <el-input v-model="form.title" placeholder="如：苏轼《惠州一绝》与荔枝文化" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input
            v-model="form.description"
            type="textarea"
            :rows="3"
            placeholder="简单描述这个主题的范围与目标" />
        </el-form-item>
        <el-form-item label="拆分子主题">
          <el-radio-group v-model="form.sub_topic_strategy">
            <el-radio label="llm_auto">LLM 自动拆（推荐）</el-radio>
            <el-radio label="user_defined">手动定义</el-radio>
          </el-radio-group>
          <div style="font-size: 12px; color: #888; margin-top: 6px;">
            LLM 会基于标题+描述拆出 3-6 个子主题，每个子主题绑定一个独立的 LightRAG 容器
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="showCreate = false">取消</el-button>
        <el-button type="primary" @click="onCreate" :loading="creating">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, onMounted, computed } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import {
  topics,
  refresh,
  loading,
} from '../composables/useCurrentTopic.js';
import { createTopic } from '../composables/useTopics.js';

const router = useRouter();
const showCreate = ref(false);
const creating = ref(false);
const form = ref({ title: '', description: '', sub_topic_strategy: 'llm_auto' });

function statusType(s) {
  return {
    ready: 'success',
    building: 'warning',
    draft: 'info',
    deleted: 'danger'
  }[s] || 'info';
}

function fmtDate(s) {
  try { return new Date(s).toLocaleDateString('zh-CN'); } catch { return ''; }
}

function goTopic(t, tab = '') {
  const url = '/topic/' + t.id + (tab ? '?tab=' + tab : '');
  router.push(url);
}

async function onCreate() {
  if (!form.value.title.trim()) {
    ElMessage.warning('请填写标题');
    return;
  }
  creating.value = true;
  try {
    const r = await createTopic({
      title: form.value.title.trim(),
      description: form.value.description.trim(),
      sub_topic_strategy: form.value.sub_topic_strategy
    });
    if (!r.ok) throw new Error('创建失败');
    ElMessage.success(`已创建 ${(r.sub_topics || []).length} 个子主题`);
    showCreate.value = false;
    form.value = { title: '', description: '', sub_topic_strategy: 'llm_auto' };
    await refresh();
  } catch (e) {
    ElMessage.error(e.message || String(e));
  } finally {
    creating.value = false;
  }
}

onMounted(() => refresh());
</script>

<style scoped>
.home {
  height: 100%;
  overflow: auto;
  padding: 28px 32px;
  background: #f7f8fa;
}

/* Hero */
.home-hero {
  background: linear-gradient(135deg, #2a4365 0%, #1f2d3d 100%);
  color: #fff;
  border-radius: 14px;
  padding: 32px 36px;
  margin-bottom: 28px;
  box-shadow: 0 8px 24px rgba(20, 30, 55, .18);
}
.hero-title { margin: 0 0 8px 0; font-size: 28px; }
.hero-sub { margin: 0 0 20px 0; opacity: .9; font-size: 14px; }
.hero-actions { display: flex; gap: 12px; }

/* Empty */
.empty-block {
  text-align: center;
  padding: 80px 0;
}

/* Grid */
.topic-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(320px, 1fr));
  gap: 18px;
}

.topic-card {
  background: #fff;
  border-radius: 10px;
  padding: 18px 20px;
  cursor: pointer;
  border: 1px solid #e6e8eb;
  transition: all .2s;
  box-shadow: 0 1px 3px rgba(20, 30, 55, .05);
}
.topic-card:hover {
  border-color: #2a4365;
  box-shadow: 0 6px 16px rgba(20, 30, 55, .12);
  transform: translateY(-2px);
}
.topic-card-h {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
}
.topic-card-h h3 {
  margin: 0;
  font-size: 16px;
  color: #2a4365;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.topic-card-desc {
  margin: 0 0 10px 0;
  font-size: 13px;
  color: #555;
  line-height: 1.5;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.topic-card-meta {
  font-size: 12px;
  color: #888;
  margin-bottom: 12px;
  display: flex;
  gap: 6px;
}
.topic-card-actions {
  display: flex;
  gap: 4px;
  border-top: 1px solid #f0f2f5;
  padding-top: 10px;
}
</style>
