<!--
  ============================================================================
  HistoryDrawer.vue —— 左侧"历史对话"抽屉（V3 重构抽出）
  ============================================================================
  原 QueryView.vue 的左侧抽屉（行 67-127 + 行 2272-2525 CSS）整体抽到此处。

  状态/持久化由 useConversations composable 提供（父组件 QueryView 调用）。
  本组件是纯展示 + 透传事件，结构如下：
    - props：composable 暴露的 ref/function + currentMeta
    - emit：'new-chat' / 'load-conv' / 'delete-conv'
============================================================================
-->
<template>
  <!--
    抽屉整体：两根 state（折叠/展开）
      hd-side：根容器（深蓝渐变工具栏）
      hd-side.open：展开态，width 变 300px + 投影
  -->
  <aside class="hd-side" :class="{ open: showHistory }">
    <!--
      汉堡按钮（折叠态可见）：点一下展开抽屉
      <button> 用 <span> 模拟（保留汉堡条样式，.hd-burger 三条横线）
      v-if="!showHistory"：展开态不显示这条小标签
    -->
    <div class="hd-toggle" @click="toggleHistory"
      :title="showHistory ? '收起历史对话' : '展开历史对话'">
      <span class="hd-burger"><i></i><i></i><i></span>
      <span class="hd-toggle-label" v-if="!showHistory">会话</span>
    </div>

    <!--
      抽屉面板（展开态显示）
        hd-head：顶部，徽标 + "历史对话"标题 + [+ 新建] 按钮
        hd-search：搜索框（按历史问答内容过滤）
        hd-list：对话列表（scrollable）
        hd-foot：底部提示
      v-show="showHistory"：用 v-show 而不是 v-if，保留 DOM 减少重渲开销
    -->
    <div class="hd-panel" v-show="showHistory">
      <header class="hd-head">
        <div class="hd-head-l">
          <!--
            WorkspaceBadge 子组件：彩色方块 + 单字
            :meta="currentMeta"：直接传对象（避免再走 wsMeta 查找）
            size="small"：紧凑尺寸
          -->
          <WorkspaceBadge :meta="currentMeta" size="small" />
          <span class="hd-title">历史对话</span>
        </div>
        <div class="hd-head-r">
          <!--
            新建按钮：@click="$emit('new-chat')" 让父级接管
            type="primary"：主品牌蓝色
          -->
          <el-button size="small" type="primary" @click="$emit('new-chat')">+ 新建</el-button>
        </div>
      </header>

      <!-- 搜索框：v-model 绑 historyFilter（父级 ref）；clearable 显示 ✕ 清空按钮 -->
      <div class="hd-search">
        <el-input v-model="historyFilter" size="small" clearable placeholder="搜索对话…"></el-input>
      </div>

      <!--
        对话列表
          @click="cancelRename"：点击列表空白处取消重命名态（避免双击标题时被立刻取消）
          v-for="c in filteredConvs"：按父级过滤后的数组
          @click.stop="$emit('load-conv', c.id)"：点击某条 → 通知父级加载
          :class="{ active: c.id === currentConvId }"：当前选中态
        点击事件用 .stop 防止冒泡触发列表的 cancelRename
      -->
      <div class="hd-list" @click="cancelRename">
        <!--
          空态：没匹配项 / 没历史
          v-if="filteredConvs.length === 0"
        -->
        <div v-if="filteredConvs.length === 0" class="hd-empty">
          <div class="hd-empty-icon">📭</div>
          <div v-if="historyFilter">没有匹配「{{ historyFilter }}」的对话</div>
          <div v-else>暂无历史对话<br><span class="hd-empty-tip">点右上角「+ 新建」开始一段新对话</span></div>
        </div>

        <!--
          对话项
            :key="c.id"：用业务 id 当 key
            :class="{ active: c.id === currentConvId }"：当前选中态
            @click.stop：阻止冒泡（避免点对话项时把外层取消重命名）
          子节点：
            hd-item-main：左：标题 + 时间
            hd-item-actions：右：✎ 重命名 / 🗑 删除
        -->
        <div v-for="c in filteredConvs" :key="c.id" class="hd-item"
          :class="{ active: c.id === currentConvId }" @click.stop="$emit('load-conv', c.id)">
          <div class="hd-item-main">
            <!--
              双击重命名：
                默认显示标题
                点两次 = 重命名模式（input + 自动 focus 提交）
                @dblclick.stop：阻止冒泡 + 不让 load-conv 误触发
            -->
            <div v-if="renamingId === c.id" class="hd-rename-input">
              <el-input v-model="renamingTitle" size="small" placeholder="新标题"
                @keydown.enter="commitRename"
                @keydown.esc="cancelRename"
                @blur="commitRename"></el-input>
            </div>
            <div v-else class="hd-item-title" :title="c.title"
              @dblclick.stop="startRename(c.id)">{{ c.title }}</div>
            <!-- 元数据行：时间 + 消息数 -->
            <div class="hd-item-meta">
              <span class="hd-time">{{ fmtTime(c.updatedAt) }}</span>
              <span class="hd-sep">·</span>
              <span class="hd-msg">{{ c.msgCount }} 条消息</span>
            </div>
          </div>
          <!--
            操作组：✎ / 🗑
              hover / active 时才显示（opacity 0 → 1）
              @click.stop：阻止冒泡（不让点击按钮误触发 load-conv）
          -->
          <div class="hd-item-actions" @click.stop>
            <el-button link size="small" class="hd-act-btn"
              @click.stop="startRename(c.id)" title="重命名">✎</el-button>
            <el-button link size="small" class="hd-act-btn hd-act-del"
              @click.stop="$emit('delete-conv', c.id)" title="删除">🗑</el-button>
          </div>
        </div>
      </div>

      <!-- 底部提示 -->
      <footer class="hd-foot">双击标题可重命名 · 保存在浏览器本地</footer>
    </div>
  </aside>
</template>

<script setup>
/* ============================================================================
 * Imports
 * ----------------------------------------------------------------------------
 * toRefs —— 把 props（一个普通对象）拆成 ref 集合
 *   这样模板可以直接用 {{ historyFilter }} 而不用 props.historyFilter
 * WorkspaceBadge 子组件（顶部显示当前 workspace 的彩色徽标）
 * ============================================================================ */
import { toRefs } from 'vue';
// WorkspaceBadge：彩色方块徽标
import WorkspaceBadge from './WorkspaceBadge.vue';

/* ============================================================================
 * Props 定义（defineProps：组件对外接收，from useConversations）
 * ----------------------------------------------------------------------------
 *   状态：
 *     conversations   —— 对话列表 [{id, title, messages, msgCount, updatedAt}, ...]
 *     currentConvId   —— 当前选中对话 id
 *     showHistory     —— 抽屉是否展开
 *     historyFilter   —— 搜索框内容
 *     renamingId      —— 当前正在重命名的对话 id（null = 无）
 *     renamingTitle   —— 重命名输入框的临时值
 *     filteredConvs   —— 父级过滤后的列表（用于渲染）
 *     currentMeta     —— workspace 元数据 {name, color, badge}
 *   操作（来自 useConversations）：
 *     fmtTime         —— 时间格式化函数
 *     startRename     —— 开始重命名（把 id 写到 renamingId）
 *     commitRename    —— 提交新标题
 *     cancelRename    —— 取消重命名
 *     toggleHistory   —— 切换抽屉展开/收起
 * ============================================================================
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
 *     closeHistory();
 *   }
 * ============================================================================
 */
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

/* ============================================================================
 * Emits 声明（对外事件，由父级监听）
 * ----------------------------------------------------------------------------
 *   new-chat   —— 用户点了 [+ 新建] 按钮
 *   load-conv  —— 用户点了某条对话项（id 在 payload）
 *   delete-conv —— 用户点了某条对话项的 🗑 按钮
 * ============================================================================
 */
defineEmits(['new-chat', 'load-conv', 'delete-conv']);

/* ============================================================================
 * toRefs 拆包（把 props 拆成独立的 ref，让模板可以解构使用）
 * ----------------------------------------------------------------------------
 * 例如：原来要写 props.historyFilter；拆后直接 {{ historyFilter }} 即可。
 * 解构出来的字段保持响应性（与原 props 一致）。
 * ============================================================================
 */
const {
    showHistory, historyFilter, renamingId, renamingTitle,
    filteredConvs, currentMeta, currentConvId,
    fmtTime, startRename, commitRename, cancelRename, toggleHistory,
} = toRefs(props);
</script>

<style scoped>
/* ============================================================================
 * 抽屉根容器（深蓝渐变工具栏）
 * ----------------------------------------------------------------------------
 * 样式完全沿用 QueryView.vue 原 .hd-*（v3 重构 0 改动 CSS）。
 * 下面每条规则都给出注释，描述其视觉用途。
 * ============================================================================ */
.hd-side {
    position: relative;             /* 相对定位（让绝对子元素能对齐左边） */
    flex: 0 0 auto;                  /* flex 容器中：宽度固定为 46px，不伸缩 */
    width: 46px;                     /* 收起时的"汉堡条"宽度 */
    display: flex;
    flex-direction: column;         /* 子元素纵向排列（汉堡条 → 面板） */
    min-height: 0;
    /* 深蓝渐变背景让抽屉看起来"专业工具栏" */
    background: linear-gradient(180deg, #1c2742 0%, #2c3e6b 100%);
    color: var(--chrome-text);
    /* 收起 / 展开的过渡动画 */
    transition: width 0.24s ease;
    overflow: hidden;                    /* 内容超出时裁剪，配合宽度动画 */
}
/* 展开：变成 300px + 阴影，让"工具栏滑出"的感觉更强 */
.hd-side.open {
    width: 300px;
    box-shadow: 6px 0 20px rgba(20, 30, 50, .18);
}

/* 汉堡条按钮：竖排（收起时）/ 横排（展开时） */
.hd-side .hd-toggle {
    flex: 0 0 auto;
    display: flex;
    flex-direction: column;         /* 收起时竖排，让"会话"标签垂直显示 */
    align-items: center;
    justify-content: flex-start;
    gap: 8px;
    padding: 12px 0;
    cursor: pointer;                 /* 鼠标变手型 */
    user-select: none;               /* 文字不可选中 */
    min-height: 78px;               /* 给个最小高度让按钮"够高" */
}
.hd-side .hd-toggle:hover {
    background: rgba(255, 255, 255, .06);  /* hover 时轻微高亮 */
}
/* 展开时汉堡条变成顶部横排按钮 */
.hd-side.open .hd-toggle {
    flex-direction: row;
    justify-content: flex-start;
    padding: 12px 14px;
    gap: 10px;
    border-bottom: 1px solid rgba(255, 255, 255, .08);
}

/* 三条小横线（汉堡条本体） */
.hd-burger {
    display: inline-flex;
    flex-direction: column;
    justify-content: center;
    gap: 3px;                          /* 三条线之间 3px 间距 */
    width: 22px;
    height: 18px;
    flex: 0 0 22px;
    margin: 0 auto;                   /* 收起时居中 */
}
.hd-burger i {
    display: block;
    height: 2px;
    border-radius: 2px;
    background: #d6e0f3;
}
.hd-toggle:hover .hd-burger i { background: #ffffff; }   /* hover 时变白 */
.hd-side.open .hd-burger { margin: 0; }                  /* 展开时不居中 */

/* "会话" 文字（收起时竖排，展开时横排） */
.hd-toggle-label {
    font-size: 11px;
    color: #b6c4de;
    letter-spacing: 1px;
    /* 收起时竖向排列（垂直文字），展开时改回横向 */
    writing-mode: vertical-rl;
}
.hd-side.open .hd-toggle-label {
    writing-mode: horizontal-tb;
    font-size: 13px;
    font-weight: 700;
    color: #d6e0f3;
    letter-spacing: 0;
}

/* 抽屉面板（展开时才显示） */
.hd-side .hd-panel {
    flex: 1 1 auto;                  /* 占满剩余高度 */
    min-height: 0;
    display: flex;
    flex-direction: column;
    overflow: hidden;
}

/* 头部：workspace 徽标 + 标题 + 新建按钮 */
.hd-panel .hd-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 6px;
    padding: 10px 12px;
    background: linear-gradient(95deg, #223052, #2f4168);   /* 顶部深蓝渐变 */
    border-top: 1px solid rgba(255, 255, 255, .08);
    flex: 0 0 auto;                                     /* 固定高度，不参与伸缩 */
}
.hd-panel .hd-head-l {
    display: flex;
    align-items: center;
    gap: 8px;
    min-width: 0;
}
/* WorkspaceBadge 徽标（24×24） */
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

/* 搜索框 */
.hd-panel .hd-search {
    padding: 9px 12px;
    flex: 0 0 auto;
    border-bottom: 1px solid rgba(255, 255, 255, .08);
}
/* :deep() 穿透到 Element Plus 内部选择器，把搜索框背景改成白色（默认是透明） */
.hd-panel .hd-search :deep(.el-input__inner) {
    background-color: rgba(255, 255, 255, .94) !important;
}
.hd-panel .hd-search :deep(.el-input__inner::placeholder) {
    color: var(--text-3);
}

/* 对话列表（可滚动） */
.hd-panel .hd-list {
    flex: 1 1 auto;
    min-height: 0;
    overflow-y: auto;
    padding: 8px 10px 12px;
}

/* 每条对话项 */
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
    /* hover / active 时都有平滑过渡 */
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
    /* 左侧 3px 蓝色竖条，标识"当前选中" */
    box-shadow: inset 3px 0 0 #5b8ef0;
}
.hd-panel .hd-item-main {
    flex: 1 1 auto;
    min-width: 0;
}
/* 重命名输入框：默认隐藏，触发后变成 input */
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
/* 对话标题：单行省略 */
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
/* 时间 + 消息数元数据行 */
.hd-panel .hd-item-meta {
    font-size: 11px;
    color: #9fb0cf;
    margin-top: 3px;
    display: flex;
    align-items: center;
    gap: 5px;
    white-space: nowrap;
}

/* hover / 选中时才显示的操作组（✎ 重命名 / 🗑 删除） */
.hd-panel .hd-item-actions {
    flex: 0 0 auto;
    display: flex;
    align-items: center;
    opacity: 0;                       /* 默认透明，hover 才出现 */
    transition: opacity 0.14s;
    gap: 2px;
}
.hd-panel .hd-item:hover .hd-item-actions,
.hd-panel .hd-item.active .hd-item-actions {
    opacity: 1;
}

/* ✎ / 🗑 按钮样式：玻璃质感 */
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
/* 删除按钮：hover 变红 */
.hd-panel .hd-act-btn.hd-act-del:hover {
    color: #ff8a8a;
    background: rgba(220, 38, 38, .28);
    border-color: #b54c4c;
}

/* 空态：没对话 / 没匹配 */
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

/* 底部"双击重命名 + 保存本地"提示 */
.hd-panel .hd-foot {
    flex: 0 0 auto;
    padding: 8px 12px;
    font-size: 11px;
    color: #7f90ae;
    border-top: 1px solid rgba(255, 255, 255, .08);
    background: rgba(0, 0, 0, .10);
}
</style>