// 声明本类所属的包路径（graph 子包，负责图数据相关服务）
package com.lightrag.easygraph.service.graph;

/*
 * ============================================================================
 * TopicGraphCropService —— 主题图裁剪（壳完成 lightrag 大图 → 主题子图）
 * ============================================================================
 *
 * 一句话（）：前台拿图有 3 种视图，全部由本类从 Neo4j 读出来 + 壳层按需过滤：
 *   1) 主题大图    — Neo4j 额外 label `topic_<topicId>` 下的全图，按 k-core 剪枝
 *   2) 子主题子图  — 在主题 label 基础上，再叠 `sub_<subTopicId>` label 切子集
 *   3) 问答路径图  — 主题全图再按 qa_trace 表的 entity_ids/relation_ids 过滤
 *
 * 背景（用户要求"lightrag 一个大图，壳负责主题过滤"）：
 *   - 单 LightRAG 实例，容器 WORKSPACE=all_topics
 *     → LightRAG 的 Neo4jStorage._get_workspace_label() 恒返回 "all_topics"
 *     → 所有主题的实体节点都挂在同一个 label `all_topics` 上，LightRAG 自己不区分主题
 *   - 所以壳必须自己做切片。的做法：
 *     IngestService 抽取完一篇文档后，调 Neo4jClient.tagDocumentToTopic()，
 *     按 `source_id CONTAINS 'doc-<id>'` 找到本次新产出的节点，
 *     给它们 **额外 SET 一个 label**：`topic_<topicId>`（有子主题时再加 `sub_<subTopicId>`）
 *   - 之后本类用 `MATCH (n:`topic_xxx`)` 直接走 Neo4j label 索引读图（比属性过滤快 10x+）
 *   - 边不需要打 label：`MATCH (a:`topic_x`)-[r]->(b:`topic_x`)` 天然只命中主题内的边
 *
 * 与 QaController 检索的差别：
 *   - QaController 调 `/query/data` / `/query/stream`：lightrag 走 RAG 流水线
 *     （embedding + LLM），目的是**问答**。
 *   - 本服务直接读 Neo4j，不调 LightRAG、不调 LLM，目的是**看图**。
 *
 * 谁调它？
 *   - GraphController（GET /api/topics/{id}/graph 主题大图）
 *   - GraphController（GET /api/topics/{id}/graph?subTopicId=xxx 子图）
 *   - GraphController（GET /api/qa/trace/{qaId}/graph 问答路径图）
 *
 * ============================================================================
 */
// 引入 Neo4j Bolt 客户端，用于直连 Neo4j 读图（不经 LightRAG HTTP）
import com.lightrag.easygraph.client.Neo4jClient;
// 引入 SLF4J Logger 接口，做统一日志门面
import org.slf4j.Logger;
// 引入 SLF4J LoggerFactory，按类名创建 Logger 实例
import org.slf4j.LoggerFactory;
// 引入 Spring 的 @Value，从配置文件注入默认参数
import org.springframework.beans.factory.annotation.Value;
// 引入 @Service 注解，把本类注册为 Spring 容器管理的服务 Bean
import org.springframework.stereotype.Service;
// 引入 Reactor 的 Mono，WebFlux 响应式返回值包装
import reactor.core.publisher.Mono;
// 引入 ArrayList，构建可变节点/边列表
import java.util.ArrayList;
// 引入 LinkedHashMap，保持 Map 字段插入顺序（序列化给前端时字段稳定）
import java.util.LinkedHashMap;
// 引入 List 接口，存放节点/边集合
import java.util.List;
// 引入 Map 接口，承载图数据的 JSON 结构
import java.util.Map;
// 引入 CompletableFuture，把同步 Bolt 调用包装成异步
import java.util.concurrent.CompletableFuture;
// 引入 Executors 工具类（当前未直接使用，保留给线程池扩展）
import java.util.concurrent.Executors;

/**
 * 主题图裁剪服务（核心）。
 *
 * 三种图：
 *   1) cropByTopic(topicId)         —— 主题大图（workspace = topicId 的 Neo4j 子图）
 *   2) cropBySubTopic(topicId, subId)—— 子主题子图（暂等同主题大图 + 子主题标过滤）
 *   3) cropByQaTrace(qaTrace)        —— 问答路径图（仅含 trace 里出现过的节点 + 关系）
 *
 * 返回 Map 字段（前端统一消费）：
 *   {
 *     "ok": true,
 *     "nodes": [{"id":"...", "label":"...", "labels":["...", "..."], "properties":{...}}, ...],
 *     "edges": [{"source":"...", "target":"...", "type":"...", "properties":{...}}, ...],
 *     "stats": {"node_count":N,"edge_count":M},
 *     "workspace": "topic_xxx",
 *     "source": "lightrag"   // 告诉前端值从哪儿来
 *   }
 */
// @Service：让 Spring 扫描注册为单例 Bean，供 Controller 依赖注入
@Service
// 声明公共类 TopicGraphCropService
public class TopicGraphCropService {
// 类体开始的花括号，标记类作用域起点

    // 创建本类专属的 SLF4J Logger（static final：类级别唯一，日志带类名前缀）
    private static final Logger log = LoggerFactory.getLogger(TopicGraphCropService.class);
    // 日志字段声明结束

    /**
     * BASE_LABEL —— LightRAG 真正写 Neo4j 时用的那一个"主 label"。
     *
     * 为什么需要它：LightRAG 的 Neo4jStorage 在构造时用 workspace 作为 label 名，
     * 我们的 lightrag 容器设了环境变量 WORKSPACE=all_topics（见 docker-compose.yml），
     * 所以所有实体节点的主 label 都是 `all_topics`。
     *
     * 本常量在这里只用于"兜底 MATCH"与日志；真正的切片靠 topic_<id> / sub_<id> 额外 label。
     * 可通过 lightrag.base-label 覆盖（换部署环境时用）。
     */
    // 字段：LightRAG 的 Neo4j 主 label，不可变（final），构造器注入赋值
    private final String baseLabel;
    // 字段声明结束

    /** 调 Neo4j 接口时的默认最大节点数（防 Neo4j 性能炸）。 */
    // 字段：默认节点数上限，final 保证构造后不被篡改
    private final int defaultMaxNodes;
    // 字段声明结束

    /** Neo4j 客户端（直接 Bolt 直连，不经 LightRAG HTTP）。 */
    // 字段：Neo4j Bolt 客户端引用，final 由构造器注入保证线程安全
    private final Neo4jClient neo4j;
    // 字段声明结束

    /**
     * 构造器注入（：去掉了 baseUrl + WebClient，全部走 Neo4j 直连）。
     */
    // 声明公共构造器，Spring 自动按参数类型注入依赖
    public TopicGraphCropService(
    // 参数列表开始
    // 参数 1：Neo4j 客户端（容器里的单例 Bean）
            Neo4jClient neo4j,
    // 参数 2：从配置读 baseLabel，缺省 all_topics
            @Value("${lightrag.base-label:all_topics}") String baseLabel,
    // 参数 3：从配置读默认节点上限，缺省 1000
            @Value("${lightrag.graph-max-nodes:1000}") int defaultMaxNodes) {
    // 构造器参数列表结束，方法体开始
        // 保存 Neo4j 客户端引用到实例字段
        this.neo4j = neo4j;
        // 防御：baseLabel 为空时回退到 LightRAG 默认的 all_topics
        this.baseLabel = (baseLabel == null || baseLabel.isBlank()) ? "all_topics" : baseLabel;
        // 保存默认节点上限
        this.defaultMaxNodes = defaultMaxNodes;
        // 打初始化日志，方便排查配置是否生效（直连模式标识）
        log.info("[TopicGraphCropService] init baseLabel={} defaultMaxNodes={} (direct Neo4j)",
        // 日志第二个参数换行续写（多参数排版）
                this.baseLabel, defaultMaxNodes);
    // 构造器方法体结束
    }
    // 构造器声明结束

    /**
     * cropByTopic —— 拿某主题的 Neo4j 子图（topic_<topicId> label，整主题大图）。
     *
     * 实现：直接调 Neo4jClient.samplePrunedByTopicLabel(baseLabel, topicId, null, ...)，
     *       subTopicId=null 表示"只按主题 label 切"，不做子主题二次过滤。
     *
     * @param topicId    主题 id（= Neo4j 额外 label 后缀，topic_<id>）
     * @param maxDepth   （保留字段；视图层用 k-core 剪枝代替 BFS 深度）
     * @param maxNodes   节点上限（默认 1000）
     * @return 标准化图数据 { nodes, edges, stats, workspace, source }
     */
    // 公共方法：返回 Mono 异步流，拿主题大图
    public Mono<Map<String, Object>> cropByTopic(String topicId, Integer maxDepth, Integer maxNodes) {
    // 方法体开始
        // 节点上限防御：null 用默认值，超大值 clamp 到 5000（防一次 Bolt 拉爆内存）
        int nodes = (maxNodes == null || maxNodes < 1) ? defaultMaxNodes : Math.min(maxNodes, 5000);
        // 局部变量声明结束
        // 用 Neo4j label 切片（topic_<id>）比按 sub_topic_id 属性快 10x+
        // wrapBlocking：Bolt 同步调用扔进 ForkJoinPool，避免卡死 WebFlux 的 event loop
        return wrapBlocking(() -> neo4j.samplePrunedByTopicLabel(baseLabel, topicId, null, nodes, 1))
        // return 语句换行续写，开始链式操作
                // 读成功 → 补元数据（workspace/view_kind/topic_id）给前端
                .map(g -> decorate(g, topicId, "topic", null))
                // 链式调用续行
                // Neo4j 挂了也不能让前端白屏：降级成 ok=false 的空图
                .onErrorResume(e -> Mono.just(errorResult(topicId, e.getMessage())));
    // 返回语句结束
    }
    // 方法体结束

    /**
     * cropBySubTopic —— 拿某子主题的子图。
     *
     * 实现：Neo4jClient.samplePrunedByTopicLabel(baseLabel, topicId, subTopicId, ...)，
     *           即 `MATCH (n:`topic_xxx`) WHERE n:`sub_yyy`` —— 主题 label ∩ 子主题 label。
     *           子主题 label 由 IngestService 抽取后打上。
     *
     * minDegree 用 1 而不是主题大图的 2（用户反馈"子图渲染出来但太空"）：
     *   - k-core 剪枝的语义是"迭代删掉度数 < 阈值的节点"。
     *   - 主题大图传 2：把只有一条边的"叶子实体"也剪掉，留下连通核心，视觉上是一个稠密团，
     *     适合几百个节点的主题总览。
     *   - 子图恰恰相反：一个子主题往往只由 1~3 篇文档支撑，实体本来就不多（实测 24 / 42），
     *     再按 k-core≥2 剪，会连锁反应把整张图剪到只剩 4 / 3 个节点 ——
     *     用户看到的就是"点了子图却几乎什么都没有"。
     *   - 所以子图传 1：只剪掉**真正的游离孤立点**（度=0，一条边都没有的实体），
     *     既满足用户"剪裁掉游离节点关系"的要求，又不误伤只有一条边的实体。
     *
     * @param topicId    父主题 id
     * @param subTopicId 子主题 id（null/空串 → 退化成主题大图）
     */
    // 公共方法：拿子主题子图，参数同上但多一个 subTopicId
    public Mono<Map<String, Object>> cropBySubTopic(String topicId, String subTopicId,
    // 参数过多换行续写
                                                    Integer maxDepth, Integer maxNodes) {
    // 参数列表结束，方法体开始
        // 节点上限防御逻辑与 cropByTopic 一致（null→默认，超大 clamp 5000）
        int nodes = (maxNodes == null || maxNodes < 1) ? defaultMaxNodes : Math.min(maxNodes, 5000);
        // 子主题 id 清洗：null/空白 → null（退化成主题大图），否则 trim 掉首尾空格
        String sub = (subTopicId == null || subTopicId.isBlank()) ? null : subTopicId.trim();
        // 子图 minDegree=1：只剪游离孤立点（详见方法注释）
        // wrapBlocking 包装同步 Bolt 调用为响应式，sub 为 null 时等同主题大图
        return wrapBlocking(() -> neo4j.samplePrunedByTopicLabel(baseLabel, topicId, sub, nodes, 1))
        // return 续行
                // 成功后补元数据；视图类型按是否有子主题区分，方便前端识别
                .map(g -> decorate(g, topicId, sub == null ? "topic" : ("sub_topic:" + safeId(sub)), sub))
                // 链式续行
                // 出错兜底：返回 ok=false 的空图而不是抛 5xx
                .onErrorResume(e -> Mono.just(errorResult(topicId, e.getMessage())));
    // 返回语句结束
    }
    // 方法体结束

    /**
     * cropByQaTrace —— 拿问答路径图。
     *
     * 输入：trace = {
     *   "entity_ids":   ["Alice", "Bob", ...],     // LightRAG 答案里提到的实体名
     *   "relation_ids": ["Alice|REL|Bob", ...]     // 形如 source_id|REL|target_id
     * }
     *
     * 思路：先调 cropByTopic 拿全图，然后只保留 trace 提到的节点和关系。
     *
     * @param topicId 主题 id（限定 Neo4j label）
     * @param trace   qa_trace 表回写的 entity_ids + relation_ids
     */
    // 公共方法：问答路径图，在全图基础上按 trace 过滤
    public Mono<Map<String, Object>> cropByQaTrace(String topicId, Map<String, Object> trace) {
    // 方法体开始
        // 先复用 cropByTopic 拿主题全图，再用 map 做内存过滤
        return cropByTopic(topicId, null, null).map(g -> {
        // lambda 体开始（对图数据 g 过滤）
            // 防御：全图或 trace 为空时直接原样返回
            if (g == null || trace == null) return g;
            // if 语句结束

            // 告诉编译器强制转换安全，消除unchecked警告
            @SuppressWarnings("unchecked")
            // 取出 trace 里的实体名列表，缺省为空列表
            List<String> entityIds = (List<String>) trace.getOrDefault("entity_ids", new ArrayList<>());
            // 变量声明结束
            // 同样抑制 unchecked 警告
            @SuppressWarnings("unchecked")
            // 取出 trace 里的关系 id 列表，缺省为空列表
            List<String> relationIds = (List<String>) trace.getOrDefault("relation_ids", new ArrayList<>());
            // 变量声明结束

            // entityIds → HashSet 加速查找
            // 构建实体名 HashSet，contains 查找 O(1)（List 是 O(n)）
            java.util.Set<String> entSet = new java.util.HashSet<>(entityIds);
            // 变量声明结束
            // relationIds 形如 "source|REL|target" → 来源键 + 目标键都要保留（方向无关）
            // 同时存 "src|tgt" 和 "tgt|src"
            // 构建关系两端键值对集合
            java.util.Set<String> relPairs = new java.util.HashSet<>();
            // 变量声明结束
            // 遍历每条 relation id，解析出 src/tgt 两端
            for (String r : relationIds) {
            // 循环体开始
                // 空元素跳过，防止 NPE
                if (r == null) continue;
                // 跳过语句结束
                // 找第一个 '|' 的位置（src|REL 的分界）
                int first = r.indexOf('|');
                // 找最后一个 '|' 的位置（REL|tgt 的分界，兼容 REL 里含 | 的情况）
                int last = r.lastIndexOf('|');
                // 格式非法（无分隔或分隔顺序错）则跳过
                if (first < 0 || last <= first) continue;
                // 非法格式跳过语句结束
                // 截取源实体名（第一个 | 之前）
                String src = r.substring(0, first);
                // 截取目标实体名（最后一个 | 之后）
                String tgt = r.substring(last + 1);
                // 正方向键入集合
                relPairs.add(src + "|" + tgt);
                // 反方向键也入集合（边匹配时方向无关）
                relPairs.add(tgt + "|" + src);
            // 循环体结束
            }
            // for 循环声明结束

            // 抑制 unchecked 警告（从 Map 强转节点列表）
            @SuppressWarnings("unchecked")
            // 从全图里取节点列表，缺省空列表
            List<Map<String, Object>> nodes = (List<Map<String, Object>>) g.getOrDefault("nodes", new ArrayList<>());
            // 变量声明结束
            // 抑制 unchecked 警告（从 Map 强转边列表）
            @SuppressWarnings("unchecked")
            // 从全图里取边列表，缺省空列表
            List<Map<String, Object>> edges = (List<Map<String, Object>>) g.getOrDefault("edges", new ArrayList<>());
            // 变量声明结束

            // 1) 先按 entity_ids 过滤节点 → 得"trace 涉及的实体集"
            // 记录被保留节点的 id 集合（后面补边要用）
            java.util.Set<String> inTraceNodes = new java.util.HashSet<>();
            // 变量声明结束
            // 待保留节点列表
            List<Map<String, Object>> keepNodes = new ArrayList<>();
            // 变量声明结束
            // 遍历全图节点做过滤
            for (Map<String, Object> n : nodes) {
            // 循环体开始
                // 取节点 id（转字符串防 null）
                String nid = String.valueOf(n.getOrDefault("id", ""));
                // 变量声明结束
                // 该节点 id 在 trace 实体集合里则保留
                if (entSet.contains(nid)) {
                // if 体开始
                    // 节点加入保留列表
                    keepNodes.add(n);
                    // 同时记入 inTrace 集合
                    inTraceNodes.add(nid);
                // if 体结束
                }
                // if 语句结束
            // 循环体结束
            }
            // for 循环声明结束
            // 2) trace 中的边：两端都在节点集里
            // 待保留边列表
            List<Map<String, Object>> keepEdges = new ArrayList<>();
            // 变量声明结束
            // 遍历全图边，按 relPairs 匹配保留
            for (Map<String, Object> e : edges) {
            // 循环体开始
                // 取边源端 id
                String src = String.valueOf(e.getOrDefault("source", ""));
                // 变量声明结束
                // 取边目标端 id
                String tgt = String.valueOf(e.getOrDefault("target", ""));
                // 变量声明结束
                // "src|tgt" 组合键在 trace 关系集合里则保留
                if (relPairs.contains(src + "|" + tgt)) {
                // if 体开始
                    // 边加入保留列表
                    keepEdges.add(e);
                // if 体结束
                }
                // if 语句结束
            // 循环体结束
            }
            // for 循环声明结束
            // 3) 显式保留"trace 节点之间的连边"（即使 LLM 没在 answer 里说）
            //    这样 AI 走过的图看起来更"成图"，而不是孤立点
            // 记录已保留边的组合键集合（防重复添加）
            java.util.Set<String> keptEdgeKeys = new java.util.HashSet<>();
            // 变量声明结束
            // 遍历已保留边，登记它们的组合键
            for (Map<String, Object> e : keepEdges) {
            // 循环体开始
                // 取已保留边的源端
                String src = String.valueOf(e.getOrDefault("source", ""));
                // 变量声明结束
                // 取已保留边的目标端
                String tgt = String.valueOf(e.getOrDefault("target", ""));
                // 变量声明结束
                // 正方向键登记
                keptEdgeKeys.add(src + "|" + tgt);
                // 反方向键登记
                keptEdgeKeys.add(tgt + "|" + src);
            // 循环体结束
            }
            // for 循环声明结束
            // 再遍历全图边，补齐 trace 节点之间漏掉的连边
            for (Map<String, Object> e : edges) {
            // 循环体开始
                // 取边源端 id
                String src = String.valueOf(e.getOrDefault("source", ""));
                // 变量声明结束
                // 取边目标端 id
                String tgt = String.valueOf(e.getOrDefault("target", ""));
                // 变量声明结束
                // 两端都是 trace 节点且这条边还没保留过 → 补进来（让路径图更连贯）
                if (inTraceNodes.contains(src) && inTraceNodes.contains(tgt)
                // if 条件过长换行续写
                        && !keptEdgeKeys.contains(src + "|" + tgt)) {
                // 条件结束，if 体开始
                    // 边加入保留列表
                    keepEdges.add(e);
                    // 登记组合键防重复
                    keptEdgeKeys.add(src + "|" + tgt);
                // if 体结束
                }
                // if 语句结束
            // 循环体结束
            }
            // for 循环声明结束

            // 把过滤后的节点列表写回结果 Map
            g.put("nodes", keepNodes);
            // 把过滤后的边列表写回结果 Map
            g.put("edges", keepEdges);
            // 标记数据来源为 qa_trace（前端区分视图）
            g.put("source", "qa_trace");
            // 新建有序 Map 承载统计信息
            Map<String, Object> stats = new LinkedHashMap<>();
            // 变量声明结束
            // 写入过滤后节点数
            stats.put("node_count", keepNodes.size());
            // 写入过滤后边数
            stats.put("edge_count", keepEdges.size());
            // 把统计信息写回结果 Map
            g.put("stats", stats);
            // 返回过滤后的图数据
            return g;
        // lambda 体结束
        });
        // map 调用结束，return 语句收尾
    }
    // 方法体结束

    /**
     * decorate —— 给图响应附带 topicId、视图类型、sub_topic_id 等元数据。
     * 把 Neo4jClient 返回的 节点/边字段名转成前端统一格式。
     */
    // 私有方法：给图数据补元数据字段
    private Map<String, Object> decorate(Map<String, Object> g, String topicId, String viewKind, String subTopicId) {
    // 方法体开始
        // 防御：传入 null 时新建空 Map，避免 NPE
        if (g == null) g = new LinkedHashMap<>();
        // if 语句结束
        // 标准化字段名：Neo4jClient 用 id/source/target/rel/relDesc/relKw；前端期望
        //   风格 {id, label, type, desc, src, fp} + {s, t, ds, kws, srcs, fps}
        // 这里透传 + 增加元数据
        // 写入清洗后的 workspace 名（供前端显示）
        g.put("workspace", safeWorkspace(topicId));
        // 写入视图类型（topic / sub_topic:xxx）
        g.put("view_kind", viewKind);
        // 写入主题 id
        g.put("topic_id", topicId);
        // 只有子主题视图才写 sub_topic_id 字段
        if (subTopicId != null) g.put("sub_topic_id", subTopicId);
        // if 语句结束
        // nodes 已经是 格式 {id, type, src, fp, descr, sub_topic_id}，前端 兼容
        // edges 已经是 格式 {source, rel, relDesc, relKw, target, ...}，前端 兼容
        // 返回补齐元数据后的图数据
        return g;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * errorResult —— 失败兜底（不让前端拿到 5xx 空白屏）。
     */
    // 私有方法：构造失败兜底响应
    private Map<String, Object> errorResult(String topicId, String err) {
    // 方法体开始
        // 新建有序 Map 作为响应体
        Map<String, Object> out = new LinkedHashMap<>();
        // 变量声明结束
        // ok=false + 空 nodes/edges：前端据此显示"图加载失败"而不是渲染崩溃
        // 标记失败
        out.put("ok", false);
        // 写入错误信息
        out.put("error", err);
        // 节点列表给空数组
        out.put("nodes", new ArrayList<>());
        // 边列表给空数组
        out.put("edges", new ArrayList<>());
        // 统计信息给零值（一行构造不可变 Map）
        out.put("stats", Map.of("node_count", 0, "edge_count", 0));
        // 写入清洗后的 workspace
        out.put("workspace", safeWorkspace(topicId));
        // 标记数据来源为 neo4j
        out.put("source", "neo4j");
        // 返回兜底响应
        return out;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * safeWorkspace —— 把 topicId 清洗成合法 LightRAG workspace 名。
     */
    // 静态工具方法：workspace 名清洗
    private static String safeWorkspace(String s) {
    // 方法体开始
        // 空值兜底返回默认 workspace 名
        if (s == null || s.isBlank()) return "workspace_default";
        // if 语句结束
        // 正则把非法字符（字母数字下划线连字符以外）替换成下划线
        return s.replaceAll("[^a-zA-Z0-9_\\-]", "_");
    // 返回语句结束
    }
    // 方法体结束

    /**
     * safeId —— 把任意 id 清洗成可安全拼字符串的形态（避免 log 注入）。
     */
    // 静态工具方法：id 清洗（防日志注入）
    private static String safeId(String s) {
    // 方法体开始
        // null 直接给空串
        if (s == null) return "";
        // if 语句结束
        // 同样用白名单正则替换非法字符
        return s.replaceAll("[^a-zA-Z0-9_\\-]", "_");
    // 返回语句结束
    }
    // 方法体结束

    /**
     * wrapBlocking —— 把 Neo4jClient 同步方法包装为 Mono。
     * 用 CompletableFuture.supplyAsync 扔到 ForkJoinPool 异步执行，避免阻塞 Netty event loop。
     *
     * @param supplier 同步调用
     * @param <T>      返回类型
     */
    // 静态泛型方法：同步调用包装成响应式 Mono
    private static <T> Mono<T> wrapBlocking(java.util.function.Supplier<T> supplier) {
    // 方法体开始
        // 把 supplier 提交到 ForkJoinPool 公共池异步执行，拿到 Future
        CompletableFuture<T> fut = CompletableFuture.supplyAsync(supplier);
        // 变量声明结束
        // 把 Future 适配成 Mono（完成后发射结果，不阻塞调用线程）
        return Mono.fromFuture(fut);
    // 返回语句结束
    }
    // 方法体结束
// 类体结束的花括号
}
