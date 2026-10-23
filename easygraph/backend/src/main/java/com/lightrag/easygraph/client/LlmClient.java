// 包声明：本类位于 client 包，统管"对外通信"——LLM 直连通道、llm-service 通道
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * LlmClient —— 跟 LLM（OpenAI 兼容服务）打交道
 * ============================================================================
 *
 * 一句话：本类把"问 LLM 一句话"包装成同步阻塞的 String，方便其它 Java 类用。
 *
 * 谁调它？
 *   - TopicService.autoSplitWithLlm  → splitSubTopics() 拆子主题
 *   - IngestService（抽取链路）      → classifySubTopic() 给文件归类
 *
 * 它依赖谁？
 *   - langchain4j 的 ChatLanguageModel（Spring Boot starter 自动注入）
 *
 * 关键概念（给初学者看）
 *
 * (1) OpenAI 兼容
 *     EasyGraph 用 langchain4j 0.36，配置 application.yml 里的
 *     langchain4j.open-ai.chat-model.base-url / api-key / model-name
 *     任何遵守 OpenAI /v1/chat/completions 协议的服务都能用。
 *
 * (2) ChatLanguageModel.chat(ChatRequest)
 *     0.36 之后 chat() 只能接 ChatRequest，不能再 chat(SystemMsg, UserMsg)。
 *     ChatRequest = 消息列表 + 可选参数。
 *
 * (3) ChatMessage 类型
 *     SystemMessage = 给 LLM 的"角色设定"（让它扮演什么）
 *     UserMessage   = 用户实际问的问题
 *     AiMessage     = LLM 的回复（你拿到的就是它的 .text()）
 *     AssistantMessage / ToolMessage 等不常用
 *
 * (4) "markdown fence"
 *     LLM 经常在 JSON 外面包个 ```json ... ``` 代码块，
 *     我们用 regex 把它抠出来当 JSON 用。
 *
 * (5) record（Java 14+）
 *     public record SubTopicRef(...) 自动生成字段 + 构造器 + getter + equals/hashCode/toString。
 *     适合"纯数据 + 不可变"的小载体。
 *     IngestService 调 classifySubTopic 时把 SubTopic 转成 SubTopicRef 列表传过来。
 *
 * ============================================================================
 */

// TypeReference —— Jackson 工具，绕过泛型擦除把 JSON 反序列化成 List<Map<String,Object>>
import com.fasterxml.jackson.core.type.TypeReference;
// ObjectMapper —— Jackson 的 JSON ↔ Java 对象互转工具
import com.fasterxml.jackson.databind.ObjectMapper;
// ApiException / GraphQaErrorCode —— 统一异常与错误码（详见 error 包）
import com.lightrag.easygraph.error.ApiException;
// GraphQaErrorCode —— 错误码枚举（如 LLM_UPSTREAM），把运行时异常映射成可渲染的业务错误
import com.lightrag.easygraph.error.GraphQaErrorCode;
// FallbackReplies —— 三层兜底话术（无命中 / 超时 / 上游异常）
import com.lightrag.easygraph.pipeline.FallbackReplies;
// ChatLanguageModel —— langchain4j 的 chat 模型接口（generate / generate 同步 / 流式）
import dev.langchain4j.model.chat.ChatLanguageModel;
// ChatRequest —— langchain4j 的 chat 请求对象（messages[] + parameters）
import dev.langchain4j.model.chat.request.ChatRequest;
// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Component —— 标记本类是 @Component
import org.springframework.stereotype.Component;

// ArrayList —— 动态数组实现
import java.util.ArrayList;
// LinkedHashMap —— 保留插入顺序的 HashMap（构造 langchain4j messages 列表）
import java.util.LinkedHashMap;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;
// Matcher —— 正则匹配结果对象（用来"贪婪匹配"提取 LLM 返回 JSON 块）
import java.util.regex.Matcher;
// Pattern —— 编译后的正则表达式（提高反复匹配性能）
import java.util.regex.Pattern;

/**
 * LLM 客户端（langchain4j 包装）。
 *
 * 公开方法：
 *   chat(system, user)              一次问答，返纯文本
 *   splitSubTopics(title, desc)     让 LLM 拆子主题（3-6 个），返 [{name, desc}]
 *   classifySubTopic(...)           让 LLM 判断一段文字归哪个子主题，返 sub_topic id
 *   fallbackSubTopics(title)        LLM 失败时的本地兜底子主题
 */
@Component
// 注册成 Spring 单例 Bean：两条通道（llm-service / 直连模型）只建一份，避免重复初始化模型客户端
public class LlmClient {

    // SLF4J logger
    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    /**
     * regex 匹配 ```json ... ``` 这种 markdown 代码块。
     *   ```(?:json)?   —— 开头 3 个反引号 + 可选 "json" 字面
     *   \s*(.*?)\s*     —— 内部内容（非贪婪匹配，避免吃太多行）
     *   ```            —— 结尾 3 个反引号
     * Pattern.DOTALL 让 . 也能匹配 \n（防止 JSON 含真换行符时断错）
     */
    private static final Pattern JSON_FENCE = Pattern.compile("```(?:json)?\\s*(.*?)\\s*```", Pattern.DOTALL);

    /**
     * langchain4j 自动注入的 ChatLanguageModel。
     * Spring Boot starter 根据 application.yml里的 langchain4j.open-ai 配置 new 它。
     *
     * 定位：这是**回退通道**。正常情况下 LLM 调用应该走 llm-service
     *       （见 LlmServiceClient），只有 llm-service 不可用时才退回这里直连模型。
     */
    private final ChatLanguageModel chatModel;

    /**
     * llm-service 客户端（首选通道）。
     *
     * 为什么要有两条通道？
     *   llm-service 承担 LLM 编排（润色、拆子主题、预览提示词、重排、生成），
     *   这样编排逻辑集中在 Python 一侧，且它的运行日志能回流到运营日志面板。
     *   但它毕竟是多一跳，多一跳就多一个故障点。
     *   所以：优先走它，不可用时自动退回直连，保证"LLM 永远可用"这条底线。
     */
    private final LlmServiceClient llmService;

    /** Jackson：Java 里最常用的 JSON 库 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 构造器注入：Spring 启动时把已经 new 好的 ChatLanguageModel 传进来。
     */
    public LlmClient(ChatLanguageModel chatModel, LlmServiceClient llmService) {
        // Spring 传进来的两个依赖直接赋给 final 字段：chatModel 是直连模型的回退通道，llmService 是首选通道
        this.chatModel = chatModel;
        // llmService 同样赋给 final 字段：它可能为 null（未部署 llm-service），用之前处处判空
        this.llmService = llmService;
    // 构造器结束：两个依赖都成了 final 字段，随后在整个单例生命周期内不可替换
    }

    // 上次探测成功的时间戳（毫秒）：null 表示从没成功过；volatile 让其它线程立刻看到更新
    private volatile Long llmServiceHealthyAt = null;
    // 探测结果缓存时长：60 秒内认为"可用"，过期后再真探一次，避免每次调用都多一次网络往返
    private static final long PROBE_TTL_MS = 60_000L;

    /**
     * llm-service 是否可用。
     *
     * 探一次就缓存结果（避免每次 LLM 调用都探一遍）。
     * 缓存 60 秒：llm-service 挂掉后最多 60 秒才切回退通道，权衡探测开销与恢复速度。
     */
    private boolean llmServiceAvailable() {
        // 先读上次探测成功的时间戳（volatile 保证多线程下读得到最新值）
        Long last = llmServiceHealthyAt;
        // 当前时刻（毫秒），用来和上次成功时间做比较
        long now = System.currentTimeMillis();
        // 60 秒内探测成功过就直接认为可用：不再真的发 ping，省一次网络往返
        if (last != null && now - last < PROBE_TTL_MS) {
            // 直接判可用并返回，跳过下面的真实 ping
            return true;
        // if 结束：缓存命中时已在此提前返回，后面的真实探测不会被执行
        }
        // 缓存过期（或从没成功过）→ 真探一次 llm-service；它为 null 或 ping 不通都算不可用
        boolean ok = llmService != null && llmService.ping();
        // 探测失败时把时间戳置 0，表示"下次立即重试"（不缓存失败，避免永久卡在回退通道）
        llmServiceHealthyAt = ok ? now : 0L;
        // 探测失败：打 warn 告诉运维本次请求会退回直连模型
        if (!ok) {
            // 只在失败时打日志：成功是常态，打了会刷屏
            log.warn("[LlmClient] llm-service 不可用，本次回退直连模型");
        // if (!ok) 结束：只做一次告警日志，不改变后面的返回值
        }
        // true=本次继续走 llm-service；false=调用方切直连通道
        return ok;
    // 方法结束：把本次探测结论交回给调用方决定走哪条通道
    }

    /**
     * 探活：发一个最小 prompt 问 LLM，能拿到非空响应就说明 OK。
     *
     * 优先探 llm-service（首选通道），不通才探直连模型。
     * 用法：HealthController.components() 调用，看 LLM 端点通不通。
     * 失败兜底：catch Throwable，返 false（不抛）。
     */
    public boolean ping() {
        // llm-service 通就算通（它自己会检查它的 LLM 配置）
        if (llmService != null && llmService.ping()) {
            // 首选通道通就算整体可用：真正的模型连通性由 llm-service 自己保证
            return true;
        // if 结束：llm-service 已探通并返回，后续直连探测被跳过
        }
        // llm-service 不通时再试直连模型：这里可能抛各种运行时异常，需要兜住
        try {
            // 最小 prompt："ping" 让 LLM返任何短文本
            String ans = chatModel.generate("ping");
            // 任何非空响应都算 OK（不校验内容）
            return ans != null && !ans.isBlank();
        // 故意接 Throwable：stub 模型可能抛 Error，健康检查不能因此把线程带崩
        } catch (Throwable t) {
            // 网络断 / 限流 / 401 等都算失败
            return false;
        // catch 结束：异常已被吞掉并转成 false，健康检查不会向上抛
        }
    // 方法结束：两种通道的结果已汇成一个布尔值返回
    }

    /**
     * 一次问答，返 LLM 完整回复的纯文本。
     *
     * @param systemPrompt 角色设定（"你是一个文档分类助手" 等）
     * @param userPrompt   用户实际问的
     * @return LLM 回复的纯字符串
     */
    /**
     * 对外暴露的 chat —— 失败时抛出 {@link com.lightrag.easygraph.error.ApiException}，
     * 由 {@link com.lightrag.easygraph.error.ApiExceptionHandler} 渲染成统一 JSON。
     * 调用方若希望"拿兜底字符串"请用 {@link #chatSafe(String, String)}。
     */
    public String chat(String systemPrompt, String userPrompt) {
        // 打 debug 日志（不打到 stdout；默认 logging.level.com.lightrag.easygraph=DEBUG 才看得到）
        log.debug("[LlmClient] chat() system={} chars, user={} chars",
                // 只打长度不打原文：提示词里可能含用户隐私，日志会被采集
                systemPrompt == null ? 0 : systemPrompt.length(),
                // user 侧同样只留长度，便于判断是不是拼接出错（比如长度异常为 0）
                userPrompt == null ? 0 : userPrompt.length());

        // ===== 构造消息列表 =====
        // ArrayList 是 Java 里最常用的"动态数组"实现
        // dev.langchain4j.data.message.ChatMessage 是公共父类型
        List<dev.langchain4j.data.message.ChatMessage> msgs = new ArrayList<>();
        // 如果 systemPrompt 不空，加一个 SystemMessage
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            // 把 system 角色设定包成 SystemMessage：模型会按它约束语气与输出格式
            msgs.add(dev.langchain4j.data.message.SystemMessage.from(systemPrompt));
        // if 结束：systemPrompt 为空时就不放 SystemMessage，只留下面的 UserMessage
        }
        // 必加的 UserMessage
        msgs.add(dev.langchain4j.data.message.UserMessage.from(userPrompt));

        // ===== 构造 ChatRequest =====
        // ChatRequest.builder() 链式调用：messages(...) + build()
        ChatRequest req = ChatRequest.builder()
                // 把上面攒好的消息列表塞进请求体，顺序即模型看到的对话顺序
                .messages(msgs)
                // build() 收尾：产出一个不可变的 ChatRequest 实例
                .build();

        // ===== 阻塞调用，等 LLM 完整回复 =====
        // chat(req) 返 ChatResponse；aiMessage() 拿 AiMessage；.text() 拿纯文本
        try {
            // 同步阻塞直到模型吐完整个回复；aiMessage().text() 剥出纯文本内容
            return chatModel.chat(req).aiMessage().text();
        // 业务异常分支：已经是带错误码的 ApiException，不能二次包装
        } catch (com.lightrag.easygraph.error.ApiException ae) {
            // 已经是带错误码的业务异常，原样往上抛，让统一异常处理器渲染
            throw ae;
        // 兜底分支：其余运行时异常（网络断/超时/限流）都归到这里
        } catch (RuntimeException e) {
            // 其余运行时异常（网络断/超时/限流）没有错误码，统一包装成 LLM_UPSTREAM 的 ApiException
            throw com.lightrag.easygraph.pipeline.FallbackReplies
                    // toApi() 把错误码翻译成带 HTTP 状态与提示语的 ApiException
                    .toApi(com.lightrag.easygraph.error.GraphQaErrorCode.LLM_UPSTREAM);
        // catch 结束：两个 catch 分支都以 throw 收场，不会走到这里
        }
    // 方法结束：正常路径已在 try 里 return，异常路径统一抛 ApiException
    }

    /**
     * chatSafe —— 不抛异常的版本。
     * 内部全部走 chat()，catch 后根据异常类型返回三层兜底话术之一。
     * 适用场景：抽取步骤里的"提炼"、"润色"、"建议子主题"等，失败也能继续往下走。
     *
     * @return LLM 原始回复；或兜底文案（FallbackReplies.pick 中选一条）
     */
    public String chatSafe(String systemPrompt, String userPrompt) {
        // try：包裹会抛 ApiException / RuntimeException 的 chat()
        try {
            // 正常路径：直接调会抛异常的 chat()
            return chat(systemPrompt, userPrompt);
        // 业务异常分支：错误码已知，可以按码挑对应话术
        } catch (com.lightrag.easygraph.error.ApiException ae) {
            // 已分类，按错误码拿兜底
            return com.lightrag.easygraph.pipeline.FallbackReplies.pick(ae.getCode());
        // 兜底分支：未分类的运行时异常一律按"上游异常"处理
        } catch (RuntimeException e) {
            // 未分类的运行时异常：统一按"上游异常"错误码拿兜底话术
            return com.lightrag.easygraph.pipeline.FallbackReplies
                    // pick() 按错误码返回一条预置中文话术，保证调用方永远拿到字符串
                    .pick(com.lightrag.easygraph.error.GraphQaErrorCode.LLM_UPSTREAM);
        // catch 结束：两个分支都 return 兜底话术，不会继续抛出
        }
    // 方法结束：任何路径都保证有字符串返回，这就是 Safe 的含义
    }

    /**
     * 简化版 chat：无 system prompt，单条 user 提问。
     *
     * 谁用？
     *   - PromptProfileService —— 提炼"重点实体类型"等抽取建议
     * */
    public String quickChat(String userPrompt) {
        // systemPrompt 传 null：让模型用默认人格回答，只保留这一条 user 提问
        return chat(null, userPrompt);
    // 方法结束：把结果原样透传给调用方
    }

    /**
     * 润色一段描述（优先走 llm-service）。
     *
     * 业务：用户建主题 / 改子主题时点"AI 改写"，让模型把描述写得更规整。
     *
     * @param title    标题（给模型做上下文）
     * @param userDesc 用户原始描述
     * @return 润色后的描述；两条通道都失败时返回 null（caller 保留原文）
     */
    public String polishDescription(String title, String userDesc) {
        // 首选 llm-service（编排与提示词模板都在 Python 侧，改规则不用改 Java）
        if (llmServiceAvailable()) {
            // 让 llm-service 润色：拿到非空结果就直接用，出错打日志后落到下面的直连兜底
            try {
                // 一次 HTTP 调用请 Python 侧完成润色，返回值可能为 null 或空白
                String r = llmService.polishDescription(title, userDesc);
                // 非空才算成功：直接返回，跳过下面的直连兜底逻辑
                if (r != null && !r.isBlank()) return r;
            // 远程调用异常分支：网络抖动、5xx 等都落到这里
            } catch (Exception e) {
                // 只 warn 不抛：润色是辅助功能，失败了还要继续走直连兜底
                log.warn("[LlmClient] llm-service 润色失败，回退直连: {}", e.getMessage());
            // catch 结束：异常已记录，控制流继续往下走直连通道
            }
        // if 结束：llm-service 未命中或返回空，接下来用本地拼的 prompt 直连模型
        }
        // 回退：直连模型
        String system = "你是一个知识库编辑，擅长把用户写得很随意的主题描述，"
                // 第二段拼接：约束润色目标与"不新增事实"的红线
                + "润色成结构清晰、信息完整的一段描述。保持原意，不要新增事实，"
                // 第三段拼接：长度约束 + 只要正文不要解释，便于直接落库
                + "控制在 3 句话以内。只输出润色后的描述本身，不要解释。";
        // 把标题和原始描述拼进 user prompt：标题提供语境，原文是要改写的对象
        String user = "标题：" + nullSafe(title) + "\n原始描述：" + nullSafe(userDesc)
                // 末尾再补一句指令，明确告诉模型现在该输出润色结果
                + "\n请输出润色后的描述：";
        // 兜底直连：把拼好的 system+user 发给 LLM，空回复按 null 处理（调用方保留原文）
        try {
            // 走 chat() 拿到模型原文，可能带首尾空白
            String r = chat(system, user);
            // 空回复或纯空白视为失败（返回 null），否则 trim 后交给调用方
            return (r == null || r.isBlank()) ? null : r.trim();
        // 直连也失败：网络/鉴权问题都到这里
        } catch (Exception e) {
            // 只 warn：调用方约定 null 代表"保留原文"，不应该因润色失败而报错
            log.warn("[LlmClient] 直连润色失败: {}", e.getMessage());
            // 明确返回 null，让上层沿用用户原描述
            return null;
        // catch 结束：异常转成 null 语义，润色失败对业务是"无操作"
        }
    // 方法结束：成功返回润色文本，失败返回 null
    }

    /**
     * 让 LLM 把一个主题拆成 3-6 个子主题。
     *
     * 业务背景：用户点"新建主题" → 后端要决定：分几个子主题？分别叫什么？分别写什么？
     * 这个任务最适合 LLM。
     *
     * 返回类型：List<Map<String,String>>，每个 Map {name, description}。
     * 解析失败 → 走 fallback（4 段通用示例）。
     *
     * @param title       主题名
     * @param description 主题描述
     * @return [{name, description}, ...]；极端情况（彻底无法拆）走 fallback
     */
    public List<Map<String, String>> splitSubTopics(String title, String description) {
        // 复用完整版逻辑，只取其中的 subs 部分（丢弃 topicIcon），保持旧接口签名不变
        return splitSubTopicsFull(title, description).subs();
    // 方法结束：record 的访问器 subs() 直接给出子主题列表
    }

    /**
     * splitSubTopics 的完整返回：子主题列表 + 主题级徽标。
     *
     * 为什么要 record 而不是只返 List？
     *   主题卡右上角的徽标字也在"拆子主题"这同一次 LLM 调用里产出
     *   （topic_icon），调用方（TopicService.autoSplitWithLlm）两个都要用，
     *   分两次调用浪费一次 LLM 费用。
     */
    public record SplitResult(List<Map<String, String>> subs, String topicIcon) {}

    /**
     * 拆子主题 + 定主题徽标（一次 LLM 调用产出两者）。
     *
     * @param title       主题名
     * @param description 主题描述
     * @return SplitResult；极端情况（彻底无法拆）走 fallback，topicIcon 为空串
     *         （调用方用 normalizeIcon(topicIcon, title) 兜底成主题名首字）
     */
    public SplitResult splitSubTopicsFull(String title, String description) {
        // ===== 首选：llm-service =====
        // 编排逻辑（拆几个、怎么描述、prompt 怎么写）在 Python 侧，
        // 这样规则改一处就够，不用改 Java。
        if (llmServiceAvailable()) {
            // 先问 llm-service：拆子主题的提示词编排都在 Python 侧，它返回结构化 JSON
            try {
                // 声明 llm-service 的响应类型：里面含 sub_topics 数组与 topic_icon 字段
                com.lightrag.easygraph.client.llm.SuggestSubTopicsResponse r =
                        // 第三个参数 4 = 期望拆出的子主题数量（Python 侧据此组织提示词）
                        llmService.suggestSubTopics(title, description, 4);
                // 远程响应非 null 才继续解析，null 说明服务端没给有效数据
                if (r != null) {
                    // 把 llm-service 返回的子主题逐条转成通用 Map（name/description/icon），给 TopicService 落库用
                    List<Map<String, String>> out = new ArrayList<>();
                    // 逐条遍历远程返回的 SubTopicRef（record：ref.name / ref.description / ref.icon）
                    for (com.lightrag.easygraph.client.llm.SuggestSubTopicsResponse.SubTopicRef ref : r.sub_topics) {
                        // 跳过脏数据：null 元素或没有名字的子主题无法落库
                        if (ref == null || ref.name == null || ref.name.isBlank()) continue;
                        // LinkedHashMap 保证 name→description→icon 的字段顺序稳定，前端拿到顺序一致
                        Map<String, String> m = new LinkedHashMap<>();
                        // 子主题名：LLM 生成，作为卡片标题
                        m.put("name", ref.name);
                        // 描述为空时填空串而不是 null，避免前端渲染出 "null" 字样
                        m.put("description", ref.description == null ? "" : ref.description);
                        // 子主题徽标一并透传（icon 缺失时调用方按名字首字兜底）
                        m.put("icon", ref.icon == null ? "" : ref.icon);
                        // 一条处理完就收进结果列表
                        out.add(m);
                    // for 结束：所有子主题都转换完毕
                    }
                    // 至少拆出 1 个子主题才算成功：带上主题徽标一起返回
                    if (!out.isEmpty()) {
                        // 记录成功日志：子主题数量 + 主题徽标，便于排查生成质量
                        log.info("[LlmClient] splitSubTopics 经 llm-service OK: {} 子主题, topicIcon={}",
                                // 两个占位符的实际值：列表大小与远程给的 topic_icon
                                out.size(), r.topic_icon);
                        // 返回 record：topic_icon 为 null 时用空串，否则 trim 掉空白
                        return new SplitResult(out, r.topic_icon == null ? "" : r.topic_icon.trim());
                    // if 结束：out 非空才算成功，否则继续往下走直连
                    }
                // if 结束：响应为 null 时不做任何转换，直接落到下面的告警
                }
                // 远程返回了对象但子主题为空：说明这次生成质量不合格，记一条 warn 再回退
                log.warn("[LlmClient] llm-service 返回空，回退直连模型");
            // 远程调用整体失败（超时/连接拒绝/反序列化错误）都到这里
            } catch (Exception e) {
                // 只 warn 不中断：拆主题是强需求，必须继续尝试直连模型
                log.warn("[LlmClient] llm-service拆分失败，回退直连: {}", e.getMessage());
            // catch 结束：异常已记录，控制流继续走向直连模型
            }
        // if 结束：llm-service 通道尝试完毕，下面是不依赖外部服务的本地直连逻辑
        }

        // ===== system prompt =====
        // 告诉 LLM"你是一个知识管理助手，输出 JSON 对象"：
        // topic_icon = 主题级徽标（首页主题卡右上角），sub_topics = 拆分结果
        String system =
                // 第一段：任务定义 —— 拆 3-6 个互不重叠的子主题 + 选一个主题徽标
                "你是知识管理助手，需要把用户给的主题拆分成 3-6 个互不重叠的子主题，并给主题本身挑一个代表徽标。\n" +
                // 第二段：输出契约 —— 必须是 JSON 对象，字段结构写死在提示词里
                "严格按 JSON 对象返回，形如 {\"topic_icon\":\"...\",\"sub_topics\":[{\"name\":\"...\",\"description\":\"...\",\"icon\":\"...\"}]}。\n" +
                // 第三段：字段约束 —— 名字长度、描述长度、徽标必须是单个汉字
                "name 不超过 12 个汉字；description 一句话即可；icon/topic_icon 各填 1 个最有代表性的汉字。";

        // ===== user prompt =====
        // 把 title/description 拼成 LLM 看得明白的格式
        String user = "主题标题：" + nullSafe(title) +
                // 主题描述紧跟标题，给模型足够的拆分依据
                "\n主题描述：" + nullSafe(description) +
                // 结尾指令：把输出格式再强调一次，提高 JSON 遵从率
                "\n请输出 JSON：";

        // ===== 调 LLM =====
        String raw;
        // try：直连模型的调用可能抛超时/网络异常
        try {
            // 阻塞调用：等 LLM 完整回复
            raw = chat(system, user);
        // 直连失败分支：网络 / 限流 / 鉴权错误都到这里
        } catch (Exception e) {
            // 失败：网络 / 限流 / 鉴权错误都到这里
            log.warn("[LlmClient] splitSubTopics LLM 调用失败，走 fallback: {}", e.getMessage());
            // fallbackSubTopics 是本地写死的 4 段通用模板，不调 LLM
            return new SplitResult(fallbackSubTopics(title), "");
        // catch 结束：已用本地模板兜底返回，不会继续往下解析
        }

        // ===== 容错：空回复 =====
        // isBlank() 比 isEmpty() 更严，null / "" / "   " 都算空
        if (raw == null || raw.isBlank()) {
            // 空回复没有可解析内容，直接给本地 4 段模板，徽标留空由调用方兜底
            log.warn("[LlmClient] splitSubTopics LLM 返回空，走 fallback");
            // 返回兜底结果：topicIcon 给空串，调用方会用主题名首字补上
            return new SplitResult(fallbackSubTopics(title), "");
        // if 结束：非空回复才允许进入下面的 JSON 解析流程
        }

        // ===== 抠 JSON =====
        // LLM 经常包 ```json ... ``` fence，先抠出来
        String json = extractJson(raw);

        // ===== 解析：优先新契约（对象），兼容旧契约（纯数组） =====
        String topicIcon = "";
        // items 暂存解析出的子主题数组，out 是逐条校验后的最终结果
        List<Map<String, String>> items;
        // out：通过校验的子主题会逐条进这里，作为最终返回值
        List<Map<String, String>> out = new ArrayList<>();
        // try：先按"新契约"（JSON 对象）解析
        try {
            // 先试对象格式 {"topic_icon":"...","sub_topics":[...]}
            // Jackson 反序列化：TypeReference 绕过泛型擦除，把 JSON 转成 Map
            Map<String, Object> obj = mapper.readValue(json, new TypeReference<Map<String, Object>>() {});
            // 取主题徽标字段，有值就 trim 后存起来（首页主题卡右上角显示用）
            Object ti = obj.get("topic_icon");
            // 字段存在才覆盖默认空串，避免 String.valueOf(null) 得到 "null"
            if (ti != null) topicIcon = String.valueOf(ti).trim();
            // 取子主题数组：缺字段就给空列表；数组是 Object 类型，先转回 JSON 再二次反序列化成 List<Map>
            Object subs = obj.get("sub_topics");
            // 字段缺失时用 List.of() 空列表；存在则先序列化再反序列化，规避泛型擦除
            items = subs == null ? List.of()
                    // 把 Object 形态的数组转回 JSON 字符串，才能按 List<Map> 精确反序列化
                    : mapper.readValue(mapper.writeValueAsString(subs),
                        // TypeReference 携带泛型信息，让 Jackson 知道目标是 List<Map<String,String>>
                        new TypeReference<List<Map<String, String>>>() {});
        // 对象格式解析失败（LLM 返回了旧版纯数组）→ 进 catch 尝试旧契约
        } catch (Exception objEx) {
            // 对象格式解析失败 → 退回旧数组格式 [{name,description}, ...]
            try {
                // 旧契约：顶层就是数组，直接反序列化成 List<Map>
                items = mapper.readValue(json, new TypeReference<List<Map<String, String>>>() {});
            // 旧契约也解析不了：说明 LLM 输出根本不是合法 JSON
            } catch (Exception e) {
                // JSON 解析失败（比如 LLM 输出不是合法 JSON）
                log.warn("[LlmClient] splitSubTopics JSON 解析失败 (raw={}): {}，走 fallback",
                        // 原始回复最多截前 200 字：既能看到开头，又不会把长文本写爆日志
                        raw.length() > 200 ? raw.substring(0, 200) + "..." : raw, e.getMessage());
                // 解析彻底失败：返回本地 4 段模板，保证新建主题流程不中断
                return new SplitResult(fallbackSubTopics(title), "");
            // 内层 catch 结束：已 return 兜底结果
            }
        // 外层 catch 结束：两种契约都试过，结果已写入 items
        }

        // ===== 校验 =====
        // 防御性编程：LLM 可能返回 [] 或每条缺 name 字段
        if (items == null || items.isEmpty()) {
            // 空数组意味着模型没拆出任何子主题，等同失败
            log.warn("[LlmClient] splitSubTopics LLM 返回空数组，走 fallback");
            // 走本地模板，topicIcon 丢弃（保留空串）
            return new SplitResult(fallbackSubTopics(title), "");
        // if 结束：items 非空才继续逐条校验
        }
        // 逐条检查必填字段：只要有一条不合格就整体走兜底，避免半成品落库
        for (Map<String, String> m : items) {
            // LLM 可能漏掉 name 字段（map.get 不存在时返 null，null/空都算缺）
            if (!m.containsKey("name") || m.get("name") == null || m.get("name").isBlank()) {
                // 打日志带上脏数据本身，方便回溯模型输出问题
                log.warn("[LlmClient] 缺 name 字段，走 fallback: {}", m);
                // 任一条不合规就整体兜底：宁可给通用模板，也不要残缺子主题
                return new SplitResult(fallbackSubTopics(title), "");
            // if 结束：该条数据合规，可以收进结果
            }
            // 通过校验的条目进入最终结果列表
            out.add(m);
        // for 结束：所有条目都校验完毕
        }
        // 一切 OK
        log.info("[LlmClient] splitSubTopics OK: {} 子主题, topicIcon={}", out.size(), topicIcon);
        // 返回解析出的子主题列表 + 主题徽标
        return new SplitResult(out, topicIcon);
    // 方法结束：走到这里代表 LLM 输出已被完整校验并转换
    }

    /**
     * 抠 JSON。
     *
     * 策略：先看有没有 ```json ... ``` fence；有就取中间内容；
     * 没有就假设原文就是 JSON。
     */
    private String extractJson(String raw) {
        // matcher.find() 找第一处匹配
        Matcher m = JSON_FENCE.matcher(raw);
        // group(1) = 第一个捕获组 = (.*?) 那段，即 fence 里的纯 JSON
        if (m.find()) return m.group(1);
        // 没 fence 就整体当 JSON
        return raw.trim();
    // 方法结束：两种来源都归一成"可直接交给 Jackson 的 JSON 文本"
    }

    /**
     * null 安全：null → ""。为什么？因为 String 拼接时 null 会变字面 "null"。
     * 简单保护，统一兜底。
     */
    private String nullSafe(String s) {
        // 三元判断：null 换成空串，其它原样返回
        return s == null ? "" : s;
    // 方法结束：保证返回值永远不是 null，拼接时不会冒出 "null" 字样
    }

    /**
     * normalizeIcon —— 子主题徽标清洗。
     *
     * 规则：
     *   1) 入参为 null / 空串 / 纯空白 → 返名字首字符（保证卡片右上角永远有字）；
     *   2) 长度 > 2（用户把整段说明粘进 icon 字段等脏值）→ 同样落回名字首字；
     *   3) emoji / 生僻符号可能占 2 个 char（surrogate pair），按 codePoint 截取
     *      避免截半个 emoji 出现乱码。
     *
     * @param icon LLM 建议的徽标或用户自选的字（可空）
     * @param name 子主题名（icon 不可用时的兜底来源）
     * @return 清洗后的单字符徽标
     */
    public static String normalizeIcon(String icon, String name) {
        // 徽标本身可用（非空且不超过 2 个字符）就原样返回
        if (icon != null) {
            // 先 trim：去掉用户误粘的空白字符
            String t = icon.trim();
            // codePointCount 按"字符"计数：emoji 占 2 个 char 但只算 1-2 个字符
            if (!t.isEmpty() && t.codePointCount(0, t.length()) <= 2) {
                // 长度合规，直接用这个徽标
                return t;
            // if 结束：长度超限说明是脏值，往下走名字首字兜底
            }
        // if 结束：icon 为 null 时直接走名字兜底
        }
        // 名字也没有就给问号兜底，保证卡片右上角永远有字
        if (name == null || name.isBlank()) return "?";
        // 去掉名字首尾空白，避免取到空格当徽标
        String n = name.trim();
        // 按 codePoint 取首个"字符"，emoji 名字也不截半
        return n.substring(0, n.offsetByCodePoints(0, 1));
    // 方法结束：任何输入都能得到一个可显示的单字符徽标
    }

    /**
     * 本地兜底：4 段通用示例子主题。
     * 任何 LLM 调用失败（限流/网络/JSON 错误）都用这个保证业务不挂。
     *
     * @param title 用户填的主题名（用作前缀让 fallback 不那么泛）
     * @return 固定 4 段 [{name, description}, ...]
     */
    public List<Map<String, String>> fallbackSubTopics(String title) {
        // 三元表达式：title 空就给默认前缀
        String prefix = title == null || title.isBlank() ? "这个主题" : title;
        // 结果容器：4 段模板逐条 add 进去
        List<Map<String, String>> out = new ArrayList<>();
        // 4 段通用模板：背景/核心/应用/延伸
        add(out, prefix + "：背景与起源", "形成背景、起源、发展脉络");
        // 第二段：核心要素 —— 定义、要素、关键概念
        add(out, prefix + "：核心要素", "关键的定义、要素、关键概念");
        // 第三段：应用与影响 —— 落地场景与社会价值
        add(out, prefix + "：应用与影响", "实际应用场景与社会影响");
        // 第四段：延伸与展望 —— 跨领域可能性与未来方向
        add(out, prefix + "：延伸与展望", "延伸到其他领域的可能性、未来展望");
        // 返回这 4 条：调用方无论 LLM 是否可用都能拿到可用结构
        return out;
    // 方法结束：兜底模板生成完毕
    }

    /**
     * 内部工具：往 List 里 add 一条 {name, description}。
     * LinkedHashMap 保留插入顺序（HashMap 不保证）。
     */
    private static void add(List<Map<String, String>> out, String name, String desc) {
        // 每个子主题装成一个 {name, description} 的 Map，LinkedHashMap 保证字段顺序稳定
        Map<String, String> m = new LinkedHashMap<>();
        // 名称字段
        m.put("name", name);
        // 描述字段
        m.put("description", desc);
        // 装好的 Map 追加到结果列表末尾
        out.add(m);
    // 方法结束：单条模板已加入列表
    }

    /**
     * LLM 判定一段文字属于哪个 sub_topic（让 upload 时自动归类）。
     *
     * 业务：用户上传一份文件 → 取前 800 字给 LLM 看 → LLM 选 0..N 编号
     *     → 我们用编号去 subTopics 列表里查 id 返给上游
     *
     * @param topicTitle 父主题名
     * @param subTopics  SubTopicRef 列表（id, name, description）
     * @param sampleText 文件前 ~800 字
     * @return 命中的 sub_topic id；失败返 null（caller 走 fallback 取第一个）
     */
    public String classifySubTopic(String topicTitle,
                                   // 第二个参数：候选子主题列表（按顺序编号给模型选）
                                   List<SubTopicRef> subTopics,
                                   // 第三个参数：文件正文前 800 字，作为分类依据
                                   String sampleText) {
        // ===== 拼候选列表（0/1/2/...）=====
        // StringBuilder 比 String + 拼接快（避免每次 new String）
        StringBuilder choiceBlock = new StringBuilder();
        // 按列表下标编号，让模型用"输出数字"的方式回答，解析成本最低
        for (int i = 0; i < subTopics.size(); i++) {
            // 取出当前候选，record 访问器给出 id/name/description
            SubTopicRef r = subTopics.get(i);
            // 输出形如 "0) id | name — desc"
            choiceBlock.append(i).append(") ")
                    // 接上子主题 id 与名字，模型据此判断语义归属
                    .append(r.id()).append(" | ").append(r.name())
                    // 最后接上描述（null 安全），换行分隔下一条候选
                    .append(" — ").append(nullSafe(r.description())).append("\n");
        // for 结束：候选清单拼装完毕
        }

        // ===== system + user =====
        // 关键是要求 LLM "只输出一个整数"，否则容易啰嗦
        String system = "你是文档分类助手，会把一段文字归到最合适的子主题编号。\n" +
                // 补充兜底规则：判断不了就输出 -1，且禁止解释，便于后续正则提取
                "如果实在不明确，输出 -1。只输出一个整数（编号），不要解释。";
        // 拼 user prompt：主题名 + 候选清单 + 待分类正文
        String user = "主题：" + nullSafe(topicTitle) + "\n" +
                // 候选清单来自上面的 StringBuilder
                "子主题候选：\n" + choiceBlock +
                // 待分类正文只给前 800 字，控制 token 成本
                "文字 sample（前 800 字）：\n" + nullSafe(sampleText) + "\n" +
                // 最后一句指令：明确要求只回编号
                "请输出编号：";

        // ===== 调 LLM =====
        // try：整段包含网络调用与解析，异常统一返回 null 让上层兜底
        try {
            // 调模型并 trim：去掉可能的换行与空格，方便正则匹配
            String raw = chat(system, user).trim();
            // ===== 抠第一个整数 =====
            // regex 抽 -?\d+（LLM 可能说"答案是 3"或"我选3"——都匹配）
            Matcher m = Pattern.compile("-?\\d+").matcher(raw);
            // 没找到整数说明 LLM 没按约定回答，返回 null 让调用方走兜底
            if (!m.find()) return null;
            // 取出第一个匹配的整数（即 LLM 选的候选编号）
            int idx = Integer.parseInt(m.group());
            // 边界检查
            if (idx < 0 || idx >= subTopics.size()) return null;
            // 编号合法就取该候选的 id 返回
            return subTopics.get(idx).id();
        // 任何异常（含 NumberFormatException）都按"分类失败"处理
        } catch (Exception e) {
            // 只 warn：分类失败不影响上传，上层会退到第一个子主题
            log.warn("[LlmClient] classifySubTopic 失败: {}", e.getMessage());
            // null 是约定的失败信号
            return null;
        // catch 结束：异常已转成 null，不向上抛
        }
    // 方法结束：要么返回命中的 sub_topic id，要么返回 null
    }

    /**
     * 极轻量 ref（不耦合 domain 包）。
     * IngestService 在调 classify 前手动把 SubTopic 转成 SubTopicRef 列表。
     *
     * record 自动生成：
     *   - final 字段 id / name / description
     *   - 构造器：new SubTopicRef(id, name, desc)
     *   - getter：.id() / .name() / .description()
     *   - equals / hashCode / toString
     */
    public record SubTopicRef(String id, String name, String description) {}
// 类结束：LlmClient 的全部通道（llm-service 优先、直连回退、本地兜底）都收敛在这里
}
