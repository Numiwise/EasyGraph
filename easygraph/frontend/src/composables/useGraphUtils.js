// useGraphUtils.js —— 图谱可视化共用工具函数
// QueryView 与 GraphView 以前各自抄一份，现统一收在这里，保证颜色/属性格式/原文片段填充三处一致。
// 引入 fetchChunk：populateSegs 默认用它在后端按 chunkId 取原文，调用方也可传入替身便于测试
import { fetchChunk } from './useLightragApi.js';

/**
 * prettifyKey —— 把后端字段名变成人看的标签。
 * 详情面板每行属性的标题用它：组件拿到 "entity_type" 直接显示会显得很"机器"。
 *
 * @param {string} k 原始属性名
 * @returns {string} 首字母大写的可读标签
 */
export function prettifyKey(k) {
  // 下划线换空格（entity_type → entity type），再把每个单词首字母转大写
  return String(k).replace(/_/g, ' ').replace(/\b\w/g, c => c.toUpperCase());
}

// 保留键（已在详情面板专门展示，不重复列到"其他属性"）
// 这几个字段由详情面板的固定区域渲染，再混进"其他属性"会造成重复条目
const RESERVED_KEYS = ['entity_id', 'entity_type', 'description', 'source_id', 'file_path',
  // 时间戳与内部 id 对用户没有信息量，一并排除
  'created_at', 'updated_at', 'id'];

/**
 * extractExtraProps —— 单节点属性 → 详情面板"其他属性"表格行。
 * GraphView/QueryView 的侧栏调用；只做纯数据转换，失败时返回空数组由 UI 显示"无数据"。
 *
 * @param {object} props 节点属性对象（可能来自 vis-network 或后端）
 * @returns {Array<{key:string,label:string,value:string}>}
 */
export function extractExtraProps(props) {
  // 结果容器：每项 {key,label,value}，模板里直接 v-for 渲染成表格行
  const out = [];
  // 遍历所有属性键；props 为空时用 {} 兜底，避免 Object.keys(null) 直接抛错
  Object.keys(props || {}).forEach(k => {
    // 命中保留键就跳过：这些字段在面板上方已有专属位置
    if (RESERVED_KEYS.includes(k)) return;
    // 取出该键的值，下面要做空值判断
    const v = props[k];
    // 空值不展示：表格里留一行空白比不显示更容易被误认为"数据坏了"
    if (v === null || v === undefined || v === '') return;
    // 键美化成人读标签，值统一格式化，推入结果数组
    out.push({ key: k, label: prettifyKey(k), value: formatPropValue(v) });
  });
  // 按 key 字母序排：同一实体每次打开顺序一致，否则顺序随对象插入顺序漂移
  out.sort((a, b) => a.key.localeCompare(b.key));
  // 返回整理好的展示数组
  return out;
}

/**
 * formatPropValue —— 属性值 → 单行可见文本。
 * 供 extractExtraProps 使用；覆盖数组、Neo4j 日期包装对象、循环引用三种坑。
 *
 * @param {*} v 任意属性值
 * @returns {string}
 */
export function formatPropValue(v) {
  // 数组（常见于多来源字段）用顿号连成一句，比 JSON 更像人话
  if (Array.isArray(v)) return v.join('、');
  // 对象分支：Neo4j 的时间/整数包装对象要拆开处理
  if (typeof v === 'object' && v !== null) {
    // JSON.stringify 碰到循环引用会抛，所以整段包 try
    try {
      // 带 year/month/day 的对象是 Neo4j Date/DateTime 序列化结果，单独拼成日期
      if (v.year || v.month || v.day) {
        // 驱动返回的整数可能是 {low,high} 包装对象：有 low 取 low，否则按普通数字用
        const y = v.year && (v.year.low != null ? v.year.low : v.year);
        // 月份同样拆包装
        const m = v.month && (v.month.low != null ? v.month.low : v.month);
        // 日同样拆包装
        const d = v.day && (v.day.low != null ? v.day.low : v.day);
        // 过滤缺省项：有些时间只精确到年月，没有 day
        const parts = [y, m, d].filter(x => x != null);
        // 有任一部分就拼成 y-m-d 形式返回
        if (parts.length) return parts.join('-');
      }
      // 普通对象直接序列化，保证表格里看到结构而不是 [object Object]
      return JSON.stringify(v);
    // 循环引用等序列化异常兜底：退化成字符串，至少不让整张表格白屏
    } catch (e) { return String(v); }
  }
  // 基础类型（字符串/数字/布尔）直接转字符串
  return String(v);
}

/**
 * populateSegs —— 点节点/边后拉"这条证据的原文段落"。
 * GraphView/QueryView 在选中节点时调用：输入后端给的 source_id 列表与文件路径列表，
 * 输出可直接绑定的 segs 数组；单条失败只降级成空正文，不打断整批。
 *
 * @param {string[]} srcIds chunk id 列表
 * @param {string[]} fps    与 srcIds 同下标的文件路径列表
 * @param {string} ws       工作区标识，透传给后端
 * @param {Function} fetchChunkFn 取原文的实现，默认走 useLightragApi.fetchChunk
 * @returns {Promise<Array>} 填好正文的片段数组
 */
export async function populateSegs(srcIds, fps, ws, fetchChunkFn = fetchChunk) {
  // srcIds 与 fps 按下标一一对应：同一位置 = 该来源的 chunkId 与所属文件
  const segs = (srcIds || []).map((s, i) => ({
    // 单条来源的初始状态：chunkId、文件路径、正文待填、loading 为真
    srcId: s, file: (fps || [])[i] || '', para: '', loading: true,
    // 前两条默认展开（通常最相关），其余收起，避免侧栏一次铺开太长
    expanded: i < 2
  // 关闭单条来源对象；map 把每条来源转成一个 seg
  }));
  // 串行遍历：每条都要发一次请求，串行能避免几十个并发把后端打满
  for (let i = 0; i < segs.length; i++) {
    // 单条失败只影响这一条，所以每个请求各自包 try
    try {
      // 按 chunkId 取原文；函数内部已做失败降级，但网络异常仍可能抛
      const pl = await fetchChunkFn(segs[i].srcId, ws);
      // 有正文就填，没有留空串 —— 模板据此显示"暂无原文"
      segs[i].para = (pl && pl.content) ? pl.content : '';
      // 调用方没给文件路径时用后端返回的补齐（只补不覆盖）
      if (pl && pl.file_path && !segs[i].file) segs[i].file = pl.file_path;
    // 请求异常也把正文置空，保证面板照常渲染而不是整块消失
    } catch (err) {
      // 取不到就留空串：模板显示"暂无原文"，而不是让整块面板报错
      segs[i].para = '';
    }
    // 无论成败都关掉 loading：漏了这行骨架屏会一直转圈
    segs[i].loading = false;
  }
  // 返回填好的数组，由调用方决定挂到哪个响应式字段
  return segs;
}

// 12 种"科技感"色，按 type 字符串 hash 取模分配
export const TECH_PALETTE = [
  // 第一组：蓝 / 绿 / 橙 / 红，对比度高，相邻节点容易区分
  '#2563eb', '#16a34a', '#ea580c', '#dc2626',
  // 第二组：紫 / 青 / 草绿 / 玫红，补足中间色相
  '#9333ea', '#0891b2', '#65a30d', '#db2777',
  // 第三组：土黄 / 蓝绿 / 靛蓝 / 紫罗兰，凑满 12 色循环
  '#ca8a04', '#0d9488', '#4f46e5', '#7c3aed'
  // 色板结束：共 12 色，hash 取模后循环使用
];

// type → 颜色 的缓存表：同一种类型全图只算一次，节点上千时省掉大量 hash
const _colorAssign = new Map();

/**
 * hashStr —— 稳定字符串 hash，把类型名映射成数组下标。
 * colorFor 用它，保证同一类型在任何一次会话里都拿到同一个颜色。
 *
 * @param {string} s
 * @returns {number} 非负整数
 */
export function hashStr(s) {
  // 32 位有符号累加器，从 0 起
  let h = 0;
  // 空值兜底成空串，避免 undefined 参与 charCodeAt
  const k = String(s || '');
  // 逐字符累加；| 0 把结果截回 32 位整数，长字符串溢出也不会变浮点
  for (let i = 0; i < k.length; i++) h = (h * 31 + k.charCodeAt(i)) | 0;
  // 取绝对值，保证能当数组下标用
  return Math.abs(h);
}

/**
 * colorFor —— 类型名 → 颜色，首次计算后进缓存。
 * 图例、节点底色、边高亮都调用它；返回固定值，刷新后不会跳色。
 *
 * @param {string} t 实体类型
 * @returns {string} 十六进制颜色
 */
export function colorFor(t) {
  // 统一转字符串当缓存键：null/undefined 归到同一格，避免生成两个颜色
  const key = String(t || '');
  // 只有首次见到该类型才计算，之后直接命中缓存
  if (!_colorAssign.has(key)) {
    // hash 取模落到 12 色环上；同类型同色，图例与节点才对得上
    _colorAssign.set(key, TECH_PALETTE[hashStr(key) % TECH_PALETTE.length]);
  }
  // 返回该类型对应的颜色
  return _colorAssign.get(key);
}
