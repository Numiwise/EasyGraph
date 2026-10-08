package com.lightrag.v4.client;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatLanguageModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LangChain4j LLM 客户端（v4 Refactor C）。
 *
 * - 注入 spring-boot-starter 自动装配好的 ChatLanguageModel bean
 * - 提供 chat() 给任意 prompt 调用
 * - 提供 splitSubTopics() 用于「主题拆子主题」（替代 TopicService.autoSplitStub）
 *
 * v4 暂时只走 chat 模型，后续如果 streaming 需求给 controller 用，再注入
 * StreamingChatLanguageModel。
 */
@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    /** 抓 ```json ... ``` 代码块；如 LLM 不老实输出 markdown fence，就退化到原文。 */
    private static final Pattern JSON_FENCE = Pattern.compile("```(?:json)?\\s*(.*?)\\s*```",
            Pattern.DOTALL);

    private final ChatLanguageModel chatModel;
    private final ObjectMapper mapper = new ObjectMapper();

    public LlmClient(ChatLanguageModel chatModel) {
        this.chatModel = chatModel;
    }

    /** 原始 chat 调用（给其它场景，比如 RAG 回答 / 文件分类）。 */
    public String chat(String systemPrompt, String userPrompt) {
        log.debug("[LlmClient] chat() system={} chars, user={} chars",
                systemPrompt == null ? 0 : systemPrompt.length(),
                userPrompt == null ? 0 : userPrompt.length());
        java.util.List<dev.langchain4j.data.message.ChatMessage> msgs = new java.util.ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            msgs.add(dev.langchain4j.data.message.SystemMessage.from(systemPrompt));
        }
        msgs.add(dev.langchain4j.data.message.UserMessage.from(userPrompt));
        dev.langchain4j.model.chat.request.ChatRequest req =
                dev.langchain4j.model.chat.request.ChatRequest.builder()
                        .messages(msgs)
                        .build();
        return chatModel.chat(req).aiMessage().text();
    }

    /**
     * 用 LLM 把主题拆解成 3-6 个子主题。
     *
     * 期望返回 JSON:
     *   [
     *     {"name":"...","description":"..."},
     *     ...
     *   ]
     *
     * 异常路径（LLM 调用失败 / 返回无法解析）一律走 fallbackSubTopics()。
     */
    public List<Map<String, String>> splitSubTopics(String title, String description) {
        String system = "你是知识管理助手，需要把用户给的主题拆分成 3-6 个互不重叠的子主题。\n" +
                "严格按 JSON 数组返回，元素形如 {\"name\":\"...\",\"description\":\"...\"}。\n" +
                "name 不超过 12 个汉字；description 一句话即可。";
        String user = "主题标题：" + nullSafe(title) + "\n主题描述：" + nullSafe(description)
                + "\n请输出 JSON 数组：";
        String raw;
        try {
            raw = chat(system, user);
        } catch (Exception e) {
            log.warn("[LlmClient] splitSubTopics LLM 调用失败，走 fallback: {}", e.getMessage());
            return fallbackSubTopics(title);
        }
        if (raw == null || raw.isBlank()) {
            log.warn("[LlmClient] splitSubTopics LLM 返回空，走 fallback");
            return fallbackSubTopics(title);
        }
        String json = extractJson(raw);
        try {
            List<Map<String, String>> out = mapper.readValue(json,
                    new TypeReference<List<Map<String, String>>>() {});
            // 基本校验
            if (out == null || out.isEmpty()) {
                log.warn("[LlmClient] splitSubTopics LLM 返回空数组，走 fallback");
                return fallbackSubTopics(title);
            }
            for (Map<String, String> m : out) {
                if (!m.containsKey("name") || m.get("name") == null || m.get("name").isBlank()) {
                    log.warn("[LlmClient] 缺 name 字段，走 fallback: {}", m);
                    return fallbackSubTopics(title);
                }
            }
            log.info("[LlmClient] splitSubTopics OK: {} 子主题", out.size());
            return out;
        } catch (Exception e) {
            log.warn("[LlmClient] splitSubTopics JSON 解析失败 (raw={}): {}，走 fallback",
                    raw.length() > 200 ? raw.substring(0, 200) + "..." : raw, e.getMessage());
            return fallbackSubTopics(title);
        }
    }

    /** 找 markdown json fence 里的 JSON，否则退回到原文尝试解析。 */
    private String extractJson(String raw) {
        Matcher m = JSON_FENCE.matcher(raw);
        if (m.find()) return m.group(1);
        return raw.trim();
    }

    private String nullSafe(String s) {
        return s == null ? "" : s;
    }

    /** 兜底：固定 4 个示例子主题（与旧 autoSplitStub 一致）。 */
    public List<Map<String, String>> fallbackSubTopics(String title) {
        String prefix = title == null || title.isBlank() ? "这个主题" : title;
        List<Map<String, String>> out = new java.util.ArrayList<>();
        add(out, prefix + "：背景与起源", "形成背景、起源、发展脉络");
        add(out, prefix + "：核心要素", "关键的定义、要素、关键概念");
        add(out, prefix + "：应用与影响", "实际应用场景与社会影响");
        add(out, prefix + "：延伸与展望", "延伸到其他领域的可能性、未来展望");
        return out;
    }

    /**
     * LLM 判定一段文字属于哪个 subTopic。
     * 输入：topic 标题 + subTopics 列表 + 文字 sample（前 800 字）。
     * 输出：subTopic.id 或 subTopic.name（命中唯一的）；命中失败返 null（caller 走 fallback）。
     */
    public String classifySubTopic(String topicTitle,
                                   List<SubTopicRef> subTopics,
                                   String sampleText) {
        StringBuilder choiceBlock = new StringBuilder();
        for (int i = 0; i < subTopics.size(); i++) {
            SubTopicRef r = subTopics.get(i);
            choiceBlock.append(i).append(") ")
                    .append(r.id()).append(" | ").append(r.name())
                    .append(" — ").append(nullSafe(r.description())).append("\n");
        }
        String system = "你是文档分类助手，会把一段文字归到最合适的子主题编号。\n" +
                "如果实在不明确，输出 -1。只输出一个整数（编号），不要解释。";
        String user = "主题：" + nullSafe(topicTitle) + "\n"
                + "子主题候选：\n" + choiceBlock
                + "文字 sample（前 800 字）：\n" + nullSafe(sampleText) + "\n"
                + "请输出编号：";
        try {
            String raw = chat(system, user).trim();
            // 取第一个出现的整数
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("-?\\d+").matcher(raw);
            if (!m.find()) return null;
            int idx = Integer.parseInt(m.group());
            if (idx < 0 || idx >= subTopics.size()) return null;
            SubTopicRef r = subTopics.get(idx);
            return r.id();
        } catch (Exception e) {
            log.warn("[LlmClient] classifySubTopic 失败: {}", e.getMessage());
            return null;
        }
    }

    /** 极轻量 ref（不耦合 domain） */
    public record SubTopicRef(String id, String name, String description) {}

    private static void add(List<Map<String, String>> out, String name, String desc) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("description", desc);
        out.add(m);
    }
}
