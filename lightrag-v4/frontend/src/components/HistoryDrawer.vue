<!--
  HistoryDrawer.vue —— 左侧"历史对话"抽屉（v3 重构抽出）
  ------------------------------------------------------------
  原 QueryView.vue 的左侧抽屉（行 67-127 + 行 2272-2525 CSS）整体抽到此处。

  状态/持久化由 useConversations composable 提供（由父组件 QueryView 调用）。
  本组件是纯展示 + 透传事件，结构如下：
    - props：composable 暴露的 ref/function + currentMeta
    - emit：'new-chat' / 'load-conv' / 'delete-conv'
-->
<template>
  <aside class="hd-side" :class="{ open: showHistory }">
    <div class="hd-toggle" @click="toggleHistory"
      :title="showHistory ? '收起历史对话' : '展开历史对话'">
      <span class="hd-burger"><i></i><i></i><i></i></span>
      <span class="hd-toggle-label" v-if="!showHistory">会话</span>
    </div>

    <div class="hd-panel" v-show="showHistory">
      <header class="hd-head">
        <div class="hd-head-l">
          <WorkspaceBadge :meta="currentMeta" size="small" />
          <span class="hd-title">历史对话</span>
        </div>
        <div class="hd-head-r">
          <el-button size="small" type="primary" @click="$emit('new-chat')">+ 新建</el-button>
        </div>
      </header>

      <div class="hd-search">
        <el-input v-model="historyFilter" size="small" clearable placeholder="搜索对话…"></el-input>
      </div>

      <div class="hd-list" @click="cancelRename">
        <div v-if="filteredConvs.length === 0" class="hd-empty">
          <div class="hd-empty-icon">📭</div>
          <div v-if="historyFilter">没有匹配「{{ historyFilter }}」的对话</div>
          <div v-else>暂无历史对话<br><span class="hd-empty-tip">点右上角「+ 新建」开始一段新对话</span></div>
        </div>
        <div v-for="c in filteredConvs" :key="c.id" class="hd-item"
          :class="{ active: c.id === currentConvId }" @click.stop="$emit('load-conv', c.id)">
          <div class="hd-item-main">
            <div v-if="renamingId === c.id" class="hd-rename-input">
              <el-input v-model="renamingTitle" size="small" placeholder="新标题"
                @keydown.enter="commitRename"
                @keydown.esc="cancelRename"
                @blur="commitRename"></el-input>
            </div>
            <div v-else class="hd-item-title" :title="c.title"
              @dblclick.stop="startRename(c.id)">{{ c.title }}</div>
            <div class="hd-item-meta">
              <span class="hd-time">{{ fmtTime(c.updatedAt) }}</span>
              <span class="hd-sep">·</span>
              <span class="hd-msg">{{ c.msgCount }} 条消息</span>
            </div>
          </div>
          <div class="hd-item-actions" @click.stop>
            <el-button link size="small" class="hd-act-btn"
              @click.stop="startRename(c.id)" title="重命名">✎</el-button>
            <el-button link size="small" class="hd-act-btn hd-act-del"
              @click.stop="$emit('delete-conv', c.id)" title="删除">🗑</el-button>
          </div>
        </div>
      </div>

      <footer class="hd-foot">双击标题可重命名 · 保存在浏览器本地</footer>
    </div>
  </aside>
</template>

<script setup>
/* ============================================================
 * 父组件 QueryView 使用示例：
 *
 *   import HistoryDrawer from '../components/HistoryDrawer.vue';
 *   import { useConversations } from '../composables/useConversations.js';
 *
 *   const ws = ref('g00_master_all');
 *   const conv = useConversations(ws);
 *   const currentMeta = computed(() => wsMeta(ws.value));
 *
 *   <HistoryDrawer
 *     v-bind="conv"
 *     :current-meta="currentMeta"
 *     @new-chat="conv.newChat"
 *     @load-conv="onLoadConv"
 *     @delete-conv="conv.deleteConv" />
 *
 *   function onLoadConv(id) {
 *     const d = conv.loadConv(id);
 *     if (d && d.messages) messages.value = d.messages;
 *     else messages.value = [];
 *     closeHistory();  // 可选：加载完自动收起抽屉
 *   }
 * ============================================================ */
import { toRefs } from 'vue';
import WorkspaceBadge from './WorkspaceBadge.vue';

const props = defineProps({
  // 状态
  conversations:   { type: Array,  required: true },
  currentConvId:   { type: String, default: null },
  showHistory:     { type: Boolean, default: false },
  historyFilter:   { type: String, default: '' },
  renamingId:      { type: String, default: null },
  renamingTitle:   { type: String, default: '' },
  filteredConvs:   { type: Array,  required: true },
  currentMeta:     { type: Object, required: true },
  // 操作（来自 useConversations）
  fmtTime:         { type: Function, required: true },
  startRename:     { type: Function, required: true },
  commitRename:    { type: Function, required: true },
  cancelRename:    { type: Function, required: true },
  toggleHistory:   { type: Function, required: true },
});

defineEmits(['new-chat', 'load-conv', 'delete-conv']);

// 把 props 暴露给模板（Vue 3 setup + toRefs 是常用模式）
const {
  showHistory, historyFilter, renamingId, renamingTitle,
  filteredConvs, currentMeta, currentConvId,
  fmtTime, startRename, commitRename, cancelRename, toggleHistory,
} = toRefs(props);
</script>

<style scoped>
/* 样式完全沿用 QueryView.vue 原 .hd-*（v3 重构 0 改动 CSS）。 */
.hd-side {
  position: relative;
  flex: 0 0 auto;
  width: 46px;
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: linear-gradient(180deg, #1c2742 0%, #2c3e6b 100%);
  color: var(--chrome-text);
  transition: width 0.24s ease;
  overflow: hidden;
}
.hd-side.open {
  width: 300px;
  box-shadow: 6px 0 20px rgba(20, 30, 50, .18);
}
.hd-side .hd-toggle {
  flex: 0 0 auto;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: flex-start;
  gap: 8px;
  padding: 12px 0;
  cursor: pointer;
  user-select: none;
  min-height: 78px;
}
.hd-side .hd-toggle:hover {
  background: rgba(255, 255, 255, .06);
}
.hd-side.open .hd-toggle {
  flex-direction: row;
  justify-content: flex-start;
  padding: 12px 14px;
  gap: 10px;
  border-bottom: 1px solid rgba(255, 255, 255, .08);
}
.hd-burger {
  display: inline-flex;
  flex-direction: column;
  justify-content: center;
  gap: 3px;
  width: 22px;
  height: 18px;
  flex: 0 0 22px;
  margin: 0 auto;
}
.hd-burger i {
  display: block;
  height: 2px;
  border-radius: 2px;
  background: #d6e0f3;
}
.hd-toggle:hover .hd-burger i { background: #ffffff; }
.hd-side.open .hd-burger { margin: 0; }
.hd-toggle-label {
  font-size: 11px;
  color: #b6c4de;
  letter-spacing: 1px;
  writing-mode: vertical-rl;
}
.hd-side.open .hd-toggle-label {
  writing-mode: horizontal-tb;
  font-size: 13px;
  font-weight: 700;
  color: #d6e0f3;
  letter-spacing: 0;
}
.hd-side .hd-panel {
  flex: 1 1 auto;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.hd-panel .hd-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 10px 12px;
  background: linear-gradient(95deg, #223052, #2f4168);
  border-top: 1px solid rgba(255, 255, 255, .08);
  flex: 0 0 auto;
}
.hd-panel .hd-head-l {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.hd-panel .hd-head-l .bbadge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  border-radius: 6px;
  color: #fff;
  font-weight: 800;
  font-size: 13px;
  box-shadow: 0 1px 4px rgba(31, 45, 61, .3);
  flex: 0 0 24px;
}
.hd-panel .hd-title {
  font-size: 14px;
  font-weight: 700;
  color: #eef4fd;
  white-space: nowrap;
}
.hd-panel .hd-head-r {
  display: flex;
  align-items: center;
  gap: 6px;
}
.hd-panel .hd-search {
  padding: 9px 12px;
  flex: 0 0 auto;
  border-bottom: 1px solid rgba(255, 255, 255, .08);
}
.hd-panel .hd-search :deep(.el-input__inner) {
  background-color: rgba(255, 255, 255, .94) !important;
}
.hd-panel .hd-search :deep(.el-input__inner::placeholder) {
  color: var(--text-3);
}
.hd-panel .hd-list {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  padding: 8px 10px 12px;
}
.hd-panel .hd-item {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 6px;
  padding: 9px 10px;
  margin-bottom: 6px;
  border: 1px solid rgba(255, 255, 255, .12);
  border-radius: 9px;
  background: rgba(255, 255, 255, .05);
  cursor: pointer;
  transition: background 0.14s, border-color 0.14s, transform 0.14s, box-shadow 0.14s;
  position: relative;
}
.hd-panel .hd-item:hover {
  background: rgba(255, 255, 255, .12);
  border-color: #5b8ef0;
  transform: translateY(-1px);
  box-shadow: 0 6px 16px rgba(15, 26, 42, .35);
}
.hd-panel .hd-item.active {
  background: rgba(76, 120, 255, .24);
  border-color: #5b8ef0;
  box-shadow: inset 3px 0 0 #5b8ef0;
}
.hd-panel .hd-item-main {
  flex: 1 1 auto;
  min-width: 0;
}
.hd-panel .hd-rename-input {
  width: 100%;
  box-sizing: border-box;
  font-size: 13px;
  padding: 4px 8px;
  border: 1px solid #5b8ef0;
  border-radius: 6px;
  color: var(--text-1);
  background: #ffffff;
  outline: none;
}
.hd-panel .hd-item-title {
  font-size: 13px;
  font-weight: 600;
  color: #eef4fd;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  line-height: 1.45;
  user-select: none;
}
.hd-panel .hd-item.active .hd-item-title {
  color: #ffffff;
  font-weight: 700;
}
.hd-panel .hd-item-meta {
  font-size: 11px;
  color: #9fb0cf;
  margin-top: 3px;
  display: flex;
  align-items: center;
  gap: 5px;
  white-space: nowrap;
}
.hd-panel .hd-item-actions {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  opacity: 0;
  transition: opacity 0.14s;
  gap: 2px;
}
.hd-panel .hd-item:hover .hd-item-actions,
.hd-panel .hd-item.active .hd-item-actions {
  opacity: 1;
}
.hd-panel .hd-act-btn {
  padding: 3px 6px !important;
  height: auto !important;
  min-height: 0 !important;
  font-size: 13px;
  border: 1px solid rgba(255, 255, 255, .2);
  border-radius: 6px;
  background: rgba(255, 255, 255, .08);
  color: #dbe4f5;
  transition: background 0.15s, border-color 0.15s, color 0.15s;
}
.hd-panel .hd-act-btn:hover {
  color: #ffffff;
  background: rgba(255, 255, 255, .18);
  border-color: #5b8ef0;
}
.hd-panel .hd-act-btn.hd-act-del:hover {
  color: #ff8a8a;
  background: rgba(220, 38, 38, .28);
  border-color: #b54c4c;
}
.hd-panel .hd-empty {
  padding: 48px 18px;
  text-align: center;
  color: #9fb0cf;
  font-size: 13px;
  line-height: 1.9;
}
.hd-panel .hd-empty-icon {
  font-size: 32px;
  margin-bottom: 8px;
}
.hd-panel .hd-empty-tip {
  font-size: 11.5px;
  color: #7f90ae;
}
.hd-panel .hd-foot {
  flex: 0 0 auto;
  padding: 8px 12px;
  font-size: 11px;
  color: #7f90ae;
  border-top: 1px solid rgba(255, 255, 255, .08);
  background: rgba(0, 0, 0, .10);
}
</style>
