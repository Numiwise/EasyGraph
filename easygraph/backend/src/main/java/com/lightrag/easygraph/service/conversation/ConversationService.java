// 声明本类所属的包路径（conversation 子包，负责会话记忆业务）
package com.lightrag.easygraph.service.conversation;

/*
 * ============================================================================
 * ConversationService —— 会话记忆业务层（通用多主题版核心）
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
 *   - LlmServiceClient（摘要压缩走 llm-service，提示词在 Python 侧）
 *
 * ============================================================================
 */

// Jackson 的 TypeReference：泛型反序列化时保留类型（本类暂备用）
import com.fasterxml.jackson.core.type.TypeReference;
// Jackson 的 ObjectMapper：JSON 序列化工具
import com.fasterxml.jackson.databind.ObjectMapper;
// LLM 客户端：摘要压缩时调一次对话接口
import com.lightrag.easygraph.client.LlmServiceClient;
// 会话实体（对应 conversation 表一行）
import com.lightrag.easygraph.domain.Conversation;
// 消息实体（对应 message 表一行）
import com.lightrag.easygraph.domain.Message;
// 会话表 DAO（MyBatis-Plus）
import com.lightrag.easygraph.repository.mapper.ConversationMapper;
// 消息表 DAO（MyBatis-Plus）
import com.lightrag.easygraph.repository.mapper.MessageMapper;
// SLF4J 日志接口
import org.slf4j.Logger;
// SLF4J 日志工厂
import org.slf4j.LoggerFactory;
// Spring 的 @Service：注册为业务层 Bean
import org.springframework.stereotype.Service;
// Spring 事务注解：写操作包在事务里，异常自动回滚
import org.springframework.transaction.annotation.Transactional;

// Instant：记录时间戳
import java.time.Instant;
// ArrayList：拼装记忆上下文用
import java.util.ArrayList;
// LinkedHashMap：需要保持键顺序的 Map 实现
import java.util.List;
// Map：记忆上下文里每条 {role, text} 的结构
import java.util.Map;

/**
 * 会话记忆服务：会话/消息的 CRUD + 摘要逻辑。
 */
// @Service：交给 Spring 容器管理
@Service
// 类声明：会话记忆业务层
public class ConversationService {

    // SLF4J 惯例：以类名为 logger 名
    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);
    // 日志字段声明结束

    /**
     * 默认记忆轮数（用户没有显式设置时用）。
     *
     * 8 轮 ≈ 16 条消息：行业里 RAG 问答的常见默认值，
     * 既能保住多轮指代，又不会让历史把 token 预算吃光。
     */
    // 常量：默认记忆轮数（8 轮 ≈ 16 条消息，平衡连贯性与 token 成本）
    public static final int DEFAULT_MEMORY_TURNS = 8;
    // 常量声明结束

    // 依赖：会话表 mapper（final，构造器注入）
    private final ConversationMapper conversationMapper;
    // 字段声明结束
    // 依赖：消息表 mapper
    private final MessageMapper messageMapper;
    // 字段声明结束
    // 依赖：llm-service 客户端（摘要提示词在 Python 侧的 prompts/summarize_conversation.txt）
    private final LlmServiceClient llmService;
    // 字段声明结束
    // Jackson 实例：线程安全，实例级复用
    private final ObjectMapper json = new ObjectMapper();
    // 字段声明结束

    // 构造器注入：Spring 按参数类型自动传入三个依赖
    public ConversationService(ConversationMapper conversationMapper,
    // 参数列表换行开始
                               MessageMapper messageMapper,
    // 参数 2：消息 mapper
                               LlmServiceClient llmService) {
    // 参数 3：llm-service 客户端，方法体开始
        // 保存会话 mapper 引用
        this.conversationMapper = conversationMapper;
        // 赋值语句结束
        // 保存消息 mapper 引用
        this.messageMapper = messageMapper;
        // 赋值语句结束
        // 保存 llm-service 客户端引用
        this.llmService = llmService;
        // 赋值语句结束
    }
    // 构造器声明结束

    // ================ 会话 CRUD ================

    /**
     * 创建或获取"当前"会话（前端每次发问前必调）。
     *
     * 行为：
     *   - 若 conversationId 已存在 → 直接返。
     *   - 否则用 topicId + (subTopicId 可空) 建一条新会话（标题取首问前 20 字）。
     */
    // @Transactional：查和写在同一事务，异常回滚
    @Transactional
    // 公共方法：获取或创建会话（幂等入口）
    public Conversation getOrCreate(String conversationId, String topicId, String subTopicId,
    // 方法签名换行：子主题与标题参数行
                                     String title, int memoryTurns) {
    // 方法签名换行：标题与轮数参数行，方法体开始
        // 1) 已有 conversationId 直接返
        if (conversationId != null && !conversationId.isBlank()) {
        // 分支：调用方带了会话 id
            // 按主键查会话
            Conversation c = conversationMapper.selectById(conversationId);
            // 查询语句结束
            // 查到了就复用（幂等关键：不会重复建会话）
            if (c != null) return c;
        // 返回判断结束
        }
        // if 块结束
        // 2) 新建
        Conversation c = new Conversation();
        // 新建会话实体
        // 主键规则：cv_ + 16 位无连字符随机串
        c.setId("cv_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        // 主键赋值结束
        // 会话归属的主主题 id
        c.setTopicId(topicId);
        // 主题 id 赋值结束
        // 子主题可空：空串统一归一成 null（列语义上"不限定子主题"）
        c.setSubTopicId((subTopicId == null || subTopicId.isBlank()) ? null : subTopicId);
        // 子主题 id 赋值结束
        // 标题：调用方没给就先叫"新会话"
        c.setTitle((title == null || title.isBlank()) ? "新会话" : title);
        // 标题赋值结束
        // 默认检索模式 mix（LightRAG 的混合检索）
        c.setMode("mix");
        // 模式赋值结束
        // 默认回答来源 lightrag
        c.setSource("lightrag");
        // 来源赋值结束
        // 新会话还没有摘要
        c.setSummaryText(null);
        // 摘要字段置空结束
        // 摘要覆盖到的消息数为 0
        c.setSummaryMsgCount(0);
        // 摘要计数赋值结束
        // 记忆轮数：非正数时回落到默认值
        c.setMemoryTurns(memoryTurns > 0 ? memoryTurns : DEFAULT_MEMORY_TURNS);
        // 轮数赋值结束
        // 状态 active（archive 时改 archived，不真删）
        c.setStatus("active");
        // 状态赋值结束
        // 创建/更新时间都取当前时刻
        c.setCreatedAt(Instant.now());
        // 创建时间赋值结束
        c.setUpdatedAt(Instant.now());
        // 更新时间赋值结束
        // INSERT INTO conversation ...
        conversationMapper.insert(c);
        // 插入语句结束
        // info 日志记录新会话关键字段
        log.info("[ConversationService] 创建会话 id={} title='{}' memoryTurns={}",
        // 日志调用换行续写
                c.getId(), c.getTitle(), c.getMemoryTurns());
        // 日志参数行结束
        // 返回新建的会话
        return c;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 列某主题的所有会话（按 updatedAt DESC）。
     */
    // 公共方法：按主题列会话
    public List<Conversation> listByTopic(String topicId) {
    // 方法体开始
        // 直接委托给 mapper 的自定义查询（SQL 里排好序）
        return conversationMapper.selectByTopicId(topicId);
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 列全部会话（按 updatedAt DESC）——历史会话列表页用。
     */
    // 公共方法：列全部会话
    public List<Conversation> listAll() {
    // 方法体开始
        // 委托给 mapper 的全量查询
        return conversationMapper.selectAll();
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 重命名会话。
     */
    // @Transactional：读改写包在事务里
    @Transactional
    // 公共方法：重命名会话，返回是否成功
    public boolean rename(String conversationId, String newTitle) {
    // 方法体开始
        // 按主键查会话
        Conversation c = conversationMapper.selectById(conversationId);
        // 查询语句结束
        // 不存在直接返回 false
        if (c == null) return false;
        // 空值判断结束
        // 更新标题字段
        c.setTitle(newTitle);
        // 标题赋值结束
        // 刷新更新时间
        c.setUpdatedAt(Instant.now());
        // 时间赋值结束
        // 按主键 UPDATE
        conversationMapper.updateById(c);
        // 更新语句结束
        // 成功返回 true
        return true;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 归档（不真删）。
     */
    // @Transactional：读改写包在事务里
    @Transactional
    // 公共方法：归档会话（软删除）
    public boolean archive(String conversationId) {
    // 方法体开始
        // 按主键查会话
        Conversation c = conversationMapper.selectById(conversationId);
        // 查询语句结束
        // 不存在返回 false
        if (c == null) return false;
        // 空值判断结束
        // 状态改为 archived（历史仍可查，列表默认过滤掉）
        c.setStatus("archived");
        // 状态赋值结束
        // 刷新更新时间
        c.setUpdatedAt(Instant.now());
        // 时间赋值结束
        // 按主键 UPDATE
        conversationMapper.updateById(c);
        // 更新语句结束
        // 成功返回 true
        return true;
    // 返回语句结束
    }
    // 方法体结束

    // ================ 消息追加 + 摘要触发 ================

    /**
     * 追加一条消息；自动检查是否需要摘要。
     *
     * @return 追加结果 + 是否触发了摘要 + 新摘要文本（若有）
     */
    // @Transactional：插消息 + 更新会话 + 可能的摘要写回要在同一事务
    @Transactional
    // 公共方法：追加消息并检查是否触发自动摘要
    public AppendResult appendMessage(String conversationId, Message msg) {
    // 方法体开始
        // 先确认会话存在（不存在直接抛异常让上层 404）
        Conversation c = conversationMapper.selectById(conversationId);
        // 查询语句结束
        if (c == null) {
        // 分支：会话不存在
            // 抛 IllegalArgumentException，全局异常处理器转 4xx
            throw new IllegalArgumentException("conversation not found: " + conversationId);
        // 抛出语句结束
        }
        // if 块结束
        // 1) 分配 position = 当前 max + 1
        int pos = messageMapper.maxPosition(conversationId) + 1;
        // 序号计算结束（position 是会话内消息的顺序号）
        // 反填会话 id 到消息实体
        msg.setConversationId(conversationId);
        // 会话 id 赋值结束
        // 写入分配好的序号
        msg.setPosition(pos);
        // 序号赋值结束
        // 创建时间：调用方没给就用当前时刻
        if (msg.getCreatedAt() == null) msg.setCreatedAt(Instant.now());
        // 时间兜底判断结束
        // INSERT INTO message ...
        messageMapper.insert(msg);
        // 插入语句结束
        // 2) 更新会话 updatedAt + 最近模式 / 来源（用最新一条的）
        c.setUpdatedAt(Instant.now());
        // 更新时间刷新结束
        // 最新消息带模式就同步到会话（列表页展示"上次用的模式"）
        if (msg.getMode() != null) c.setMode(msg.getMode());
        // 模式同步判断结束
        // 最新消息带来源就同步到会话
        if (msg.getSource() != null) c.setSource(msg.getSource());
        // 来源同步判断结束
        // 按主键更新会话行
        conversationMapper.updateById(c);
        // 更新语句结束
        // 3) 检查是否需要摘要（按 user+ai 轮数）
        long msgCount = messageMapper.countByConversationId(conversationId);
        // 统计会话总消息数
        // 阈值换算：摘要轮数 × 2 = 消息数上限（一轮 = 1 user + 1 ai 两条消息）
        int threshold = c.getMemoryTurns() * 2;
        // 超过阈值说明历史太长，需要把旧的问答压成摘要，否则 prompt 会无限膨胀
        if (msgCount > threshold) {
        // 分支：超过阈值，触发摘要压缩
            // 起始 position 取"上次摘要覆盖点"：不能传 threshold，那是消息数阈值而非消息位置，
            // 传错会把前 threshold 条历史永久漏掉、永远不进摘要
            int fromPos = c.getSummaryMsgCount() == null ? 0 : c.getSummaryMsgCount();
            // 执行摘要（从上次覆盖点开始，只压缩新增的历史）
            String newSummary = runSummarization(c, fromPos);
            // 摘要调用结束
            // 返回结果并标记 summarized=true
            return new AppendResult(msg, true, newSummary);
        // 返回语句结束
        }
        // if 块结束
        // 未触发摘要：summarized=false，摘要文本 null
        return new AppendResult(msg, false, null);
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 拼给 LLM 的记忆上下文（供 ChatController 在调 LightRAG 之前注入）。
     *
     * 规则：
     *   - 有 summary_text → 一条 role=system 的摘要（正文由 Python 的提示词模板包装）
     *   - 再取"摘要之后最近 N 条原文"（N = 用户设置的轮数 × 2）
     *
     * @param conversationId 会话 id
     * @param historyTurns   用户选择的历史轮数（1 轮 = user + assistant 两条）；0 表示不带历史
     * @return 多条历史消息（role + text 数组）
     */
    // 公共方法：按用户设置拼装会话记忆上下文
    public List<Map<String, String>> buildMemoryContext(String conversationId, int historyTurns) {
    // 方法体开始
        // 会话不存在返回空列表（上层自然退化成无记忆问答）
        Conversation c = conversationMapper.selectById(conversationId);
        // 查询语句结束
        if (c == null) return List.of();
        // 空值判断结束
        // 结果容器
        List<Map<String, String>> out = new ArrayList<>();
        // 摘要：非空才注入，原文由 Python 侧套提示词模板
        if (c.getSummaryText() != null && !c.getSummaryText().isBlank()) {
            // role=system：Python 收到后会用 prompts/memory_summary.txt 包装成系统消息
            out.add(Map.of("role", "system", "text", c.getSummaryText()));
        }
        // 用户选 0 轮：只保留摘要（如果有），不再带原文，避免 token 浪费
        if (historyTurns <= 0) return out;
        // 摘要覆盖到的消息条数（null 兜底为 0）
        int from = c.getSummaryMsgCount() == null ? 0 : c.getSummaryMsgCount();
        // 查询摘要之后的所有消息（position asc）
        List<Message> recent = messageMapper.selectByConvFromPosition(conversationId, from);
        // 一轮 = user + assistant 两条，所以限制条数是轮数 × 2
        int limit = Math.min(historyTurns, 20) * 2;
        // 超出上限时只保留最近的 limit 条：越早的历史越可能已经进摘要
        if (recent.size() > limit) {
            recent = recent.subList(recent.size() - limit, recent.size());
        }
        // 逐条转成 {role, text} 结构
        for (Message m : recent) {
            // Map.of 构造不可变条目，追加到上下文
            out.add(Map.of("role", m.getRole(), "text", m.getContentText()));
        }
        // 返回完整上下文
        return out;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 旧签名：使用默认轮数，供暂未接入用户设置的调用方使用。
     */
    public List<Map<String, String>> buildMemoryContext(String conversationId) {
        // 直接复用新实现，历史轮数取默认值
        return buildMemoryContext(conversationId, DEFAULT_MEMORY_TURNS);
    }

    /**
     * 手动触发摘要（前端按钮 "立即压缩"）。
     *
     * 把"上次摘要位置 + 1"到当前最大 position 的消息压成新摘要。
     */
    // @Transactional：摘要写回包在事务里
    @Transactional
    // 公共方法：手动触发摘要压缩
    public String manualSummarize(String conversationId) {
    // 方法体开始
        // 会话不存在直接抛异常
        Conversation c = conversationMapper.selectById(conversationId);
        // 查询语句结束
        if (c == null) throw new IllegalArgumentException("conversation not found");
        // 空值判断结束
        // 从"上次摘要覆盖点"开始压缩（null 兜底为 0）
        return runSummarization(c, c.getSummaryMsgCount() == null ? 0 : c.getSummaryMsgCount());
    // 返回语句结束
    }
    // 方法体结束

    // ================ 内部 ================

    /**
     * 真正的摘要逻辑。
     *
     * 把 [fromPos, maxPos] 之间的 user/ai 消息拼成 user prompt 喂给 LLM。
     * 摘要写入 conversation.summary_text / summary_msg_count。
     */
    // 私有方法：执行摘要压缩（fromPos 为起始 position）
    private String runSummarization(Conversation c, int fromPos) {
    // 方法体开始
        // 查询 fromPos 之后的所有消息（要压缩的增量）
        List<Message> msgs = messageMapper.selectByConvFromPosition(c.getId(), fromPos);
        // 查询语句结束
        // 没有增量消息就原样返回旧摘要
        if (msgs.isEmpty()) return c.getSummaryText();
        // 空列表判断结束
        // 1) 只拼"数据"：旧摘要 + 增量消息，提示词文案由 Python 模板负责
        // 旧摘要（可为空）：Python 侧模板会决定"合并旧摘要"的措辞
        String previousSummary = c.getSummaryText() == null ? "" : c.getSummaryText();
        // 增量消息按 "- role: content" 逐行拼接，仅做数据序列化，不含任何指令句
        StringBuilder sb = new StringBuilder();
        // 逐条追加消息
        for (Message m : msgs) {
            // role 与正文之间用冒号分隔，便于模型区分谁说的话
            sb.append("- ").append(m.getRole()).append(": ").append(m.getContentText()).append("\n");
        }
        // 2) 调 llm-service：模板、字数限制、第三人称等要求都在 Python 侧
        String newSummary;
        // 声明结果变量（try/catch 里分别赋值）
        try {
            // 只传结构化数据：历史正文 + 上一版摘要
            newSummary = llmService.summarize(sb.toString(), previousSummary);
            // LLM 调用结束
            // 返回 null 兜底为空串
            if (newSummary == null) newSummary = "";
            // 空值兜底结束
            // 去掉首尾空白（LLM 常带多余换行）
            newSummary = newSummary.trim();
        // 清理语句结束
        } catch (Exception e) {
        // catch 块：LLM 失败
            // 记 warn 后保留旧摘要（摘要失败不能丢历史）
            log.warn("[ConversationService] 摘要 LLM 调用失败，保留旧摘要: {}", e.getMessage());
        // 日志语句结束
            return c.getSummaryText();
        // 兜底返回结束
        }
        // try-catch 结束
        // 3) 写回 conversation
        int newFromPos = msgs.get(msgs.size() - 1).getPosition() + 1;
        // 新覆盖点：最后一条增量消息的下一位置
        // 保存新摘要文本
        c.setSummaryText(newSummary);
        // 摘要赋值结束
        // 记录摘要覆盖到的消息数
        c.setSummaryMsgCount(newFromPos);
        // 计数赋值结束
        // 刷新更新时间
        c.setUpdatedAt(Instant.now());
        // 时间赋值结束
        // 按主键更新会话行
        conversationMapper.updateById(c);
        // 更新语句结束
        // info 日志：摘要完成的关键信息
        log.info("[ConversationService] 摘要完成 conv={} 覆盖到 position={} 摘要长度={}",
        // 日志调用换行续写
                c.getId(), newFromPos - 1, newSummary.length());
        // 日志参数行结束
        // 返回新摘要给调用方
        return newSummary;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * AppendResult —— 追加消息 + 摘要触发结果。
     *
     * 用不可变对象（public final 字段 + 无 setter）传递三个结果，
     * 调用方只能读不能改，避免半路上消息状态被意外篡改。
     */
    // 静态内部类：appendMessage 的返回值载体
    public static class AppendResult {
    // 类体开始
        /** 本次落库的消息（含 position），前端把它渲染成最新一条气泡。 */
        // 字段：本次追加的消息
        public final Message message;
        // 字段声明结束
        /** 本次追加是否触发了自动摘要压缩（达到 memory_turns 阈值时为 true）。 */
        // 字段：是否触发摘要
        public final boolean summarized;
        // 字段声明结束
        /** 摘要文本：summarized=true 时是新摘要，否则是已有的旧摘要（可能为 null）。 */
        // 字段：摘要文本
        public final String summaryText;
        // 字段声明结束

        // 全参构造器：final 字段只能在这里赋值
        public AppendResult(Message message, boolean summarized, String summaryText) {
        // 方法体开始
            this.message = message;
            // 消息赋值结束
            this.summarized = summarized;
            // 触发标记赋值结束
            this.summaryText = summaryText;
            // 摘要文本赋值结束
        }
        // 构造器声明结束
    }
    // 内部类体结束
}
// 类体结束
