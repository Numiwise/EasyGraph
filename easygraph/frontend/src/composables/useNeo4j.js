/* ============================================================
 * useNeo4j —— 工作区元数据 + 统一 API 客户端（V4 适配版）
 * ------------------------------------------------------------
 * 业务背景：
 *   本文件是前端"和数据库说话"的统一入口。V4 改成：
 *     - 前端只 fetch 同源 /api/*（由 easygraph-frontend nginx 反代到 easygraph-backend:11450）
 *     - 数据库地址 / 密码彻底藏进后端环境变量，前端不接触任何数据库细节
 *   本文件包含两类内容：
 *     1) WS_META：7 个 workspace 的「展示元数据」（名字 / 徽标 / 描述 / 颜色）
 *     2) api 对象：把 EasyGraph 后端暴露的只读 REST 端点包装成方便调用的函数
 *
 * V2.3 → V4 端点映射：
 *   - /api/counts  →  /api/graph/workspaces + /api/topics/{id}/stats（聚合）
 *   - /api/types    →  /api/graph/entities?label=&limit=
 *   - /api/graph    →  /api/graph/sample?label=&limit=
 *   - /api/node     →  没有 V4 端点，改用 sample 全量数据本地查
 *   - /api/chunk    →  EasyGraph demo 没有这个端点（暂不实现，UI 降级）
 *
 * 设计要点（给初学者）：
 *   - fetch('/api/...') 返回 Promise，我们统一 await 后再取 .json()。
 *   - 每个函数都接收 ws 或 topicId 参数，拼成 query string。
 *   - 后端返回的都是"已序列化的普通 JSON"，前端直接可用。
 *
 * 涉及 Vue 概念：
 *   - 本文件没有 ref/reactive（都是纯函数 + 常量），供 <script setup> import 使用。
 * ============================================================ */

/* ============================================================
 * 7 个工作区展示元数据（顺序即导航页 / 下拉框顺序）
 * ------------------------------------------------------------
 * 字段含义：
 *   id, name, badge, desc, color —— 见 GraphView 等处的解释（图例、徽标、卡片配色）
 *
 * 注意：EasyGraph 多主题架构下，这些 ws 由后端"虚拟生成"（一个 topic 一份图），
 *       但前端沿用 V2.3 的元数据布局，方便用户一眼识别子图身份。
 *       实际后端会按 topic 的 neo4jLabel 匹配，例如 g01_people_literature 一定
 *       落到「人物与文献」这一组。
 * ============================================================ */
export const WS_META = [
  { id: 'g00_master_all',          name: '总图谱',     badge: '总',
    desc: '全部内容合在一起的大图，人物、地点、故事都连起来了',     color: '#ffd257' },
  { id: 'g01_people_literature',   name: '人物与文献', badge: '人',
    desc: '主题里出现的人物和他们写下的诗文、记录',                  color: '#4fa3ff' },
  { id: 'g02_places_routes',       name: '地点与线路', badge: '路',
    desc: '主题涉及的关键地点，以及它们之间的路径或联系',            color: '#3ecf6a' },
  { id: 'g03_varieties',           name: '种类与分类', badge: '类',
    desc: '主题里出现的各种分类、品种或类别',                        color: '#ff7eb6' },
  { id: 'g04_history_institutions',name: '历史与制度', badge: '史',
    desc: '主题涉及的历史时期、当时的制度与机构',                    color: '#b28dff' },
  { id: 'g05_lingnan_liwan',       name: '本地与文化', badge: '地',
    desc: '主题相关的本地地名、传说、习俗与文化现象',                color: '#ff9f43' },
  { id: 'g06_industry_tech',       name: '产业与技术', badge: '产',
    desc: '主题涉及的产业规模、关键技术、新进展',                    color: '#4dd0c4' }
];

/**
 * wsMeta(id) —— 按 id 查上面的"展示元数据"，找不到时返回兜底对象
 *
 * @param {string} id workspace id
 * @returns {{id, name, badge, desc, color}}
 */
export function wsMeta(id) {
  // Array.find 找到第一个匹配项；找不到走 || 右侧兜底
  return WS_META.find(m => m.id === id)
    || { id, name: id, badge: '图', desc: '', color: '#4fa3ff' };
}

/* ============================================================
 * 统一 API 客户端（EasyGraph 端点）
 * ------------------------------------------------------------
 * 后端为 easygraph-backend（Spring Boot），只读 REST 端点。
 * 这里把每个端点包成一个函数，前端组件 `import { api } from ...` 后即可调用。
 * 地址统一走相对路径 `/api/...`，生产由 easygraph-frontend nginx 反代到 backend:11450。
 * ============================================================ */
/** splitSep —— 按 '<SEP>' 分隔符拆分字符串（本地工具函数，避免循环引用） */
function splitSep(s) {
  if (!s) return [];
  return String(s).split('<SEP>').map(x => x.trim()).filter(Boolean);
}
export const api = {
  /**
   * counts() —— 7 个 workspace 的节点数 / 关系数（首页三连数字）
   * V4 改造：调 /api/graph/workspaces（拿到 ws 列表）+ 并发 /api/topics/{id}/stats（拿到每个 topic 数字）
   *         聚合后返回 V2.3 兼容的 { nodes, rels } 格式。
   *
   * @returns {Promise<{nodes: Object, rels: Object}>}
   */
  async counts() {
    // 1) 拉所有 topics 列表（首页需要的"每个主题"统计）
    const tr = await fetch('/api/topics');
    const tj = await tr.json();
    const topics = tj.topics || [];

    // 2) 对每个 topic 并发调 /api/topics/{id}/stats 拿具体实体 / 关系数
    //   Promise.all + map 让所有 stats 请求并发（节省时间）
    //   try/catch 兜底：单个失败不影响其它 topic
    const statsArr = await Promise.all(topics.map(async (t) => {
      try {
        const r = await fetch('/api/topics/' + encodeURIComponent(t.id) + '/stats');
        return await r.json();
      } catch { return { totalEntities: 0, totalRelations: 0, subTopics: [] }; }
    }));

    // 3) 聚合：把每个 topic 的 stats 按 ws_id 索引成 {ws_id: count} 格式
    //   - nodes['g00_master_all'] = 所有 topic 实体数累加（V2.3 兼容：HomeView 期望这种 key）
    //   - rels['g00_master_all'] = 所有 topic 关系数累加
    //   - nodes[topicId] = 该 topic 实体数（V4 新增 key；和 V2.3 兼容）
    //   - rels[topicId] = 该 topic 关系数
    const nodes = {};
    const rels = {};
    topics.forEach((t, i) => {
      // 取第 i 个 topic 的 stats（数组索引对应）
      const s = statsArr[i] || {};
      // g00_master_all 是"总图谱"的特殊 key；把所有 topic 数累加进去
      nodes['g00_master_all'] = (nodes['g00_master_all'] || 0) + (s.totalEntities || 0);
      rels['g00_master_all'] = (rels['g00_master_all'] || 0) + (s.totalRelations || 0);
      // 子图维度：EasyGraph 多主题模式下也存一份（topicId 当 key）
      nodes[t.id] = s.totalEntities || 0;
      rels[t.id] = s.totalRelations || 0;
      // 再把每个 topic 下的子图（subTopics）按 neo4jLabel 也索引一份：
      //   首页子图卡片用 WS_META.id（即 neo4jLabel，如 g01_people_literature）当 key 去取数字，
      //   而 stats.subTopics[] 才是真正按子图拆分的实体/关系数，这里补上这几个 key 才能显示。
      (s.subTopics || []).forEach((sub) => {
        const key = sub.neo4jLabel;               // 子图在前端的 workspace id
        nodes[key] = (nodes[key] || 0) + (sub.entities || 0);
        rels[key] = (rels[key] || 0) + (sub.relations || 0);
      });
    });
    return { nodes, rels };
  },

  /**
   * types(ws) —— 某 workspace 的 entity_type 列表（图例勾选项）
   * V4 改造：调 /api/graph/entities?label=&limit=200，从实体列表里聚合 type。
   * ws 是 neo4jLabel（如 g01_people_literature）；后端 /api/graph/entities 直接接 label 参数。
   *
   * @param {string} ws workspace id (neo4jLabel)
   * @returns {Promise<string[]>}
   */
  async types(ws) {
    // 1) EasyGraph 端点 /api/graph/entities 返回 [{name, type}] 数组
    //   urlSearchParams 自动 URL-encode（ws 里的下划线 / 中文安全）
    //   limit=200：拉足够多的实体才能凑齐所有类型
    const d = await (await fetch('/api/graph/entities?label=' + encodeURIComponent(ws) + '&limit=200')).json();
    // 2) 用 Set 去重 entity.type（一个 workspace 里"地点"这种 type 会出现多次）
    //    只有 e.type 真值（不是 null/undefined/空串）才加入
    const set = new Set();
    (d.entities || []).forEach(e => e.type && set.add(e.type));
    // 3) Array.from(Set) 把 Set 转回数组（V2.3 调用方期望 string[]）
    return Array.from(set);
  },

  /**
   * graph(ws, opt) —— 全图"核心节点 + 关系"
   * V4 改造：调 /api/graph/sample?label=&limit=，返回 {nodes, edges, ...} 格式。
   * ws 是 neo4jLabel。
   *
   * @param {string} ws workspace id (neo4jLabel)
   * @param {{limit?:number, types?:string[]}} opt 可选：上限与类型白名单
   * @returns {Promise<{nodes:[], edges:[], centerIds:[]}>}
   */
  async graph(ws, { limit = 400, types = [] } = {}) {
    // 1) 拼 URL：调剪枝端点 sample_pruned（删掉度<2 的游离节点，仅展示用）
    //   min_degree=2：只连 1 条边 / 孤立的节点不画，图更干净（问答仍用 LightRAG 全图）
    const params = new URLSearchParams({
      label: ws,
      limit: String(limit),
      min_degree: '2'
    });
    const url = '/api/graph/sample_pruned?' + params.toString();

    // 2) 拉数据：EasyGraph 格式 {ok: true, label, count, edgeCount, nodes, edges}
    //   V2.3 期望的格式 {nodes, edges, centerIds}（GraphView renderGraph 用到 centerIds）
    const d = await (await fetch(url)).json();

    // 3) 字段映射：V4 节点 {id, type, src, fp, descr} → V2.3 期望 {id, name, type, desc, src, fp}
    //    （V2.3 的 vis-network 用 id 作为节点唯一标识；这里把 entity_id 作 id，name 也是它）
    //    V4 边 {source, target, rel, relDesc, relKw} → V2.3 {s, t, ds, kws}
    const nodes = (d.nodes || []).map(n => {
      const id = n.id || n.name;
      return {
        id,
        name: id,
        type: n.type || '其他',
        desc: n.descr || n.desc || '',
        // 节点 source_id / file_path 透传（GraphView 用来"点节点 → 拉原文"）
        src: n.src || '',
        fp:  n.fp  || ''
      };
    });
    const edges = (d.edges || []).map(e => ({
      // V2.3 GraphView 渲染边时用 s/t 当起止点，ds 是"关系描述数组"（title/label 都从 ds 取）
      //   后端现在返回 {source, rel, relDesc, relKw, target}：
      //     - relDesc：自然语言描述（如"杨贵妃喜爱食用"）
      //     - relKw：  关键词（如"喜爱,赐予"）
      //   ds 优先放 relDesc，kws 放关键词数组 → 前端 label 优先用关键词，没有就用描述。
      //   V4 升级：边附带两端节点的 source_id / file_path → 前端"点连线→显示原文"用
      s: e.source,
      t: e.target,
      ds: [e.relDesc || e.rel || ''],
      kws: e.relKw ? String(e.relKw).split(/[,，;；、]/).map(x => x.trim()).filter(Boolean) : [],
      srcs: splitSep(e.srcSrcId || ''),    // 源节点的 source_id 列表（<SEP>分隔）
      fps:  splitSep(e.srcFp || '')        // 源节点的 file_path 列表
    }));
    // centerIds EasyGraph 后端没返回（V2.3 用于"按中心节点 + hops 隐藏远处节点"）
    // 这里返空数组兼容 V2.3 调用代码
    return { nodes, edges, centerIds: [] };
  },

  /**
   * node(ws, name) —— 单节点属性（右侧详情面板）
   * V4 改造：EasyGraph 后端没有 /api/node 端点；改为前端用 entities 数据本地查。
   *
   * @param {string} ws workspace id (neo4jLabel)
   * @param {string} name 实体名
   * @returns {Promise<{props: Object}>}
   */
  async node(ws, name) {
    // EasyGraph 后端没有 /api/node 端点；前端用 entities 数据本地查
    // 1) 拉最多 200 个；找到 entity.name === name 的那一条
    const d = await (await fetch('/api/graph/entities?label=' + encodeURIComponent(ws) + '&limit=200')).json();
    // Array.find：返回第一个匹配的元素；不匹配返 undefined
    const hit = (d.entities || []).find(e => (e.name || e.id) === name);

    // 2) 没找到返空 props（GraphView 右侧详情面板会显示"暂无数据"）
    if (!hit) return { props: {} };

    // 3) V2.3 期望 props = {entity_id, entity_type, description, ...其它Neo4j字段}
    //    EasyGraph 的 entities 只有 name/type/desc；其它字段 EasyGraph 后端没暴露
    //    V2.3 UI 用 entity_id/entity_type/description 显示，其它字段会被 AttrTable 渲染"无数据"
    return {
      props: {
        entity_id: hit.name || hit.id,    // 节点唯一标识
        entity_type: hit.type || '其他',  // 类型（图例用）
        description: hit.desc || ''       // 节点描述（侧栏详情面板用）
      }
    };
  },

  /**
   * chunk(id, ws) —— 从 Qdrant 取原文片段（EasyGraph demo 没实现，返 null）
   * 保留 V2.3 签名以兼容 ChunkPanel 等老组件；UI 端看到 null 显示"无原文"。
   *
   * @param {string} id chunk id
   * @param {string} ws workspace id
   * @returns {Promise<{payload: Object|null}>}
   */
  async chunk(id, ws) {
    return { payload: null };
  }
};

/**
 * buildQs(params) —— 把对象拼成 URL query string (?a=1&b=2)。
 * 跳过 null/undefined/空串；数组会用逗号连接。
 * （V2.3 工具函数，V4 保留供 useLightragApi.js 等老代码使用）
 *
 * @param {Object} params
 * @returns {string} 以 '?' 开头的 query 或 ''
 */
export function buildQs(params) {
  const parts = [];
  Object.entries(params).forEach(([k, v]) => {
    if (v === null || v === undefined || v === '') return;
    let val = v;
    if (Array.isArray(v)) {
      if (!v.length) return;          // 空数组 = 不过滤，不用传
      val = v.join(',');
    }
    parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(val));
  });
  return parts.length ? '?' + parts.join('&') : '';
}