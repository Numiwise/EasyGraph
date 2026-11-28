// 声明包名，指定类所属的包路径
package com.lightrag.easygraph.controller;

/*
 * ============================================================================
 * ChatController —— "/api/chat" 与 "/api/chat/stream"（EasyGraph 壳核心问答路由）
 * ============================================================================
 *
 * 一句话：把"用户提问"分成两条互斥通道，并把结果以统一格式回给前端。
 *
 * 两条通道（用户明确要求）：
 *   (A) 纯 LLM —— mode='llm'：不检索，直接问 LLM。这是"壳"自己提供、
 *                LightRAG 没有的能力（用于闲聊 / 让 LLM 帮忙决定主题结构等）。
 *   (B) 检索式 —— mode 属于 LightRAG 的模式集合（local/global/hybrid/naive/mix/bypass）：
 *                全部转发给"单例 LightRAG"（lightrag-server:9621）。
 *                LightRAG 用它自己的知识图谱 + 向量检索 + 大模型生成答案。
 *
 * 关键架构原则（用户反复强调）：
 *   - 图数据库（Neo4j）只给 LightRAG 用；EasyGraph 壳不直接查图做问答。
 *   - LightRAG 的图是"全图"，没有主题 / 子主题概念。所以 AI 问答始终查全图。
 *   - 主题 / 子主题的"小图谱"由壳的克隆剪裁视图（见 GraphController）提供，
 *     仅供前端展示，不参与问答。
 *
 * 谁调它？
 *   - 前端 useLightragApi.js 的 streamRag() → POST /api/chat/stream
 *   - 前端 useLightragApi.js 的 queryData() → POST /api/chat
 *
 * 它调谁？
 *   - SingleLightragClient.queryData / queryStream  →  转发给单例 LightRAG
 *   - LlmServiceClient.freeChatStream                  →  纯 LLM 通道
 *
 * 关键概念（给初学者看）
 *
 * (1) SSE（Server-Sent Events）
 *     Content-Type: text/event-stream；每帧形如 `data: {...}\n\n`。
 *     浏览器端 fetch + ReadableStream 读 chunk，遇 \n\n 解析一帧。
 *
 * (2) Flux<T>（Project Reactor）
 *     "0..N 个元素"的异步流。订阅时才真正发射。WebFlux 把每个元素写回 SSE 帧。
 *
 * (3) NDJSON → SSE 转换
 *     单例 LightRAG /query/stream 返回 NDJSON：
 *       首帧 {"references":[...]}，随后多个 {"response":"增量文本"}。
 *     本控制器逐行解析，转成前端约定的 SSE 帧：
 *       {"type":"references","references":[...]}
 *       {"type":"delta","delta":"..."}
 *       {"type":"stream_end"}
 *
 * ============================================================================
 */

// 导入 LlmServiceClient：重排 + 流式生成（AI 能力节点，统一 LLM 出口）
import com.lightrag.easygraph.client.LlmServiceClient;
// 导入 ApiException / 错误码：llm-service 不可用时按明确错误码报错（不降级）
import com.lightrag.easygraph.error.ApiException;
// 导入 GraphQaErrorCode：把"上游 LLM 报错"映射成前端可识别的错误码
import com.lightrag.easygraph.error.GraphQaErrorCode;
// 导入主题范围服务：把"勾选的主题"翻译成允许的 chunk/实体/关系
import com.lightrag.easygraph.service.topic.TopicScopeService;
// 导入 SingleLightragClient 类，用于调用单例 LightRAG 服务
import com.lightrag.easygraph.client.SingleLightragClient;
// 导入 Conversation 领域模型类
import com.lightrag.easygraph.domain.Conversation;
// 导入 Message 领域模型类
import com.lightrag.easygraph.domain.Message;
// 导入 SubTopic 领域模型类
import com.lightrag.easygraph.domain.SubTopic;
// 导入 Topic 领域模型类
import com.lightrag.easygraph.domain.Topic;
// 导入 AnswerPipeline 类，用于回答管线阶段进度上报
import com.lightrag.easygraph.pipeline.AnswerPipeline;
// 导入 PipelineStage 枚举，定义管线各个阶段
import com.lightrag.easygraph.pipeline.PipelineStage;
// 导入 SubTopicMapper 接口，用于操作 sub_topic 表
import com.lightrag.easygraph.repository.mapper.SubTopicMapper;
// 导入 TopicMapper 接口，用于操作 topic 表
import com.lightrag.easygraph.repository.mapper.TopicMapper;
// 导入 ConversationService 接口，用于会话记忆管理
import com.lightrag.easygraph.service.conversation.ConversationService;
// 导入 QaTraceService 接口，用于写问答 trace 到 MySQL
import com.lightrag.easygraph.service.qa.QaTraceService;
// 导入 JsonNode 类，用于 JSON 节点操作
import com.fasterxml.jackson.databind.JsonNode;
// 导入 ObjectMapper 类，用于 JSON 序列化/反序列化
import com.fasterxml.jackson.databind.ObjectMapper;
// 导入 MediaType 类，用于指定媒体类型
import org.springframework.http.MediaType;
// 导入 Logger 接口，用于日志记录
import org.slf4j.Logger;
// 导入 LoggerFactory 类，用于创建 Logger 实例
import org.slf4j.LoggerFactory;
// 导入 Value 注解，用于从配置文件注入属性值
import org.springframework.beans.factory.annotation.Value;
// 导入 RestController 注解，标记为 REST 控制器
import org.springframework.web.bind.annotation.*;
// 导入 Flux 类，用于响应式流式编程
import reactor.core.publisher.Flux;

// 导入 ArrayList 类，用于动态数组
import java.util.ArrayList;
// 导入 LinkedHashMap 类，用于有序 Map
import java.util.LinkedHashMap;
// 导入 List 接口，用于列表集合
import java.util.List;
// 导入 Map 接口，用于键值对集合
import java.util.Map;

/**
 * 同步 + 流式 chat 端点（壳的问答路由核心）。
 *
 * 推荐：前端用 /api/chat/stream；同步版 /api/chat 留给脚本 / 调试。
 */
// 使用 RestController 注解标记为 REST 控制器，Spring 自动注册为处理器
@RestController
// 使用 RequestMapping 注解定义控制器的基础路径为 /api/chat
@RequestMapping("/api/chat")
// 声明公共类 ChatController，提供问答相关 API
public class ChatController {

// 声明日志记录器，用于输出日志信息
    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    // ===== 依赖注入 =====
    // 单例 LightRAG（纯召回：only_need_context=true）
    private final SingleLightragClient lightrag;
    // 查 topic 表
    private final TopicMapper topicMapper;
    // 查 sub_topic 表
    private final SubTopicMapper subTopicMapper;
    // 会话记忆（新增）
    private final ConversationService convService;
    // 写问答 trace 到 MySQL（新增）
    private final QaTraceService qaTraceService;
    // 回答管线（阶段进度上报）
    private final AnswerPipeline answerPipeline;
    // llm-service 客户端：重排 + 流式生成（唯一 LLM 出口）
    private final LlmServiceClient llmService;
    // 主题范围服务：按所选主题过滤召回结果
    private final TopicScopeService topicScope;

    /** Jackson：解析 NDJSON 行。 */
    private final ObjectMapper mapper = new ObjectMapper();

    /** 单例 LightRAG 的 workspace（只有一张大图，workspace 恒为 all_topics）。 */
    private final String singleWorkspace;

    /** 判断 mode 是否属于 LightRAG 的检索模式集合。 */
    private static final List<String> LIGHTRAG_MODES =
            // 白名单取值：LightRAG 认识的六种检索模式，命中即走检索通道
            List.of("local", "global", "hybrid", "naive", "mix", "bypass");
    /** 壳模式——精确匹配：调 LightRAG /query/data 后直接拼接原文片段 + references，不调 LLM。 */
    private static final String EXACT_MODE = "exact";

    /** 默认历史轮数：行业常见 8 轮（≈16 条消息），避免历史把 token 预算吃光。 */
    private static final int DEFAULT_HISTORY_TURNS = ConversationService.DEFAULT_MEMORY_TURNS;
    /** 默认采样温度：RAG 问答偏事实，0.3 比聊天场景的 0.7 更稳。 */
    private static final double DEFAULT_TEMPERATURE = 0.3;
    /** 默认最终证据条数：8 条片段兼顾覆盖度与 token 成本。 */
    private static final int DEFAULT_TOP_K = 8;

    // 定义构造函数，通过依赖注入初始化所有必需的依赖
    public ChatController(SingleLightragClient lightrag,
                          // 构造参数续行：单例 LightRAG 客户端（只召回，不生成）
                          TopicMapper topicMapper,
                          // 构造参数续行：topic 表 Mapper，补主题展示字段
                          SubTopicMapper subTopicMapper,
                          // 构造参数续行：sub_topic 表 Mapper，补子主题展示字段
                          ConversationService convService,
                          // 构造参数续行：会话记忆服务，负责读写多轮历史
                          QaTraceService qaTraceService,
                          // 构造参数续行：问答 trace 服务，把本轮问答要素落库
                          AnswerPipeline answerPipeline,
                          // 构造参数续行：llm-service（重排 + 生成）
                          LlmServiceClient llmService,
                          // 构造参数续行：主题范围解析（过滤召回结果）
                          TopicScopeService topicScope,
// 从配置文件中注入属性值
                          @Value("${lightrag.single-workspace:all_topics}") String singleWorkspace) {
        // 将注入的 lightrag 赋值给字段
        this.lightrag = lightrag;
        // 将注入的 topicMapper 赋值给字段
        this.topicMapper = topicMapper;
        // 将注入的 subTopicMapper 赋值给字段
        this.subTopicMapper = subTopicMapper;
        // 将注入的 convService 赋值给字段
        this.convService = convService;
        // 将注入的 qaTraceService 赋值给字段
        this.qaTraceService = qaTraceService;
        // 将注入的 answerPipeline 赋值给字段
        this.answerPipeline = answerPipeline;
        // llm-service：重排 + 生成
        this.llmService = llmService;
        // 主题范围：过滤召回结果
        this.topicScope = topicScope;
        // 将注入的 singleWorkspace 赋值给字段
        this.singleWorkspace = singleWorkspace;
        // 结束构造器：全部依赖已绑定到 final 字段，后续方法可直接使用
    }

    /**
     * POST /api/chat/rewrite —— 提问润色（把口语化提问改写成更适合检索的问句）。
     *
     * 请求：{ "question": "这个咋配" }
     * 响应：{ ok: true, rewritten: "如何配置该功能" }
     *
     * 在问答链路里的位置：前端输入框点"润色优化"按钮时调用，
     * 改写后的文本回填输入框，由用户确认后再发起检索——
     * 本方法只改措辞，不替用户做提问决策，也不消耗检索预算。
     */
    @PostMapping("/rewrite")
    public Map<String, Object> rewrite(@RequestBody Map<String, Object> body) {
        // 用 LinkedHashMap 构造响应：保留插入顺序，前端拿到的 JSON 字段顺序稳定
        Map<String, Object> resp = new LinkedHashMap<>();
        // 整段包 try：LLM 调用可能抛异常，统一在末尾兜底成 ok=false
        try {
            // 请求体为 null 的防御：客户端发来字面量 null 时 @RequestBody 会绑定成 null，
            // 直接 body.getOrDefault(...) 就是 NPE。统一兜成空 Map。
            Map<String, Object> safeBody = body == null ? Map.of() : body;
            // 取原始提问：getOrDefault 防 key 缺失抛 NPE；trim 去掉前后空白
            String question = String.valueOf(safeBody.getOrDefault("question", "")).trim();
            // 空提问直接短路：没有可润色的内容，也不该白跑一次 LLM
            if (question.isEmpty()) {
                resp.put("ok", false);
                resp.put("error", "问题不能为空");
                return resp;
            }
            // 内层 try 只包 LLM 调用：失败文案要具体，和外层的未知异常区分开
            try {
                // 提示词与清洗都在 llm-service（prompts/question_rewrite.txt）
                String rewritten = llmService.rewriteQuestion(question);
                // null 防御：某些 LLM 客户端在异常路径返回 null 而非抛异常
                rewritten = rewritten == null ? "" : rewritten.trim();
                // 标记本次调用成功
                resp.put("ok", true);
                // 回传润色后的问句，前端直接塞回输入框
                resp.put("rewritten", rewritten);
            // 捕获 LLM 异常：转成 ok=false 返回，不让整个接口 500
            } catch (Exception ex) {
                resp.put("ok", false);
                // 异常消息可能是 null：直接拼会变成 "AI 润色失败：null"，给个兜底文案
                resp.put("error", "AI 润色失败：" + (ex.getMessage() == null
                        ? ex.getClass().getSimpleName() : ex.getMessage()));
                return resp;
            }
        // 外层兜底：未知异常统一转成 ok=false
        } catch (Exception e) {
            resp.put("ok", false);
            // 异常消息可能是 null（有些异常没带 message），直接透传会让前端显示 "null"
            resp.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        return resp;
    }

    /**
     * POST /api/chat —— 同步问答。
     *
     * 请求：POST /api/chat?topicId=xxx&subTopicId=yyy&topicIds=a,b,c
     *       { "query": "...", "mode": "llm|local|global|hybrid|naive|mix|bypass", "system": "..." }
     *
     * topicIds（新增）：跨主题提问时传多个 topicId，后端用 singleWorkspace=all_topics 走大图。
     * 与 topicId 单值并存；topicIds 缺省时退化为 [topicId]。
     *
     * 响应：一次性 JSON。检索模式下含 LightRAG 返回的 entities/relationships/references。
     *
     * 在问答链路里的位置：前端点查询 → 本方法（Java 侧）→ 转发 LightRAG 只召回
     * → 主题过滤后一次性回给前端，并写一条 qa_trace。生成答案不走这里，走 /stream。
     */
    // 使用 PostMapping 注解定义 POST 请求的端点，处理同步问答
    @PostMapping
    // 定义公共方法 chat，接收查询参数和请求体，返回问答结果
    public Map<String, Object> chat(
// 标记参数从查询参数中提取
            @RequestParam(required = false) String topicId,
// 标记参数从查询参数中提取
            @RequestParam(required = false) String subTopicId,
// 标记参数从查询参数中提取
            @RequestParam(required = false) String conversationId,
// 标记参数从查询参数中提取
            @RequestParam(name = "topicIds", required = false) java.util.List<String> topicIds,
            // 方法参数收尾：@RequestBody 把 JSON 请求体整体绑定为 Map
            @RequestBody Map<String, Object> body) {
        // 请求体为 null 的防御：客户端发来字面量 null 时 @RequestBody 绑定成 null，
        // 直接 body.get(...) 就是 NPE。统一兜成空 Map（后续按缺省值走）。
        Map<String, Object> safeBody = body == null ? Map.of() : body;
        // 从 body 取字段（mode 默认 mix；conversationId 允许 query/body 传）
        String query = str(safeBody.get("query"));
        // 取 mode：缺省时用 mix（LightRAG 的混合检索，兼顾实体与关系）
        String mode = str(safeBody.getOrDefault("mode", "mix"));
        // 取自定义 system prompt：为空时纯 LLM 通道回落到默认提示词
        String system = str(safeBody.get("system"));
        // 用户可调参数：与流式端点同一套默认值与范围
        int historyTurns = intInRange(safeBody.get("historyTurns"), DEFAULT_HISTORY_TURNS, 0, 20);
        // 采样温度：同步调试端点也尊重用户设置
        double temperature = doubleInRange(safeBody.get("temperature"), DEFAULT_TEMPERATURE, 0.0, 1.5);
        // Top-K：同步端点不生成答案，这里只解析以便回显与后续扩展
        int topK = intInRange(safeBody.get("topK"), DEFAULT_TOP_K, 1, 20);
        // body 也允许传 conversationId 覆盖 query param
        Object cidObj = safeBody.get("conversationId");
        // 显式判空：只有请求体真的带了 conversationId 才覆盖查询参数
        if (cidObj != null) conversationId = String.valueOf(cidObj);
        // body 也允许传 topicIds 数组
        Object tidsObj = safeBody.get("topicIds");
        // 数组型 topicIds 用于跨主题提问，需先确认类型再做强制转换
        if (tidsObj instanceof java.util.List) {
// 注解，为类、方法或字段提供元数据
            @SuppressWarnings("unchecked")
            // 泛型擦除后的强转：前面已用 instanceof 保证运行时类型安全
            java.util.List<String> tidsFromBody = (java.util.List<String>) tidsObj;
            // 非空才覆盖：空数组视为"未传"，继续走单 topicId 逻辑
            if (tidsFromBody != null && !tidsFromBody.isEmpty()) {
                // 用 body 里的 topicIds 覆盖 query 参数传进来的值
                topicIds = tidsFromBody;
            // 结束内层 if 块：topicIds 覆盖完成
            }
        // 结束 if 块：body 中 topicIds 的处理完成
        }
        // 合并：topicIds 缺省 → 用 topicId 包成单元素列表
        if ((topicIds == null || topicIds.isEmpty()) && topicId != null && !topicId.isBlank()) {
            // 单元素列表：让下游只处理"多主题"这一种形态
            topicIds = java.util.List.of(topicId);
        // 结束 if 块：topicIds 已统一成列表形态
        }
        // 主 topicId（用于会话绑定 + trace.topic_id）：取 topicIds 第一个
        String primaryTopicId = (topicIds != null && !topicIds.isEmpty()) ? topicIds.get(0) : topicId;

        // 公共响应头字段
        Map<String, Object> resp = new LinkedHashMap<>();
        // 回带主主题 id，便于前端定位本次问答归属
        resp.put("topicId", primaryTopicId);
        // 回带本次参与检索的全部主题 id
        resp.put("topicIds", topicIds);
        // 回带子主题 id（可空，仅用于展示分组）
        resp.put("subTopicId", subTopicId);
        // 回带实际生效的查询模式
        resp.put("mode", mode);
        // 回带生成参数，便于前端确认这次请求实际用了什么
        resp.put("historyTurns", historyTurns);
        // 温度原样回显
        resp.put("temperature", temperature);
        // 证据条数原样回显
        resp.put("topK", topK);

        // ===== 会话记忆：getOrCreate 一次 =====
        // 没有 topicId 时不创建会话（兼容老调用）
        Conversation conv = null;
        // 历史消息默认空列表：会话不可用时下游拿到空记忆也能正常问答
        List<Map<String, String>> history = List.of();
        // 只有归属到某个主题的提问才值得写入会话记忆
        if (primaryTopicId != null && !primaryTopicId.isBlank()) {
            // try 包裹：会话库异常不能拖垮问答主链路
            try {
                // 首轮标题取问题前 20 字，超长截断，作为侧栏里的会话显示名
                String initTitle = query.length() > 20 ? query.substring(0, 20) : query;
                // getOrCreate：传了 id 就复用旧会话，没传则新建一条会话记录
                conv = convService.getOrCreate(conversationId, primaryTopicId, subTopicId, initTitle, historyTurns);
                // 把会话 id 回带前端，后续提问继续复用同一个会话
                resp.put("conversationId", conv.getId());
                // 拉历史：按用户设置的轮数裁剪
                history = convService.buildMemoryContext(conv.getId(), historyTurns);
            // 捕获异常：会话/记忆不可用时降级成"无记忆问答"
            } catch (Exception e) {
                // 只记 warn 不中断：宁可少记忆，也要把答案返回给用户
                log.warn("[ChatController] 会话初始化失败，继续无记忆模式: {}", e.getMessage());
            // 结束 catch 块：记忆降级处理完成
            }
        // 结束 if 块：会话初始化流程结束
        }

        // ===== 通道 A：纯 LLM（不检索）=====
        if ("llm".equalsIgnoreCase(mode)) {
            // try 包裹：LLM 是远程调用，可能超时 / 限流 / 鉴权失败
            try {
                // system 为空时交给 llm-service 用 prompts/free_chat.txt，壳不持有提示词
                String sys = system == null ? "" : system;
                // 阻塞调用 LLM 拿完整答案（同步端点，不做流式切分）
                String ans = generateOnce(sys, query, history, temperature);
                // 标记本次请求成功
                resp.put("ok", true);
                // 回带答案正文
                resp.put("answer", ans);
                // 标记来源为纯 LLM，前端据此提示"本次未检索知识库"
                resp.put("source", "pure-llm");
                // 回带 workspace 标签，保持与检索通道一致的响应结构
                resp.put("workspace", singleWorkspace);
                // 持久化：user 问 + ai 答
                if (conv != null) {
                    // 写入两条消息（refs 传 null：纯 LLM 没有引用来源）
                    persistPair(conv.getId(), mode, "pure-llm", query, ans, null);
                // 结束 if 块：有会话才落库
                }
                // ===== D2: 写 qa_trace（纯 LLM 通道：无 entities/relations/chunks）=====
                qaTraceService.record(conv == null ? null : conv.getId(),
                        // 续行：会话之后是主题、子主题，用于 trace 归属
                        primaryTopicId, subTopicId,
                        // 续行：本轮的问题、答案、模式
                        query, ans, mode,
                        // 续行：纯 LLM 无检索产物，四个检索字段统一给 null
                        null, null, null, null);
            // 捕获异常：把 LLM 错误转成 ok=false 的普通 JSON 响应
            } catch (Exception e) {
                // 标记失败
                resp.put("ok", false);
                // 透传错误说明，前端可直接展示给用户
                // 异常消息可能是 null（有些异常没带 message），直接透传会让前端显示 "null"
                resp.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            // 结束 catch 块：纯 LLM 通道兜底完成
            }
            // 纯 LLM 通道到此结束，直接返回，不再进入检索逻辑
            return resp;
        // 结束 if 块：mode=llm 分支已提前返回
        }

        // ===== 通道 B：检索式（LightRAG 只召回 + 壳侧主题过滤）=====
        try {
            // 说明：本端点（/api/chat）定位是"仅检索"——前端用它拉实体/关系画证据图。
            // 因此这里只做召回 + 主题过滤，不生成答案；生成走 /api/chat/stream。
            // 跨主题：singleWorkspace 在 application.yml 配为 all_topics（lightrag 大图）
            // 子主题过滤：选了子主题时在主题白名单之上做收窄（与流式端点同构）
            TopicScopeService.Scope scope = topicScope.resolve(topicIds, effectiveSubTopicId(topicIds, subTopicId));
            // BM25 分流：与流式端点共用同一份归一化逻辑（PROJECT_GUIDE §7.6 要求两者同构）。
            //   纯 bm25      → 完全跳过 LightRAG（召回由 llm-service 的 BM25 完成）；
            //   xxx_bm25     → 剥掉 _bm25 后缀再交给 LightRAG（mix_bm25→mix、naive_bm25→naive）。
            //   不做剥离的话，"naive_bm25" 会落到 SingleLightragClient.normalizeMode 的
            //   default 分支被兜成 "mix"，语义从"纯原文"悄悄变成"图谱+向量"。
            RetrievalMode rm = resolveRetrievalMode(mode);
            // 纯 bm25 模式：LightRAG 不参与召回，这里给一个空内层数据
            Map<String, Object> data;
            // 变量声明结束
            if (rm.bm25Only()) {
            // if 体开始
                // 空内层数据：实体/关系/命中块全为空，由 llm-service 的 BM25 节点补齐
                data = new java.util.LinkedHashMap<>();
            // if 体结束
            } else {
            // else 体开始：常规模式才打 LightRAG
                // 发起召回：这里只是搭好调用链，真正执行要等下面 block() 把 Mono 拉起来
                data = lightrag
                        // 纯召回：only_need_context=true，LightRAG 不调 LLM
                        // mode 传剥离后的 baseMode（xxx_bm25 → xxx），保证 LightRAG 收到合法模式
                        .queryContext(singleWorkspace, query, rm.baseMode(), recallHistory(history), 60, 60)
                        // 链式收尾：block() 把 Mono 拉成阻塞结果，同步端点必须等它返回
                        .block();
            // else 体结束
            }

            // 标记本次请求成功
            resp.put("ok", true);
            // 回带 workspace 标签：前端据此知道查的是哪张图
            resp.put("workspace", singleWorkspace);
            // 标记来源：exact 是壳模式，其余都算 lightrag 检索
            resp.put("source", EXACT_MODE.equalsIgnoreCase(mode) ? "exact" : "lightrag");
            // 把 LightRAG 的检索结果透传给前端（实体 / 关系 / 引用）
            // d = LightRAG 内层 data（含 entities/relationships/chunks/references）
            Map<String, Object> d = null;
            // 答案文本先置空：bypass/exact 等模式可能没有生成式答案
            String answerText = "";
            // 跟踪 entities/relationships/references/chunks 用于回写 trace
            Object retEntities = null;
            // 关系列表：后续写 trace 与响应体都要用
            Object retRelationships = null;
            // 引用列表：写入 ai 消息的 refs_json 字段
            Object retReferences = null;
            // 命中块列表：exact 模式下作为 hits 返回
            Object retChunks = null;
            // LightRAG 正常返回时才解析，防止 NPE
            if (data != null) {
                // LightRAG 外层是 {status, message, data:{entities,...}, response?, metadata?}, 取内层 data
                Object inner = data.get("data");
                // 只有内层确实是对象（Map）才做字段提取
                if (inner instanceof Map) {
// 注解，为类、方法或字段提供元数据
                    @SuppressWarnings("unchecked")
                    // 类型擦除后的强转：instanceof 已保证运行时正确
                    Map<String, Object> innerMap = (Map<String, Object>) inner;
                    // 保存内层 data 引用，bypass/exact 模式拼上下文时要用
                    d = innerMap;
                    // 取实体列表，缺失时给空列表避免前端判空
                    retEntities = innerMap.getOrDefault("entities", List.of());
                    // 取关系列表，缺失时给空列表
                    retRelationships = innerMap.getOrDefault("relationships", List.of());
                    // 取命中块列表（原文片段），作为命中结果返回
                    retChunks = innerMap.getOrDefault("chunks", List.of());
                    // 取引用列表（文件/页码等溯源信息）
                    retReferences = innerMap.getOrDefault("references", List.of());

                    // ★ 主题过滤：把不属于所选主题的实体/关系/chunk 全部裁掉
                    //   这是单例大图"不串主题"的关键；未选主题时 Scope.unrestricted=true 原样返回。
                    // 实体按主题白名单裁剪：不属于所选主题的实体一律不返回，防止大图串主题
                    retEntities = topicScope.filterEntities(asList(retEntities), scope);
                    // 关系同样裁剪：只留两端都在允许范围内的关系，否则前端会画出越界的边
                    retRelationships = topicScope.filterRelations(asList(retRelationships), scope);
                    // 块先过滤再按内容去重：同一段原文可能被多个实体重复召回
                    retChunks = topicScope.dedupChunks(topicScope.filterChunks(asList(retChunks), scope));

                    // 把（已过滤的）结果放进响应
                    // 实体写进响应：前端据此画证据子图的点
                    resp.put("entities", retEntities);
                    // 关系写进响应：前端据此画证据子图的边
                    resp.put("relationships", retRelationships);
                    // 命中块写进响应：前端"证据原文"面板就是靠它渲染
                    resp.put("chunks", retChunks);
                    // 引用写进响应：前端来源角标 / 跳转原文靠它
                    resp.put("references", retReferences);
                // 结束 if 块：内层 data 的字段已全部提取
                }
                // 同步模式下也有 response 字段（非流式就是一段文本）
                Object resp0 = data.get("response");
                // 只有非空白字符串才当作答案，避免把空片段覆盖上去
                if (resp0 instanceof String && !((String) resp0).isBlank()) {
                    // 保存生成式答案，后面统一写进 resp["answer"]
                    answerText = (String) resp0;
                // 结束 if 块：response 字段处理完成
                }
            // 结束 if 块：外层 data 解析完成
            }
            // bypass / exact 模式：LightRAG 只返回上下文，不生成答案。answer 直接用 context。
            if ("bypass".equalsIgnoreCase(mode) || EXACT_MODE.equalsIgnoreCase(mode)) {
                // 把 chunks 拼成一段纯上下文文本，充当"答案"
                answerText = buildContextOnly(d);
            // 结束 if 块：仅上下文模式的答案已就绪
            }
            // 统一写回答案字段（生成式或上下文拼接，二者取其一）
            resp.put("answer", answerText);
            // exact 模式额外返 hits（结构化命中），前端可展示列表
            if (EXACT_MODE.equalsIgnoreCase(mode) && d != null) {
                // hits 就是 chunks 的别名，前端命中列表直接渲染
                resp.put("hits", retChunks);
            // 结束 if 块：exact 模式的 hits 已补充
            }
            // 持久化：user 问 + ai 答
            if (conv != null && !answerText.isEmpty()) {
                // 写两条消息：source 区分 exact / lightrag，便于前端展示来源标签
                persistPair(conv.getId(), mode, EXACT_MODE.equalsIgnoreCase(mode) ? "exact" : "lightrag", query, answerText, retReferences);
            // 结束 if 块：有会话且有答案才落库
            }
            // ===== D2: 写 qa_trace（实体/关系/引用全部落库）=====
            qaTraceService.record(conv == null ? null : conv.getId(),
                    // 续行：trace 归属的主题与子主题
                    primaryTopicId, subTopicId,
                    // 续行：问题、答案、模式三要素
                    query, answerText, mode,
                    // 续行：检索产物（实体/关系/引用/命中块）一并落库备查
                    retEntities, retRelationships, retReferences, retChunks);
        // 捕获异常：LightRAG 不可达 / 超时 / 返回体解析失败都在这里兜底
        } catch (Exception e) {
            // 标记失败，前端仍能拿到 HTTP 200 + ok=false
            resp.put("ok", false);
            // 透传错误说明，便于前端提示或排查
            // 异常消息可能是 null（有些异常没带 message），直接透传会让前端显示 "null"
            resp.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        // 结束 catch 块：检索通道异常兜底完成
        }
        // 返回组装好的同步响应
        return resp;
        // 结束 chat 方法体：同步问答全部分支已收敛
    }

    /**
     * POST /api/chat/stream —— 流式问答（SSE）。
     *
     * 请求：POST /api/chat/stream?topicId=xxx&topicIds=a,b,c
     *       { "query": "...", "mode": "llm|local|...", "system": "..." }
     *
     * topicIds（新增）：跨主题提问时传多个 topicId，后端用 singleWorkspace=all_topics 走大图。
     *
     * 响应：Content-Type: text/event-stream；每个 data: 行是一帧 JSON：
     *       {"type":"references","references":[...]}
     *       {"type":"delta","delta":"..."}
     *       {"type":"stream_end"}
     *
     * 在问答链路里的位置：前端发问 → 本方法返回 SSE 长连接
     * → Java 转发 LightRAG 召回 / llm-service 生成 → 每段结果作为一帧推回前端
     * → 流结束写会话消息与 qa_trace。流不结束，前端就永远停在"生成中"。
     */
    // 使用 PostMapping 注解定义流式端点，指定返回类型为 SSE 流
    // 注意返回类型是 SseEmitter 而不是 Flux：本应用是 Spring MVC（Tomcat），
    // 直接返回 Flux 会被 MVC 的 ReactiveTypeHandler 攒成一批才写出，
    // 实测 228 帧全部在最后 0.01s 内到达，前端等于"等 13 秒后突然出全文"。
    // SseEmitter 每次 send 都会 flush，才能做到真正的逐帧推送。
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    // 定义公共方法 chatStream，返回 SSE 长连接
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter chatStream(
// 标记参数从查询参数中提取
            @RequestParam(required = false) String topicId,
// 标记参数从查询参数中提取
            @RequestParam(required = false) String subTopicId,
// 标记参数从查询参数中提取
            @RequestParam(required = false) String conversationId,
// 标记参数从查询参数中提取
            @RequestParam(name = "topicIds", required = false) java.util.List<String> topicIds,
            // 参数列表收尾：请求体 JSON 绑定为 Map，含 query/mode/system 等字段
            @RequestBody Map<String, Object> body) {
        // 请求体为 null 的防御：客户端发来字面量 null 时 @RequestBody 绑定成 null，
        // 直接 body.get(...) 就是 NPE。统一兜成空 Map（后续按缺省值走）。
        Map<String, Object> safeBody = body == null ? Map.of() : body;
        // 取参（mode 默认 mix）
        String query = str(safeBody.get("query"));
        // 取 mode：缺省 mix，决定走纯 LLM / 精确匹配 / LightRAG 检索
        String mode = str(safeBody.getOrDefault("mode", "mix"));
        // 取自定义 system prompt（仅纯 LLM 通道使用）
        String system = str(safeBody.get("system"));
        // 用户可调参数：历史轮数 / 温度 / 最终证据条数；越界统一夹到合法区间
        int historyTurns = intInRange(safeBody.get("historyTurns"), DEFAULT_HISTORY_TURNS, 0, 20);
        // 温度允许 0~1.5：0 最稳定，1.5 最发散；RAG 默认 0.3
        double temperature = doubleInRange(safeBody.get("temperature"), DEFAULT_TEMPERATURE, 0.0, 1.5);
        // Top-K：最终送进提示词的片段条数，1~20 足够覆盖
        int topK = intInRange(safeBody.get("topK"), DEFAULT_TOP_K, 1, 20);
        // body 也可传 conversationId
        Object cidObj = safeBody.get("conversationId");
        // 有则覆盖查询参数，允许前端只用 JSON 传会话 id
        if (cidObj != null) conversationId = String.valueOf(cidObj);
        // body 也可传 topicIds 数组
        Object tidsObj = safeBody.get("topicIds");
        // 先判类型再强转，避免 ClassCastException
        if (tidsObj instanceof java.util.List) {
// 注解，为类、方法或字段提供元数据
            @SuppressWarnings("unchecked")
            // 强转为字符串列表：元素都是前端传的主题 id
            java.util.List<String> tidsFromBody = (java.util.List<String>) tidsObj;
            // 空数组按"未传"处理，保持与 topicId 单值的兼容
            if (tidsFromBody != null && !tidsFromBody.isEmpty()) {
                // 用 body 里的数组覆盖 query 参数的 topicIds
                topicIds = tidsFromBody;
            // 结束内层 if 块：数组覆盖完成
            }
        // 结束 if 块：body 中 topicIds 的覆盖判断结束
        }
        // 合并：topicIds 缺省 → 用 topicId 包成单元素列表
        if ((topicIds == null || topicIds.isEmpty()) && topicId != null && !topicId.isBlank()) {
            // 统一成列表，下游只处理多主题形态
            topicIds = java.util.List.of(topicId);
        // 结束 if 块：topicIds 归一化完成
        }
        // 主 topicId（用于会话绑定 + trace.topic_id）：取 topicIds 第一个
        String primaryTopicId = (topicIds != null && !topicIds.isEmpty()) ? topicIds.get(0) : topicId;

        // ===== 会话记忆：getOrCreate =====
        Conversation conv = null;
        // 历史消息：空列表表示无记忆，直接透传给 LightRAG
        List<Map<String, String>> history = List.of();
        // 有主题归属才建/取会话（无主题的调用视为无状态问答）
        if (primaryTopicId != null && !primaryTopicId.isBlank()) {
            // 会话库异常时降级为无记忆，不能中断 SSE 流
            try {
                // 用问题前 20 字作为首轮会话标题
                String initTitle = query.length() > 20 ? query.substring(0, 20) : query;
                // 复用已有会话或新建：memoryTurns 存用户设置（0 也存默认，历史裁剪由 historyTurns 控制）
                conv = convService.getOrCreate(conversationId, primaryTopicId, subTopicId, initTitle, historyTurns);
                // 读取历史上下文：按用户选择的轮数裁剪，避免 token 浪费
                history = convService.buildMemoryContext(conv.getId(), historyTurns);
            // 捕获异常：记忆失败不阻塞流式回答
            } catch (Exception e) {
                // 只告警：SSE 继续以无记忆模式运行
                log.warn("[ChatController] 会话初始化失败，继续无记忆模式: {}", e.getMessage());
            // 结束 catch 块：记忆降级完成
            }
        // 结束 if 块：会话初始化流程结束
        }
        // 把会话 id 放进响应（前端首次发问后拿到 id，之后复用）
        // 这里先准备好，streamFromLlm / streamFromLightrag 会在 meta 帧回带
        String convId = conv == null ? null : conv.getId();

        // ===== 通道 A：纯 LLM（不检索，按段切分模拟打字机）=====
        if ("llm".equalsIgnoreCase(mode)) {
            // 纯 LLM 通道：历史 + 温度都按用户设置透传给 llm-service
            return sse(streamFromLlm(query, mode, system, convId, primaryTopicId, subTopicId,
                    history, temperature));
        // 结束 if 块：纯 LLM 通道已返回
        }

        // ===== 回答管线：建记录（不进队列，用户等着呢）=====
        String runId = answerPipeline.begin(primaryTopicId, null, query);

        // ===== 检索式（新版统一管线）=====
        // 所有检索模式（含 exact）走同一条链：
        //   LightRAG 只召回 → 主题过滤 → 合并 → 重排（llm-service）→ 生成（llm-service）
        // 模式只决定 LightRAG 的召回方式，不再由 LightRAG 生成答案。
        return sse(streamRagPipeline(query, mode, history, convId, primaryTopicId, subTopicId,
                // 参数续行：runId/topicIds + 用户可调的生成参数
                runId, topicIds, temperature, topK));
        // 结束 chatStream 方法体：各通道的 Flux 已选定并返回
    }

    /**
     * 把 Flux 帧桥接成 SSE 长连接（本应用是 Spring MVC，必须用 SseEmitter 才能逐帧 flush）。
     *
     * 为什么 subscribeOn：pipeline 内部是阻塞调用（LightRAG 召回、llm-service 流式读），
     * 不能占住 Tomcat 的请求线程；放到 boundedElastic 上跑，方法可以立刻返回 emitter。
     *
     * 出错后果：任何一帧写失败（客户端断开）都会 completeWithError，
     * 释放连接；pipeline 线程会在下一次 sink.next 时因写失败自行结束。
     */
    private org.springframework.web.servlet.mvc.method.annotation.SseEmitter
    sse(Flux<Map<String, Object>> frames) {
        // 300s 超时：与 nginx 的 proxy_read_timeout 对齐，长问答不会被框架提前掐断
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(300_000L);
        // 客户端断开 / 超时：直接完成，避免 Tomcat 报 "response already committed"
        emitter.onError(e -> done(emitter, null));
        // 订阅 Flux：每帧一到就 send（SseEmitter 内部会 flush，浏览器立刻收到）
        frames
                // 阻塞逻辑挪到弹性线程池，避免占用请求线程
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                // 逐帧写出；写失败（客户端已断开）就结束这条流
                .subscribe(frame -> {
                    try {
                        // 一个 Map 会被序列化成 "data:{...}" 一行
                        emitter.send(frame);
                    } catch (Exception ex) {
                        // 写失败说明连接已断，直接终止，不用再往下跑
                        done(emitter, ex);
                    }
                // 正常结束：关闭 SSE，前端收到 complete 后解除 loading
                }, err -> done(emitter, err), () -> done(emitter, null));
        // 立刻把 emitter 交给 Spring MVC，后面由 pipeline 线程往里推帧
        return emitter;
    }

    /**
     * 幂等地结束 SSE：客户端可能已经断开、emitter 也可能已经 complete，
     * 重复调用会抛 IllegalStateException，这里统一吞掉，避免污染线程池日志。
     */
    private void done(org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter,
                      Throwable err) {
        // 结束调用可能在断开之后才到达，任何状态异常都视为"已经结束了"
        try {
            // 有异常就走 completeWithError，否则正常 complete
            if (err == null) emitter.complete();
            // 异常分支：让 Spring 记录错误并释放连接
            else emitter.completeWithError(err);
        // 已经 complete / 连接已断：无需再处理
        } catch (Exception ignore) {
            // 故意忽略：连接状态已经不可控
        }
    }

    // =================== 通道 A：纯 LLM 流式 ===================

    /**
     * 纯 LLM 流式：先阻塞拿到完整答案，再按 8 字/帧切分模拟打字机。
     *
     * @param query        用户问题
     * @param mode         模式（"llm"）
     * @param system       自定义 system prompt（NULL/空 → llm-service 用 prompts/free_chat.txt）
     * @param convId       会话 id（NULL = 不持久化；非空 = 流结束自动写库）
     * @param topicId      主题 id（写 trace 用，可空）
     * @param subTopicId   子主题 id（写 trace 用，可空）
     * @param history      按用户设置裁剪后的历史消息
     * @param temperature  采样温度（用户可调）
     */
    // 定义私有方法 streamFromLlm，返回纯 LLM 流式响应
    private Flux<Map<String, Object>> streamFromLlm(String query, String mode, String system,
                                                   // 参数续行：会话 id / 主题 id / 子主题 id
                                                   String convId, String topicId, String subTopicId,
                                                   // 参数续行：历史上下文 + 温度
                                                   List<Map<String, String>> history,
                                                   double temperature) {
        // 使用 Flux.create 创建响应式流，通过 sink 发射数据
        return Flux.create(sink -> {
            // try 包裹整段发射逻辑：异常也要转成 error 帧，不能让流静默卡死
            try {
                // system 为空时交给 llm-service 用 prompts/free_chat.txt
                String sys = system == null ? "" : system;
                // 首帧：带回会话 id（前端拿到后保存，下次复用）
                Map<String, Object> meta = frame("meta", null, singleWorkspace, "pure-llm", null);
                // 有会话时把 conversationId 塞进 meta 帧
                if (convId != null) meta.put("conversationId", convId);
                // 发射 meta 帧：前端据此初始化气泡与上下文
                sink.next(meta);
                // 累加器：把增量按顺序拼回，流结束落库用
                StringBuilder acc = new StringBuilder();
                // ★ 统一走 llm-service（/llm/chat/free/stream），壳不再直连模型
                for (String line : llmService.freeChatStream(sys, query, history, temperature).toIterable()) {
                    // 单行 NDJSON 解析成树：坏行会抛异常，交给外层 catch 转 error 帧
                    JsonNode n = mapper.readTree(line);
                    // 取帧类型：delta 是文本增量，error 是上游报错
                    String type = n.path("type").asText("");
                    // 文本增量：边累加边下发，浏览器看到的是逐字输出
                    if ("delta".equals(type)) {
                        // 取出本段文本，缺字段按空串处理
                        String text = n.path("text").asText("");
                        // 空片段跳过，不往前端发无意义的空帧
                        if (!text.isEmpty()) {
                            // 先记进累加器，流结束后整体落库
                            acc.append(text);
                            // 真流式：收到一段就发一帧，不做"跑完再切片"
                            sink.next(frame("delta", text, singleWorkspace, null, null));
                        // 非空片段判断结束
                        }
                    // 非 delta 帧：上游可能直接报错，这里识别出来
                    } else if ("error".equals(type)) {
                        // 上游报了错：按上游给的错误码抛业务异常（Key 失效 ≠ 普通上游故障）
                        throw new ApiException(remoteCode(n.path("code").asText("")),
                                // 取上游错误描述，缺省给"生成失败"
                                n.path("error").asText("生成失败"));
                    // error 帧分支结束
                    }
                // NDJSON 行流遍历结束
                }
                // 收尾帧
                sink.next(frame("stream_end", null, singleWorkspace, null, null));
                // 通知订阅者流正常结束，WebFlux 会关闭 SSE 连接
                sink.complete();
                // 流结束后持久化（同步写库；不影响 SSE）
                if (convId != null) {
                    // 写入 user + ai 两条消息（纯 LLM 无引用，refs 传 null）
                    persistPair(convId, mode, "pure-llm", query, acc.toString(), null);
                // 结束 if 块：有会话才落库
                }
                // ===== D2: 写 qa_trace（纯 LLM：无实体/关系/chunks）=====
                qaTraceService.record(convId, topicId, subTopicId,
                        // 续行：问题、累加出的完整答案、模式
                        query, acc.toString(), mode,
                        // 续行：纯 LLM 无检索产物，四个字段全 null
                        null, null, null, null);
            // 捕获异常：LLM 失败也要给前端一帧 error，再正常结束流
            } catch (Exception ex) {
                // 发射 error 帧：前端按错误码展示提示与兜底文案
                sink.next(errorFrame(ex));
                // 结束流，避免浏览器一直挂着连接
                sink.complete();
            // 结束 catch 块：单次流式请求的异常兜底完成
            }
        // 结束 Flux.create 的 lambda：sink 生命周期到此结束
        });
        // 结束 streamFromLlm 方法体：返回按 8 字切分的打字机流
    }

    // =================== 通道 B：统一检索问答管线（壳主控） ===================

    /**
     * 检索式问答的唯一实现（架构核心）。
     *
     * 链路（与用户确认的目标架构一致）：
     *   1) PREPARING       解析所选主题 → 允许的 chunk/实体/关系范围
     *   2) GRAPH_RETRIEVAL LightRAG /query/data（only_need_context=true）—— 只召回，不生成
     *   3) RECALLING       取出 entities / relationships / chunks
     *   4) FILTERING       按主题范围裁剪（防止单例大图串主题）
     *   5) MERGING         去重
     *   6) RERANKING       llm-service /llm/rerank（cross-encoder，壳侧唯一一次重排）
     *   7) GENERATING      llm-service /llm/generate/stream（唯一 LLM 出口，真流式）
     *   8) PERSISTING      会话消息 + qa_trace
     *
     * 失败策略：llm-service 不可用直接发 error 帧（错误码 LLM_UPSTREAM），
     * 不降级、不猜答案，与用户要求一致。
     *
     * @param topicIds 用户勾选的主题（多选）；空 = 全图不过滤
     */
    private Flux<Map<String, Object>> streamRagPipeline(String query, String mode,
                                                       // 参数续行：多轮历史消息，会拼进 LightRAG 的召回请求
                                                       List<Map<String, String>> history,
                                                       // 参数续行：会话 id（null 就不落库）＋ 主题 / 子主题归属
                                                       String convId, String topicId, String subTopicId,
                                                       // 参数续行：管线 runId（写阶段进度）＋ 用户勾选的主题列表
                                                       String runId, List<String> topicIds,
                                                       // 参数续行：用户可调的生成参数
                                                       double temperature, int topK) {
        // Flux.create 拿到一个 sink：后续每次 sink.next 就往外推一帧 SSE，sink.complete 才真正关连接
        return Flux.create(sink -> {
            // 完整答案缓冲（流结束落库）
            StringBuilder acc = new StringBuilder();
            // 过滤/重排后的最终证据集
            // 最终命中块：重排后真正喂给模型的片段
            List<Map<String, Object>> finalChunks = new ArrayList<>();
            // 最终实体：随证据帧推给前端，用于高亮证据子图
            List<Map<String, Object>> finalEntities = new ArrayList<>();
            // 最终关系：随证据帧推给前端，用于画边
            List<Map<String, Object>> finalRelations = new ArrayList<>();
            // 最终引用：前端来源角标的数据源
            List<Map<String, Object>> finalRefs = new ArrayList<>();
            // try 包住整段流水线：任一步抛错都必须落到 catch 发 error 帧并 complete，否则前端会一直转圈
            try {
                // ---- meta：告诉前端通道、模式、会话、runId ----
                Map<String, Object> meta = frame("meta", null, singleWorkspace, "rag-pipeline", null);
                // source 固定标 rag-pipeline，前端据此切到"检索问答"渲染分支
                meta.put("mode", mode);
                // 有会话才回带 id，前端下一轮追问继续用同一个会话
                if (convId != null) meta.put("conversationId", convId);
                // 回带 runId，前端可并行轮询 /api/pipeline/{runId} 展示进度
                if (runId != null) meta.put("runId", runId);
                // 回带本次参与过滤的主题；null 兜底成空数组，避免前端拿到 undefined 崩掉
                meta.put("topicIds", topicIds == null ? List.of() : topicIds);
                // 回带生成参数：前端/日志据此确认这次用的温度与证据条数
                meta.put("temperature", temperature);
                // 最终证据条数：Python 重排后只保留这么多片段进提示词
                meta.put("topK", topK);
                // 先发 meta：前端拿到它才建气泡，后面的 delta 才知道往哪儿追加
                sink.next(meta);

                // ---- 1) 解析主题范围 ----
                answerPipeline.stage(runId, PipelineStage.PREPARING, "解析主题范围");
                // 推一帧阶段帧：前端步骤条立刻点亮"解析主题范围"，用户能看见管线在动
                sink.next(stageFrame(PipelineStage.PREPARING, "解析主题范围", "java"));
                // 把"勾了哪些主题"翻译成允许的 chunk / 实体 / 关系范围，后面过滤都靠它
                // 子主题过滤：选了子主题时在主题白名单之上做收窄（与同步端点 chat() 同构）
                TopicScopeService.Scope scope = topicScope.resolve(topicIds, effectiveSubTopicId(topicIds, subTopicId));

                // ---- 2) LightRAG 召回（只召回）----
                // BM25 相关模式：xxx_bm25 先映射回 LightRAG 基础模式；纯 bm25 完全跳过 LightRAG
                // （归一化逻辑与同步端点 chat() 共用同一份，见 resolveRetrievalMode）
                RetrievalMode rm = resolveRetrievalMode(mode);
                // 纯 bm25（关键词直查，不查图谱）
                boolean bm25Only = rm.bm25Only();
                // 是否含 bm25 的模式（含纯 bm25 与各种 xxx_bm25）
                boolean bm25Mode = rm.bm25Mode();
                // 剥离后的 LightRAG 基础模式（xxx_bm25 → xxx）
                String baseMode = rm.baseMode();
                // 纯关键词模式不走 LightRAG：召回由 llm-service 的 BM25 完成
                Map<String, Object> inner;
                if (bm25Only) {
                    // 空内层数据：后续 rawChunks/entities/relations 全为空，由 BM25 节点补齐
                    inner = new java.util.LinkedHashMap<>();
                    // 阶段帧告诉用户正在做关键词匹配
                    sink.next(stageFrame(PipelineStage.RECALLING, "关键词匹配中", "llm-service"));
                    answerPipeline.stage(runId, PipelineStage.RECALLING, "BM25 关键词召回");
                } else {
                    answerPipeline.stage(runId, PipelineStage.GRAPH_RETRIEVAL, "LightRAG 召回中");
                    // 补一帧带 mode 的说明：让用户知道这次用的是局部 / 全局 / 混合哪种召回
                    sink.next(stageFrame(PipelineStage.GRAPH_RETRIEVAL, "LightRAG 召回中（" + baseMode + "）", "lightrag"));
                    // 同步调用链：先搭请求，block() 才真正发出并等 LightRAG 返回
                    Map<String, Object> data = lightrag
                            // 链式续行：mode 决定 LightRAG 用哪种召回（local/global/hybrid/mix），两个 60 是 chunk 与实体条数上限
                            .queryContext(singleWorkspace, query, baseMode, recallHistory(history), 60, 60)
                            // 链式收尾：block() 把 Mono 拉成同步结果；召回是流水线第一步，拿不到就无从过滤
                            .block();
                    // 剥掉外层 {status,data} 只留内层业务字段，空结果给空 Map 免去后面判空
                    inner = innerData(data);
                }

                // ---- 3) 取召回结果 ----
                List<Map<String, Object>> rawChunks = asList(inner.get("chunks"));
                // 原始实体：还没按主题裁剪，下面过滤要用
                List<Map<String, Object>> rawEntities = asList(inner.get("entities"));
                // 原始关系：同样等主题过滤后再用
                List<Map<String, Object>> rawRelations = asList(inner.get("relationships"));
                // 原始引用：最后反推"来源文件"角标时做参照
                List<Map<String, Object>> rawRefs = asList(inner.get("references"));
                // 记一次召回阶段进度（写 pipeline_run，前端轮询能读到）
                //   纯 BM25 模式没有 LightRAG 召回，这条计数帧会误导用户，直接跳过
                if (!bm25Only) {
                    answerPipeline.stage(runId, PipelineStage.RECALLING,
                            // 续行：进度说明里带上召回条数，日志页一眼看出召回规模
                            "chunk=" + rawChunks.size() + " entity=" + rawEntities.size());
                    // 再推阶段帧给前端：显示召回了多少片段、多少实体
                    sink.next(stageFrame(PipelineStage.RECALLING,
                            // 续行：前端步骤条的副标题文案
                            "召回 chunk " + rawChunks.size() + " · entity " + rawEntities.size(),
                            // 续行：车道来源标为 lightrag，前端把该阶段归到召回泳道
                            "lightrag"));
                }

                // ---- 4~7) 交给 llm-service 的 langgraph 子管道 ----
                // Java 只做"总管道"该做的事：召回完毕 → 把原始召回 + 主题范围交给子管道。
                // 子管道内部：过滤 → 合并 → 重排 → 拼提示词 → 流式生成，并逐帧回报进度。
                // 这样"过滤/合并/重排/生成"只有一份实现（Python），Java 不重复造轮子。
                boolean scoped = !scope.unrestricted;
                // 选了子主题、但该子主题下白名单全空 = 该子主题确实没有任何可用内容。
                //   典型场景：选了一个还没放文档的子主题，或它的映射回填失败。
                //   此时直接诚实回答，不调 LLM —— 否则模型会拿着空证据凭空编一个答案。
                //   只在子主题维度生效：主题级路径的既有行为保持不变（见下面那条兜底）。
                if (scoped && scope.subTopicId != null && !scope.subTopicId.isBlank()
                        && scope.docMd5s.isEmpty()
                        && scope.entityKeys.isEmpty() && scope.relationKeys.isEmpty()) {
                    // 兜底话术：明确告诉用户"这个子图下没有内容"，而不是让模型凭空编答案
                    String msg = "所选子主题下没有可检索的内容，无法回答该问题。";
                    // 把这句兜底话术写进累积器，保证落库的答案与推给前端的完全一致
                    acc.append(msg);
                    // 作为 delta 帧推给前端，用户看到的是一条正常的回答气泡
                    sink.next(frame("delta", msg, singleWorkspace, null, null));
                    // 进度条跳到"保存结果"，让用户知道流程没有卡住，而是正常收尾
                    answerPipeline.stage(runId, PipelineStage.PERSISTING, "保存结果");
                    // 即便没有真实答案，也要把这条问答写进会话与 trace，日志页才查得到
                    String qaId = persistAndTrace(convId, topicId, subTopicId, query, acc.toString(), mode,
                            // 参数续行：实体 / 关系 / 引用 / 命中块，一并写进 qa_trace 供日志页回看
                            finalEntities, finalRelations, finalRefs, finalChunks);
                    // 标记管线正常结束，前端进度条收绿
                    answerPipeline.finish(runId);
                    // 发结束帧，前端据此收尾流式气泡、解除输入框禁用
                    // 顺带回带 qaId：前端"看 AI 走过的图"按钮靠它拼 /graph?topicId=xxx&qaTraceId=yyy
                    sink.next(streamEndFrame(singleWorkspace, qaId));
                    // 关闭 Flux，SSE 连接才会真正断开；漏了这一步前端会一直等
                    sink.complete();
                    // 直接返回，后面的子管道调用一行都不用跑
                    return;
                // if (白名单全空) 分支结束：范围为空时不进入子管道
                }
                // 极端情况：严格模式下召回结果为空 → 不调 LLM，直接诚实回答
                //   带 bm25 的模式例外：LightRAG 可以没有召回，BM25 仍可能有命中，交给子管道判断
                if (!bm25Mode && scoped && rawChunks.isEmpty() && rawEntities.isEmpty() && rawRelations.isEmpty()) {
                    // 兜底话术：明确告诉用户"筛选后没东西"，而不是让模型凭空编一个答案
                    String msg = "根据所选主题的检索结果，无法回答该问题。";
                    // 把这句兜底话术写进累积器，保证落库的答案与推给前端的完全一致
                    acc.append(msg);
                    // 作为 delta 帧推给前端，用户看到的是一条正常的回答气泡
                    sink.next(frame("delta", msg, singleWorkspace, null, null));
                    // 进度条跳到"保存结果"，让用户知道流程没有卡住，而是正常收尾
                    answerPipeline.stage(runId, PipelineStage.PERSISTING, "保存结果");
                    // 即便没有真实答案，也要把这条问答写进会话与 trace，日志页才查得到
                    String qaId = persistAndTrace(convId, topicId, subTopicId, query, acc.toString(), mode,
                            // 参数续行：实体 / 关系 / 引用 / 命中块，一并写进 qa_trace 供日志页回看
                            finalEntities, finalRelations, finalRefs, finalChunks);
                    // 标记管线正常结束，前端进度条收绿
                    answerPipeline.finish(runId);
                    // 发结束帧，前端据此收尾流式气泡、解除输入框禁用
                    // 顺带回带 qaId：前端"看 AI 走过的图"按钮靠它拼 /graph?qaTraceId=xxx
                    sink.next(streamEndFrame(singleWorkspace, qaId));
                    // 关闭 Flux，SSE 连接才会真正断开；漏了这一步前端会一直等
                    sink.complete();
                    // 直接返回，后面的子管道调用一行都不用跑
                    return;
                // if (答案已缓存) 分支结束：命中缓存时不会走到下面的子管道调用
                }

                // 主题元数据：壳只负责从库里取"用户选了哪些主题"，提示词由 llm-service 渲染
                List<Map<String, Object>> topicRefs = topicRefs(topicIds);

                // 逐帧消费子管道输出：stage / references / evidence / delta / error
                for (String line : llmService.answerStream(
                        // 用户问题 + 主题元数据，子管道据此渲染提示词并生成回答
                        query, topicRefs, history,
                        // 三路原始召回结果（chunk / 实体 / 关系），子管道负责过滤与重排
                        rawChunks, rawEntities, rawRelations,
                        // 是否开启主题严格模式：false 表示不限主题，全库召回
                        scoped,
                        // 三条主题白名单：docMd5s 管文档、entityKeys/relationKeys 管图对象
                        scope.docMd5s, scope.entityKeys, scope.relationKeys,
                        // 用户可调：采样温度 + 最终证据条数（Python 重排时按 top_k 截断）
                        temperature, topK,
                        // 本次模式与工作区：Python 侧据此决定是否追加 BM25 关键词召回
                        mode, singleWorkspace,
                        // 本次生效的子主题 id（空 = 只做主题级过滤）：
                        // 白名单已在 Java 侧收窄，这里传 id 只为了让子管道标注阶段并对 BM25 命中做同样口径的收窄
                        scope.subTopicId).toIterable()) {
                    // 把子管道吐的一行 NDJSON 文本解析成 JSON 节点；坏帧会抛异常走统一错误处理
                    JsonNode n = mapper.readTree(line);
                    // 取出帧类型，后面按类型分派处理
                    String type = n.path("type").asText("");
                    // 阶段帧：子管道每推进一步就报一次，用于驱动前端步骤条
                    if ("stage".equals(type)) {
                        // 子管道阶段：同步推进 pipeline_run（真实阶段，不再是"一次性补报"）
                        PipelineStage st = mapRemoteStage(n.path("stage").asText(""));
                        // 只有能映射到本地枚举的阶段才落库，未知阶段忽略，避免写坏状态机
                        if (st != null) {
                            // 把阶段与附带计数写进 pipeline_run，日志页可据此还原时间线
                            answerPipeline.stage(runId, st, n.path("note").asText(""));
                        // if (st != null) 结束：未知阶段已跳过，不写台账
                        }
                        // 原样转发给前端：步骤条与"已等 Ns"由前端渲染
                        Map<String, Object> f = new LinkedHashMap<>();
                        // 帧类型固定为 stage，前端据此走阶段分支
                        f.put("type", "stage");
                        // 阶段 key（如 filtering），前端用它查映射表决定跳到第几步
                        f.put("stage", n.path("stage").asText(""));
                        // 阶段中文名，前端直接显示在状态栏
                        f.put("label", n.path("label").asText(""));
                        // 附加说明（如"40 → 6"的过滤计数），前端拼在阶段名后面
                        f.put("note", n.path("note").asText(""));
                        // 车道来源：这条阶段由 AI 子管道执行，前端据此归到第三车道
                        f.put("source", "llm-service");
                        // 把组装好的阶段帧推给前端，浏览器立即更新进度
                        sink.next(f);
                    // 增量帧：模型边生成边吐的正文片段
                    } else if ("delta".equals(type)) {
                        // 取出本帧的文本片段，缺失时按空串处理
                        String text = n.path("text").asText("");
                        // 空片段直接丢掉，避免向前端推空帧造成无意义的渲染
                        if (!text.isEmpty()) {
                            // 累积到全文缓冲，流结束后统一落库、写 trace
                            acc.append(text);
                            // 立即转发给前端，用户看到逐字打字效果
                            sink.next(frame("delta", text, singleWorkspace, null, null));
                        // if (!text.isEmpty()) 结束：空片段已丢弃
                        }
                    // 引用帧：子管道重排后给出的最终来源文件清单
                    } else if ("references".equals(type)) {
                        // 子管道重排后才知道最终来源文件；这里一边记一边转发
                        finalRefs = asList(mapper.convertValue(n.get("references"), List.class));
                        // 没有引用就不发帧，前端不会显示空的"参考来源"区块
                        if (!finalRefs.isEmpty()) {
                            // 复制一份新列表再发，防止后续改动影响已发出的数据
                            sink.next(frame("references", null, singleWorkspace, null,
                                    // 续行：拷贝成新 ArrayList，避免下游改动影响已发出的引用清单
                                    new ArrayList<Object>(finalRefs)));
                        // if (!finalRefs.isEmpty()) 结束：空引用不发帧
                        }
                    // 证据帧：过滤后真正进入 LLM 的实体/关系/chunk
                    } else if ("evidence".equals(type)) {
                        // 过滤后的证据才发：右侧子图 = 真正进 LLM 的实体/关系
                        JsonNode ev = n.get("evidence");
                        // 证据体缺失时跳过，不向前端推半成品
                        if (ev != null) {
                            // 抽出实体列表并统一转成 List，兼容后端可能给的多形态
                            finalEntities = asList(mapper.convertValue(ev.get("entities"), List.class));
                            // 抽出关系列表，同样做类型归一
                            finalRelations = asList(mapper.convertValue(ev.get("relations"), List.class));
                            // 子管道把"重排后真正进 prompt 的 chunks"一并回传：
                            // 日志页据此展示每个回答用了哪些片段、来自哪篇文档
                            finalChunks = asList(mapper.convertValue(ev.get("chunks"), List.class));
                            // 组装证据体：只放实体与关系，chunk 单独落库不进图
                            Map<String, Object> body = new LinkedHashMap<>();
                            // 实体数组放进证据体
                            body.put("entities", finalEntities);
                            // 关系数组放进证据体
                            body.put("relations", finalRelations);
                            // 再包一层帧对象，加 type 字段供前端分派
                            Map<String, Object> f = new LinkedHashMap<>();
                            // 帧类型固定为 evidence
                            f.put("type", "evidence");
                            // 证据体挂在 evidence 字段下
                            f.put("evidence", body);
                            // 推给前端，右侧子图立即按新证据重绘
                            sink.next(f);
                        // if (ev 非空/过滤后仍有证据) 结束：无证据就不推帧
                        }
                    // 错误帧：子管道内部出错，需要转成统一异常
                    } else if ("error".equals(type)) {
                        // 按子管道给的 code 分类：LLM_AUTH_FAILED / LLM_QUOTA_EXCEEDED / LLM_UPSTREAM
                        throw new ApiException(remoteCode(n.path("code").asText("")),
                                // 错误原因优先用子管道给的文案，缺失时给一句兜底
                                n.path("error").asText("生成失败"));
                    // error 帧分支结束：异常已抛出，由外层统一转成 SSE error 帧
                    }
                // while (子管道逐行读流) 结束：NDJSON 已读到末尾
                }

                // ---- 8) 落库 ----
                // 记落库阶段进度：前端显示"保存结果"
                answerPipeline.stage(runId, PipelineStage.PERSISTING, "保存结果");
                // 推阶段帧：让前端进度条走到最后一格，而不是停在"生成回答"
                sink.next(stageFrame(PipelineStage.PERSISTING, "会话与问答留痕已保存", "java"));
                // 会话消息 + qa_trace 一次写全，便于日志页回看本轮证据
                String qaId = persistAndTrace(convId, topicId, subTopicId, query, acc.toString(), mode,
                        // 参数续行：实体 / 关系 / 引用 / 命中块
                        finalEntities, finalRelations, finalRefs, finalChunks);
                // 管线收尾置为完成，前端轮询才会停下
                answerPipeline.finish(runId);
                // 补 stream_end 帧：前端据此关掉打字机、解除输入框禁用
                // 顺带回带 qaId：前端"看 AI 走过的图"按钮靠它拼 /graph?qaTraceId=xxx
                sink.next(streamEndFrame(singleWorkspace, qaId));
                // 关流：不关的话 SSE 连接要挂到超时才断，用户侧表现为"一直在转圈"
                sink.complete();
            // 统一兜底：召回、重排、生成任一步抛错都落到这里
            } catch (Exception ex) {
                // 任何失败都明确报错（不降级、不返回半成品答案）
                // 管线标记失败并带上原因，日志页能直接看到失败环节
                answerPipeline.fail(runId, ex.getMessage());
                // 记一条 warn 日志：排查时可对照前端收到的错误码
                log.warn("[ChatController] 问答管线失败: {}", ex.getMessage());
                // 发 error 帧：把错误码 / 用户提示 / 兜底文案交给前端渲染
                sink.next(errorFrame(ex));
                // 关流：异常后不关连接会让前端永远等不到结束
                sink.complete();
            // catch 分支结束：本轮问答已用 error 帧收口
            }
        // 结束 Flux.create 的 lambda：sink 的生命周期到此收口
        });
    // streamRagPipeline 方法结束
    }

    /**
     * 构造 stage 帧：前端三车道面板据此高亮当前阶段。
     *
     * @param source 该阶段由谁执行：java（总管道）/ lightrag（召回）/ llm-service（AI 子管道）
     */
    private static Map<String, Object> stageFrame(PipelineStage stage, String note, String source) {
        // 用 LinkedHashMap 保序：SSE 帧字段顺序稳定，前端日志更好读
        Map<String, Object> f = new LinkedHashMap<>();
        // 帧类型固定为 stage，前端据此走阶段分支
        f.put("type", "stage");
        // 阶段枚举的机器名（如 recalling），前端用它匹配步骤条
        f.put("stage", stage.key());
        // 阶段的中文显示名，直接渲染到步骤条上
        f.put("label", stage.label());
        // 阶段在总进度里的百分比，驱动进度条宽度
        f.put("progress", stage.progress());
        // 车道来源：前端按它把阶段归到 Java / LightRAG / AI 子管道三条泳道
        f.put("source", source == null ? "java" : source);
        // 备注可选：没有就省略该字段，前端按缺省处理
        if (note != null) f.put("note", note);
        // 返回帧对象，由调用方 sink.next 推给浏览器
        return f;
    // stageFrame 方法结束
    }

    /**
     * llm-service 子管道的阶段名 → Java 总管道的 PipelineStage。
     *
     * 为什么要映射：两侧阶段命名不同（Python 的 building_prompt 在总管道里算"生成回答"）。
     * 找不到映射时返回 null：只转发给前端，不写 pipeline_run，避免非法 key 污染台账。
     */
    private static PipelineStage mapRemoteStage(String key) {
        // 子管道没给阶段名时直接返回 null，调用方据此跳过落库
        if (key == null) return null;
        // 按子管道的阶段 key 做等值分派，逐个翻译成 Java 侧枚举
        switch (key) {
            // 主题过滤 → FILTERING
            case "filtering": return PipelineStage.FILTERING;
            // 多路结果去重合并 → MERGING
            case "merging": return PipelineStage.MERGING;
            // LLM 重排 → RERANKING
            case "reranking": return PipelineStage.RERANKING;
            // 拼提示词在总管道口径里同属"生成回答"，与下一行共用同一分支
            case "building_prompt":
            // 流式生成 → GENERATING
            case "generating": return PipelineStage.GENERATING;
            // 未知阶段一律返回 null：只转发给前端，不写台账，避免污染状态机
            default: return null;
        // switch 结束：所有阶段字符串都已映射或落到 default
        }
    // mapRemoteStage 方法结束
    }

    /**
     * llm-service 错误帧里的 code → 壳的错误码。
     *
     * 关键理由：Key 失效（401/403）和普通上游 5xx 对用户的含义完全不同——
     * 前者重试无用、必须管理员改 .env；后者可以稍后重试。
     * 未知 code 一律退回 LLM_UPSTREAM，保证前端永远有可渲染的错误码。
     */
    private static GraphQaErrorCode remoteCode(String code) {
        // 子管道没给错误码时一律按"上游故障"处理，保证调用方拿到的永远不是 null
        if (code == null) return GraphQaErrorCode.LLM_UPSTREAM;
        // 按错误码字符串做等值分派，翻译成 Java 侧枚举
        switch (code) {
            // 密钥无效：重试无用，必须管理员改 .env，前端据此展示"联系管理员"
            case "LLM_AUTH_FAILED": return GraphQaErrorCode.LLM_AUTH_FAILED;
            // 额度耗尽 / 配额不足：提示用户稍后重试或充值
            case "LLM_QUOTA_EXCEEDED": return GraphQaErrorCode.LLM_QUOTA_EXCEEDED;
            // 被上游限流：与额度类区分开，文案侧重"请求太快，稍后再试"
            case "LLM_RATE_LIMITED": return GraphQaErrorCode.LLM_RATE_LIMITED;
            // 未知错误码：退回兜底码，避免前端拿到无法渲染的值
            default: return GraphQaErrorCode.LLM_UPSTREAM;
        // switch 结束：未知 code 已落到兜底分支
        }
    // remoteCode 方法结束
    }

    /** 取 LightRAG 返回的内层 data（外层是 {status,data:{...}}）。 */
    @SuppressWarnings("unchecked")
    // 剥外层信封：上游结构是 {status, data:{...}}，这里只要内层那份业务数据
    private static Map<String, Object> innerData(Map<String, Object> data) {
        // 上游整体失败时 data 为 null，直接给空 Map，调用方无需再判空
        if (data == null) return Map.of();
        // 取外层信封里的 data 字段
        Object inner = data.get("data");
        // 只有确实是对象才强转返回；类型不符时也退回空 Map，避免 ClassCastException 打断整条流
        return inner instanceof Map ? (Map<String, Object>) inner : Map.of();
    // innerData 方法结束
    }

    /** 把任意对象转成 Map 列表（只保留 Map 元素，过滤脏数据）。 */
    @SuppressWarnings("unchecked")
    // 宽松转列表：上游字段类型不稳定，这里统一洗成"只含 Map 的列表"
    private static List<Map<String, Object>> asList(Object o) {
        // 结果容器：脏元素被丢掉，因此长度可能小于原列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 只有列表形态才有元素可遍历；其它类型一律当空处理
        if (o instanceof List) {
            // 逐个检查元素：LightRAG 偶尔会混进 null 或字符串
            for (Object it : (List<Object>) o) {
                // 只接受 Map 元素，其余类型跳过（过滤脏数据，保证下游可以直接 get 字段）
                if (it instanceof Map) out.add((Map<String, Object>) it);
            // 元素遍历结束
            }
        // 列表类型判断结束
        }
        // 返回干净列表；空结果也不会是 null，调用方可以直接 size()
        return out;
    // asList 方法结束
    }

    /**
     * effectiveSubTopicId —— 算出本次检索真正生效的子主题 id。
     *
     * 规则：
     *   - 没传子主题 → 返空串（只做主题级过滤，行为与旧版一致）；
     *   - 跨主题提问（勾了多个主题）→ 返空串：子主题从属于单个主题，
     *     跨主题时按子主题收窄会裁掉其它主题的内容，语义上不成立。
     *
     * 同步端点 chat() 与流式端点 chatStream() 都调它，保证两端行为同构。
     *
     * @param topicIds   本次参与检索的主题 id 列表
     * @param subTopicId 前端传来的子主题 id（可空）
     * @return 真正生效的子主题 id（空串 = 不按子主题过滤）
     */
    private static String effectiveSubTopicId(List<String> topicIds, String subTopicId) {
        // 没传子主题：不过滤子主题
        if (subTopicId == null || subTopicId.isBlank()) return "";
        // 跨主题：子主题归属不明确，退化成只做主题级过滤
        if (topicIds != null && topicIds.size() > 1) return "";
        // 单主题（且至少有一个）：按子主题收窄
        return subTopicId.trim();
    }

    /**
     * 只保留 user/assistant 历史，供 LightRAG 做指代消解。
     *
     * 会话摘要以 role=system 存在，只给 llm-service 的生成节点用；
     * LightRAG 的 conversation_history 只接受对话双方，混入 system 可能被上游忽略或报错。
     */
    private static List<Map<String, String>> recallHistory(List<Map<String, String>> history) {
        // 空历史直接返回空列表，调用方无需判空
        if (history == null || history.isEmpty()) return List.of();
        // 结果容器
        List<Map<String, String>> out = new ArrayList<>();
        for (Map<String, String> m : history) {
            // 跳过 system（摘要），其余原样保留顺序
            if ("system".equalsIgnoreCase(m.getOrDefault("role", ""))) continue;
            out.add(m);
        }
        return out;
    }

    /**
     * 取所选主题的元数据（id / title / description），交给 llm-service 渲染提示词。
     *
     * 壳只负责"查库拿数据"，不拼任何提示词文案；
     * 主题不存在/查库失败时用 id 兜底，保证问答不因元数据缺失而中断。
     */
    private List<Map<String, Object>> topicRefs(List<String> topicIds) {
        // 结果容器：LinkedHashMap 保证字段顺序稳定，便于排查
        List<Map<String, Object>> out = new ArrayList<>();
        if (topicIds == null) return out;
        for (String id : topicIds) {
            // 跳过空 id：前端偶尔会传 "a,,b"
            if (id == null || id.isBlank()) continue;
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", id);
            // 默认标题用 id 兜底
            String title = id;
            // 默认描述空串
            String desc = "";
            try {
                Topic t = topicMapper.selectById(id);
                if (t != null) {
                    title = t.getTitle() == null ? id : t.getTitle();
                    desc = t.getDescription() == null ? "" : t.getDescription();
                }
            } catch (Exception ex) {
                // 查库失败不影响回答：只丢描述，标题退化成 id
                log.warn("[ChatController] 读取主题 {} 失败: {}", id, ex.getMessage());
            }
            e.put("title", title);
            e.put("description", desc);
            out.add(e);
        }
        return out;
    }

    /**
     * 构造 references（引用角标数据源）。
     *
     * 只用最终 chunk 的来源文件：这样引用列表与"实际进 prompt 的片段"严格一致，
     * 不会出现"引用了没给模型看过的文件"。
     */
    private static List<Map<String, Object>> buildReferences(List<Map<String, Object>> chunks,
                                                             // 参数续行：LightRAG 原始引用，用来补更准确的 reference_id
                                                             List<Map<String, Object>> rawRefs) {
        // file_path → reference（去重，保持首次出现顺序）
        Map<String, Map<String, Object>> byPath = new LinkedHashMap<>();
        // 只遍历最终命中块：保证引用文件与真的喂进提示词的片段一一对应
        for (Map<String, Object> c : chunks) {
            // 取片段来源文件路径；字段缺失时得到空串而不是 null
            String path = String.valueOf(c.getOrDefault("file_path", ""));
            // 空路径或字符串 "null" 都视为没有来源，跳过（否则前端会显示一行空白引用）
            if (path.isBlank() || "null".equals(path)) continue;
            // 同一文件只保留第一次出现，引用列表按文件去重
            if (byPath.containsKey(path)) continue;
            // 新建一条引用记录：本方法只填文件与占位 id，稍后用原始引用补真 id
            Map<String, Object> ref = new LinkedHashMap<>();
            // reference_id：优先沿用 LightRAG 的原始 id（前端跳转原文用），否则用 chunk_id
            ref.put("reference_id", String.valueOf(c.getOrDefault("chunk_id", "")));
            // 文件路径是前端展示"来源：xxx.pdf"的依据
            ref.put("file_path", path);
            // 以路径为键存入，后续同文件直接命中跳过
            byPath.put(path, ref);
        // 命中块遍历结束
        }
        // 用原始 references 补 reference_id（同一 file_path 时以 LightRAG 的为准）
        for (Map<String, Object> r : rawRefs) {
            // 取原始引用的文件路径，用来和上面建好的引用对应
            String path = String.valueOf(r.getOrDefault("file_path", ""));
            // 只在"最终命中块里也出现过这个文件"时才补，避免引入没进提示词的文件
            Map<String, Object> ref = byPath.get(path);
            // 原始引用确实带 id 才覆盖
            if (ref != null && r.get("reference_id") != null) {
                // 用 LightRAG 的原始 id 覆盖 chunk_id，前端跳转原文更准确
                ref.put("reference_id", r.get("reference_id"));
            // 单条原始引用的补 id 判断结束
            }
        // 原始 references 遍历结束
        }
        // 按首次出现顺序输出引用列表
        return new ArrayList<>(byPath.values());
    // buildReferences 方法结束
    }

    /**
     * 同步版生成（纯 LLM 通道用）：消费 llm-service 的流并把 delta 拼成完整答案。
     * 之所以走流式端点再拼：保证"所有 LLM 调用只有 /llm/* 一个出口"，
     * 同时同步端点也能拿到完整文本。
     */
    private String generateOnce(String system, String question,
                                List<Map<String, String>> history, double temperature) {
        // 累加器：把流式增量拼成一段完整文本，供同步端点一次性返回
        StringBuilder sb = new StringBuilder();
        // 同步消费 llm-service 的行流（toIterable 把 Flux 拉成阻塞迭代器）
        for (String line : llmService.freeChatStream(system, question, history, temperature).toIterable()) {
            // 先声明解析结果，try 里赋值，catch 里直接跳过这行
            JsonNode n;
            // 单行解析单独 try：一行坏数据不能把整次生成搞挂
            try {
                // 行 → JSON 树
                n = mapper.readTree(line);
            // 解析失败的兜底：一行坏 JSON 只丢这一行，别把整次生成拖挂
            } catch (Exception ignore) {
                // 坏帧直接跳过：不影响其余增量
                continue;
            // 单行解析的 try/catch 结束
            }
            // 取帧类型：delta 是文本增量，error 是上游报错
            String type = n.path("type").asText("");
            // 文本增量：只累加，不往外发（同步端点最后一次性返回）
            if ("delta".equals(type)) {
                // 追加本段文本，缺字段按空串处理
                sb.append(n.path("text").asText(""));
            // 非 delta 帧里还可能有 error，需要单独处理
            } else if ("error".equals(type)) {
                // 上游报错：按 code 分类（Key 失效 / 额度限流 / 其它）
                throw new ApiException(remoteCode(n.path("code").asText("")),
                        // 取上游错误描述，缺省给"生成失败"
                        n.path("error").asText("生成失败"));
            // error 帧分支结束
            }
        // 同步消费的行流遍历结束
        }
        // 返回拼好的完整答案
        return sb.toString();
    // generateOnce 方法结束
    }

    /** 落库：会话消息 + qa_trace（失败只告警，不影响已生成的答案）。 */
    private String persistAndTrace(String convId, String topicId, String subTopicId,
                                 // 参数续行：本轮问题与完整答案
                                 String query, String answer, String mode,
                                 // 参数续行：检索产物：实体
                                 List<Map<String, Object>> entities,
                                 // 参数续行：检索产物：关系
                                 List<Map<String, Object>> relations,
                                 // 参数续行：检索产物：引用
                                 List<Map<String, Object>> refs,
                                 // 参数续行：检索产物：命中块
                                 List<Map<String, Object>> chunks) {
        // 只有绑定了会话才写历史消息；无会话的一次性问答不落库
        if (convId != null) {
            // 会话写库单独 try：数据库抖动不能让用户已经看到的答案变成错误
            try {
                // 写 user + ai 两条消息，来源标记 rag-pipeline 供前端展示通道标签
                persistPair(convId, mode, "rag-pipeline", query, answer, refs);
            // 写库失败的兜底：只影响历史记录，不影响已经发出的答案
            } catch (Exception e) {
                // 只告警：消息丢了顶多历史记录少一条，答案已经下发成功
                log.warn("[ChatController] 会话持久化失败: {}", e.getMessage());
            // 会话写库的 try/catch 结束
            }
        // 有会话才落库的分支结束
        }
        // trace 与消息互不影响，各自独立 try
        try {
            // 把问题、答案、模式与四类检索产物写进 qa_trace，日志页据此复现整轮问答
            return qaTraceService.record(convId, topicId, subTopicId, query, answer, mode,
                    // 续行：实体 / 关系 / 引用 / 命中块
                    entities, relations, refs, chunks);
        // trace 写库失败的兜底：日志页会少一条记录，但回答已经交付
        } catch (Exception e) {
            // trace 写失败只告警：缺少这条记录会让日志页查不到本轮，但不影响回答
            log.warn("[ChatController] qa_trace 写库失败: {}", e.getMessage());
            // 写失败 → 没有 qa_id 可回传
            return null;
        // trace 写库的 try/catch 结束
        }
    // persistAndTrace 方法结束
    }

    // =================== 通道 B：单例 LightRAG 流式 ===================

    /**
     * 检索式流式：订阅单例 LightRAG 的 NDJSON 流，逐行转成前端 SSE 帧。
     * LightRAG /query/stream 返回 NDJSON：
     *   {"references":[...]}  →  转成 {"type":"references",...}
     *   {"response":"增量"}    →  转成 {"type":"delta","delta":"增量"}
     * 流结束再补一个 {"type":"stream_end"}。
     *
     * @param query   用户问题
     * @param mode    LightRAG 模式
     * @param history 历史消息（支持多轮记忆）
     * @param convId  会话 id（NULL = 不持久化；非空 = 流结束自动写库）
     * @param topicId 主题 id（写 ai 消息用，可空）
     * @param subTopicId 子主题 id（可空）
     */
    // =================== 工具方法 ===================

    /**
     * frame —— 统一的 SSE 帧工厂。
     *
     * @param type      帧类型：meta / references / delta / stream_end
     * @param delta     增量文本（delta 帧用）
     * @param workspace workspace 标签
     * @param source    数据来源：pure-llm / lightrag（meta 帧用）
     * @param references 引用列表（references 帧用）
     */
    // 定义私有静态方法 frame，构造 SSE 帧对象
    private static Map<String, Object> frame(String type, String delta,
                                             // 参数续行：workspace 与数据来源标签
                                             String workspace, String source,
                                             // 参数续行：引用列表，仅 references 帧会带
                                             List<Object> references) {
        // 创建有序 Map 保持字段顺序
        Map<String, Object> f = new LinkedHashMap<>();
        // 设置帧类型
        f.put("type", type);
        // 如果 delta 非空，添加增量文本
        if (delta != null) f.put("delta", delta);
        // 如果 workspace 非空，添加工作空间标识
        if (workspace != null) f.put("workspace", workspace);
        // 如果 source 非空，添加数据来源
        if (source != null) f.put("source", source);
        // 如果 references 非空，添加引用列表
        if (references != null) f.put("references", references);
        // 返回构造好的帧对象
        return f;
        // 结束 frame 方法体：一个可直接被 WebFlux 序列化成 SSE data 行的 Map
    }

    /**
     * stream_end 帧工厂 —— 额外回带本轮问答的 qa_id。
     *
     * <p>为什么需要：前端每条 AI 回答下方有个"📍 看 AI 走过的图"按钮，
     * 点击后要跳到 {@code /graph?topicId=xxx&qaTraceId=yyy}。这个 qaTraceId
     * 就是 qa_trace 表的主键，只有落库那一刻才生成 —— 所以必须在
     * stream_end 帧里回带，前端才能拿到它。
     *
     * @param workspace workspace 标签
     * @param qaId      本轮 qa_trace 主键（写库失败时为 null，此时不带该字段）
     */
    // 私有静态方法：构造 stream_end 帧
    private static Map<String, Object> streamEndFrame(String workspace, String qaId) {
    // 方法体开始
        // 先用通用工厂造出基础帧
        Map<String, Object> f = frame("stream_end", null, workspace, null, null);
        // 有 qaId 才加字段：没有就不塞 null，前端按"字段不存在"处理更省事
        if (qaId != null && !qaId.isBlank()) {
        // if 体开始
            // 回带 qaId：前端据此拼"看 AI 走过的图"的跳转地址
            f.put("qaId", qaId);
        // if 体结束
        }
        // 返回帧对象
        return f;
    // 方法体结束
    }

    /** error 帧工厂（按错误码渲染，前端按 audience 决定展示谁）。 */
    // 定义私有静态方法 errorFrame，构造错误帧对象
    private static Map<String, Object> errorFrame(Throwable ex) {
        // 创建有序 Map 保持字段顺序
        Map<String, Object> f = new LinkedHashMap<>();
        // 设置帧类型为 error
        f.put("type", "error");
        // 解析错误码
        com.lightrag.easygraph.error.GraphQaErrorCode code = com.lightrag.easygraph.error.GraphQaErrorCode.UNKNOWN;
        // ApiException 自带业务错误码，普通异常回落到 UNKNOWN
        if (ex instanceof com.lightrag.easygraph.error.ApiException) {
            // 取出业务错误码，用于决定提示文案与受众
            code = ((com.lightrag.easygraph.error.ApiException) ex).getCode();
        // 结束 if 块：错误码解析完成
        }
        // 添加错误码
        f.put("code", code.code);
        // 添加用户可见的错误消息
        f.put("message", code.userMessage);
        // 添加管理员提示信息
        f.put("adminHint", code.adminHint);
        // 添加目标受众标识
        f.put("audience", code.audience);
        // 兜底文案（按错误码取一条），让前端在 chat UI 显示
        f.put("fallback", com.lightrag.easygraph.pipeline.FallbackReplies.pick(code));
        // 返回构造好的错误帧
        return f;
        // 结束 errorFrame 方法体：错误码 + 文案 + 兜底话术
    }

    /** 兼容旧调用点（纯字符串版本）的 errorFrame。 */
// 注解，为类、方法或字段提供元数据
    @SuppressWarnings("unused")
    // 定义私有静态方法 errorFrame，构造错误帧对象（字符串版本，兼容旧调用）
    private static Map<String, Object> errorFrame(String msg) {
        // 创建有序 Map 保持字段顺序
        Map<String, Object> f = new LinkedHashMap<>();
        // 设置帧类型为 error
        f.put("type", "error");
        // 设置错误码为 UNKNOWN
        f.put("code", "UNKNOWN");
        // 设置错误消息
        f.put("message", msg == null ? "unknown error" : msg);
        // 设置目标受众为用户
        f.put("audience", "user");
        // 返回构造好的错误帧
        return f;
        // 结束 errorFrame（字符串重载）方法体：仅保证旧调用点拿到合法的 error 帧
    }

    /**
     * buildContextOnly —— bypass 模式：把检索到的 chunks 拼成"仅上下文"字符串。
     */
// 注解，为类、方法或字段提供元数据
    @SuppressWarnings("unchecked")
    // 定义私有静态方法 buildContextOnly，构建仅上下文字符串
    private static String buildContextOnly(Map<String, Object> data) {
        // 如果 data 为空，返回空字符串
        if (data == null) return "";
        // 获取 chunks 字段
        Object chunks = data.get("chunks");
        // 创建 StringBuilder 用于拼接
        StringBuilder sb = new StringBuilder();
        // 如果 chunks 是 List 类型
        if (chunks instanceof List) {
            // 遍历每个 chunk
            for (Object c : (List<Object>) chunks) {
                // 如果 chunk 是 Map 类型
                if (c instanceof Map) {
                    // 尝试获取 content 字段
                    Object t = ((Map<String, Object>) c).get("content");
                    // 如果 content 为空，尝试获取 text 字段
                    if (t == null) t = ((Map<String, Object>) c).get("text");
                    // 如果内容非空，拼接文本并加换行
                    if (t != null) sb.append(t).append("\n\n");
                // 结束 if 块：非 Map 的 chunk 直接跳过
                }
            // 结束 for 循环：所有 chunk 已拼接
            }
        // 结束 if 块：chunks 不是列表时什么都不拼
        }
        // 返回去空格后的结果
        return sb.toString().trim();
        // 结束 buildContextOnly 方法体：得到只有原文、没有模型总结的上下文
    }

    /**
     * persistPair —— 把"用户问 + AI 答"两条消息写入会话记忆 + 自动检查摘要。
     *
     * @param conversationId 会话 id
     * @param mode           本轮的查询模式
     * @param source         通道来源 lightrag / pure-llm
     * @param userText       用户问题文本
     * @param aiText         AI 回答文本
     * @param refs           AI 回答的引用列表（仅检索模式）
     */
// 定义无返回值的方法，执行操作但不返回结果
    private void persistPair(String conversationId, String mode, String source,
                            // 参数续行：用户问题与 AI 答案原文
                            String userText, String aiText, Object refs) {
        // try 包裹整段写库：会话持久化是副作用，失败不能影响已经返回的答案
        try {
            // user 消息
            Message u = new Message();
            // 生成用户消息 ID
            u.setId("msg_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            // 设置角色为 user
            u.setRole("user");
            // 设置用户问题文本
            u.setContentText(userText);
            // HTML 内容暂不渲染
            u.setContentHtml(null);
            // 用户消息不需要 mode
            u.setMode(null);
            // 用户消息不需要 source
            u.setSource(null);
            // 用户消息不需要引用
            u.setRefsJson(null);
            // 追加用户消息到会话
            convService.appendMessage(conversationId, u);
            // ai 消息
            Message a0 = new Message();
            // 生成 AI 消息 ID
            a0.setId("msg_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            // 设置角色为 ai
            a0.setRole("ai");
            // 设置 AI 回答文本
            a0.setContentText(aiText);
            // HTML 暂不渲染（前端用 markdown 库再渲；后端只存文本）
            a0.setContentHtml(null);
            // 设置查询模式
            a0.setMode(mode);
            // 设置数据来源
            a0.setSource(source);
            // 如果有引用，序列化为 JSON
            if (refs != null) {
                // 序列化可能因循环引用/非法类型失败，单独兜住
                try {
                    // 引用对象转 JSON 字符串，存进 refs_json 列
                    a0.setRefsJson(mapper.writeValueAsString(refs));
                // 捕获序列化异常：引用丢了也不能让消息写不进去
                } catch (Exception e) {
                    // 序列化失败则设为 null
                    a0.setRefsJson(null);
                // 结束 catch 块：引用降级为不存储
                }
            // 结束 if 块：引用转换完成
            }
            // 追加 AI 消息到会话并获取结果
            ConversationService.AppendResult r = convService.appendMessage(conversationId, a0);
            // 如果触发了自动摘要，记录日志
            if (r.summarized) {
                // 输出摘要触发日志：占位符依次填会话 id 与摘要长度
                log.info("[ChatController] 自动摘要触发 conv={} summaryLen={}",
                        // 续行：会话 id 与摘要长度（null 时按 0 记）
                        conversationId, r.summaryText == null ? 0 : r.summaryText.length());
            // 结束 if 块：自动摘要日志输出完毕
            }
        // 捕获异常：写库失败只告警，调用方不会因此收到错误
        } catch (Exception e) {
            // 持久化失败不影响主链路
            log.warn("[ChatController] 持久化会话消息失败: {}", e.getMessage());
        // 结束 catch 块：消息落库兜底完成
        }
        // 结束 persistPair 方法体：user + ai 两条消息已尝试写入
    }

    /**
     * 检索模式归一化的结果。
     *
     * @param bm25Only 是否纯关键词模式（不查图谱，LightRAG 完全不参与）
     * @param bm25Mode 是否属于"带 bm25"的模式族（纯 bm25 或 xxx_bm25）
     * @param baseMode 剥离 {@code _bm25} 后缀后的 LightRAG 基础模式
     */
    // record：不可变值对象，一次归一化产出一份，三处判定共用
    public record RetrievalMode(boolean bm25Only, boolean bm25Mode, String baseMode) {
    // record 体结束
    }

    /**
     * resolveRetrievalMode —— 把前端传来的 mode 归一化成"该怎么召回"。
     *
     * <p>为什么必须抽成静态方法：同步端点 {@code chat()} 与流式端点
     * {@code chatStream()} 必须<b>同构</b>（PROJECT_GUIDE §7.6）。此前只有流式端点
     * 做了 BM25 分流，同步端点把原始 mode 直接丢给
     * {@code SingleLightragClient.normalizeMode}，而它的 switch 不认 {@code _bm25}：
     * {@code naive_bm25} 落进 {@code default -> "mix"}，语义从"纯原文"悄悄变成
     * "图谱+向量"；{@code bm25} 模式也没跳过 LightRAG，白白发一次请求。
     * 两处各写一份逻辑必然漂移 —— 这里只留一份，两端共用。
     *
     * <p>判定口径（大小写不敏感，与 Python 侧 {@code "bm25" in mode.lower()} 对齐）：
     * <ul>
     *   <li>{@code bm25}      → bm25Only=true，baseMode 保持 "bm25"（LightRAG 不参与）；</li>
     *   <li>{@code mix_bm25}  → bm25Mode=true，baseMode="mix"；</li>
     *   <li>{@code naive_bm25}→ bm25Mode=true，baseMode="naive"；</li>
     *   <li>其它             → bm25Mode=false，baseMode 原样透传。</li>
     * </ul>
     *
     * @param mode 前端传来的原始模式（可为 null）
     * @return 归一化结果
     */
    // 静态方法：纯函数，同步 / 流式两端共用
    private static RetrievalMode resolveRetrievalMode(String mode) {
    // 方法体开始
        // 空模式按 mix 处理（与 normalizeMode 的兜底一致）
        String raw = (mode == null || mode.isBlank()) ? "mix" : mode.trim();
        // 统一小写：大小写不敏感，避免 "Mix_BM25" 这类写法被判成非 BM25 模式
        String lower = raw.toLowerCase();
        // 纯关键词模式：mode 就是 "bm25"
        boolean only = "bm25".equals(lower);
        // 含 bm25 的模式族：名字里带 bm25（含纯 bm25 本身）
        boolean isBm25 = lower.contains("bm25");
        // 基础模式：默认就是原值
        String base = raw;
        // 带 _bm25 后缀且不是纯 bm25 时，剥掉后缀（naive_bm25 → naive、mix_bm25 → mix）
        if (isBm25 && !only && lower.endsWith("_bm25")) {
        // if 体开始
            // 去掉末尾 5 个字符 "_bm25"
            base = raw.substring(0, raw.length() - 5);
        // if 体结束
        }
        // 返回归一化结果
        return new RetrievalMode(only, isBm25, base);
    // 方法体结束
    }

    /**
     * 把请求体里的数字夹到 [min, max] 区间。
     *
     * 前端可能传字符串 / 小数 / 越界值；统一在这里收敛，
     * 保证下游（Python / DB）永远拿到合法整数，不用各写一份校验。
     */
    private static int intInRange(Object raw, int def, int min, int max) {
        // 缺省直接返回默认值
        if (raw == null) return def;
        // 数字或数字字符串都能解析，解析失败也回默认值
        try {
            int v = (raw instanceof Number n) ? n.intValue() : Integer.parseInt(String.valueOf(raw).trim());
            // 夹紧到合法区间：越界不报错，按边界值处理（体验更平滑）
            return Math.max(min, Math.min(v, max));
        } catch (Exception e) {
            // 脏参数不应让整个请求 400，退化成默认值
            return def;
        }
    }

    /** 浮点参数版本：温度等小数参数用。 */
    private static double doubleInRange(Object raw, double def, double min, double max) {
        // 缺省直接返回默认值
        if (raw == null) return def;
        // 数字或数字字符串都能解析
        try {
            double v = (raw instanceof Number n) ? n.doubleValue() : Double.parseDouble(String.valueOf(raw).trim());
            // NaN/Infinity 视为脏值，回默认值
            if (!Double.isFinite(v)) return def;
            // 夹紧到合法区间
            return Math.max(min, Math.min(v, max));
        } catch (Exception e) {
            // 解析失败退化成默认值
            return def;
        }
    }

    /** str —— null 安全取字符串。 */
    private static String str(Object o) {
        // 如果对象为 null 返回空字符串，否则转换为字符串
        return o == null ? "" : String.valueOf(o);
        // 结束 str 方法体：空值安全，调用处无需再判空
    }

    // =================== 以下为保留的旧端点辅助（topic/subTopic 解析）====================

    /**
     * 解析 subTopicId → 对应的 topic（保留给未来的多 workspace 扩展）。
     * 单例 LightRAG 下 workspace 固定，此方法仅用于日志 / 未来扩展。
     */
// 注解，为类、方法或字段提供元数据
    @SuppressWarnings("unused")
    // 定义私有方法 resolveSubTopic，根据 subTopicId 查询 SubTopic
    private SubTopic resolveSubTopic(String subTopicId) {
        // 如果 subTopicId 为空或全空格，返回 null
        if (subTopicId == null || subTopicId.isBlank()) return null;
        // 使用 MyBatis Plus 根据 ID 查询 SubTopic
        return subTopicMapper.selectById(subTopicId);
        // 结束 resolveSubTopic 方法体：当前仅作保留能力，未被主链路调用
    }

// 注解，为类、方法或字段提供元数据
    @SuppressWarnings("unused")
    // 定义私有方法 resolveTopic，根据 topicId 查询 Topic
    private Topic resolveTopic(String topicId) {
        // 如果 topicId 为空或全空格，返回 null
        if (topicId == null || topicId.isBlank()) return null;
        // 使用 MyBatis Plus 根据 ID 查询 Topic
        return topicMapper.selectById(topicId);
        // 结束 resolveTopic 方法体：单例 LightRAG 下 workspace 固定，此方法仅作扩展保留
    }
// 结束类定义
}
