<!--
  QueryViewChat.vue —— 双栏问答页
  ----------------------------------------------------------------------------
  路由：/query/chat?topicId=xxx&subTopicId=yyy
  
  与 的区别：
    1) 双栏布局：左消息流 + 右侧证据子图（EvidenceSubgraph）
    2) 主题多选 chip：单/多主题提问
    3) 调用链：/api/chat/stream?topicIds=... （后端 → Python LLM 服务 → langgraph 工作流）
    4) 不再选"workspace" / "mode"：由 LLM 服务默认用 mix 模式（最全）
       5 个 mode 仍可在 LLM 服务里按需切换
  ----------------------------------------------------------------------------
-->
<template>
  <div class="qc-root" :class="{ 'has-started': started }">
    <!-- 顶部条：导航入口区，任何状态下都存在 -->
    <header class="qc-header">
      <!-- 返回首页：router.push 走 history 栈，失败只影响导航不影响数据 -->
      <el-button size="small" round @click="goHome">‹ 首页</el-button>
      <h2>智能问答</h2>
      <div class="qc-spacer"></div>
      <!-- 生成参数：历史轮数 / 温度 / Top-K，用户可调且本地持久化 -->
      <ChatSettings v-model="chatParams" />
      <el-button size="small" @click="goGraph">图谱视图</el-button>
      <el-button size="small" type="primary" plain @click="newChat">+ 新建对话</el-button>
    </header>

    <div class="qc-body">
      <!-- 左：消息流 -->
      <main class="qc-main">
        <!-- 主题多选 chip（关键）：跨主题提问的前提，至少勾 1 个才能发送 -->
        <section class="qc-topic-bar">
          <label class="qc-label">主题（多选 = 跨主题检索）</label>
          <div class="qc-chips">
            <!-- el-check-tag 的 checked 由 selectedTopicIds.includes 派生；change 切换选中 -->
            <el-check-tag
              v-for="t in topics"
              :key="t.id"
              :checked="selectedTopicIds.includes(t.id)"
              @change="onTopicToggle(t.id)"
              class="qc-chip">
              {{ t.title }}
            </el-check-tag>
            <!-- 主题列表为空时给禁用按钮占位，提示用户先去新建主题 -->
            <el-button v-if="!topics.length" size="small" disabled>暂无主题</el-button>
          </div>
        </section>

        <!-- mode 选择器（新增：5 mode + llm/exact/bypass） -->
        <section class="qc-mode-bar">
          <label class="qc-label">检索模式（5 mode 透传到 LightRAG）</label>
          <!-- el-radio-group + v-model：selectedMode 双向绑定，发请求时透传后端 -->
          <el-radio-group v-model="selectedMode" size="small">
            <el-radio-button label="mix">mix（混合）</el-radio-button>
            <el-radio-button label="local">local（局部）</el-radio-button>
            <el-radio-button label="global">global（全局）</el-radio-button>
            <el-radio-button label="hybrid">hybrid（综合）</el-radio-button>
            <el-radio-button label="naive">naive（向量）</el-radio-button>
            <el-radio-button label="exact">exact（精确）</el-radio-button>
            <el-radio-button label="llm">llm（纯 LLM）</el-radio-button>
          </el-radio-group>
        </section>

        <!-- 消息列表：v-for 渲染 messages 数组；key 用索引（消息只追加不重排，安全） -->
        <div class="qc-messages" ref="msgBox">
          <div v-for="(m, i) in messages" :key="i" :class="['qc-msg', m.role]">
            <div class="qc-msg-meta">
              {{ m.role === 'user' ? '你' : 'AI' }} · {{ m.time }}
            </div>
            <!-- 插值 {{ }} 会自动转义 HTML，用户输入安全（不受 XSS） -->
            <div class="qc-msg-body">{{ m.text }}</div>
            <!-- ：AI 消息后挂"看 AI 走过的图"按钮 + qaId 链接 -->
            <div v-if="m.role === 'assistant' && m.qaId" class="qc-msg-actions">
              <el-button size="small" round @click="openGraphForTrace(m.qaId)">
                📍 看 AI 走过的图
              </el-button>
            </div>
          </div>
          <!-- 流式生成中的临时气泡：streamingText 随每个 delta 帧更新，光标闪烁提示"还在写" -->
          <div v-if="streaming" class="qc-msg assistant streaming">
            <!-- 阶段行：还没有 token 时显示"当前阶段 + 已等秒数"，避免用户以为卡死 -->
            <div class="qc-msg-meta">
              AI · {{ stageText || '正在思考' }}<span v-if="waitSec" class="qc-wait"> · 已等 {{ waitSec }}s</span>
            </div>
            <div class="qc-msg-body">
              <!-- 无增量文本时显示三点动画，有文本时显示打字机文本 -->
              <span v-if="!streamingText" class="qc-dots"><i></i><i></i><i></i></span>
              {{ streamingText }}<span v-if="streamingText" class="cursor">▌</span>
            </div>
          </div>
        </div>

        <!-- 输入框：v-model 双向绑定 input；回车发送（exact.prevent 阻止默认换行） -->
        <div class="qc-input">
          <el-input
              v-model="input"
              type="textarea"
              :rows="2"
              placeholder="输入问题，回车发送（Shift+回车换行）"
              @keydown.enter.exact.prevent="onSend"
              :disabled="streaming || selectedTopicIds.length === 0" />
          <el-button type="primary" :loading="streaming" @click="onSend" :disabled="selectedTopicIds.length === 0">
            发送
          </el-button>
        </div>
        <!-- 未选主题的常驻提示；不满足条件时输入框已被 disabled，这是双保险 -->
        <p v-if="selectedTopicIds.length === 0" class="qc-hint">
          ⚠ 请先勾选至少 1 个主题
        </p>
      </main>

      <!-- 右侧：管道面板 + 证据子图（上下排列，管道在上且可折叠） -->
      <aside class="qc-side">
        <!-- 管道面板：宽度更大、可折叠；等待时自动展开，答完自动收起让位给子图 -->
        <ProgressSteps :steps="steps" :stage-keys="stageKeys" :active="stepIdx"
                       :show="streaming || stageEvents.length > 0"
                       :events="stageEvents" :elapsed="waitSec"
                       :loading="streaming" :lightrag="lightragStatus" />
        <section class="qc-evidence">
          <h4>走过的子图</h4>
          <!-- evidence 来自流的 evidence 帧；为 null 时组件显示空态 -->
          <EvidenceSubgraph :data="evidence" :empty="!evidence" />
        </section>
      </aside>
    </div>
  </div>
</template>

<script setup>
// ===== 导入区 =====
// 组合式 API：ref 响应式基本类型/数组，computed 派生状态（有缓存），onMounted 挂载钩子，nextTick 等 DOM 更新完成
import { ref, computed, onMounted, nextTick } from 'vue';
// useRouter 用于编程式跳转，useRoute 读取当前 URL query
import { useRouter, useRoute } from 'vue-router';
// 全局消息提示：错误帧 / 校验失败都用它弹，避免用原生 alert 打断流式体验
import { ElMessage } from 'element-plus';
// 主题 API：listTopics 拉主题列表；createTopic 本页暂未用（历史遗留 import）
import { createTopic, listTopics } from '../composables/useTopics.js';
// 证据子图组件：接收 evidence 对象，内部自行渲染节点/关系
import EvidenceSubgraph from '../components/EvidenceSubgraph.vue';
// 管道面板：总管道 + LightRAG + AI 子管道三车道进度
import ProgressSteps from '../components/ProgressSteps.vue';
// 生成参数面板：历史轮数 / 温度 / Top-K
import ChatSettings from '../components/ChatSettings.vue';
// 参数的默认值与持久化：两个问答页共用同一套约定
import { loadChatParams } from '../composables/useChatParams.js';

/**
 * escapeHtml —— HTML 转义工具。
 * 为什么存在：error 帧/message 会拼进 ElMessage 的 dangerouslyUseHTMLString HTML 字符串，
 * 不转义会把后端文本当 HTML 执行（XSS）。失败后果：恶意文本可注入脚本。
 */
function escapeHtml(s) {
    // null / undefined 统一变空串，避免 String(null) 拼出 "null" 显示在提示里
    if (s == null) return '';
    // 依次替换 5 个 HTML 元字符：& 必须最先换，否则会把后面实体里刚生成的 & 再转一遍
    return String(s)
        // & 必须第一个处理，否则后面生成的 &lt; 会被二次转义
        .replace(/&/g, '&amp;')
        // 小于号转义，挡住标签开始
        .replace(/</g, '&lt;')
        // 大于号转义，挡住标签结束
        .replace(/>/g, '&gt;')
        // 双引号转义，挡住属性注入
        .replace(/"/g, '&quot;')
        // 单引号转义（用实体而非 \' 才能在 HTML 里安全）
        .replace(/'/g, '&#39;');
}

// router：编程式导航；route：响应式路由对象（onMounted 里读 query.topicId）
// 跳首页 / 跳图谱都用 router 或新页签；这里两个都拿到，按场景选
const router = useRouter();
// 当前路由对象：进页时读 ?topicId 预选主题
const route = useRoute();

// ===== 状态 =====
// 所有主题：onMounted 时从 /api/topics 拉取；ref 替换整个数组即可触发视图重渲染
// 所有主题
// 顶部 chip 区渲染的数据源，空数组时模板显示"暂无主题"占位
const topics = ref([]);
// 已选主题
// 数组里存主题 id；长度 0 时发送按钮禁用（不许空主题提问）
const selectedTopicIds = ref([]);
// 检索模式（mix/local/global/hybrid/naive/exact/llm）；默认 mix 最全
// 检索模式（mix/local/global/hybrid/naive/exact/llm）
// 交给 el-radio-group 双向绑定，发请求时同时放进 query 与 body 透传给后端
const selectedMode = ref('mix');
// 生成参数（历史轮数 / 温度 / Top-K）：从 localStorage 读取，没有则用行业默认值
const chatParams = ref(loadChatParams());
// 消息流：[{ role:'user'|'assistant', text, time, qaId? }]
// 消息流
// 只追加不重排，所以模板里用索引当 key 是安全的
const messages = ref([]);
// 输入框内容：v-model 双向绑定，回车 / 点发送时读取并清空
const input = ref('');
// streaming=true 期间禁用输入与发送按钮，防止并发两条流互相覆盖
const streaming = ref(false);
// 流式生成中的临时文本：每收到一个 delta 帧整体替换 → Vue 异步批量更新 DOM
const streamingText = ref('');
// 证据子图数据：来自流的 evidence 帧；null 表示本次还没拿到
// 证据子图
// 右侧 EvidenceSubgraph 的 props.data，整体替换即可让子图重渲染
const evidence = ref(null);
// 最近一条 stream 的 qa_id（chat_stream meta 帧带回），用于"看 AI 走过的图"
// 没有拿到时为空，跳图谱时会省略 qaTraceId 参数
const lastQaId = ref(null);
// 当前管线阶段文字（来自后端 stage 帧）：回答慢时让用户看到"系统正在做什么"
const stageText = ref('');
// 已等待秒数：流式期间每秒 +1
const waitSec = ref(0);
// 计时器句柄：finally 里必须清掉
let waitTimer = null;
// 管道面板：7 步与后端阶段对齐；事件历史按 source 分成三条车道
const steps = ['理解问题', 'LightRAG 召回', '主题过滤', '去重合并', '重排', '生成回答', '保存结果'];
const stageKeys = ['preparing', 'graph_retrieval', 'filtering', 'merging', 'reranking', 'generating', 'persisting'];
const STAGE_INDEX = {
  preparing: 0, graph_retrieval: 1, recalling: 1, subpipeline: 1,
  filtering: 2, merging: 3, reranking: 4, building_prompt: 5, generating: 5, persisting: 6
};
const stepIdx = ref(0);
const stageEvents = ref([]);
// LightRAG 引擎忙闲（回答期间轮询，解释"为什么这一步慢"）
const lightragStatus = ref(null);
let lightragTimer = null;
// computed 派生：有消息即"已开始"（控制根节点布局类）；依赖缓存，messages 不变不重算
// 模板用 has-started 类切换"欢迎态 / 对话态"的布局
const started = computed(() => messages.value.length > 0);
// 消息列表容器的 DOM ref，用于滚到底部
// 模板 ref="msgBox" 绑定，scrollToBottom 靠它拿到元素改 scrollTop
const msgBox = ref(null);

// ===== 初始化 =====
// onMounted：组件挂载后执行（DOM 已就绪）；这里是拉主题 + 按 URL 预选主题
onMounted(async () => {
    // 拉主题失败也要让页面可用（只是没得选主题），所以只提示不抛错
    try {
        // 拉主题列表；失败会走 catch 弹错（后果：页面无法提问，需提示用户）
        const resp = await listTopics();
        // 后端字段是 topics；缺失时兜底空数组，chip 区显示"暂无主题"
        topics.value = resp.topics || [];
        // 默认勾选 URL ?topicId= 传的那个（如有多个用逗号分隔）
        const tParam = route.query.topicId;
        // 只有 URL 真的带了 topicId 才做预选
        if (tParam) {
            // 拆分 + 去空白 + 过滤空串；再做一次"主题真实存在"校验，防脏 URL
            const ids = String(tParam).split(',').map(x => x.trim()).filter(Boolean);
            // 只保留在主题列表里真实存在的 id，避免 chip 高亮一个不存在的主题
            const valid = ids.filter(id => topics.value.find(x => x.id === id));
            // 至少命中一个才写回，否则保持默认空选
            if (valid.length) selectedTopicIds.value = valid;
        }
    // 网络失败 / 后端异常都会进这里
    } catch (e) {
        // 网络失败/后端异常：弹错并保持空列表（用户会看到"暂无主题"）
        ElMessage.error('加载主题列表失败：' + e.message);
    }
});

// ===== 主题多选 =====
/**
 * onTopicToggle —— 勾选/取消一个主题（模板 el-check-tag 的 change 回调）。
 * 已在数组里就 splice 掉，否则 push 进去；原地修改数组同样能触发响应式更新，
 * 比 filter 重新赋值语义更直白，也避免无谓的全量 diff。
 * 关键路径：选中为空时发送按钮 / 输入框会被禁用，用户会以为页面坏了。
 */
function onTopicToggle(id) {
    // 先找该主题当前在已选数组里的位置，-1 表示还没选
    const i = selectedTopicIds.value.indexOf(id);
    // 已选 → 从数组里移除（splice 原地删，Vue 能追踪到这次变更）
    if (i >= 0) selectedTopicIds.value.splice(i, 1);
    // 未选 → 追加到末尾，chip 立刻变成选中态
    else selectedTopicIds.value.push(id);
}

// ===== 发送 =====
/**
 * onSend —— 主流程：POST /api/chat/stream，手工解析 SSE 流（每帧 "data: {json}"）。
 * 流程：校验 → 推 user 消息 → fetch 流式响应 → 逐行 JSON.parse 分帧处理
 *      （delta 累积 / evidence 更新子图 / meta 记 qaId / error 弹错 / stream_end 落消息）
 * 出错后果：网络中断走 catch 弹错；单行解析失败被吞（心跳等非 JSON 行属正常）。
 */
async function onSend() {
    // 取输入内容并去掉首尾空白：只有空格的问题不应发请求
    const q = input.value.trim();
    // 空问题或正在流式生成都直接返回（防重复提交）
    if (!q || streaming.value) return;
    // 没选主题就拦下：后端不知道在哪个主题里检索，问了也答不出来
    if (selectedTopicIds.value.length === 0) {
        // 提示用户先勾主题，而不是发一个注定失败的请求
        ElMessage.warning('请先勾选至少 1 个主题');
        // 拦下后直接结束，不改动任何状态
        return;
    }

    // 推一条 user 消息（reactive 数组 push 自动触发 v-for 重渲染）
    messages.value.push({
        // 标记这是用户消息，模板据此决定气泡配色与署名
        role: 'user',
        // 用户原问题的纯文本，模板插值会自动转义，不存在 XSS
        text: q,
        // 本地时间串，仅用于气泡上方的时间戳展示
        time: new Date().toLocaleTimeString(),
    });
    // 清空输入框（v-model 同步，模板即时反映）
    input.value = '';
    // 立刻进入流式态：输入框与发送按钮一起禁用，避免并发两条流互相覆盖
    streaming.value = true;
    // 清空上一次的流式文本，保证新回答从空白开始
    streamingText.value = '';
    // 清空上一次的证据子图，避免右侧还挂着上一问的图
    evidence.value = null;
    // 阶段文案与计时归零：stage 帧到达后会被覆盖
    stageText.value = '正在理解问题';
    // 等待秒数清零，让新一轮从 0 开始计时
    waitSec.value = 0;
    // 清掉上一轮遗留的计时器，否则连续提问会叠加多个 setInterval 让秒数飞速跳
    if (waitTimer) clearInterval(waitTimer);
    // 每 1 秒把等待秒数加一，给用户"系统还在跑"的反馈
    waitTimer = setInterval(() => { waitSec.value++; }, 1000);
    // 管道面板归零：上一轮的阶段历史与引擎状态不能串到这一轮
    stageEvents.value = [];
    stepIdx.value = 0;
    lightragStatus.value = null;
    // 每 3 秒探一次 LightRAG 引擎忙闲（抽取与问答并发时能解释"为什么慢"）
    if (lightragTimer) clearInterval(lightragTimer);
    const pollLightrag = async () => {
      try {
        const r = await fetch('/api/pipeline/lightrag').then(x => x.json());
        lightragStatus.value = (r && r.upstream) || null;
      } catch (_) {
        lightragStatus.value = { error: 'unreachable' };
      }
    };
    pollLightrag();
    lightragTimer = setInterval(pollLightrag, 3000);
    // 等 DOM 渲染出新消息后滚到底部，让用户看到自己刚发的问题
    await scrollToBottom();

    // 请求 + 读流的全过程都可能抛错（断网、流中断），统一由外面的 catch 兜底
    try {
        // ：调 /api/chat/stream POST，body={query, mode, topicIds}；后端已支持 topicIds 多选
        // Accept: text/event-stream 告诉服务端要 SSE 流式响应（后端 produces 也声明了 SSE）
        const url = `/api/chat/stream?topicIds=${selectedTopicIds.value.join(',')}` +
            // 第二段拼检索模式；encodeURIComponent 防止模式值里的特殊字符破坏 query
            `&mode=${encodeURIComponent(selectedMode.value)}`;
        // 发 POST：主题列表同时放 query（路由层用）与 body（业务层用），两处后端都能读
        const resp = await fetch(url, {
            // 用 POST 因为问题可能很长，放 body 比塞 query 安全
            method: 'POST',
            // Content-Type 说明 body 是 JSON；Accept 声明客户端能接流式响应
            headers: { 'Content-Type': 'application/json', 'Accept': 'text/event-stream' },
            // 请求体：问题 / 模式 / 主题列表
            body: JSON.stringify({
                // 用户原始问题文本
                query: q,
                // 检索模式（mix / local / global …），与 query 参数保持一致
                mode: selectedMode.value,
                // 多选主题数组，后端据此做跨主题检索
                topicIds: selectedTopicIds.value,
                // 用户可调的生成参数：展开后就是 historyTurns / temperature / topK 三个字段
                ...chatParams.value,
            // JSON.stringify 的入参对象到此结束，序列化后作为请求体发出
            }),
        });
        // resp.body 是 ReadableStream；getReader() 拿异步迭代器逐块读字节
        const reader = resp.body.getReader();
        // TextDecoder 流式解码：一块字节可能截断 UTF-8 多字节字符，stream:true 会缓存半字符
        const decoder = new TextDecoder();
        // buf：尚未凑齐一行的残余字节（跨 chunk 拼接）
        let buf = '';
        // acc：AI 回答全文累积器（delta 帧不断追加）
        let acc = '';

        // 持续读流直到 done；每块可能含 0~N 行 SSE
        while (true) {
            // 读一块字节；value 是 Uint8Array，done=true 表示服务端已结束
            const { value, done } = await reader.read();
            // 流结束就跳出外层循环，不再等待新数据
            if (done) break;
            // 字节流式解码成字符串追加到缓冲区（多字节字符跨块时会暂存半个，不会乱码）
            buf += decoder.decode(value, { stream: true });
            // 后端返回的是 SSE（produces=text/event-stream），按 \n 切行
            let nl;
            // indexOf 返回 -1 说明剩下的还是半行，留到下一次读块再拼
            while ((nl = buf.indexOf('\n')) !== -1) {
                // 切出这一行并去首尾空白（Windows 换行会残留 \r）
                const raw = buf.slice(0, nl).trim();
                // 缓冲区前移，把已经消费掉的行去掉
                buf = buf.slice(nl + 1);
                // 空行（SSE 帧分隔符 / 心跳）直接跳过，不当作帧
                if (!raw) continue;
                // SSE 还可能有 event: / id: / retry: / 注释行，本协议只用 data:
                // 不剥掉 "data:" 前缀会导致 JSON.parse 全部失败，表现为"页面什么都不出来"
                if (!raw.startsWith('data:')) continue;
                // 去掉 "data:" 这 5 个字符并 trim，得到纯 JSON 文本
                const line = raw.slice(5).trim();
                // 空 data 帧（心跳）没有解析价值
                if (!line) continue;
                // 单行解析失败不该影响后续帧，所以每行单独 try
                try {
                    // 把一行文本解析成帧对象，obj.type 决定走哪个分支
                    const obj = JSON.parse(line);
                    // 后端返的帧字段是 delta.delta（或不同模式兼容 delta.text）
                    if (obj.type === 'delta') {
                        // 本轮增量文本：兼容字段名 delta 与 text 两种写法，缺失时给空串
                        const piece = obj.delta || obj.text || '';
                        // 只有真拿到内容才更新界面，空增量帧直接忽略
                        if (piece) {
                            // 累积到全文里，流结束后整段写进正式消息
                            acc += piece;
                            // ref 赋值触发响应式更新；await nextTick 等 DOM 更新后再滚动
                            streamingText.value = acc;
                            // 每次增量后都贴底滚动，用户能一直看到最新生成的字
                            await scrollToBottom();
                        }
                    // 引用帧：本次不展示到消息体，仅保留分支说明协议里有这一帧
                    } else if (obj.type === 'references' && obj.references) {
                        // references 不展示到消息体，但可缓存备用
                    // 阶段帧：后端真实管线进度（召回/过滤/合并/重排/生成）
                    } else if (obj.type === 'stage') {
                        // 拼成"主题过滤 · 40 → 6"这种可读文案，显示在流式气泡顶部
                        stageText.value = (obj.label || obj.stage || '处理中') +
                            (obj.note ? ' · ' + obj.note : '');
                        // 同步进面板：source 决定落在哪条车道，note 显示计数
                        stageEvents.value.push({
                            stage: obj.stage,
                            label: obj.label || obj.stage,
                            note: obj.note || '',
                            source: obj.source || 'java',
                            at: Date.now()
                        });
                        // 已知阶段就推进总进度条；未知阶段不影响面板正确性
                        if (Object.prototype.hasOwnProperty.call(STAGE_INDEX, obj.stage)) {
                            stepIdx.value = STAGE_INDEX[obj.stage];
                        }
                    // 证据帧：右侧子图的数据来源
                    } else if (obj.type === 'evidence' && obj.evidence) {
                        // 证据子图：整体替换 evidence ref → 右侧组件响应式重渲染
                        evidence.value = obj.evidence;
                    // 元信息帧：带 conversationId / qaId 等，不直接展示
                    } else if (obj.type === 'meta') {
                        // 首帧：拿 conversationId / qaId 等元信息（不展示）
                        // ：qaId 用来跳 GraphView 渲染"AI 走过的图"
                        if (obj.qaId) lastQaId.value = obj.qaId;
                    // 错误帧：后端已按错误码组织好提示文案与兜底回答
                    } else if (obj.type === 'error') {
                        // 友好展示：服务端按 GraphQaErrorCode 渲染时已带 message/fallback
                        const fb = obj.fallback || '';
                        // 取提示文案：优先 message，其次 error 字段，最后给 unknown 兜底
                        const tip = obj.message || obj.error || 'unknown';
                        // 普通用户：用 message；管理员登录态：再附 adminHint
                        const showAdmin = (obj.audience === 'admin') || (obj.audience === 'both');
                        // dangerouslyUseHTMLString：内容必须先 escapeHtml，否则 XSS
                        ElMessage({
                            // 红色错误样式
                            type: 'error',
                            // 允许 HTML 才能做多行排版，但所有插值都已转义
                            dangerouslyUseHTMLString: true,
                            // 主提示 + 可选兜底说明 + 管理员附加信息，三段都做了转义
                            message: `<div><b>${escapeHtml(tip)}</b>${fb ? `<div style="margin-top:6px;color:#aaa">${escapeHtml(fb)}</div>` : ''}${showAdmin && obj.adminHint ? `<div style="margin-top:6px;color:#7f7;font-size:12px">[admin] ${escapeHtml(obj.adminHint)}</div>` : ''}</div>`
                        });
                        // 后端给了兜底回答就顺手显示出来，用户不至于只看到报错
                        if (fb) {
                            // 把兜底文直接塞给当前消息气泡（用户立刻看到，不用复制粘贴）
                            streamingText.value = fb;
                        }
                    // 结束帧：把累积的全文落成一条正式 AI 消息
                    } else if (obj.type === 'stream_end') {
                        // 落 AI 消息；附带"看 AI 走过的图"小按钮
                        const aiMsg = {
                            // 标记为 AI 消息，模板据此决定气泡样式
                            role: 'assistant',
                            // 累积的完整回答
                            text: acc,
                            // 本地时间戳，展示在气泡上方
                            time: new Date().toLocaleTimeString(),
                            // 先带上目前拿到的 qaId，拿不到后面会再补一次
                            qaId: lastQaId.value,
                        // aiMsg 对象到此结束，消息字段已齐全
                        };
                        // push 进消息数组，v-for 立刻渲染出正式气泡
                        messages.value.push(aiMsg);
                        // ：流结束后查"最新一条 qa_trace"作为"AI 走过的图"回填
                        //   因为 chat 流式不直接返 qaId（要等 ChatController 持久化完）
                        // 回填失败不影响回答展示，单独 try 兜住
                        try {
                            // 用第一个选中主题去查 trace 列表（qa_trace 按主题归档）
                            const primaryTopic = selectedTopicIds.value[0];
                            // 有主题才查，没主题就跳过回填
                            if (primaryTopic) {
                                // limit=1 只要最新一条，刚好对应当前这次回答
                                const r = await fetch('/api/qa/trace/list?topicId=' +
                                    // 第二段拼主题 id 与条数限制，取最新一条 trace
                                    encodeURIComponent(primaryTopic) + '&limit=1');
                                // HTTP 成功才解析，失败就保持原 qaId
                                if (r.ok) {
                                    // 解析 trace 列表
                                    const j = await r.json();
                                    // 取第一条（最新）记录
                                    const last = (j.items || [])[0];
                                    // 有记录且有 id 才回填
                                    if (last && last.id) {
                                        // 就地回填 qaId：messages 里的对象是响应式代理，改属性即可更新视图
                                        aiMsg.qaId = last.id;
                                        // 同步记到全局，后续跳图谱也用它
                                        lastQaId.value = last.id;
                                    }
                                }
                            }
                        // 回填失败（接口 500 / 断网）只影响"看 AI 走过的图"按钮，回答照常显示
                        } catch (_) {
                            // 故意吞掉异常：回填属于锦上添花，不能影响已经流完的回答
                        }
                    }
                // 非 JSON 行（心跳）或字段异常：整行丢弃，继续处理下一帧
                } catch (e) {
                    // 忽略非 JSON 行（heartbeat 之类）；QueryViewChat 拿不到完整 err，吞掉
                }
            }
        }
    // 网络中断 / resp.body 不存在等致命错误：弹错提示，避免用户干等
    } catch (e) {
        // 兼容 ApiException 风格（err.code / audience / adminHint）
        const tip = (e && e.message) || '请求失败';
        // 只有管理员视角才展示 adminHint，普通用户不该看到内部信息
        const admin = e && e.adminHint && (e.audience === 'admin' || e.audience === 'both');
        // 统一用带 HTML 的红色错误提示（内容已转义）
        ElMessage({
            // 错误级别样式
            type: 'error',
            // 允许 HTML 排版，但插值都经过 escapeHtml
            dangerouslyUseHTMLString: true,
            // 主提示 + 可选的管理员附加信息
            message: `<div><b>${escapeHtml(tip)}</b>${admin ? `<div style="margin-top:6px;color:#7f7;font-size:12px">[admin] ${escapeHtml(e.adminHint)}</div>` : ''}</div>`
        });
    // finally 一定执行，用来收尾流式状态
    } finally {
        // 停掉等待计时器（否则页面切走后仍每秒 +1）
        if (waitTimer) { clearInterval(waitTimer); waitTimer = null; }
        // 停掉 LightRAG 引擎探活
        if (lightragTimer) { clearInterval(lightragTimer); lightragTimer = null; }
        // 无论成败都要复位流式状态；否则输入框永久禁用
        streaming.value = false;
        // 清掉临时气泡文本与阶段文案，正式消息已经在 stream_end 里落过了
        streamingText.value = '';
        // 阶段文案置空，避免下一次提问前还挂着上一轮的"正在生成"
        stageText.value = '';
        // 再滚一次底部，保证最后一段内容可见
        await scrollToBottom();
    }
}

/**
 * scrollToBottom —— 滚动消息区到底部。
 * 必须 nextTick：DOM 更新是异步批量的，不等一轮更新 scrollTop 会量到旧高度。
 */
async function scrollToBottom() {
    // 等 Vue 把本轮的 DOM 更新 flush 完，量到的 scrollHeight 才是最新高度
    await nextTick();
    // 容器可能还没挂载（首屏 / 组件销毁中），有元素才滚
    if (msgBox.value) msgBox.value.scrollTop = msgBox.value.scrollHeight;
}

// ===== UI 操作 =====
/**
 * newChat —— 清空当前对话。
 * 流式生成中禁止清空（否则 reader 循环还在写 streamingText，状态会错乱）。
 * 只清本地状态，不动后端会话记录。
 */
function newChat() {
    // 生成中拒绝清空，避免 reader 还在写 while 界面已被清空
    if (streaming.value) {
        // 明确告诉用户为什么点不动
        ElMessage.warning('生成中，无法新建');
        // 直接返回，保留现有消息
        return;
    }
    // 清空消息列表，页面回到"未开始"的欢迎布局
    messages.value = [];
    // 右侧证据子图也一起清掉，避免残留上一轮问答的图
    evidence.value = null;
}
/**
 * goHome —— 顶部"‹ 首页"按钮：原地回应用首页。
 * 用 router.push 走前端路由，不会整页刷新。
 */
function goHome() { router.push('/'); }
/**
 * goGraph —— 带上当前主题 + 最近 qaTraceId 打开图谱页（新页签）。
 * qaTraceId 让 GraphView 能画出"AI 这次走过的路径"；没拿到就只画主题总图。
 */
function goGraph() {
    // 当前主题 + 当前 trace 一起带过去
    const t = selectedTopicIds.value[0];
    // 一个主题都没选时，图谱页拿不到过滤条件，退化为回首页
    if (!t) { router.push('/'); return; }
    // URLSearchParams 自动做编码，主题 id 含特殊字符也安全
    const params = new URLSearchParams({ topicId: t });
    // 有 qaTraceId 才追加，参数存在与否决定图谱是否高亮问答路径
    if (lastQaId.value) params.set('qaTraceId', lastQaId.value);
    // 新页签打开图谱页，聊天页保留在左边随时继续问
    openTab('/graph?' + params.toString());
}
/**
 * openGraphForTrace —— 把某条 AI 消息的 qaId 透传给 GraphView，渲染那次问答的路径图。
 * 与 goGraph 的区别：这里带的是"这条消息"的 trace，而不是最近一次的。
 */
function openGraphForTrace(qaId) {
    // 图谱页仍需要主题做过滤，所以先取第一个已选主题
    const t = selectedTopicIds.value[0];
    // 没有主题就提示用户先勾选，而不是打开一张无过滤的图
    if (!t) {
        // 明确告知缺什么，用户知道先回去勾主题
        ElMessage.warning('请先勾选主题');
        // 提示后结束，不做跳转
        return;
    }
    // topicId 必带；qaTraceId 缺失时给空串，图谱页会走"只画总图"分支
    const params = new URLSearchParams({ topicId: t, qaTraceId: qaId || '' });
    // 新页签打开图谱，方便和聊天页对照着看
    openTab('/graph?' + params.toString());
}
/**
 * openTab —— hash 路由新开页签的统一封装。
 * hash 模式下直接拼 '#'+path，刷新/直开都不会 404（服务端不需要为每个路由配置）。
 * 出错后果：域名写死会导致换部署环境后所有跳转失效，所以用 location 现拼。
 */
function openTab(path) {
    // origin + pathname 保留当前部署前缀，再拼 hash 路由，最后新页签打开
    window.open(window.location.origin + window.location.pathname + '#' + path, '_blank');
}
</script>

<style scoped>
.qc-root {
    display: flex;
    flex-direction: column;
    height: 100%;
    background: linear-gradient(180deg, #f5f7fa 0%, #ebeef5 100%);
}
.qc-header {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 12px 24px;
    background: #fff;
    border-bottom: 1px solid #e2e8f0;
}
.qc-header h2 {
    margin: 0;
    font-size: 18px;
    color: #1e293b;
}
.qc-spacer { flex: 1; }

.qc-body {
    display: grid;
    grid-template-columns: minmax(0, 1.6fr) minmax(0, 1fr);
    gap: 16px;
    flex: 1;
    padding: 16px;
    overflow: hidden;
}

.qc-main {
    display: flex;
    flex-direction: column;
    background: #fff;
    border-radius: 8px;
    box-shadow: 0 2px 8px rgba(0,0,0,0.04);
    overflow: hidden;
}

.qc-topic-bar {
    padding: 12px 16px;
    border-bottom: 1px solid #f1f5f9;
    background: #fafbfc;
}
.qc-mode-bar {
    padding: 10px 16px;
    border-bottom: 1px solid #f1f5f9;
    background: #fafbfc;
}
.qc-label {
    display: block;
    font-size: 12px;
    color: #64748b;
    margin-bottom: 8px;
}
.qc-chips {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
}
.qc-chip { margin: 0; }

.qc-messages {
    flex: 1;
    overflow-y: auto;
    padding: 16px 20px;
    background: #fafbfc;
}
.qc-msg {
    margin-bottom: 14px;
    padding: 10px 14px;
    border-radius: 8px;
    background: #fff;
    box-shadow: 0 1px 3px rgba(0,0,0,0.04);
}
.qc-msg.user { background: #eff6ff; border-left: 3px solid #3b82f6; }
.qc-msg.assistant { background: #fff; border-left: 3px solid #6366f1; }
.qc-msg.streaming { background: #f0fdf4; }
.qc-msg-meta {
    font-size: 11px;
    color: #94a3b8;
    margin-bottom: 4px;
}
.qc-msg-body {
    font-size: 14px;
    line-height: 1.7;
    color: #1e293b;
    white-space: pre-wrap;
    word-break: break-word;
}
.cursor { display: inline-block; animation: blink 1s infinite; color: #6366f1; }
@keyframes blink { 50% { opacity: 0; } }

/* 等待秒数：小号等宽数字，弱化但可见 */
.qc-wait { font-variant-numeric: tabular-nums; color: #ffd257; }
/* 还没有任何 token 时的三点动画：让"正在检索"有生命感 */
.qc-dots { display: inline-flex; gap: 4px; margin-right: 6px; vertical-align: middle; }
.qc-dots i {
    width: 6px; height: 6px; border-radius: 50%;
    background: #6366f1; opacity: .35;
    animation: qcDot 1.2s infinite ease-in-out;
}
.qc-dots i:nth-child(2) { animation-delay: .15s; }
.qc-dots i:nth-child(3) { animation-delay: .3s; }
@keyframes qcDot {
    0%, 80%, 100% { opacity: .25; transform: translateY(0); }
    40% { opacity: 1; transform: translateY(-3px); }
}

.qc-msg-actions {
    margin-top: 6px;
    display: flex;
    gap: 8px;
}
.qc-input {
    display: flex;
    gap: 8px;
    padding: 12px 16px;
    border-top: 1px solid #f1f5f9;
    background: #fff;
    align-items: flex-end;
}
.qc-input .el-textarea { flex: 1; }
.qc-hint {
    margin: 0;
    padding: 6px 16px 12px;
    color: #f59e0b;
    font-size: 12px;
    background: #fffbeb;
}

.qc-side {
    background: #fff;
    border-radius: 8px;
    box-shadow: 0 2px 8px rgba(0,0,0,0.04);
    /* 上下两段：管道面板（自适应高度）+ 子图（占满剩余） */
    padding: 12px;
    display: flex;
    flex-direction: column;
    gap: 10px;
    /* 整栏不滚动：滚动交给子图区，管道面板永远钉在顶部可见 */
    overflow: hidden;
}
/* 管道面板：不参与剩余高度分配，高度由自身内容决定（可折叠） */
.qc-side :deep(.pp) { flex: 0 0 auto; margin: 0; }
/* 子图区：吃掉剩余高度，内容超出时内部滚动 */
.qc-evidence {
    flex: 1 1 auto;
    min-height: 0;
    display: flex;
    flex-direction: column;
    overflow: auto;
}
.qc-evidence h4 {
    margin: 0 0 8px;
    font-size: 14px;
    color: #1e293b;
}
</style>
