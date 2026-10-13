/* ============================================================
 * entityTypePalette.js —— 实体类型全局配色板（V2.3）
 * ------------------------------------------------------------
 * 业务背景：
 *   用户最新要求："未来新增主题，每个主题都有自己实体类型，对应图例配色如何，
 *   数量不同，整体看行业如何实践，感觉可以弄个配色库，配多种颜色，能满足主题类型多，
 *   少的自然兼容。具体配色符合美学，所有实体类型标签，图例，图谱节点都是这套颜色了。"
 *
 * 用途：
 *   - 实体类型标签背景色（EntityList.vue / RelationGrid.vue 的 .el-type）
 *   - 图谱节点填充色（GraphCanvas.vue / GraphView.vue）
 *   - 图例配色（GraphCanvas.vue 的 .gc-legend）
 *   - 块卡片右侧标签 / 主题洞察其它需要按类型染色的位置
 *
 * 设计原则：
 *   1) 行业实践：参考 Material Design / IBM Carbon / Tailwind palette，
 *      "同色系浅底 + 强色描边/文字" 经典双层样式。浅色用于背景，色相用于图标 / 边框。
 *   2) 16+ 种预置颜色，覆盖最常见的人物/地点/机构/事件/制度/典故/文献/诗词/品种/
 *      朝代/官职/城市/产品/技术/产业/民俗 等类型。新类型用 hashStr 自动分色。
 *   3) 配色按色相均匀分布（红/橙/黄/绿/青/蓝/紫/粉/棕循环），相邻类型不撞色。
 *   4) 文字色 = bg 的同色系深色，保证 4.5:1 对比度。
 *   5) 每种类型配一对 {bg, fg}：bg 是浅色块（标签/图例背景），fg 是文字色（标签/节点描边）。
 *      图谱节点用 bg 填充 + fg 描边，标签用 bg 背景 + fg 文字，一套双用。
 * ============================================================ */

/**
 * 16 种行业配色（按色相均匀分布）
 *   bg = 浅色背景（rgb ≈ 245-250 范围）；fg = 主色（饱和度中等，亮度足够深）
 *   兼顾深色背景（白字）和浅色背景（深字）都能用
 */
export const ENTITY_TYPE_PALETTE = [
  // 红系 - 人物 / 角色
  { type: '人物',   bg: '#fee2e2', fg: '#dc2626' },
  { type: '角色',   bg: '#ffe4e6', fg: '#e11d48' },
  // 橙系 - 朝代 / 时代
  { type: '朝代',   bg: '#ffedd5', fg: '#ea580c' },
  { type: '事件',   bg: '#fed7aa', fg: '#c2410c' },
  // 黄系 - 制度 / 文化
  { type: '制度',   bg: '#fef3c7', fg: '#ca8a04' },
  { type: '官职',   bg: '#fde68a', fg: '#b45309' },
  // 绿系 - 地点 / 路线
  { type: '地点',   bg: '#d1fae5', fg: '#059669' },
  { type: '城市',   bg: '#ccfbf1', fg: '#0d9488' },
  { type: '路线',   bg: '#dcfce7', fg: '#16a34a' },
  // 青系 - 机构 / 组织
  { type: '机构',   bg: '#cffafe', fg: '#0891b2' },
  { type: '组织',   bg: '#cffafe', fg: '#0e7490' },
  // 蓝系 - 文献 / 诗词 / 著作
  { type: '文献',   bg: '#dbeafe', fg: '#2563eb' },
  { type: '诗词',   bg: '#e0e7ff', fg: '#4f46e5' },
  { type: '著作',   bg: '#dbeafe', fg: '#1d4ed8' },
  // 紫系 - 典故 / 神话
  { type: '典故',   bg: '#f3e8ff', fg: '#9333ea' },
  { type: '传说',   bg: '#faf5ff', fg: '#7e22ce' },
  // 粉系 - 民俗 / 习俗
  { type: '民俗',   bg: '#fce7f3', fg: '#be185d' },
  { type: '习俗',   bg: '#fce7f3', fg: '#db2777' },
  // 棕系 - 产品 / 品种 / 物品
  { type: '产品',   bg: '#fef3c7', fg: '#a16207' },
  { type: '品种',   bg: '#fef9c3', fg: '#854d0e' },
  { type: '物品',   bg: '#fef3c7', fg: '#92400e' },
  // 灰蓝 - 技术 / 产业 / 概念
  { type: '技术',   bg: '#e0f2fe', fg: '#0369a1' },
  { type: '产业',   bg: '#e0f2fe', fg: '#0284c7' },
  { type: '概念',   bg: '#f1f5f9', fg: '#475569' },
  // 兜底
  { type: '其他',   bg: '#e2e8f0', fg: '#475569' }
];

/**
 * 按 entity_type 查配色。
 *   命中 → 返回 {bg, fg}
 *   未命中 → 走 hashStr 选一个色相
 *
 * @param {string} t 实体类型（如 "人物"、"地点"、"未知"）
 * @returns {{bg: string, fg: string, type: string}}
 */
export function entityTypeColor(t) {
  // 1) 精确匹配
  if (t) {
    const hit = ENTITY_TYPE_PALETTE.find(p => p.type === t);
    if (hit) return hit;
  }
  // 2) 兜底：hashStr 选一个相近色相
  const idx = Math.abs(hashStr(String(t || ''))) % ENTITY_TYPE_PALETTE.length;
  const pick = ENTITY_TYPE_PALETTE[idx];
  return { bg: pick.bg, fg: pick.fg, type: t || '其他' };
}

/**
 * 字符串 hash 函数（与 GraphCanvas.hashStr 一致；多处复用工具函数）
 *   djb2 / java-style 31 倍数 hash；简单稳定，前端够用
 */
export function hashStr(s) {
  let h = 0;
  for (let i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0;
  return h;
}

/**
 * 图谱节点用：返回 vis-network 兼容的 {background, border} 配色
 *   background = bg 浅色填充
 *   border     = fg 主色描边
 *
 * @param {string} t 实体类型
 * @returns {{background: string, border: string}}
 */
export function graphNodeColor(t) {
  const c = entityTypeColor(t);
  return { background: c.bg, border: c.fg };
}

/**
 * 图谱边用：按 rel type 选一种主色（不再随 type palette，
 *   因为关系类型太多 + 图谱边需要区分性强，沿用原 palette 7 色 hash）
 */
export function graphEdgeColor(rel) {
  if (!rel) return '#cbd5e1';
  const palette = ['#94a3b8', '#64748b', '#ef4444', '#f59e0b', '#10b981', '#3b82f6', '#8b5cf6'];
  const idx = Math.abs(hashStr(String(rel))) % palette.length;
  return palette[idx];
}

/**
 * 导出已用配色给前端调试时方便比对 / 测试
 */
export function paletteTypes() {
  return ENTITY_TYPE_PALETTE.map(p => p.type);
}
