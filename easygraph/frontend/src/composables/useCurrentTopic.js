/**
 * ============================================================================
 * src/composables/useCurrentTopic.js —— 当前"主题列表" + 全局刷新（共享 state）
 * ============================================================================
 *
 * 一句话：用 module-scope ref 把"主题列表"做成"跨组件共享"的状态。
 *
 * 谁 import 它？
 *   - HomeView.vue（首页主题卡片）
 *   - TopicView.vue（详情页右上角"刷新"按钮）
 *   - App.vue（顶部下拉切主题）
 *   - 其它任何想要"重新拉主题列表"的 view
 *
 * 为什么不用 Pinia？
 *   EasyGraph demo 为了"最简上手"，用 JS module 自带的单例模式：
 *     - export const topics = ref([]) 是 module-scope ref；
 *     - 模块只 import 一次，整个应用都拿到同一个 ref。
 *     这就是"单例"。
 *
 * 关键概念（给初学者看）
 *
 * (1) ref(initial)
 *     Vue 3 的"响应式"对象。模板里直接读 topics.value 或 topics（setup 自动解包）。
 *
 * (2) async / await
 *     异步函数写法。await 等 Promise 解决；不阻塞 UI 线程。
 *
 * (3) fetch + try/catch
 *     标准浏览器 HTTP API。await fetch(url) 拿到 Response；
 *     .ok 检查 HTTP 状态；.json() 反序列化。
 *
 * (4) ElMessage
 *     Element Plus 全局消息条。.success / .error / .warning / .info。
 *
 * ============================================================================
 */

// ref —— Vue 3 响应式对象工厂（const topics = ref([])）
//   模板里直接读 topics（setup 自动解包）；修改用 topics.value = ...
import { ref } from 'vue';
// ElMessage —— Element Plus 顶部消息条
//   ElMessage.success / .error / .warning / .info 一行调用即可
import { ElMessage } from 'element-plus';

/**
 * 全局"主题列表" ref（模块作用域 = 单例）。
 * 任何组件 import 它都拿到同一份引用。
 */
export const topics = ref([]);

/** "列表是否正在拉"的响应式 ref（按钮转圈 / 加载状态用）。 */
export const loading = ref(false);

/**
 * 刷新主题列表：GET /api/topics。
 * 成功 → 写 topics.value；失败 → ElMessage.error。
 */
export async function refresh() {
    // 立刻把 loading 拨成 true：所有引用它的按钮进入转圈状态（响应式传播）
    loading.value = true;
    // try 把"发请求 → 检查状态 → 反序列化 → 写 ref"整串包住：任何一步抛错都落到同一个 catch
    try {
        // 调后端 GET /api/topics；fetch 失败（断网）会直接抛进 catch
        const r = await fetch('/api/topics');
        // r.ok 是 fetch 自带的状态码字段（200..299 = true），404/500 走 throw
        if (!r.ok) throw new Error('拉主题失败 status=' + r.status);
        // 反序列化 JSON；后端返非 JSON 时这里抛错进 catch
        const j = await r.json();
        // j.topics 是 List<Topic>（按 createdAt 倒序已在后端排序）；兜底空数组避免 undefined.length
        topics.value = j.topics || [];
    // 出错统一收口：只弹一条错误消息，不把异常继续抛给调用方（刷新失败是"可恢复"状态）
    } catch (e) {
        // 失败只弹提示不改 topics.value —— 保留旧数据比清空对用户更友好
        ElMessage.error(e.message || String(e));
    // finally 无条件执行：成功失败都要关掉转圈，否则按钮会一直卡在 loading
    } finally {
        // 不管成败都恢复 loading，否则失败时按钮永远转圈
        loading.value = false;
    }
}

/**
 * 当前选中的 topic id（全局单例 ref）。
 * App.vue 顶部下拉选主题时改这里，TopicView 监听 route.params.id 自动 reload。
 */
export const currentTopicId = ref(null);

/**
 * 当前主题名（全局单例 ref）。
 *
 * 为什么单独维护一个 name 而不每次 topics.value.find(...)：
 *   - 需要"当前主题名"的地方（如页面标题、面包屑）是渲染即读的热点路径，
 *     O(1) 取值比每次遍历数组稳；
 *   - 主题被改名后，只要 setCurrentTopic 再跑一次就会同步到新名字。
 *   （历史上曾供全局导航条 GlobalNav 使用；该方案已回滚，ref 保留备用。）
 */
export const currentTopicName = ref('');

/**
 * 切换当前主题（App.vue 顶部下拉触发）。
 * 把传入的 id 写到 currentTopicId.value，并触发一次 refresh（让侧栏列表保持最新）。
 * 顺带把主题名同步到 currentTopicName，供 GlobalNav 面包屑直接读。
 *
 * @param {string} topicId
 */
export async function setCurrentTopic(topicId) {
    // 先写全局 id：其它组件 watch 这个 ref 立即响应（props 单向数据流的"源"在这里）
    currentTopicId.value = topicId;
    // 在已加载列表里找主题名；列表还没拉到时 hit 为 undefined
    const hit = topics.value.find(t => t && t.id === topicId);
    // 名字找不到就置空串，面包屑显示降级（不能把 undefined 渲染到 DOM）
    currentTopicName.value = (hit && hit.title) ? hit.title : '';
    // 刷新一次主题列表，保证侧栏与全局下拉数据一致；await 让失败先于调用方继续传播
    await refresh();
}
