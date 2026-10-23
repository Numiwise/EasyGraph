<!--
  QueryViewChat.vue —— 双栏问答页
  ----------------------------------------------------------------------------
  路由：/query/chat?topicId=xxx&subTopicId=yyy

  与 QueryView 的区别：
    1) 双栏布局：左消息流（ChatPane）+ 右侧证据子图（EvidenceSubgraph）
    2) 主题多选 chip：单/多主题提问
    3) 调用链：/api/chat/stream?topicIds=... （后端 → Python LLM 服务 → langgraph 工作流）

  消息渲染统一走 ChatPane：微信式左右气泡 + markdown/公式渲染 + 打字机动画，
  与 QueryView 保持同一套观感（不再各写一套气泡样式）。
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

        <!-- mode 选择器：5 mode + llm/exact/bypass -->
        <section class="qc-mode-bar">
          <label class="qc-label">检索模式（透传到 LightRAG）</label>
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

        <!-- 消息流 + 输入框：与 QueryView 同一个组件，保证气泡/markdown/动画一致 -->
        <ChatPane ref="chatPaneRef"
                  v-model="input"
                  :messages="messages"
                  :loading="streaming"
                  :placeholder="sendDisabled ? '请先勾选至少 1 个主题' : '输入问题，回车发送（Shift+Enter 换行）'"
                  @send="onSend"
                  @trace="openGraphForTrace"
                  @chat-over="onChatOver"
                  @chat-move="onChatMove"
                  @chat-leave="onChatLeave" />
      </main>

      <!-- 右侧：处理进度（仅生成期间显示）+ 证据子图 -->
      <aside class="qc-side">
        <!-- 处理进度：宽度与下方子图一致，答完自动隐藏 -->
        <ProgressSteps :steps="steps" :stage-keys="stageKeys" :active="stepIdx"
                       :show="streaming"
                       :events="stageEvents" :elapsed="waitSec"
                       :loading="streaming" :lightrag="lightragStatus" />
        <section class="qc-evidence">
          <h4>证据子图（本次回答）</h4>
          <!-- evidence 来自流的 evidence 帧；为 null 时组件显示空态 -->
          <EvidenceSubgraph :data="evidence" :empty="!evidence" />
        </section>
      </aside>
    </div>

    <!-- 引用悬浮气泡：鼠标停在 [1][2] 上时显示对应 chunk 原文 -->
    <CiteHoverBubble
      :visible="hover.visible"
      :x="hover.x" :y="hover.y"
      :title="hover.title" :content="hover.content"
      @enter="onBubbleEnter" @move="onBubbleMove" @leave="onBubbleLeave" />
  </div>
</template>

<script setup>
// ===== 导入区 =====
// 组合式 API：ref 响应式基本类型/数组，reactive 对象，computed 派生状态，nextTick 等 DOM 更新
import { ref, reactive, computed, onMounted, onBeforeUnmount, nextTick } from 'vue';
// useRouter 用于编程式跳转，useRoute 读取当前 URL query
import { useRouter, useRoute } from 'vue-router';
// 全局消息提示：错误帧 / 校验失败都用它弹，避免用原生 alert 打断流式体验
import { ElMessage } from 'element-plus';
// 主题 API：listTopics 拉主题列表
import { listTopics } from '../../composables/useTopics.js';
// 证据子图组件：接收 evidence 对象，内部自行渲染节点/关系
import EvidenceSubgraph from '../../components/graph/EvidenceSubgraph.vue';
// 管道面板：总管道 + LightRAG + AI 子管道进度（紧凑可折叠）
import ProgressSteps from '../../components/chat/ProgressSteps.vue';
// 生成参数面板：历史轮数 / 温度 / Top-K
import ChatSettings from '../../components/chat/ChatSettings.vue';
// 聊天面板：微信式左右气泡 + markdown/公式渲染 + 打字机动画（与 QueryView 共用）
import ChatPane from '../../components/chat/ChatPane.vue';
// 引用悬浮气泡：hover [n] 时展示来源文件与 chunk 原文
import CiteHoverBubble from '../../components/chat/CiteHoverBubble.vue';
// markdown 渲染：把模型输出转成 HTML（含 [n] 引用角标与 KaTeX 公式）
import { mdToHtml } from '../../utils/markdown.js';
// 参数的默认值与持久化：两个问答页共用同一套约定
import { loadChatParams } from '../../composables/useChatParams.js';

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
const router = useRouter();
// 当前路由对象：进页时读 ?topicId 预选主题
const route = useRoute();

// ===== 状态 =====
// 所有主题：onMounted 时从 /api/topics 拉取
const topics = ref([]);
// 已选主题 id；长度 0 时发送按钮禁用（不许空主题提问）
const selectedTopicIds = ref([]);
// 检索模式（mix/local/global/hybrid/naive/exact/llm）；默认 mix 最全
const selectedMode = ref('mix');
// 生成参数（历史轮数 / 温度 / Top-K）：从 localStorage 读取，没有则用行业默认值
const chatParams = ref(loadChatParams());
// 消息流：[{ role:'user'|'ai', text, html, streaming, time, qaId? }]
// ChatPane 只认 role 为 'ai' / 'user' 两种
const messages = ref([]);
// 输入框内容：v-model 绑到 ChatPane
const input = ref('');
// streaming=true 期间禁用输入与发送按钮，防止并发两条流互相覆盖
const streaming = ref(false);
// 证据子图数据：来自流的 evidence 帧；null 表示本次还没拿到
const evidence = ref(null);
// 引用列表：references 帧内容，hover [n] 时按序号取原文
const lastRefs = ref([]);
// 最近一条 stream 的 conversationId（meta 帧带回）
const lastConvId = ref(null);
// 最近一条 stream 的 qa_id，用于"看 AI 走过的图"
const lastQaId = ref(null);
// 已等待秒数：流式期间每秒 +1
const waitSec = ref(0);
// 计时器句柄：finally 里必须清掉
let waitTimer = null;
// 处理进度：6 步用户语言，最后一步"回答展示"随流式输出完成
const steps = ['理解问题', '查找资料', '筛选内容', '整理要点', '挑选依据', '回答展示'];
const stageKeys = ['preparing', 'graph_retrieval', 'filtering', 'merging', 'reranking', 'generating'];
const STAGE_INDEX = {
  preparing: 0, graph_retrieval: 1, recalling: 1, subpipeline: 1, bm25: 1,
  filtering: 2, merging: 3, reranking: 4, building_prompt: 5, generating: 5, persisting: 5
};
const stepIdx = ref(0);
const stageEvents = ref([]);
// LightRAG 引擎忙闲（回答期间轮询，解释"为什么这一步慢"）
const lightragStatus = ref(null);
let lightragTimer = null;
// ChatPane 实例：用来贴底滚动
const chatPaneRef = ref(null);
// 有消息即"已开始"，控制根节点布局类
const started = computed(() => messages.value.length > 0);
// 没选主题时禁止发送（模板里用文案与禁用态提示）
const sendDisabled = computed(() => selectedTopicIds.value.length === 0);

// 引用悬浮气泡状态：visible/x/y/title/content + 当前引用号（用于防抖）
const hover = reactive({ visible: false, ref: '', x: 0, y: 0, title: '', content: '' });
// 延迟隐藏气泡的定时器
let _hoverTimer = null;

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

// 组件销毁时清掉所有定时器，避免回调去改已卸载组件的状态
onBeforeUnmount(() => {
    // 等待秒数计时器
    if (waitTimer) { clearInterval(waitTimer); waitTimer = null; }
    // LightRAG 探活轮询
    if (lightragTimer) { clearInterval(lightragTimer); lightragTimer = null; }
    // 气泡延迟隐藏
    if (_hoverTimer) { clearTimeout(_hoverTimer); _hoverTimer = null; }
});

// ===== 主题多选 =====
/**
 * onTopicToggle —— 勾选/取消一个主题（模板 el-check-tag 的 change 回调）。
 * 已在数组里就 splice 掉，否则 push 进去。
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
 * 流程：校验 → 推 user 消息 + AI 占位气泡 → fetch 流式响应 → 逐行解析
 *      （delta 累积成 markdown / evidence 更新子图 / meta 记 id / error 弹错 / stream_end 收尾）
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

    // 推一条 user 消息（ChatPane 按 role='user' 靠右显示）
    messages.value.push({
        // 用户消息靠右
        role: 'user',
        // 纯文本，ChatPane 内部会转义
        text: q,
        // 本地时间串，仅用于气泡上方的时间戳展示
        time: new Date().toLocaleTimeString(),
    });
    // 立刻推一条 AI 占位气泡：有它才能显示"正在检索资料"的三点动画
    const aiMsg = reactive({
        // AI 消息靠左
        role: 'ai',
        // 累积的纯文本（落库/回看用）
        text: '',
        // 累积的 HTML（v-html 渲染）
        html: '',
        // 流式标记：首个 delta 到达才置 true。
        // 置 true 之前 ChatPane 会显示"正在检索资料"，与召回阶段的真实状态一致
        streaming: false,
        // 本地时间串
        time: new Date().toLocaleTimeString(),
        // qaId 流结束后回填
        qaId: null,
        // 本轮检索模式：气泡下方展示模式标签
        mode: selectedMode.value,
    });
    // 推进消息数组，ChatPane 立刻渲染出等待动画
    messages.value.push(aiMsg);
    // 清空输入框（v-model 同步）
    input.value = '';
    // 进入流式态：输入框与发送按钮一起禁用，避免并发两条流互相覆盖
    streaming.value = true;
    // 清空上一次的证据子图与引用，避免右侧还挂着上一问的图
    evidence.value = null;
    lastRefs.value = [];
    lastQaId.value = null;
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
    await scrollToBottom(true);

    // 请求 + 读流的全过程都可能抛错（断网、流中断），统一由外面的 catch 兜底
    try {
        // 调 /api/chat/stream：主题列表同时放 query（路由层用）与 body（业务层用）
        const url = `/api/chat/stream?topicIds=${selectedTopicIds.value.join(',')}` +
            // 第二段拼检索模式；encodeURIComponent 防止模式值里的特殊字符破坏 query
            `&mode=${encodeURIComponent(selectedMode.value)}`;
        // 发 POST：问题可能很长，放 body 比塞 query 安全
        const resp = await fetch(url, {
            // 用 POST 因为请求体里有问题与参数
            method: 'POST',
            // Accept: text/event-stream 告诉服务端要 SSE 流式响应
            headers: { 'Content-Type': 'application/json', 'Accept': 'text/event-stream' },
            // 请求体：问题 / 模式 / 主题列表 / 用户可调的生成参数
            body: JSON.stringify({
                // 用户原始问题文本
                query: q,
                // 检索模式，与 query 参数保持一致
                mode: selectedMode.value,
                // 多选主题数组，后端据此做跨主题检索
                topicIds: selectedTopicIds.value,
                // 会话 id：拿到过就带上，后端才会把这一轮追加到同一会话里，
                // 不带的话每问一句都新建会话，historyTurns 永远拿不到历史
                ...(lastConvId.value ? { conversationId: lastConvId.value } : {}),
                // historyTurns / temperature / topK 三个字段
                ...chatParams.value,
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
                    // 增量帧：模型边生成边吐的正文片段
                    if (obj.type === 'delta') {
                        // 兼容 delta / text 两种字段名
                        const piece = obj.delta || obj.text || '';
                        // 只有真拿到内容才更新界面，空增量帧直接忽略
                        if (piece) {
                            // 累积全文
                            acc += piece;
                            // 首个增量到了：切到"生成中"，气泡末尾开始闪光标
                            aiMsg.streaming = true;
                            // 纯文本留档
                            aiMsg.text = acc;
                            // 每帧重新渲染 markdown（含公式与 [n] 角标），实现"边写边排版"
                            aiMsg.html = mdToHtml(acc);
                            // 贴底滚动，用户能一直看到最新生成的字
                            await scrollToBottom();
                        }
                    // 引用帧：本次不展示到消息体，但 hover [n] 时要靠它取原文
                    } else if (obj.type === 'references' && obj.references) {
                        // 整体替换引用列表，序号即 [n] 里的 n-1
                        lastRefs.value = obj.references;
                    // 阶段帧：后端真实管线进度（召回/过滤/合并/重排/生成）
                    } else if (obj.type === 'stage') {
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
                        // 整体替换 evidence ref → 右侧组件响应式重渲染
                        evidence.value = obj.evidence;
                    // 元信息帧：带 conversationId / qaId 等，不直接展示
                    } else if (obj.type === 'meta') {
                        // 会话 id：下一轮追问复用同一个会话
                        if (obj.conversationId) lastConvId.value = obj.conversationId;
                        // qaId 用来跳 GraphView 渲染"AI 走过的图"
                        if (obj.qaId) lastQaId.value = obj.qaId;
                    // 错误帧：后端已按错误码组织好提示文案
                    } else if (obj.type === 'error') {
                        // 兜底回答正文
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
                            // 用 markdown 渲染兜底文，保持与正常回答一致的观感
                            acc = fb;
                            aiMsg.text = fb;
                            aiMsg.html = mdToHtml(fb);
                        }
                    // 结束帧：收尾这条 AI 消息
                    } else if (obj.type === 'stream_end') {
                        // 关掉光标
                        aiMsg.streaming = false;
                        // 最终再渲染一次，保证最后一段也排版正确
                        aiMsg.html = mdToHtml(acc || aiMsg.text || '');
                        // 流结束但没有任何内容：给一句诚实提示，避免空气泡
                        if (!aiMsg.html) {
                            // 明确告诉用户"这次没拿到内容"，而不是留白
                            aiMsg.html = mdToHtml('（本次没有返回内容，请重试或换个问法）');
                        }
                        // 回填 qaId：chat 流式不直接返 qaId（要等 Java 持久化完）
                        try {
                            // 用第一个选中主题去查 trace 列表（qa_trace 按主题归档）
                            const primaryTopic = selectedTopicIds.value[0];
                            // 有主题才查，没主题就跳过回填
                            if (primaryTopic) {
                                // limit=1 只要最新一条，刚好对应当前这次回答
                                const r = await fetch('/api/qa/trace/list?topicId=' +
                                    encodeURIComponent(primaryTopic) + '&limit=1');
                                // HTTP 成功才解析，失败就保持原 qaId
                                if (r.ok) {
                                    // 解析 trace 列表
                                    const j = await r.json();
                                    // 取第一条（最新）记录
                                    const last = (j.items || [])[0];
                                    // 有记录且有 id 才回填
                                    if (last && last.id) {
                                        // 回填到消息上，ChatPane 立刻出现"看 AI 走过的图"按钮
                                        aiMsg.qaId = last.id;
                                        // 同步记到全局，跳图谱也用它
                                        lastQaId.value = last.id;
                                    }
                                }
                            }
                        // 回填失败只影响那个小按钮，回答照常显示
                        } catch (_) {
                            // 故意吞掉异常：回填属于锦上添花
                        }
                    }
                // 非 JSON 行（心跳）或字段异常：整行丢弃，继续处理下一帧
                } catch (e) {
                    // 忽略非 JSON 行（heartbeat 之类）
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
        // AI 气泡的流式标记也要关掉，光标本轮结束
        aiMsg.streaming = false;
        // 没拿到任何内容时给一句提示，避免留下空气泡
        if (!aiMsg.html) aiMsg.html = mdToHtml('（本次没有返回内容，请重试或换个问法）');
        // 再滚一次底部，保证最后一段内容可见
        await scrollToBottom();
    }
}

/**
 * scrollToBottom —— 滚动消息区到底部。
 * ChatPane 内部自己维护滚动容器，这里直接调它暴露的方法。
 */
async function scrollToBottom(force) {
    // 等 Vue 把本轮的 DOM 更新 flush 完，量到的 scrollHeight 才是最新高度
    await nextTick();
    // ChatPane 可能还没挂载（首屏），有实例才滚
    if (chatPaneRef.value) chatPaneRef.value.scrollToBottom(!!force);
}

// ===== 引用悬浮气泡 =====
// 延迟隐藏气泡（用户从引用号滑到气泡的窗口期）
function scheduleHoverHide(delay) {
    // 已经有待执行的隐藏任务就先取消，避免多次移动叠加出多个定时器
    if (_hoverTimer) clearTimeout(_hoverTimer);
    // 默认 450ms，给用户把鼠标移进气泡的时间
    _hoverTimer = setTimeout(() => { hover.visible = false; _hoverTimer = null; }, delay != null ? delay : 450);
}
// 取消"延迟隐藏"（鼠标还在引用号/气泡上时调用）
function cancelHoverHide() {
    // 有定时器就清掉并置空
    if (_hoverTimer) { clearTimeout(_hoverTimer); _hoverTimer = null; }
}
// 鼠标进入"引用号"时显示气泡
function onChatOver(ev) {
    // 事件冒泡到聊天容器时，ev.target 是最内层被指到的元素
    const t = ev.target;
    // 不是引用号就什么都不做，避免每次划过正文都算引用
    if (!t || !t.closest || !t.closest('.cite')) return;
    // 向上找到真正带 .cite 类的引用角标元素
    const cite = t.closest('.cite');
    // 角标上用 data-ref 存了引用编号（1 起）
    const n = cite.getAttribute('data-ref');
    // 同一个引用号的气泡已经显示着：只取消"待隐藏"，不重新计算位置
    if (hover.visible && hover.ref === n) {
        // 鼠标还停在同一个引用号上：把待执行的隐藏取消掉
        cancelHoverHide();
        // 阻止冒泡，避免外层再触发一次处理
        ev.stopPropagation();
        // 直接返回
        return;
    }
    // 编号转数组下标：引用 1 对应 lastRefs[0]
    const idx = Number(n) - 1;
    // 取这条引用的数据；取不到（引用被新回答覆盖）就放弃显示
    const ref = lastRefs.value && lastRefs.value[idx];
    // 这条引用没有数据时不弹空气泡
    if (!ref) return;
    // 气泡正文：优先 chunk 原文（后端在 references 帧里带的 content）
    const content = Array.isArray(ref.content)
        // 多段用空行拼接
        ? ref.content.filter(Boolean).join('\n\n')
        // 字符串形态直接用
        : (ref.content || ref.file_path || '（无原文内容）');
    // 与鼠标保持的间距，避免气泡贴着指针抖动
    const pad = 16;
    // 视口宽高，用来判断气泡会不会被屏幕边缘切掉
    const vw = window.innerWidth, vh = window.innerHeight;
    // 气泡宽固定 400；高度最多 520 且不能超过视口
    const w = 400, h = Math.min(520, vh - 60);
    // 默认放在鼠标右下方
    let x = ev.clientX + pad, y = ev.clientY + pad;
    // 右边放不下就翻到鼠标左侧
    if (x + w > vw) x = ev.clientX - w - pad;
    // 下面放不下就往上翻，并保证顶部至少留 10px
    if (y + h > vh) y = Math.max(10, ev.clientY - h - pad);
    // 位置算好了，取消可能存在的隐藏任务
    cancelHoverHide();
    // 一次赋值把气泡状态写进 reactive 对象
    Object.assign(hover, { visible: true, ref: n, x, y,
        // 标题显示"来源 N · 文件名"，文件名从路径最后一段截出来
        title: '来源 ' + n + (ref.file_path ? ' · ' + String(ref.file_path).split('/').pop() : ''),
        // content 是上面算好的原文正文
        content });
    // 阻止冒泡：不让外层再次处理同一次移动
    ev.stopPropagation();
}
// 鼠标在对话区移动：在引用号上取消隐藏，离开则延迟隐藏
function onChatMove(ev) {
    // 气泡没显示就不用处理，省掉无谓的 DOM 查询
    if (!hover.visible) return;
    // 当前指到的元素
    const t = ev.target;
    // 是否指在引用角标上
    const inCite = t && t.closest && t.closest('.cite');
    // 是否指在气泡本体上
    const inBubble = t && t.closest && t.closest('.cite-hover');
    // 指在引用号或气泡上：立刻取消隐藏
    if (inCite || inBubble) { cancelHoverHide(); return; }
    // 移到了别处：安排延迟隐藏，给用户折返回来的机会
    scheduleHoverHide(450);
}
// 鼠标离开对话区 → 延迟隐藏气泡
function onChatLeave() { scheduleHoverHide(450); }
// 鼠标进入气泡 → 取消隐藏
function onBubbleEnter() { cancelHoverHide(); }
// 鼠标在气泡内移动 → 取消隐藏（同时阻止事件冒泡到聊天区）
function onBubbleMove() { cancelHoverHide(); }
// 鼠标离开气泡 → 延迟隐藏（留 200ms 让用户能折回引用号）
function onBubbleLeave() { scheduleHoverHide(200); }

// ===== UI 操作 =====
/**
 * newChat —— 清空当前对话。
 * 流式生成中禁止清空（否则 reader 循环还在写消息，状态会错乱）。
 * 只清本地状态，不动后端会话记录。
 */
function newChat() {
    // 生成中拒绝清空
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
    // 引用与 qaId 一并清掉，避免 hover 到上一轮的引用
    lastRefs.value = [];
    lastQaId.value = null;
}
/**
 * goHome —— 顶部"‹ 首页"按钮：原地回应用首页。
 */
function goHome() { router.push('/'); }
/**
 * goGraph —— 带上当前主题 + 最近 qaTraceId 打开图谱页（新页签）。
 */
function goGraph() {
    // 当前主题 + 当前 trace 一起带过去
    const t = selectedTopicIds.value[0];
    // 一个主题都没选时，图谱页拿不到过滤条件，退化为回首页
    if (!t) { router.push('/'); return; }
    // URLSearchParams 自动做编码
    const params = new URLSearchParams({ topicId: t });
    // 有 qaTraceId 才追加
    if (lastQaId.value) params.set('qaTraceId', lastQaId.value);
    // 新页签打开图谱页，聊天页保留在左边随时继续问
    openTab('/graph?' + params.toString());
}
/**
 * openGraphForTrace —— 把某条 AI 消息的 qaId 透传给 GraphView，渲染那次问答的路径图。
 */
function openGraphForTrace(qaId) {
    // 图谱页仍需要主题做过滤，所以先取第一个已选主题
    const t = selectedTopicIds.value[0];
    // 没有主题就提示用户先勾选
    if (!t) {
        // 明确告知缺什么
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

.qc-side {
    background: #fff;
    border-radius: 8px;
    box-shadow: 0 2px 8px rgba(0,0,0,0.04);
    padding: 16px;
    /* 上下两段：管道面板（自适应高度）+ 子图（占满剩余） */
    display: flex;
    flex-direction: column;
    /* 整栏不滚动：滚动交给子图区，管道面板始终钉在顶部 */
    overflow: hidden;
}
/* 管道面板：不吃剩余高度，外边距清零以便和下方子图左右对齐（同宽） */
.qc-side :deep(.pp) { flex: 0 0 auto; margin: 0 0 12px; }
/* 子图区：吃掉剩余高度，内容超出时内部滚动 */
.qc-evidence {
    flex: 1 1 auto;
    min-height: 0;
    display: flex;
    flex-direction: column;
    overflow: auto;
}
.qc-evidence h4 {
    margin: 0 0 12px;
    font-size: 14px;
    color: #1e293b;
}
</style>
