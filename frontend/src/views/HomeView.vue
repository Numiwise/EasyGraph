<!--
  HomeView.vue —— 导航首页（v3.0 重构）
  ------------------------------------------------------------
  路由：/  （HomeView，App.vue 默认入口）

  业务用途（v3.0）：
    1) 空态：没有任何专题时显示"欢迎 + 引导新建"的大卡片（不显示 v2.0 lychee）
    2) 存量态：有专题时显示当前专题的卡片矩阵（master 横卡 + sub 网格）
    3) 卡片矩阵布局规则：
       - ≤ 8 张卡片时，整张矩阵"两行内显示完整"（第一页可见）
       - 单数时第二行少一张（视觉对齐更整齐）
       - 总图谱永远占满一行（master 横向铺满）
    4) 顶部不放任何切换器（已上移到 App.vue），留出空间给卡片

  与外部的接口：
    - 数据：composables/useCurrentTopic.js（专题列表 + 卡片布局）
    - api.counts()：每个 ws 的节点/关系数（首页数字 + 卡片脚标）
    - 跳转：#/graph/<ws>、#/query?ws=<ws>、#/topic/<id>（文件列表页）

  涉及 Vue 3 概念：
    - Composition API + computed（派生卡片数 + 列数）
    - watch（监听专题切换时刷新 counts）
-->
<template>
  <!-- 整页容器 -->
  <div class="home">

    <!-- ============ 空态：没有任何专题 ============ -->
    <div v-if="isEmpty" class="empty-wrap">
      <div class="empty-card">
        <div class="empty-illu" aria-hidden="true">
          <div class="empty-bubble big"></div>
          <div class="empty-bubble med"></div>
          <div class="empty-bubble sm"></div>
          <div class="empty-line"></div>
        </div>
        <h1 class="empty-title">欢迎使用教学知识图谱</h1>
        <p class="empty-subtitle">
          为任意学科创建专属专题（如：红楼梦 / 茶文化 / 三星堆），<br>
          上传资料文件，几分钟即可生成可向老师提问的知识图谱。
        </p>
        <div class="empty-actions">
          <el-button type="primary" round size="large" @click="goInit">
            📚 新建第一个专题<span class="cta-arrow">→</span>
          </el-button>
          <el-button round size="large" @click="goTopicList">
            查看所有专题
          </el-button>
        </div>
        <div class="empty-steps">
          <div class="estep"><b>1</b> 创建专题（起名 + 选维度）</div>
          <div class="estep"><b>2</b> 为每个维度上传 .md 资料</div>
          <div class="estep"><b>3</b> 启动容器 · 开始问 AI</div>
        </div>
      </div>
    </div>

    <!-- ============ 存量态：有专题 → 显示当前专题卡片矩阵 ============ -->
    <template v-else>
      <!-- 极简标题条（不要英雄区，省空间给卡片矩阵） -->
      <div class="home-bar">
        <h1 class="bar-title">{{ currentTopic?.appTitle || '知识图谱' }}</h1>
        <div class="bar-stats">
          <span class="stat-pill"><b>{{ displayNodes }}</b> 实体</span>
          <span class="stat-pill"><b>{{ displayRels }}</b> 关系</span>
          <span class="stat-pill"><b>{{ totalCards }}</b> 张图</span>
        </div>
        <div class="bar-actions">
          <el-button size="default" @click="goTopicList" plain>专题详情</el-button>
          <el-button type="primary" round @click="goQuery">向 AI 提问<span class="cta-arrow">→</span></el-button>
        </div>
      </div>

      <!-- 卡片矩阵 -->
      <div class="cards">
        <!-- 总图谱 featured 横卡（独占一行） -->
        <div v-if="master" class="card featured"
             :style="{ '--accent': master.color }" @click="enter(master.id)">
          <span class="bar" :style="{background: master.color}"></span>
          <div class="badge" :style="{background: master.color}">{{ master.badge }}</div>
          <div class="body">
            <h3>{{ master.name }}</h3>
            <p>{{ master.desc }}</p>
            <div class="foot">
              <span v-if="counts[master.id] !== undefined" class="count">
                <b>{{ counts[master.id] }}</b> 实体 · <b>{{ rels[master.id] || 0 }}</b> 关系
              </span>
              <span v-else class="count dim">暂无数据</span>
              <span class="go">进入图谱 <span>→</span></span>
            </div>
          </div>
        </div>

        <!-- 专题子图：网格（v3.0 行业实践版）
             字号档由 col-* 驱动（详见 .col-sm/.col-md/.col-lg/.col-xl） -->
        <div v-if="subs.length > 0" class="sub-grid"
             :class="['cols-' + subCols, 'font-' + cardFontSizeTier]">
          <div v-for="m in subs" :key="m.id" class="card"
               :style="{ '--accent': m.color }" @click="enter(m.id)">
            <span class="bar" :style="{background: m.color}"></span>
            <div class="badge" :style="{background: m.color}">{{ m.badge }}</div>
            <div class="body">
              <h3>{{ m.name }}</h3>
              <p>{{ m.desc }}</p>
              <div class="foot">
                <span v-if="counts[m.id] !== undefined" class="count">
                  <b>{{ counts[m.id] }}</b> 实体 · <b>{{ rels[m.id] || 0 }}</b> 关系
                </span>
                <span v-else class="count dim">暂无数据</span>
                <span class="go">进入图谱 <span>→</span></span>
              </div>
            </div>
          </div>
        </div>
      </div>
    </template>
  </div>
</template>

<script setup>
/* ============================================================
 * 导入
 * ============================================================ */
import { ref, computed, onMounted, watch } from 'vue';

import { api } from '../composables/useNeo4j.js';
import {
  currentCardLayout,
  topics,
  currentTopic,
  currentTopicId,
} from '../composables/useCurrentTopic.js';

import { useRouter } from 'vue-router';
const router = useRouter();

/* ============================================================
 * 响应式状态
 * ============================================================ */
const counts = ref({});
const rels = ref({});
const displayNodes = ref(0);
const displayRels = ref(0);

/* ============================================================
 * 计算属性
 * ============================================================ */
// 空态判定：没有专题 OR 当前专题的 dims 为空（draft 未推 LLM 时）
const isEmpty = computed(() => {
  if (!topics.value || topics.value.length === 0) return true;
  if (!currentCardLayout.value || !currentCardLayout.value.master) return true;
  // 有 master 但 sub 为空：不算空（有总图），但提示明显"只有一个"
  return false;
});

const master = computed(() => currentCardLayout.value.master);
const subs = computed(() => currentCardLayout.value.subs);
const totalCards = computed(() => (master.value ? 1 : 0) + subs.value.length);

const total = computed(() => Object.values(counts.value).reduce((a, b) => a + (b || 0), 0));
const totalRels = computed(() => Object.values(rels.value).reduce((a, b) => a + (b || 0), 0));

/* ------------------------------------------------------------
 * 卡片网格列数（核心：行业实践版）
 * ------------------------------------------------------------
 * 规则（用户 2026-09-25 澄清）：
 *   - n = subs.length（子图数量）
 *   - n = 0 → 不渲染子图区（只有 master 横卡独占）
 *   - n = 1 → 1 列单张（占满容器宽度，卡片大、字号大）
 *   - n = 2 → 2 列两张（也接近单张尺寸，字号中等）
 *   - n = 3 → 3 列三张（一行三张整齐）
 *   - n ≥ 4 → 进入"两行矩阵"模式：4 列两行内显示完
 *     · n = 4 → 4 列 1 行
 *     · n = 5,6,7,8 → 4 列 2 行（第二行少几张让网格均匀对齐）
 *     · n > 8 → 4 列多行（滚动查看）
 *
 * 关键设计原则：
 *   1) 卡片越大 → 字号越大（卡片看起来"饱满"）
 *   2) 4 列矩阵下 → 字号变小 + 内容紧凑（避免挤压）
 *   3) 行内多张卡片始终上下左右对齐（CSS Grid 默认对齐）
 *   4) 每张卡片的"字号档"由 .sub-grid 的 col-* 类驱动（见模板）
 * ------------------------------------------------------------ */
const subCols = computed(() => {
  const n = subs.value.length;
  if (n <= 0) return 0;   // 不显示子图区
  if (n === 1) return 1;
  if (n === 2) return 2;
  if (n === 3) return 3;
  return 4;                // n >= 4 → 4 列两行矩阵
});

/* 字号档位：col-1/2/3 用大字号档；col-4 用紧凑档 */
const cardFontSizeTier = computed(() => {
  const c = subCols.value;
  if (c === 1) return 'xl';   // 单张独占 → 字号最大
  if (c === 2) return 'lg';   // 两张并排 → 大
  if (c === 3) return 'md';   // 三张 → 中
  return 'sm';                // 4 列矩阵 → 紧凑
});

/* ============================================================
 * 动作
 * ============================================================ */
function goInit()    { window.open('#/init', '_blank'); }
function goTrash()   { window.open('#/init/trash', '_blank'); }
function goTopicList() {
  // 跳到当前专题的文件列表管理页（专题详情页）
  if (currentTopicId.value) {
    router.push('/topic/' + encodeURIComponent(currentTopicId.value));
  } else {
    router.push('/topic');
  }
}

function goQuery() {
  const ws = master.value ? master.value.id : 'g00_master_all';
  const url = window.location.origin + window.location.pathname
            + '#/query?ws=' + encodeURIComponent(ws);
  window.open(url, '_blank');
}

function enter(ws) {
  const url = window.location.origin + window.location.pathname
            + '#/graph/' + encodeURIComponent(ws);
  window.open(url, '_blank');
}

/* ============================================================
 * 数字滚动动画
 * ============================================================ */
function animateCount(from, to, setter) {
  if (from === to || !to) { setter(to); return; }
  const dur = 600;
  const t0 = performance.now();
  const step = (now) => {
    const k = Math.min(1, (now - t0) / dur);
    const eased = 1 - Math.pow(1 - k, 3);
    setter(Math.round(from + (to - from) * eased));
    if (k < 1) requestAnimationFrame(step);
  };
  requestAnimationFrame(step);
}

async function loadCounts() {
  try {
    const r = await api.counts();
    counts.value = r && r.nodes ? r.nodes : r;
    rels.value = (r && r.rels) ? r.rels : {};
    animateCount(displayNodes.value, total.value, v => { displayNodes.value = v; });
    animateCount(displayRels.value, totalRels.value, v => { displayRels.value = v; });
  } catch (err) {
    console.warn('counts 加载失败:', err.message || err);
  }
}

/* ============================================================
 * 生命周期：监听专题变化时刷新 counts
 * ============================================================ */
onMounted(() => {
  document.title = '知识图谱问答';
  loadCounts();
});

watch(currentTopicId, () => {
  loadCounts();
});
</script>

<style scoped>
/* ============================================================
 * 容器：撑满 App.vue 给的 .app-main 高度
 * ============================================================ */
.home {
  position: relative;
  width: 100%;
  height: 100%;
  overflow-y: auto;
  overflow-x: hidden;
  background:
    radial-gradient(1200px 600px at 50% -6%, #c9dcf2 0%, rgba(201, 220, 242, 0) 68%),
    radial-gradient(900px 680px at 100% 104%, #c9e2d3 0%, rgba(201, 226, 211, 0) 62%),
    radial-gradient(840px 560px at 0% 102%, #dccdf0 0%, rgba(220, 205, 240, 0) 60%),
    linear-gradient(135deg, #e6edf7 0%, #e4e2f3 48%, #ece5f0 100%);
}

/* ============================================================
 * 空态（v3.0）：没有任何专题时显示欢迎卡
 * ============================================================ */
.empty-wrap {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 100%;
  min-height: 100%;
  padding: 36px 24px;
}
.empty-card {
  max-width: 620px;
  background: rgba(255, 255, 255, .88);
  border: 1px solid var(--border, #dbe6f5);
  border-radius: 18px;
  padding: 38px 44px 30px;
  text-align: center;
  box-shadow: 0 20px 50px rgba(28, 39, 66, .12);
  backdrop-filter: blur(8px);
}
.empty-illu {
  position: relative;
  width: 160px;
  height: 100px;
  margin: 0 auto 18px;
}
.empty-bubble {
  position: absolute;
  border-radius: 50%;
  background: linear-gradient(135deg, #fbbf24, #f97316);
  opacity: .85;
}
.empty-bubble.big { width: 70px; height: 70px; left: 50%; top: 0; transform: translateX(-50%); }
.empty-bubble.med { width: 50px; height: 50px; left: 8px; bottom: 0; background: linear-gradient(135deg, #1f6feb, #9333ea); }
.empty-bubble.sm  { width: 36px; height: 36px; right: 8px; bottom: 12px; background: linear-gradient(135deg, #3ecf6a, #4dd0c4); }
.empty-line {
  position: absolute;
  left: 50px;
  right: 50px;
  top: 70px;
  height: 3px;
  background: linear-gradient(90deg, transparent, #fbbf24 20%, #f97316 50%, #ec4899 80%, transparent);
  border-radius: 2px;
}
.empty-title {
  font-size: 26px;
  font-weight: 900;
  background: linear-gradient(92deg, #b45309, #e67e22 40%, #db2777 80%, #6d28d9);
  -webkit-background-clip: text;
  background-clip: text;
  -webkit-text-fill-color: transparent;
  margin: 6px 0 12px;
}
.empty-subtitle {
  font-size: 14px;
  color: var(--text-2, #4a5876);
  line-height: 1.75;
  margin: 0 0 22px;
}
.empty-actions {
  display: flex;
  gap: 12px;
  justify-content: center;
  flex-wrap: wrap;
  margin-bottom: 24px;
}
.empty-actions .cta-arrow { display: inline-block; margin-left: 6px; transition: transform 0.2s; }
.empty-actions :deep(.el-button:hover) .cta-arrow { transform: translateX(4px); }
.empty-steps {
  display: flex;
  justify-content: center;
  gap: 18px;
  flex-wrap: wrap;
  font-size: 13px;
  color: var(--text-2, #4a5876);
}
.estep { display: flex; align-items: center; gap: 6px; }
.estep b {
  display: inline-flex;
  width: 22px; height: 22px;
  border-radius: 50%;
  background: linear-gradient(135deg, #1f6feb, #9333ea);
  color: #fff;
  font-size: 12px;
  align-items: center;
  justify-content: center;
  font-weight: 800;
}

/* ============================================================
 * 存量态：极简标题条（占位紧凑，不抢卡片矩阵空间）
 * ============================================================ */
.home-bar {
  max-width: 1280px;
  margin: 0 auto;
  padding: 14px 28px 6px;
  display: flex;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
}
.bar-title {
  font-size: 22px;
  font-weight: 900;
  margin: 0;
  background: linear-gradient(92deg, #b45309, #e67e22 40%, #db2777 80%, #6d28d9);
  -webkit-background-clip: text;
  background-clip: text;
  -webkit-text-fill-color: transparent;
}
.bar-stats { display: flex; gap: 8px; }
.stat-pill {
  background: rgba(255, 255, 255, .85);
  border: 1px solid var(--border, #dbe6f5);
  border-radius: 999px;
  padding: 4px 12px;
  font-size: 12.5px;
  color: var(--text-1, #1f2d3d);
}
.stat-pill b { font-weight: 900; color: var(--primary, #1f6feb); margin-right: 3px; }
.bar-actions { margin-left: auto; display: flex; gap: 8px; }
.bar-actions :deep(.el-button) { height: 36px; padding: 0 18px; font-weight: 700; border-radius: 999px; }
.bar-actions .cta-arrow { display: inline-block; margin-left: 6px; transition: transform 0.2s; }
.bar-actions :deep(.el-button:hover) .cta-arrow { transform: translateX(4px); }

/* ============================================================
 * 卡片矩阵（核心：紧凑布局，≤8 张两行内显示完）
 * ============================================================ */
.cards {
  max-width: 1280px;
  margin: 0 auto;
  padding: 6px 28px 24px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

/* 子图网格：列数由 subCols 决定 */
.sub-grid { display: grid; gap: 10px; margin: 0; }
.sub-grid.cols-1 { grid-template-columns: repeat(1, minmax(0, 1fr)); }
.sub-grid.cols-2 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.sub-grid.cols-3 { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.sub-grid.cols-4 { grid-template-columns: repeat(4, minmax(0, 1fr)); }

/* 卡片公共样式 */
.card {
  position: relative;
  color: #ffffff;
  cursor: pointer;
  overflow: hidden;
  background: linear-gradient(150deg, #3f568e 0%, #2c3e6b 55%, #4a3873 100%);
  border: 1px solid #1c2742;
  border-radius: 12px;
  padding: 10px 12px 10px 14px;
  display: flex;
  flex-direction: column;
  min-height: 0;
  transition: transform 0.2s, box-shadow 0.2s, border-color 0.2s;
  box-shadow: 0 6px 14px rgba(28, 39, 66, .22);
}
.card::before {
  content: ''; position: absolute; inset: 0; border-radius: 12px; pointer-events: none;
  background: radial-gradient(280px 120px at 50% -22%, var(--accent, #4fa3ff) 0%, rgba(0, 0, 0, 0) 70%);
  opacity: 0.20; transition: opacity 0.2s;
}
.card:hover {
  border-color: var(--accent, #1f6feb);
  transform: translateY(-3px);
  box-shadow: 0 12px 26px rgba(28, 39, 66, .38);
}
.card:hover::before { opacity: 0.38; }

.card .bar {
  position: absolute; left: 0; top: 0; bottom: 0; width: 4px;
  background: var(--accent, #4fa3ff);
  box-shadow: 0 0 8px var(--accent, #4fa3ff);
}
.card .badge {
  position: absolute; top: 10px; right: 10px; width: 26px; height: 26px;
  border-radius: 7px; display: flex; align-items: center; justify-content: center;
  font-size: 12px; font-weight: 900; color: #fff; background: var(--accent, #4fa3ff);
  box-shadow: 0 3px 8px rgba(31, 45, 61, .45);
}
/* ============================================================
 * 卡片自适应字号（v3.0 行业实践版）
 * ------------------------------------------------------------
 * 行业做法（参考 Material Design / Stripe Dashboard / Notion）：
 *   1) 卡片越大 → 字号越大（视觉份量匹配）
 *   2) 卡片越小 → 字号越小（避免挤压）
 *   3) 用"档位 class"在父容器上驱动，比 CSS 容器查询兼容性好
 *
 * 我们的档位（按 col-* 子图列数驱动）：
 *   .font-xl  → 1 列单张独占：字号最大（h3=20px, p=14px, badge=34px）
 *   .font-lg  → 2 列两张并排：h3=17px, p=12.5px
 *   .font-md  → 3 列三张：h3=15px, p=12px
 *   .font-sm  → 4 列矩阵：h3=13px, p=11px（紧凑档）
 *
 * 总图谱 featured 横卡保持自己独立的样式（在下方 .card.featured）。
 * ============================================================ */
.card .body { padding-right: 36px; min-width: 0; }
.card h3 {
  color: #fff;
  margin: 0 0 4px;
  font-weight: 800;
  line-height: 1.25;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.card p {
  color: #d9e1f4;
  line-height: 1.55;
  opacity: 0.95;
  margin: 0 0 8px;
  display: -webkit-box; -webkit-box-orient: vertical; overflow: hidden;
}
.card .foot {
  display: flex; justify-content: space-between; align-items: center;
  margin-top: auto; gap: 6px;
}
.card .count {
  color: #fff;
  background: rgba(255, 255, 255, .18);
  border: 1px solid rgba(255, 255, 255, .32);
  border-radius: 999px;
  padding: 2px 10px;
  font-weight: 600;
  backdrop-filter: blur(4px);
  white-space: nowrap;
}
.card .count b { font-weight: 900; }
.card .count.dim {
  color: rgba(255, 255, 255, .75);
  background: rgba(255, 255, 255, .08);
  border-color: rgba(255, 255, 255, .16);
}
.card .go {
  color: #fff; opacity: 0.9; font-weight: 700;
  letter-spacing: .3px; white-space: nowrap;
}
.card .go span {
  display: inline-block; transition: transform 0.18s; margin-left: 4px;
}
.card:hover .go span { transform: translateX(3px); }

/* ------- 字号档（font-sm）4 列矩阵：紧凑 ------- */
.sub-grid.font-sm .card { padding: 9px 10px 9px 13px; border-radius: 10px; }
.sub-grid.font-sm .card .badge { top: 8px; right: 8px; width: 22px; height: 22px; font-size: 11px; border-radius: 6px; }
.sub-grid.font-sm .card .body { padding-right: 30px; }
.sub-grid.font-sm .card h3 { font-size: 13px; }
.sub-grid.font-sm .card p  { font-size: 11px; min-height: 30px; line-clamp: 2; margin-bottom: 6px; }
.sub-grid.font-sm .card .foot { font-size: 11px; }
.sub-grid.font-sm .card .count { padding: 1px 8px; font-size: 11px; }
.sub-grid.font-sm .card .go { font-size: 11px; }

/* ------- 字号档（font-md）3 列：中 ------- */
.sub-grid.font-md .card { padding: 10px 12px 10px 14px; }
.sub-grid.font-md .card .badge { top: 10px; right: 10px; width: 26px; height: 26px; font-size: 12px; }
.sub-grid.font-md .card h3 { font-size: 15px; }
.sub-grid.font-md .card p  { font-size: 12px; min-height: 36px; line-clamp: 2; }
.sub-grid.font-md .card .foot { font-size: 12px; }
.sub-grid.font-md .card .count { font-size: 11.5px; }
.sub-grid.font-md .card .go { font-size: 12px; }

/* ------- 字号档（font-lg）2 列：大 ------- */
.sub-grid.font-lg .card { padding: 12px 14px 12px 16px; }
.sub-grid.font-lg .card .badge { top: 12px; right: 12px; width: 30px; height: 30px; font-size: 13px; }
.sub-grid.font-lg .card h3 { font-size: 17px; }
.sub-grid.font-lg .card p  { font-size: 12.5px; min-height: 40px; line-clamp: 2; }
.sub-grid.font-lg .card .foot { font-size: 12.5px; }
.sub-grid.font-lg .card .count { font-size: 12.5px; }
.sub-grid.font-lg .card .go { font-size: 12.5px; }

/* ------- 字号档（font-xl）1 列单张独占：最大 ------- */
.sub-grid.font-xl .card {
  padding: 18px 22px;
  min-height: 130px;
  display: flex;
  flex-direction: row;
  align-items: center;
}
.sub-grid.font-xl .card .badge {
  position: static;
  flex: 0 0 44px; width: 44px; height: 44px;
  font-size: 18px; border-radius: 10px;
  margin-right: 16px;
  box-shadow: 0 4px 12px rgba(31, 45, 61, .45);
}
.sub-grid.font-xl .card .body { flex: 1 1 auto; padding-right: 0; }
.sub-grid.font-xl .card h3 { font-size: 20px; white-space: normal; }
.sub-grid.font-xl .card p  { font-size: 14px; min-height: 0; line-height: 1.55; line-clamp: 2; margin-bottom: 8px; }
.sub-grid.font-xl .card .foot { font-size: 13px; }
.sub-grid.font-xl .card .count { font-size: 13px; padding: 3px 12px; }
.sub-grid.font-xl .card .go { font-size: 13px; }

/* 总图谱 featured 横卡（独占一行） */
.card.featured {
  display: flex; flex-direction: row; align-items: center;
  padding: 14px 18px; min-height: 0;
  background: linear-gradient(150deg, #4a3873 0%, #2c3e6b 45%, #1f6feb 100%);
  border-color: var(--accent, #4fa3ff);
  box-shadow: 0 10px 24px rgba(31, 111, 235, .28);
}
.card.featured .badge {
  position: static;
  flex: 0 0 36px; width: 36px; height: 36px;
  font-size: 16px; border-radius: 9px; margin-right: 14px;
}
.card.featured .body { flex: 1 1 auto; padding-right: 0; min-width: 0; }
.card.featured h3 { font-size: 16px; margin-bottom: 1px; white-space: normal; }
.card.featured p { font-size: 12px; line-height: 1.5; min-height: 0; margin-bottom: 4px; line-clamp: 1; }
.card.featured .foot { margin-top: 2px; font-size: 11.5px; }
.card.featured .count { background: rgba(255, 255, 255, .22); border-color: rgba(255, 255, 255, .4); padding: 2px 11px; }

/* ============================================================
 * 响应式：窄屏折叠
 * ============================================================ */
@media (max-width: 900px) {
  .bar-title { font-size: 18px; }
  .bar-stats { width: 100%; }
  .bar-actions { margin-left: 0; }
}
@media (max-width: 720px) {
  .sub-grid.cols-2,
  .sub-grid.cols-3,
  .sub-grid.cols-4 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>