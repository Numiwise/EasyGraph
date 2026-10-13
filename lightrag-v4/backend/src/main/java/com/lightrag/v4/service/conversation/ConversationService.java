package com.lightrag.v4.service.conversation;

/*
 * ============================================================================
 * ConversationService —— 会话记忆业务层（V4 通用多主题版核心）
 * ============================================================================
 *
 * 一句话：服务端持久化对话 + 记忆轮数控制 + 自动摘要。
 *
 * 核心能力：
 *   1) 会话 CRUD（create / list / rename / archive）
 *   2) 消息追加（appendMessage；分配 position；自动触发摘要检查）
 *   3) 轮数检查：消息数超过 memory_turns 时，自动调 LLM 压缩旧消息为 summary
 *   4) 摘要读取：检索会话历史时返 summary_text + 最近 N 条原文
 *   5) 跨会话上下文拼装：把"旧摘要 + 新消息"拼成给 LLM 的 memory 上下文
 *
 * 谁调它？
 *   - ChatController.chatStream / chat（每轮问答后 appendMessage）
 *   - ConversationController（前端会话管理 API）
 *
 * 它依赖谁？
 *   - ConversationMapper / MessageMapper
 *   - LlmClient（摘要压缩时调一次 LLM）
 *
 * ============================================================================
 */

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lightrag.v4.client.LlmClient;
import com.lightrag.v4.domain.Conversation;
import com.lightrag.v4.domain.Message;
import com.lightrag.v4.repository.mapper.ConversationMapper;
import com.lightrag.v4.repository.mapper.MessageMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话记忆服务：会话/消息的 CRUD + 摘要逻辑。
 */
@Service
public class ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);

    /** 默认记忆轮数（用户没有显式设置时用）。 */
    public static final int DEFAULT_MEMORY_TURNS = 12;

    /** 摘要用 system prompt（中文，按"对话摘要员"角色）。 */
    private static final String SUMMARIZER_SYSTEM =
            "你是一个对话摘要助手。请把用户的连续问答历史压成一段简洁的中文摘要，" +
            "保留关键事实、人物、数字、结论。" +
            "摘要使用第三人称，不用列举每条问答，只给出总体脉络。" +
            "限制 300 字以内。";

    private final ConversationMapper conversationMapper;
    private final MessageMapper messageMapper;
    private final LlmClient llmClient;
    private final ObjectMapper json = new ObjectMapper();

    public ConversationService(ConversationMapper conversationMapper,
                               MessageMapper messageMapper,
                               LlmClient llmClient) {
        this.conversationMapper = conversationMapper;
        this.messageMapper = messageMapper;
        this.llmClient = llmClient;
    }

    // ================ 会话 CRUD ================

    /**
     * 创建或获取"当前"会话（前端每次发问前必调）。
     *
     * 行为：
     *   - 若 conversationId 已存在 → 直接返。
     *   - 否则用 topicId + (subTopicId 可空) 建一条新会话（标题取首问前 20 字）。
     */
    @Transactional
    public Conversation getOrCreate(String conversationId, String topicId, String subTopicId,
                                     String title, int memoryTurns) {
        // 1) 已有 conversationId 直接返
        if (conversationId != null && !conversationId.isBlank()) {
            Conversation c = conversationMapper.selectById(conversationId);
            if (c != null) return c;
        }
        // 2) 新建
        Conversation c = new Conversation();
        c.setId("cv_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        c.setTopicId(topicId);
        c.setSubTopicId((subTopicId == null || subTopicId.isBlank()) ? null : subTopicId);
        c.setTitle((title == null || title.isBlank()) ? "新会话" : title);
        c.setMode("mix");
        c.setSource("lightrag");
        c.setSummaryText(null);
        c.setSummaryMsgCount(0);
        c.setMemoryTurns(memoryTurns > 0 ? memoryTurns : DEFAULT_MEMORY_TURNS);
        c.setStatus("active");
        c.setCreatedAt(Instant.now());
        c.setUpdatedAt(Instant.now());
        conversationMapper.insert(c);
        log.info("[ConversationService] 创建会话 id={} title='{}' memoryTurns={}",
                c.getId(), c.getTitle(), c.getMemoryTurns());
        return c;
    }

    /**
     * 列某主题的所有会话（按 updatedAt DESC）。
     */
    public List<Conversation> listByTopic(String topicId) {
        return conversationMapper.selectByTopicId(topicId);
    }

    /**
     * 列全部会话（按 updatedAt DESC）——历史会话列表页用。
     */
    public List<Conversation> listAll() {
        return conversationMapper.selectAll();
    }

    /**
     * 重命名会话。
     */
    @Transactional
    public boolean rename(String conversationId, String newTitle) {
        Conversation c = conversationMapper.selectById(conversationId);
        if (c == null) return false;
        c.setTitle(newTitle);
        c.setUpdatedAt(Instant.now());
        conversationMapper.updateById(c);
        return true;
    }

    /**
     * 归档（不真删）。
     */
    @Transactional
    public boolean archive(String conversationId) {
        Conversation c = conversationMapper.selectById(conversationId);
        if (c == null) return false;
        c.setStatus("archived");
        c.setUpdatedAt(Instant.now());
        conversationMapper.updateById(c);
        return true;
    }

    // ================ 消息追加 + 摘要触发 ================

    /**
     * 追加一条消息；自动检查是否需要摘要。
     *
     * @return 追加结果 + 是否触发了摘要 + 新摘要文本（若有）
     */
    @Transactional
    public AppendResult appendMessage(String conversationId, Message msg) {
        Conversation c = conversationMapper.selectById(conversationId);
        if (c == null) {
            throw new IllegalArgumentException("conversation not found: " + conversationId);
        }
        // 1) 分配 position = 当前 max + 1
        int pos = messageMapper.maxPosition(conversationId) + 1;
        msg.setConversationId(conversationId);
        msg.setPosition(pos);
        if (msg.getCreatedAt() == null) msg.setCreatedAt(Instant.now());
        messageMapper.insert(msg);
        // 2) 更新会话 updatedAt + 最近模式 / 来源（用最新一条的）
        c.setUpdatedAt(Instant.now());
        if (msg.getMode() != null) c.setMode(msg.getMode());
        if (msg.getSource() != null) c.setSource(msg.getSource());
        conversationMapper.updateById(c);
        // 3) 检查是否需要摘要（按 user+ai 轮数）
        long msgCount = messageMapper.countByConversationId(conversationId);
        int threshold = c.getMemoryTurns() * 2; // 一轮 = 1 user + 1 ai；按总消息数算
        if (msgCount > threshold) {
            String newSummary = runSummarization(c, threshold);
            return new AppendResult(msg, true, newSummary);
        }
        return new AppendResult(msg, false, null);
    }

    /**
     * 拼给 LLM 的记忆上下文（供 ChatController 在调 LightRAG 之前注入 system 消息用）。
     *
     * 规则：
     *   - 若有 summary_text → "摘要 + 最近 N 条原文"（N 取决于 memoryTurns）
     *   - 若无 → 直接用最近 N 条原文（position desc 取 N 条）
     *
     * @return 多条历史消息（role + text 数组），给 LLM 当 user/system 上下文
     */
    public List<Map<String, String>> buildMemoryContext(String conversationId) {
        Conversation c = conversationMapper.selectById(conversationId);
        if (c == null) return List.of();
        // 1) 摘要部分（若有）
        List<Map<String, String>> out = new ArrayList<>();
        if (c.getSummaryText() != null && !c.getSummaryText().isBlank()) {
            out.add(Map.of("role", "system", "text",
                    "以下是本会话之前对话的摘要，供你参考保持连贯性：\n" + c.getSummaryText()));
        }
        // 2) 摘要之后的所有消息（按 position asc）
        int from = c.getSummaryMsgCount() == null ? 0 : c.getSummaryMsgCount();
        List<Message> recent = messageMapper.selectByConvFromPosition(conversationId, from);
        for (Message m : recent) {
            out.add(Map.of("role", m.getRole(), "text", m.getContentText()));
        }
        return out;
    }

    /**
     * 手动触发摘要（前端按钮 "立即压缩"）。
     *
     * 把"上次摘要位置 + 1"到当前最大 position 的消息压成新摘要。
     */
    @Transactional
    public String manualSummarize(String conversationId) {
        Conversation c = conversationMapper.selectById(conversationId);
        if (c == null) throw new IllegalArgumentException("conversation not found");
        return runSummarization(c, c.getSummaryMsgCount() == null ? 0 : c.getSummaryMsgCount());
    }

    // ================ 内部 ================

    /**
     * 真正的摘要逻辑。
     *
     * 把 [fromPos, maxPos] 之间的 user/ai 消息拼成 user prompt 喂给 LLM。
     * 摘要写入 conversation.summary_text / summary_msg_count。
     */
    private String runSummarization(Conversation c, int fromPos) {
        List<Message> msgs = messageMapper.selectByConvFromPosition(c.getId(), fromPos);
        if (msgs.isEmpty()) return c.getSummaryText();
        // 1) 拼 user prompt：上次摘要（如果有）+ 增量消息
        StringBuilder sb = new StringBuilder();
        if (c.getSummaryText() != null && !c.getSummaryText().isBlank()) {
            sb.append("【已有摘要】\n").append(c.getSummaryText()).append("\n\n");
        }
        sb.append("【新对话增量（position=").append(fromPos).append("..").append(msgs.get(msgs.size()-1).getPosition()).append("）】\n");
        for (Message m : msgs) {
            sb.append("- ").append(m.getRole()).append(": ").append(m.getContentText()).append("\n");
        }
        sb.append("\n请输出合并后的新摘要（中文，300 字以内）。");
        // 2) 调 LLM（可能因限流 / 网络失败 → 兜底保留旧摘要）
        String newSummary;
        try {
            newSummary = llmClient.chat(SUMMARIZER_SYSTEM, sb.toString());
            if (newSummary == null) newSummary = "";
            newSummary = newSummary.trim();
        } catch (Exception e) {
            log.warn("[ConversationService] 摘要 LLM 调用失败，保留旧摘要: {}", e.getMessage());
            return c.getSummaryText();
        }
        // 3) 写回 conversation
        int newFromPos = msgs.get(msgs.size() - 1).getPosition() + 1;
        c.setSummaryText(newSummary);
        c.setSummaryMsgCount(newFromPos);
        c.setUpdatedAt(Instant.now());
        conversationMapper.updateById(c);
        log.info("[ConversationService] 摘要完成 conv={} 覆盖到 position={} 摘要长度={}",
                c.getId(), newFromPos - 1, newSummary.length());
        return newSummary;
    }

    /**
     * AppendResult —— 追加消息 + 摘要触发结果。
     */
    public static class AppendResult {
        public final Message message;
        public final boolean summarized;
        public final String summaryText;

        public AppendResult(Message message, boolean summarized, String summaryText) {
            this.message = message;
            this.summarized = summarized;
            this.summaryText = summaryText;
        }
    }
}