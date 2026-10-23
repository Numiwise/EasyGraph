// 声明包名，指定类所属的包路径
package com.lightrag.easygraph.controller;

/*
 * ============================================================================
 * AdminLogController —— "运行台账 / 可观测性" 统一查询入口
 * ============================================================================
 *
 * 为什么要这个类？
 * ----------------------------------------------------------------------------
 * 用户需求原文：
 *   "你的首页没有日志入口，我记得应用有日志相关内容，记录各种各样的数据。
 *    其实就是数据库聚合的各种台账，进度情况，管线工作情况等。要有入口进入，
 *    然后里面可以各种跳转看到。"
 *
 * 关键判断：本系统**没有**独立的 logging 中间件（没有 ELK、没有 Loki），
 * 也没有 `easygraph_log` 这种"日志表"。真正被持久化下来、值得给用户看的
 * "日志"，其实是散落在业务表里的四类**台账**：
 *
 *   1) ingest_track   —— 上传/抽取流水线的进度账本（含 stage 事件流 events）
 *   2) topic_file     —— 每篇文档的抽取结果账本（状态 / 实体数 / 关系数 / 提示词快照）
 *   3) qa_trace       —— 每次问答的检索路径快照（命中实体 / 关系 / chunk）
 *   4) conversation   —— 会话账本（标题 / 模式 / 状态）
 *
 * 因此本控制器的做法是：**不新建表**，把这四张表在读取时"投影"成同一种
 * 行结构（row schema），再按时间倒序合并。这样：
 *   - 前端只需要一个列表视图，就能看到"系统这一段时间到底干了什么"
 *   - 点击任意一行可以继续跳转到该行对应的实体详情（主题 / 文档 / 问答追溯）
 *   - 不需要为"打日志"再引入一套写入链路（避免和业务数据双写不一致）
 *
 * ----------------------------------------------------------------------------
 * 统一行结构（前端 AdminLogsView.vue 依赖的契约）
 * ----------------------------------------------------------------------------
 *   {
 *     id         : String   台账主键（trk_xxx / uuid / 数字 id）
 *     createdAt  : Instant  这一行"发生时间"（不同台账取不同列，见各 mapper 方法）
 *     level      : String   INFO / WARN / ERROR（前端按它上色）
 *     module     : String   ingest / extract / qa / conversation
 *     event      : String   该模块内的子事件（ingest=stage，extract=status，qa=mode）
 *     topicId    : String   归属主题 id（可点击跳 /topic/{id}）
 *     topicTitle : String   主题中文名（方便人读，前端可空）
 *     docId      : String   LightRAG 侧文档 id（仅 extract 有）
 *     message    : String   一句话摘要（列表列）
 *     durationMs : Long     耗时（仅 ingest 能算：updatedAt - createdAt）
 *     tokensIn   : Long     暂无真实 token 计量 → 恒为 null（不编造数据）
 *     tokensOut  : Long     同上
 *     requestId  : String   可"追溯"的 id（ingest=trk_xxx，qa=qa_trace.id）
 *     payload    : String   JSON 原文（详情抽屉里展开看）
 *   }
 *
 * ----------------------------------------------------------------------------
 * 对外接口
 * ----------------------------------------------------------------------------
 *   GET /api/admin/log                  列表（支持 module/event/level/keyword/topicId/fromMs/toMs/limit）
 *   GET /api/admin/log/stats            汇总（数量 + 按 module/event 分组）
 *   GET /api/admin/log/{id}             单条详情（自动按 id 在四张表里探测）
 *   GET /api/admin/log/trace/{rid}      按 requestId 展开成事件时间线（ChunkTraceView 用）
 *
 * ----------------------------------------------------------------------------
 * 为什么路径必须带 /api 前缀？
 * ----------------------------------------------------------------------------
 *   frontend/nginx.conf 里只写了 `location /api/ { proxy_pass http://backend:11450; }`，
 *   其它路径一律走 SPA 的 try_files 回落到 index.html。所以后端接口如果注册成
 *   `/admin/log`（不带 /api），请求会打到 nginx 静态目录、返回 HTML，
 *   前端 `.json()` 直接解析失败。这是一个很容易踩的坑。
 *
 * ============================================================================
 */

// 导入 QueryWrapper 类，用于 MyBatis Plus 查询条件构造
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
// 导入 TypeReference 类，用于 Jackson 泛型类型引用
import com.fasterxml.jackson.core.type.TypeReference;
// 导入 ObjectMapper 类，用于 JSON 序列化/反序列化
import com.fasterxml.jackson.databind.ObjectMapper;
// 导入 Conversation 领域模型类
import com.lightrag.easygraph.domain.Conversation;
// 导入 IngestTrack 领域模型类
import com.lightrag.easygraph.domain.IngestTrack;
// 导入 PipelineRun 领域模型类
import com.lightrag.easygraph.domain.PipelineRun;
// 导入 QaTrace 领域模型类
import com.lightrag.easygraph.domain.QaTrace;
// 导入 ServiceLog 领域模型类
import com.lightrag.easygraph.domain.ServiceLog;
// 导入 Topic 领域模型类
import com.lightrag.easygraph.domain.Topic;
// 导入 TopicFile 领域模型类
import com.lightrag.easygraph.domain.TopicFile;
// 导入 ConversationMapper 接口，用于操作 conversation 表
import com.lightrag.easygraph.repository.mapper.ConversationMapper;
// 导入 IngestTrackMapper 接口，用于操作 ingest_track 表
import com.lightrag.easygraph.repository.mapper.IngestTrackMapper;
// 导入 PipelineRunMapper 接口，用于操作 pipeline_run 表
import com.lightrag.easygraph.repository.mapper.PipelineRunMapper;
// 导入 QaTraceMapper 接口，用于操作 qa_trace 表
import com.lightrag.easygraph.repository.mapper.QaTraceMapper;
// 导入 ServiceLogMapper 接口，用于操作 service_log 表
import com.lightrag.easygraph.repository.mapper.ServiceLogMapper;
// 导入 SubTopicMapper 接口，用于操作 sub_topic 表
import com.lightrag.easygraph.repository.mapper.SubTopicMapper;
// 导入 TopicFileMapper 接口，用于操作 topic_file 表
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// 导入 TopicMapper 接口，用于操作 topic 表
import com.lightrag.easygraph.repository.mapper.TopicMapper;
// 导入 Logger 接口，用于日志记录
import org.slf4j.Logger;
// 导入 LoggerFactory 类，用于创建 Logger 实例
import org.slf4j.LoggerFactory;
// 导入 GetMapping 注解，标记 GET 请求映射
import org.springframework.web.bind.annotation.GetMapping;
// 导入 PathVariable 注解，标记路径变量
import org.springframework.web.bind.annotation.PathVariable;
// 导入 PostMapping 注解，标记 POST 请求映射
import org.springframework.web.bind.annotation.PostMapping;
// 导入 RequestBody 注解，标记请求体
import org.springframework.web.bind.annotation.RequestBody;
// 导入 RequestMapping 注解，标记请求映射
import org.springframework.web.bind.annotation.RequestMapping;
// 导入 RequestParam 注解，标记请求参数
import org.springframework.web.bind.annotation.RequestParam;
// 导入 RestController 注解，标记 REST 控制器
import org.springframework.web.bind.annotation.RestController;

// 导入 Instant 类，用于时间戳表示
import java.time.Instant;
// 导入 ArrayList 类，用于动态数组
import java.util.ArrayList;
// 导入 Comparator 接口，用于比较器
import java.util.Comparator;
// 导入 HashMap 类，用于哈希映射
import java.util.HashMap;
// 导入 LinkedHashMap 类，用于有序映射
import java.util.LinkedHashMap;
// 导入 List 接口，用于列表集合
import java.util.List;
// 导入 Map 接口，用于键值对集合
import java.util.Map;

/**
 * 运行台账聚合控制器（只读）。
 *
 * 设计原则：**只读、无状态、不写库**。
 * 它不产生新数据，只是把已有四张业务表"翻译"成统一的日志行。
 */
// 使用 RestController 注解标记为 REST 控制器，Spring 自动注册为处理器
@RestController
// 使用 RequestMapping 注解定义控制器的基础路径为 /api/admin/log
@RequestMapping("/api/admin/log")
// 声明公共类 AdminLogController，提供日志台账相关 API
public class AdminLogController {

// 声明日志记录器，用于输出日志信息
    private static final Logger log = LoggerFactory.getLogger(AdminLogController.class);

    /** JSON 工具：events / chunks 这些列都是 JSON 文本，要手工解析。 */
    private static final ObjectMapper OM = new ObjectMapper();

    // 依赖注入：IngestTrackMapper 用于操作 ingest_track 表（上传/抽取流水线的进度账本）
    private final IngestTrackMapper ingestTrackMapper;
    // 依赖注入：TopicFileMapper 用于操作 topic_file 表（每篇文档的抽取结果账本）
    private final TopicFileMapper topicFileMapper;
    // 依赖注入：QaTraceMapper 用于操作 qa_trace 表（每次问答的检索路径快照）
    private final QaTraceMapper qaTraceMapper;
    // 依赖注入：ConversationMapper 用于操作 conversation 表（会话账本）
    private final ConversationMapper conversationMapper;
    // 依赖注入：TopicMapper 用于操作 topic 表（主题信息）
    private final TopicMapper topicMapper;
    // 依赖注入：ServiceLogMapper 用于操作 service_log 表（外部服务推送的日志）
    private final ServiceLogMapper serviceLogMapper;
    /** 抽取进度来源（pipeline_run.ref_id = topic_file.id）。 */
    private final PipelineRunMapper pipelineRunMapper;
    /** 子主题名（抽取日志行的 subTopicTitle 用）。 */
    private final SubTopicMapper subTopicMapper;

    // 通过构造函数注入所有必需的 Mapper 依赖
    public AdminLogController(IngestTrackMapper ingestTrackMapper,
                              // 构造参数续行：抽取流水线进度账本 Mapper
                              TopicFileMapper topicFileMapper,
                              // 构造参数续行：文档抽取结果账本 Mapper
                              QaTraceMapper qaTraceMapper,
                              // 构造参数续行：问答检索路径快照 Mapper
                              ConversationMapper conversationMapper,
                              // 构造参数续行：会话账本 Mapper
                              TopicMapper topicMapper,
                              // 构造参数续行：主题表 Mapper，用于补 topicTitle
                              ServiceLogMapper serviceLogMapper,
                              // 构造参数续行：外部服务推送日志 Mapper
                              PipelineRunMapper pipelineRunMapper,
                              // 构造参数续行：管线运行表 Mapper，用于算抽取进度
                              SubTopicMapper subTopicMapper) {
        // 将注入的 ingestTrackMapper 赋值给字段
        this.ingestTrackMapper = ingestTrackMapper;
        // 将注入的 topicFileMapper 赋值给字段
        this.topicFileMapper = topicFileMapper;
        // 将注入的 qaTraceMapper 赋值给字段
        this.qaTraceMapper = qaTraceMapper;
        // 将注入的 conversationMapper 赋值给字段
        this.conversationMapper = conversationMapper;
        // 将注入的 topicMapper 赋值给字段
        this.topicMapper = topicMapper;
        // 将注入的 serviceLogMapper 赋值给字段
        this.serviceLogMapper = serviceLogMapper;
        // 将注入的 pipelineRunMapper 赋值给字段
        this.pipelineRunMapper = pipelineRunMapper;
        // 将注入的 subTopicMapper 赋值给字段
        this.subTopicMapper = subTopicMapper;
        // 结束构造器：八个 Mapper 全部注入完毕，控制器变为只读查询入口
    }

    /**
     * POST /api/admin/log/ingest —— 接收外部服务（llm-service）推来的日志。
     *
     * 为什么需要这个端点？
     *   其它日志端点都是"把已有业务表翻译成日志行"，只能反映业务动作。
     *   Python 侧的运行信息（工作流节点耗时、报错栈）没有表可投影，
     *   而排查问题时最需要的恰恰是这些。
     *
     * 请求体有两种形态（都接受）：
     *   单条：{"service":"llm-service","module":"chat","event":"rerank","level":"INFO","message":"..."}
     *   批量：[ {...}, {...} ]
     *
     * 响应：{ok, accepted, rejected}
     *   rejected >0 时仍返 200（部分失败不该让发送方无限重试），
     *   失败原因写进服务端日志。
     */
    // 使用 PostMapping 注解定义 POST 请求的端点，接收外部服务推送的日志
    @PostMapping("/ingest")
    // 定义公共方法 ingest，接收请求体并返回处理结果
    public Map<String, Object> ingest(@RequestBody Object payload) {
        // 创建空的列表用于存储日志条目
        List<Map<String, Object>> items = new ArrayList<>();
        // 如果 payload 是 List 类型，遍历并添加到 items
        if (payload instanceof List<?> l) {
            // 逐条检查元素类型：只收 Map 形态的日志对象
            for (Object o : l) {
                // 元素确实是 Map 才收进待写列表，其它类型直接丢弃
                if (o instanceof Map<?, ?> m) items.add((Map<String, Object>) m);
            // 结束 for 循环：批量日志已展开
            }
        // 如果 payload 是 Map 类型，直接添加到 items
        } else if (payload instanceof Map<?, ?> m) {
            // 单条日志：包成单元素列表，后续逻辑与批量共用
            items.add((Map<String, Object>) m);
        // 结束 if-else 分支：payload 形态判定完成
        }

        // 初始化接受和拒绝计数器
        int accepted = 0;
        // 拒绝计数：格式非法或写库失败的条目数
        int rejected = 0;
        // 遍历每个日志条目进行处理
        for (Map<String, Object> item : items) {
            // try 包裹单条处理：一条失败只记 rejected，不影响其它条目
            try {
                // 创建 ServiceLog 实体用于存储日志
                ServiceLog sl = new ServiceLog();
                // 设置服务名称，默认为 llm-service
                sl.setService(str(item.get("service"), "llm-service"));
                // 设置模块名称
                sl.setModule(str(item.get("module"), null));
                // 设置事件名称
                sl.setEvent(str(item.get("event"), null));
                // 设置日志级别，默认为 INFO
                sl.setLevel(str(item.get("level"), "INFO"));
                // 设置日志消息
                sl.setMessage(str(item.get("message"), null));
                // 设置主题 ID，兼容下划线和驼峰命名
                sl.setTopicId(str(item.get("topic_id"), str(item.get("topicId"), null)));
                // 设置文档 ID，兼容下划线和驼峰命名
                sl.setDocId(str(item.get("doc_id"), str(item.get("docId"), null)));
                // 设置请求 ID，兼容下划线和驼峰命名
                sl.setRequestId(str(item.get("request_id"), str(item.get("requestId"), null)));
                // 设置耗时（毫秒），兼容下划线和驼峰命名
                sl.setDurationMs(intOf(item.get("duration_ms"), intOf(item.get("durationMs"), null)));
                // payload：剩下的字段整体序列化，不丢信息
                Map<String, Object> extra = new LinkedHashMap<>(item);
                // 移除已单独处理的字段
                extra.remove("service");
                // 移除 module：已落到独立列，无需进 payload
                extra.remove("module");
                // 移除 event：已落到独立列
                extra.remove("event");
                // 移除 level：已落到独立列
                extra.remove("level");
                // 移除 message：已落到独立列
                extra.remove("message");
                // 移除 topic_id：已落到 topic_id 列
                extra.remove("topic_id");
                // 移除 doc_id：已落到 doc_id 列
                extra.remove("doc_id");
                // 移除 request_id：已落到 request_id 列
                extra.remove("request_id");
                // 移除 duration_ms：已落到 duration_ms 列
                extra.remove("duration_ms");
                // 如果 extra 不为空，序列化为 JSON 存储
                sl.setPayload(extra.isEmpty() ? null : writeJson(extra));
                // 时间：优先用发送方给的 created_at，否则用入库时间
                sl.setCreatedAt(instantOf(item.get("created_at"), str(item.get("createdAt"), null)));
                // 插入数据库
                serviceLogMapper.insert(sl);
                // 接受计数加一
                accepted++;
            // 捕获异常：单条日志格式非法 / 写库失败，转成 rejected 计数
            } catch (Exception e) {
                // 拒绝计数加一
                rejected++;
                // 记录警告日志
                log.warn("[AdminLogController] ingest 单条失败: {}", e.getMessage());
            // 结束 catch 块：本条失败已计数
            }
        // 结束 for 循环：所有推送日志已尝试入库
        }

        // 构造响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 统一返回 ok=true：部分失败也用 accepted/rejected 表达
        resp.put("ok", true);
        // 返回成功入库条数
        resp.put("accepted", accepted);
        // 返回被拒条数，发送方可据此排查格式
        resp.put("rejected", rejected);
        // 返回响应
        return resp;
        // 结束 ingest 方法体：外部日志已批量落库
    }

    // ========================================================================
    // 1) 列表：四张台账合并
    // ========================================================================

    /**
     * 台账列表。
     *
     * 参数全部可选；空 = 不限制。
     *
     * @param module  模块过滤：ingest / extract / qa / conversation
     * @param event   事件过滤（模块内的子事件，如 stage=done、status=extracted）
     * @param level   INFO / WARN / ERROR
     * @param keyword 关键字（在 message / payload / filename / question 里做忽略大小写包含匹配）
     * @param topicId 只看某个主题
     * @param fromMs  起始时间（epoch 毫秒，含）
     * @param toMs    结束时间（epoch 毫秒，含）
     * @param limit   最多返回多少行（默认 200，硬上限 1000）
     */
    // 使用 GetMapping 注解定义 GET 请求的端点，返回台账列表
    @GetMapping
    // 定义公共方法 list，接收多个可选的查询参数
    public Map<String, Object> list(@RequestParam(required = false) String module,
                                    // 从查询参数中提取 event 字段（可选）
                                    @RequestParam(required = false) String event,
                                    // 从查询参数中提取 level 字段（可选）
                                    @RequestParam(required = false) String level,
                                    // 从查询参数中提取 keyword 字段（可选）
                                    @RequestParam(required = false) String keyword,
                                    // 从查询参数中提取 topicId 字段（可选）
                                    @RequestParam(required = false) String topicId,
                                    // 从查询参数中提取 fromMs 字段（可选）
                                    @RequestParam(required = false) Long fromMs,
                                    // 从查询参数中提取 toMs 字段（可选）
                                    @RequestParam(required = false) Long toMs,
                                    // 从查询参数中提取 limit 字段，默认值为 200
                                    @RequestParam(defaultValue = "200") int limit) {

        // 计算实际返回数量上限（1 到 1000 之间）
        int cap = Math.max(1, Math.min(limit, 1000));

        // 主题 id → 中文名 的字典。一次查全量（主题数量级很小），避免逐行 N+1 查询。
        Map<String, String> topicNames = loadTopicNames();

        // 每张表先各自取"最近的 cap 条"，再合并排序。这样做的好处：
        // 单表不会被另一张表的高频数据挤掉，同时总量可控。
        List<Map<String, Object>> rows = new ArrayList<>();
        // 添加 ingest 台账行
        rows.addAll(readIngest(cap, topicNames));
        // 添加 extract 台账行
        rows.addAll(readExtract(cap, topicNames));
        // 添加 qa 台账行
        rows.addAll(readQa(cap, topicNames));
        // 添加 conversation 台账行
        rows.addAll(readConversations(cap, topicNames));
        // 添加 service_log 台账行
        rows.addAll(readServiceLog(cap));

        // 过滤 + 排序 + 截断
        List<Map<String, Object>> filtered = new ArrayList<>();
        // 遍历所有行，应用过滤条件
        for (Map<String, Object> r : rows) {
            // 不满足任一过滤条件就跳过该行（matches 内部逐个条件判断）
            if (!matches(r, module, event, level, keyword, topicId, fromMs, toMs)) continue;
            // 命中过滤条件，加入结果集
            filtered.add(r);
        // 结束 for 循环：过滤完成
        }
        // 按时间戳倒序排序
        filtered.sort(Comparator.comparingLong((Map<String, Object> r) -> tsOf(r)).reversed());
        // 截断到上限数量
        if (filtered.size() > cap) {
            // 只保留最新的 cap 条，避免一次返回过多行
            filtered = new ArrayList<>(filtered.subList(0, cap));
        // 结束 if 块：截断完成
        }

        // 把内部字段（_ts / _createdAt）去掉再返回：前端不需要，也不该看到实现细节
        for (Map<String, Object> r : filtered) {
            // 移除排序用的内部时间戳字段
            r.remove("_ts");
            // 移除区间过滤用的内部 Instant 字段
            r.remove("_createdAt");
        // 结束 for 循环：内部字段已清理
        }

        // 构造响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记查询成功
        resp.put("ok", true);
        // 返回本次结果行数
        resp.put("count", filtered.size());
        // 返回台账行数组，前端按契约逐列渲染
        resp.put("rows", filtered);
        // 返回响应
        return resp;
        // 结束 list 方法体：四类台账已合并、过滤、排序、截断
    }

    // ========================================================================
    // 2) 汇总
    // ========================================================================

    /**
     * 台账汇总（给 AdminStatsView 的 3 张卡 + 分组表）。
     *
     * 诚实原则：这里**不编造** token 数。本系统目前没有逐次记录 LLM token 用量，
     * 所以 tokensIn/tokensOut 恒为 null，llmTokenSum 也恒为 0。
     * 前端 AdminStatsView 已改成展示真实可得的指标。
     */
    // 使用 GetMapping 注解定义 GET 请求的端点，返回台账汇总统计
    @GetMapping("/stats")
    // 定义公共方法 stats，接收时间范围参数
    public Map<String, Object> stats(@RequestParam(required = false) Long fromMs,
                                     // 从查询参数中提取 toMs 字段（可选）
                                     @RequestParam(required = false) Long toMs) {

        // 加载主题名称映射
        Map<String, String> topicNames = loadTopicNames();

        // 合并所有台账行
        List<Map<String, Object>> all = new ArrayList<>();
        // 汇总口径不截断：一次性拉四类台账各 1000 条参与统计
        all.addAll(readIngest(1000, topicNames));
        // 追加文档抽取台账行
        all.addAll(readExtract(1000, topicNames));
        // 追加问答台账行
        all.addAll(readQa(1000, topicNames));
        // 追加会话台账行
        all.addAll(readConversations(1000, topicNames));

        // 按 module/event 分组累计：次数、总耗时、错误数
        // key = module + "\u0001" + event
        Map<String, long[]> group = new LinkedHashMap<>();
        // 全局错误行计数
        long errorCount = 0;
        // 近似 LLM 调用次数（问答 + 抽取各算一次）
        long llmCallCount = 0;

        // 遍历所有行进行统计
        for (Map<String, Object> r : all) {
            // 时间范围外的行不参与统计（fromMs/toMs 为空表示不限）
            if (!inRange((Instant) r.get("_createdAt"), fromMs, toMs)) continue;
            // 用不可见分隔符拼分组键，避免 module/event 里出现同字符
            String key = r.get("module") + "\u0001" + r.get("event");
            // cnt / totalMs / errCnt
            long[] agg = group.computeIfAbsent(key, k -> new long[3]);
            // 该分组行数 +1
            agg[0]++;
            // 取耗时字段（部分台账没有，可能为 null）
            Object dur = r.get("durationMs");
            // 只有数字型耗时才累加
            if (dur instanceof Number) agg[1] += ((Number) dur).longValue();
            // ERROR 级别的行单独计数
            if ("ERROR".equals(r.get("level"))) {
                // 分组内错误数 +1
                agg[2]++;
                // 全局错误数 +1
                errorCount++;
            // 结束 if 块：错误行统计完成
            }
            // "LLM 调用次数"口径：一次问答 + 一次文档抽取，各算一次模型调用
            String m = String.valueOf(r.get("module"));
            // qa 模块或抽取成功事件都视为一次模型调用
            if ("qa".equals(m) || ("extract".equals(m) && "extracted".equals(String.valueOf(r.get("event"))))) {
                // 累加近似调用次数
                llmCallCount++;
            // 结束 if 块：LLM 调用口径判断完成
            }
        // 结束 for 循环：所有行的统计累加完毕
        }

        // 构造按 module/event 分组的结果
        List<Map<String, Object>> byModuleEvent = new ArrayList<>();
        // 把聚合结果转成前端易渲染的行结构
        for (Map.Entry<String, long[]> e : group.entrySet()) {
            // 拆分复合键，恢复出 module 与 event
            String[] kv = e.getKey().split("\u0001", -1);
            // 取出该分组的计数数组
            long[] agg = e.getValue();
            // 单行结果对象
            Map<String, Object> row = new LinkedHashMap<>();
            // 模块名
            row.put("module", kv[0]);
            // 事件名（缺失给空串）
            row.put("event", kv.length > 1 ? kv[1] : "");
            // 该分组出现次数
            row.put("cnt", agg[0]);
            // 平均耗时（无样本时给 0，避免除零）
            row.put("avgMs", agg[0] == 0 ? 0 : agg[1] / agg[0]);
            // 该分组错误数
            row.put("errCnt", agg[2]);
            // 暂无真实计量
            row.put("totalTokens", 0);
            // 加入分组结果列表
            byModuleEvent.add(row);
        // 结束 for 循环：分组行全部生成
        }
        // 按次数倒序排序
        byModuleEvent.sort((a, b) -> Long.compare((Long) b.get("cnt"), (Long) a.get("cnt")));

        // 构造汇总统计
        Map<String, Object> summary = new LinkedHashMap<>();
        // 近似 LLM 调用次数
        summary.put("llmCallCount", llmCallCount);
        // token 总量：系统未逐次记录，恒为 0，不编造
        summary.put("llmTokenSum", 0);
        // 错误行总数
        summary.put("errorCount", errorCount);
        // 参与统计的台账总行数
        summary.put("totalRows", all.size());

        // 构造响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记查询成功
        resp.put("ok", true);
        // 汇总卡片数据
        resp.put("summary", summary);
        // 按 module/event 的分组表
        resp.put("byModuleEvent", byModuleEvent);
        // 返回响应
        return resp;
        // 结束 stats 方法体：数量、耗时、错误与分组统计已就绪
    }

    // ========================================================================
    // 3) 单条详情
    // ========================================================================

    /**
     * 单条详情。
     *
     * 因为四张表的主键风格不同（trk_ 前缀 / UUID / 雪花数字），
     * 这里不做"按前缀猜"，而是**按顺序探测**：哪张表查得到就返回哪张。
     * 数据量小、命中即返回，实际最多 4 次主键查询。
     */
    // 使用 GetMapping 注解定义 GET 请求的端点，返回单条台账详情
    @GetMapping("/{id}")
    // 定义公共方法 detail，接收路径参数 id
    public Map<String, Object> detail(@PathVariable String id) {
        // 加载主题名称映射
        Map<String, String> topicNames = loadTopicNames();

        // 按顺序在四张表中查找
        IngestTrack it = ingestTrackMapper.selectById(id);
        // 命中抽取台账：按 ingest 行结构返回
        if (it != null) {
            // 包成 {ok:true, entry:{...}} 的详情响应
            return okEntry(toIngestRow(it, topicNames, true));
        // 结束 if 块：ingest 台账命中
        }
        // 继续探测文档抽取台账
        TopicFile tf = topicFileMapper.selectById(id);
        // 命中抽取结果账本：按 extract 行结构返回
        if (tf != null) {
            // 返回文档抽取详情（含实体数、关系数、提示词快照）
            return okEntry(toExtractRow(tf, topicNames, true));
        // 结束 if 块：topic_file 台账命中
        }
        // 继续探测问答台账
        QaTrace qt = qaTraceMapper.selectById(id);
        // 命中问答 trace：按 qa 行结构返回
        if (qt != null) {
            // 返回问答详情（命中实体/关系/引用）
            return okEntry(toQaRow(qt, topicNames, true));
        // 结束 if 块：qa_trace 台账命中
        }
        // 继续探测会话台账
        Conversation cv = conversationMapper.selectById(id);
        // 命中会话：按 conversation 行结构返回
        if (cv != null) {
            // 返回会话详情（标题、模式、状态）
            return okEntry(toConversationRow(cv, topicNames, true));
        // 结束 if 块：conversation 台账命中
        }

        // 四张表都查不到，返回错误
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记失败：id 不属于任何一类台账
        resp.put("ok", false);
        // 错误信息里带上原始 id，方便前端排查
        resp.put("error", "台账记录不存在: " + id);
        // 返回响应
        return resp;
        // 结束 detail 方法体：主键探测改为返回 not found
    }

    // ========================================================================
    // 4) 追溯：把一个 requestId 展开成事件时间线
    // ========================================================================

    /**
     * GET /api/admin/log/llm —— 全部与 LLM 交互的流水。
     *
     * 数据源是 service_log 表：llm-service 每调用一次 LLM / 工作流节点
     * 就 POST 一条过来（module / event / durationMs / requestId / payload），
     * 一行 = 一次交互。这里按时间倒序分页返回，并给出可选的 module / level
     * 过滤与关键字过滤，前端渲染成可下钻的流水列表。
     *
     * @param module  模块过滤（llm-service 侧的模块名，如 chat / workflow / retriever）
     * @param level   INFO / WARN / ERROR
     * @param keyword 关键字：匹配 requestId / event / message / payload
     * @param requestId 只看某一条链路
     * @param limit   最多返回多少条（默认 200，硬上限 1000）
     */
    // 使用 GetMapping 注解定义 GET 请求的端点，返回 LLM 交互流水
    @GetMapping("/llm")
    // 定义公共方法 llmFlow，接收模块/级别/关键字/链路 id/条数参数
    public Map<String, Object> llmFlow(@RequestParam(required = false) String module,
                                       // 从查询参数中提取 level 字段（可选）
                                       @RequestParam(required = false) String level,
                                       // 从查询参数中提取 keyword 字段（可选）
                                       @RequestParam(required = false) String keyword,
                                       // 从查询参数中提取 requestId 字段（可选）
                                       @RequestParam(required = false) String requestId,
                                       // 从查询参数中提取 limit 字段，默认值为 200
                                       @RequestParam(defaultValue = "200") int limit) {
        // 计算实际返回数量上限（1 到 1000 之间）
        int cap = Math.max(1, Math.min(limit, 1000));
        // 结果行列表
        List<Map<String, Object>> rows = new ArrayList<>();
        // try 包裹查询：service_log 表异常时返回空列表而不是 500
        try {
            // 创建查询条件包装器
            QueryWrapper<ServiceLog> qw = new QueryWrapper<>();
            // 按创建时间倒序排序
            qw.orderByDesc("created_at");
            // 多取一些，keyword 在内存里过滤
            qw.last("LIMIT " + (cap * 3));
            // 如果 module 不为空，添加 module 过滤条件
            if (!blank(module)) qw.eq("module", module);
            // 如果 level 不为空，添加 level 过滤条件
            if (!blank(level)) qw.eq("level", level);
            // 如果 requestId 不为空，添加 requestId 过滤条件
            if (!blank(requestId)) qw.eq("request_id", requestId);
            // 执行查询
            List<ServiceLog> list = serviceLogMapper.selectList(qw);
            // 将关键字转为小写用于匹配
            String kw = keyword == null ? null : keyword.trim().toLowerCase();
            // 逐条把 ServiceLog 转成统一台账行
            for (ServiceLog s : list) {
                // 达到上限时停止
                if (rows.size() >= cap) break;
                // 如果关键字不为空且不匹配，跳过
                if (kw != null && !kw.isEmpty() && !serviceMatch(s, kw)) continue;
                // 添加到结果列表
                rows.add(toServiceRow(s, false));
            // 结束 for 循环：service_log 行转换完毕
            }
        // 捕获异常：读表失败只告警，前端拿到空列表
        } catch (Exception e) {
            // 记录警告日志
            log.warn("[AdminLog] 读 service_log 失败: {}", e.getMessage());
        // 结束 catch 块：service_log 查询兜底完成
        }

        // 构造响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 统一标记成功（查询异常也返回空列表）
        resp.put("ok", true);
        // 返回本次行数
        resp.put("count", rows.size());
        // 返回流水行数组
        resp.put("rows", rows);
        // 返回响应
        return resp;
        // 结束 llmFlow 方法体：LLM 交互流水按时间倒序分页返回
    }

    /** 关键字匹配：requestId / event / message / payload 任一命中即可。 */
    private boolean serviceMatch(ServiceLog s, String kw) {
        // requestId 命中即视为匹配（常用于按链路过滤）
        if (contains(s.getRequestId(), kw)) return true;
        // event 命中（如 rerank / generate）
        if (contains(s.getEvent(), kw)) return true;
        // module 命中（如 chat / workflow）
        if (contains(s.getModule(), kw)) return true;
        // message 命中，覆盖人类可读文案
        if (contains(s.getMessage(), kw)) return true;
        // 最后再看原始 payload，兜住未结构化字段
        return contains(s.getPayload(), kw);
        // 结束 serviceMatch 方法体：任一字段命中即为 true
    }

    /** null 安全的忽略大小写包含判断。 */
    private boolean contains(String haystack, String needle) {
        // 空值直接判为不匹配，避免 NPE
        if (haystack == null) return false;
        // 统一转小写后做子串包含，实现忽略大小写匹配
        return haystack.toLowerCase().contains(needle);
        // 结束 contains 方法体：返回是否包含关键字
    }

    /**
     * 按 requestId 追溯（前端 ChunkTraceView.vue 渲染成 el-timeline）。
     *
     * 三种来源：
     *   - trk_xxx  → ingest_track.events（上传管线每个 stage 的原始流水）
     *   - qa_trace 主键 → buildQaTimeline
     *   - requestId 匹配 service_log（llm-service 推送的 LLM 交互节点流水）
     */
    // 使用 GetMapping 注解定义 GET 请求的端点，返回事件时间线
    @GetMapping("/trace/{rid}")
    // 定义公共方法 trace，接收路径参数 rid
    public Map<String, Object> trace(@PathVariable String rid) {
        // 创建事件列表
        List<Map<String, Object>> events = new ArrayList<>();

        // 如果 rid 以 trk_ 开头，从 ingest_track 查询
        if (rid != null && rid.startsWith("trk_")) {
            // 按主键取抽取台账
            IngestTrack it = ingestTrackMapper.selectById(rid);
            // 找到则把 events 列解析成时间线
            if (it != null) {
                // 解析 ingest_track.events，得到每个 stage 的事件
                events = buildIngestTimeline(it);
            // 结束 if 块：ingest 台账命中
            }
        // 非 trk_ 前缀：依次尝试 qa_trace 与 service_log
        } else {
            // 否则尝试从 qa_trace 查询
            QaTrace qt = qaTraceMapper.selectById(rid);
            // 命中问答 trace：按问答链路生成时间线
            if (qt != null) {
                // 组装问答的检索/生成事件
                events = buildQaTimeline(qt);
            // 两边都没命中，最后回退到 service_log
            } else {
                // 回退：直接按 requestId 从 service_log 拉取（llm-service 全量交互流水）
                try {
                    // 创建查询条件包装器
                    QueryWrapper<ServiceLog> qw = new QueryWrapper<>();
                    // 按 request_id 过滤
                    qw.eq("request_id", rid);
                    // 按创建时间正序排序
                    qw.orderByAsc("created_at");
                    // 执行查询
                    List<ServiceLog> sls = serviceLogMapper.selectList(qw);
                    // 如果查询结果不为空，构建服务时间线
                    if (sls != null && !sls.isEmpty()) {
                        // 按时间正序转成事件行
                        events = buildServiceTimeline(sls);
                    // 结束 if 块：service_log 有数据才转换
                    }
                // 捕获异常：回退链路失败时保持空时间线
                } catch (Exception e) {
                    // 记录警告日志
                    log.warn("[AdminLog] trace 按 service_log 回退失败: {}", e.getMessage());
                // 结束 catch 块：回退兜底完成
                }
            // 结束 else 块：qa 与 service_log 探测结束
            }
        // 结束 if-else 分支：三种来源探测完成
        }

        // 构造响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记查询成功
        resp.put("ok", true);
        // 回带原始 rid，前端可直接对比
        resp.put("rid", rid);
        // 事件数量
        resp.put("count", events.size());
        // 时间线事件数组（按时间正序）
        resp.put("events", events);
        // 返回响应
        return resp;
        // 结束 trace 方法体：一个 rid 已展开成事件时间线
    }

    // ========================================================================
    // 5) 日志首页总览 + 抽取 / 提问 两个专用页
    // ------------------------------------------------------------------------
    // 用户需求原文：
    //   "日志里面最重要记录的是，两个时间，抽取和 AI 提问两种时间。
    //    汇报进度、主题、文档、等相关字段。两个时间应该分两个页面表达。
    //    日志首页显示总览统计和进入按钮。"
    //
    // 三个端点怎么分工？
    //   /overview     —— 首页：只回统计数字 + 入口所需的元信息，不回明细行。
    //                     理由：首页要秒开，不能把几百行台账塞回来再让前端数。
    //   /extract      —— 抽取页：topic_file + ingest_track 两表 join。
    //                     "抽取时间"这个概念需要两个时间戳（见下），任一表单独都给不全。
    //   /qa           —— 提问页：qa_trace + conversation。
    //
    // 关于"抽取的两个时间"：
    //   用户说的"两个时间"指抽取链路上的两端 —— **上传时间**（文件进系统）
    //   和**抽取完成时间**（实体关系跑完）。这两个数在 topic_file 里分别是
    //   uploaded_at / extracted_at，耗时 = 两者之差。单独存 ingest_track
    //   是为了拿"当前进度 + 失败原因"，因为 topic_file.status 只有终态。
    // ========================================================================

    /**
     * GET /api/admin/log/overview —— 日志首页的总览统计。
     *
     * 响应：
     *   {
     *     ok: true,
     *     extract: { total, extracted, failed, processing, pending,
     *                avgDurationMs, lastAt, topics:[{topicId,title,count}] },
     *     qa:      { total, today, avgDurationMs, lastAt,
     *                topics:[{topicId,title,count}] },
     *     updatedAt:  最新一条台账的时间（前端显示"数据截止到…"）
     *   }
     *
     * avgDurationMs 的口径：
     *   抽取 = extracted_at − uploaded_at（只算已完成的）
     *   提问 = 暂无可得耗时（qa_trace 只记 created_at，结束时间在
     *         pipeline_run.finished_at；这里读得到就填，读不到就 null，
     *         不用"看起来合理"的假数字凑）
     */
    // 使用 GetMapping 注解定义 GET 请求的端点，返回日志首页总览统计
    @GetMapping("/overview")
    // 定义公共方法 overview，接收时间范围参数
    public Map<String, Object> overview(@RequestParam(required = false) Long fromMs,
                                        // 从查询参数中提取 toMs 字段（可选）
                                        @RequestParam(required = false) Long toMs) {
        // 查询最近的文档列表
        List<TopicFile> files = selectFiles(2000);
        // 查询最近的问答 trace 列表
        List<QaTrace> traces = selectQaTraces(2000);
        // 加载主题名称映射
        Map<String, String> topicNames = loadTopicNames();

        // 初始化抽取统计变量
        long extractTotal = files.size();
        // 四种状态各自的计数：完成 / 失败 / 处理中 / 排队中
        long extracted = 0, failed = 0, processing = 0, pending = 0;
        // 耗时累加与样本数：用于算平均值
        long durationSum = 0, durationCount = 0;
        // 最近一次抽取完成时间
        Instant extractLast = null;
        // 每个主题的抽取次数（int[0] 即计数）
        Map<String, int[]> byTopic = new LinkedHashMap<>();
        // 主题 id → 标题，供 countTopic 补齐中文名
        Map<String, String> namesByTopic = new LinkedHashMap<>();

        // 遍历文档列表进行统计
        for (TopicFile f : files) {
            // 跳过不在时间范围内的文档
            if (!inRange(firstNonNull(f.getExtractedAt(), f.getUploadedAt(), f.getUpdatedAt()), fromMs, toMs)) {
                // 时间范围外的文档不计入统计
                continue;
            // 结束 if 块：时间过滤
            }
            // 获取文档状态，空字符串作为默认值
            String st = nz(f.getStatus());
            // 如果状态为 extracted，增加完成计数
            if ("extracted".equals(st)) {
                // 完成计数加一
                extracted++;
                // 如果有上传和抽取时间，计算耗时
                if (f.getUploadedAt() != null && f.getExtractedAt() != null) {
                    // 抽取耗时 = 完成时间 - 上传时间（毫秒）
                    long d = f.getExtractedAt().toEpochMilli() - f.getUploadedAt().toEpochMilli();
                    // 只有非负耗时才计入统计
                    if (d >= 0) { durationSum += d; durationCount++; }
                // 结束 if 块：耗时样本处理完成
                }
                // 更新最新的抽取时间
                if (extractLast == null || f.getExtractedAt().isAfter(extractLast)) {
                    // 用更晚的完成时间覆盖
                    extractLast = f.getExtractedAt();
                // 结束 if 块：最近完成时间已更新
                }
            // 失败状态单独计数
            } else if ("failed".equals(st)) {
                // 失败计数加一
                failed++;
            // 处理中状态单独计数
            } else if ("processing".equals(st)) {
                // 处理中计数加一
                processing++;
            // 其余状态（含空串）统一视为排队中
            } else {
                // 排队中计数加一
                pending++;
            // 结束 if-else 链：状态分类完成
            }
            // 累加主题计数
            countTopic(byTopic, namesByTopic, topicNames, f.getTopicId());
        // 结束 for 循环：所有文档的抽取统计完成
        }

        // 初始化问答统计变量
        long qaTotal = traces.size();
        // 今日问答数
        long qaToday = 0;
        // 最近一次问答时间
        Instant qaLast = null;
        // 当前时间戳，用于判断"是否今天"
        long nowMs = System.currentTimeMillis();
        // 每个主题的问答次数
        Map<String, int[]> qaByTopic = new LinkedHashMap<>();
        // 主题 id → 标题，供主题排行补齐名称
        Map<String, String> qaNames = new LinkedHashMap<>();

        // 遍历问答 trace 列表进行统计
        for (QaTrace q : traces) {
            // 跳过不在时间范围内的问答
            if (!inRange(q.getCreatedAt(), fromMs, toMs)) continue;
            // 如果是今天创建的，今日计数加一（86400000 毫秒 = 24 小时）
            if (q.getCreatedAt() != null && nowMs - q.getCreatedAt().toEpochMilli() < 86_400_000L) {
                // 今日问答计数加一
                qaToday++;
            // 结束 if 块：今日问答判断完成
            }
            // 更新最新的问答时间
            if (qaLast == null || (q.getCreatedAt() != null && q.getCreatedAt().isAfter(qaLast))) {
                // 用更晚的问答时间覆盖
                qaLast = q.getCreatedAt();
            // 结束 if 块：最近问答时间已更新
            }
            // 累加主题计数
            countTopic(qaByTopic, qaNames, topicNames, q.getTopicId());
        // 结束 for 循环：所有问答的统计完成
        }

        // 构造抽取统计对象
        Map<String, Object> extract = new LinkedHashMap<>();
        // 抽取总篇数
        extract.put("total", extractTotal);
        // 已完成篇数
        extract.put("extracted", extracted);
        // 失败篇数
        extract.put("failed", failed);
        // 处理中篇数
        extract.put("processing", processing);
        // 排队中篇数
        extract.put("pending", pending);
        // 平均耗时：没有样本时给 null，不编造数字
        extract.put("avgDurationMs", durationCount == 0 ? null : durationSum / durationCount);
        // 最近一次抽取完成时间
        extract.put("lastAt", extractLast);
        // 主题分布排行
        extract.put("topics", topicBreakdown(byTopic, namesByTopic));

        // 构造问答统计对象
        Map<String, Object> qa = new LinkedHashMap<>();
        // 问答总次数
        qa.put("total", qaTotal);
        // 今日问答次数
        qa.put("today", qaToday);
        // 最近一次问答时间
        qa.put("lastAt", qaLast);
        // 问答的主题分布排行
        qa.put("topics", topicBreakdown(qaByTopic, qaNames));

        // 构造响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记查询成功
        resp.put("ok", true);
        // 抽取统计卡片
        resp.put("extract", extract);
        // 问答统计卡片
        resp.put("qa", qa);
        // 取两个时间中较新的一个作为更新时间
        Instant anyLast = latestOf(extractLast, qaLast);
        // 前端用它显示"数据截止到…"
        resp.put("updatedAt", anyLast);
        // 返回响应
        return resp;
        // 结束 overview 方法体：首页只需统计数字与入口元信息
    }

    /**
     * GET /api/admin/log/extract —— 抽取日志页（"抽取时间"的落点）。
     *
     * 每行 = 一篇文档的完整抽取台账：
     *   uploadedAt（上传时间）/ extractedAt（抽取完成时间）/ durationMs（两者之差）
     *   + 进度、状态、主题、文档名、实体数、关系数、使用的提示词快照、失败原因
     *
     * 参数：topicId / status / keyword / fromMs / toMs / limit
     */
    // 使用 GetMapping 注解定义 GET 请求的端点，返回抽取日志列表
    @GetMapping("/extract")
    // 定义公共方法 extractLogs，接收多个可选的查询参数
    public Map<String, Object> extractLogs(@RequestParam(required = false) String topicId,
                                           // 从查询参数中提取 status 字段（可选）
                                           @RequestParam(required = false) String status,
                                           // 从查询参数中提取 keyword 字段（可选）
                                           @RequestParam(required = false) String keyword,
                                           // 从查询参数中提取 fromMs 字段（可选）
                                           @RequestParam(required = false) Long fromMs,
                                           // 从查询参数中提取 toMs 字段（可选）
                                           @RequestParam(required = false) Long toMs,
                                           // 从查询参数中提取 limit 字段，默认值为 200
                                           @RequestParam(defaultValue = "200") int limit) {
        // 计算实际返回数量上限
        int cap = Math.max(1, Math.min(limit, 1000));
        // 加载主题名称映射
        Map<String, String> topicNames = loadTopicNames();
        // 加载抽取进度索引
        ExtractProgressIndex progress = loadExtractProgress();

        // 创建结果列表
        List<Map<String, Object>> rows = new ArrayList<>();
        // 遍历文档列表进行过滤
        for (TopicFile f : selectFiles(cap * 2)) {
            // 主题过滤：不匹配则跳过
            if (!blank(topicId) && !topicId.equals(f.getTopicId())) continue;
            // 状态过滤：pending/processing/extracted/failed
            if (!blank(status) && !status.equals(nz(f.getStatus()))) continue;
            // 关键字过滤：文件名 / 主题名 / 文档 id / 子主题 id 任一命中即可
            if (!blank(keyword) && !containsKeyword(keyword, f.getFilename(),
                    // 续行：把主题名与 docId、subTopicId 一起交给匹配函数
                    topicNames.get(f.getTopicId()), f.getDocId(), f.getSubTopicId())) continue;

            // 上传时间（"两个时间"的第一个）
            Instant uploaded = f.getUploadedAt();
            // 抽取完成时间（"两个时间"的第二个，未完成时为 null）
            Instant extracted = f.getExtractedAt();
            // 兜底时间：更新时间为空时用上传时间
            Instant created = f.getUpdatedAt() != null ? f.getUpdatedAt() : uploaded;
            // 时间范围过滤：取第一个非空时间做比较
            if (!inRange(firstNonNull(extracted, uploaded, created), fromMs, toMs)) continue;

            // 转换为抽取日志行
            rows.add(toExtractLogRow(f, topicNames, progress.of(f.getId())));
        // 结束 for 循环：文档过滤与行转换完成
        }
        // 按上传时间倒序排序
        rows.sort(Comparator.comparingLong(
                // 比较键：行内的 uploadedAtMs 毫秒时间戳
                (Map<String, Object> r) -> asLong(r.get("uploadedAtMs"))).reversed());
        // 截断到上限数量
        if (rows.size() > cap) {
            // 只保留最新的 cap 行
            rows = new ArrayList<>(rows.subList(0, cap));
        // 结束 if 块：截断完成
        }

        // 构造响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记查询成功
        resp.put("ok", true);
        // 返回行数
        resp.put("count", rows.size());
        // 返回抽取台账行数组
        resp.put("rows", rows);
        // 返回响应
        return resp;
        // 结束 extractLogs 方法体：抽取页数据装配完毕
    }

    /**
     * GET /api/admin/log/qa —— 提问日志页（"AI 提问时间"的落点）。
     *
     * 每行 = 一次问答：
     *   askedAt（提问时间）/ durationMs（有结束时间才填）/ 主题 / 问题 / 模式
     *   + 回答摘要 + 命中的实体/关系/引用数 + 所属会话
     *
     * 参数：topicId / conversationId / keyword / fromMs / toMs / limit
     */
    // 使用 GetMapping 注解定义 GET 请求的端点，返回提问日志列表
    @GetMapping("/qa")
    // 定义公共方法 qaLogs，接收多个可选的查询参数
    public Map<String, Object> qaLogs(@RequestParam(required = false) String topicId,
                                      // 从查询参数中提取 conversationId 字段（可选）
                                      @RequestParam(required = false) String conversationId,
                                      // 从查询参数中提取 keyword 字段（可选）
                                      @RequestParam(required = false) String keyword,
                                      // 从查询参数中提取 fromMs 字段（可选）
                                      @RequestParam(required = false) Long fromMs,
                                      // 从查询参数中提取 toMs 字段（可选）
                                      @RequestParam(required = false) Long toMs,
                                      // 从查询参数中提取 limit 字段，默认值为 200
                                      @RequestParam(defaultValue = "200") int limit) {
        // 计算实际返回数量上限
        int cap = Math.max(1, Math.min(limit, 1000));
        // 加载主题名称映射
        Map<String, String> topicNames = loadTopicNames();
        // 加载会话映射
        Map<String, Conversation> convs = loadConversationMap();

        // 创建结果列表
        List<Map<String, Object>> rows = new ArrayList<>();
        // 遍历问答 trace 列表进行过滤
        for (QaTrace q : selectQaTraces(cap * 2)) {
            // 如果指定了 topicId 且不匹配，跳过
            if (!blank(topicId) && !topicId.equals(q.getTopicId())) continue;
            // 如果指定了 conversationId 且不匹配，跳过
            if (!blank(conversationId) && !conversationId.equals(q.getConversationId())) continue;
            // 跳过不在时间范围内的问答
            if (!inRange(q.getCreatedAt(), fromMs, toMs)) continue;
            // 如果指定了 keyword 且不匹配，跳过
            if (!blank(keyword) && !containsKeyword(keyword, q.getQuestion(), q.getAnswer(),
                    // 续行：模式与主题名也参与关键字匹配
                    q.getMode(), topicNames.get(q.getTopicId()))) continue;

            // 获取对应的会话对象
            Conversation cv = convs.get(q.getConversationId());
            // 转换为问答日志行
            rows.add(toQaLogRow(q, topicNames, cv));
        // 结束 for 循环：问答 trace 过滤与行转换完成
        }
        // 按提问时间倒序排序
        rows.sort(Comparator.comparingLong(
                // 比较键：行内的 askedAtMs 毫秒时间戳
                (Map<String, Object> r) -> asLong(r.get("askedAtMs"))).reversed());
        // 截断到上限数量
        if (rows.size() > cap) {
            // 只保留最新的 cap 行
            rows = new ArrayList<>(rows.subList(0, cap));
        // 结束 if 块：截断完成
        }

        // 构造响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记查询成功
        resp.put("ok", true);
        // 返回行数
        resp.put("count", rows.size());
        // 返回提问台账行数组
        resp.put("rows", rows);
        // 返回响应
        return resp;
        // 结束 qaLogs 方法体：提问页数据装配完毕
    }

    /**
     * GET /api/admin/log/extract/{fileId} —— 单篇文档的抽取台账详情。
     *
     * 含：两个时间、进度事件流、实体/关系数、提示词快照全文。
     */
    // 使用 GetMapping 注解定义 GET 请求的端点，返回单篇文档抽取详情
    @GetMapping("/extract/{fileId}")
    // 定义公共方法 extractDetail，接收路径参数 fileId
    public Map<String, Object> extractDetail(@PathVariable String fileId) {
        // 按 fileId 查询文档台账
        TopicFile f = topicFileMapper.selectById(fileId);
        // 如果文档不存在，返回错误
        if (f == null) {
            // 错误响应对象
            Map<String, Object> err = new LinkedHashMap<>();
            // 标记失败
            err.put("ok", false);
            // 错误说明带上原始 fileId
            err.put("error", "文档台账不存在: " + fileId);
            // 直接返回，后续逻辑不再执行
            return err;
        // 结束 if 块：空命中已提前返回
        }
        // 加载主题名称映射
        Map<String, String> topicNames = loadTopicNames();
        // 加载抽取进度索引
        ExtractProgressIndex progress = loadExtractProgress();

        // 转换为抽取日志行
        Map<String, Object> row = toExtractLogRow(f, topicNames, progress.of(f.getId()));
        // 添加提示词快照
        row.put("extractPrompt", f.getExtractPrompt());
        // 添加进度事件流
        row.put("events", progress.eventsOf(f.getId()));
        // 添加进度说明
        row.put("note", progress.noteOf(f.getId()));
        // 添加进度百分比
        row.put("progress", progress.progressOf(f.getId()));

        // 构造响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记查询成功
        resp.put("ok", true);
        // 详情行放在 entry 字段，与 detail 端点保持一致
        resp.put("entry", row);
        // 返回响应
        return resp;
        // 结束 extractDetail 方法体：单篇文档的完整抽取台账
    }

    // ---------------------- 抽取 / 提问日志的行投影 ----------------------

    /**
     * 抽取进度索引：topic_file.id → 进度快照。
     *
     * 进度信息分散在两张表里，两张表的关联键还不一样：
     *   - pipeline_run.ref_id      = topic_file.id     ← 业务关联
     *   - pipeline_run.request_id  = ingest_track.id   ← 阶段事件流关联
     *
     * 构建方式（两条 SQL，不是 N+1）：
     *   1) 拉 ingest_track → 按 request_id 建索引
     *   2) 拉 pipeline_run(kind=extract) → 按 ref_id 归组，拼出进度快照
     *
     * 只要把两张表各查一次，文档上千也不会把页面拖垮。
     */
    private record ExtractProgressIndex(Map<String, ExtractProgress> byFileId,
                                        // record 第二组件：ingest_track.id → 台账（取 note/events）
                                        Map<String, IngestTrack> tracksByRequestId) {

        /** 某文档的进度快照；没有任何管线记录时返回全 null 的空快照。 */
        ExtractProgress of(String fileId) {
            // 无 id 直接给空快照，避免查 map
            if (fileId == null) return NO_PROGRESS;
            // 按 topic_file.id 取本次构建好的进度
            ExtractProgress p = byFileId.get(fileId);
            // 查不到（老数据没有管线记录）也返回空快照
            return p == null ? NO_PROGRESS : p;
        // 结束 of 方法体：null 安全地取进度
        }

        // 读取该文档的阶段事件流
        Object eventsOf(String fileId) {
            // 取该文档的进度事件流（可能为 null）
            return of(fileId).events();
        // 结束 eventsOf 方法体：暴露事件流给详情端点
        }

        // 读取该文档的进度说明
        String noteOf(String fileId) {
            // 取进度说明文案（如"正在抽取实体"）
            return of(fileId).note();
        // 结束 noteOf 方法体：暴露进度说明
        }

        // 读取该文档的进度百分比
        Integer progressOf(String fileId) {
            // 取进度百分比（0-100，未知为 null）
            return of(fileId).progress();
        // 结束 progressOf 方法体：暴露百分比
        }
    // 结束 record 体：进度索引的三个便捷读取方法
    }

    /**
     * 一篇文档的"当前进度"快照。
     *
     * 四个字段全 null = 没有管线记录（老数据走管线机制之前的直接抽取路径）。
     */
    private record ExtractProgress(Integer progress, String stage, String note, Object events) { }

    /** 空进度（四个字段全 null）。 */
    private static final ExtractProgress NO_PROGRESS = new ExtractProgress(null, null, null, null);

    /** 构建抽取进度索引（两条 SQL，不做 N+1）。 */
    private ExtractProgressIndex loadExtractProgress() {
        // 文件 id → 进度快照
        Map<String, ExtractProgress> byFileId = new HashMap<>();
        // ingest_track.id → 台账（用于取 note 与 events）
        Map<String, IngestTrack> tracksByRequestId = new HashMap<>();

        // ---- 1) ingest_track（按 request_id 建索引）----
        // try 包裹：进度是附加信息，读失败不应让整页报错
        try {
            // 创建查询条件包装器
            QueryWrapper<IngestTrack> tw = new QueryWrapper<>();
            // 按更新时间倒序排序
            tw.orderByDesc("updated_at");
            // 限制查询数量
            tw.last("LIMIT 5000");
            // 遍历查询结果
            for (IngestTrack t : ingestTrackMapper.selectList(tw)) {
                // 如果 id 不为空，添加到索引
                if (t.getId() != null) {
                    // 以 ingest_track 主键为键建立索引
                    tracksByRequestId.put(t.getId(), t);
                // 结束 if 块：空主键跳过
                }
            // 结束 for 循环：ingest 台账索引建好
            }
        // 捕获异常：读不到就当没有进度
        } catch (Exception e) {
            // 记录警告日志
            log.warn("[AdminLog] 读 ingest_track 失败（抽取页进度将留空）: {}", e.getMessage());
        // 结束 catch 块：进度来源降级
        }

        // ---- 2) pipeline_run(kind=extract)，按 ref_id = topic_file.id 归组 ----
        // try 包裹：同上，进度数据缺失不影响主表格
        try {
            // 创建查询条件包装器
            QueryWrapper<PipelineRun> pw = new QueryWrapper<>();
            // 只查询 kind 为 extract 的记录
            pw.eq("kind", "extract");
            // 倒序：先遇到的即最近一次，后到的被跳过
            pw.orderByDesc("created_at");
            // 限制查询数量
            pw.last("LIMIT 5000");
            // 遍历查询结果
            for (PipelineRun r : pipelineRunMapper.selectList(pw)) {
                // 获取文档 id
                String fileId = r.getRefId();
                // 如果文档 id 为空或已存在，跳过（保留最近创建的那条）
                if (fileId == null || byFileId.containsKey(fileId)) {
                    // 已有更近的一次运行记录，本次直接丢弃
                    continue;
                // 结束 if 块：去重判断完成
                }
                // 根据 requestId 获取对应的 ingest_track
                IngestTrack t = r.getRequestId() == null ? null : tracksByRequestId.get(r.getRequestId());
                // 添加到进度索引
                byFileId.put(fileId, new ExtractProgress(
                        // 进度百分比来自 pipeline_run
                        r.getProgress(),
                        // 当前阶段（空则用空串兜底）
                        nz(r.getStage()),
                        // 进度说明来自 ingest_track.note
                        t == null ? null : t.getNote(),
                        // 阶段事件流来自 ingest_track.events（JSON 解析成对象）
                        t == null ? null : parseJson(t.getEvents())));
            // 结束 for 循环：所有运行记录已归组
            }
        // 捕获异常：读不到就当没有进度
        } catch (Exception e) {
            // 记录警告日志
            log.warn("[AdminLog] 读 pipeline_run 失败（抽取页进度将留空）: {}", e.getMessage());
        // 结束 catch 块：进度来源降级
        }

        // 返回不可变的进度索引，供本页所有行共享
        return new ExtractProgressIndex(byFileId, tracksByRequestId);
        // 结束 loadExtractProgress 方法体：两次全表查询换取 O(1) 取进度
    }

    /**
     * topic_file + 进度快照 → 抽取日志行。
     *
     * 为什么"进度"不直接读 topic_file？
     *   topic_file.status 只存**终态**（extracted / failed），
     *   用户要的"进度百分比 / 当前阶段 / 阶段事件流"来自
     *   pipeline_run + ingest_track（见 ExtractProgressIndex）。
     */
    private Map<String, Object> toExtractLogRow(TopicFile f, Map<String, String> topicNames,
                                               // 参数续行：该文档的进度快照（可能为空快照）
                                               ExtractProgress p) {
        // 上传时间
        Instant uploaded = f.getUploadedAt();
        // 抽取完成时间
        Instant extracted = f.getExtractedAt();
        // 状态值，null 转空串
        String st = nz(f.getStatus());

        // 统一行结构：字段顺序即前端表格列顺序
        Map<String, Object> row = new LinkedHashMap<>();
        // 台账主键（topic_file.id）
        row.put("id", f.getId());
        // 归属主题 id
        row.put("topicId", f.getTopicId());
        // 主题中文名（字典查不到则为 null）
        row.put("topicTitle", topicNames.get(f.getTopicId()));
        // 子主题 id
        row.put("subTopicId", f.getSubTopicId());
        // 子主题名称（二次查询 sub_topic 得到）
        row.put("subTopicTitle", subTopicName(f.getSubTopicId()));
        // 文件名（可读标题）
        row.put("filename", nz(f.getFilename()));
        // LightRAG 侧文档 id
        row.put("docId", f.getDocId());
        // 原始状态值
        row.put("status", st);
        // 状态的中文展示文案
        row.put("statusText", extractStatusText(st));

        // ---- 两个关键时间 ----
        row.put("uploadedAt", uploaded);
        // 抽取完成时间（未完成时 null）
        row.put("extractedAt", extracted);
        // 上传时间的毫秒值，供前端排序（空则 0）
        row.put("uploadedAtMs", uploaded == null ? 0L : uploaded.toEpochMilli());
        // 完成时间的毫秒值，供前端排序（空则 0）
        row.put("extractedAtMs", extracted == null ? 0L : extracted.toEpochMilli());
        // 耗时 = 抽取完成 − 上传；缺一端就 null（前端显示"—"，不编造）
        Long duration = null;
        // 两端都有才算耗时
        if (uploaded != null && extracted != null) {
            // 负数保护：时钟漂移时按 0 处理
            duration = Math.max(0L, extracted.toEpochMilli() - uploaded.toEpochMilli());
        // 结束 if 块：耗时计算完成
        }
        // 写入耗时字段（毫秒）
        row.put("durationMs", duration);

        // ---- 进度：有管线记录用管线的；没有就按终态兜底 ----
        if (p != null && p.progress() != null) {
            // 管线记录里的真实进度百分比
            row.put("progress", p.progress());
            // 当前阶段标识
            row.put("stage", p.stage());
            // 阶段的中文文案
            row.put("stageText", extractStageText(p.stage()));
            // 进度说明（如"实体抽取中"）
            row.put("note", p.note());
        // 没有管线记录，改用状态推导进度
        } else {
            // 没有管线记录：完成算 100，失败算 0，其余未知
            row.put("progress", "extracted".equals(st) ? 100 : ("failed".equals(st) ? 0 : null));
            // 阶段直接用状态值
            row.put("stage", st);
            // 阶段文案复用状态文案
            row.put("stageText", extractStatusText(st));
            // 没有进度说明
            row.put("note", null);
        // 结束 if-else 分支：进度字段已确定
        }

        // ---- 业务字段 ----
        row.put("entityCount", f.getEntityCount());
        // 关系数量
        row.put("relationCount", f.getRelationCount());
        // 命中块数量
        row.put("chunksCount", f.getChunksCount());
        // 原文存储路径
        row.put("storagePath", f.getStoragePath());
        // 是否存有提示词快照（详情抽屉据此显示"查看提示词"）
        row.put("hasPrompt", f.getExtractPrompt() != null && !f.getExtractPrompt().isBlank());
        // 返回装配好的行
        return row;
        // 结束 toExtractLogRow 方法体：一篇文档 → 一行抽取台账
    }

    /** qa_trace + conversation → 提问日志行。 */
    private Map<String, Object> toQaLogRow(QaTrace q, Map<String, String> topicNames,
                                          // 参数续行：所属会话（可能为 null，表示未绑定会话）
                                          Conversation cv) {
        // 统一行结构
        Map<String, Object> row = new LinkedHashMap<>();
        // qa_trace 主键
        row.put("id", q.getId());
        // 归属主题 id
        row.put("topicId", q.getTopicId());
        // 主题中文名
        row.put("topicTitle", topicNames.get(q.getTopicId()));
        // 所属会话 id
        row.put("conversationId", q.getConversationId());
        // 会话标题（会话被删则为 null）
        row.put("conversationTitle", cv == null ? null : nz(cv.getTitle()));
        // 查询模式（local/global/hybrid/...）
        row.put("mode", nz(q.getMode()));
        // 用户问题原文
        row.put("question", nz(q.getQuestion()));

        // ---- 提问时间 ----
        row.put("askedAt", q.getCreatedAt());
        // 提问时间毫秒值，供前端排序
        row.put("askedAtMs", q.getCreatedAt() == null ? 0L : q.getCreatedAt().toEpochMilli());
        // qa_trace 没有结束时间列；conversation.updated_at 在多轮里会被后续
        // 提问刷新，不能当作本次耗时。宁可留空，也不给一个会骗人的数字。
        row.put("durationMs", null);

        // ---- 命中统计（决定"AI 看了多少东西"）----
        row.put("entityCount", sizeOf(parseJson(q.getEntityIdsJson())));
        // 关系命中数
        row.put("relationCount", sizeOf(parseJson(q.getRelationIdsJson())));
        // 引用命中数
        row.put("referenceCount", sizeOf(parseJson(q.getReferenceIdsJson())));
        // 命中块数
        row.put("chunkCount", sizeOf(parseJson(q.getChunksJson())));
        // 答案长度（字符数），null 按 0
        row.put("answerLength", q.getAnswer() == null ? 0 : q.getAnswer().length());
        // 返回装配好的行
        return row;
        // 结束 toQaLogRow 方法体：一次问答 → 一行提问台账
    }

    // ---------------------- 上述端点用到的读取 / 小工具 ----------------------

    /** topic_file 最近 N 条（按 updated_at 倒序）。 */
    // 定义私有方法 selectFiles，查询最近的 N 条文档记录
    private List<TopicFile> selectFiles(int limit) {
        // 创建查询条件对象
        QueryWrapper<TopicFile> qw = new QueryWrapper<>();
        // 按更新时间倒序排列
        qw.orderByDesc("updated_at");
        // 限制返回数量
        qw.last("LIMIT " + limit);
        // try 包裹：读表失败时给空列表，页面上只是没有数据
        try {
            // 执行查询
            return topicFileMapper.selectList(qw);
        // 捕获异常：降级为空列表
        } catch (Exception e) {
            // 查询失败时记录警告日志
            log.warn("[AdminLog] 读 topic_file 失败: {}", e.getMessage());
            // 返回空列表
            return new ArrayList<>();
        // 结束 catch 块：topic_file 读取兜底完成
        }
    // 结束 selectFiles 方法体：最近 N 篇文档
    }

    /** qa_trace 最近 N 条（按 created_at 倒序）。 */
    // 定义私有方法 selectQaTraces，查询最近的 N 条问答 trace 记录
    private List<QaTrace> selectQaTraces(int limit) {
        // 创建查询条件对象
        QueryWrapper<QaTrace> qw = new QueryWrapper<>();
        // 按创建时间倒序排列
        qw.orderByDesc("created_at");
        // 限制返回数量
        qw.last("LIMIT " + limit);
        // try 包裹：读表失败时给空列表
        try {
            // 执行查询
            return qaTraceMapper.selectList(qw);
        // 捕获异常：降级为空列表
        } catch (Exception e) {
            // 查询失败时记录警告日志
            log.warn("[AdminLog] 读 qa_trace 失败: {}", e.getMessage());
            // 返回空列表
            return new ArrayList<>();
        // 结束 catch 块：qa_trace 读取兜底完成
        }
    // 结束 selectQaTraces 方法体：最近 N 次问答
    }

    /** conversation 的 id → 行 映射（提问日志页显示会话标题用）。 */
    // 定义私有方法 loadConversationMap，加载会话 ID 到会话对象的映射
    private Map<String, Conversation> loadConversationMap() {
        // 创建映射对象
        Map<String, Conversation> map = new HashMap<>();
        // try 包裹：会话表读失败只是标题留空
        try {
            // 遍历所有会话记录
            for (Conversation c : conversationMapper.selectList(null)) {
                // id 非空才放进映射，避免 null key
                if (c.getId() != null) {
                    // 添加到映射
                    map.put(c.getId(), c);
                // 结束 if 块：空 id 已跳过
                }
            // 结束 for 循环：所有会话已入映射
            }
        // 捕获异常：降级为空映射
        } catch (Exception e) {
            // 查询失败时记录警告日志
            log.warn("[AdminLog] 读 conversation 失败（会话标题将留空）: {}", e.getMessage());
        // 结束 catch 块：会话映射兜底完成
        }
        // 返回映射
        return map;
        // 结束 loadConversationMap 方法体：id → 会话对象
    }

    /** 主题计数累加（byTopic 的 value 是 [次数]）。 */
    // 定义私有静态方法 countTopic，累加主题计数
    private static void countTopic(Map<String, int[]> byTopic, Map<String, String> names,
                                   // 参数续行：主题字典与要计数的主题 id
                                   Map<String, String> topicNames, String topicId) {
        // 如果 topicId 为空，直接返回
        if (topicId == null) return;
        // 计数加一
        byTopic.computeIfAbsent(topicId, k -> new int[1])[0]++;
        // 记录主题名称
        names.put(topicId, topicNames.get(topicId));
        // 结束 countTopic 方法体：该主题计数 +1 并记住名称
    }

    /** 主题计数 → 前端能直接渲染的 [{topicId, title, count}]。 */
    // 定义私有静态方法 topicBreakdown，将主题计数转换为前端可渲染的列表
    private static List<Map<String, Object>> topicBreakdown(Map<String, int[]> byTopic,
                                                            // 参数续行：主题 id → 标题的字典
                                                            Map<String, String> names) {
        // 创建结果列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 遍历主题计数映射
        for (Map.Entry<String, int[]> e : byTopic.entrySet()) {
            // 单条排行项
            Map<String, Object> m = new LinkedHashMap<>();
            // 主题 id
            m.put("topicId", e.getKey());
            // 主题标题（字典缺省则为 null）
            m.put("title", names.get(e.getKey()));
            // 该主题的台账条数
            m.put("count", e.getValue()[0]);
            // 加入排行列表
            out.add(m);
        // 结束 for 循环：所有主题已生成排行项
        }
        // 按次数倒序排序
        out.sort(Comparator.comparingInt((Map<String, Object> m) -> ((Number) m.get("count")).intValue()).reversed());
        // 返回结果
        return out;
        // 结束 topicBreakdown 方法体：已完成排序的主题排行
    }

    /** 取第一个非 null 的 Instant。 */
    // 定义私有静态方法 firstNonNull，返回第一个非空的 Instant
    private static Instant firstNonNull(Instant a, Instant b, Instant c) {
        // 如果 a 不为空，返回 a
        if (a != null) return a;
        // 如果 b 不为空，返回 b
        if (b != null) return b;
        // 否则返回 c
        return c;
        // 结束 firstNonNull 方法体：三级时间兜底
    }

    // 定义私有静态方法 latestOf，返回两个 Instant 中较晚的一个
    private static Instant latestOf(Instant a, Instant b) {
        // 如果 a 为空，返回 b
        if (a == null) return b;
        // 如果 b 为空，返回 a
        if (b == null) return a;
        // 返回较晚的时间
        return a.isAfter(b) ? a : b;
        // 结束 latestOf 方法体：取两者最大值
    }

    // 定义私有静态方法 asLong，将对象转换为 long 类型
    private static long asLong(Object v) {
        // 如果是数字类型，返回其 long 值；否则返回 0
        return v instanceof Number n ? n.longValue() : 0L;
        // 结束 asLong 方法体：安全的数值转换
    }

    /** 关键字忽略大小写匹配（任一字段命中即通过）。 */
    // 定义私有静态方法 containsKeyword，关键字忽略大小写匹配
    private static boolean containsKeyword(String keyword, String... fields) {
        // 转换为小写
        String kw = keyword.toLowerCase();
        // 遍历所有字段
        for (String f : fields) {
            // 如果字段不为空且包含关键字，返回 true
            if (f != null && f.toLowerCase().contains(kw)) return true;
        // 结束 for 循环：所有字段检查完毕
        }
        // 没有匹配则返回 false
        return false;
        // 结束 containsKeyword 方法体：任一字段命中即为 true
    }

    /** 抽取状态 → 中文（前端直接显示，不用自己维护映射）。 */
    // 定义私有静态方法 extractStatusText，将抽取状态转换为中文
    private static String extractStatusText(String status) {
        // switch 表达式：null 先归一成空串，逐一映射成中文
        return switch (nz(status)) {
            // 状态为 extracted 时返回"抽取完成"
            case "extracted" -> "抽取完成";
            // 状态为 failed 时返回"抽取失败"
            case "failed" -> "抽取失败";
            // 状态为 processing 时返回"抽取中"
            case "processing" -> "抽取中";
            // 状态为 pending 时返回"排队中"
            case "pending" -> "排队中";
            // 状态为空字符串时返回"—"
            case "" -> "—";
            // 其他状态原样返回
            default -> nz(status);
        // 结束 switch 表达式：状态文案映射完成
        };
        // 结束 extractStatusText 方法体：状态枚举 → 中文
    }

    /** ingest_track 阶段 → 中文。 */
    // 定义私有静态方法 extractStageText，将抽取阶段转换为中文
    private static String extractStageText(String stage) {
        // switch 表达式：把 ingest_track.stage 映射成中文阶段名
        return switch (nz(stage)) {
            // 阶段为 uploading 时返回"上传中"
            case "uploading" -> "上传中";
            // 阶段为 classifying 时返回"解析文件"
            case "classifying" -> "解析文件";
            // 阶段为 reading 时返回"读取文件"
            case "reading" -> "读取文件";
            // 阶段为 cleaning_old 时返回"清理旧数据"
            case "cleaning_old" -> "清理旧数据";
            // 阶段为 uploading_to_lightrag 时返回"图谱抽取中"
            case "uploading_to_lightrag" -> "图谱抽取中";
            // 阶段为 done 时返回"已完成"
            case "done" -> "已完成";
            // 阶段为 failed 时返回"失败"
            case "failed" -> "失败";
            // 阶段为空字符串时返回"—"
            case "" -> "—";
            // 其他阶段原样返回
            default -> nz(stage);
        // 结束 switch 表达式：阶段文案映射完成
        };
        // 结束 extractStageText 方法体：stage → 中文
    }

    // ========================================================================
    // 以下是四张表各自的"读取 + 投影"实现
    // ========================================================================

    /** ingest_track → 台账行（module=ingest）。 */
    private List<Map<String, Object>> readIngest(int limit, Map<String, String> topicNames) {
        // 查询条件：按更新时间倒序，只取 limit 条
        QueryWrapper<IngestTrack> qw = new QueryWrapper<>();
        // 最近更新的排前面
        qw.orderByDesc("updated_at");
        // 用原生 LIMIT 控制取数，避免全表扫描
        qw.last("LIMIT " + limit);
        // 查询结果先放这里，便于 try 内赋值
        List<IngestTrack> list;
        // try 包裹：单表失败只影响这一类台账
        try {
            // 执行查询
            list = ingestTrackMapper.selectList(qw);
        // 捕获异常：降级为空列表
        } catch (Exception e) {
            // 记录警告日志
            log.warn("[AdminLog] 读 ingest_track 失败: {}", e.getMessage());
            // 返回空列表，其它台账照常返回
            return new ArrayList<>();
        // 结束 catch 块：ingest 台账读取兜底完成
        }
        // 投影结果列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 逐条投影成统一行（detail=false 表示列表模式）
        for (IngestTrack t : list) out.add(toIngestRow(t, topicNames, false));
        // 返回投影结果
        return out;
        // 结束 readIngest 方法体：ingest 台账行
    }

    /** topic_file → 台账行（module=extract）。 */
    private List<Map<String, Object>> readExtract(int limit, Map<String, String> topicNames) {
        // 查询条件：按更新时间倒序
        QueryWrapper<TopicFile> qw = new QueryWrapper<>();
        // 最近更新的文档排前面
        qw.orderByDesc("updated_at");
        // 原生 LIMIT 控制取数
        qw.last("LIMIT " + limit);
        // 查询结果容器
        List<TopicFile> list;
        // try 包裹：单表失败只影响这一类台账
        try {
            // 执行查询
            list = topicFileMapper.selectList(qw);
        // 捕获异常：降级为空列表
        } catch (Exception e) {
            // 记录警告日志
            log.warn("[AdminLog] 读 topic_file 失败: {}", e.getMessage());
            // 返回空列表
            return new ArrayList<>();
        // 结束 catch 块：extract 台账读取兜底完成
        }
        // 投影结果列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 逐条投影成统一行
        for (TopicFile f : list) out.add(toExtractRow(f, topicNames, false));
        // 返回投影结果
        return out;
        // 结束 readExtract 方法体：extract 台账行
    }

    /** qa_trace → 台账行（module=qa）。 */
    private List<Map<String, Object>> readQa(int limit, Map<String, String> topicNames) {
        // 查询条件：按创建时间倒序
        QueryWrapper<QaTrace> qw = new QueryWrapper<>();
        // 最新提问排前面
        qw.orderByDesc("created_at");
        // 原生 LIMIT 控制取数
        qw.last("LIMIT " + limit);
        // 查询结果容器
        List<QaTrace> list;
        // try 包裹：单表失败只影响这一类台账
        try {
            // 执行查询
            list = qaTraceMapper.selectList(qw);
        // 捕获异常：降级为空列表
        } catch (Exception e) {
            // 记录警告日志
            log.warn("[AdminLog] 读 qa_trace 失败: {}", e.getMessage());
            // 返回空列表
            return new ArrayList<>();
        // 结束 catch 块：qa 台账读取兜底完成
        }
        // 投影结果列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 逐条投影成统一行
        for (QaTrace q : list) out.add(toQaRow(q, topicNames, false));
        // 返回投影结果
        return out;
        // 结束 readQa 方法体：qa 台账行
    }

    /** conversation → 台账行（module=conversation）。 */
    private List<Map<String, Object>> readConversations(int limit, Map<String, String> topicNames) {
        // 查询条件：按更新时间倒序
        QueryWrapper<Conversation> qw = new QueryWrapper<>();
        // 最近活跃的会话排前面
        qw.orderByDesc("updated_at");
        // 原生 LIMIT 控制取数
        qw.last("LIMIT " + limit);
        // 查询结果容器
        List<Conversation> list;
        // try 包裹：单表失败只影响这一类台账
        try {
            // 执行查询
            list = conversationMapper.selectList(qw);
        // 捕获异常：降级为空列表
        } catch (Exception e) {
            // 记录警告日志
            log.warn("[AdminLog] 读 conversation 失败: {}", e.getMessage());
            // 返回空列表
            return new ArrayList<>();
        // 结束 catch 块：会话台账读取兜底完成
        }
        // 投影结果列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 逐条投影成统一行
        for (Conversation c : list) out.add(toConversationRow(c, topicNames, false));
        // 返回投影结果
        return out;
        // 结束 readConversations 方法体：会话台账行
    }

    /**
     * service_log → 台账行（module=service）。
     *
     * 这里的行来自"外部服务主动推来的日志"（当前是 llm-service），
     * 与其它四张表"业务动作投影"性质不同：它反映的是 Python 工作流节点的
     * 耗时与报错，是排查问题最直接的信息。
     */
    private List<Map<String, Object>> readServiceLog(int limit) {
        // 创建查询条件包装器
        QueryWrapper<ServiceLog> qw = new QueryWrapper<>();
        // 按创建时间倒序排序
        qw.orderByDesc("created_at");
        // 限制查询数量
        qw.last("LIMIT " + limit);
        // 执行查询
        List<ServiceLog> list;
        // try 包裹：service_log 表可能尚未创建
        try {
            // 执行查询
            list = serviceLogMapper.selectList(qw);
        // 捕获异常：表缺失时静默降级
        } catch (Exception e) {
            // 表不存在（旧部署未执行过 service_log 建表迁移脚本）时静默跳过，不影响其它四类日志
            log.warn("[AdminLog] 读 service_log 失败: {}", e.getMessage());
            // 返回空列表
            return new ArrayList<>();
        // 结束 catch 块：service_log 读取兜底完成
        }
        // 创建结果列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 遍历查询结果，转换为统一台账行
        for (ServiceLog s : list) out.add(toServiceRow(s, false));
        // 返回投影结果
        return out;
        // 结束 readServiceLog 方法体：外部推送日志行
    }

    /** service_log 行 → 统一台账行。 */
    private Map<String, Object> toServiceRow(ServiceLog s, boolean detail) {
        // 创建台账行对象
        Map<String, Object> row = new LinkedHashMap<>();
        // 设置 id（加 svc- 前缀区分）
        row.put("id", "svc-" + s.getId());
        // 设置创建时间
        row.put("createdAt", s.getCreatedAt());
        // 设置内部时间戳（排序用）
        row.put("_ts", s.getCreatedAt() == null ? 0L : s.getCreatedAt().toEpochMilli());
        // 设置日志级别（默认 INFO）
        row.put("level", s.getLevel() == null ? "INFO" : s.getLevel());
        // 设置模块
        row.put("module", "service");
        // 设置事件
        row.put("event", nz(s.getEvent()));
        // 设置主题 ID
        row.put("topicId", s.getTopicId());
        // 设置主题标题（service_log 没有，保持 null）
        row.put("topicTitle", null);
        // 设置文档 ID
        row.put("docId", s.getDocId());
        // 设置消息
        row.put("message", nz(s.getMessage()));
        // 设置耗时（默认 0）
        row.put("durationMs", s.getDurationMs() == null ? 0L : s.getDurationMs());
        // tokensIn / tokensOut 保持 null：本系统没有逐次记录 token 用量，不编造
        row.put("tokensIn", null);
        // 输出 token 数同样恒为 null，前端显示"—"
        row.put("tokensOut", null);
        // 设置请求 ID
        row.put("requestId", s.getRequestId());
        // 设置 payload（详情模式时解析 JSON）
        row.put("payload", detail && s.getPayload() != null ? parseJson(s.getPayload()) : s.getPayload());
        // 返回装配好的行
        return row;
        // 结束 toServiceRow 方法体：外部服务日志 → 台账行
    }

    // ---------------------- 行投影 ----------------------

    /**
     * 上传任务 → 台账行。
     *
     * @param detail true = 详情模式，payload 里带上完整 events 数组
     */
    private Map<String, Object> toIngestRow(IngestTrack t, Map<String, String> topicNames, boolean detail) {
        // 获取时间戳（优先用 updated_at，没有则用 created_at）
        Instant when = t.getUpdatedAt() != null ? t.getUpdatedAt() : t.getCreatedAt();
        // 计算耗时
        long duration = 0L;
        // 两端时间都有才算耗时
        if (t.getCreatedAt() != null && t.getUpdatedAt() != null) {
            // 更新 - 创建，负数保护为 0
            duration = Math.max(0L, t.getUpdatedAt().toEpochMilli() - t.getCreatedAt().toEpochMilli());
        // 结束 if 块：耗时计算完成
        }
        // 获取阶段，空字符串作为默认值
        String stage = nz(t.getStage());
        // 失败阶段级别为 ERROR，否则为 INFO
        String level = "failed".equals(stage) ? "ERROR" : "INFO";

        // 构造基础台账行
        Map<String, Object> row = baseRow(
                // 续行：主键、发生时间、级别、模块、事件
                t.getId(), when, level, "ingest", stage,
                // 续行：主题、字典、文件名、文档 id
                t.getTopicId(), topicNames, t.getFilename(), null);
        // 设置耗时
        row.put("durationMs", duration);
        // 设置请求 ID（用 track id）
        row.put("requestId", t.getId());
        // 设置 payload（events 数组）
        row.put("payload", t.getEvents() == null ? "[]" : t.getEvents());

        // 摘要行：文件名 · 进度 · 当前阶段说明
        StringBuilder msg = new StringBuilder();
        // 先放文件名
        msg.append(nz(t.getFilename()));
        // 如果有进度，追加进度百分比
        if (t.getProgress() != null) msg.append(" · ").append(t.getProgress()).append("%");
        // 如果有说明，追加说明
        if (t.getNote() != null && !t.getNote().isBlank()) msg.append(" · ").append(t.getNote());
        // 写入一句话摘要
        row.put("message", msg.toString());

        // 详情模式时添加额外字段
        if (detail) {
            // 详情里带上解析后的 events 数组
            row.put("events", parseJson(t.getEvents()));
            // 详情里带上原始进度百分比
            row.put("progress", t.getProgress());
        // 结束 if 块：详情字段补充完成
        }
        // 返回装配好的行
        return row;
        // 结束 toIngestRow 方法体：上传任务 → 台账行
    }

    /** 文档抽取记录 → 台账行。 */
    private Map<String, Object> toExtractRow(TopicFile f, Map<String, String> topicNames, boolean detail) {
        // 获取时间戳（优先用 extracted_at，没有则用 updated_at 或 uploaded_at）
        Instant when = f.getExtractedAt() != null ? f.getExtractedAt()
                // 续行：没有完成时间时退到更新时间，再退到上传时间
                : (f.getUpdatedAt() != null ? f.getUpdatedAt() : f.getUploadedAt());
        // 获取状态，空字符串作为默认值
        String status = nz(f.getStatus());
        // 失败状态级别为 ERROR，否则为 INFO
        String level = "failed".equals(status) ? "ERROR" : "INFO";

        // 构造基础台账行
        Map<String, Object> row = baseRow(
                // 续行：主键、发生时间、级别、模块、事件
                f.getId(), when, level, "extract", status,
                // 续行：主题、字典、文件名、文档 id
                f.getTopicId(), topicNames, f.getFilename(), f.getDocId());
        // 文档级没有单独的追溯 id；追溯请看 ingest 台账
        row.put("requestId", null);
        // 回带 LightRAG 文档 id
        row.put("docId", f.getDocId());

        // 获取实体数和关系数（null 转为 0）
        int ec = f.getEntityCount() == null ? 0 : f.getEntityCount();
        // 关系数：null 同样按 0 处理
        int rc = f.getRelationCount() == null ? 0 : f.getRelationCount();
        // 构造消息摘要
        row.put("message", nz(f.getFilename()) + " · " + status
                // 续行：拼上实体数与关系数
                + " · 实体 " + ec + " / 关系 " + rc);

        // payload：把这份文档的抽取台账字段打包成 JSON，详情抽屉里直接看
        Map<String, Object> p = new LinkedHashMap<>();
        // 文件名
        p.put("filename", f.getFilename());
        // 抽取状态
        p.put("status", status);
        // LightRAG 文档 id
        p.put("docId", f.getDocId());
        // 子主题 id
        p.put("subTopicId", f.getSubTopicId());
        // 命中块数
        p.put("chunksCount", f.getChunksCount());
        // 实体数
        p.put("entityCount", ec);
        // 关系数
        p.put("relationCount", rc);
        // 抽取完成时间
        p.put("extractedAt", f.getExtractedAt());
        // 上传时间
        p.put("uploadedAt", f.getUploadedAt());
        // 序列化为 JSON
        row.put("payload", toJson(p));

        // 详情模式时添加提示词快照
        if (detail) {
            // 提示词快照：这是用户需求"记录每个被抽取文档所用提示词"的展示位
            row.put("extractPrompt", f.getExtractPrompt());
        // 结束 if 块：详情字段补充完成
        }
        // 返回装配好的行
        return row;
        // 结束 toExtractRow 方法体：文档抽取记录 → 台账行
    }

    /** 问答 trace → 台账行。 */
    private Map<String, Object> toQaRow(QaTrace q, Map<String, String> topicNames, boolean detail) {
        // 构造基础台账行
        Map<String, Object> row = baseRow(
                // 续行：trace 主键、提问时间、级别固定 INFO、模块 qa、事件为模式
                q.getId(), q.getCreatedAt(), "INFO", "qa", nz(q.getMode()),
                // 续行：主题、字典；qa 行没有文件名与文档 id
                q.getTopicId(), topicNames, null, null);
        // 设置请求 ID（用 trace id）
        row.put("requestId", q.getId());

        // 获取问题文本
        String question = nz(q.getQuestion());
        // 消息摘要：问题超过 200 字符时截断
        row.put("message", question.length() > 200 ? question.substring(0, 200) + "…" : question);

        // 构造 payload
        Map<String, Object> p = new LinkedHashMap<>();
        // 查询模式
        p.put("mode", q.getMode());
        // 所属会话 id
        p.put("conversationId", q.getConversationId());
        // 完整答案
        p.put("answer", q.getAnswer());
        // 命中实体 id 列表
        p.put("entityIds", parseJson(q.getEntityIdsJson()));
        // 命中关系 id 列表
        p.put("relationIds", parseJson(q.getRelationIdsJson()));
        // 引用 id 列表
        p.put("referenceIds", parseJson(q.getReferenceIdsJson()));
        // 序列化为 JSON
        row.put("payload", toJson(p));

        // 详情模式时添加完整回答
        if (detail) {
            // 详情里才带答案全文，列表页不返回（省流量）
            row.put("answer", q.getAnswer());
        // 结束 if 块：详情字段补充完成
        }
        // 返回装配好的行
        return row;
        // 结束 toQaRow 方法体：问答 trace → 台账行
    }

    /** 会话 → 台账行。 */
    private Map<String, Object> toConversationRow(Conversation c, Map<String, String> topicNames, boolean detail) {
        // 获取状态，空字符串作为默认值
        String status = nz(c.getStatus());
        // 构造基础台账行
        Map<String, Object> row = baseRow(
                // 续行：主键、发生时间（更新优先，退到创建）、级别、模块、事件
                c.getId(), c.getUpdatedAt() != null ? c.getUpdatedAt() : c.getCreatedAt(),
                // 续行：会话行没有文件名与文档 id
                "INFO", "conversation", status,
                // 续行：主题与字典
                c.getTopicId(), topicNames, null, null);
        // 会话没有追溯 id
        row.put("requestId", null);
        // 消息用会话标题
        row.put("message", nz(c.getTitle()));

        // 构造 payload
        Map<String, Object> p = new LinkedHashMap<>();
        // 会话标题
        p.put("title", c.getTitle());
        // 会话状态（active / archived）
        p.put("status", status);
        // 记忆模式
        p.put("mode", c.getMode());
        // 来源标记
        p.put("source", c.getSource());
        // 记忆轮数
        p.put("memoryTurns", c.getMemoryTurns());
        // 摘要已覆盖的消息条数
        p.put("summaryMsgCount", c.getSummaryMsgCount());
        // 序列化为 JSON
        row.put("payload", toJson(p));
        // 返回装配好的行
        return row;
        // 结束 toConversationRow 方法体：会话 → 台账行
    }

    // ---------------------- 时间线 ----------------------

    /** ingest_track.events → el-timeline 事件列表。 */
    private List<Map<String, Object>> buildIngestTimeline(IngestTrack t) {
        // 创建事件列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 解析 events JSON
        Object parsed = parseJson(t.getEvents());
        // 如果是列表，遍历每个事件
        if (parsed instanceof List) {
            // 逐个把原始事件 Map 转成前端时间线节点
            for (Object o : (List<?>) parsed) {
                // 跳过非 Map 对象
                if (!(o instanceof Map)) continue;
                // 原始事件对象
                Map<?, ?> m = (Map<?, ?>) o;
                // 构造事件对象
                Map<String, Object> ev = new LinkedHashMap<>();
                // 事件发生时间
                ev.put("at", m.get("at"));
                // 失败阶段级别为 ERROR，否则为 INFO
                ev.put("level", "failed".equals(String.valueOf(m.get("stage"))) ? "ERROR" : "INFO");
                // 模块固定为 ingest
                ev.put("module", "ingest");
                // 事件名取阶段名
                ev.put("event", m.get("stage"));
                // 说明文案
                ev.put("message", m.get("note"));
                // 该阶段的进度百分比
                ev.put("progress", m.get("progress"));
                // 事件原始 JSON，详情抽屉展开看
                ev.put("payload", toJson(m));
                // 加入时间线列表
                out.add(ev);
            // 结束 for 循环：所有阶段事件已转换
            }
        // 结束 if 块：events 不是数组时返回空时间线
        }
        // 返回时间线
        return out;
        // 结束 buildIngestTimeline 方法体：ingest events → el-timeline
    }

    /** qa_trace → 两段式伪时间线（检索命中 / 生成答案）。 */
    private List<Map<String, Object>> buildQaTimeline(QaTrace q) {
        // 创建事件列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 解析实体 ID 列表
        Object ents = parseJson(q.getEntityIdsJson());
        // 解析关系 ID 列表
        Object rels = parseJson(q.getRelationIdsJson());
        // 解析引用 ID 列表
        Object refs = parseJson(q.getReferenceIdsJson());
        // 解析 chunk 列表
        Object chunks = parseJson(q.getChunksJson());

        // 构造检索事件
        Map<String, Object> ev1 = new LinkedHashMap<>();
        // 时间用提问时间（qa_trace 只有这一列）
        ev1.put("at", q.getCreatedAt() == null ? null : q.getCreatedAt().toEpochMilli());
        // 检索事件固定 INFO
        ev1.put("level", "INFO");
        // 模块 qa
        ev1.put("module", "qa");
        // 事件名 retrieve
        ev1.put("event", "retrieve");
        // 消息摘要：显示命中的实体/关系/引用/chunk 数量
        ev1.put("message", "检索命中 实体 " + sizeOf(ents) + " / 关系 " + sizeOf(rels)
                // 续行：再拼上引用数与块数
                + " / 引用 " + sizeOf(refs) + " / 块 " + sizeOf(chunks));
        // payload：检索参数
        Map<String, Object> p1 = new LinkedHashMap<>();
        // 查询模式
        p1.put("mode", q.getMode());
        // 用户问题
        p1.put("question", q.getQuestion());
        // 命中实体
        p1.put("entityIds", ents);
        // 命中关系
        p1.put("relationIds", rels);
        // 事件 payload 序列化
        ev1.put("payload", toJson(p1));
        // 加入时间线
        out.add(ev1);

        // 构造回答事件
        Map<String, Object> ev2 = new LinkedHashMap<>();
        // 同样用提问时间（伪时间线：没有真实生成时刻）
        ev2.put("at", q.getCreatedAt() == null ? null : q.getCreatedAt().toEpochMilli());
        // 回答事件固定 INFO
        ev2.put("level", "INFO");
        // 模块 qa
        ev2.put("module", "qa");
        // 事件名 answer
        ev2.put("event", "answer");
        // 消息摘要：回答超过 300 字符时截断
        String ans = nz(q.getAnswer());
        // 超长截断，避免时间线被长文撑开
        ev2.put("message", ans.length() > 300 ? ans.substring(0, 300) + "…" : ans);
        // 完整答案放进 payload
        ev2.put("payload", q.getAnswer());
        // 加入时间线
        out.add(ev2);
        // 返回两段式时间线
        return out;
        // 结束 buildQaTimeline 方法体：检索 + 回答两个节点
    }

    /**
     * service_log 列表 → el-timeline 事件列表（LLM 交互流水）。
     *
     * service_log 是 llm-service 主动 POST 过来的运行日志：一行 = 一次
     * LLM / 工作流节点的调用，这里按时间正序转成前端时间线能直接渲染的事件。
     */
    private List<Map<String, Object>> buildServiceTimeline(List<ServiceLog> list) {
        // 创建事件列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 遍历每条 service_log 记录
        for (ServiceLog s : list) {
            // 构造事件对象
            Map<String, Object> ev = new LinkedHashMap<>();
            // 事件时间（毫秒），空则 null
            ev.put("at", s.getCreatedAt() == null ? null : s.getCreatedAt().toEpochMilli());
            // 日志级别，缺省 INFO
            ev.put("level", s.getLevel() == null ? "INFO" : s.getLevel());
            // 模块名（chat / workflow / retriever）
            ev.put("module", nz(s.getModule()));
            // 事件名
            ev.put("event", nz(s.getEvent()));
            // 人类可读消息
            ev.put("message", nz(s.getMessage()));
            // 本次调用的耗时
            ev.put("durationMs", s.getDurationMs());
            // 链路 id，可继续下钻
            ev.put("requestId", s.getRequestId());
            // 归属主题
            ev.put("topicId", s.getTopicId());
            // 相关文档
            ev.put("docId", s.getDocId());
            // 推送方服务名
            ev.put("service", s.getService());
            // 原始 payload（JSON 解析成对象）
            ev.put("payload", parseJson(s.getPayload()));
            // 加入时间线列表
            out.add(ev);
        // 结束 for 循环：所有 service_log 已转成事件
        }
        // 返回时间线
        return out;
        // 结束 buildServiceTimeline 方法体：LLM 交互流水时间线
    }

    // ---------------------- 小工具 ----------------------

    /**
     * 组装一行的公共字段。
     *
     * 这里统一把 `_ts` 和 `_createdAt` 两个"内部字段"塞进去：
     *   - _ts         : 毫秒时间戳，排序用（null 归 0）
     *   - _createdAt  : Instant 原对象，stats 的时间范围过滤用
     * 返回给前端前会把它们删掉（见 list() 末尾）。
     */
    private Map<String, Object> baseRow(String id, Instant when, String level, String module, String event,
                                        // 参数续行：主题 id 与主题字典
                                        String topicId, Map<String, String> topicNames,
                                        // 参数续行：文件名与文档 id（部分台账没有）
                                        String filename, String docId) {
        // 创建台账行对象
        Map<String, Object> row = new LinkedHashMap<>();
        // 台账主键
        row.put("id", id);
        // 发生时间
        row.put("createdAt", when);
        // 级别
        row.put("level", level);
        // 模块
        row.put("module", module);
        // 事件
        row.put("event", event);
        // 主题 id
        row.put("topicId", topicId);
        // 从主题名称映射中获取标题
        row.put("topicTitle", topicId == null ? null : topicNames.get(topicId));
        // 文档 id
        row.put("docId", docId);
        // 摘要先留空，由各投影方法填
        row.put("message", "");
        // 耗时先留空
        row.put("durationMs", null);
        // 输入 token 恒 null（不编造）
        row.put("tokensIn", null);
        // 输出 token 恒 null（不编造）
        row.put("tokensOut", null);
        // 追溯 id 由各投影方法填
        row.put("requestId", null);
        // 原始数据由各投影方法填
        row.put("payload", null);
        // 内部字段：毫秒时间戳（排序用）
        row.put("_ts", when == null ? 0L : when.toEpochMilli());
        // 内部字段：Instant 原对象（时间范围过滤用）
        row.put("_createdAt", when);
        // 如果有文件名，添加到行中
        if (filename != null) row.put("filename", filename);
        // 返回公共字段齐全的行
        return row;
        // 结束 baseRow 方法体：所有台账行共享的骨架
    }

    /** 从行里取排序用时间戳。 */
    private static long tsOf(Map<String, Object> r) {
        // 获取 _ts 字段
        Object v = r.get("_ts");
        // 如果是数字类型，返回其 long 值；否则返回 0
        return v instanceof Number ? ((Number) v).longValue() : 0L;
        // 结束 tsOf 方法体：排序键提取
    }

    /** 逐条应用前端过滤条件。 */
    private static boolean matches(Map<String, Object> r, String module, String event, String level,
                                   // 参数续行：关键字、主题与时间范围
                                   String keyword, String topicId, Long fromMs, Long toMs) {
        // 如果指定了 module 且不匹配，返回 false
        if (!blank(module) && !module.equals(r.get("module"))) return false;
        // 如果指定了 event 且不匹配，返回 false
        if (!blank(event) && !event.equals(r.get("event"))) return false;
        // 如果指定了 level 且不匹配，返回 false
        if (!blank(level) && !level.equals(r.get("level"))) return false;
        // 如果指定了 topicId 且不匹配，返回 false
        if (!blank(topicId) && !topicId.equals(r.get("topicId"))) return false;
        // 如果不在时间范围内，返回 false
        if (!inRange((Instant) r.get("_createdAt"), fromMs, toMs)) return false;
        // 如果指定了关键字，进行关键字匹配
        if (!blank(keyword)) {
            // 转换为小写
            String kw = keyword.toLowerCase();
            // 拼接所有可搜索字段
            String hay = (nz((String) r.get("message")) + " "
                    // 续行：原始 payload 也参与搜索
                    + nz((String) r.get("payload")) + " "
                    // 续行：文件名与 id 也参与搜索
                    + nz((String) r.get("filename")) + " "
                    // 续行：最后拼上 id（链式收尾）
                    + nz((String) r.get("id"))).toLowerCase();
            // 返回是否包含关键字
            return hay.contains(kw);
        // 结束 if 块：关键字匹配完成
        }
        // 没传关键字即视为通过
        return true;
        // 结束 matches 方法体：逐条件过滤
    }

    // 时间区间判断：两个边界都可为空（表示不限）
    private static boolean inRange(Instant t, Long fromMs, Long toMs) {
        // 如果时间范围都为空，返回 true
        if (fromMs == null && toMs == null) return true;
        // 转换为毫秒时间戳
        long ms = (t == null) ? 0L : t.toEpochMilli();
        // 检查是否在起始时间之后
        if (fromMs != null && ms < fromMs) return false;
        // 检查是否在结束时间之前
        if (toMs != null && ms > toMs) return false;
        // 返回 true
        return true;
        // 结束 inRange 方法体：区间内返回 true
    }

    // 定义私有静态方法 blank，判断字符串是否为空或全空格
    private static boolean blank(String s) {
        // null 或全空白都算空
        return s == null || s.isBlank();
        // 结束 blank 方法体：空值判断
    }

    // 定义私有静态方法 nz，返回字符串本身或空字符串（null 安全）
    private static String nz(String s) {
        // null 折叠为空串，避免后续拼接出现 "null"
        return s == null ? "" : s;
        // 结束 nz 方法体：null 安全字符串
    }

    // 定义私有静态方法 sizeOf，返回列表的大小或 0
    private static int sizeOf(Object o) {
        // 只有 List 才有 size，其它类型按 0 计算
        return (o instanceof List) ? ((List<?>) o).size() : 0;
        // 结束 sizeOf 方法体：安全取元素个数
    }

    // 定义私有方法 okEntry，构造成功的单条详情响应
    private Map<String, Object> okEntry(Map<String, Object> entry) {
        // 移除内部字段
        entry.remove("_ts");
        // 移除时间范围过滤用的 Instant 字段
        entry.remove("_createdAt");
        // 构造响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记成功
        resp.put("ok", true);
        // 详情行
        resp.put("entry", entry);
        // 返回响应
        return resp;
        // 结束 okEntry 方法体：单条详情的统一包装
    }

    /** 一次性加载 topicId → 中文名。 */
    // 定义私有方法 loadTopicNames，加载主题 ID 到名称的映射
    private Map<String, String> loadTopicNames() {
        // 创建映射对象
        Map<String, String> map = new HashMap<>();
        // try 包裹：主题字典读失败只是标题为空
        try {
            // 查询所有主题
            List<Topic> topics = topicMapper.selectList(null);
            // 遍历主题列表
            for (Topic t : topics) {
                // 添加到映射
                map.put(t.getId(), t.getTitle());
            // 结束 for 循环：主题字典建好
            }
        // 捕获异常：降级为空字典
        } catch (Exception e) {
            // 查询失败时记录警告日志
            log.warn("[AdminLog] 读 topic 失败: {}", e.getMessage());
        // 结束 catch 块：主题字典兜底完成
        }
        // 返回映射
        return map;
        // 结束 loadTopicNames 方法体：id → 主题中文名
    }

    /** subTopicId → 子主题名（缓存一次全表，避免每行一次查询）。 */
    // 声明子主题名称缓存
    private Map<String, String> subTopicNamesCache;
    // 定义私有方法 subTopicName，获取子主题名称（带缓存）
    private String subTopicName(String subTopicId) {
        // 如果 subTopicId 为空或全空格，返回 null
        if (subTopicId == null || subTopicId.isBlank()) return null;
        // 如果缓存为空，初始化缓存
        if (subTopicNamesCache == null) {
            // 惰性初始化：首次调用才查表
            subTopicNamesCache = new HashMap<>();
            // try 包裹：子主题表读失败只是名称缺失
            try {
                // 遍历所有子主题
                for (var st : subTopicMapper.selectList(null)) {
                    // 添加到缓存
                    subTopicNamesCache.put(st.getId(), st.getName());
                // 结束 for 循环：子主题字典建好
                }
            // 捕获异常：降级为空字典
            } catch (Exception e) {
                // 查询失败时记录警告日志
                log.warn("[AdminLog] 读 sub_topic 失败: {}", e.getMessage());
            // 结束 catch 块：子主题字典兜底完成
            }
        // 结束 if 块：缓存初始化完成
        }
        // 从缓存返回子主题名称
        return subTopicNamesCache.get(subTopicId);
        // 结束 subTopicName 方法体：一次全表查询，后续 O(1)
    }

    // 定义私有方法 parseJson，解析 JSON 字符串为对象
    private Object parseJson(String json) {
        // 如果 JSON 为空或全空格，返回空列表
        if (json == null || json.isBlank()) return new ArrayList<>();
        // try 包裹：脏 JSON 不应让整页 500
        try {
            // 使用 ObjectMapper 解析 JSON
            return OM.readValue(json, new TypeReference<Object>() {});
        // 捕获异常：解析失败时原样返回字符串
        } catch (Exception e) {
            // 解析失败则原样返回
            return json;
        // 结束 catch 块：JSON 解析兜底完成
        }
        // 结束 parseJson 方法体：字符串 → JSON 对象
    }

    // 定义私有方法 toJson，将对象序列化为 JSON 字符串
    private String toJson(Object o) {
        // try 包裹：序列化失败时退化为 toString
        try {
            // 使用 ObjectMapper 序列化
            return OM.writeValueAsString(o);
        // 捕获异常：保证 payload 字段总有值
        } catch (Exception e) {
            // 序列化失败则转换为字符串
            return String.valueOf(o);
        // 结束 catch 块：序列化兜底完成
        }
        // 结束 toJson 方法体：对象 → JSON 字符串
    }

    // ====== ingest 端点用的取值助手 ======

    /** 取字符串；null/缺失时返回 fallback。 */
    // 定义私有静态方法 str，获取字符串值或默认值
    private static String str(Object v, String fallback) {
        // 如果为 null，返回默认值
        if (v == null) return fallback;
        // 转换为字符串
        String s = String.valueOf(v);
        // 如果为空字符串，返回默认值
        return s.isBlank() ? fallback : s;
        // 结束 str 方法体：空串也按缺失处理
    }

    /** 取整数；不是数字时返回 fallback。 */
    // 定义私有静态方法 intOf，获取整数值或默认值
    private static Integer intOf(Object v, Integer fallback) {
        // 如果是数字类型，返回整数值
        if (v instanceof Number n) return n.intValue();
        // 如果为 null，返回默认值
        if (v == null) return fallback;
        // try 包裹：字符串形态需要手工解析
        try {
            // 尝试解析为整数
            return Integer.parseInt(String.valueOf(v));
        // 捕获解析异常：非数字字符串按默认值处理
        } catch (NumberFormatException e) {
            // 解析失败则返回默认值
            return fallback;
        // 结束 catch 块：数值解析兜底完成
        }
        // 结束 intOf 方法体：数字/字符串两路解析
    }

    /**
     * 取时间：优先解析 ISO-8601 字符串；解析不了就用当前时间。
     * 外部服务给的时间格式不统一，容错比精确更重要。
     */
    // 定义私有静态方法 instantOf，获取 Instant 对象
    private static Instant instantOf(Object v, String s) {
        // 如果字符串不为空，尝试解析
        if (s != null && !s.isBlank()) {
            // try 包裹：格式不合法就继续走下面的兜底
            try {
                // 按 ISO-8601 解析外部传入的时间字符串
                return Instant.parse(s);
            // 忽略解析异常：外部格式不可控
            } catch (Exception ignored) { }
        // 结束 if 块：ISO 字符串分支结束
        }
        // 如果是数字类型，转换为 Instant
        if (v instanceof Number n) return Instant.ofEpochMilli(n.longValue());
        // 返回当前时间
        return Instant.now();
        // 结束 instantOf 方法体：字符串 → 毫秒 → 当前时间三级兜底
    }

    // 定义私有方法 writeJson，将对象序列化为 JSON 字符串
    private String writeJson(Object o) {
        // 调用 toJson 方法
        return toJson(o);
        // 结束 writeJson 方法体：语义化别名，内部复用 toJson
    }
// 结束类定义：AdminLogController 的只读台账查询能力到此结束
}
