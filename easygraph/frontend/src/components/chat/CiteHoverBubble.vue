<!--
  CiteHoverBubble.vue —— 引用 [n] 悬浮气泡
  ------------------------------------------------------------
  业务用途：
    LLM 回答里经常出现 [1][2][3] 这种引用编号。
    当用户把鼠标悬停在某个 [n] 上时，我们希望浮出一个气泡，显示这条
    引用对应的"原文片段"，点击气泡里的标题可以跳转到原始网页。
    本组件就是这个气泡的可复用版本。

  用法（见 QueryView）：
    const showHover = ref(false);
    const hover = ref({ x:0, y:0, title:'', content:'' });
    <span @mouseenter="onChatOver($event, refItem)" @mouseleave="scheduleHide">
       [1]
    </span>
    <CiteHoverBubble
        :visible="showHover"
        :x="hover.x" :y="hover.y"
        :title="hover.title" :content="hover.content"
        @leave="showHover = false"
        @enter="cancelHide" @move="cancelHide" />
    // 父组件拿到的 scheduleHide / cancelHide 通过 ref.defineExpose 调用
    // 让用户从引用号"平滑过渡"到气泡里，不会因为光标离开引用号瞬间就消失。

  Vue 3 涉及的语法点：
    - defineExpose：默认 <script setup> 里声明的变量对父组件不可见，
       如果要让父组件通过 ref 访问，必须用 defineExpose() 显式"开门"。
    - setTimeout / clearTimeout：用来实现"450ms 延迟消失"。
-->
<template>
  <!-- v-if="visible"：父组件控制可见性 -->
  <div v-if="visible" class="cite-hover"
    :style="{ left: x + 'px', top: y + 'px' }"
    @mouseenter="onEnter" @mousemove="onMove" @mouseleave="onLeave">
    <!-- 三段布局：标题(顶部) + 正文(中段,可滚动) + 操作提示(底部) -->
    <div class="ch-title">{{ title }}</div>
    <!-- 来源追踪：这段证据是被哪几路召回的（关键词 / 向量 / 图实体 / 图关系） -->
    <div v-if="sourceTags.length" class="ch-sources">
      <span v-for="t in sourceTags" :key="t.key" class="ch-tag" :class="'tag-' + t.key">{{ t.label }}</span>
    </div>
    <!-- 原文按 Markdown 渲染：表格/公式/代码块/Mermaid 都能正常显示，而不是一堆源码 -->
    <div class="ch-body">
      <MarkdownView :source="content" dense />
    </div>
    <div class="ch-hint">点击引用数字可打开原网页</div>
  </div>
</template>

<script setup>
/* ============================================================
 * 行为说明（来自旧版 QueryView 的同款气泡）：
 *   - 鼠标进入"引用号" → onChatOver：让气泡显示
 *   - 鼠标离开引用号 → scheduleHide(450ms)：等 450ms 再隐藏（让用户能"滑过去"）
 *   - 鼠标进入气泡   → onEnter：取消延迟（用户已经到气泡里了，不应该消失）
 *   - 鼠标在气泡内移动 → onMove：保持不消失
 *   - 鼠标离开气泡   → onLeave：通常立即 hide
 * ============================================================
 * 这里把交互封装在组件内部，父组件只需传 visible/x/y/title/content
 * 并通过事件回调拿到 enter / move / leave 通知。
 */

/* defineProps：声明对外 props
 *   visible —— 是否显示
 *   x, y    —— 屏幕坐标（左上角）
 *   title   —— 来源文件名 / chunk 标题
 *   content —— 原文片段（可能很长，但本组件会用 overflow-y 滚动）
 *   sources —— 来源追踪：这条证据被哪几路召回
 */
const props = defineProps({
  // 气泡可见性
  visible: { type: Boolean, default: false },
  // x 坐标
  x: { type: Number, default: 0 },
  // y 坐标
  y: { type: Number, default: 0 },
  // 标题文本
  title: { type: String, default: '' },
  // 内容文本
  content: { type: String, default: '' },
  // 来源追踪：{ recallLabels: string[], sourceType: string }
  sources: { type: Object, default: () => ({}) }
});

/* ============================================================
 * 来源标签
 * ------------------------------------------------------------
 * 这段证据是怎么被找到的：
 *   bm25         —— 关键词通道命中（精确术语、编号、公式名）
 *   lightrag     —— 图谱/向量通道命中（LightRAG 整体算一路）
 *   vector       —— 图谱内核的向量直查
 *   entity       —— 由命中的图谱实体关联到原文
 *   relationship —— 由命中的图谱关系关联到原文
 *
 * 多路共同命中时全部展示，这本身就是"多路共识"信号的可视化。
 * ============================================================ */
import { computed } from 'vue';

// 通道名 → 展示标签与样式 key
// lightrag 必须有映射：recallLabels 实际只有 bm25 / lightrag 两个取值，
// 缺了它，非 BM25 模式（mix/local/global）会直接显示英文 "lightrag"，
// 而且拿不到 tag-lightrag 样式（落到 .ch-tag 的默认样式，颜色与语义都对不上）。
const SOURCE_LABELS = {
  bm25: '关键词',
  lightrag: '图谱检索',
  vector: '向量',
  entity: '图实体',
  relationship: '图关系'
};

// 从 props 算出要展示的标签列表
const sourceTags = computed(() => {
  const out = [];
  const seen = new Set();
  // 先展示召回路（bm25 / lightrag）
  const labels = props.sources && props.sources.recallLabels;
  if (Array.isArray(labels)) {
    for (const l of labels) {
      const key = String(l || '');
      if (!key || seen.has(key)) continue;
      seen.add(key);
      out.push({ key: key, label: SOURCE_LABELS[key] || key });
    }
  }
  // 再展示内核给出的细粒度来源（vector / entity / relationship）
  const st = props.sources && props.sources.sourceType;
  if (st && !seen.has(String(st))) {
    out.push({ key: String(st), label: SOURCE_LABELS[st] || st });
  }
  return out;
});

/* defineEmits：
 *   'enter' () —— 鼠标进入气泡时触发（让父组件可以取消自己那边的延迟）
 *   'move'  () —— 鼠标在气泡内移动
 *   'leave' () —— 鼠标离开时触发（多数情况父组件会立即 visible=false）
 */
const emit = defineEmits(['enter', 'move', 'leave']);

/* ============================================================
 * 内部状态
 * ============================================================ */
// 通用 Markdown 渲染容器：气泡里的 chunk 原文按 Markdown 排版
import MarkdownView from '../common/MarkdownView.vue';

/* cancelHide()：取消已排好的延迟隐藏。
 * 鼠标进入气泡或移动时调用 —— 用户已经"明确进入"气泡，不能再消失。
 * （延迟隐藏逻辑由父组件 QueryView 的 scheduleHoverHide 管理）
 */
// 空实现，预留接口
function cancelHide() {}

/* ============================================================
 *  三个鼠标事件处理
 *  onEnter 进入气泡  → 取消延迟 + 通知父组件
 *  onMove  气泡内移动 → 取消延迟 + 通知父组件
 *  onLeave 离开气泡  → 取消延迟 + 通知父组件 visible=false
 * ============================================================ */
// 进入气泡
function onEnter() { cancelHide(); emit('enter'); }
// 气泡内移动
function onMove()  { cancelHide(); emit('move'); }
// 离开气泡
function onLeave() { cancelHide(); emit('leave'); }
</script>

<style scoped>
/* 气泡视觉：固定定位在屏幕坐标 (x, y) 处，与 cite-hover 全屏覆盖无关 */
.cite-hover {
  position: fixed;
  z-index: 1000;                                  /* 浮在所有内容之上 */
  width: 400px;
  height: min(520px, 70vh);                       /* 上限 520 或视口 70%，看哪个先达到 */
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: #fffdfa;                           /* 米黄色背景，跟主题呼应"古籍" */
  color: #2a3548;
  border: 1px solid #e6d4b4;
  border-radius: 8px;
  box-shadow: 0 12px 34px rgba(40, 30, 10, .26);  /* 大投影让浮出感更强 */
  font-size: 13px;
  line-height: 1.75;
}
.ch-title {
  padding: 9px 14px;
  font-weight: 700;
  color: #8a6a2a;
  background: #faf4e6;
  border-bottom: 1px solid #efe4cb;
  flex: 0 0 auto;
  white-space: nowrap;       /* 长文件名不换行 */
  overflow: hidden;
  text-overflow: ellipsis;   /* 多出部分用 ... 省略 */
}
.ch-body {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;          /* 原文过长时滚动 */
  padding: 11px 14px;
  /* 内部由 MarkdownView 排版，不再用 pre-wrap（否则会把 HTML 换行原样显示） */
}
/* 来源标签行：紧贴标题栏下方，一行放不下就换行 */
.ch-sources {
  flex: 0 0 auto;
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  padding: 7px 14px;
  background: #faf4e6;
  border-bottom: 1px solid #efe4cb;
}
/* 单个来源标签：小圆角药丸，弱化处理不抢正文 */
.ch-tag {
  padding: 1px 8px;
  font-size: 11.5px;
  line-height: 18px;
  border-radius: 4px;
  border: 1px solid #e0cba0;
  color: #8a6a2a;
  background: #fffdfa;
  white-space: nowrap;
}
/* 各来源用不同色系区分：关键词=琥珀、图谱检索=靛蓝、向量=青、图实体/图关系=紫灰 */
.ch-tag.tag-bm25 { border-color: #e8c98a; color: #8a5a10; background: #fdf6e6; }
/* 图谱检索（LightRAG 整体一路）：靛蓝，与关键词的琥珀拉开区分 */
.ch-tag.tag-lightrag { border-color: #b6c6e8; color: #2f4a86; background: #eef3fc; }
.ch-tag.tag-vector { border-color: #9fd3cd; color: #1f6b62; background: #eaf7f5; }
.ch-tag.tag-entity { border-color: #c3b5dd; color: #5b4787; background: #f3f0fa; }
.ch-tag.tag-relationship { border-color: #b7c4d6; color: #3f5570; background: #eff3f8; }
.ch-hint {
  flex: 0 0 auto;
  padding: 7px 14px;
  color: #b28d5a;
  font-size: 11.5px;
  background: #f7f0e0;
  border-top: 1px solid #efe4cb;
}
</style>
