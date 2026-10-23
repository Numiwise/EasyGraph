// 声明该类所属的包名
package com.lightrag.easygraph.controller;

/**
 * ============================================================================
 * StatsController —— 主题统计接口（首页卡片数字）
 * ============================================================================
 *
 * 【业务域】"主题总览"的数字中枢：首页/主题详情页的实体数、关系数、文档数、
 * 洞察页的四视图列表，都从这里出。与 GraphController 共用 /api/topics 前缀，
 * 但注册的路径不同（/stats 与 /insights），不会冲突。
 *
 * ------------------------------------------------------------------------
 * 【原理】数字全部来自"壳给节点打的额外 label"
 * ------------------------------------------------------------------------
 * 背景（这是理解本文件的前提）：
 *   LightRAG 服务端只有一个 workspace（本部署 = all_topics），它抽取出来的
 *   所有实体节点在 Neo4j 里的主 label 恒为 `all_topics`，LightRAG 本身
 *   完全不知道"主题 / 子主题"是什么概念。
 *
 *   所以"某个主题有多少实体""某个子图有多少关系"这类问题，光看 LightRAG
 *   的 label 是答不出来的。壳（本后端）在每篇文档抽取完成后，会调用
 *   Neo4jClient.tagDocumentToTopic(baseLabel, docId, topicId, subTopicId)：
 *     - 找出 source_id 里含本篇 docId 的节点
 *     - 给它们追加 label `topic_<topicId>`（主题切片）
 *     - 若文档归属某子主题，再追加 label `sub_<subTopicId>`（子图切片）
 *
 *   于是本文件的统计口径就是：
 *     主题实体/关系数 = MATCH (n:topic_<topicId>) 的 count
 *     子图实体/关系数 = MATCH (n:topic_<topicId>) WHERE n:sub_<subTopicId> 的 count
 *   对应 Neo4jClient.countByTopicLabel / countByTopicSubLabel。
 *
 *   注意：子图 label 是"文档归属"级别的切片，不是"语义去重"级别的切片。
 *   同一条实体若被两个子主题的文档同时抽到，LightRAG 会合并成同一个节点，
 *   该节点会同时挂两个 sub_ label，因此在两个子图里都会被数到 —— 这是
 *   期望行为（前端要"这篇文档里的实体"的观感），代价是"各子图之和 ≥ 主题总数"。
 *
 * 【数字来源】
 *   - 实体数 / 关系数 = Neo4j 按 topic_xxx / sub_xxx label 的 COUNT
 *   - 文档数         = topic_file 表（壳自己的台账，权威）
 *
 *   用户上传新文件后，会出现"Neo4j 里有新节点但 topic_file 还没回填计数"的
 *   中间状态；这是正常的 —— 抽取流水线跑完 finishIngest 就会自愈。
 *
 * 【性能】
 *   - 每个 sub_topic 2 次 COUNT，主题总计再 2 次；label index 命中，毫秒级
 *   - 缓存：结果写 Redis（TTL 10 分钟，见 GraphCacheService）
 *   - 文件入库完成后通过 GraphCacheService.invalidateTopic(topicId) 主动失效
 *
 * 【出错后果】Neo4j 不可用时 COUNT 返回 0（页面显示全 0 而不是报错），
 * 容易被误读为"图是空的"——排查时先看 /health/components。
 * ============================================================================
 */

// 导入 Jackson TypeReference 类，用于泛型 JSON 反序列化
import com.fasterxml.jackson.core.type.TypeReference;
// 导入 GraphCacheService 服务类，用于 Redis 缓存管理
import com.lightrag.easygraph.cache.GraphCacheService;
// 导入 Neo4jClient 客户端类，用于 Neo4j 计数查询
import com.lightrag.easygraph.client.Neo4jClient;
// 导入 SubTopic 域类
import com.lightrag.easygraph.domain.SubTopic;
// 导入 TopicFile 域类
import com.lightrag.easygraph.domain.TopicFile;
// 导入 LightRagPgClient 客户端类，用于查询 LightRAG PostgreSQL 中的块内容
import com.lightrag.easygraph.client.LightRagPgClient;
// 导入 SubTopicMapper 接口，用于子主题数据库操作
import com.lightrag.easygraph.repository.mapper.SubTopicMapper;
// 导入 TopicFileMapper 接口，用于主题文件数据库操作
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// 导入 Topic 域类
import com.lightrag.easygraph.domain.Topic;
// 导入 TopicMapper 接口，用于主题数据库操作
import com.lightrag.easygraph.repository.mapper.TopicMapper;
// 导入 Spring Web 的 GetMapping 注解
import org.springframework.web.bind.annotation.GetMapping;
// 导入 Spring Web 的 PathVariable 注解
import org.springframework.web.bind.annotation.PathVariable;
// 导入 Spring Web 的 RequestMapping 注解
import org.springframework.web.bind.annotation.RequestMapping;
// 导入 Spring Web 的 RequestParam 注解
import org.springframework.web.bind.annotation.RequestParam;
// 导入 Spring Web 的 RestController 注解
import org.springframework.web.bind.annotation.RestController;

// 导入 ArrayList 类
import java.util.ArrayList;
// 导入 LinkedHashMap 类，用于保持插入顺序的 Map
import java.util.LinkedHashMap;
// 导入 List 接口
import java.util.List;
// 导入 Map 接口
import java.util.Map;

// 标记该类为 REST 控制器，Spring 会自动处理 HTTP 请求并序列化返回值为 JSON
@RestController
// 设置类级别的请求映射前缀，所有方法路径都会加上 /api/topics 前缀
@RequestMapping("/api/topics")
// 声明 StatsController 类
public class StatsController {

    // 日志：COUNT 出错时 warn 记录（页面返回 0 而不是 500，错误只能从日志看到）
    // 声明静态 Logger 实例，用于记录日志
    private static final org.slf4j.Logger log =
            // 续行：静态工厂按类名生成 logger，日志采集端靠这个名字过滤本控制器的告警
            org.slf4j.LoggerFactory.getLogger(StatsController.class);

    // 构造器注入：三个 Mapper 查 MySQL 台账，Neo4jClient 查图计数，cache 管 Redis 缓存
    // 声明 SubTopicMapper 依赖，使用 final 保证不可变
    private final SubTopicMapper subTopicMapper;
    // 声明 Neo4jClient 依赖，使用 final 保证不可变
    private final Neo4jClient neo4jClient;
    // 声明 GraphCacheService 依赖，使用 final 保证不可变
    private final GraphCacheService cache;
    // 声明 TopicFileMapper 依赖，使用 final 保证不可变
    private final TopicFileMapper topicFileMapper;
    // 声明 TopicMapper 依赖，使用 final 保证不可变
    private final TopicMapper topicMapper;
    // LightRAG PG 客户端：洞察页"块"列表要展示块原文（不能只有 id）
    // 声明 LightRagPgClient 依赖，使用 final 保证不可变
    private final LightRagPgClient lightragPg;
    /**
     * LightRAG 在本部署里使用的单一 workspace label（默认 all_topics）。
     * 抽取完成后壳会给节点追加 `topic_<id>` / `sub_<id>` 额外 label，
     * 本字段主要用于在 Cypher 里限定"只看 LightRAG 抽出来的实体节点"这一层，
     * 避免把壳自己写入的辅助节点也算进统计。
     */
    // 声明 baseLabel 字段，存储 LightRAG 的基础 label
    private final String baseLabel;

    // 构造函数，通过依赖注入初始化所有服务和客户端
    public StatsController(SubTopicMapper subTopicMapper,
                           // 续行参数：Neo4j 客户端，负责按 label 做 COUNT 与列表查询
                           Neo4jClient neo4jClient,
                           // 续行参数：Redis 缓存服务，stats 结果按 TTL 缓存，避免每次请求都打 Neo4j
                           GraphCacheService cache,
                           // 续行参数：topic_file 台账 Mapper，文档数以此为准
                           TopicFileMapper topicFileMapper,
                           // 续行参数：topic 表 Mapper，洞察页要取主题标题
                           TopicMapper topicMapper,
                           // 续行参数：LightRAG PG 客户端，洞察页要取块原文
                           LightRagPgClient lightragPg,
// 注解，为类、方法或字段提供元数据
                           // 从配置文件中读取 lightrag.base-label 配置项，默认值为 all_topics
                           @org.springframework.beans.factory.annotation.Value("${lightrag.base-label:all_topics}") String baseLabel) {
        // 将注入的 subTopicMapper 赋值给类字段
        this.subTopicMapper = subTopicMapper;
        // 将注入的 neo4jClient 赋值给类字段
        this.neo4jClient = neo4jClient;
        // 将注入的 cache 赋值给类字段
        this.cache = cache;
        // 将注入的 topicFileMapper 赋值给类字段
        this.topicFileMapper = topicFileMapper;
        // 将注入的 topicMapper 赋值给类字段
        this.topicMapper = topicMapper;
        // 将注入的 lightragPg 赋值给类字段
        this.lightragPg = lightragPg;
        // 将注入的 baseLabel 赋值给类字段
        this.baseLabel = baseLabel;
    // 构造器结束：全部依赖与配置项已就绪
    }

    /**
     * GET /api/topics/{id}/stats —— 主题统计。
     *
     * 【业务】首页/主题详情页的卡片数字来源。
     * 【响应】返回每个 sub_topic 的实体数/关系数/文档数 + 总计。
     * 【原理】整个 map 走 Redis 缓存：key = "easygraph:graph:stats:{id}"，
     * cache.getOrLoad 命中直接返回，未命中才跑 computeStats（内含多次
     * Neo4j COUNT）。缓存由文件抽取完成后主动失效，保证 10 分钟内可见新数据。
     */
    // 映射 GET 请求到 /api/topics/{id}/stats 路径
    @GetMapping("/{id}/stats")
    // 定义方法返回类型为 Map，Spring 会自动序列化为 JSON
    public Map<String, Object> stats(@PathVariable String id) {
        // 从缓存获取或计算统计数据
        return cache.getOrLoad("stats", id,
                // 缓存未命中时调用此方法计算统计数据
                () -> computeStats(id),
                // 指定返回类型为 Map<String, Object>
                new TypeReference<Map<String, Object>>() {});
    // stats 方法结束：命中缓存直接返回，未命中则由 cache 回填后返回
    }

    /** 实际计算 stats（缓存未命中时才跑，含多次 Neo4j COUNT + topic_file 分组）。 */
    // 私有方法：计算主题统计数据
    private Map<String, Object> computeStats(String id) {
        // 创建 LinkedHashMap 存储统计数据
        Map<String, Object> out = new LinkedHashMap<>();
        // 设置 ok 标志为 true
        out.put("ok", true);
        // 添加主题 ID
        out.put("topicId", id);

        // 查询该主题下的所有子主题
        List<SubTopic> subs = subTopicMapper.selectByTopicId(id);
        // 如果子主题列表为空，设置为空列表
        if (subs == null) subs = List.of();

        // 初始化总文档数
        long totalDocs = 0;
        // 初始化总块数
        long totalChunks = 0;
        // 创建 ArrayList 存储子主题统计数据
        List<Map<String, Object>> subStats = new ArrayList<>();
        // 取该主题下"按 sub_topic_id 分组"的文档数（topic_file 表）
        // 获取按子主题分组的文档计数
        Map<String, Long> docsBySubTopic = topicFileCountBySubTopic(id);
        // 遍历每个子主题
        for (SubTopic st : subs) {
            // 子图实体/关系数：MATCH (n:topic_<tid>) WHERE n:sub_<sid>
            // 这一步依赖 IngestService 在抽取完成后打的额外 label（见类头注释）
            // 按 topic 和 sub label 统计实体和关系数
            Map<String, Long> cnt = neo4jClient.countByTopicSubLabel(baseLabel, id, st.getId());
            // 获取实体数，默认为 0
            long entities = cnt.getOrDefault("entities", 0L);
            // 获取关系数，默认为 0
            long rels = cnt.getOrDefault("relations", 0L);
            // 如果实体数为负数，修正为 0
            if (entities < 0) entities = 0;
            // 如果关系数为负数，修正为 0
            if (rels < 0) rels = 0;

            // 文档数：以壳自己的台账 topic_file 为准（按 sub_topic_id 分组计数）
            // 获取该子主题的文档数，默认为 0
            long docs = docsBySubTopic.getOrDefault(st.getId(), 0L);

            // 块数：基于 Neo4j 上 sub_<id> 标签的 distinct source_id 计数
            //（与 insights 页 chunkIdsByLabel 同口径，去重"doc-xxx-chunk-NNN"）。
            // 失败兜底：Neo4j 不可达 / SQL 错 → 返 0，不让整张卡渲染失败
            // 计算该子主题的块数
            long chunks = chunksBySubLabel(id, st.getId());
            // 如果块数为负数，修正为 0
            if (chunks < 0) chunks = 0;

            // 累加总文档数
            totalDocs += docs;
            // 累加总块数
            totalChunks += chunks;

            // 创建 LinkedHashMap 存储单个子主题的统计数据
            Map<String, Object> row = new LinkedHashMap<>();
            // 添加子主题 ID
            row.put("id", st.getId());
            // 添加子主题名称
            row.put("name", st.getName());
            // 子主题描述（用户要求"总览里面的子主题应该跟主题页一致，有描述"）
            // 添加子主题描述，如果为空则使用空字符串
            row.put("description", st.getDescription() == null ? "" : st.getDescription());
            // isSystem：前端给「其他」加锁标识 / 灰色样式（用户不可改名删除的那一条）
            // 添加是否为系统子主题的标志
            row.put("isSystem", Boolean.TRUE.equals(st.getIsSystem()));
            // icon：LLM 在创建/拆子主题时给定的徽标（前端右上角那个字）。空字符串说明当时 LLM 没给
            // 添加图标，如果为空则使用空字符串
            row.put("icon", st.getIcon() == null ? "" : st.getIcon());
            // neo4jLabel 字段保留（前端/老代码有引用），但值改为子主题的 sub_<id> label——
            // 它才是这个子图在 Neo4j 里真实可用的切片标识
            // 添加 Neo4j label
            row.put("neo4jLabel", subLabelOf(st.getId()));
            // 添加实体数
            row.put("entities", entities);
            // 添加关系数
            row.put("relations", rels);
            // 添加文档数
            row.put("docs", docs);
            // 添加块数
            row.put("chunks", chunks);
            // 将子主题统计数据添加到列表
            subStats.add(row);
        // for 循环结束：所有子主题都已统计完
        }

        // 主题总计：单独按 topic_<id> 数一次，而不是把子图数字相加。
        // 原因：同一条实体可能同时属于多个子图（多个子图的文档都提到了它，
        // LightRAG 会合并成同一个节点并挂多个 sub_ label），相加会重复计数。
        // 按 topic label 统计实体和关系数
        Map<String, Long> topicCnt = neo4jClient.countByTopicLabel(baseLabel, id);
        // 获取总实体数，取最大值防止负数
        long totalEntities = Math.max(topicCnt.getOrDefault("entities", 0L), 0L);
        // 获取总关系数，取最大值防止负数
        long totalRelations = Math.max(topicCnt.getOrDefault("relations", 0L), 0L);

        // 添加总实体数
        out.put("totalEntities", totalEntities);
        // 添加总关系数
        out.put("totalRelations", totalRelations);
        // 未归到任何子图的文档数（sub_topic_id IS NULL）。
        // 当前设计下这个值应当恒为 0：每个主题都有系统子主题「其他」，
        // 新上传默认归它、存量孤儿文档启动时已回填。
        // 保留这个字段是为了"万一还有漏网的，能看出来"——它在界面上以"未归类"提示暴露，
        // 不是常态值。首页卡片"文档"总数仍然要把它算进来（宁可多算也不要少算）。
        // 获取未归类文档数，默认为 0
        long rootDocs = docsBySubTopic.getOrDefault("__root__", 0L);
        // 添加总文档数（包含未归类文档）
        out.put("totalDocs", totalDocs + rootDocs);
        // 添加未归类文档数
        out.put("rootDocs", rootDocs);
        // 总块：主题级去重一次得到唯一数，避免按子图相加重复计数
        // （一块可能被多个 sub_<id> label 共用，这是 Neo4j 节点多标签的常态）
        // 添加总块数（去重）
        out.put("totalChunks", totalChunksUnique(id));
        // 添加子主题统计数据列表
        out.put("subTopics", subStats);
        // 返回统计数据
        return out;
    // computeStats 方法结束：返回主题 + 各子图的统计结构，由 cache 写入 Redis
    }

    /**
     * 数某子图下的"块"数（Neo4j 上 sub_<id> 标签下的 distinct source_id 数量）。
     *
     * 失败兜底：Neo4j 不可达或语句错 → 返 0，不让整个 stats 接口挂。
     */
    // 私有方法：计算某子主题下的块数
    private long chunksBySubLabel(String topicId, String subTopicId) {
        // 如果子主题 ID 为空或空白，返回 0
        if (subTopicId == null || subTopicId.isBlank()) return 0L;
        // 获取子主题的 Neo4j label
        String subLabel = subLabelOf(subTopicId);
        // 如果 label 为空，返回 0
        if (subLabel.isEmpty()) return 0L;
        // 使用 try-with-resources 自动管理 Neo4j Session
        try (org.neo4j.driver.Session s = neo4jClient.driverSession()) {
            // 执行 Cypher 查询，获取 distinct source_id
            org.neo4j.driver.Result r = s.run(
                // 续行：Cypher 第一段——按 label 匹配节点，并要求 source_id 非空
                "MATCH (n:`" + subLabel + "`) WHERE n.source_id IS NOT NULL " +
                // 续行：Cypher 第二段——DISTINCT 去重后返回 source_id 列
                "RETURN DISTINCT n.source_id AS src");
            // 创建 HashSet 用于去重
            java.util.Set<String> seen = new java.util.HashSet<>();
            // 遍历查询结果
            while (r.hasNext()) {
                // 获取下一行结果
                String src = r.next().get("src").asString(null);
                // 如果 source_id 为空，跳过
                if (src == null) continue;
                // source_id 是 "<SEP>" 分隔的 chunk id 列表，逐个算
                // 按 <SEP> 分割 source_id
                for (String part : src.split("<SEP>")) {
                    // 去除首尾空格
                    String p = part.trim();
                    // 如果是 chunk 格式（doc-xxx-chunk-NNN），添加到集合
                    if (p.startsWith("doc-") && p.contains("-chunk-")) seen.add(p);
                // for 循环结束：单个 source_id 内的 chunk 已全部拆出
                }
            // while 循环结束：结果集已遍历完
            }
            // 返回去重后的块数
            return seen.size();
        // catch 分支：Neo4j 查询失败时降级为 0，保证整页统计仍能渲染
        } catch (Exception ex) {
            // 日志降级为 warn 而不是 error：块数缺失不影响整页，只让那一格显示"0 块"
            // 记录警告日志
            log.warn("[StatsController] chunksBySubLabel 出错: {}", ex.getMessage());
            // 返回 0
            return 0;
        // catch 块结束
        }
    // chunksBySubLabel 方法结束：返回该子图的去重块数
    }

    /**
     * 数某主题下"去重"的块总数（总图那块胶囊）。
     *
     * 与按子图相加的区别：同一块可能挂载多个 sub_<id> label（多子图共用一段文本），
     * 主题大图用一个查询去重一次得到真实数字，避免像实体/关系那样在子图层重复计数。
     */
    // 私有方法：计算某主题下去重的总块数
    private long totalChunksUnique(String topicId) {
        // 生成主题的 Neo4j label
        String topicLabel = ("topic_" + topicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 截断到 63 字符（Neo4j label 长度限制）
        if (topicLabel.length() > 63) topicLabel = topicLabel.substring(0, 63);
        // 使用 try-with-resources 自动管理 Neo4j Session
        try (org.neo4j.driver.Session s = neo4jClient.driverSession()) {
            // 执行 Cypher 查询，获取 distinct source_id
            org.neo4j.driver.Result r = s.run(
                // 续行：Cypher 第一段——按主题 label 匹配节点并过滤空 source_id
                "MATCH (n:`" + topicLabel + "`) WHERE n.source_id IS NOT NULL " +
                // 续行：Cypher 第二段——DISTINCT 去重，主题级别只数一次
                "RETURN DISTINCT n.source_id AS src");
            // 创建 HashSet 用于去重
            java.util.Set<String> seen = new java.util.HashSet<>();
            // 遍历查询结果
            while (r.hasNext()) {
                // 获取下一行结果
                String src = r.next().get("src").asString(null);
                // 如果 source_id 为空，跳过
                if (src == null) continue;
                // 按 <SEP> 分割 source_id
                for (String part : src.split("<SEP>")) {
                    // 去除首尾空格
                    String p = part.trim();
                    // 如果是 chunk 格式（doc-xxx-chunk-NNN），添加到集合
                    if (p.startsWith("doc-") && p.contains("-chunk-")) seen.add(p);
                // for 循环结束：单条 source_id 拆分完毕
                }
            // while 循环结束：结果集已遍历完
            }
            // 返回去重后的块数
            return seen.size();
        // catch 分支：查询异常返 0，避免整个 insights/stats 因一块统计失败而挂掉
        } catch (Exception ex) {
            // 记录警告日志
            log.warn("[StatsController] totalChunksUnique 出错: {}", ex.getMessage());
            // 返回 0
            return 0;
        // catch 块结束
        }
    // totalChunksUnique 方法结束：返回主题级去重块数
    }

    /**
     * subLabelOf —— 把子主题 id 转成 Neo4j 里的 sub_* label。
     * 规则必须与 Neo4jClient.tagDocumentToTopic 保持一致（同样的字符清洗 + 63 字符截断），
     * 否则统计时 MATCH 不到节点。
     */
    // 私有方法：将子主题 ID 转换为 Neo4j label
    private String subLabelOf(String subTopicId) {
        // 如果子主题 ID 为空或空白，返回空字符串
        if (subTopicId == null || subTopicId.isBlank()) return "";
        // 生成 sub_ 前缀的 label，并清洗非法字符
        String l = ("sub_" + subTopicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 截断到 63 字符（Neo4j label 长度限制）
        if (l.length() > 63) l = l.substring(0, 63);
        // 返回 label
        return l;
    // subLabelOf 方法结束：返回可直接拼进 Cypher 的 sub_* label
    }

    /**
     * topicFileCountBySubTopic —— 拉主题下"按 sub_topic_id 分组"的已抽取文档数。
     *
     * 返回 Map<sub_topic_id 或 "__root__", docCount>：
     *   - key 是 sub_topic.id；NULL 子主题（topic_file.sub_topic_id IS NULL）归到 "__root__"
     *   - 用于首页 / 主题详情 / 统计接口展示"每个子图对应多少文档"
     *
     * 数据源：topic_file.status='extracted'（EasyGraph 后端的"已抽取"标准）。
     */
    // 私有方法：按子主题分组统计文档数
    private Map<String, Long> topicFileCountBySubTopic(String topicId) {
        // 创建 HashMap 存储分组计数
        Map<String, Long> out = new java.util.HashMap<>();
        // 用 listWithFilters 取每页（最多 1000 行，覆盖一个主题的全部文档）
        // 查询该主题下已抽取的文档列表
        java.util.List<com.lightrag.easygraph.domain.TopicFile> all = topicFileMapper.listWithFilters(topicId, null, "extracted", 1000, 0);
        // 遍历每个文档
        for (var tf : all) {
            // 如果 sub_topic_id 为空，使用 "__root__" 作为 key；否则使用 sub_topic_id
            String key = tf.getSubTopicId() == null ? "__root__" : tf.getSubTopicId();
            // 累加计数
            out.merge(key, 1L, Long::sum);
        // for 循环结束：该主题下所有文档都已归并到对应 key
        }
        // 返回分组计数 Map
        return out;
    // topicFileCountBySubTopic 方法结束：返回 Map<subTopicId 或 __root__, 文档数>
    }

    /**
     * 关系数查询（历史方法，已不再使用）。
     *
     * 之前：每个子主题有独立的 Neo4j label（g01_xxx），关系数直接对该 label
     * 做 count 即可。之后 LightRAG 只产出单一 workspace label，子图切分靠
     * 壳追加的 sub_* label，统计统一走
     * Neo4jClient.countByTopicLabel / countByTopicSubLabel（一次返回实体+关系）。
     *
     * 保留本方法是为了注明"为什么不能再用 label 直接 count 关系"这一历史坑：
     * 若对 `all_topics` 做 `MATCH (n)-[r]-()`，会把全库关系都算进来，
     * 导致"每个主题的关系数都一样"的错误。
     */
// 注解，为类、方法或字段提供元数据
// 标记该方法为已废弃
    @Deprecated
    // 私有方法：按 label 统计关系数（已废弃）
    private long countRelationsByLabel(String label) {
        // 使用 try-with-resources 自动管理 Neo4j Session
        try (org.neo4j.driver.Session s = neo4jClient.driverSession()) {
            // 执行 Cypher 查询，统计关系数
            return s.run(
                // 续行：Cypher 只数关系条数，不区分方向（-[r]- 表示双向匹配）
                "MATCH (n:`" + label + "`)-[r]-() RETURN count(r) AS c"
            // 续行：single() 取唯一聚合行，再读 c 列转 long
            ).single().get("c").asLong();
        // catch 分支：历史方法，查询异常一律按 0 处理
        } catch (Exception e) {
            // 查询失败返回 0
            return 0;
        // catch 块结束
        }
    // countRelationsByLabel 方法结束
    }

    /**
     * GET /api/topics/{id}/insights —— 主题洞察页（"实体/关系/文档/块"四视图）。
     *
     * 【业务】用户需求："实体、关系、文档这几个统计应该能点击，进入一个详情
     * 页……应该能看到这个主题的实体列表、关系列表、文档列表、chunk 列表等，
     * 然后允许切换主题来看。"
     *
     * 【原理（label 切片）】
     *   - 范围（scope）由 subTopicId 决定，翻译成一个 Neo4j label：
     *       subTopicId 为空 → `topic_<id>`（主题大图，一网打尽该主题所有节点）
     *       subTopicId 非空 → `sub_<subTopicId>`（子图，壳抽取时打的额外 label）
     *     这两类 label 都是"节点归属"级别，直接 MATCH label 就能拿到对应的
     *     节点、边、chunk，不需要再做属性过滤，也不需要 Java 层做并集去重。
     *   - 文档来自 topic_file（壳的台账，按 sub_topic_id 过滤）
     *   - 每个列表都有上限（limit，默认 300），保证首屏不卡
     *
     * 【响应】
     * {
     *   ok, topic:{id,title,description}, subTopics:[{id,name,neo4jLabel}],
     *   scope:{subTopicId, subTopicLabel, subTopicName, isUnion},
     *   stats:{entities, relations, docs, chunks},
     *   entities:[{name,type,description}],
     *   relations:[{source,rel,relDesc,relKeywords,target}],
     *   docs:[{id,filename,status,chunksCount,updatedAt,subTopicId}],
     *   chunks:["doc-xxx-chunk-000", …]
     * }
     * 【出错后果】topic 不存在时 topic 字段为空 Map；Neo4j/PG 异常会直接抛 500。
     */
    // 映射 GET 请求到 /api/topics/{id}/insights 路径
    @GetMapping("/{id}/insights")
    // 定义方法返回类型为 Map，Spring 会自动序列化为 JSON
    public Map<String, Object> insights(@PathVariable String id,
// 标记参数从查询参数中提取
                                        @RequestParam(required = false) String subTopicId,
// 标记参数从查询参数中提取
                                        @RequestParam(defaultValue = "300") int limit) {
        // 创建 LinkedHashMap 存储响应数据
        Map<String, Object> out = new LinkedHashMap<>();
        // 限制 limit 在 20~1000 之间
        int realLimit = Math.min(Math.max(limit, 20), 1000);

        // 1) 主题 + 子图列表
        // 查询主题信息
        Topic topic = topicMapper.selectById(id);
        // 查询该主题下的所有子主题
        List<SubTopic> subs = subTopicMapper.selectByTopicId(id);
        // 如果子主题列表为空，设置为空列表
        if (subs == null) subs = List.of();
        // 设置 ok 标志为 true
        out.put("ok", true);
        // 添加主题信息，如果不存在则为空 Map
        out.put("topic", topic != null ? topic : Map.of());

        // 创建 ArrayList 存储子主题列表
        List<Map<String, Object>> subRows = new ArrayList<>();
        // 遍历每个子主题
        for (SubTopic st : subs) {
            // 创建 LinkedHashMap 存储子主题信息
            Map<String, Object> r = new LinkedHashMap<>();
            // 添加子主题 ID
            r.put("id", st.getId());
            // 添加子主题名称
            r.put("name", st.getName());
            // 前端拿到这个值就能直接走 /graph/<label> 打开子图
            // 添加 Neo4j label
            r.put("neo4jLabel", subLabelOf(st.getId()));
            // 将子主题信息添加到列表
            subRows.add(r);
        // for 循环结束：子主题下拉选项已组装完
        }
        // 添加子主题列表
        out.put("subTopics", subRows);

        // 2) 确定 scope：一个 scope 只对应一个 Neo4j label（这是切片方案的核心简化）
        // 创建 LinkedHashMap 存储范围信息
        Map<String, Object> scope = new LinkedHashMap<>();
        // 声明 scope label 变量
        String scopeLabel;
        // 如果指定了子主题 ID
        if (subTopicId != null && !subTopicId.isBlank()) {
            // 查找子主题名称
            String subName = "";
            // 遍历子主题列表查找匹配的名称
            for (SubTopic st : subs) {
                // 如果 ID 匹配，获取名称并跳出循环
                if (subTopicId.equals(st.getId())) { subName = st.getName(); break; }
            // for 循环结束：找到匹配子主题已 break，未找到则 subName 保持空串
            }
            // 生成子主题的 Neo4j label
            scopeLabel = subLabelOf(subTopicId);
            // 添加子主题 ID
            scope.put("subTopicId", subTopicId);
            // 添加子主题 label
            scope.put("subTopicLabel", scopeLabel);
            // 添加子主题名称
            scope.put("subTopicName", subName);
            // 标记为非并集（单子图）
            scope.put("isUnion", false);
        // else 分支：未指定 subTopicId，走主题大图 label
        } else {
            // 主题大图：topic_<id> 已经覆盖了该主题下所有子图的节点（父集）
            // 生成主题的 Neo4j label
            scopeLabel = topicLabelOf(id);
            // 子主题 ID 为空
            scope.put("subTopicId", "");
            // 添加主题 label
            scope.put("subTopicLabel", scopeLabel);
            // 子主题名称为"总图（并集）"
            scope.put("subTopicName", "总图（并集）");
            // 标记为并集（主题大图）
            scope.put("isUnion", true);
        // if-else 块结束：scopeLabel 已确定为 sub_* 或 topic_*
        }
        // 添加范围信息
        out.put("scope", scope);

        // 3) 实体 / 关系 / 块：直接按 label 查（label index 命中，无需 Java 层并集）
        // 按 label 查询实体列表
        List<Map> entities = neo4jClient.entitiesByLabel(scopeLabel, realLimit);
        // 按 label 查询关系列表
        List<Map> relations = neo4jClient.relationsByLabel(scopeLabel, realLimit);
        // 按 label 查询 chunk ID 列表，使用 TreeSet 去重并排序
        java.util.TreeSet<String> chunkIds =
                // 续行：TreeSet 构造器直接吃 Neo4j 返回的 chunk id 列表，天然去重 + 字典序
                new java.util.TreeSet<>(neo4jClient.chunkIdsByLabel(scopeLabel, realLimit));
        // 添加实体列表
        out.put("entities", entities);
        // 添加关系列表
        out.put("relations", relations);
        // 块列表：不能只有 id（用户反馈"块只出现代号，没出现内容"）。
        // 从 LightRAG PG 批量取原文 → 输出 [{chunkId, content, preview}]。
        // preview = 去换行后前 120 字（列表紧凑展示），content = 完整文本（块详情弹窗用）。
        // 创建 ArrayList 存储块项
        List<Map<String, Object>> chunkItems = new ArrayList<>();
        // 如果 chunk ID 列表不为空
        if (!chunkIds.isEmpty()) {
            // 创建 HashMap 存储块 ID 到内容的映射
            java.util.Map<String, String> textMap = new java.util.HashMap<>();
            // 从 LightRAG PG 批量获取块文本
            for (Map<String, String> c : lightragPg.getChunkTexts(new ArrayList<>(chunkIds))) {
                // 存储块 ID 和内容的映射
                textMap.put(c.get("chunkId"), c.get("content"));
            // for 循环结束：PG 返回的块原文已装进 textMap
            }
            // 遍历每个 chunk ID
            for (String cid : chunkIds) {
                // 创建 LinkedHashMap 存储块项
                Map<String, Object> it = new LinkedHashMap<>();
                // 添加块 ID
                it.put("chunkId", cid);
                // 获取块内容，默认为空字符串
                String text = textMap.getOrDefault(cid, "");
                // 添加块内容
                it.put("content", text);
                // 生成预览文本（去除多余空格）
                String preview = text.replaceAll("\\s+", " ").trim();
                // 截断到 120 字符，添加省略号
                if (preview.length() > 120) preview = preview.substring(0, 120) + "…";
                // 添加预览文本
                it.put("preview", preview);
                // 将块项添加到列表
                chunkItems.add(it);
            // for 循环结束：所有 chunk 都生成了带 preview 的展示项
            }
        // if 块结束：chunkIds 为空时 chunkItems 保持空列表
        }
        // 添加块项列表
        out.put("chunkItems", chunkItems);
        // 兼容旧字段（只要 id 的调用方）
        // 添加 chunk ID 列表
        out.put("chunks", new ArrayList<>(chunkIds));

        // 4) 文档（topic_file；scope 是单子图时按 sub_topic_id 过滤）
        // 如果 scope 是并集（主题大图），subFilter 为 null；否则为子主题 ID
        String subFilter = Boolean.TRUE.equals(scope.get("isUnion")) ? null : subTopicId;
        // 查询文档列表
        List<TopicFile> docs = topicFileMapper.listWithFilters(id, subFilter, null, realLimit, 0);
        // 创建 ArrayList 存储文档行
        List<Map<String, Object>> docRows = new ArrayList<>();
        // 子主题名/图谱标识缓存（同一次请求多行可能同子主题）
        // 创建 HashMap 缓存子主题信息
        java.util.Map<String, SubTopic> subCache = new java.util.HashMap<>();
        // 获取主题标题，如果主题不存在则为空字符串
        String topicTitle = topic != null ? topic.getTitle() : "";
        // 遍历每个文档
        for (TopicFile tf : docs) {
            // 创建 LinkedHashMap 存储文档信息
            Map<String, Object> d = new LinkedHashMap<>();
            // 添加文档 ID
            d.put("id", tf.getId());
            // 添加文件名
            d.put("filename", tf.getFilename());
            // 添加状态
            d.put("status", tf.getStatus());
            // 添加块数
            d.put("chunksCount", tf.getChunksCount());
            // 添加更新时间
            d.put("updatedAt", tf.getUpdatedAt());
            // 添加子主题 ID，如果为空则使用空字符串
            d.put("subTopicId", tf.getSubTopicId() == null ? "" : tf.getSubTopicId());
            // 主题 / 子主题显示名 + 子主题图谱标识（前端"主题/子主题"按钮可跳转）
            // 添加主题 ID
            d.put("topicId", id);
            // 添加主题标题
            d.put("topicTitle", topicTitle);
            // 获取子主题 ID
            String stId = tf.getSubTopicId();
            // 如果子主题 ID 不为空
            if (stId != null && !stId.isBlank()) {
                // 从缓存或数据库获取子主题信息
                SubTopic st = subCache.computeIfAbsent(stId, k -> subTopicMapper.selectById(k));
                // 添加子主题名称，如果不存在则为空字符串
                d.put("subTopicName", st != null && st.getName() != null ? st.getName() : "");
                // 添加子主题 label
                d.put("subTopicLabel", subLabelOf(stId));
            // else 分支：文档未归属子主题（历史孤儿数据），两个字段给空串避免前端 undefined
            } else {
                // 子主题名称为空字符串
                d.put("subTopicName", "");
                // 子主题 label 为空字符串
                d.put("subTopicLabel", "");
            // if-else 块结束：子主题展示字段已填充
            }
            // 实体 / 关系 数：优先用台账里抽取时回填的数字（最准，且零 Neo4j 查询）。
            //   - 台账为空（未抽取 / 抽取失败）→ 返 null，前端显示"—"
            //   - 不能返 0，否则会被误读成"抽取了 0 个实体"
            // 判定未抽取用 status + doc_id，不看 chunks_count：
            //   chunks_count 在正常抽取链路里从未回填过（建表默认 0），
            //   用它当门禁会把已完成抽取的文档全误判成"未抽取"，实体/关系列整片为 0。
            // 判断是否已抽取
            boolean extracted = "extracted".equalsIgnoreCase(tf.getStatus())
                    // 续行：并且 doc_id 非空，说明 LightRAG 侧确实落了文档，才算真抽取完成
                    && tf.getDocId() != null && !tf.getDocId().isBlank();
            // 如果已抽取且实体数和关系数不为空
            if (extracted && tf.getEntityCount() != null && tf.getRelationCount() != null) {
                // 添加实体数
                d.put("entityCount", tf.getEntityCount());
                // 添加关系数
                d.put("relationCount", tf.getRelationCount());
            // else 分支：未抽取或计数未回填，两个字段输出 null，前端渲染"—"
            } else {
                // 实体数为 null
                d.put("entityCount", null);
                // 关系数为 null
                d.put("relationCount", null);
            // if-else 块结束：实体/关系计数已按抽取状态填好
            }
            // 将文档信息添加到列表
            docRows.add(d);
        // for 循环结束：本页文档全部转成展示行
        }
        // 添加文档列表
        out.put("docs", docRows);

        // 5) 统计（列表 size 就是当前范围内的数量；文档用真实 count）
        // 创建 LinkedHashMap 存储统计信息
        Map<String, Object> stats = new LinkedHashMap<>();
        // 实体数为列表大小
        stats.put("entities", entities.size());
        // 关系数为列表大小
        stats.put("relations", relations.size());
        // 块数为列表大小
        stats.put("chunks", chunkIds.size());
        // 文档数为数据库查询的真实计数
        stats.put("docs", topicFileMapper.countWithFilters(id, subFilter, null));
        // 添加统计信息
        out.put("stats", stats);
        // 返回响应
        return out;
    // insights 方法结束：返回四视图所需的全部数据（范围/统计/实体/关系/文档/块）
    }

    /**
     * topicLabelOf —— 主题 id → Neo4j 的 topic_* label。
     * 规则必须与 Neo4jClient.countByTopicLabel / tagDocumentToTopic 一致。
     */
    // 私有方法：将主题 ID 转换为 Neo4j label
    private String topicLabelOf(String topicId) {
        // 如果主题 ID 为空或空白，返回空字符串
        if (topicId == null || topicId.isBlank()) return "";
        // 生成 topic_ 前缀的 label，并清洗非法字符
        String l = ("topic_" + topicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // 截断到 63 字符（Neo4j label 长度限制）
        if (l.length() > 63) l = l.substring(0, 63);
        // 返回 label
        return l;
    // topicLabelOf 方法结束：返回 topic_* label，供 Cypher MATCH 使用
    }
// 类体结束：StatsController 定义完毕
}
