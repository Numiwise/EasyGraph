/**
 * ============================================================================
 * src/composables/useTopics.js —— Topic / SubTopic / QA trace / 图视图的 fetch 包装
 * ============================================================================
 *
 * 一句话：把"调后端 /api/topics* / /api/qa/trace* / /api/topics/{id}/graph 系列端点"
 *       封装成几个简单 async 函数，被前端所有视图组件 import。
 *
 * ----------------------------------------------------------------------------
 * 谁 import 它？
 * ----------------------------------------------------------------------------
 *   - HomeView.vue            listTopics（首页主题卡片墙）
 *   - TopicNewView.vue        createTopic
 *   - TopicView.vue           getTopic / listSubTopics / getTopicStats
 *                             + patchTopic / patchSubTopic / aiRewrite*
 *                             （AI 改写描述 + 重建子主题列表）
 *   - QueryViewChat.vue         listTopics（默认勾选主题）+ openGraphForTrace 间接
 *   - GraphView.vue           listTopics / listSubTopics + getTopicGraph（统一图入口）
 *   - DocView.vue             listTopics / listSubTopics（主题过滤下拉）
 *
 * ----------------------------------------------------------------------------
 * 接口清单（按用途分组）
 * ----------------------------------------------------------------------------
 * 1. 主题 CRUD
 *    - listTopics()                            GET  /api/topics
 *    - createTopic(body)                       POST /api/topics
 *    - getTopic(id)                            GET  /api/topics/{id}
 *    - patchTopic(id, body)                    PATCH /api/topics/{id}
 *    - deleteTopic(id)                         DELETE /api/topics/{id}
 *
 * 2. 子主题 CRUD（挂在主题下）
 *    - listSubTopics(id)                       GET  /api/topics/{id}/sub_topics
 *    - patchSubTopic(topicId, subId, body)     PATCH /api/topics/{topicId}/sub_topics/{subId}
 *
 * 3. AI 改写 / 辅助撰写
 *    - suggestTopicDescription(title, hint)    POST /api/topics/suggest-description
 *    - suggestSubTopicDescription(t,s,hint)    POST /api/topics/{tid}/subs/{sid}/suggest-description
 *    - suggestSubTopicsForExisting(t, opts)    POST /api/topics/{tid}/suggest-sub-topics
 *
 * 4. 主题统计 + 图视图（新增）
 *    - getTopicStats(id)                       GET  /api/topics/{id}/stats
 *    - getTopicGraph(id, params)               GET  /api/topics/{id}/graph?subTopicId=&qaTraceId=
 *
 * ----------------------------------------------------------------------------
 * 关键概念（给初学者看）
 * ----------------------------------------------------------------------------
 *
 * (1) fetch 二次包装的好处
 *     - 把 headers 默认 Content-Type / Accept 都设好
 *     - 失败统一抛 Error，调用方只用 try/catch
 *
 * (2) body 是 JSON
 *     调 JSON.stringify 序列；headers 'Content-Type': 'application/json'
 *
 * (3) response.ok
 *     fetch 自带，200..299 = true；其余都视为失败
 *
 * (4) 异步函数 + Vue 3 reactivity
 *     - 本文件所有方法都是 async，返回 Promise
 *     - 调用方 await 后再赋值给 ref()，视图自动刷新
 *
 * ----------------------------------------------------------------------------
 * 用法示例
 * ----------------------------------------------------------------------------
 *   <script setup>
 *   import { ref, onMounted } from 'vue';
 *   import { getTopicGraph } from '@/composables/useTopics';
 *
 *   const nodes = ref([]), edges = ref([]);
 *   onMounted(async () => {
 *     const g = await getTopicGraph('t_xxx', { subTopicId: 'st_yyy', maxNodes: 300 });
 *     nodes.value = g.nodes; edges.value = g.edges;
 *   });
 *   </script>
 *
 * ============================================================================
 */

/**
 * 调后端的统一封装。
 *
 * @param {string} url    相对路径（如 '/api/topics/xxx'）
 * @param {object} init   fetch options（method / body / headers）
 * @returns {Promise<object>}   后端 JSON 响应（失败抛 Error）
 */
async function api(url, init = {}) {
    // 默认 headers：告诉后端"我发的是 JSON / 我收的是 JSON"
    // Object.assign(target, src1, src2, ...) 把 src 字段合并到 target，后同名覆盖前
    const headers = Object.assign(
        // 第一个 src：默认的 Content-Type / Accept
        { 'Content-Type': 'application/json', 'Accept': 'application/json' },
        // 第二个 src：调用方传入的额外 headers（没有就空对象）
        init.headers || {}
    );
    // fetch(url, options) 发 HTTP 请求；await 等响应头回来
    // 这里再 Object.assign 把 headers 合并回 init（init.method / body 不变）
    const r = await fetch(url, Object.assign({}, init, { headers }));
    // fetch 的 .ok 是 200..299 的状态码快捷判断
    if (!r.ok) throw new Error('HTTP ' + r.status + ' ' + r.statusText);
    // 后端永远返 JSON
    return await r.json();
}

/**
 * POST /api/topics —— 创建主题（自动调 LLM 拆子主题）。
 *
 * @param {object} body {title, description, sub_topic_strategy}
 * @returns {object} {ok, topic, sub_topics}
 */
export async function createTopic(body) {
    // 调后端 POST /api/topics
    return api('/api/topics', {
        // 明确 POST 方法
        method: 'POST',
        // JS 对象 → JSON 字符串（body 字段是字符串）
        body: JSON.stringify(body)
    });
}

/**
 * GET /api/topics —— 列出全部"未软删"主题。
 * （一般用 useCurrentTopic.refresh()，这里保留函数形态）
 */
export async function listTopics() {
    // 调后端 GET /api/topics（不传 body = GET）
    return api('/api/topics', { method: 'GET' });
}

/**
 * GET /api/topics/{id} —— 单主题详情。
 *
 * @param {string} id topic id
 * @returns {object} {ok, topic, sub_topics}
 */
export async function getTopic(id) {
    // URL 拼接：'/api/topics/' + 't_xxx' = '/api/topics/t_xxx'
    return api('/api/topics/' + id, { method: 'GET' });
}

/**
 * DELETE /api/topics/{id} —— 软删。
 *
 * @param {string} id
 * @returns {object} {ok}
 */
export async function deleteTopic(id) {
    // DELETE 方法（后端只把 status 改成 'deleted'，不真删）
    return api('/api/topics/' + id, { method: 'DELETE' });
}

/**
 * GET /api/topics/{id}/sub_topics —— 列子主题。
 *
 * @param {string} id topic id
 * @returns {object} {ok, count, sub_topics}
 */
export async function listSubTopics(id) {
    // 路径拼接：'/api/topics/' + id + '/sub_topics'
    return api('/api/topics/' + id + '/sub_topics', { method: 'GET' });
}

/**
 * PATCH /api/topics/{id} —— 改主题 title/description（用户后期可改）。
 *
 * @param {string} id topic id
 * @param {object} body {title?, description?}
 * @returns {object} {ok, topic}
 */
export async function patchTopic(id, body) {
    // 走统一的 api 封装：id 直接拼在路径尾（后端按路径变量取 id）
    return api('/api/topics/' + id, {
        // 部分更新：只改传了的字段（title/description）
        method: 'PATCH',
        // 对象序列化成 JSON；漏了 Content-Type 后端会 415
        body: JSON.stringify(body)
    });
}

/**
 * PATCH /api/topics/{topicId}/sub_topics/{subId} —— 改子主题 name/description。
 *
 * @param {string} topicId
 * @param {string} subId
 * @param {object} body {name?, description?}
 * @returns {object} {ok, sub_topic}
 */
export async function patchSubTopic(topicId, subId, body) {
    // 二级路径定位：先主题再子主题，二者缺一后端 404
    return api('/api/topics/' + topicId + '/sub_topics/' + subId, {
        // 部分更新子主题 name/description
        method: 'PATCH',
        // 只把要改的字段序列化过去，未传的字段后端保持原值
        body: JSON.stringify(body)
    });
}

/**
 * POST /api/topics/suggest-description —— AI 改写主题描述。
 *
 * @param {string} title
 * @param {string} hint 可选
 * @returns {object} {ok, description}
 */
export async function suggestTopicDescription(title, hint) {
    // 交给后端拼 prompt 调 LLM；前端只负责把标题和补充说明送过去
    return api('/api/topics/suggest-description', {
        // 语义是"生成建议"而非改数据，用 POST
        method: 'POST',
        // hint 兜底空串：后端对 undefined 字段反序列化可能报错
        body: JSON.stringify({ title, hint: hint || '' })
    });
}

/**
 * POST /api/topics/{topicId}/sub_topics/{subId}/suggest-description —— AI 改写子主题描述。
 *
 * @param {string} topicId
 * @param {string} subId
 * @param {string} hint 可选
 * @returns {object} {ok, description}
 */
export async function suggestSubTopicDescription(topicId, subId, hint) {
    // 三级路径：主题 → 子主题 → 建议接口；id 拼错后端返回 404，前端要提示
    return api('/api/topics/' + topicId + '/sub_topics/' + subId + '/suggest-description', {
        // AI 生成动作，POST 语义
        method: 'POST',
        // hint 兜底空串，避免后端解析 undefined
        body: JSON.stringify({ hint: hint || '' })
    });
}

/**
 * POST /api/topics/{topicId}/suggest-sub-topics —— AI 重新生成子主题列表（不写库）。
 *
 * @param {string} topicId
 * @param {object} opts {count?:3-6, hint?:''}
 * @returns {object} {ok, sub_topics:[{name,description}]}
 */
export async function suggestSubTopicsForExisting(topicId, opts) {
    // 后端读主题已有描述 + 已有子主题，再让 LLM 重新给一版候选（不落库）
    return api('/api/topics/' + topicId + '/suggest-sub-topics', {
        // 只生成建议不写库，POST 表示"执行一次生成"
        method: 'POST',
        // 请求体只放生成参数：数量与补充说明
        body: JSON.stringify({
            // count 缺省 4：子主题太少主题太粗，太多单个子图内容过散
            count: (opts && opts.count) || 4,
            // hint 兜底空串：用户没填补充说明也能调（后端 prompt 需要该字段存在）
            hint: (opts && opts.hint) || ''
        // 关闭 JSON.stringify 的参数对象，交给 api 序列化后发给后端
        })
    });
}

/**
 * GET /api/topics/{id}/stats —— 主题统计 + 按子主题分桶（前端"实体 X / 关系 Y"卡用）。
 *
 * @param {string} id topic id
 * @returns {object} {total, by_sub_topic, orphan_segment, sub_topics}
 */
export async function getTopicStats(id) {
    // 纯读接口，GET 即可；返回体由后端按主题 + 子主题分桶聚合好
    return api('/api/topics/' + id + '/stats', { method: 'GET' });
}

/**
 * GET /api/topics/{id}/graph —— 主题大图/子图/trace 图（统一图入口）。
 *
 * @param {string} id topic id
 * @param {object} params {subTopicId?, qaTraceId?, maxDepth?, maxNodes?}
 * @returns {object} {ok, nodes, edges, stats, view_kind, ...}
 */
export async function getTopicGraph(id, params) {
    // 用 URLSearchParams 拼 query，自动 URL-encode，避免中文/特殊字符破坏 URL
    const usp = new URLSearchParams();
    // 逐个判断再 set：undefined 会被拼成字面量 "undefined" 干扰后端解析
    if (params) {
        // 子主题过滤：只看某个子图
        if (params.subTopicId != null) usp.set('subTopicId', params.subTopicId);
        // QA 追溯过滤：只看某次问答命中的子图
        if (params.qaTraceId != null) usp.set('qaTraceId', params.qaTraceId);
        // 深度/数量是数字，String() 转换后才能安全进 URL
        if (params.maxDepth != null) usp.set('maxDepth', String(params.maxDepth));
        // 节点上限：图太大时后端剪枝
        if (params.maxNodes != null) usp.set('maxNodes', String(params.maxNodes));
    }
    // 没有任何参数时不带 '?'，URL 更干净（usp.toString() 为空串）
    const url = '/api/topics/' + id + '/graph' + (usp.toString() ? '?' + usp.toString() : '');
    // 把拼好的完整 URL 交给统一封装；返回 {ok, nodes, edges, ...} 直接喂给 vis-network
    return api(url, { method: 'GET' });
}

/* ============================================================================
 * 5. 新增：抽取提示词 / 子主题增量维护 / 文档重抽取
 * ============================================================================
 *
 * 这一组对应"主题页可以改抽取提示词、子图数量、子图描述，可新增子图；
 * 文档管理页可以按新提示词重抽取旧文档"的需求。
 *
 * 重要语义（前端要如实提示用户）：
 *   - 提示词保存后**立即激活**，但只对"之后上传/重抽取的文档"生效；
 *     已经抽好的文档不会自动变（这正是需求里"不影响已抽取的"）。
 *   - 新增子主题同理：只影响后续上传时可选，存量文档不会自动迁移。
 */

/**
 * GET /api/topics/{id}/extract_prompt —— 读主题当前抽取提示词（完整 YAML 文本）。
 *
 * 后端查找顺序：DB → 归档文件 → 现场生成默认值。
 * 所以这个接口**永远不会返回空**，前端 textarea 可以直接回显。
 *
 * @param {string} topicId
 * @returns {object} {ok, topic_id, title, yml, activated}
 */
export async function getExtractPrompt(topicId) {
    // 读当前提示词：后端会补齐默认值，所以前端拿到的 yml 一定不为空，可直接回显
    return api('/api/topics/' + topicId + '/extract_prompt', { method: 'GET' });
}

/**
 * PUT /api/topics/{id}/extract_prompt —— 保存并激活抽取提示词。
 *
 * 后端同时做三件事：写 DB、写归档 {topicId}.yml、写激活 {workspace}.yml。
 * 因为写了激活文件，LightRAG 下一次抽取（mtime 变化触发热加载）就会用新版本。
 *
 * @param {string} topicId
 * @param {string} yml 完整 YAML，或一段纯中文实体类型说明（后端会自动包装）
 * @returns {object} {ok, topic_id, yml, message}
 */
export async function saveExtractPrompt(topicId, yml) {
    // 写到主题级的提示词端点；保存成功后后端会同步激活文件，下一次抽取立即生效
    return api('/api/topics/' + topicId + '/extract_prompt', {
        // 幂等覆盖保存（整份替换，不是追加）
        method: 'PUT',
        // yml 直接整串传后端；后端负责写库 + 归档 + 写激活文件三件事
        body: JSON.stringify({ yml: yml })
    });
}

/**
 * POST /api/topics/{id}/extract_prompt/suggest —— AI 重新提炼一版实体类型清单。
 *
 * 只返回建议文本（guidance），**不写库**。前端把它填进 textarea，
 * 让用户看过/改过再点保存 —— 避免 LLM 覆盖用户手工调好的提示词。
 *
 * @param {string} topicId
 * @param {string} hint 可选补充说明
 * @returns {object} {ok, guidance}
 */
export async function suggestExtractPrompt(topicId, hint) {
    // 让后端调 LLM 给一版实体类型建议，结果只回显到 textarea，不覆盖已保存的提示词
    return api('/api/topics/' + topicId + '/extract_prompt/suggest', {
        // 生成建议动作，POST 语义
        method: 'POST',
        // hint 兜底空串：用户没写补充说明也要传字段，后端 prompt 模板依赖它
        body: JSON.stringify({ hint: hint || '' })
    });
}

/**
 * GET /api/topics/{id}/prompt_materials —— 读「模板骨架 + 占位符素材 + 填充预览」。
 *
 * 这是"官方示例模板 + {{...}} 占位符"三层结构的读接口：
 *   template      —— 带占位符的骨架（照抄 LightRAG 官方 sample.yml 结构）
 *   entity_types  —— 占位符素材：实体类型清单（创建主题时用户 + LLM 敲定）
 *   relation_types / extraction_style / language —— 其它占位符素材
 *   yml           —— 三者填充后的成品（只读预览，尚未落盘）
 *
 * @param {string} topicId
 * @returns {object} {ok, template, entity_types, entity_type_names,
 *                    relation_types, extraction_style, language, sub_topics, yml}
 */
export async function getPromptMaterials(topicId) {
    // 一次拿齐"骨架模板 + 占位符素材 + 填充预览"，编辑器三个面板共用这一次响应
    return api('/api/topics/' + topicId + '/prompt_materials', { method: 'GET' });
}

/**
 * PUT /api/topics/{id}/prompt_materials —— 保存占位符素材并重新填充落盘。
 *
 * 后端会：写库 → 用模板填充 → 写 all_topics.yml（LightRAG 下次抽取即生效）。
 * 所以这里的"保存"已经包含了"注入占位符"这步，前端不需要自己拼字符串。
 *
 * @param {string} topicId
 * @param {object} body {entity_types?, relation_types?, extraction_style?, language?}
 * @returns {object} {ok, yml（填充后的成品）, profile, message}
 */
export async function savePromptMaterials(topicId, body) {
    // 保存素材后后端立刻重新填充模板，所以前端不需要自己拼最终 YAML
    return api('/api/topics/' + topicId + '/prompt_materials', {
        // 幂等保存素材，后端保存后自动重新填充模板落盘
        method: 'PUT',
        // body 兜底空对象：用户什么都没改也允许点保存（等于重置为当前值）
        body: JSON.stringify(body || {})
    });
}

/**
 * PUT /api/topics/{id}/prompt_template —— 保存模板骨架（带占位符）并重新填充落盘。
 *
 * 高级用法：用户想自己改提示词的结构时才用。日常只需要改素材
 * （savePromptMaterials）就够了。
 *
 * 注意：模板里的 {tuple_delimiter} / {completion_delimiter} 是 LightRAG
 * 自己的占位符，必须保持单花括号原样保留，缺了会让整次抽取失败。
 *
 * @param {string} topicId
 * @param {string} template 带 {{...}} 占位符的 YAML 骨架
 * @returns {object} {ok, yml, message}
 */
export async function savePromptTemplate(topicId, template) {
    // 高级入口：整份替换骨架。日常改素材即可，这里给"想改结构"的用户兜底
    return api('/api/topics/' + topicId + '/prompt_template', {
        // 幂等替换整份模板骨架
        method: 'PUT',
        // template 是带 {{...}} 占位符的 YAML 文本；破坏占位符会让填充阶段失败
        body: JSON.stringify({ template: template })
    });
}

/**
 * POST /api/topics/{topicId}/sub_topics —— 手动新增一个子主题（新增子图）。
 *
 * @param {string} topicId
 * @param {object} body {name, description?}
 * @returns {object} {ok, sub_topic, actual_count}
 */
export async function addSubTopic(topicId, body) {
    // 往某主题下追加一个子主题；后端会校验数量上限并回传 actual_count
    return api('/api/topics/' + topicId + '/sub_topics', {
        // 在集合下新建资源，POST 语义
        method: 'POST',
        // body 至少要 name；description 可选（用户可以先建占位后补描述）
        body: JSON.stringify(body)
    });
}

/**
 * POST /api/topics/{topicId}/sub_topics/regenerate —— 把子主题数量调整到目标值。
 *
 * 变多：LLM 补新子主题；变少：从尾部删且**跳过有文档的子主题**（保护数据）。
 * 所以返回的 actual_count 可能大于请求的 count，前端要如实提示。
 *
 * @param {string} topicId
 * @param {number} count 目标数量
 * @returns {object} {ok, added, removed, actual_count, sub_topics}
 */
export async function regenerateSubTopics(topicId, count) {
    // 后端按目标数量增删；删除时会跳过已有文档的子主题，所以实际数量可能与传值不同
    return api('/api/topics/' + topicId + '/sub_topics/regenerate', {
        // 触发一次"调整数量"的动作（非幂等，POST）
        method: 'POST',
        // count 是目标数量：后端决定增还是删；有文档的子主题不会被删（保护数据）
        body: JSON.stringify({ count: count })
    });
}

/**
 * POST /api/docs/{id}/reextract —— 用主题当前提示词重抽取这一篇文档。
 *
 * 异步：立刻返回 trackId，进度用 GET /api/ingest/{trackId} 轮询。
 * 只影响这一篇（后端会先删它自己的 docId 再重传），同主题其它文档不受影响。
 *
 * @param {string} docFileId topic_file.id（不是 LightRAG 的 docId）
 * @returns {object} {ok, id, topicId, subTopicId, trackId, promptSnapshot}
 */
export async function reextractDoc(docFileId) {
    // 异步任务：立刻返回 trackId，真正进度靠 getIngestStatus(trackId) 轮询
    return api('/api/docs/' + docFileId + '/reextract', { method: 'POST' });
}

/**
 * GET /api/ingest/{trackId} —— 轮询单次抽取/重抽取进度。
 *
 * @param {string} trackId
 * @returns {object} {trackId, topicId, filename, stage, progress, note, events}
 */
export async function getIngestStatus(trackId) {
    // 轮询入口：调用方按固定间隔反复调，直到 stage 进入终态再停表
    return api('/api/ingest/' + trackId, { method: 'GET' });
}
