<!--
  ============================================================================
  GraphCanvas.vue —— 纯 SVG 图谱可视化（无外部依赖）
  ============================================================================
  后端传给本组件 Neo4j 节点 + 边的列表（通过 /api/graph/sample）。
  本组件用纯 SVG + JS 算法画一个力导向（force-directed）布局：
    - 节点 = <circle> + 文字
    - 边 = <line>（带颜色 + label）
    - 力导向 = 弹簧（斥力 + 引力）+ 中心吸力
    - 拖拽节点 = 固定位置（松开恢复自由）

  设计原则：
    - 不依赖 vis-network / d3（避免 npm 增量依赖）
    - 支持缩放 / 平移
    - 不同 entity_type 用不同颜色
    - 节点大小按度（关联数）自动调整

  ----------------------------------------------------------------------------
  Props
  ----------------------------------------------------------------------------
    label —— 当前 workspace 名（顶部信息条展示用）

  Emits
  ----------------------------------------------------------------------------
    count({ entities, relations }) —— 把 entities/relations 数量通知父组件
============================================================================
-->
<template>
  <!--
    根容器：包含顶部信息条 + SVG 画布
    ref="rootRef" 用于 onWheel 时算"按当前容器宽度计算缩放"
  -->
  <div class="graph-canvas" ref="rootRef">

    <!--
      顶部信息条
        gc-bar：position absolute + flex
        gc-info：左："{label} · 节点 N / 边 M"（label 由父级传）
        gc-tools：右：🔥 重新布局 / ＋ − ⟲ 重置
    -->
    <div class="gc-bar">
      <span class="gc-info">{{ label }} · 节点 {{ stats.nodes }} / 边 {{ stats.edges }}</span>
      <div class="gc-tools">
        <el-button size="small" @click="reheat">🔥 重新布局</el-button>
        <el-button size="small" @click="zoom(1.1)">＋</el-button>
        <el-button size="small" @click="zoom(0.9)">−</el-button>
        <el-button size="small" @click="reset">⟲ 重置</el-button>
      </div>
    </div>

    <!--
      SVG 容器：width:100% height:100%（占满 .graph-canvas 剩余空间）
      viewBox 控制可视区域（不是 innerHTML 的 width/height）
        :viewBox="`${viewBox.x} ${viewBox.y} ${viewBox.w} ${viewBox.h}`"
        模板字符串：四个数字用空格隔开（如 "0 0 600 400"）
      三个鼠标事件绑在最外层 <svg>：
        onSvgMouseMove：拖拽过程中改节点坐标 / 平移
        onSvgMouseUp：释放鼠标
        onSvgMouseLeave：也释放（鼠标从 svg 移出窗口时）
    -->
    <div class="gc-svg-wrap" :style="{ cursor: cursorMode }" @mousedown="onWrapMouseDown" @wheel.prevent="onWheel">
      <svg
          ref="svgRef"
          class="gc-svg"
          :viewBox="`${viewBox.x} ${viewBox.y} ${viewBox.w} ${viewBox.h}`"
          @mousemove="onSvgMouseMove"
          @mouseup="onSvgMouseUp"
          @mouseleave="onSvgMouseUp">
        <!--
          边 <g class="g-edges">
            v-for 每条边一个 <g>（含 <line> + <text>）
            :key="'e'+i"：用下标当 key（不可用 source+target 当 key，因为力导向调试时会重置）
        -->
        <g class="g-edges">
          <g v-for="(e, i) in renderedEdges" :key="'e'+i">
            <!-- <line>：边的几何，stroke=边类型颜色，opacity 0.7 半透明 -->
            <line :x1="e.x1" :y1="e.y1" :x2="e.x2" :y2="e.y2"
                  :stroke="edgeColor(e.type)" stroke-width="1.2" opacity="0.7" />
            <!--
              <text>：边上显示关系名（取前 8 字）
                :x/:y = 起点和终点的中点
                text-anchor="middle" 让文字居中
                fill=边类型颜色（和线一样）
            -->
            <text :x="(e.x1+e.x2)/2" :y="(e.y1+e.y2)/2"
                  :fill="edgeColor(e.type)"
                  font-size="10" text-anchor="middle" opacity="0.85">
              {{ e.label }}
            </text>
          </g>
        </g>

        <!--
          节点 <g class="g-nodes">
            v-for 每个节点一个 <g>（translate + circle + text）
            :key="n.id"：用业务 id 当 key（节点 id 是稳定的字符串）
            @mousedown.stop：按下不冒泡（避免触发 svg 的平移）
            @mouseup="onNodeMouseUp(n)"：松开时把 fixed=false（恢复自由）
            :transform="translate(x,y)"：让节点中心在 (x, y)
        -->
        <g class="g-nodes">
          <g v-for="n in renderedNodes" :key="n.id"
             :transform="`translate(${n.x},${n.y})`"
             @mousedown.stop="onNodeMouseDown(n, $event)"
             @mouseup="onNodeMouseUp(n)"
             style="cursor: grab">
            <!--
              圆：
                :r="n.r"：半径（高亮时 18，普通时 10）
                :fill="nodeColor(n.type)"：类型颜色（高亮时金色 #fef3c7）
                :stroke / :stroke-width：默认深色边 1.2px；hover 时变金色 2.5px
            -->
            <circle :r="n.r" :fill="nodeColor(n.type)"
                    :stroke="nodeHoverId === n.id ? '#f59e0b' : '#1e293b'"
                    :stroke-width="nodeHoverId === n.id ? 2.5 : 1.2" />
            <!--
              文字：在圆下方显示节点名（截短 12 字符）
                :y="n.r + 12"：在圆下边缘 12px 处
                text-anchor="middle" 让文字居中
                pointer-events: none：文字不拦截鼠标（否则会触发 svg 平移）
                user-select: none：不可选中
            -->
            <text :y="n.r + 12" text-anchor="middle" font-size="11"
                  fill="#1e293b" style="pointer-events:none; user-select:none;">
              {{ truncate(n.id, 10) }}
            </text>
          </g>
        </g>
      </svg>
    </div>

    <!--
      底部图例 + loading 状态
        gc-foot：position absolute，左下
        gc-legend：各种 entity_type 的颜色块（v-for TYPE_COLOR）
        gc-empty：vis-network 还没加载完成时显示
    -->
    <div class="gc-foot">
      <div class="gc-legend">
        <!--
          legend-dot：图例项
            :span="c" = "人物" / "地点" 等
            :style="{ background: c }"：内联色块背景
        -->
        <span v-for="(c, t) in TYPE_COLOR" :key="t" class="legend-dot">
          <span :style="{ background: c }" class="dot"></span>{{ t }}
        </span>
      </div>
      <!--
        v-if="!stats.nodes"：节点数为 0 时显示 loading 文字
        emptyMsg() 区分"vis-network 加载中"和"该图谱无数据"
      -->
      <span v-if="!stats.nodes" class="gc-empty">{{ emptyMsg }}</span>
    </div>
  </div>
</template>

<script setup>
/* ============================================================================
 * Imports
 * ----------------------------------------------------------------------------
 * ref         —— 响应式 ref
 * reactive    —— 把对象/数组变成响应式
 * computed    —— 计算属性
 * watch       —— 监听响应式数据变化并执行副作用
 * nextTick    —— 等 DOM 更新完再操作（力导向算法需要 svg 已渲染）
 * ============================================================================
 */
import { ref, reactive, computed, watch, nextTick, defineProps, defineEmits } from 'vue';

/* ============================================================================
 * Props 定义
 * ----------------------------------------------------------------------------
 *   label —— 当前 workspace 名（顶部信息条展示用）
 *           GraphCanvas 不查 wsMeta，纯展示父组件传的 label 字符串
 *   limit —— 节点数上限（保留 prop 兼容性，目前用默认值 120）
 * ============================================================================
 */
const props = defineProps({
    label: { type: String, default: '' },
    limit: { type: Number, default: 120 }
});

/* ============================================================================
 * Emits 声明
 * ----------------------------------------------------------------------------
 *   count({ entities, relations }) —— 把当前数据规模通知父组件
 *           （父组件可以用来给 stats 标记显示）
 * ============================================================================
 */
const emit = defineEmits(['count']);

/* ============================================================================
 * 状态
 * ----------------------------------------------------------------------------
 *   nodes    —— 当前节点的响应式数组（id/type/deg/x/y/vx/vy/fixed）
 *              包含力导向算法的实时位置（每帧 tick 会改 x/y）
 *   edges    —— 原始边（[{source, target, rel}]）—— 仅用于渲染
 *   loading  —— 是否正在加载（显示"加载中"提示）
 *   viewBox  —— SVG 可视窗口（x/y 偏移 + w/h 尺寸）
 *              用 reactive 让它可以直接 .x = ...
 *   dragging —— 当前拖拽状态对象
 *              {nodeId, isPan, startX, startY, origX, origY, origVBX, origVBY}
 *              null = 没在拖
 *   nodeHoverId —— 当前 hover 高亮的节点 id（null = 无）
 *   cursorMode —— 当前 SVG 的鼠标光标
 *                'grab' = 默认 / 'grabbing' = 拖拽中
 *   svgRef   —— <svg> DOM 引用（用不到了；保留是为了不依赖 schema 里 ref）
 *   rootRef  —— 根容器 DOM 引用（onWheel 时用它算"缩放"系数）
 *   networkReady —— 保留兼容位（旧版兼容 vis-network 加载状态）
 *   network  —— 保留兼容位（旧版兼容 vis-network 实例）
 * ============================================================================
 */
const nodes = ref([]);
const edges = ref([]);
const loading = ref(false);
const viewBox = reactive({ x: -300, y: -200, w: 600, h: 400 });
const dragging = ref(null);
const nodeHoverId = ref('');
const cursorMode = ref('grab');
const svgRef = ref(null);
const rootRef = ref(null);
const networkReady = ref(false);
let network = null;

/* ============================================================================
 * 渲染层（computed）
 * ============================================================================
 */
const renderedNodes = computed(() => nodes.value);
const renderedEdges = computed(() => {
    // 把 edges 映射成"几何坐标"，方便 <line> 直接用 x1/y1/x2/y2
    // 用 Map 一次扫描加速 lookup
    const map = new Map(nodes.value.map(n => [n.id, n]));
    return edges.value
        // 用 .filter(Boolean) 去掉 source/target 都不存在的边
        .map(e => {
            const a = map.get(e.source);
            const b = map.get(e.target);
            if (!a || !b) return null;
            return {
                x1: a.x, y1: a.y,
                x2: b.x, y2: b.y,
                type: e.rel,
                label: truncate(e.rel || '', 14)
            };
        })
        .filter(Boolean);
});

/* ============================================================================
 * 节点 + 边 数量（computed）
 * ----------------------------------------------------------------------------
 *   顶部 "节点 N / 边 M" 用这两个 computed
 * ============================================================================
 */
const stats = computed(() => ({
    nodes: nodes.value.length,
    edges: edges.value.length
}));

/* ============================================================================
 * 加载中 / 空态 文字（computed）
 * ----------------------------------------------------------------------------
 *   loading=true → "正在加载…"
 *   有 label 但加载完成 → "无图谱数据"
 *   没选图谱      → "请选择一个子图"
 * ============================================================================
 */
const emptyMsg = computed(() => {
    return loading.value ? '正在加载…'
        : (props.label ? '无图谱数据' : '请选择一个子图');
});

/* ============================================================================
 * 数据加载：拉 /api/graph/sample?label=xxx&limit=120
 * ----------------------------------------------------------------------------
 * 1) 拿 nodes + edges → 构造带初始坐标的对象（圆形分布）
 * 2) reheat() 启动力导向迭代（300 次自动停）
 * 3) centerGraph() 调整 viewBox 让图谱填满
 * 4) emit('count', {entities, relations}) 通知父组件数据规模
 * ============================================================================
 */
async function load() {
    // 没选图谱就清空返回
    if (!props.label) {
        nodes.value = [];
        edges.value = [];
        return;
    }
    loading.value = true;
    try {
        // GET /api/graph/sample?label=g03_varieties&limit=120
        const r = await fetch(`/api/graph/sample?label=${encodeURIComponent(props.label)}&limit=${props.limit}`);
        const j = await r.json();
        if (j.ok) {
            buildGraph(j.nodes || [], j.edges || []);
            // 通知父组件当前数据规模（节点数 / 边数）
            emit('count', { entities: (j.nodes || []).length, relations: (j.edges || []).length });
        } else {
            buildGraph([], []);
        }
    } catch {
        buildGraph([], []);
    } finally {
        loading.value = false;
    }
}

/* ============================================================================
 * 构造节点初始坐标 + 度数
 * 输入：rawNodes（[{id, type}], rawEdges（[{source, target, rel}]）
 * ----------------------------------------------------------------------------
 *   1) 用 Map 统计每个节点的度（关联多少条边）—— 决定圆半径
 *   2) 节点初始位置 = 圆形分布（半径 R = 圆/剑/Math.max）
 *      加上 ±15 随机扰动让初始状态不完美对称（更自然）
 *   3) 调用 reheat() 启动力导向迭代
 * ============================================================================
 */
function buildGraph(rawNodes, rawEdges) {
    // 统计度数（节点被多少边经过）
    const degMap = new Map();
    rawEdges.forEach(e => {
        degMap.set(e.source, (degMap.get(e.source) || 0) + 1);
        degMap.set(e.target, (degMap.get(e.target) || 0) + 1);
    });

    // 节点初始坐标：圆形分布
    const N = rawNodes.length;
    // R 跟节点数反相关：节点越多 R 越大（避免重叠）
    // 最小 80 最大 220
    const R = Math.max(80, Math.min(220, N * 5));
    nodes.value = rawNodes.map((n, i) => {
        const angle = (2 * Math.PI * i) / Math.max(N, 1);  // 均匀分布角度
        return {
            id: n.id,
            type: n.type || '其他',
            deg: degMap.get(n.id) || 0,   // 度（用于计算半径）
            x: Math.cos(angle) * R + (Math.random() - 0.5) * 30,
            y: Math.sin(angle) * R + (Math.random() - 0.5) * 30,
            vx: 0, vy: 0,                  // 速度
            fixed: false                   // 拖拽时被固定
        };
    });
    edges.value = rawEdges;
    reheat();                          // 启动力导向迭代
    centerGraph();                      // 自动调整 viewBox
}

/* ============================================================================
 * 力导向迭代主循环
 * ----------------------------------------------------------------------------
 *   物理模型：
 *     1) 节点对斥力（与距离平方反比，O(N²)）
 *     2) 边为弹簧（理想长度 70，刚度 0.04）
 *     3) 中心吸力（防止飞太远）
 *   阻尼 0.85：模拟空气阻力
 *   迭代上限 300 次：避免无穷循环
 * ============================================================================
 */
let raf = null;            // requestAnimationFrame 句柄
let iterations = 0;        // 当前已迭代次数

function reheat() {
    iterations = 0;
    if (raf) cancelAnimationFrame(raf);  // 取消旧的迭代
    tick();
}

function tick() {
    // 超过 300 次就停（够收敛）
    if (iterations++ > 300) return;
    const N = nodes.value.length;
    if (!N) return;

    /* 力导向参数（都是经验值） */
    const REPULSE = 1200;       // 斥力强度
    const SPRING = 0.04;        // 弹簧刚度
    const IDEAL = 70;           // 弹簧理想长度
    const DAMP = 0.85;          // 阻尼（速度衰减）
    const CENTER = 0.005;       // 中心吸力

    /* 1) 节点对斥力（O(N²)——N 小时够用） */
    for (let i = 0; i < N; i++) {
        const a = nodes.value[i];
        if (a.fixed) continue;       // 被拖拽的节点不参与物理
        for (let j = i + 1; j < N; j++) {
            const b = nodes.value[j];
            // dx/dy = 两节点位置差
            const dx = a.x - b.x, dy = a.y - b.y;
            const d2 = dx * dx + dy * dy + 0.01;  // +0.01 防 0 除
            const f = REPULSE / d2;                  // 力的大小（与距离平方反比）
            const d = Math.sqrt(d2);
            // 力的单位向量 * 力大小
            const fx = (dx / d) * f;
            const fy = (dy / d) * f;
            // a 受斥力推开，b 受斥力推开（反方向）
            a.vx += fx; a.vy += fy;
            if (!b.fixed) { b.vx -= fx; b.vy -= fy; }
        }
    }

    /* 2) 边为弹簧 —— 让节点之间保持一定距离 */
    // 先把 nodes 数组按 id 索引（O(N) 一次扫描，避免每条边 O(N) 查）
    const map = new Map(nodes.value.map(n => [n.id, n]));
    for (const e of edges.value) {
        const a = map.get(e.source);
        const b = map.get(e.target);
        if (!a || !b) continue;
        const dx = b.x - a.x, dy = b.y - a.y;
        const d = Math.sqrt(dx * dx + dy * dy + 0.01);
        // 弹簧力：距离 > IDEAL 时拉近；距离 < IDEAL 时推远
        const f = SPRING * (d - IDEAL);
        const fx = (dx / d) * f, fy = (dy / d) * f;
        // a 拉 b，b 反拉 a
        if (!a.fixed) { a.vx += fx; a.vy += fy; }
        if (!b.fixed) { b.vx -= fx; b.vy -= fy; }
    }

    /* 3) 中心吸力 + 阻尼 + 位置更新 */
    for (const n of nodes.value) {
        if (n.fixed) continue;
        n.vx += -n.x * CENTER;     // 朝中心拉
        n.vy += -n.y * CENTER;
        n.vx *= DAMP;              // 阻尼
        n.vy *= DAMP;
        n.x += n.vx;               // 应用速度
        n.y += n.vy;
    }

    // 用 requestAnimationFrame 在浏览器下一次重绘时再迭代
    raf = requestAnimationFrame(tick);
}

/* ============================================================================
 * 视口操作：缩放 / 重置 / 居中
 * ----------------------------------------------------------------------------
 *   zoom(f)：f=1.1 放大，f=0.9 缩小（保持鼠标位置视觉锚定）
 *   reset()：回到默认视口
 *   centerGraph()：自动调 viewBox 让所有节点可见
 * ============================================================================
 */
function zoom(f) {
    // 当前视口中心点
    const cx = viewBox.x + viewBox.w / 2;
    const cy = viewBox.y + viewBox.h / 2;
    // 缩放后视口大小（钳制在 50..4000 之间）
    const nw = viewBox.w / f;
    const nh = viewBox.h / f;
    viewBox.w = Math.min(Math.max(nw, 50), 4000);
    viewBox.h = Math.min(Math.max(nh, 50), 4000);
    // 中心点保持不变
    viewBox.x = cx - viewBox.w / 2;
    viewBox.y = cy - viewBox.h / 2;
}

function reset() {
    // 默认值（与 viewBox reactive 初值一致）
    viewBox.x = -300; viewBox.y = -200;
    viewBox.w = 600; viewBox.h = 400;
}

/* ============================================================================
 * 自动居中：调小 viewBox 让所有节点可见
 * ----------------------------------------------------------------------------
 *   思路：
 *     1) 遍历所有节点找出 x/y 最大 / 最小（bounding box）
 *     2) 加 40 像素 padding
 *     3) 计算 width = (maxX - minX) + pad*2；height 同理
 *     4) viewBox.xy = 中心点 - 视口宽高一半
 * ============================================================================
 */
function centerGraph() {
    // 没有节点就返回
    if (!nodes.value.length) return;
    // bounding box 初值
    let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
    // 一遍扫描算出 min/max
    nodes.value.forEach(n => {
        minX = Math.min(minX, n.x); maxX = Math.max(maxX, n.x);
        minY = Math.min(minY, n.y); maxY = Math.max(maxY, n.y);
    });
    // padding 40px（防止节点贴边）
    const pad = 40;
    // 期望视口尺寸（钳制在 300..1200 / 200..800 防止太大/太小）
    const w = Math.max(Math.min((maxX - minX) + pad * 2, 1200), 300);
    const h = Math.max(Math.min((maxY - minY) + pad * 2, 800), 200);
    viewBox.w = w;
    viewBox.h = h;
    // 中心点对齐 bounding box 中心
    viewBox.x = (minX + maxX) / 2 - viewBox.w / 2;
    viewBox.y = (minY + maxY) / 2 - viewBox.h / 2;
}

/* ============================================================================
 * 鼠标交互：滚轮缩放 / 拖空白平移 / 拖节点固定位置
 * ----------------------------------------------------------------------------
 *   onWheel：鼠标滚轮缩放（Ctrl 不需要，浏览器默认 Ctrl+滚轮才会缩放，这里直接接管）
 *   onWrapMouseDown：空白处按下 = 平移整个 viewBox
 *   onSvgMouseMove / onSvgMouseUp：移动 + 释放
 *   onNodeMouseDown / onNodeMouseUp：节点按下 = 拖动该节点
 * ============================================================================
 */
function onWheel(e) {
    // 阻止页面跟着滚
    e.preventDefault();
    // deltaY < 0（向上）放大 1.1x；否则缩小 0.9x
    zoom(e.deltaY < 0 ? 1.1 : 0.9);
}

/* 空白处按下：进入平移模式 */
function onWrapMouseDown(e) {
    dragging.value = {
        nodeId: null,
        isPan: true,
        // 鼠标屏幕坐标
        startX: e.clientX,
        startY: e.clientY,
        // 当前 viewBox 偏移（移动后减回）
        origVBX: viewBox.x,
        origVBY: viewBox.y
    };
    cursorMode.value = 'grabbing';
}

/* 移动：节点 OR 视口平移 */
function onSvgMouseMove(e) {
    if (!dragging.value) return;
    const d = dragging.value;
    if (d.isPan) {
        // 视口平移：dx/dy 是鼠标屏幕像素位移
        const dx = (e.clientX - d.startX);
        const dy = (e.clientY - d.startY);
        // 计算"屏幕 1 像素 = 视口多少单位" = viewBox.w / 容器宽度
        const scale = viewBox.w / (rootRef.value?.clientWidth || 800);
        // 视口 xy 反向移动（鼠标拖右 → 视口向左移 → 节点视觉上向右）
        viewBox.x = d.origVBX - dx * scale;
        viewBox.y = d.origVBY - dy * scale;
    } else {
        // 拖动节点：把节点移到当前鼠标位置
        const n = nodes.value.find(x => x.id === d.nodeId);
        if (n) {
            n.x = d.origX + (e.clientX - d.startX) * (viewBox.w / (rootRef.value?.clientWidth || 800));
            n.y = d.origY + (e.clientY - d.startY) * (viewBox.w / (rootRef.value?.clientWidth || 800));
            // 速度归零，固定住（让物理不动它）
            n.vx = 0; n.vy = 0; n.fixed = true;
        }
    }
}

/* 释放：清 dragging；节点取消 fixed */
function onSvgMouseUp() {
    if (dragging.value) {
        dragging.value = null;
        cursorMode.value = 'grab';
    }
}

/* 节点按下：进入节点拖动模式（注意 .stop 防止冒泡到 svg 平移） */
function onNodeMouseDown(n, e) {
    dragging.value = {
        nodeId: n.id,
        isPan: false,
        startX: e.clientX,
        startY: e.clientY,
        origX: n.x,
        origY: n.y
    };
    cursorMode.value = 'grabbing';
}

/* 节点松开：取消 fixed（让物理在下帧 tick 里重新推动） */
function onNodeMouseUp(n) {
    n.fixed = false;
    if (dragging.value && dragging.value.nodeId === n.id) {
        dragging.value = null;
        cursorMode.value = 'grab';
    }
}

/* ============================================================================
 * 工具：截短字符串（避免超长节点名撑破圆）
 * ============================================================================
 */
function truncate(s, max) {
    if (!s) return '';
    return s.length > max ? s.slice(0, max) + '…' : s;
}

/* ============================================================================
 * 节点配色：按 entity_type 选颜色（未知类型用 hash 分配灰白）
 * ----------------------------------------------------------------------------
 *   已知类型（人/地/机构/...） → 固定色
 *   未知类型 → hash 选一个 keys[] 里的颜色（避免所有未知名都长一样）
 * ============================================================================
 */
const TYPE_COLOR = {
    '人物':   '#ede9fe', '地点':   '#d1fae5', '机构':   '#cffafe',
    '事件':   '#fed7aa', '制度':   '#fce7f3', '典故':   '#f3e8ff',
    '文献':   '#dbeafe', '诗词':   '#e0e7ff', '荔枝':   '#fee2e2',
    '品种':   '#dcfce7', '城市':   '#ccfbf1', '官职':   '#f3e8ff',
    '朝代':   '#fef3c7', '其他':   '#e2e8f0'
};

function nodeColor(t) {
    if (!t) return { background: '#e2e8f0', border: '#64748b' };
    // 已知类型直接命中
    if (TYPE_COLOR[t]) return { background: TYPE_COLOR[t], border: '#1e293b' };
    // 未知类型：hash 分配 keys[] 里某一个
    const keys = Object.keys(TYPE_COLOR);
    const idx = Math.abs(hashStr(t)) % keys.length;
    return { background: TYPE_COLOR[keys[idx]], border: '#1e293b' };
}

/* 边配色：按 rel 类型选颜色（与 HomeView / TopicView 配色一致） */
function edgeColor(rel) {
    if (!rel) return '#cbd5e1';
    const palette = ['#94a3b8', '#64748b', '#ef4444', '#f59e0b', '#10b981', '#3b82f6', '#8b5cf6'];
    const idx = Math.abs(hashStr(rel)) % palette.length;
    return palette[idx];
}

/* 字符串 hash 函数（hashStr 在多处复用） */
function hashStr(s) {
    let h = 0;
    for (let i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0;
    return h;
}

/* ============================================================================
 * 生命周期：监听 label prop 变化时重新拉数据
 * ============================================================================
 */
watch(() => props.label, () => {
    // label 变 → 重置 forceGraph 重新 build
    load();
});

onMounted(() => {
    // 首次挂载时如果已有 label，立即拉一次
    if (props.label) load();
});
</script>

<style scoped>
/* ============================================================================
 * 根容器
 * ============================================================================
 */
.graph-canvas {
    position: relative;                  /* 让 gc-bar / gc-foot 能用 absolute 定位 */
    width: 100%;
    height: 520px;
    /* 浅灰渐变背景，让 SVG 比深色高亮 */
    background: linear-gradient(180deg, #f8fafc 0%, #f1f5f9 100%);
    border-radius: 8px;
    overflow: hidden;                    /* SVG 溢出隐藏（不影响交互） */
}

/* ============================================================================
 * 顶部信息条（position absolute 顶部）
 * ============================================================================
 */
.gc-bar {
    position: absolute;
    top: 8px; left: 8px; right: 8px;
    display: flex; justify-content: space-between; align-items: center;
    pointer-events: none;                /* 默认让鼠标穿透到 SVG（按钮除外） */
    z-index: 2;
}
/* 左：信息文字（半透明白底卡片） */
.gc-info {
    background: rgba(255, 255, 255, .92);
    border-radius: 6px;
    padding: 5px 10px;
    font-size: 12px; color: #475569;
    pointer-events: auto;                 /* 重新开启鼠标（即使父级穿透） */
}
/* 右：按钮组（4 个小按钮） */
.gc-tools { display: flex; gap: 4px; pointer-events: auto; }

/* ============================================================================
 * SVG 容器：占满根容器剩余空间
 * ============================================================================
 */
.gc-svg-wrap {
    width: 100%; height: 100%;
}
.gc-svg {
    width: 100%; height: 100%;
    display: block;                       /* SVG 默认 inline，去掉行内空白 */
    user-select: none;                    /* SVG 文本不可选中 */
}

/* ============================================================================
 * 底部图例 + loading 文字
 * ============================================================================
 */
.gc-foot {
    position: absolute;
    bottom: 6px; left: 8px;
    pointer-events: none;                  /* 让鼠标穿透（legend-dot 单独再开） */
    z-index: 2;
}
.gc-legend {
    display: flex; flex-wrap: wrap; gap: 8px;
    background: rgba(255, 255, 255, .92);
    border-radius: 6px;
    padding: 5px 10px;
    pointer-events: auto;                 /* 重新开启（让图例 hover 可点） */
    max-width: 80%;
}
/* 图例项 */
.legend-dot { display: inline-flex; align-items: center; gap: 4px; font-size: 11px; color: #475569; }
.dot {
    width: 10px; height: 10px;
    border-radius: 3px;
    display: inline-block;
}

/* loading 文字 */
.gc-empty {
    display: inline-block;
    background: rgba(255, 255, 255, .92);
    border-radius: 6px;
    padding: 4px 10px;
    font-size: 12px; color: #94a3b8;
    pointer-events: auto;
}
</style>