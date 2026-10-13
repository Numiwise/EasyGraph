package com.lightrag.v4.service.topic;

/*
 * ============================================================================
 * TopicService —— 主题 / 子主题业务层
 * ============================================================================
 *
 * 一句话：本类是"创建主题 + LLM 拆子主题 + 写 H2 表"的协调员。
 *
 * 谁调它？
 *   - TopicController.create() 调 create() 来"新建主题"
 *   - TopicController.list()   调 listAll() 来"列主题"
 *   - HomeView.vue / TopicView.vue 不直接 import 它（只通过 controller 间接调）
 *
 * 它依赖谁？
 *   - TopicMapper / SubTopicMapper（MyBatis-Plus 生成的 mapper）
 *   - LlmClient（调 langchain4j ChatModel，让 LLM 拆子主题）
 *
 * 谁被它依赖？
 *   - 没人。Service 是"业务终点"，不会再被 Service 调。
 *
 * ============================================================================
 * 关键 Spring / Java 概念（给初学者看）
 * ============================================================================
 *
 * (1) @Service
 *     把这个类交给 Spring 当"业务组件"。Spring 启动时自动 new 一个实例，
 *     放进 IOC 容器。需要用的地方用构造器注入就能拿到。
 *
 * (2) @Transactional
 *     把方法包成"事务"。方法里所有数据库操作要么全成功，要么全回滚。
 *     例如 create()：插 topic + 拆子主题 + 插 sub_topics，任何一步失败都回滚。
 *     关键约束：@Transactional 只对 public 方法生效，且只能"跨 bean 调用"
 *     （同一个 bean 内 this.create() 这种不会触发事务）。
 *
 * (3) final 字段 + 构造器注入
 *     private final TopicMapper topicMapper —— 一旦构造完就不可变。
 *     Spring 看到构造器需要 TopicMapper，就从容器里找 TopicMapper 实例传进来。
 *     你没写 new，但 Spring 帮你 new 了。
 *
 * (4) 日志
 *     LoggerFactory.getLogger(TopicService.class) 拿到 SLF4J logger。
 *     log.info(...) 打 INFO 级；log.warn(...) 打 WARN；log.error(...) 打 ERROR。
 *
 * (5) 工具方法（private static）
 *     比如 trim()，用 private static 表示"只在这个类内部 / 不依赖实例状态"。
 *
 * ============================================================================
 */

// LlmClient —— 调 LLM（拆子主题 / 兜底回答）
import com.lightrag.v4.client.LlmClient;
// SubTopic —— 子主题实体
import com.lightrag.v4.domain.SubTopic;
// Topic —— 主题实体
import com.lightrag.v4.domain.Topic;
// SubTopicMapper —— MyBatis-Plus 的子主题 DAO
import com.lightrag.v4.repository.mapper.SubTopicMapper;
// TopicMapper —— MyBatis-Plus 的主题 DAO
import com.lightrag.v4.repository.mapper.TopicMapper;
// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Service —— 标记本类是 @Service（业务层），启动时自动实例化放进 IOC 容器
import org.springframework.stereotype.Service;
// Transactional —— 标记方法启用数据库事务（异常时自动回滚）
import org.springframework.transaction.annotation.Transactional;

// Instant —— Java 8 时间戳（写入 createdAt / updatedAt 字段）
import java.time.Instant;
// Comparator —— 集合排序工具（按 updatedAt 倒序排子主题）
import java.util.Comparator;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射（LLM 返回 JSON 解析用）
import java.util.Map;

/**
 * 主题 / 子主题业务层。
 *
 * 关键方法：
 *   create(title, desc, strategy)  建 topic + 调 LLM 拆 sub_topics（事务）
 *   listAll()                     列全部"未软删"主题
 *   findById(id)                  单条查
 *   findSubTopicsByTopicId(id)    单条 topic 的所有 sub_topics
 *   softDelete(id)                软删（status='deleted'，deleted_at=now）
 */
@Service
public class TopicService {

    // SLF4J logger：用类名作为 logger 名是惯例（方便定位）
    private static final Logger log = LoggerFactory.getLogger(TopicService.class);

    // 3 个依赖。注意：都是 final，不能再赋值。
    private final TopicMapper topicMapper;            // 主题表的 mapper（自动注入）
    private final SubTopicMapper subTopicMapper;       // 子主题表的 mapper
    private final LlmClient llmClient;                 // LLM 客户端（langchain4j 包装）

    /**
     * 构造器注入。Spring 启动时，会自动：
     *   1. 找 TopicMapper 类型 → 用 MyBatis-Plus 生成的实现类 new 一个
     *   2. 找 SubTopicMapper → 同上
     *   3. 找 LlmClient → @Component 标过的客户端类
     *   4. 调用本构造器把三者都传进来
     */
    public TopicService(TopicMapper topicMapper,
                        SubTopicMapper subTopicMapper,
                        LlmClient llmClient) {
        // this.xxx = xxx 是 Java 构造器赋值语法；
        // 上面 final 字段必须在构造器内被赋值一次（否则编译错误）
        this.topicMapper = topicMapper;
        this.subTopicMapper = subTopicMapper;
        this.llmClient = llmClient;
    }

    /**
     * 创建主题 + 自动拆子主题。
     *
     * 业务流程（@Transactional 包整段）：
     *   1. 在 topic 表插一行（status=draft）
     *   2. 如果策略是 "llm_auto"，调 LlmClient.splitSubTopics() 拆 3-6 个子主题
     *   3. 在 sub_topic 表里批量插子主题
     *   4. 更新 topic.subTopicCount = N、status = "ready"
     *   5. 重新 selectById 把数据库默认值（如 created_at）带回来
     *
     * 异常路径：LLM 抛出或解析失败 → catch 后用 fallback 4 段示例 → 整体仍 200
     *
     * @param title      主题名（用户填的）
     * @param description 主题描述
     * @param strategy    "llm_auto" 或 "user_defined"；V4 暂都走 LLM 路径
     * @return 含数据库字段最终值（id / created_at / status …）的 Topic
     */
    @Transactional
    public Topic create(String title, String description, String strategy) {
        // ===== 第 1 步：构造 Topic 对象 =====
        Topic t = new Topic();
        // setTitle/setDescription 是 Lombok @Data 生成的 setter
        t.setTitle(title);
        t.setDescription(description);
        // 初始状态：草稿（待 LLM 拆子主题）
        t.setStatus("draft");
        // 策略：llm_auto（自动拆） / user_defined（手动，本期等同）
        t.setSubTopicStrategy(strategy != null ? strategy : "llm_auto");
        // 默认 0 个子主题（拆完后会被覆盖）
        t.setSubTopicCount(0);
        t.setMasterMergeEnabled(true);
        // 抽取 prompt 模板名（EasyGraph 默认 general_zh，留给将来选中文领域模板）
        t.setPromptProfile("general_zh");
        t.setReviewRequired(true);
        // Instant.now() = 此刻（带时区、带纳秒精度；线程安全不可变）
        t.setCreatedAt(Instant.now());
        t.setUpdatedAt(Instant.now());

        // ===== 第 2 步：INSERT topic =====
        // 这一行触发 INSERT INTO topic (...) VALUES (...)
        // 同时因为 @TableId(type=ASSIGN_UUID)，主键会被填到 t.id 上
        topicMapper.insert(t);

        // ===== 第 3 步：如果选 llm_auto，调 LLM 拆子主题 =====
        // String.equals 比 == 更安全（== 判引用，equals 判内容）
        if ("llm_auto".equals(t.getSubTopicStrategy())) {
            // 调用同一个类的方法 → @Transactional 不会重开新事务
            // 走的是"外层方法的事务上下文"
            autoSplitWithLlm(t);
        }

        // ===== 第 4 步：重新 SELECT 一次，把数据库默认值带回来 =====
        // 比如 H2 自动给 created_at 填了 CURRENT_TIMESTAMP；
        // 再 SELECT 一次 t 对象才带"权威"的字段值
        return topicMapper.selectById(t.getId());
    }

    /**
     * 用 LLM 拆子主题（事务里的第二步）。
     *
     * 流程：
     *   - 先试 LLM 调用；如果失败 → catch 用本地 fallback 4 段子主题
     *   - 对每条拆出来的子主题写表
     *   - 最后更新 topic.subTopicCount + status
     *
     * @param t 父 topic 实体（必须有 id）
     */
    @Transactional
    public void autoSplitWithLlm(Topic t) {
        // ===== 调 LLM =====
        List<Map<String, String>> llmResult;
        try {
            // LLM 返回 [{name, description}, ...] 格式
            llmResult = llmClient.splitSubTopics(t.getTitle(), t.getDescription());
        } catch (Exception e) {
            // LLM 失败（网络/限流/JSON 解析）→ 写 WARN 日志，继续用本地 fallback
            log.warn("[TopicService] LLM 调用异常，走 fallback: {}", e.getMessage());
            llmResult = llmClient.fallbackSubTopics(t.getTitle());
        }

        // ===== 把每条子主题写表 =====
        // 注意这里把 list 当作"对每个"处理（for-each）
        for (int i = 0; i < llmResult.size(); i++) {
            // 索引 i 用来命名 g0X_（1-based）
            Map<String, String> seg = llmResult.get(i);
            // Map.get(key) 取值；trim() 去首尾空白
            // 注意 LLM 返回的 name 可能缺 / 空 / null，所以要做兜底
            String nm = trim(seg.get("name"));
            String desc = trim(seg.get("description"));
            // 空字符串兜底为"子主题N"
            if (nm.isEmpty()) nm = "子主题" + (i + 1);

            // 构造 SubTopic
            SubTopic st = new SubTopic();
            st.setTopicId(t.getId());                          // 父主题 id
            st.setName(nm);                                    // LLM 拆出来的名
            st.setDescription(desc);                           // LLM 拆出来的描述
            st.setOrderIdx(i);                                 // 0-based 顺序
            // g01_<id> / g02_<id> 这种约定：Neo4j label + LightRAG workspace
            // (i+1) 跳过 0，从 1 开始（让 g00 这个保留位留给 master）
            st.setLightragInstanceId("g0" + (i + 1) + "_" + t.getId());
            st.setNeo4jLabel("g0" + (i + 1) + "_" + t.getId());
            st.setStatus("pending");                            // 等用户起容器
            st.setUpdatedAt(Instant.now());
            // INSERT INTO sub_topic(...) VALUES (...)
            subTopicMapper.insert(st);
        }

        // ===== 更新父 topic 状态 =====
        // 子主题数量写入（前端卡片展示用）
        t.setSubTopicCount(llmResult.size());
        t.setStatus("ready");
        t.setUpdatedAt(Instant.now());
        // UPDATE topic SET status='ready', sub_topic_count=N WHERE id=?
        topicMapper.updateById(t);
    }

    /**
     * 列全部"未软删"主题，按 createdAt 倒序。
     *
     * 注意：这个方法没有 @Transactional —— 因为它只读不写。
     * Spring 知道只读查询可以走"只读事务"或不开事务，性能更好。
     *
     * @return List<Topic>，空时返空列表（不返 null）
     */
    public List<Topic> listAll() {
        // selectList(null) = 不带 WHERE 的全表查
        // MyBatis-Plus 内部生成 SELECT * FROM topic
        List<Topic> all = topicMapper.selectList(null);

        // 用 Stream API 排序后转回 List
        // Comparator.comparing(field) 按某字段排；reversed() 倒序
        // nullsLast 让 null 排最后（容错）
        return all.stream()
                .sorted(Comparator.comparing(Topic::getCreatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                .toList();
    }

    /**
     * 单条查，找不到返 null。
     * @param id 主题 id
     * @return Topic 或 null
     */
    public Topic findById(String id) {
        // 内部 = SELECT * FROM topic WHERE id = ?
        return topicMapper.selectById(id);
    }

    /**
     * 查某 topic 的所有子主题，按 order_idx ASC。
     * @param topicId 父主题 id
     * @return List<SubTopic>
     */
    public List<SubTopic> findSubTopicsByTopicId(String topicId) {
        // 这个方法的 SQL 在 SubTopicMapper.xml 里（自动生成做不到"按 order_idx 排"）
        return subTopicMapper.selectByTopicId(topicId);
    }

    /**
     * 软删除：把 status 改为 'deleted'，deleted_at 写当前时间。
     * 数据其实还在表里，将来想做"回收站 / 恢复"还能读回来。
     *
     * EasyGraph 没用 MyBatis-Plus 的 @TableLogic 插件（那个会自动过滤），用"显式 status"模式更透明。
     *
     * @param id 主题 id
     * @return true=删成功；false=找不到该 id
     */
    @Transactional
    public boolean softDelete(String id) {
        // 先查一遍：判断存不存在
        Topic t = topicMapper.selectById(id);
        if (t == null) return false;

        // 构造一个"只含要更新字段"的 Topic 对象
        // 这是 MyBatis-Plus 的 partial update 模式：null 字段不动，只 update set 的字段
        Topic upd = new Topic();
        upd.setId(id);                              // 必带 id 当 WHERE
        upd.setStatus("deleted");
        upd.setUpdatedAt(Instant.now());
        upd.setDeletedAt(Instant.now());
        // UPDATE topic SET status=?, updated_at=?, deleted_at=? WHERE id=?
        topicMapper.updateById(upd);
        return true;
    }

    /**
     * 工具方法：null-safe trim。
     * static 表示不依赖 this（实例状态），可单独存在。
     * private 表示只在这个类内部用。
     *
     * 为什么写 private static trim 而不是 String.trim()？
     *   - LLM 返回的字段可能 null（map.get(key) 当 key 不存在时返回 null）
     *   - null.trim() 会抛 NullPointerException
     *   - 这里统一兜底：null → ""，再去空白
     */
    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
