<!--
  ChunkList.vue —— 跨视图共用的"块/段落"列表组件
  ------------------------------------------------------------
  数据：[{ chunkId, chunkIdx, content, contentPreview }]
  展示：每块一条卡片（浅蓝渐变底），显示序号 + 全文/预览。
  用途：DocDetailView（按文档块）、TopicInsightsView（主题范围块）
  用户最新要求：
    - "块里面，每个块高度太高，缩小到二分之一，反正用户想看可以点展开或用滚条"
    - "卡片字体起码两倍"
  实现：
    - 默认收起（显示前几行预览 + "展开 ▾"按钮），点击卡片展开全文
    - 字体统一 22px（matrix 也是 22px），padding 紧凑
  ================================================================
-->
<template>
  <div :class="['cl-list', { matrix: layout === 'matrix' }]">
    <div v-if="!items || !items.length" class="empty-mini">{{ emptyText || '该范围没有块' }}</div>
    <!--
      每张卡：序号胶囊 + 全文长度指示 + 预览/全文 + 展开按钮
      默认收起：只显示前几行文字 + "展开 ▾"按钮
      点击"展开 ▾"按钮或卡片正文 → 切换展开状态（行高自适应）
    -->
    <div v-for="(c, i) in items" :key="c.chunkId || i" class="cl-item" :class="{ open: opened[i] }">
      <div class="cl-head">
        <!--
          序号胶囊：list 12 → 18（半倍），matrix 12 → 16
          "第 N 段" 标签让用户一眼看清自己在看哪段
        -->
        <span class="cl-idx">第 {{ (c.chunkIdx != null && c.chunkIdx >= 0) ? (c.chunkIdx + 1) : (i + 1) }} 段</span>
        <!-- 全文长度提示 -->
        <span v-if="c.content" class="cl-len">全文 {{ c.content.length }} 字</span>
        <!--
          展开/收起按钮 —— 用户最新要求"反正用户想看可以点展开或用滚条"
          圆角胶囊：收起态蓝色 / 展开态绿色（type 切换，配 plain 保持胶囊观感）
        -->
        <el-button class="cl-toggle" size="small" plain
          :type="opened[i] ? 'success' : 'primary'" @click.stop="toggle(i)">
          {{ opened[i] ? '收起 ▴' : '展开 ▾' }}
        </el-button>
      </div>
      <!--
        正文：默认只显示前 4 行（用户要求"高度太高，缩小到二分之一"）
        收起时用纯文本（line-clamp 才能正确截断）；展开后按 Markdown 渲染
        （表格/公式/代码块/Mermaid 在展开态完整显示）
      -->
      <div v-if="c.content" class="cl-body">
        <MarkdownView v-if="opened[i]" :source="c.content" dense class="cl-md" />
        <template v-else>{{ c.content }}</template>
      </div>
      <div v-else-if="c.contentPreview" class="cl-preview">{{ c.contentPreview }}</div>
      <div v-else class="cl-empty">该段暂无文本（可能未抽取成功）</div>
    </div>
  </div>
</template>

<script setup>
/* ============================================================
 * ChunkList —— 块（chunk）卡片列表
 * ------------------------------------------------------------
 * 被谁用：文档详情页的"块"页签、主题洞察页的块网格
 *   （洞察页外面套 InsightListView，负责分页和顶部"全部展开"）。
 * props：items（块数组）、emptyText、layout（list/matrix）、forceExpand。
 * emits：无 —— 展开/收起是纯展示状态，父组件只负责给数据。
 * 空数据：items 为空时显示一行灰色 emptyText，不渲染任何卡片。
 * ============================================================ */
// 引入 reactive 存每张卡的展开态，watch 同步父级的批量展开开关
import { reactive, watch } from 'vue';
// 通用 Markdown 渲染：展开态把块原文当 Markdown 显示
import MarkdownView from '../common/MarkdownView.vue';
// 声明 props；块数据由父组件传入，本组件只负责渲染和"单卡展开"状态
const props = defineProps({
  // 块列表数组，默认空数组
  items:      { type: Array,  default: () => [] },
  // 空状态提示文本
  emptyText:  { type: String, default: '' },
  // list | matrix，布局模式
  layout:     { type: String, default: 'list' },
  /*
   * forceExpand —— InsightListView 顶部"全部展开/收起"按钮传下来的状态
   *   - true：所有块卡都展开（行高自适应）
   *   - false：默认（单卡各自控制 opened[i]）
   * 用户最新要求"上方展开按钮应该讲当前页块都展开"：
   *   点 InsightListView 顶部按钮 → forceExpand=true → 所有块卡自动展开
   */
  // 是否强制展开所有块
  forceExpand: { type: Boolean, default: false }
});
/*
 * 每张卡的展开状态 —— 用户最新要求"块高度太高，缩小到二分之一，反正用户想看可以点展开"
 * 默认收起（opened[i]=false）：仅显示前几行
 * 展开（opened[i]=true）：显示完整全文
 */
// reactive 让对象内部属性变化时触发视图更新
const opened = reactive({});
// 切换第 i 个卡片的展开状态
function toggle(i) { opened[i] = !opened[i]; }

/*
 * 监听 forceExpand 变化：当 InsightListView 顶部"全部展开/收起"按下时，
 * 把当前页所有卡片都同步展开/收起。
 * watch 立即触发（immediate:false 让初次挂载不响应），让用户单独点卡行为不受干扰。
 */
watch(() => props.forceExpand, (v) => {
  // 获取当前页数据，空数组兜底
  const list = props.items || [];
  // 遍历所有卡片，同步展开状态
  for (let i = 0; i < list.length; i++) opened[i] = !!v;
// immediate: true 确保组件挂载时立即执行一次
}, { immediate: true });
</script>

<style scoped>
/* ============ list 模式（详情页默认）：一行一条 ============ */
.cl-list { display: flex; flex-direction: column; gap: 10px; }
.cl-item {
  background: linear-gradient(135deg, #f8fafc 0%, #f0f9ff 100%);
  border-radius: 10px; border: 1px solid #e0f2fe;
  /*
   * 用户要求"块高度太高，缩小到二分之一"：
   *   - padding 14x18 → 8x14（约 1/2）
   *   - 配合默认正文 line-clamp: 4（仅显示前 4 行）
   * 展开后：open 类取消 line-clamp，max-height 放大
   */
  padding: 8px 14px;
  cursor: pointer;
  transition: padding .15s, box-shadow .15s;
}
.cl-item:hover { box-shadow: 0 4px 14px rgba(31,45,61,.10); }
.cl-item.open { padding: 14px 18px; }

.cl-head {
  display: flex; align-items: center; gap: 10px;
  margin-bottom: 6px;
}
/* 序号胶囊：list 12 → 18（半倍），matrix 12 → 16 */
.cl-idx {
  flex: 0 0 auto;
  min-width: 100px;
  text-align: center;
  font-size: 18px;
  color: #4338ca;
  background: #e0e7ff;
  border-radius: 999px;
  padding: 4px 14px;
  font-weight: 800;
}
.cl-len { font-size: 13px; color: #94a3b8; }

/*
 * 展开/收起按钮（用户最新要求"块可以点展开或用滚条"）
 * 默认收起态（蓝色）："展开 ▾"
 * 展开态（绿色）："收起 ▴"
 * 圆角胶囊按钮风格，符合整体 UI 调性
 */
.cl-toggle {
  margin-left: auto;
  flex: 0 0 auto;
  font-weight: 700;
  border-radius: 999px;
}

/*
 * 块正文：list 模式 / matrix 模式都设 22px（用户要求"字体起码两倍"）
 * 默认仅显示前 4 行（line-clamp: 4）—— 一屏可见更多卡片
 * 展开后：取消 line-clamp，超 600 字卡片内滚动
 */
.cl-body {
  font-size: 22px;
  color: #0f1a2a;
  line-height: 1.85;
  white-space: pre-wrap;
  background: #fff;
  border: 1px solid #e5e7eb;
  border-radius: 6px;
  padding: 10px 14px;
  margin-top: 6px;
  /*
   * 默认收起：仅显示前 4 行（用户要求"高度缩小到二分之一"）
   */
  display: -webkit-box;
  -webkit-line-clamp: 4;
  -webkit-box-orient: vertical;
  overflow: hidden;
  transition: all .2s;
}
.cl-item.open .cl-body {
  display: block;
  -webkit-line-clamp: unset;
  max-height: 800px;
  overflow-y: auto;
  padding: 12px 16px;
}
/* 展开态的 Markdown：字号跟随卡片（22px 太大，正文用 15px 更易读） */
.cl-body .md-body { font-size: 15px; line-height: 1.75; }
.cl-body .md-body > :first-child { margin-top: 0; }
.cl-body .md-body > :last-child { margin-bottom: 0; }
/* 列表模式下没有 content 但有 preview 的兜底 */
.cl-preview {
  font-size: 22px;
  color: #334155;
  line-height: 1.85;
  padding: 6px 0;
  border-top: 1px dashed #e5e7eb;
  margin-top: 4px;
  display: -webkit-box;
  line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.cl-empty { font-size: 14px; color: #94a3b8; padding: 6px 0; }
.empty-mini { padding: 28px 0; color: #94a3b8; text-align: center; font-size: 16px; }

/* ============ matrix 模式：三列紧凑 ============
   用户最新要求"卡片字体起码两倍"
============================================= */
.cl-list.matrix {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  align-items: start;
}
.cl-list.matrix .cl-item {
  /* 矩阵卡 padding 比 list 略大让卡片更醒目 */
  padding: 8px 14px;
  /* 用户最新要求"悬停某个卡片时，不只是特效，也有变色"
     悬停态：浅青渐变 + 描边变青 + 微上浮 */
  transition: background .18s ease, border-color .18s ease, transform .18s ease, box-shadow .18s ease;
}
.cl-list.matrix .cl-item:hover {
  background: linear-gradient(135deg, #ecfeff 0%, #cffafe 100%);
  border-color: #06b6d4;
  transform: translateY(-2px);
  box-shadow: 0 8px 18px rgba(6, 182, 212, .18);
}
.cl-list.matrix .cl-item.open { padding: 12px 16px; }
.cl-list.matrix .cl-idx {
  font-size: 16px;
  min-width: 80px;
  padding: 3px 12px;
}
.cl-list.matrix .cl-len { font-size: 12px; }
.cl-list.matrix .cl-body {
  font-size: 22px;
  line-height: 1.85;
  -webkit-line-clamp: 4;
  padding: 8px 10px;
}
.cl-list.matrix .cl-item.open .cl-body {
  max-height: 600px;
  padding: 10px 12px;
}
.cl-list.matrix .cl-preview {
  font-size: 22px;
  line-height: 1.85;
}

/* 窄屏响应式：两列 / 一列 */
@media (max-width: 1100px) { .cl-list.matrix { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 720px)  { .cl-list.matrix { grid-template-columns: 1fr; } }
</style>