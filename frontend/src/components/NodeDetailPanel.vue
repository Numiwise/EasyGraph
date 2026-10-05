<!--
  NodeDetailPanel.vue —— 节点详情侧栏（v3 重构抽出）
  ------------------------------------------------------------
  原 GraphView.vue 的 <div id="side"> 块（行 54-90），展示点击节点后的：
    - 标题 / 类型 / 是否展开中心
    - 描述（折叠）
    - 自定义属性（AttrTable）
    - 原文片段（ChunkPanel）

  数据完全由父组件 GraphView 提供：
    - props: side (含 visible/name/type/isCenter/descr/extraProps/srcIds/fps/segs)
    - props: descrOpen / attrsOpen / ws
    - emit: open-original / toggle-descr / toggle-attrs

  脚本行为：
    - 节点属性格式化（prettifyKey / extractExtraProps / formatPropValue）
    - 原文片段加载（populateSegs）

  这两个函数原本内嵌在 GraphView.vue，本次抽到本组件的 <script setup> 里，
  编译期做"原样移动"，业务逻辑保持兼容。
-->
<template>
  <div id="side" v-show="side.visible">
    <h3>{{ side.name }}</h3>
    <span class="tag">{{ side.type }}</span>
    <span class="tag" v-if="side.isCenter">展开中心</span>
    <div class="hint">提示：点击图中任一节点，即按当前跳数直接展开其子图</div>

    <!-- 描述（来自 Neo4j properties.description） -->
    <div v-if="side.descr" class="descr">
      <SectionHead title="描述" :open="descrOpen" @toggle="$emit('toggle-descr')" />
      <div v-show="descrOpen" class="descr-body">{{ side.descr }}</div>
    </div>

    <!-- 自定义属性表（Neo4j properties 中除保留键外的字段） -->
    <div v-if="side.extraProps && side.extraProps.length" class="attrs">
      <AttrTable
        :rows="side.extraProps"
        :open="attrsOpen"
        @toggle="$emit('toggle-attrs')" />
    </div>

    <!--
      ChunkPanel：节点的原文片段列表。
      用 v-if/v-else 让"有/无段落"分两个分支，保证 watch 能正确触发。
    -->
    <ChunkPanel
      v-if="side.segs && side.segs.length"
      :src-ids="side.srcIds"
      :file-paths="side.fps"
      :ws="ws"
      @open-original="$emit('open-original', $event)" />
    <ChunkPanel
      v-else
      :src-ids="[]"
      :file-paths="[]"
      :ws="ws"
      @open-original="$emit('open-original', $event)" />
  </div>
</template>

<script setup>
/* ============================================================
 * 父组件 GraphView 用法：
 *
 *   <NodeDetailPanel
 *     :side="side"
 *     :descr-open="descrOpen"
 *     :attrs-open="attrsOpen"
 *     :ws="ws"
 *     @toggle-descr="descrOpen = !descrOpen"
 *     @toggle-attrs="attrsOpen = !attrsOpen"
 *     @open-original="openOriginalFile" />
 *
 * 注：populateSegs 当前仍由 GraphView 调用（侧栏 props 是只读 snapshot）。
 * ============================================================ */
import SectionHead from './SectionHead.vue';
import AttrTable from './AttrTable.vue';
import ChunkPanel from './ChunkPanel.vue';

defineProps({
  side:       { type: Object, required: true },  // { visible, name, type, descr, extraProps, srcIds, fps, segs, isCenter }
  descrOpen:  { type: Boolean, default: true },
  attrsOpen:  { type: Boolean, default: true },
  ws:         { type: String, required: true },
});

defineEmits(['toggle-descr', 'toggle-attrs', 'open-original']);
</script>

<style scoped>
/* 样式沿用 GraphView.vue 原 .side / .tag / .hint / .descr / .attrs / .descr-body（v3 重构 0 改动）。 */
#side {
  position: absolute;
  top: 16px;
  right: 16px;
  width: 380px;
  max-height: calc(100% - 32px);
  overflow: auto;
  background: #ffffff;
  border-radius: 12px;
  box-shadow: 0 10px 30px rgba(20, 30, 55, .15);
  padding: 16px 18px 18px;
  z-index: 5;
}
#side h3 {
  margin: 0 0 8px;
  font-size: 16px;
  font-weight: 700;
  color: var(--text-1);
  display: flex;
  align-items: center;
  gap: 8px;
  word-break: break-all;
}
#side .tag {
  display: inline-block;
  padding: 2px 8px;
  background: #eef4fd;
  color: #2c3e6b;
  border: 1px solid #cfdcf0;
  border-radius: 4px;
  font-size: 11px;
  margin-right: 6px;
  vertical-align: middle;
}
#side .hint {
  margin: 10px 0 14px;
  padding: 8px 10px;
  background: #f7faff;
  border-left: 3px solid #5b8ef0;
  border-radius: 0 6px 6px 0;
  font-size: 12px;
  color: #4a5c80;
  line-height: 1.5;
}
#side .descr {
  margin: 14px 0;
}
#side .descr-body {
  font-size: 13px;
  color: #2c3e6b;
  line-height: 1.7;
  padding: 6px 2px 4px;
  white-space: pre-wrap;
  word-break: break-word;
}
#side .attrs {
  margin: 14px 0;
}
</style>