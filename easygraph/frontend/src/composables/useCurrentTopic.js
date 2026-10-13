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
    loading.value = true;             // 立刻把 loading 拨成 true（按钮变转圈）
    try {
        // 调后端
        const r = await fetch('/api/topics');
        // r.ok 是 fetch 自带的状态码字段（200..299 = true）
        if (!r.ok) throw new Error('拉主题失败 status=' + r.status);
        const j = await r.json();      // 反序列化 JSON
        // j.topics 是 List<Topic>（按 createdAt 倒序已在后端排序）
        topics.value = j.topics || [];
    } catch (e) {
        ElMessage.error(e.message || String(e));
    } finally {
        // 不管成败都恢复 loading
        loading.value = false;
    }
}

/**
 * 当前选中的 topic id（全局单例 ref）。
 * App.vue 顶部下拉选主题时改这里，TopicView 监听 route.params.id 自动 reload。
 */
export const currentTopicId = ref(null);

/**
 * 切换当前主题（App.vue 顶部下拉触发）。
 * 把传入的 id 写到 currentTopicId.value，并触发一次 refresh（让侧栏列表保持最新）。
 *
 * @param {string} topicId
 */
export async function setCurrentTopic(topicId) {
    currentTopicId.value = topicId;
    await refresh();
}
