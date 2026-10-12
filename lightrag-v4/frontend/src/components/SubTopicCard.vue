<!--
  ============================================================================
  SubTopicCard.vue —— 专题子图卡片（紫色横向长方形 V2 风格）
  ============================================================================
  业务用途：
    首页（HomeView）和专题详情页（TopicView）都用同款紫色子图卡：
      - 左侧大图标（黄底白字单字 "人/路/荔/史/岭/产"）
      - 中间标题 + 描述（2 行截断）
      - 右侧"实体+关系"统计 + "进入图谱"按钮
    卡背景按子图 ws 配色渐变（前端维护 WS_COLORS 映射）。
    抽成组件后两块复用同一份 UI / 样式 / 行为。

  Props：
    sub           —— 必填，子图对象 {id, name, desc, icon, iconBg, gradient, entities, relations}
    active        —— 当前选中态（TopicView 用，HomeView 不用）
    showUploadBtn —— 是否显示"上传文档"按钮（HomeView true，TopicView false）

  Emits：
    select —— 用户点击卡片主体（跳到子图详情）
    upload —— 用户点"上传文档"按钮

  设计原则：
    1. 受控：选中态由父组件传 prop，组件不维护内部"是否选中"（避免双向状态污染）
    2. 语义化 class：active / size 让 CSS 接管所有视觉
    3. 配色让父传 sub.gradient：组件不写死颜色，方便后续调整 ws 调色板
============================================================================
-->
<template>
  <!--
    一张紫色长方形卡：左图标 + 中描述 + 右统计+按钮
    @click 触发 select 事件（不带参数，父组件决定跳哪）
    class="sub-card"：基础样式
    class="{ active }"：是否当前选中
    :style="{ background: sub.gradient }"：动态背景（父传 sub.gradient）
  -->
  <div class="sub-card" :class="{ active }" :style="{ background: sub.gradient }" @click="$emit('select')">
    <!-- 左侧大图标（彩色方块） -->
    <div class="sub-icon" :style="{ background: sub.iconBg }">{{ sub.icon }}</div>

    <!-- 中间：标题 + 描述 -->
    <div class="sub-body">
      <h4>{{ sub.name }}</h4>
      <p class="sub-desc">{{ sub.desc || '（无描述）' }}</p>
    </div>

    <!-- 右侧：统计 + 操作按钮 -->
    <div class="sub-side">
      <!-- 实体 · 关系（用 · 隔开） -->
      <div class="sub-stats">
        <span><b>{{ sub.entities }}</b> 实体</span>
        <span class="dot">·</span>
        <span><b>{{ sub.relations }}</b> 关系</span>
      </div>
      <!-- 操作按钮组 -->
      <div class="sub-actions" @click.stop>
        <!-- 上传文档按钮（HomeView 用，TopicView 不用 → 受 showUploadBtn 控制） -->
        <el-button
            v-if="showUploadBtn"
            round size="small" type="warning" plain
            @click="$emit('upload')">📤 上传文档</el-button>
        <!-- 进入按钮（两边都用） -->
        <el-button round size="small" type="primary" plain @click="$emit('select')">进入 →</el-button>
      </div>
    </div>
  </div>
</template>

<script setup>
/* =============================================================
 * Props 定义
 * -------------------------------------------------------------
 * sub           —— 必填，子图对象：
 *                  { id, name, desc, icon, iconBg, gradient, entities, relations }
 *                  父组件（HomeView/TopicView）已算好整个对象传进来，组件不做计算
 * active        —— 是否高亮（TopicView 用，HomeView 不用）
 * showUploadBtn —— 是否渲染"上传文档"按钮（HomeView true，TopicView false）
 * ============================================================= */
defineProps({
  sub:           { type: Object, required: true },
  active:        { type: Boolean, default: false },
  showUploadBtn: { type: Boolean, default: false }
});

/* =============================================================
 * 事件：让父组件决定"跳哪 / 调什么 API"
 * -------------------------------------------------------------
 * select —— 用户点击卡片或"进入"按钮
 * upload —— 用户点"上传文档"按钮（只有 showUploadBtn=true 才触发）
 * ============================================================= */
defineEmits(['select', 'upload']);
</script>

<style scoped>
/* ================================================================
 * 卡片整体（紫色横向长方形：左大图标 + 中描述 + 右统计+按钮）
 * ================================================================ */
.sub-card {
  border-radius: 12px;
  padding: 14px 16px;
  color: #fff;
  cursor: pointer;
  box-shadow: 0 6px 16px rgba(64, 80, 200, .22);
  transition: transform .15s, box-shadow .15s, outline .15s;
  display: grid;
  /* 64px 图标 + 1fr 内容 + auto 操作区 */
  grid-template-columns: 64px minmax(0, 1fr) auto;
  align-items: center;
  gap: 14px;
  min-height: 124px;
  /* 默认外描边透明，激活时变金色（见 .active） */
  outline: 2px solid transparent;
}
/* hover 时浮起 + 投影加深 */
.sub-card:hover {
  transform: translateY(-2px);
  box-shadow: 0 12px 24px rgba(64, 80, 200, .34);
}
/* 选中态：金色 2px 描边（TopicView 切到当前子图时高亮） */
.sub-card.active {
  outline: 2px solid #f59e0b;
}

/* ================================================================
 * 左侧大图标（黄底白字单字）
 * ================================================================ */
.sub-icon {
  width: 48px;
  height: 48px;
  border-radius: 10px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 18px;
  font-weight: 800;
  flex: 0 0 auto;
}

/* ================================================================
 * 中间：标题 + 描述
 * ================================================================ */
.sub-body { min-width: 0; }
.sub-body h4 {
  margin: 0 0 4px;
  font-size: 15px;
  font-weight: 800;
  /* 标题超长时省略 */
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.sub-desc {
  margin: 0;
  font-size: 12px;
  line-height: 1.55;
  opacity: .92;
  /* 描述最多 2 行（webkit box 截断） */
  overflow: hidden;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}

/* ================================================================
 * 右侧：统计 + 操作按钮
 * ================================================================ */
.sub-side {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 8px;
  flex: 0 0 auto;
}
.sub-stats {
  font-size: 12.5px;
  /* 半透明白色背景让文字在彩色卡上更清晰 */
  background: rgba(255, 255, 255, .15);
  border-radius: 6px;
  padding: 5px 10px;
  backdrop-filter: blur(8px);
  white-space: nowrap;
}
.sub-stats .dot {
  margin: 0 6px;
  opacity: .55;
}
.sub-stats b {
  color: #fef3c7;             /* 金色加粗数字，在紫色背景上突出 */
  font-weight: 800;
}
.sub-actions {
  display: flex;
  gap: 6px;
}
/* 让按钮在彩色卡上保持半透明白色"玻璃"质感 */
.sub-actions :deep(.el-button) {
  background: rgba(255, 255, 255, .18) !important;
  border: 1px solid rgba(255, 255, 255, .45) !important;
  color: #fff !important;
  font-weight: 600;
  backdrop-filter: blur(6px);
}
</style>