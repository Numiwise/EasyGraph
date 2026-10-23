<!--
  HistoryDrawer.vue —— 左侧历史对话抽屉（从 QueryView 拆分）
  业务：会话列表展开/收起、搜索过滤、重命名、删除、加载会话
  通过 props 接收外部状态，通过 emits 回调把操作交回 QueryView
-->
<template>
  <aside class="hd-side" :class="{ open: showHistory }">
    <div class="hd-toggle" @click="$emit('toggle-history')"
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

      <!-- 对话列表（v-show 仅控制整体可见性，filteredConvs 是按 historyFilter 过滤后的） -->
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
                :ref="(el) => el && renameRefs.set(c.id, el)"
                @keydown.enter="commitRename()"
                @keydown.esc="cancelRename()"
                @blur="commitRename()"></el-input>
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
// Vue 基础能力：ref 存可变状态，computed 做搜索过滤，nextTick 等 DOM 渲染完再聚焦
import { ref, computed, nextTick } from 'vue';
// 工作区徽标：把当前会话所属工作区的首字母 + 配色显示在抽屉头部
import WorkspaceBadge from '../../components/WorkspaceBadge.vue';

/* ============================================================================
 * Props / Emits —— 与父组件 QueryView 的分工
 * ============================================================================
 * 这个抽屉自己不存会话数据、也不调接口：会话列表由 QueryView 从后端/本地取回后
 * 以 props 下发；抽屉只负责"展示 + 收集用户意图"，再通过 emit 交回父组件执行。
 * 这样避免两处各存一份列表，导致删除/重命名后两边不同步。
 *
 * props：
 *   conversations —— 全量会话列表（父组件持有，本组件只读；重命名按约定改 title）
 *   currentConvId —— 当前打开的会话 id，用于高亮选中项
 *   currentMeta   —— 当前工作区元信息，交给 WorkspaceBadge 显示
 *   showHistory   —— 抽屉展开状态，由父组件控制（点汉堡按钮 emit toggle-history）
 * emits：
 *   toggle-history 收起/展开
 *   new-chat       新建会话
 *   load-conv      点某条会话，交给父组件去加载消息
 *   delete-conv    删除某条会话（父组件负责二次确认与落库）
 *   rename-commit  重命名已写入 meta 后，通知父组件持久化
 * ============================================================================ */
// defineProps：父 → 子单向数据；改 props 里的对象字段属于"共享引用"的约定用法
const props = defineProps({
  // 全量会话列表；父组件已按更新时间倒排好，这里只负责过滤与渲染
  conversations: { type: Array, required: true },
  // 当前打开的会话 id；用于给列表项加 active 高亮
  currentConvId: { type: [String, Number], default: null },
  // 当前工作区元信息（名称/配色），传给头部徽标
  currentMeta: { type: Object, default: () => ({}) },
  // 抽屉是否展开；展开才 v-show 面板，收起时只剩一条汉堡竖条
  showHistory: { type: Boolean, default: false }
});

// defineEmits：子 → 父的事件通道，所有写操作都回传 QueryView 执行
const emit = defineEmits(['toggle-history', 'new-chat', 'load-conv', 'delete-conv', 'rename-commit']);

/* ============================================================================
 * 本地状态 —— 只服务于"搜索"和"行内重命名"这两件纯 UI 的事
 * ============================================================================ */
// 搜索框内容：只影响展示（下面的 filteredConvs），不改动真实列表
const historyFilter = ref('');
// 正在重命名的会话 id；null 表示当前没有任何一行处于编辑态
const renamingId = ref(null);
// 重命名输入框里的临时标题，回车/失焦时才写回会话 meta
const renamingTitle = ref('');
// 重命名 input 的组件实例（Map: 会话 id → el-input 组件），nextTick 后靠它聚焦
const renameRefs = new Map();

/* ============================================================================
 * 搜索过滤
 * ============================================================================ */
// computed：依赖 conversations 与 historyFilter，任一变化才重新过滤，避免每次渲染都算
const filteredConvs = computed(() => {
  // props 兜底成空数组，父组件初始未加载时也不会报错
  const arr = props.conversations || [];
  // 关键词统一去空格 + 转小写，实现大小写不敏感匹配
  const kw = (historyFilter.value || '').trim().toLowerCase();
  // 空关键词直接返回全量，保持后端给的顺序（最近会话在前）
  if (!kw) return arr;
  // 标题或最后一条用户发言命中即保留：用户常靠"我问过什么"回忆会话
  return arr.filter(c =>
    // 命中标题
    (c.title && String(c.title).toLowerCase().includes(kw)) ||
    // 或者命中最后一条用户消息
    (c.lastUserText && String(c.lastUserText).toLowerCase().includes(kw))
  );
});

/* ============================================================================
 * 时间格式化 —— 列表每行都要显示，做成纯函数，不引入第三方日期库
 * ============================================================================ */
/**
 * fmtTime —— 把毫秒时间戳变成人话：
 * 刚刚 / N 分钟前 / 时:分（今天）/ 昨天 / 月-日（今年）/ 年-月-日（跨年）。
 * 越近的时间说得越细，越远的时间越粗，帮用户快速定位"什么时候聊的"。
 */
function fmtTime(ts) {
  // 没有时间戳（老数据）就不显示，避免渲染出 Invalid Date
  if (!ts) return '';
  // 当前时刻，用来算相对时间
  const now = Date.now();
  // 与当前时刻的差值（毫秒）
  const diff = now - ts;
  // 一分钟内：显示"刚刚"，比精确到秒更有亲和力
  if (diff < 60 * 1000) return '刚刚';
  // 一小时内：换算成分钟，向下取整避免出现"0 分钟前"
  if (diff < 60 * 60 * 1000) return Math.floor(diff / 60000) + ' 分钟前';
  // 把时间戳转成 Date，后面要做"同一天/昨天/同年"判断
  const d = new Date(ts);
  // 今天的 Date，用来比对是否同一天、同一年
  const today = new Date();
  // 同一天只显示时:分，今天发生的事不需要再带日期
  const sameDay = d.toDateString() === today.toDateString();
  // 今天是同一天的分支
  if (sameDay) {
    // 小时补足两位后拼上冒号
    return d.getHours().toString().padStart(2, '0') + ':' +
      // 分钟补足两位，得到 09:05 这种格式
      d.getMinutes().toString().padStart(2, '0');
  }
  // 昨天的 Date（当前时间减 24 小时）
  const yest = new Date(today.getTime() - 86400000);
  // 昨天只显示"昨天"，比 10-22 这种日期更好读
  if (d.toDateString() === yest.toDateString()) return '昨天';
  // 今年内的日期只显示 月-日，省掉重复的年份
  if (d.getFullYear() === today.getFullYear()) {
    // 月份从 0 开始，所以要 +1 再补零
    return (d.getMonth() + 1).toString().padStart(2, '0') + '-' +
      // 日期补零
      d.getDate().toString().padStart(2, '0');
  }
  // 跨年：显示完整 年-月-日，避免 12-31 到底是哪年说不清
  return d.getFullYear() + '-' +
    // 月份 +1 后补零
    (d.getMonth() + 1).toString().padStart(2, '0') + '-' +
    // 日期补零
    d.getDate().toString().padStart(2, '0');
}

/* ============================================================================
 * 行内重命名
 * 流程：双击标题 → 进入编辑态并聚焦 → 回车/失焦提交（或 Esc 取消）→ emit 给父组件落库
 * ============================================================================ */
/**
 * startRename —— 双击标题进入行内编辑：把标题放进草稿并聚焦输入框。
 * 输入框由 v-if 控制，要等 DOM 渲染出来才能拿节点，所以用 nextTick。
 */
function startRename(id) {
  // 先用 id 找到对应会话，避免对已被删掉的会话进入编辑态
  const meta = (props.conversations || []).find(c => c.id === id);
  // 找不到就放弃（列表可能刚被父组件刷新掉）
  if (!meta) return;
  // 记录正在编辑的行：模板靠它决定这一行显示输入框还是标题
  renamingId.value = id;
  // 草稿预填当前标题，用户改一个字不用重打
  renamingTitle.value = meta.title || '';
  // 等下一轮 DOM 更新（输入框渲染出来）再聚焦
  nextTick(() => {
    // 从 Map 里取出这一行注册的 el-input 组件实例
    const comp = renameRefs.get(id);
    // el-input 的原生 textarea/input 挂在 $refs.input 上，取不到就跳过
    const inp = comp && comp.$refs ? comp.$refs.input : null;
    // 拿到原生节点才聚焦
    if (inp && inp.focus) {
      // 聚焦输入框，用户可以直接打字
      inp.focus();
      // 全选原标题，打字即覆盖；节点不支持 select 就跳过
      if (inp.select) inp.select();
    }
  });
}

/**
 * commitRename —— 回车或失焦时提交：写回会话标题，再发事件让父组件持久化。
 * 行内直接改 meta.title 是与父组件的约定（共享对象引用），父组件收到
 * rename-commit 后负责把整个列表存回后端/本地存储。
 * 这个函数同时挂在 keydown.enter 和 blur 上：先清空 renamingId，
 * 回车后紧跟着的那次 blur 就会在开头的判空处直接返回，不会重复提交。
 */
function commitRename() {
  // 没有正在编辑的行就直接退出（blur 在非编辑态也会冒上来）
  if (!renamingId.value) return;
  // 找到正在编辑的那条会话
  const meta = (props.conversations || []).find(c => c.id === renamingId.value);
  // 会话可能已被删除，能取到才写回
  if (meta) {
    // 标题去空格并限长 60，避免超长标题把侧栏撑坏
    const t = (renamingTitle.value || '').trim().slice(0, 60);
    // 空标题回退成默认名，保证列表里永远有字可看
    meta.title = t || '新对话';
    // 通知父组件持久化：写 localStorage 或调接口都由父组件决定
    emit('rename-commit', renamingId.value);
  }
  // 退出编辑态，模板切回只读标题
  renamingId.value = null;
  // 清空草稿，下次进编辑态会重新从 meta 预填
  renamingTitle.value = '';
}

// cancelRename —— 点空白处或按 Esc：放弃这次修改，标题保持原样
function cancelRename() {
  // 退出编辑态，模板切回只读标题
  renamingId.value = null;
  // 丢掉草稿，下次进编辑态会重新从 meta 预填
  renamingTitle.value = '';
}
</script>

<style scoped>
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
