/*
 * queryModes.js —— 问答检索模式的唯一定义源
 * ----------------------------------------------------------------------------
 * 谁在用：
 *   - views/query/QueryView.vue：模式下拉、模式说明表
 *   - components/chat/ChatPane.vue：每条 AI 回答下方的"模式标签"
 *   - views/query/QueryViewChat.vue：发送时把当前模式写进消息
 *
 * 字段说明（模式说明表按这些字段渲染，避免文案和实现脱节）：
 *   v       发给后端的 mode 值
 *   t       下拉里显示的名称
 *   label   回答气泡上的短标签
 *   graph   图谱参与方式（— 表示不用图谱）
 *   chunks  原文片段召回方式（图谱关联 / 向量直查 / 两者都有）
 *   how     检索流程的一句话描述（先做什么、再做什么）
 *   bm25    是否用关键词 BM25 检索（当前问答链路全部为 false）
 *   gen     是否让 AI 生成自然语言回答
 *   tip     通俗解释（模式标签的 tooltip）
 *
 * 事实依据（LightRAG 1.5.x）：
 *   local  = 实体向量召回 + 一跳关系 + 关联原文
 *   global = 关系向量召回 + 关联原文
 *   hybrid = local + global
 *   naive  = 只做原文 chunk 的向量检索
 *   mix    = hybrid + naive（图谱 + 原文向量）
 *   bypass = 不检索、直接让模型回答（与壳的 llm 重复且 /query/data 下返回空，故前端不再提供）
 *   exact  = 壳实现：local + 显式关键词，仅返回编号原文
 *   llm    = 壳实现：完全不走检索，直接问大模型
 *   BM25   = llm-service 用 bm25s（持久化倒排索引）+ jieba 实现；语料由 Java /api/chunks/corpus 提供，
 *            模式名里带 bm25 才启用（bm25 / naive_bm25 / mix_bm25）
 */
export const MODES = [
  {
    v: 'mix', t: '综合（推荐）', label: '综合检索',
    graph: '实体+关系', chunks: '图谱+向量',
    how: '实体/关系向量召回 → 原文块向量召回 → 合并去重重排 → 生成回答',
    bm25: false, gen: true,
    tip: '图谱（实体+关系）和原文向量检索一起用，覆盖面最广，适合大多数综合问题。'
  },
  {
    v: 'mix_bm25', t: '综合+关键词', label: '综合+关键词',
    graph: '实体+关系', chunks: '图谱+向量+关键词',
    how: '图谱/向量召回 + BM25 关键词召回 → 合并去重重排 → 生成回答',
    bm25: true, gen: true,
    tip: '在综合检索基础上再加一路 BM25 关键词召回，专有名词、编号、公式名更容易被命中。'
  },
  {
    v: 'naive_bm25', t: '原文+关键词', label: '原文+关键词',
    graph: '—', chunks: '向量+关键词',
    how: '原文块向量召回 + BM25 关键词召回 → 合并去重重排 → 生成回答',
    bm25: true, gen: true,
    tip: '不查图谱，把原文向量检索和关键词检索合并，适合纯文本型问题。'
  },
  {
    v: 'bm25', t: '关键词匹配（BM25）', label: '关键词匹配',
    graph: '—', chunks: '关键词直查',
    how: '中文分词 → BM25 给原文块打分 → 重排 → 生成回答',
    bm25: true, gen: true,
    tip: '只用 BM25 关键词匹配原文块，不查图谱也不做向量检索；适合精确术语、编号、代码名。'
  },
  {
    v: 'hybrid', t: '图谱混合', label: '图谱混合',
    graph: '实体+关系', chunks: '图谱关联',
    how: '实体向量召回 → 关系向量召回 → 按命中实体/关系取原文块 → 重排 → 生成回答',
    bm25: false, gen: true,
    tip: '只走图谱：实体侧和关系侧一起召回，再顺着实体/关系取原文；不额外做原文向量检索。'
  },
  {
    v: 'local', t: '实体局部', label: '实体局部',
    graph: '实体+1跳', chunks: '图谱关联',
    how: '先定位相关实体 → 沿关系取一跳邻居 → 取实体关联原文块 → 重排 → 生成回答',
    bm25: false, gen: true,
    tip: '以命中的实体为中心，向外找一跳邻居和关联原文。适合问某个人/物的细节。'
  },
  {
    v: 'global', t: '关系全局', label: '关系全局',
    graph: '关系/主题', chunks: '图谱关联',
    how: '先召回相关关系/主题 → 取关系关联原文块 → 重排 → 生成回答',
    bm25: false, gen: true,
    tip: '从关系与主题层面抓整体脉络。适合问总体讲了哪几条主线。'
  },
  {
    v: 'naive', t: '纯原文', label: '纯原文',
    graph: '—', chunks: '向量直查',
    how: '不查图谱 → 直接做原文块向量检索 → 重排 → 生成回答',
    bm25: false, gen: true,
    tip: '不查图谱，只在原文片段里做向量语义检索。适合纯文本问题或做对照。'
  },
  {
    v: 'exact', t: '原文逐段（不生成）', label: '原文逐段',
    graph: '实体+1跳', chunks: '图谱关联',
    how: '用关键词走实体定位（local 路线）→ 取原文块 → 按命中编号逐段输出（不生成）',
    bm25: false, gen: false,
    tip: '壳自带的“精确匹配”：按关键词找原文并逐段编号列出，不做 AI 改写，用于核对原话；它不是 BM25。'
  },
  {
    v: 'llm', t: 'AI 大模型（不检索）', label: 'AI 直答',
    graph: '—', chunks: '—',
    how: '不检索知识库 → 把问题直接交给 AI 大模型生成回答',
    bm25: false, gen: true,
    tip: '不查知识库，直接让 AI 大模型回答。适合闲聊或与知识库无关的问题。'
  }
];

/** 模式值 → 回答气泡上的短标签（未知值原样返回，方便排查脏数据） */
export function modeLabel(v) {
  const m = MODES.find(x => x.v === v);
  return m ? m.label : (v || '');
}

/** 模式值 → 通俗说明（气泡标签 hover 时展示） */
export function modeTip(v) {
  const m = MODES.find(x => x.v === v);
  return m ? m.tip : '';
}

/**
 * usesGraph —— 该模式是否用到知识图谱。
 * 用途：不含图谱的模式（纯原文 / AI 直答）自动把对话区全屏，子图没有意义。
 */
export function usesGraph(v) {
  const m = MODES.find(x => x.v === v);
  return !!m && m.graph !== '—';
}
