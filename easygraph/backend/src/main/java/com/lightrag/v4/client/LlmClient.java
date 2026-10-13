package com.lightrag.v4.client;

/*
 * ============================================================================
 * LlmClient —— 跟 LLM（OpenAI 兼容服务）打交道
 * ============================================================================
 *
 * 一句话：本类把"问 LLM 一句话"包装成同步阻塞的 String，方便其它 Java 类用。
 *
 * 谁调它？
 *   - TopicService.autoSplitWithLlm  → splitSubTopics() 拆子主题
 *   - IngestService.runAsync         → classifySubTopic() 给文件归类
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
     * Spring Boot starter 根据 application.yml 里的 langchain4j.open-ai 配置 new 它。
     */
    private final ChatLanguageModel chatModel;

    /** Jackson：Java 里最常用的 JSON 库 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 构造器注入：Spring 启动时把已经 new 好的 ChatLanguageModel 传进来。
     */
    public LlmClient(ChatLanguageModel chatModel) {
        this.chatModel = chatModel;
    }

    /**
     * 探活：发一个最小 prompt 问 LLM，能拿到非空响应就说明 OK。
     *
     * 用法：HealthController.components() 调用，看 LLM 端点通不通。
     * 失败兜底：catch Throwable，返 false（不抛）。
     */
    public boolean ping() {
        try {
            // 最小 prompt："ping" 让 LLM 返任何短文本
            String ans = chat("", "ping");
            // 任何非空响应都算 OK（不校验内容）
            return ans != null && !ans.isBlank();
        } catch (Throwable t) {
            // 网络断 / 限流 / 401 等都算失败
            return false;
        }
    }

    /**
     * 一次问答，返 LLM 完整回复的纯文本。
     *
     * @param systemPrompt 角色设定（"你是一个文档分类助手" 等）
     * @param userPrompt   用户实际问的
     * @return LLM 回复的纯字符串
     */
    public String chat(String systemPrompt, String userPrompt) {
        // 打 debug 日志（不打到 stdout；默认 logging.level.com.lightrag.v4=DEBUG 才看得到）
        log.debug("[LlmClient] chat() system={} chars, user={} chars",
                systemPrompt == null ? 0 : systemPrompt.length(),
                userPrompt == null ? 0 : userPrompt.length());

        // ===== 构造消息列表 =====
        // ArrayList 是 Java 里最常用的"动态数组"实现
        // dev.langchain4j.data.message.ChatMessage 是公共父类型
        List<dev.langchain4j.data.message.ChatMessage> msgs = new ArrayList<>();
        // 如果 systemPrompt 不空，加一个 SystemMessage
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            msgs.add(dev.langchain4j.data.message.SystemMessage.from(systemPrompt));
        }
        // 必加的 UserMessage
        msgs.add(dev.langchain4j.data.message.UserMessage.from(userPrompt));

        // ===== 构造 ChatRequest =====
        // ChatRequest.builder() 链式调用：messages(...) + build()
        ChatRequest req = ChatRequest.builder()
                .messages(msgs)
                .build();

        // ===== 阻塞调用，等 LLM 完整回复 =====
        // chat(req) 返 ChatResponse；aiMessage() 拿 AiMessage；.text() 拿纯文本
        return chatModel.chat(req).aiMessage().text();
    }

    /**
     * 简化版 chat：无 system prompt，单条 user 提问。
     *
     * 谁用？
     *   - PromptProfileService —— 提炼"重点实体类型"等抽取建议
     * */
    public String quickChat(String userPrompt) {
        return chat(null, userPrompt);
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
        // ===== system prompt =====
        // 告诉 LLM"你是一个知识管理助手，输出 JSON 数组"
        String system =
                "你是知识管理助手，需要把用户给的主题拆分成 3-6 个互不重叠的子主题。\n" +
                "严格按 JSON 数组返回，元素形如 {\"name\":\"...\",\"description\":\"...\"}。\n" +
                "name 不超过 12 个汉字；description 一句话即可。";

        // ===== user prompt =====
        // 把 title/description 拼成 LLM 看得明白的格式
        String user = "主题标题：" + nullSafe(title) +
                "\n主题描述：" + nullSafe(description) +
                "\n请输出 JSON 数组：";

        // ===== 调 LLM =====
        String raw;
        try {
            // 阻塞调用：等 LLM 完整回复
            raw = chat(system, user);
        } catch (Exception e) {
            // 失败：网络 / 限流 / 鉴权错误都到这里
            log.warn("[LlmClient] splitSubTopics LLM 调用失败，走 fallback: {}", e.getMessage());
            // fallbackSubTopics 是本地写死的 4 段通用模板，不调 LLM
            return fallbackSubTopics(title);
        }

        // ===== 容错：空回复 =====
        // isBlank() 比 isEmpty() 更严，null / "" / "   " 都算空
        if (raw == null || raw.isBlank()) {
            log.warn("[LlmClient] splitSubTopics LLM 返回空，走 fallback");
            return fallbackSubTopics(title);
        }

        // ===== 抠 JSON =====
        // LLM 经常包 ```json ... ``` fence，先抠出来
        String json = extractJson(raw);

        // ===== 反序列化为 List<Map> =====
        // TypeReference 用来告诉 Jackson "List 里每个元素是 Map<String,String>"
        List<Map<String, String>> out;
        try {
            out = mapper.readValue(json, new TypeReference<List<Map<String, String>>>() {});
        } catch (Exception e) {
            // JSON 解析失败（比如 LLM 输出不是合法 JSON）
            log.warn("[LlmClient] splitSubTopics JSON 解析失败 (raw={}): {}，走 fallback",
                    raw.length() > 200 ? raw.substring(0, 200) + "..." : raw, e.getMessage());
            return fallbackSubTopics(title);
        }

        // ===== 校验 =====
        // 防御性编程：LLM 可能返回 [] 或每条缺 name 字段
        if (out == null || out.isEmpty()) {
            log.warn("[LlmClient] splitSubTopics LLM 返回空数组，走 fallback");
            return fallbackSubTopics(title);
        }
        for (Map<String, String> m : out) {
            // LLM 可能漏掉 name 字段（map.get 不存在时返 null，null/空都算缺）
            if (!m.containsKey("name") || m.get("name") == null || m.get("name").isBlank()) {
                log.warn("[LlmClient] 缺 name 字段，走 fallback: {}", m);
                return fallbackSubTopics(title);
            }
        }
        // 一切 OK
        log.info("[LlmClient] splitSubTopics OK: {} 子主题", out.size());
        return out;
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
        if (m.find()) return m.group(1);   // group(1) = 第一个捕获组 = (.*?) 那段
        return raw.trim();                  // 没 fence 就整体当 JSON
    }

    /**
     * null 安全：null → ""。为什么？因为 String 拼接时 null 会变字面 "null"。
     * 简单保护，统一兜底。
     */
    private String nullSafe(String s) {
        return s == null ? "" : s;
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
        List<Map<String, String>> out = new ArrayList<>();
        // 4 段通用模板：背景/核心/应用/延伸
        add(out, prefix + "：背景与起源", "形成背景、起源、发展脉络");
        add(out, prefix + "：核心要素", "关键的定义、要素、关键概念");
        add(out, prefix + "：应用与影响", "实际应用场景与社会影响");
        add(out, prefix + "：延伸与展望", "延伸到其他领域的可能性、未来展望");
        return out;
    }

    /**
     * 内部工具：往 List 里 add 一条 {name, description}。
     * LinkedHashMap 保留插入顺序（HashMap 不保证）。
     */
    private static void add(List<Map<String, String>> out, String name, String desc) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("description", desc);
        out.add(m);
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
                                   List<SubTopicRef> subTopics,
                                   String sampleText) {
        // ===== 拼候选列表（0/1/2/...）=====
        // StringBuilder 比 String + 拼接快（避免每次 new String）
        StringBuilder choiceBlock = new StringBuilder();
        for (int i = 0; i < subTopics.size(); i++) {
            SubTopicRef r = subTopics.get(i);
            // 输出形如 "0) id | name — desc"
            choiceBlock.append(i).append(") ")
                    .append(r.id()).append(" | ").append(r.name())
                    .append(" — ").append(nullSafe(r.description())).append("\n");
        }

        // ===== system + user =====
        // 关键是要求 LLM "只输出一个整数"，否则容易啰嗦
        String system = "你是文档分类助手，会把一段文字归到最合适的子主题编号。\n" +
                "如果实在不明确，输出 -1。只输出一个整数（编号），不要解释。";
        String user = "主题：" + nullSafe(topicTitle) + "\n" +
                "子主题候选：\n" + choiceBlock +
                "文字 sample（前 800 字）：\n" + nullSafe(sampleText) + "\n" +
                "请输出编号：";

        // ===== 调 LLM =====
        try {
            String raw = chat(system, user).trim();
            // ===== 抠第一个整数 =====
            // regex 抽 -?\d+（LLM 可能说"答案是 3"或"我选3"——都匹配）
            Matcher m = Pattern.compile("-?\\d+").matcher(raw);
            if (!m.find()) return null;          // 没找到整数
            int idx = Integer.parseInt(m.group()); // 取出第一个匹配
            // 边界检查
            if (idx < 0 || idx >= subTopics.size()) return null;
            return subTopics.get(idx).id();       // 返命中的 id
        } catch (Exception e) {
            log.warn("[LlmClient] classifySubTopic 失败: {}", e.getMessage());
            return null;
        }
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
}
