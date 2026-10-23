// 声明本类所属的包路径（topic 子包，负责主题/子主题业务）
package com.lightrag.easygraph.service.topic;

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
import com.lightrag.easygraph.client.LlmClient;
// SubTopic —— 子主题实体
import com.lightrag.easygraph.domain.SubTopic;
// TopicFile —— 文档台账实体（启动回填孤儿文档时读它的 subTopicId）
import com.lightrag.easygraph.domain.TopicFile;
// Topic —— 主题实体
import com.lightrag.easygraph.domain.Topic;
// SubTopicMapper —— MyBatis-Plus 的子主题 DAO
import com.lightrag.easygraph.repository.mapper.SubTopicMapper;
// TopicMapper —— MyBatis-Plus 的主题 DAO
import com.lightrag.easygraph.repository.mapper.TopicMapper;
// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Service —— 标记本类是 @Service（业务层），启动时自动实例化放进 IOC 容器
import org.springframework.stereotype.Service;
// EventListener —— 声明事件监听方法（启动回填用 ApplicationReadyEvent）
import org.springframework.context.event.EventListener;
// ApplicationReadyEvent —— Spring 上下文就绪事件（此时 Flyway 已跑完、数据源已可用）
import org.springframework.boot.context.event.ApplicationReadyEvent;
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
// @Service：注册为 Spring 单例 Bean，供 Controller 依赖注入
@Service
// 声明公共类 TopicService
public class TopicService {
// 类体开始的花括号

    // SLF4J logger：用类名作为 logger 名是惯例（方便定位）
    // 创建本类专属 Logger（static final：类级别唯一）
    private static final Logger log = LoggerFactory.getLogger(TopicService.class);
    // 日志字段声明结束

    // 3 个依赖。注意：都是 final，不能再赋值。
    // 依赖：主题表的 mapper（自动注入）
    private final TopicMapper topicMapper;
    // 字段声明结束
    // 依赖：子主题表的 mapper
    private final SubTopicMapper subTopicMapper;
    // 字段声明结束
    // 依赖：LLM 客户端（langchain4j 包装）
    private final LlmClient llmClient;
    // 字段声明结束
    // 文档台账 mapper：仅用于"减少子主题时判断该子主题下有没有文档"（保护数据不被误删）
    // 依赖：topic_file 表 mapper（判断子主题是否有挂载文档）
    private final com.lightrag.easygraph.repository.mapper.TopicFileMapper subTopicFileMapper;
    // 字段声明结束
    // Neo4j 客户端：仅用于给孤儿文档补打 sub_ label（历史回填），失败不影响主流程
    // 依赖：Neo4j Bolt 客户端（补打 sub_ label）
    private final com.lightrag.easygraph.client.Neo4jClient neo4jClient;
    // 字段声明结束
    // lightrag.base-label：Neo4j 节点的主 label（与 IngestService 打 label 用同一个值）
    // 字段：Neo4j 主 label，final 由构造器赋值
    private final String baseLabel;
    // 字段声明结束

    /**
     * 构造器注入。Spring 启动时，会自动：
     *   1. 找 TopicMapper 类型 → 用 MyBatis-Plus 生成的实现类 new 一个
     *   2. 找 SubTopicMapper → 同上
     *   3. 找 LlmClient → @Component 标过的客户端类
     *   4. 调用本构造器把三者都传进来
     */
    // 公共构造器：Spring 按参数类型自动注入全部依赖
    public TopicService(TopicMapper topicMapper,
    // 参数列表换行续写开始
    // 参数 1：主题 mapper
                        SubTopicMapper subTopicMapper,
    // 参数 2：子主题 mapper
    // 参数 3：LLM 客户端
                        LlmClient llmClient,
    // 参数 3 参数行结束
    // 参数 4：topic_file mapper
                        com.lightrag.easygraph.repository.mapper.TopicFileMapper subTopicFileMapper,
    // 参数 4 参数行结束
    // 参数 5：Neo4j 客户端
                        com.lightrag.easygraph.client.Neo4jClient neo4jClient,
    // 参数 5 参数行结束
    // 参数 6：从配置读 baseLabel，缺省 all_topics
                        @org.springframework.beans.factory.annotation.Value("${lightrag.base-label:all_topics}") String baseLabel) {
    // 参数列表结束，方法体开始
        // this.xxx = xxx 是 Java 构造器赋值语法；
        // 上面 final 字段必须在构造器内被赋值一次（否则编译错误）
        // 保存主题 mapper 引用
        this.topicMapper = topicMapper;
        // 赋值语句结束
        // 保存子主题 mapper 引用
        this.subTopicMapper = subTopicMapper;
        // 赋值语句结束
        // 保存 LLM 客户端引用
        this.llmClient = llmClient;
        // 赋值语句结束
        // 保存 topic_file mapper 引用
        this.subTopicFileMapper = subTopicFileMapper;
        // 赋值语句结束
        // 保存 Neo4j 客户端引用
        this.neo4jClient = neo4jClient;
        // 赋值语句结束
        // 保存 baseLabel 配置
        this.baseLabel = baseLabel;
        // 赋值语句结束
    }
    // 构造器声明结束

    // ========================================================================
    // 系统兜底子主题「其他」—— 全类共用的常量与工具
    // ========================================================================

    /**
     * 系统兜底子主题的固定名字。
     *
     * 用户需求："每个主题创建时，必须有个其他的子主题（不受用户自定义影响）"。
     * 名字固定为「其他」纯粹是为了界面好认，**逻辑上不靠名字识别**——
     * 识别靠 sub_topic.is_system 列（见 ensureSystemSubTopic），
     * 这样即使用户把描述改了、或者 LLM 又拆出一个叫「其他」的普通子主题，也不会混淆。
     */
    // 常量：系统兜底子主题的显示名（public 供前端/Controller 引用）
    public static final String SYSTEM_SUB_TOPIC_NAME = "其他";
    // 常量声明结束

    /** 系统子主题的排序号：固定排在所有 LLM 子主题之后（界面最后一行）。 */
    // 常量：系统子主题固定排在 999（普通子主题不会到这么大）
    private static final int SYSTEM_SUB_TOPIC_ORDER = 999;
    // 常量声明结束

    /**
     * 取某主题的系统子主题（「其他」）；没有则返 null。
     *
     * 判据是 is_system=TRUE 而不是 name='其他'：
     * 用户/LLM 可能已经有一个叫「其他」的普通子主题，光看名字会拿错。
     */
    // 公共方法：查找系统兜底子主题
    public SubTopic findSystemSubTopic(String topicId) {
    // 方法体开始
        // 主题 id 为空无从查起，直接返回 null
        if (topicId == null || topicId.isBlank()) return null;
        // 防御语句结束
        // 遍历该主题全部子主题
        for (SubTopic s : subTopicMapper.selectByTopicId(topicId)) {
        // 循环体开始
            // 按 is_system=TRUE 识别（不靠名字），命中即返回
            if (Boolean.TRUE.equals(s.getIsSystem())) return s;
            // 返回判断语句结束
        // 循环体结束
        }
        // for 循环声明结束
        // 没找到返回 null
        return null;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 取某主题的系统子主题（「其他」），没有则当场建一个。
     *
     * 这是"每个主题必有其他子主题"的**唯一写入口**：
     *   - 建主题时（create → autoSplitWithLlm 收尾）调它；
     *   - 文档上传时前端没传子主题、后端兜底时调它（见 DocController.upload）；
     *   - 启动回填孤儿文档时调它（见 backfillOrphanDocsOnStartup）。
     *
     * 为什么"当场建"而不是让上层各自处理？
     *   三条路径都会需要它，散着写必然出现某条路径漏建 → 那个主题就没有「其他」，
     *   文档又回到"无归属 → 子图里看不见"的老问题。收在一处就不会漏。
     *
     * 并发安全：靠 (topic_id, is_system) 上的应用层判断 + DB 里 topic_id 无唯一约束，
     * 极端并发下可能插出两条。正常调用序列（创建/上传都是单线程串行）不会触发，
     * 重复的「其他」也不会造成数据错误（只是多一个可选项），
     * 所以不上悲观锁——这里的收益不抵它带来的死锁风险。
     */
    // @Transactional：查建两步在事务内，异常自动回滚
    @Transactional
    // 公共方法：确保系统子主题存在（没有则建）
    public SubTopic ensureSystemSubTopic(String topicId) {
    // 方法体开始
        // 先查是否已存在（幂等：重复调用不会插两条）
        SubTopic exist = findSystemSubTopic(topicId);
        // 变量声明结束
        // 已存在直接返回，不再新建
        if (exist != null) return exist;
        // 早退语句结束

        // 新建系统子主题实体
        SubTopic st = new SubTopic();
        // 变量声明结束
        // 关联父主题 id
        st.setTopicId(topicId);
        // 赋值语句结束
        // 设置固定显示名「其他」
        st.setName(SYSTEM_SUB_TOPIC_NAME);
        // 赋值语句结束
        // 设置固定描述文案
        st.setDescription("系统兜底子主题：用户未指定子主题、或 AI 无法判定归属的文档统一归到这里");
        // 赋值语句结束
        // 系统子主题的徽标写死为「兜」：它不是 LLM 拆出来的，没有"内容核心字"可挑，
        // 但也不能空着——空徽标会让卡片右上角少一块，和其他卡不齐。
        // 设置固定徽标「兜」
        st.setIcon("兜");
        // 赋值语句结束
        // 排序号固定 999（排在所有普通子主题之后）
        st.setOrderIdx(SYSTEM_SUB_TOPIC_ORDER);
        // 赋值语句结束
        // g099_ 前缀：与 LLM 子主题的 g01..g12 不冲突，界面上也不需要显示
        // 设置 LightRAG 逻辑实例标识（g099_ 前缀避免与普通子主题冲突）
        st.setLightragInstanceId("g099_" + topicId);
        // 赋值语句结束
        // 设置对应 Neo4j 逻辑 label 标识（同上 g099_ 前缀）
        st.setNeo4jLabel("g099_" + topicId);
        // 赋值语句结束
        // 状态置 pending（待抽取/激活）
        st.setStatus("pending");
        // 赋值语句结束
        // 标记为系统子主题（识别依据，不是名字）
        st.setIsSystem(Boolean.TRUE);
        // 赋值语句结束
        // 记录更新时间
        st.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // 执行 INSERT INTO sub_topic
        subTopicMapper.insert(st);
        // 插入语句结束

        // 同步父主题的子主题数量（首页卡片 / 主题页头部都展示这个数字）
        // 新建仅含更新字段的 Topic 实体
        Topic upd = new Topic();
        // 变量声明结束
        // 设置主键定位行
        upd.setId(topicId);
        // 赋值语句结束
        // 以数据库实际子主题数为准回填计数
        upd.setSubTopicCount(subTopicMapper.selectByTopicId(topicId).size());
        // 赋值语句结束
        // 刷新更新时间
        upd.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // 执行按主键更新
        topicMapper.updateById(upd);
        // 更新语句结束

        // 打日志记录补建结果
        log.info("[TopicService] 主题 {} 补建系统子主题「{}」（id={}）", topicId, SYSTEM_SUB_TOPIC_NAME, st.getId());
        // 日志语句结束
        // 返回新建的系统子主题
        return st;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 启动时回填历史孤儿文档：把 sub_topic_id IS NULL 的 topic_file 挂到该主题的「其他」上。
     *
     * 为什么需要（用户需求："文档管理里面，所有记录必须有子主题，而不能是主题总图"）：
     *   壳在抽取完成后按 `sub_<subTopicId>` 额外 label 打标。子主题为空 → 不打 sub_ label
     *   → 这篇文档的实体只在 `topic_<id>` 大图上，在任何子图视图里都查不到。
     *   Flyway V11 已经给存量主题补了「其他」子主题，本方法负责把无归属的文档归位。
     *
     * 为什么放启动时而不是迁移 SQL 里：
     *   ① topic_file.sub_topic_id 要写的是 sub_topic.id（'st_' + 32 hex），
     *      这套主键规则在 Java 侧（ASSIGN_UUID / 显式生成），SQL 里手拼会分裂成两套；
     *   ② 光改 MySQL 不够，Neo4j 里的节点也要补打 sub_ label，前端图谱才是通的。
     *
     * 失败不阻断启动：Neo4j 不可达时只补台账，台账正确后用户随时可手工改归属触发重打。
     */
    // @EventListener：应用就绪（Flyway 完成、数据源可用）后自动执行一次
    @EventListener(ApplicationReadyEvent.class)
    // 公共方法：启动回填孤儿文档
    public void backfillOrphanDocsOnStartup() {
    // 方法体开始
        // try 块：回填失败不阻断服务启动
        try {
        // try 体开始
            // 拉全部文档台账（上限 5000 条）
            List<TopicFile> all = subTopicFileMapper.selectAll(5000);
            // 变量声明结束
            // 空数据直接返回
            if (all == null || all.isEmpty()) return;
            // 早退语句结束

            // 按主题分组，只处理有孤儿文档的主题
            // 新建有序 Map 统计各主题孤儿文档数
            Map<String, Integer> orphanCountByTopic = new java.util.LinkedHashMap<>();
            // 变量声明结束
            // 第一遍扫描：找出有孤儿文档的主题
            for (TopicFile f : all) {
            // 循环体开始
                // 已有子主题的不是孤儿，跳过
                if (f.getSubTopicId() != null && !f.getSubTopicId().isBlank()) continue;
                // 跳过语句结束
                // 已软删的文档不参与回填
                if (f.getDeletedAt() != null) continue;
                // 跳过语句结束
                // 对应主题孤儿计数 +1（不存在则初始化为 1）
                orphanCountByTopic.merge(f.getTopicId(), 1, Integer::sum);
                // 合并计数语句结束
            // 循环体结束
            }
            // for 循环声明结束
            // 没有任何孤儿文档则无事可做
            if (orphanCountByTopic.isEmpty()) return;
            // 早退语句结束

            // 回填总数计数器
            int total = 0;
            // 变量声明结束
            // 遍历有孤儿文档的主题逐个处理
            for (Map.Entry<String, Integer> e : orphanCountByTopic.entrySet()) {
            // 循环体开始
                // 取主题 id
                String topicId = e.getKey();
                // 变量声明结束
                // 主题 id 异常则跳过（防御）
                if (topicId == null) continue;
                // 跳过语句结束
                // 确保该主题有「其他」子主题（没有则建）
                SubTopic other = ensureSystemSubTopic(topicId);
                // 变量声明结束
                // 建失败（理论上不会）则跳过该主题
                if (other == null) continue;
                // 跳过语句结束

                // 第二遍扫描：把该主题的孤儿文档归到「其他」
                for (TopicFile f : all) {
                // 内层循环体开始
                    // 只处理当前主题的文档
                    if (!topicId.equals(f.getTopicId())) continue;
                    // 跳过语句结束
                    // 已有子主题的跳过
                    if (f.getSubTopicId() != null && !f.getSubTopicId().isBlank()) continue;
                    // 跳过语句结束
                    // 已软删的跳过
                    if (f.getDeletedAt() != null) continue;
                    // 跳过语句结束

                    // 新建仅含更新字段的实体
                    TopicFile upd = new TopicFile();
                    // 变量声明结束
                    // 设置主键定位行
                    upd.setId(f.getId());
                    // 赋值语句结束
                    // 挂到「其他」子主题上
                    upd.setSubTopicId(other.getId());
                    // 赋值语句结束
                    // 刷新更新时间
                    upd.setUpdatedAt(Instant.now());
                    // 赋值语句结束
                    // 执行按主键更新
                    subTopicFileMapper.updateById(upd);
                    // 更新语句结束

                    // 同步补打 Neo4j sub_ label（图视图的数据源）
                    // 定位 docId：优先用台账里回填过的 docId
                    String docId = (f.getDocId() != null && !f.getDocId().isBlank())
                    // 三目条件换行续写
                            ? f.getDocId()
                            // 真分支：直接用 docId
                            : (f.getShareKey() != null && !f.getShareKey().isBlank() ? "doc-" + f.getShareKey() : null);
                            // 假分支：用 share_key 拼 doc- 前缀，都没有则 null
                    // docId 定位语句结束
                    // 有 docId 才能补打 label
                    if (docId != null) {
                    // if 体开始
                        // try 块：补 label 失败不影响回填主流程
                        try {
                        // try 体开始
                            // 给该文档的 Neo4j 节点补打 topic_/sub_ label
                            neo4jClient.tagDocumentToTopic(baseLabel, docId, topicId, other.getId());
                        // try 体结束
                        } catch (Exception ex) {
                        // catch 体开始：补 label 异常
                            // 打警告日志，台账已正确，用户可后续手工触发
                            log.warn("[TopicService] 补打 sub_ label 失败 docId={}: {}", docId, ex.getMessage());
                        // catch 体结束
                        }
                        // try-catch 语句结束
                    }
                    // if 语句结束
                    // 回填总数 +1
                    total++;
                    // 计数语句结束
                // 内层循环体结束
                }
                // 内层 for 循环声明结束
            // 循环体结束
            }
            // for 循环声明结束
            // 打日志汇总回填结果
            log.info("[TopicService] 启动回填：{} 篇历史无子主题文档已归入「{}」", total, SYSTEM_SUB_TOPIC_NAME);
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：整段回填异常
            // 打警告日志：回填失败不影响服务启动
            log.warn("[TopicService] 启动回填孤儿文档失败（不影响服务启动）：{}", e.getMessage());
        // catch 体结束
        }
        // try-catch 语句结束
    }
    // 方法体结束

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
     * @param strategy    "llm_auto" 或 "user_defined"；暂都走 LLM 路径
     * @return 含数据库字段最终值（id / created_at / status …）的 Topic
     */
    // @Transactional：插主题/插子主题/更新计数要么全成功要么全回滚
    @Transactional
    // 公共方法：创建主题
    public Topic create(String title, String description, String strategy) {
    // 方法体开始
        // ===== 第 1 步：构造 Topic 对象 =====
        // 新建主题实体
        Topic t = new Topic();
        // 变量声明结束
        // setTitle/setDescription 是 Lombok @Data 生成的 setter
        // 设置主题名
        t.setTitle(title);
        // 赋值语句结束
        // 设置主题描述
        t.setDescription(description);
        // 赋值语句结束
        // 初始状态：草稿（待 LLM 拆子主题）
        // 设置初始状态 draft
        t.setStatus("draft");
        // 赋值语句结束
        // 策略：llm_auto（自动拆） / user_defined（手动，本期等同）
        // 策略为空时默认 llm_auto
        t.setSubTopicStrategy(strategy != null ? strategy : "llm_auto");
        // 赋值语句结束
        // 默认 0 个子主题（拆完后会被覆盖）
        // 子主题计数先置 0
        t.setSubTopicCount(0);
        // 赋值语句结束
        // 开启主图合并开关（默认 true）
        t.setMasterMergeEnabled(true);
        // 赋值语句结束
        // 抽取 prompt 模板名（EasyGraph 默认 general_zh，留给将来选中文领域模板）
        // 设置默认提示词模板名
        t.setPromptProfile("general_zh");
        // 赋值语句结束
        // 默认需要人工复核
        t.setReviewRequired(true);
        // 赋值语句结束
        // Instant.now() = 此刻（带时区、带纳秒精度；线程安全不可变）
        // 记录创建时间
        t.setCreatedAt(Instant.now());
        // 赋值语句结束
        // 记录更新时间
        t.setUpdatedAt(Instant.now());
        // 赋值语句结束

        // ===== 第 2 步：INSERT topic =====
        // 这一行触发 INSERT INTO topic (...) VALUES (...)
        // 同时因为 @TableId(type=ASSIGN_UUID)，主键会被填到 t.id 上
        // 执行插入，主键自动回填到 t.id
        topicMapper.insert(t);
        // 插入语句结束

        // ===== 第 3 步：如果选 llm_auto，调 LLM 拆子主题 =====
        // String.equals 比 == 更安全（== 判引用，equals 判内容）
        // 策略为 llm_auto 时走 LLM 自动拆分
        if ("llm_auto".equals(t.getSubTopicStrategy())) {
        // if 体开始
            // 调用同一个类的方法 → @Transactional 不会重开新事务
            // 走的是"外层方法的事务上下文"
            // 调 LLM 拆子主题并落库（同事务）
            autoSplitWithLlm(t);
            // 调用语句结束
        // if 体结束
        } else {
        // else 体开始：user_defined 手动路径
            // user_defined：先只建「其他」，等用户后续在主题页手动加子主题。
            // 依然要建「其他」——它是"文档必须有子主题"的兜底，缺了上传就无处可归。
            // 确保系统兜底子主题存在
            ensureSystemSubTopic(t.getId());
            // 调用语句结束
            // 状态直接置 ready（无需等待 LLM）
            t.setStatus("ready");
            // 赋值语句结束
            // 刷新更新时间
            t.setUpdatedAt(Instant.now());
            // 赋值语句结束
            // 执行按主键更新
            topicMapper.updateById(t);
            // 更新语句结束
        }
        // if-else 语句结束

        // ===== 第 4 步：重新 SELECT 一次，把数据库默认值带回来 =====
        // 比如 H2 自动给 created_at 填了 CURRENT_TIMESTAMP；
        // 再 SELECT 一次 t 对象才带"权威"的字段值
        // 返回按主键重查的权威实体
        return topicMapper.selectById(t.getId());
    // 返回语句结束
    }
    // 方法体结束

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
    // @Transactional：批量插子主题在事务内
    @Transactional
    // 公共方法：LLM 自动拆子主题
    public void autoSplitWithLlm(Topic t) {
    // 方法体开始
        // ===== 调 LLM =====
        // 声明 LLM 结果变量（子主题列表 + 主题徽标，一次调用产出两者）
        LlmClient.SplitResult split;
        // 变量声明结束
        // try 块：LLM 调用失败走 fallback
        try {
        // try 体开始
            // LLM 返回 {topicIcon, subs:[{name, description, icon}, ...]} 格式
            // 调 LLM 拆分（传主题名 + 描述）
            split = llmClient.splitSubTopicsFull(t.getTitle(), t.getDescription());
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：LLM 异常
            // LLM 失败（网络/限流/JSON 解析）→ 写 WARN 日志，继续用本地 fallback
            // 打警告日志
            log.warn("[TopicService] LLM 调用异常，走 fallback: {}", e.getMessage());
            // 日志语句结束
            // 用本地兜底的 4 段子主题（主题徽标为空，后面按标题首字兜底）
            split = new LlmClient.SplitResult(llmClient.fallbackSubTopics(t.getTitle()), "");
            // 赋值语句结束
        }
        // try-catch 语句结束
        // 取子主题列表
        List<Map<String, String>> llmResult = split.subs();
        // 变量声明结束

        // ===== 主题徽标落库 =====
        // 首页主题卡右上角的字：LLM 按主题名挑的最有代表性的字（如"高中物理"→"物"）。
        // normalizeIcon 归一：LLM 没给/脏值时兜底成主题名首字，保证卡片永远有字。
        // 存进 topic.icon，list 接口原样返回，前端直接渲染。
        t.setIcon(LlmClient.normalizeIcon(split.topicIcon(), t.getTitle()));
        // 赋值语句结束

        // ===== 把每条子主题写表 =====
        // 注意这里把 list 当作"对每个"处理（for-each）
        // 已成功插入计数器（兼做编号）
        int created = 0;
        // 变量声明结束
        // 按索引遍历 LLM 结果（i 用于兜底命名）
        for (int i = 0; i < llmResult.size(); i++) {
        // 循环体开始
            // 索引 i 用来命名 g0X_（1-based）
            // 取第 i 条子主题建议
            Map<String, String> seg = llmResult.get(i);
            // 变量声明结束
            // Map.get(key) 取值；trim() 去首尾空白
            // 注意 LLM 返回的 name 可能缺 / 空 / null，所以要做兜底
            // 取名字并 null-safe trim
            String nm = trim(seg.get("name"));
            // 变量声明结束
            // 取描述并 null-safe trim
            String desc = trim(seg.get("description"));
            // 变量声明结束
            // 空字符串兜底为"子主题N"
            // 名字为空则用"子主题N"占位（1-based）
            if (nm.isEmpty()) nm = "子主题" + (i + 1);
            // 兜底语句结束
            // 徽标：优先用 LLM 按子主题内容给的字，缺失/脏值时由 normalizeIcon 落到名字首字。
            // 这一步就是用户要的"在主题创建环节搞好"——LLM 定字 → 落库 → 各页面直接读。
            // 归一化徽标（LLM 给的优先，缺失落到名字首字）
            String icon = LlmClient.normalizeIcon(seg.get("icon"), nm);
            // 变量声明结束

            // LLM 很可能顺手拆出一个「其他」「杂项」「未分类」。
            // 「其他」是系统兜底子主题的专属名字（见 ensureSystemSubTopic），
            // 这里直接跳过：留着会出现两个「其他」，用户分不清哪个是兜底桶，
            // 而兜底桶必须是 is_system=TRUE 的那一个。
            // 与系统兜底子主题同名则跳过（避免双「其他」）
            if (SYSTEM_SUB_TOPIC_NAME.equals(nm)) {
            // if 体开始
                // 打日志说明跳过原因
                log.info("[TopicService] LLM 拆出的「{}」与系统兜底子主题同名，跳过", nm);
                // 日志语句结束
                // 跳过本条
                continue;
            // continue 语句结束
            }
            // if 语句结束

            // 构造 SubTopic
            // 新建子主题实体
            SubTopic st = new SubTopic();
            // 变量声明结束
            // 父主题 id 赋值（子主题挂在哪个主题下）
            st.setTopicId(t.getId());
            // 赋值语句结束
            // 名字来自 LLM 拆分结果
            st.setName(nm);
            // 赋值语句结束
            // 描述来自 LLM 拆分结果
            st.setDescription(desc);
            // 赋值语句结束
            // 徽标显示在卡片右上角
            st.setIcon(icon);
            // 赋值语句结束
            // 0-based 顺序（跳过的条目不占号）
            st.setOrderIdx(created);
            // 赋值语句结束
            // g01_<id> / g02_<id> 这种约定：Neo4j label + LightRAG workspace
            // (created+1) 从 1 开始（让 g00 这个保留位留给 master）
            // 设置 LightRAG 逻辑实例标识（g01/g02... 前缀，g00 留给 master）
            st.setLightragInstanceId("g0" + (created + 1) + "_" + t.getId());
            // 赋值语句结束
            // 设置对应 Neo4j 逻辑 label 标识（同上）
            st.setNeo4jLabel("g0" + (created + 1) + "_" + t.getId());
            // 赋值语句结束
            // 状态置 pending（待抽取/激活）
            st.setStatus("pending");
            // 赋值语句结束
            // 标记为普通子主题（非系统兜底）
            st.setIsSystem(Boolean.FALSE);
            // 赋值语句结束
            // 记录更新时间
            st.setUpdatedAt(Instant.now());
            // 赋值语句结束
            // INSERT INTO sub_topic(...) VALUES (...)
            // 执行插入
            subTopicMapper.insert(st);
            // 插入语句结束
            // 已建数量 +1（下一个 orderIdx）
            created++;
            // 计数语句结束
        // 循环体结束
        }
        // for 循环声明结束

        // ===== 补建系统兜底子主题「其他」=====
        // 用户需求："每个主题创建时，必须有个其他的子主题（不受用户自定义影响）"。
        // 放在这里（而不是 create 里）是为了让 llm_auto / user_defined 两条策略都有；
        // ensureSystemSubTopic 内部先查后建，重复调用不会插两条。
        // 幂等补建系统兜底子主题
        ensureSystemSubTopic(t.getId());
        // 调用语句结束

        // ===== 更新父 topic 状态 =====
        // 子主题数量以数据库为准（含刚建的「其他」），前端卡片展示用
        // 按数据库实际数量回填子主题计数
        t.setSubTopicCount(subTopicMapper.selectByTopicId(t.getId()).size());
        // 赋值语句结束
        // 状态置 ready（拆分完成）
        t.setStatus("ready");
        // 赋值语句结束
        // 刷新更新时间
        t.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // UPDATE topic SET status='ready', sub_topic_count=N WHERE id=?
        // 执行按主键更新
        topicMapper.updateById(t);
        // 更新语句结束
    }
    // 方法体结束

    /**
     * 列全部"未软删"主题，按 createdAt 倒序。
     *
     * 注意：这个方法没有 @Transactional —— 因为它只读不写。
     * Spring 知道只读查询可以走"只读事务"或不开事务，性能更好。
     *
     * @return List<Topic>，空时返空列表（不返 null）
     */
    // 公共方法：列出全部主题（按 createdAt 倒序）
    public List<Topic> listAll() {
    // 方法体开始
        // selectList(null) = 不带 WHERE 的全表查
        // MyBatis-Plus 内部生成 SELECT * FROM topic
        // 全表查询
        List<Topic> all = topicMapper.selectList(null);
        // 变量声明结束

        // 用 Stream API 排序后转回 List
        // Comparator.comparing(field) 按某字段排；reversed() 倒序
        // nullsLast 让 null 排最后（容错）
        // Stream 排序：createdAt 倒序，null 排最后，再收集为 List
        return all.stream()
        // return 语句换行续写
                .sorted(Comparator.comparing(Topic::getCreatedAt,
                // sorted 参数换行续写
                        Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                        // nullsLast 容错 + reversed 倒序
                .toList();
                // 终端操作收集为不可变 List
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 单条查，找不到返 null。
     * @param id 主题 id
     * @return Topic 或 null
     */
    // 公共方法：按 id 单条查主题
    public Topic findById(String id) {
    // 方法体开始
        // 内部 = SELECT * FROM topic WHERE id = ?
        // 直接委托 mapper 按主键查
        return topicMapper.selectById(id);
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 更新主题（用户改 title/description 用）。
     * 仅修改传入的字段；updated_at 由 service 强制刷新。
     */
    // 公共方法：更新主题
    public void update(Topic t) {
    // 方法体开始
        // 服务端强制刷新更新时间（不信任前端传入）
        t.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // 执行按主键更新（null 字段不动）
        topicMapper.updateById(t);
        // 更新语句结束
    }
    // 方法体结束

    /**
     * 按 id 查 sub_topic；找不到返 null。
     */
    // 公共方法：按 id 单条查子主题
    public SubTopic findSubTopicById(String subId) {
    // 方法体开始
        // 直接委托 mapper 按主键查
        return subTopicMapper.selectById(subId);
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 更新子主题（用户改 name / description 用）。
     */
    // 公共方法：更新子主题
    public void updateSubTopic(SubTopic st) {
    // 方法体开始
        // 服务端强制刷新更新时间
        st.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // 执行按主键更新（null 字段不动）
        subTopicMapper.updateById(st);
        // 更新语句结束
    }
    // 方法体结束

    /**
     * 查某 topic 的所有子主题，按 order_idx ASC。
     * @param topicId 父主题 id
     * @return List<SubTopic>
     */
    // 公共方法：按主题查全部子主题
    public List<SubTopic> findSubTopicsByTopicId(String topicId) {
    // 方法体开始
        // 这个方法的 SQL 在 SubTopicMapper.xml 里（自动生成做不到"按 order_idx 排"）
        // 委托自定义 SQL 查询（按 order_idx 升序）
        return subTopicMapper.selectByTopicId(topicId);
    // 返回语句结束
    }
    // 方法体结束

    // ========================================================================
    // 子主题的"增量维护"（用户需求：可新增子图、可调整子图数量）
    // ========================================================================

    /**
     * 给已存在的主题"追加"一个子主题。
     *
     * 与 autoSplitWithLlm 的区别：
     *   - autoSplitWithLlm 是创建主题时**批量**插入（order_idx 从 0 连续编号）
     *   - 本方法是用户后期在主题页手动点"新增子图"时**单条**追加，
     *     order_idx 取当前最大值 + 1，保证排序稳定、不覆盖已有子主题
     *
     * 命名约定延续 autoSplitWithLlm：`g0{orderIdx+1}_{topicId}`。
     * 这个 id 目前只是壳层用于"图分组"的逻辑标识（实际按 Neo4j 额外 label
     * `sub_<subTopicId>` 切片），保持与历史数据一致即可。
     *
     * @param topicId     父主题 id
     * @param name        子主题中文名（必填，前端保证非空）
     * @param description 子主题描述（可空）
     * @return 新建的 SubTopic；主题不存在时返回 null
     */
    // 公共方法：追加子主题（重载，不带徽标参数）
    public SubTopic addSubTopic(String topicId, String name, String description) {
    // 方法体开始
        // 委托给完整版本（icon 传 null）
        return addSubTopic(topicId, name, description, null);
    // 返回语句结束
    }
    // 方法体结束

    /**
     * addSubTopic —— 同上，但可显式指定徽标。
     *
     * @param icon 徽标（可空）：LLM 拆出来的建议里带的字，或用户在小程序里自己挑的字。
     *             为空时由 normalizeIcon 落到名字首字，保证卡片右上角永远有字。
     */
    // @Transactional：插入 + 计数更新在事务内
    @Transactional
    // 公共方法：追加子主题（完整版）
    public SubTopic addSubTopic(String topicId, String name, String description, String icon) {
    // 方法体开始
        // 先确认主题存在
        Topic t = topicMapper.selectById(topicId);
        // 变量声明结束
        // 主题不存在返回 null（Controller 转 404）
        if (t == null) return null;
        // 早退语句结束

        // 拉现有子主题列表
        List<SubTopic> existing = subTopicMapper.selectByTopicId(topicId);
        // 变量声明结束
        // 新子主题排在所有普通子主题之后、但要在系统子主题「其他」前面
        // （orderIdx 上限是 999，「其他」固定占着 999）。
        // 取"普通子主题里的最大 orderIdx + 1"，空列表时从 0 开始。
        // 下一个可用 orderIdx 从 0 开始
        int nextIdx = 0;
        // 变量声明结束
        // 扫描普通子主题求最大 orderIdx
        for (SubTopic s : existing) {
        // 循环体开始
            // 「其他」占着 999，别被顶掉
            if (Boolean.TRUE.equals(s.getIsSystem())) continue;
            // 跳过语句结束
            // 发现更大（或相等）的 orderIdx 则推进 nextIdx
            if (s.getOrderIdx() != null && s.getOrderIdx() >= nextIdx) {
            // if 体开始
                // nextIdx = 最大值 + 1
                nextIdx = s.getOrderIdx() + 1;
                // 赋值语句结束
            }
            // if 语句结束
        // 循环体结束
        }
        // for 循环声明结束
        // 极端情况：999 个普通子主题（历史脏数据），新子主题只能挤在「其他」后面
        // nextIdx 越过系统保留位则 clamp 到 999
        if (nextIdx >= SYSTEM_SUB_TOPIC_ORDER) nextIdx = SYSTEM_SUB_TOPIC_ORDER;
        // clamp 语句结束

        // 新建子主题实体
        SubTopic st = new SubTopic();
        // 变量声明结束
        // 关联父主题 id
        st.setTopicId(topicId);
        // 赋值语句结束
        // 名字为空时用"子主题N"占位（1-based 与 orderIdx 对齐）
        st.setName(trim(name).isEmpty() ? ("子主题" + (nextIdx + 1)) : trim(name));
        // 赋值语句结束
        // 设置描述（null-safe trim）
        st.setDescription(trim(description));
        // 赋值语句结束
        // 归一化徽标（icon 为空落到名字首字）
        st.setIcon(LlmClient.normalizeIcon(icon, st.getName()));
        // 赋值语句结束
        // 设置计算好的 orderIdx
        st.setOrderIdx(nextIdx);
        // 赋值语句结束
        // 设置 LightRAG 逻辑实例标识（g0{idx+1}_ 前缀约定）
        st.setLightragInstanceId("g0" + (nextIdx + 1) + "_" + topicId);
        // 赋值语句结束
        // 设置对应 Neo4j 逻辑 label 标识（同上）
        st.setNeo4jLabel("g0" + (nextIdx + 1) + "_" + topicId);
        // 赋值语句结束
        // 状态置 pending
        st.setStatus("pending");
        // 赋值语句结束
        // 普通子主题（非系统）
        st.setIsSystem(Boolean.FALSE);
        // 赋值语句结束
        // 记录更新时间
        st.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // 执行插入
        subTopicMapper.insert(st);
        // 插入语句结束

        // 同步父主题的子主题数量（首页卡片 / 主题页头部都展示这个数字）
        // 新建仅含更新字段的 Topic 实体
        Topic upd = new Topic();
        // 变量声明结束
        // 设置主键定位行
        upd.setId(topicId);
        // 赋值语句结束
        // 计数 = 原数量 + 1
        upd.setSubTopicCount(existing.size() + 1);
        // 赋值语句结束
        // 刷新更新时间
        upd.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // 执行按主键更新
        topicMapper.updateById(upd);
        // 更新语句结束

        // 打日志记录新增结果
        log.info("[TopicService] 主题 {} 新增子主题 {}（orderIdx={}）", topicId, st.getName(), nextIdx);
        // 日志语句结束
        // 返回新建的子主题
        return st;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 把某主题的子主题数量"调整"到目标值（用户需求：可修改子图数量）。
     *
     * 目标值只针对**普通子主题**，系统子主题「其他」不参与计数、也永远不删。
     * 用户在前端看到 N 个可编辑的子图时，指的就是"除「其他」以外的 N 个"，
     * 否则界面上那个带锁标识的「其他」会被算进去，用户调数量时会出现"删了却没变少"的困惑。
     *
     * 其余语义（重要，避免误删数据）：
     *   - 目标 > 现有：让 LLM 再补几条**不与现有重名**的子主题，逐条 addSubTopic
     *   - 目标 < 现有：从**尾部**开始删，且只删"没有任何挂载文档"的普通子主题。
     *     有文档的子主题一律保留（否则文档的 sub_topic_id 会指向不存在的子主题，
     *     图视图切片会查不到，用户也会以为文档丢了）。
     *
     * 所以实际数量可能大于目标值（被保留的"有文档"子主题会占位），
     * 这一点会在响应里带上 `actual_count` 让前端如实展示。
     *
     * @param topicId 主题 id
     * @param target  普通子主题的目标数量（内部 clamp 到 0..12）
     * @return { added:[SubTopic], removed:[String], actual:当前真实数量 }；主题不存在返 null
     */
    // @Transactional：增删子主题与计数更新在事务内
    @Transactional
    // 公共方法：调整普通子主题数量到目标值
    public Map<String, Object> adjustSubTopicCount(String topicId, int target) {
    // 方法体开始
        // 主题不存在直接返回 null，Controller 转 404
        // 先查主题
        Topic t = topicMapper.selectById(topicId);
        // 变量声明结束
        // 不存在返回 null
        if (t == null) return null;
        // 早退语句结束

        // goal 是"普通子主题"的目标数量；「其他」额外占 1，所以允许 0
        // 目标值 clamp 到 0..12（防越界）
        int goal = Math.max(0, Math.min(target, 12));
        // 变量声明结束
        // 拉现有子主题列表
        List<SubTopic> existing = subTopicMapper.selectByTopicId(topicId);
        // 变量声明结束
        // 计数只算非系统子主题
        // Stream 过滤：只保留非系统子主题
        List<SubTopic> normal = existing.stream()
        // 变量声明换行续写
                .filter(s -> !Boolean.TRUE.equals(s.getIsSystem()))
                // filter：排除系统子主题
                .toList();
                // 收集为 List
        // 变量声明结束

        // 待新增结果列表
        List<SubTopic> added = new java.util.ArrayList<>();
        // 变量声明结束
        // 被删除子主题名列表
        List<String> removed = new java.util.ArrayList<>();
        // 变量声明结束

        // ---- 情况 A：要增加 ----
        // 目标大于现有 → 走新增分支
        if (goal > normal.size()) {
        // if 体开始
            // 计算缺口数
            int need = goal - normal.size();
            // 变量声明结束
            // 用 LLM 基于"已有的子主题名"补齐缺口；失败则用通用占位名
            // 请求 LLM 给补充建议
            List<Map<String, String>> suggestions = suggestMoreSubTopics(t, normal, need);
            // 变量声明结束
            // 遍历建议逐条新增
            for (Map<String, String> s : suggestions) {
            // 循环体开始
                // LLM 可能又给出「其他」——跳过，否则会造出第二个同名兜底桶
                // 与系统兜底子主题同名则跳过
                if (SYSTEM_SUB_TOPIC_NAME.equals(trim(s.get("name")))) continue;
                // 跳过语句结束
                // 调 addSubTopic 落库（内部处理 orderIdx/计数）
                SubTopic st = addSubTopic(topicId, s.get("name"), s.get("description"), s.get("icon"));
                // 变量声明结束
                // 建成功才记入 added
                if (st != null) added.add(st);
                // 判断添加语句结束
                // 够数就停（LLM 可能给多了）
                if (added.size() >= need) break;
                // 跳出判断语句结束
            // 循环体结束
            }
            // for 循环声明结束
        }
        // if 语句结束

        // ---- 情况 B：要减少 ----
        // 目标小于现有 → 走删除分支
        if (goal < normal.size()) {
        // if 体开始
            // 计算需删除数
            int need = normal.size() - goal;
            // 变量声明结束
            // 从尾部往前删（用户通常想砍掉最后几条）
            // 倒序遍历普通子主题
            for (int i = normal.size() - 1; i >= 0 && need > 0; i--) {
            // 循环体开始
                // 取当前子主题
                SubTopic st = normal.get(i);
                // 变量声明结束
                // 系统子主题「其他」永不删除（双保险，理论上已被 normal 过滤掉）
                // 系统子主题跳过
                if (Boolean.TRUE.equals(st.getIsSystem())) continue;
                // 跳过语句结束
                // 有文档挂载 → 跳过（保护数据）
                // 该子主题下还有文档则保留
                if (!subTopicFileMapper.selectByTopicAndSubTopic(topicId, st.getId()).isEmpty()) {
                // if 体开始
                    // 跳过不删
                    continue;
                // continue 语句结束
                }
                // if 语句结束
                // 执行物理删除子主题行
                subTopicMapper.deleteById(st.getId());
                // 删除语句结束
                // 记录被删名字
                removed.add(st.getName());
                // 添加语句结束
                // 待删数 -1
                need--;
                // 计数语句结束
            // 循环体结束
            }
            // for 循环声明结束
        }
        // if 语句结束

        // 事务收尾：以数据库实际行数为准回填计数（含「其他」），
        // partial update 只动 sub_topic_count 与 updated_at 两列
        // 重查以数据库实际为准
        List<SubTopic> after = subTopicMapper.selectByTopicId(topicId);
        // 变量声明结束
        // 新建仅含更新字段的 Topic 实体
        Topic upd = new Topic();
        // 变量声明结束
        // 设置主键定位行
        upd.setId(topicId);
        // 赋值语句结束
        // 回填实际总数（含「其他」）
        upd.setSubTopicCount(after.size());
        // 赋值语句结束
        // 刷新更新时间
        upd.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // 执行按主键更新
        topicMapper.updateById(upd);
        // 更新语句结束

        // 新建有序 Map 作为响应体
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        // 变量声明结束
        // 写入新增的子主题列表
        out.put("added", added);
        // 赋值语句结束
        // 写入被删子主题名列表
        out.put("removed", removed);
        // 赋值语句结束
        // 写入调整后实际总数
        out.put("actual", after.size());
        // 赋值语句结束
        // 打日志汇总调整结果
        log.info("[TopicService] 主题 {} 子主题数量调整：普通子主题目标 {} → 实际 {}（新增 {}，删除 {}，含系统子主题「{}」共 {} 条）",
        // 日志参数换行续写
                topicId, goal, normal.size(), added.size(), removed.size(), SYSTEM_SUB_TOPIC_NAME, after.size());
                // 七个占位参数
        // 日志语句结束
        // 返回响应体
        return out;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 让 LLM 在"已有子主题之外"再补 need 条不重复的子主题。
     *
     * 为什么要把已有名字塞进 prompt？
     *   否则 LLM 会重复生成"背景与起源"这类通用段，导致子图语义重叠。
     *
     * LLM 失败 → 退回本地占位名（"子主题N"），保证接口永远可用。
     */
    // 私有方法：让 LLM 补充不重复的子主题建议
    private List<Map<String, String>> suggestMoreSubTopics(Topic t, List<SubTopic> existing, int need) {
    // 方法体开始
        // StringBuilder 收集已有子主题名
        StringBuilder existNames = new StringBuilder();
        // 变量声明结束
        // 逐条拼 "- 名字\n"
        for (SubTopic s : existing) {
        // 循环体开始
            // 追加一行名字
            existNames.append("- ").append(s.getName()).append('\n');
            // 追加语句结束
        // 循环体结束
        }
        // for 循环声明结束
        // 构造提示词：主题信息 + 已有名单 + 输出格式要求
        String prompt = "你是知识图谱专题设计助手。\n" +
        // prompt 变量声明换行续写
                "主题名：" + t.getTitle() + "\n" +
                // 拼主题名
                "主题描述：" + trim(t.getDescription()) + "\n" +
                // 拼主题描述
                "已有的子主题（不要重复）：\n" + (existNames.length() == 0 ? "（暂无）\n" : existNames.toString()) +
                // 拼已有名单（空时给占位）
                "\n请再补充 " + need + " 个**新的**子主题，要求：\n" +
                // 拼任务说明
                "1) 名称 4-12 个汉字，描述 30-80 字；\n" +
                // 要求 1
                "2) 与已有子主题覆盖范围不重叠；\n" +
                // 要求 2
                "3) icon 填 1 个汉字，取子主题里最有代表性、最核心的那个字，不要用序数；\n" +
                // 要求 3
                "4) 只输出 JSON 数组：[{\"name\":\"...\",\"description\":\"...\",\"icon\":\"...\"}]，不要任何前缀或代码块。";
                // 要求 4（输出格式）
        // prompt 构造语句结束

        // 结果列表先建空（LLM 失败时靠兜底补齐）
        List<Map<String, String>> out = new java.util.ArrayList<>();
        // 变量声明结束
        // try 块：LLM 调用与解析异常兜底
        try {
        // try 体开始
            // 调 LLM 快问快答拿原始文本
            String raw = llmClient.quickChat(prompt);
            // 变量声明结束
            // 按 {...} 块切，再在块内逐字段取：比一条大正则稳
            //（LLM 常在字段间换行/加空格，字段顺序也不保证是 name→description）
            // 编译正则：匹配最内层 {...} 块
            java.util.regex.Matcher blk = java.util.regex.Pattern
            // 变量声明换行续写
                    .compile("\\{[^{}]*\\}")
                    // 正则模式
                    .matcher(raw == null ? "" : raw);
                    // 对原始文本建 Matcher（null 防御）
            // 变量声明结束
            // 逐块提取，直到够数或没有块
            while (blk.find() && out.size() < need) {
            // 循环体开始
                // 取当前 JSON 块文本
                String obj = blk.group();
                // 变量声明结束
                // 提取 name 字段
                String nm = fieldOf(obj, "name");
                // 变量声明结束
                // 没名字的条目没有意义，跳过
                if (nm.isEmpty()) continue;
                // 跳过语句结束
                // 新建有序 Map 承载本条建议
                Map<String, String> e = new java.util.LinkedHashMap<>();
                // 变量声明结束
                // 写入名字
                e.put("name", nm);
                // 赋值语句结束
                // 写入描述
                e.put("description", fieldOf(obj, "description"));
                // 赋值语句结束
                // 写入归一化徽标
                e.put("icon", LlmClient.normalizeIcon(fieldOf(obj, "icon"), nm));
                // 赋值语句结束
                // 加入结果列表
                out.add(e);
                // 添加语句结束
            // 循环体结束
            }
            // while 循环声明结束
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：LLM 异常
            // 打警告日志，靠下方占位名兜底
            log.warn("[TopicService] 补充子主题时 LLM 失败，走占位名: {}", e.getMessage());
        // catch 体结束
        }
        // try-catch 语句结束
        // 兜底：LLM 没返回够就补占位名
        // 占位名编号基数 = 已有子主题数
        int base = existing.size();
        // 变量声明结束
        // 不够就一直补占位
        while (out.size() < need) {
        // 循环体开始
            // 新建有序 Map
            Map<String, String> e = new java.util.LinkedHashMap<>();
            // 变量声明结束
            // 生成占位名"子主题N"
            String nm = "子主题" + (base + out.size() + 1);
            // 变量声明结束
            // 写入占位名
            e.put("name", nm);
            // 赋值语句结束
            // 写入占位描述
            e.put("description", "待补充描述");
            // 赋值语句结束
            // 写入占位徽标（落到名字首字）
            e.put("icon", LlmClient.normalizeIcon("", nm));
            // 赋值语句结束
            // 加入结果列表
            out.add(e);
            // 添加语句结束
        // 循环体结束
        }
        // while 循环声明结束
        // 返回补齐后的建议列表
        return out;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 从一段 JSON 对象文本里取某个字符串字段的值。
     * 没找到 / 值为空都返 ""，由调用方决定兜底。
     */
    // 静态工具方法：从 JSON 对象文本提取字符串字段
    private static String fieldOf(String jsonObj, String field) {
    // 方法体开始
        // 编译正则："字段名": "值"（容忍冒号两侧空白）
        java.util.regex.Matcher m = java.util.regex.Pattern
        // 变量声明换行续写
                .compile("\"" + field + "\"\\s*:\\s*\"([^\"]*)\"")
                // 拼字段名进正则
                .matcher(jsonObj);
                // 对 JSON 文本建 Matcher
        // 变量声明结束
        // 命中返回第一个捕获组（去空白），否则空串
        return m.find() ? m.group(1).trim() : "";
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 软删除：把 status 改为 'deleted'，deleted_at 写当前时间。
     * 数据其实还在表里，将来想做"回收站 / 恢复"还能读回来。
     *
     * EasyGraph 没用 MyBatis-Plus 的 @TableLogic 插件（那个会自动过滤），用"显式 status"模式更透明。
     *
     * @param id 主题 id
     * @return true=删成功；false=找不到该 id
     */
    // @Transactional：软删更新在事务内
    @Transactional
    // 公共方法：软删除主题
    public boolean softDelete(String id) {
    // 方法体开始
        // 先查一遍：判断存不存在
        // 按主键查主题
        Topic t = topicMapper.selectById(id);
        // 变量声明结束
        // 不存在返回 false
        if (t == null) return false;
        // 早退语句结束

        // 构造一个"只含要更新字段"的 Topic 对象
        // 这是 MyBatis-Plus 的 partial update 模式：null 字段不动，只 update set 的字段
        // 新建仅含更新字段的实体
        Topic upd = new Topic();
        // 变量声明结束
        // 必带 id 当 WHERE 条件，否则 MyBatis-Plus 不知道更新哪一行
        upd.setId(id);
        // 赋值语句结束
        // 状态置 deleted
        upd.setStatus("deleted");
        // 赋值语句结束
        // 刷新 updated_at
        upd.setUpdatedAt(Instant.now());
        // 赋值语句结束
        // 写入软删时间
        upd.setDeletedAt(Instant.now());
        // 赋值语句结束
        // UPDATE topic SET status=?, updated_at=?, deleted_at=? WHERE id=?
        // 执行按主键更新
        topicMapper.updateById(upd);
        // 更新语句结束
        // 返回删除成功
        return true;
    // 返回语句结束
    }
    // 方法体结束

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
    // 静态工具方法：null-safe trim（null → 空串）
    private static String trim(String s) {
    // 方法体开始
        // null 兜底为空串，否则正常 trim
        return s == null ? "" : s.trim();
    // 返回语句结束
    }
    // 方法体结束
// 类体结束的花括号
}
