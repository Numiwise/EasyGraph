<!--
  ============================================================================
  src/views/HomeView.vue —— V4 主题列表页（路由 /）
  ============================================================================
  这是 V4 的"首页"。用户进来看到这个页面：
    1. 看到所有已存在的主题卡片
    2. 顶部一个"新建主题"按钮（点开对话框）
    3. 刷新按钮

  ----------------------------------------------------------------------------
  Vue 3 / Element Plus 关键概念（给初学者看）
  ----------------------------------------------------------------------------

  (1) <el-button>
      Element Plus 的按钮。type 决定颜色：primary 蓝、success 绿、warning 黄
      @click="fn" 绑事件；size="large" "small"；round = 圆角

  (2) <el-dialog> + v-model
      弹出框。v-model="showCreate" 双向绑定：true=显示 / false=隐藏
      <template #footer> 是具名插槽：弹窗底部按钮区

  (3) <el-form> + <el-form-item>
      表单。:model 绑数据对象（响应式）；label-width 标签宽度
      el-form-item 内放输入控件：<el-input>、<el-radio-group>、<el-radio>

  (4) <el-input> v-model
      文本输入。type="textarea" 是多行；:rows="3" 给 3 行高
      placeholder 是灰提示文字

  (5) <el-radio-group> v-model + <el-radio label="...">
      单选组。v-model 绑当前选中的 label

  (6) v-for + :key
      列表渲染。v-for="t in topics" 循环 topics 数组；
      :key="t.id" 给 Vue 唯一标识，节点复用/删除高效

  (7) v-if / v-else
      条件渲染。这里 v-if="!topics.length" 时显示"尚无主题"
      v-else 紧跟 v-if，显示主题列表网格

  (8) @click.stop
      事件修饰符 .stop = stopPropagation，阻止事件冒泡
      （点子按钮时不让外层 card 的 @click="goTopic" 触发）

  (9) useRouter() / router.push(url)
      编程式路由跳转。push 之后 URL 变化，router.js 渲对应 view
============================================================================
-->
<template>
  <div class="home">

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
/* ============ Imports ============ */
import { ref, onMounted } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';

import {
  topics,
  refresh,
  loading,
} from '../composables/useCurrentTopic.js';
import { createTopic } from '../composables/useTopics.js';

const router = useRouter();

/* ============ 本地状态（只在这个组件里用） ============ */
// ref(initial) = 响应式对象，模板里直接读 form.value.title
const showCreate = ref(false);          // 弹窗显隐
const creating = ref(false);            // "创建"按钮 loading
const form = ref({                       // 表单数据对象
  title: '',
  description: '',
  sub_topic_strategy: 'llm_auto'        // 默认 LLM 自动拆
});

/* ============ 工具方法 ============ */
// 状态字符串 → el-tag 的 type 颜色
function statusType(s) {
  return {
    ready: 'success',     // 就绪 = 绿
    building: 'warning',  // 建图中 = 黄
    draft: 'info',        // 草稿 = 灰
    deleted: 'danger'     // 已删 = 红
  }[s] || 'info';
}

// ISO 时间戳（"2026-10-08T..."）→ 中文日期（"2026/10/8"）
// try-catch 兜底：万一格式怪不让页面崩
function fmtDate(s) {
  try { return new Date(s).toLocaleDateString('zh-CN'); } catch { return ''; }
}

/**
 * 跳到 TopicView。tab 参数（'graph' | 'upload' | 'chat'）会作为 ?tab=xxx
 * 传给 TopicView，让 TopicView 打开时直接定位到那个 tab。
 *
 * @param {object} t    主题对象（来自 topics 数组）
 * @param {string} tab 可选 tab 名
 */
function goTopic(t, tab = '') {
  const url = '/topic/' + t.id + (tab ? '?tab=' + tab : '');
  router.push(url);                  // 路由跳转
}

/* ============ 新建主题 ============ */
async function onCreate() {
  // 1) 简单校验：标题不能为空
  if (!form.value.title.trim()) {
    ElMessage.warning('请填写标题');
    return;
  }
  // 2) 按钮变转圈（防止用户连点）
  creating.value = true;
  try {
    // 3) 调后端 POST /api/topics
    const r = await createTopic({
      title: form.value.title.trim(),
      description: form.value.description.trim(),
      sub_topic_strategy: form.value.sub_topic_strategy
    });
    if (!r.ok) throw new Error('创建失败');

    // 4) 成功提示 + 弹窗关 + 表单清空 + 刷新列表
    ElMessage.success(`已创建 ${(r.sub_topics || []).length} 个子主题`);
    showCreate.value = false;
    form.value = { title: '', description: '', sub_topic_strategy: 'llm_auto' };
    // 5) 重新拉主题列表（让新主题立刻出现在卡片网格里）
    await refresh();
  } catch (e) {
    // 6) 错误提示
    ElMessage.error(e.message || String(e));
  } finally {
    // 7) 无论如何都恢复按钮（即使抛错）
    creating.value = false;
  }
}

/* ============ 生命周期 ============ */
// 组件挂载完跑一次 refresh()：把主题列表拉回来
onMounted(refresh);
</script>

<style scoped>
.home {
  height: 100%;
  overflow: auto;        /* 内容超出滚动 */
  padding: 28px 32px;
  background: #f7f8fa;
}

/* Hero 顶部区域：深色渐变背景 */
.home-hero {
  background: linear-gradient(135deg, #2a4365 0%, #1f2d3d 100%);
  color: #fff;
  border-radius: 14px;
  padding: 32px 36px;
  margin-bottom: 28px;
  box-shadow: 0 8px 24px rgba(20, 30, 55, .18);  /* 阴影 */
}
.hero-title { margin: 0 0 8px 0; font-size: 28px; }
.hero-sub { margin: 0 0 20px 0; opacity: .9; font-size: 14px; }
.hero-actions { display: flex; gap: 12px; }

/* 空态 */
.empty-block { text-align: center; padding: 80px 0; }

/* 主题卡片网格：auto-fill + minmax = 屏宽自动算列数 */
.topic-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(320px, 1fr));
  gap: 18px;
}
.topic-card {
  background: #fff;
  border-radius: 10px;
  padding: 18px 20px;
  cursor: pointer;          /* 鼠标变手型 */
  border: 1px solid #e6e8eb;
  transition: all .2s;       /* hover 时丝滑过渡 */
  box-shadow: 0 1px 3px rgba(20, 30, 55, .05);
}
.topic-card:hover {
  border-color: #2a4365;
  box-shadow: 0 6px 16px rgba(20, 30, 55, .12);
  transform: translateY(-2px);  /* 浮起 2px */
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
  white-space: nowrap;       /* 不换行 */
  overflow: hidden;
  text-overflow: ellipsis;   /* 超长省略号 */
}
.topic-card-desc {
  margin: 0 0 10px 0;
  font-size: 13px;
  color: #555;
  line-height: 1.5;
  /* 2 行截断（webkit 私有属性） */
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
