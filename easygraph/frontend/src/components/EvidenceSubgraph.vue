<!--
  EvidenceSubgraph.vue —— 证据子图渲染（右侧栏）
  ----------------------------------------------------------------------------
  业务用途：
    问答（QueryView）完成后，后端会随回答返回 evidence_graph ——
    即"这次回答实际命中了哪些实体/关系"。本组件把它画成一张小图，
    让用户直观看到"AI 是基于哪些证据作答的"。

  被引用：
    QueryView（问答页右侧栏）。

  Props：
    data   —— 证据数据 { entities:[...], relations:[...] }；null/空 → 显示空态
              字段名兼容两套：壳接口的 name/type/source/target，
              以及 llm-service 透传的 LightRAG 原生 entity_name/entity_type/src_id/tgt_id
    width  —— SVG 画布宽（默认 480）
    height —— SVG 画布高（默认 600）

  Emits：无（纯展示组件）。

  设计：纯 SVG 渲染 + 网格布局（不是力导向），无外部 d3 依赖：
    - 实体超过 40 个时按关联度取前 40，避免网格挤成一团
    - 实体按序铺成近正方形网格：cols = ceil(sqrt(N))
    - 每个实体落在自己格子的中心点
    - 关系直接用两点连线 + 中点标注关系名
    好处：代码 30 行内搞定、渲染稳定不抖动；代价：布局不如 d3 好看，
    对"证据子图"这种一次性快照展示够用。
-->
<template>
    <div class="esv-root">
        <div v-if="!data || (data.entities || []).length === 0" class="esv-empty">
            <p>暂无证据子图</p>
            <p class="esv-hint">完成一次提问后，AI 实际命中的实体/关系会显示在这里</p>
        </div>
        <!-- viewBox + width:100%：容器多宽就画多宽，不会被 480px 固定宽度撑出横向滚动 -->
        <svg v-else :viewBox="'0 0 ' + width + ' ' + height" preserveAspectRatio="xMidYMid meet" class="esv-svg">
            <!-- 关系（线） -->
            <g v-for="(r, i) in layout.relations" :key="'r' + i">
                <line
                    :x1="r.x1" :y1="r.y1" :x2="r.x2" :y2="r.y2"
                    stroke="#94a3b8" stroke-width="1.2" />
                <text
                    :x="(r.x1 + r.x2) / 2" :y="(r.y1 + r.y2) / 2 - 4"
                    text-anchor="middle" font-size="10" fill="#64748b">
                    {{ r.type }}
                </text>
            </g>
            <!-- 实体（圆点 + 标签） -->
            <g v-for="(n, i) in layout.nodes" :key="'n' + i">
                <circle
                    :cx="n.x" :cy="n.y" :r="12"
                    :fill="nodeColor(n)" stroke="#1e293b" stroke-width="1" />
                <text
                    :x="n.x" :y="n.y + 28" text-anchor="middle"
                    font-size="11" fill="#1e293b">
                    {{ truncate(n.name, 6) }}
                </text>
                <text
                    :x="n.x" :y="n.y + 41" text-anchor="middle"
                    font-size="9" fill="#94a3b8">
                    {{ n.type }}
                </text>
            </g>
        </svg>
        <div v-if="data && (data.entities || []).length > 0" class="esv-stats">
            <span>{{ (data.entities || []).length }} 实体</span>
            <span>{{ (data.relations || []).length }} 关系</span>
            <!-- 节点过多时只画关联度最高的一部分，否则 480x600 的画布会挤成一团 -->
            <span v-if="layout.total > layout.nodes.length" class="esv-cap">
                图中显示 {{ layout.nodes.length }} 个
            </span>
        </div>
    </div>
</template>

<script setup>
// computed —— 计算属性：data 变化时自动重算布局，模板里 layout.nodes 随之更新
// 引入 computed 计算属性
import { computed } from 'vue';

// data：证据子图数据；width/height：SVG 画布尺寸（父组件按侧栏大小传）
const props = defineProps({
    // 证据子图数据
    data: { type: Object, default: null },
    // SVG 宽度
    width: { type: Number, default: 480 },
    // SVG 高度
    height: { type: Number, default: 600 },
});

/**
 * layout —— 核心：把实体数组铺成"近正方形网格"，并给关系算出线段坐标。
 *
 * 网格排布原理（纯几何，无 d3-force）：
 *   1) 列数 cols = ceil(sqrt(N))，N 个实体排成 cols 列，行数 ≈ sqrt(N)，
 *      即尽量铺成方形（如 12 个 → 4 列 3 行），画布利用率最高。
 *   2) 格子尺寸：cellW = (width-40)/cols、cellH = (height-80)/cols
 *      （40/80 是左右上下留白，给标签文字留空间）。
 *   3) 第 i 个实体：行 r = floor(i/cols)，列 c = i%cols，
 *      坐标取"格子中心"：x = 20 + cellW*c + cellW/2，y = 40 + cellH*r + cellH/2。
 *      —— 20/40 是左/上留白起点，加 cellW/2、cellH/2 让节点落在格正中。
 *   4) 关系：用 Map 把 name → (x,y) 建索引（O(1) 查端点坐标），
 *      两个端点都存在才有线段 {x1,y1,x2,y2}；端点不在子图里的关系丢弃。
 */
// 画布最多画多少个节点：超过这个数网格会挤成一团、标签互相压字
// 30 是实测值：480 宽的画布排 6 列，每格约 73 单位，刚好放下 6 个汉字的标签
const MAX_NODES = 30;

const layout = computed(() => {
    // 获取实体列表
    const entities = props.data?.entities || [];
    // 获取关系列表
    const relations = props.data?.relations || [];
    // 空实体列表返回空布局
    if (!entities.length) return { nodes: [], relations: [], total: 0 };

    // 字段归一化：llm-service 透传的是 LightRAG 原生字段（entity_name / src_id / tgt_id），
    // 而壳自己的接口给的是 name / source / target；两种都认，否则标签全空、关系全被丢
    const normRels = relations.map(r => ({
        // 起点实体名：壳字段 source，LightRAG 字段 src_id
        source: r.source || r.src_id || '',
        // 终点实体名：壳字段 target，LightRAG 字段 tgt_id
        target: r.target || r.tgt_id || '',
        // 关系名：优先壳字段 type，其次 LightRAG 的 relationship
        type: r.type || r.relationship || '',
    }));

    // 度数统计：每个实体被多少条关系连着，用来挑"信息量最大"的节点展示
    const degree = new Map();
    normRels.forEach(r => {
        // 起点计数 +1
        degree.set(r.source, (degree.get(r.source) || 0) + 1);
        // 终点计数 +1
        degree.set(r.target, (degree.get(r.target) || 0) + 1);
    });

    // 归一化后的实体（名字/类型同样兼容两套字段名）
    const all = entities.map(e => ({
        // 实体名称：壳字段 name，LightRAG 字段 entity_name
        name: e.name || e.entity_name || e.entity_id || e.id || '',
        // 实体类型：壳字段 type，LightRAG 字段 entity_type
        type: e.type || e.entity_type || '',
        // 主题 id 列表（当前 llm-service 不透传，保留兼容）
        topic_ids: e.topic_ids || [],
    }));

    // 节点太多时按关联度降序取前 MAX_NODES 个；否则保持原顺序（召回顺序本身有相关性含义）
    const shown = all.length > MAX_NODES
        ? [...all].sort((a, b) => (degree.get(b.name) || 0) - (degree.get(a.name) || 0)).slice(0, MAX_NODES)
        : all;

    // 列数 = ceil(sqrt(N))：近正方形排布
    // 计算列数
    const cols = Math.ceil(Math.sqrt(shown.length));
    // 每格宽高：画布减去四周留白后均分
    // 格子宽度
    const cellW = (props.width - 40) / cols;
    // 格子高度
    const cellH = (props.height - 80) / cols;

    // 逐个实体算出格子中心坐标 (x, y)
    const nodes = shown.map((e, i) => {
        // 行号：整除
        const r = Math.floor(i / cols);
        // 列号：取余
        const c = i % cols;
        // 每个节点只留展示所需字段：名字/类型给文字，topic_ids 给下面的 nodeColor 分色
        return {
            // 实体名称
            name: e.name,
            // 实体类型
            type: e.type,
            // 主题 id 列表
            topic_ids: e.topic_ids || [],
            // 左留白 + 前面整格宽 + 半格 → 格中心
            x: 20 + cellW * c + cellW / 2,
            // 上留白（标题行）+ 半格 → 格中心
            y: 40 + cellH * r + cellH / 2,
        // 节点对象结束；此时 nodes 里的每一项都已经带好画图坐标
        };
    });

    // name → (x, y) 索引：关系的两端按名字查坐标
    // 建立名称到坐标的映射
    const byName = new Map(nodes.map(n => [n.name, n]));
    // 把关系翻译成 SVG 线段：两端名字都能查到才画，查不到说明这条边的实体不在子图里
    const rls = normRels.map(r => {
        // 获取起点坐标
        const s = byName.get(r.source);
        // 获取终点坐标
        const t = byName.get(r.target);
        // 端点不在子图里 → 丢弃该关系
        if (!s || !t) return null;
        // 返回带坐标的关系
        return { ...r, x1: s.x, y1: s.y, x2: t.x, y2: t.y };
    // 过滤掉 null 值
    }).filter(Boolean);

    // 返回节点和关系列表；total 是原始实体数，用于前端提示"图中只画了一部分"
    return { nodes, relations: rls, total: all.length };
});

/**
 * nodeColor —— 节点颜色：按实体所属的 topic_id hash 到 5 色板。
 * 同一主题的实体同色，多主题证据一眼可辨；无主题 → 灰色兜底。
 */
function nodeColor(n) {
    // 主题多色（最多 5 种）
    // 5 色调色板
    const palette = ['#60a5fa', '#f472b6', '#34d399', '#fbbf24', '#a78bfa'];
    // 获取主题 id 列表
    const tids = n.topic_ids || [];
    // 无主题返回灰色
    if (!tids.length) return '#cbd5e1';
    // 简单字符和 hash（非加密级，只为稳定分色）
    // 计算字符串 hash
    const hash = tids[0].split('').reduce((a, c) => a + c.charCodeAt(0), 0);
    // 根据 hash 取色
    return palette[hash % palette.length];
}

// truncate —— 名字超 8 字截断加省略号（防止标签压到相邻格子）
function truncate(s, n) {
    // 空字符串返回空
    if (!s) return '';
    // 超长截断
    return s.length > n ? s.slice(0, n) + '…' : s;
}
</script>

<style scoped>
/* 布局：SVG 撑满剩余空间，底部一行统计 */
.esv-root {
    display: flex;
    flex-direction: column;
    flex: 1;
    overflow: hidden;
}
.esv-svg {
    flex: 1 1 auto;
    width: 100%;
    /* min-height:0 允许 flex 收缩，避免 SVG 撑破右栏高度 */
    min-height: 0;
    background: #fafbfc;
    border-radius: 4px;
    border: 1px solid #e2e8f0;
}
.esv-empty {
    flex: 1;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    color: #94a3b8;
    font-size: 13px;
}
.esv-empty p { margin: 4px 0; }
.esv-hint { font-size: 11px; color: #cbd5e1; }

.esv-stats {
    display: flex;
    gap: 16px;
    padding: 8px 0 0;
    font-size: 11px;
    color: #64748b;
}
.esv-stats span::before {
    content: '● ';
    color: #6366f1;
}
/* 截断提示：说明画面里只画了关联度最高的一部分节点 */
.esv-cap { color: #94a3b8; }
.esv-cap::before { content: ''; }
</style>
