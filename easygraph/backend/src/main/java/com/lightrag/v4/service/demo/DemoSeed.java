package com.lightrag.v4.service.demo;

/*
 * ============================================================================
 * DemoSeed —— EasyGraph 启动时自动种入"荔枝知识图谱 (示范)"主题
 * ============================================================================
 *
 * 一句话：每次 EasyGraph 后端启动时，如果数据库里还没有这个示范主题，就插一条
 *         topic 记录 + 6 个 sub_topic，对应 V2 原 LightRAG 6 个 workspace：
 *           g01_people_literature  人物与文献
 *           g02_places_routes       地点与交通
 *           g03_varieties           荔枝品种
 *           g04_history_institutions 历史与制度
 *           g05_lingnan_liwan       岭南文化与荔湾
 *           g06_industry_tech       现代产业与科技
 *
 * 为什么需要它？
 *   - EasyGraph 是"动态拆子主题"模式：用户每次创建主题都会调 LLM 拆。
 *   - 但 V2 数据已经预先拆好了（g01..g06 这 6 个 workspace 是 V2 时代预定义的）。
 *   - 把 V2 6 个 workspace 复制成 EasyGraph 示范主题的 6 个 sub_topic，
 *     lightrag_instance_id / neo4j_label 字段直接写成 V2 用的 label 名，
 *     这样 EasyGraph 后端在示范主题里查询 Neo4j 时能直接命中 V2 数据。
 *
 * 副作用：示范主题的 topicId 固定成 t_demo_lychee_v2，幂等可重入。
 *
 * ============================================================================
 */

// Topic —— 主题实体
import com.lightrag.v4.domain.Topic;
// SubTopic —— 子主题实体
import com.lightrag.v4.domain.SubTopic;
// SubTopicMapper —— MyBatis-Plus 的子主题 DAO
import com.lightrag.v4.repository.mapper.SubTopicMapper;
// TopicMapper —— MyBatis-Plus 的主题 DAO
import com.lightrag.v4.repository.mapper.TopicMapper;
// Logger —— SLF4J 日志接口
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 的日志工厂
import org.slf4j.LoggerFactory;
// Component —— 标记本类是 @Component，启动时 Spring 自动 new 一个
import org.springframework.stereotype.Component;
// PostConstruct —— 容器启动时执行本方法（在依赖注入完成后）
import jakarta.annotation.PostConstruct;

// Instant —— Java 8 时间戳（写入 createdAt / updatedAt 字段）
import java.time.Instant;
// ArrayList —— 动态数组
import java.util.ArrayList;
// HashMap —— 键值对映射（构造 subTopicDef 列表用）
import java.util.HashMap;
// List —— java.util.List 接口
import java.util.List;
// Map —— 键值对映射
import java.util.Map;

/**
 * EasyGraph 启动时自动种入"荔枝知识图谱 (示范)"主题。
 *
 * 注意：这里写 topic_id / sub_topic_id 是固定字符串，方便前端
 *       HomeView 直接引用 "t_demo_lychee_v2" 跳转。
 *       如果以后做"用户删除示范主题"功能，要把这里改成 UUID。
 */
@Component
public class DemoSeed {

    // SLF4J logger
    private static final Logger log = LoggerFactory.getLogger(DemoSeed.class);

    /** 示范主题的固定 id（前端用这个跳路由）。 */
    public static final String DEMO_TOPIC_ID = "t_demo_lychee_v2";

    /**
     * 6 个 sub_topic 静态定义。
     * neo4j_label 字段直接用 V2 的 workspace label（g01_people_literature 等），
     * 让 EasyGraph 后端在示范主题里查 Neo4j 时直接命中 V2 数据。
     */
    private static final List<Map<String, String>> SUB_TOPIC_DEFS = List.of(
            def("g01_people_literature",  "人物与文献",
                    "杜甫、白居易、苏轼、杨贵妃等历史人物的相关诗文与文献。"),
            def("g02_places_routes",       "地点与交通",
                    "荔枝道、涪州、长安、高州贡园等地理与交通驿路知识。"),
            def("g03_varieties",           "荔枝品种",
                    "妃子笑、桂味、糯米糍、挂绿、白糖罂等荔枝品种的性状与产地。"),
            def("g04_history_institutions", "历史与制度",
                    "赵佗献荔、永元罢贡、唐代贡赋、驿传制度等历史事件与制度。"),
            def("g05_lingnan_liwan",       "岭南文化与荔湾",
                    "荔枝湾、荔湾区、五羊传说、泮塘五秀等岭南与广州地方文化。"),
            def("g06_industry_tech",       "现代产业与科技",
                    "茂名产区、广东产量、冷链物流、电商出口、荔枝深加工等现代产业。")
    );

    /** 工具方法：构造一条 sub_topic 定义。 */
    private static Map<String, String> def(String neo4jLabel, String name, String description) {
        // 用 HashMap 装一行 4 字段定义
        Map<String, String> m = new HashMap<>();
        m.put("neo4jLabel", neo4jLabel);
        m.put("name", name);
        m.put("description", description);
        return m;
    }

    // 依赖注入：MyBatis-Plus mapper
    private final TopicMapper topicMapper;
    private final SubTopicMapper subTopicMapper;

    /** 构造器注入（Spring 自动找 mapper 实例）。 */
    public DemoSeed(TopicMapper topicMapper, SubTopicMapper subTopicMapper) {
        this.topicMapper = topicMapper;
        this.subTopicMapper = subTopicMapper;
    }

    /**
     * PostConstruct：Spring 启动时执行一次。
     * 检查 DEMO_TOPIC_ID 是否已存在；不存在则插入示范主题 + 6 个 sub_topic。
     */
    @PostConstruct
    public void seedIfMissing() {
        // ===== 幂等检查 =====
        Topic existing = topicMapper.selectById(DEMO_TOPIC_ID);
        if (existing != null) {
            // 已经种过，跳过
            log.info("[DemoSeed] 示范主题已存在 (id={})，跳过 seed", DEMO_TOPIC_ID);
            return;
        }

        // ===== 1) 插 topic 主记录 =====
        Topic t = new Topic();
        t.setId(DEMO_TOPIC_ID);                  // 固定 id（前端直引用）
        t.setTitle("荔枝知识图谱 (示范 - 来自 V2 真实数据)");
        t.setDescription("EasyGraph 把 V2 已抽取的 6 个 workspace 复制为示范主题。" +
                "数据来源：知识图谱/ 目录下 6 个分类 (80+ 已抽取文档 / 2000+ 实体)。" +
                "进入后能直接看图谱、问问题，体验 V2 的全部效果。");
        t.setStatus("ready");                    // V2 数据已抽取完，直接 ready
        t.setSubTopicStrategy("preset_v2");      // 标记为"预置"（不是 llm_auto）
        t.setSubTopicCount(SUB_TOPIC_DEFS.size());
        t.setMasterMergeEnabled(true);
        t.setPromptProfile("lychee_v2");         // 用 V2 的 prompt profile 名
        t.setReviewRequired(false);              // V2 数据已 ready，不需要 review
        t.setCreatedAt(Instant.now());
        t.setUpdatedAt(Instant.now());
        topicMapper.insert(t);
        log.info("[DemoSeed] 创建示范主题 id={} title='{}'", t.getId(), t.getTitle());

        // ===== 2) 插 6 个 sub_topic =====
        int idx = 0;
        List<String> createdSubIds = new ArrayList<>();
        for (Map<String, String> def : SUB_TOPIC_DEFS) {
            SubTopic st = new SubTopic();
            // sub_topic id 用固定前缀 + Neo4j label，方便定位
            st.setId("st_demo_" + def.get("neo4jLabel"));
            st.setTopicId(DEMO_TOPIC_ID);
            st.setName(def.get("name"));
            st.setDescription(def.get("description"));
            st.setOrderIdx(idx++);
            // 这两个字段直接用 V2 workspace label 名（关键！）
            st.setLightragInstanceId(def.get("neo4jLabel"));
            st.setNeo4jLabel(def.get("neo4jLabel"));
            // V2 数据已抽取完，状态直接 extracted
            st.setStatus("extracted");
            // created_at 必填（schema 里 NOT NULL DEFAULT now 也兜底，但显式写更清晰）
            st.setUpdatedAt(Instant.now());
            // 注：SubTopic 实体里没有 createdAt 字段（H2 的 schema 里有这一列但没 @TableField 映射）
            //       MyBatis-Plus 默认会按字段名匹配；列是 created_at / 字段是 createdAt — 命名不匹配
            //       所以这里不显式 setCreatedAt，让 DB DEFAULT now() 自动填
            subTopicMapper.insert(st);
            createdSubIds.add(st.getId());
        }
        log.info("[DemoSeed] 创建 {} 个示范 sub_topic: {}", createdSubIds.size(), createdSubIds);
        log.info("[DemoSeed] ====== 示范主题就绪：打开 http://localhost:5173/#/topic/{} ======", DEMO_TOPIC_ID);
    }
}