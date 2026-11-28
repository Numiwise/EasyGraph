// 声明该类所属的包路径，对应 Spring Boot 的 controller 层
package com.lightrag.easygraph.controller;

/*
 * ============================================================================
 * DocController —— "/api/docs/*" 文档管理页 API（新增）
 * ============================================================================
 *
 * 一句话：把 topic_file 表变成"文档管理"页的可读视图。
 *
 * 端点（按"文档管理页"上的使用顺序）：
 *   GET    /api/docs                     文档列表（?topicId=&subTopicId=&status=&shareKey= + page/pageSize 分页）
 *   GET    /api/docs/{id}                单文件简版（点开列表某一行）
 *   GET    /api/docs/{id}/info           单文件完整元数据（详情页「概览」弹窗）
 *   GET    /api/docs/{id}/detail         单文件 + 原文 chunk + 实体/关系（详情页正文区）
 *   GET    /api/docs/{id}/download       下载原文（MinIO 优先，回落宿主机挂载的原文目录）
 *   GET    /api/docs/search              ES 多字段全文检索（页面顶部搜索框）
 *   GET    /api/docs/by_share/{key}      同一份原文被哪些主题/子主题引用（共享视图）
 *   GET    /api/docs/suggest-subtopic    AI 辅助选子主题（上传表单里的「帮我选」）
 *   POST   /api/docs/upload              新增文档：写台账 + 入队抽取，HTTP 立刻返回（异步）
 *   POST   /api/docs/{id}/reextract      用主题当前提示词重抽这一篇（异步）
 *   PATCH  /api/docs/{id}/subtopic       改子主题归属，并同步重打 Neo4j 的 sub_ label
 *   DELETE /api/docs/{id}                删除：最后一条映射 → 硬删原文与图/ES 数据；
 *                                        若还有别的映射在用 → 只软删当前这条映射
 *   POST   /api/docs/fix-mapping         批量给「没有子主题」的历史文档推断归属
 *   POST   /api/docs/sync-lightrag       把 LightRAG 里已抽取但台账缺失的文档补录进 topic_file
 *   POST   /api/docs/reindex-subtopic    按 Neo4j label 事后回填 sub_topic_id（修历史脏数据）
 *   POST   /api/docs/import-originals    把宿主机原文目录里的 md 批量导入并挂到子主题
 *
 * 谁调它？
 *   - 前端 DocView.vue（文档管理页）、DocDetailView.vue（文档详情页）
 *
 * 它调谁？
 *   - TopicFileMapper / TopicMapper / SubTopicMapper / IngestTrackMapper（MySQL 台账）
 *   - FileStorageService（MinIO 读写）、DocSearchService / DocIndexService（ES 检索与索引）
 *   - Neo4jClient（实体/关系/打 label）、LightRagClient / LightRagPgClient（远端文档与 chunk）
 *   - IngestTracker / PipelineRunService / RabbitPipelineClient / IngestService（抽取流水线）
 *   - TopicService / PromptProfileService / GraphCacheService（子主题兜底、提示词、图统计缓存）
 *
 * ============================================================================
 */

// 导入 Neo4j 客户端，用于查询 Neo4j 图数据库中的实体和关系
import com.lightrag.easygraph.client.Neo4jClient;
// 导入 LightRAG 客户端，用于调用 LightRAG 的文档上传、删除、查询等接口
import com.lightrag.easygraph.client.LightRagClient;
// 导入 LightRAG PostgreSQL 客户端，用于查询 LightRAG PG 表中的 chunk 文本
import com.lightrag.easygraph.client.LightRagPgClient;
// 导入抽取进度领域对象，表示文档抽取任务的进度信息
import com.lightrag.easygraph.domain.IngestTrack;
// 导入子主题领域对象，表示主题下的子分类
import com.lightrag.easygraph.domain.SubTopic;
// 导入主题领域对象，表示知识图谱的主题
import com.lightrag.easygraph.domain.Topic;
// 导入主题文件领域对象，表示文档在主题中的映射关系
import com.lightrag.easygraph.domain.TopicFile;
// 导入抽取进度映射器，用于查询和操作抽取进度表
import com.lightrag.easygraph.repository.mapper.IngestTrackMapper;
// 导入子主题映射器，用于查询和操作子主题表
import com.lightrag.easygraph.repository.mapper.SubTopicMapper;
// 导入主题文件映射器，用于查询和操作主题文件表
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// 导入主题映射器，用于查询和操作主题表
import com.lightrag.easygraph.repository.mapper.TopicMapper;
// 导入文档搜索服务，用于 Elasticsearch 全文检索
import com.lightrag.easygraph.search.DocSearchService;
// 导入抽取追踪器，用于创建和更新抽取任务进度
import com.lightrag.easygraph.service.ingest.IngestTracker;
// 导入主题服务，用于主题相关的业务逻辑
import com.lightrag.easygraph.service.topic.TopicService;
// 导入文件存储服务，用于读写 MinIO 对象存储
import com.lightrag.easygraph.storage.FileStorageService;
// 导入 SLF4J 日志记录器接口
import org.slf4j.Logger;
// 导入 SLF4J 日志工厂，用于创建日志记录器实例
import org.slf4j.LoggerFactory;
// 导入 Spring 的 @Value 注解，用于从配置文件注入属性值
import org.springframework.beans.factory.annotation.Value;
// 导入 Spring 的 ResponseEntity，用于构造 HTTP 响应
import org.springframework.http.ResponseEntity;
// 导入 Spring MVC 的注解，用于定义 REST 控制器
import org.springframework.web.bind.annotation.*;

// 导入 Java 集合框架的 ArrayList，用于动态数组
import java.util.ArrayList;
// 导入 Java 集合框架的 HashMap，用于哈希表
import java.util.HashMap;
// 导入 Java 集合框架的 LinkedHashMap，用于保持插入顺序的哈希表
import java.util.LinkedHashMap;
// 导入 Java 集合框架的 List 接口
import java.util.List;
// 导入 Java 集合框架的 Map 接口
import java.util.Map;

/**
 * DocController —— 文档管理页 API（升级版）。
 *
 * 端点：
 *   GET    /api/docs                  列文档（按主题/状态/share_key 过滤）
 *   GET    /api/docs/{id}             单文档简版
 *   GET    /api/docs/{id}/info        单文档完整元数据（主题/子主题/阶段/进度/事件/共享列表）
 *   GET    /api/docs/by_share/{key}   跨主题共享视图
 *   GET    /api/docs/search           ES 多字段全文检索
 *   DELETE /api/docs/{id}             软删
 *
 * 升级：去掉跨主题分享端点（用户说不需要 share 按钮了；保留 by_share 查询供后端其他模块查询）。
 */
// Spring MVC 注解，标记该类为 REST 控制器，所有方法返回 JSON
@RestController
// 映射该控制器的所有端点到 /api/docs 路径下
@RequestMapping("/api/docs")
// 定义文档管理控制器类，提供文档列表、详情、下载、删除、重抽取等 API
public class DocController {

    // 声明日志记录器，用于输出日志信息
    private static final Logger log = LoggerFactory.getLogger(DocController.class);

    // 依赖注入：文档映射表访问层，用于查增删改 topic_file 记录
    private final TopicFileMapper topicFileMapper;
    // 依赖注入：文件存储服务，用于读写 MinIO 对象存储
    private final FileStorageService fileStorageService;
    // 依赖注入：主题表访问层，用于查主题信息
    private final TopicMapper topicMapper;
    // 依赖注入：抽取进度追踪器，用于创建和更新抽取任务进度
    private final IngestTracker ingestTracker;
    // 依赖注入：抽取进度表访问层，用于查抽取任务记录
    private final IngestTrackMapper ingestTrackMapper;
    // 依赖注入：文档搜索服务，用于 ES 全文检索
    private final DocSearchService docSearchService;
    // 依赖注入：LightRAG 客户端，用于调用 LightRAG 接口（上传/删除文档/查询）
    private final LightRagClient lightragClient;
    // 依赖注入：llm-service 客户端（文档归类等 AI 能力，提示词在 Python 侧）
    private final com.lightrag.easygraph.client.LlmServiceClient llmService;
    // 依赖注入：从配置文件读取 LightRAG 单例 workspace 名称
    private final String singleWorkspace;
    /**
     * LightRAG 写 Neo4j 的主 label（容器 WORKSPACE=all_topics）。
     * 壳给文档打 topic_/sub_ 额外 label 时，要以它为起点 MATCH 候选节点。
     */
    private final String baseLabel;
    // 依赖注入：Neo4j 客户端，用于查询克隆图里的实体/关系/块数据
    private final Neo4jClient neo4j;
    // 依赖注入：子主题表访问层，用于查子主题信息
    private final SubTopicMapper subTopicMapper;
    // 依赖注入：LightRAG PostgreSQL 客户端，用于查 chunk 原文文本
    private final LightRagPgClient lightragPg;
    // 依赖注入：提示词服务，用于激活主题的提示词配置
    private final com.lightrag.easygraph.service.topic.PromptProfileService promptProfileService;
    // 依赖注入：图缓存服务，用于重抽取后让统计缓存失效
    private final com.lightrag.easygraph.cache.GraphCacheService graphCache;
    // 依赖注入：抽取服务，用于重抽取时复用完整上传流水线
    private final com.lightrag.easygraph.service.ingest.IngestService ingestService;

    // 依赖注入：RabbitMQ 队列客户端，用于把抽取任务推入消息队列
    private final com.lightrag.easygraph.client.RabbitPipelineClient pipelineQueue;
    // 依赖注入：管线运行服务，用于创建和管理抽取任务记录
    private final com.lightrag.easygraph.pipeline.PipelineRunService pipelineRunService;
    // 依赖注入：文档索引服务，用于删除文档时同步清空 ES 索引
    private final com.lightrag.easygraph.search.DocIndexService docIndexService;
    // 依赖注入：主题业务层，用于上传时兜底创建系统子主题「其他」
    private final com.lightrag.easygraph.service.topic.TopicService topicService;
    // 依赖注入：格式白名单服务，上传格式校验的唯一事实源（读自 LightRAG 的实际解析能力）
    private final com.lightrag.easygraph.service.ingest.SupportedFormatsService supportedFormatsService;
    // 依赖注入：上传失败诊断服务，把 LightRAG 的中文 detail 翻译成结构化诊断包（F7）
    private final com.lightrag.easygraph.service.ingest.UploadDiagnosticService uploadDiagnosticService;
    // 依赖注入：主题映射维护服务，改子主题时同步 topic_binding 的归属（问答过滤依据）
    private final com.lightrag.easygraph.service.topic.TopicBindingService topicBindingService;

    // 构造函数，通过依赖注入初始化所有字段
    public DocController(TopicFileMapper topicFileMapper,
                         // 续行参数：文件存储服务，负责文件落盘/读取与跨主题共享
                         FileStorageService fileStorageService,
                         // 续行参数：主题表 Mapper，用于取主题标题等元数据
                         TopicMapper topicMapper,
                         // 续行参数：内存进度账本，上传后前端按 trackId 轮询进度
                         IngestTracker ingestTracker,
                         // 续行参数：抽取任务表 Mapper，用于查历史抽取记录
                         IngestTrackMapper ingestTrackMapper,
                         // 续行参数：ES 检索服务，文档管理页的全文搜索走它
                         DocSearchService docSearchService,
                         // 续行参数：LightRAG HTTP 客户端，负责删除/查询远端文档
                         LightRagClient lightragClient,
                         // 从配置文件中注入 LightRAG 单例 workspace 名称，默认值为 all_topics
                         @Value("${lightrag.single-workspace:all_topics}") String singleWorkspace,
                         // 从配置文件中注入 Neo4j 主 label，默认值为 all_topics
                         @Value("${lightrag.base-label:all_topics}") String baseLabel,
                         // 续行参数：Neo4j 客户端，重抽取后查询克隆图里的实体/关系/块
                         Neo4jClient neo4j,
                         // 续行参数：子主题表 Mapper，用于查/建系统子主题「其他」
                         SubTopicMapper subTopicMapper,
                         // 续行参数：LightRAG PG 客户端，用于批量取 chunk 原文
                         LightRagPgClient lightragPg,
                         // 续行参数：提示词模板服务，重抽取时激活主题对应的 prompt
                         com.lightrag.easygraph.service.topic.PromptProfileService promptProfileService,
                         // 续行参数：图统计缓存，文档变更后要主动失效，避免首页数字陈旧
                         com.lightrag.easygraph.cache.GraphCacheService graphCache,
                         // 续行参数：抽取服务，重抽取复用完整上传流水线
                         com.lightrag.easygraph.service.ingest.IngestService ingestService,
                         // 续行参数：RabbitMQ 队列客户端，把抽取任务投递给后台 worker
                         com.lightrag.easygraph.client.RabbitPipelineClient pipelineQueue,
                         // 续行参数：管线台账服务，为每次抽取建一条可追踪的 run 记录
                         com.lightrag.easygraph.pipeline.PipelineRunService pipelineRunService,
                         // 续行参数：ES 索引服务，删除文档时同步清理索引
                         com.lightrag.easygraph.search.DocIndexService docIndexService,
                         // 续行参数：主题业务层，上传时兜底创建系统子主题
                         com.lightrag.easygraph.service.topic.TopicService topicService,
                         // 续行参数：llm-service 客户端，文档归类等 AI 能力走它
                         com.lightrag.easygraph.client.LlmServiceClient llmService,
                         // 续行参数：格式白名单服务，上传格式校验的唯一事实源
                         com.lightrag.easygraph.service.ingest.SupportedFormatsService supportedFormats,
                         // 续行参数：上传失败诊断服务（F7：把上游中文 detail 变成结构化诊断）
                         com.lightrag.easygraph.service.ingest.UploadDiagnosticService uploadDiagnostic,
                         // 续行参数：主题映射维护服务（改子主题时同步 topic_binding 归属）
                         com.lightrag.easygraph.service.topic.TopicBindingService topicBindingService) {
        // 把注入的参数保存到实例字段，供后续方法使用
        this.topicFileMapper = topicFileMapper;
        // 保存文件存储服务句柄
        this.fileStorageService = fileStorageService;
        // 保存主题 Mapper 句柄
        this.topicMapper = topicMapper;
        // 保存内存进度账本句柄
        this.ingestTracker = ingestTracker;
        // 保存抽取任务表 Mapper 句柄
        this.ingestTrackMapper = ingestTrackMapper;
        // 保存 ES 检索服务句柄
        this.docSearchService = docSearchService;
        // 保存 LightRAG HTTP 客户端句柄
        this.lightragClient = lightragClient;
        // 保存 LightRAG workspace 名称（后面拼 Neo4j label 时用）
        this.singleWorkspace = singleWorkspace;
        // 如果配置值为空，兜底使用默认值 all_topics
        this.baseLabel = (baseLabel == null || baseLabel.isBlank()) ? "all_topics" : baseLabel;
        // 保存 Neo4j 客户端句柄
        this.neo4j = neo4j;
        // 保存子主题 Mapper 句柄
        this.subTopicMapper = subTopicMapper;
        // 保存 LightRAG PG 客户端句柄
        this.lightragPg = lightragPg;
        // 保存提示词服务句柄
        this.promptProfileService = promptProfileService;
        // 保存图缓存句柄
        this.graphCache = graphCache;
        // 保存抽取服务句柄
        this.ingestService = ingestService;
        // 保存 RabbitMQ 队列客户端句柄
        this.pipelineQueue = pipelineQueue;
        // 保存管线台账服务句柄
        this.pipelineRunService = pipelineRunService;
        // 保存 ES 索引服务句柄
        this.docIndexService = docIndexService;
        // 保存主题业务层句柄
        this.topicService = topicService;
        // 保存 llm-service 客户端句柄
        this.llmService = llmService;
        // 保存格式白名单服务句柄
        this.supportedFormatsService = supportedFormats;
        // 保存上传失败诊断服务句柄
        this.uploadDiagnosticService = uploadDiagnostic;
        // 保存主题映射维护服务句柄
        this.topicBindingService = topicBindingService;
    // 构造器结束：全部依赖与配置已固定，实例化后只读使用
    }

    /**
     * GET /api/docs/supported-formats —— 当前实际支持的上传格式。
     *
     * <p>前端上传弹窗读它来决定"支持哪些后缀"，这样界面上显示的支持范围
     * 与后端真正的解析能力永远一致——装了 docling 就能上传 PDF，改了路由
     * 规则界面立刻跟着变。
     *
     * <p>响应：{@code {ok:true, extensions:[".docx",".pdf"], engines:{...}}}
     */
    // 映射 GET 请求到本方法，完整路径为 /api/docs/supported-formats
    @org.springframework.web.bind.annotation.GetMapping("/supported-formats")
    // 返回一个 Map，前端直接读 extensions 字段
    public Map<String, Object> supportedFormats() {
    // 方法体开始
        // 响应体
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记成功
        resp.put("ok", true);
        // 取一次不可变快照：后缀与引擎矩阵必然来自同一份数据，
        // 不会出现"extensions 是新快照、engines 是旧快照"的撕裂读
        // （此前两次独立调用，缓存恰好在两次之间刷新时就会错位）
        com.lightrag.easygraph.service.ingest.SupportedFormatsService.Snapshot snap =
                supportedFormatsService.snapshot();
        // 受支持的后缀列表（带前导点）
        resp.put("extensions", snap.exts());
        // 引擎能力矩阵：引擎名 → 它支持的后缀
        resp.put("engines", snap.engines());
        // 返回响应体
        return resp;
    // 方法体结束
    }

    /**
     * topicLabelOf —— 主题 id → Neo4j 的 topic_* label（与 Neo4jClient 保持一致）。
     */
    // 私有静态方法，根据主题 id 生成 Neo4j 的 topic_ 前缀 label
    private static String topicLabelOf(String topicId) {
        // 如果主题 id 为空，返回空字符串
        if (topicId == null || topicId.isBlank()) return "";
        // 拼接 topic_ 前缀，把非字母数字下划线连字符替换为下划线
        String l = ("topic_" + topicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // Neo4j label 长度限制为 63 字符，超出则截断
        if (l.length() > 63) l = l.substring(0, 63);
        // 返回清洗后的 label 字符串
        return l;
    // topicLabelOf 方法结束
    }

    /**
     * subTopicNameOf —— 查子主题名（上传响应里带上，前端可直接显示「已归到『其他』」）。
     * 查不到返 null：这不是致命问题（名字只是个提示），不抛异常打断上传。
     */
    // 私有方法，根据主题 id 和子主题 id 查询子主题名称
    private String subTopicNameOf(String topicId, String subTopicId) {
        // 如果子主题 id 为空，返回 null
        if (subTopicId == null || subTopicId.isBlank()) return null;
        // try 包住查库：命名只是提示信息，任何异常都不应打断上传主流程
        try {
            // 遍历该主题下的所有子主题
            for (SubTopic st : subTopicMapper.selectByTopicId(topicId)) {
                // 找到匹配的子主题，返回其名称
                if (subTopicId.equals(st.getId())) return st.getName();
            // for 循环结束：未命中则继续往下走返回 null
            }
        // catch 分支：故意忽略异常（ignored），查不到名字不影响业务
        } catch (Exception ignored) { }
        // 查询失败或未找到，返回 null
        return null;
    // subTopicNameOf 方法结束
    }

    /**
     * subLabelOf —— 子主题 id → Neo4j 的 sub_* label（与 Neo4jClient 保持一致）。
     */
    // 私有静态方法，根据子主题 id 生成 Neo4j 的 sub_ 前缀 label
    private static String subLabelOf(String subTopicId) {
        // 如果子主题 id 为空，返回空字符串
        if (subTopicId == null || subTopicId.isBlank()) return "";
        // 拼接 sub_ 前缀，把非字母数字下划线连字符替换为下划线
        String l = ("sub_" + subTopicId).replaceAll("[^a-zA-Z0-9_\\-]", "_");
        // Neo4j label 长度限制为 63 字符，超出则截断
        if (l.length() > 63) l = l.substring(0, 63);
        // 返回清洗后的 sub_* label
        return l;
    // subLabelOf 方法结束
    }

    /**
     * GET /api/docs —— 列文档（带可选过滤 + 分页）。
     *
     * 过滤字段：
     * @param topicId    只列该主题（NULL = 全部）
     * @param subTopicId 只列该子主题（NULL = 全部子主题/主题总图）
     * @param status     pending / processing / extracted / failed（NULL = 全部）
     * @param shareKey   按 share_key 找跨主题引用（互斥，会跳过其它过滤）
     * @param page       页码（从 1 开始；默认 1）
     * @param pageSize   一页多少（默认 20；上限 100）
     *
     * 响应：{ok, count, total, page, pageSize, totalPages, files}
     *   - count:    本页大小
     *   - total:    全量总数（用于分页 UI）
     *   - totalPages: 向上取整的总页数
     *
     * 用户要求："一页 20 个文档，加页面跳转、下一页等，按行业常规标准，允许用户选择多少文档一页，上限 100，可选 20,30,40 等，每 10 一跳"。
     */
    // Spring MVC 注解，映射 GET 请求到该端点
    @GetMapping
    // 列出文档列表，支持按主题、子主题、状态、分享键过滤和分页
    public Map<String, Object> list(@RequestParam(required = false) String topicId,
                                    // 标记参数从查询参数中提取，表示要筛选的子主题 id
                                    @RequestParam(required = false) String subTopicId,
                                    // 标记参数从查询参数中提取，表示要筛选的文档状态
                                    @RequestParam(required = false) String status,
                                    // 标记参数从查询参数中提取，表示要按分享键查找跨主题引用
                                    @RequestParam(required = false) String shareKey,
                                    // 标记参数从查询参数中提取，表示页码，默认第 1 页
                                    @RequestParam(defaultValue = "1") int page,
                                    // 标记参数从查询参数中提取，表示每页数量，默认 20 条
                                    @RequestParam(defaultValue = "20") int pageSize) {
        // 创建响应对象（LinkedHashMap 保持插入顺序）
        Map<String, Object> resp = new LinkedHashMap<>();
        // 兜底：page ≥ 1，pageSize ∈ [10, 100]
        int realPage = Math.max(page, 1);
        // 页大小夹逼到 10~100：防止 ?pageSize=100000 直接把库拉爆
        int realSize = Math.min(Math.max(pageSize, 10), 100);
        // 计算分页偏移量（从第几条开始查）
        int offset = (realPage - 1) * realSize;
        // 声明文件列表变量：分页路径与 shareKey 路径共用同一个变量承载结果
        List<TopicFile> files;
        // 总条数初始为 0，两条查询路径都会覆盖它
        long total = 0;
        // shareKey 路径保持单文件列表（不分页）；其它路径用统一分页
        if (shareKey != null && !shareKey.isBlank()) {
            // 按分享键查询所有引用该文件的记录
            files = topicFileMapper.selectByShareKey(shareKey);
            // 总数就是查到的数量
            total = files.size();
        // else 分支：常规过滤 + 分页，走 listWithFilters / countWithFilters
        } else {
            // 按过滤条件分页查询文档列表
            files = topicFileMapper.listWithFilters(emptyToNull(topicId), emptyToNull(subTopicId), emptyToNull(status), realSize, offset);
            // 查询符合条件的文档总数
            total = topicFileMapper.countWithFilters(emptyToNull(topicId), emptyToNull(subTopicId), emptyToNull(status));
        // if-else 块结束：files / total 两条路径都已有值
        }
        // 计算总页数（向上取整）
        long totalPages = (total + realSize - 1) / realSize;
        // 列表查询本身成功，先置 ok=true，前端据此渲染表格
        resp.put("ok", true);
        // 给每条文档记录补充主题标题、子主题名等展示字段
        resp.put("files", enrich(files));
        // 本页条数：前端分页器显示"当前页 x 条"
        resp.put("count", files.size());
        // 全量总数：分页组件算页码总数用
        resp.put("total", total);
        // 回显生效页码，便于前端纠正越界请求
        resp.put("page", realPage);
        // 回显生效页大小（可能被夹到 10~100）
        resp.put("pageSize", realSize);
        // 总页数：前端渲染"下一页/末页"按钮的边界
        resp.put("totalPages", totalPages);
        // 返回组装好的分页响应
        return resp;
    // list 方法结束：返回 { ok, files, count, total, page, pageSize, totalPages }
    }
    // 把空字符串转成 null，方便后续逻辑判断
    private static String emptyToNull(String s) { return (s == null || s.isBlank()) ? null : s; }

    /**
     * GET /api/docs/{id} —— 单文件详情。
     */
    // Spring MVC 注解，映射 GET 请求到该端点，路径参数为文档 id
    @GetMapping("/{id}")
    // 获取单个文档的详情信息
    public Map<String, Object> get(@PathVariable String id) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 按 id 查询文档记录
        TopicFile tf = topicFileMapper.selectById(id);
        // 主键查不到说明 id 非法或已被物理删除，返回 ok=false 而不是空对象
        if (tf == null) {
            // 文档不存在，返回错误
            resp.put("ok", false);
            // 错误码供前端做本地化提示
            resp.put("error", "file not found");
            // 直接返回，避免后面 enrich(null) 触发空指针
            return resp;
        // if 块结束：文档不存在时已提前返回
        }
        // 给文档记录补充展示字段（主题标题、子主题名等）
        List<Map<String, Object>> enriched = enrich(List.of(tf));
        // 查询成功，置 ok=true
        resp.put("ok", true);
        // enrich 保证了只返回一条，取第 0 个即本文档
        resp.put("file", enriched.get(0));
        // 返回单文档响应
        return resp;
    // get 方法结束：返回 { ok, file }
    }

    /**
     * GET /api/docs/{id}/info —— 单文档完整元数据（文档管理详情页用）。
     *
     * 字段：
     *   file              文档基本信息（enrich 输出）
     *   topic             主题信息（id + title + description）
     *   subTopic          子主题信息（NULL = 主题全部）
     *   track             抽取进度（stage / progress / note / events）
     *   references        跨主题引用：同 share_key 的所有记录
     *   lightragWorkspace 单例 LightRAG 的 workspace 名（= topicId）
     */
    // Spring MVC 注解，映射 GET 请求到该端点，路径参数为文档 id
    @GetMapping("/{id}/info")
    // 获取单个文档的完整元数据信息
    public Map<String, Object> info(@PathVariable String id) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 按 id 查询文档记录
        TopicFile tf = topicFileMapper.selectById(id);
        // 主键查不到说明这条映射已被删除，直接返回错误对象
        if (tf == null) {
            // 文档不存在，返回错误
            resp.put("ok", false);
            // 给前端一个稳定的错误码
            resp.put("error", "file not found");
            // 提前结束，避免后续空指针
            return resp;
        // if 块结束：映射不存在时已提前返回错误体
        }
        // 1) 文档基础 + enrich（带 topicTitle）
        List<Map<String, Object>> enriched = enrich(List.of(tf));
        // 元数据读取成功
        resp.put("ok", true);
        // 文档主体字段（enrich 后含主题/子主题展示名）
        resp.put("file", enriched.get(0));

        // 2) 主题详情
        if (tf.getTopicId() != null) {
            // 查询主题信息
            Topic t = topicMapper.selectById(tf.getTopicId());
            // 主题可能已被删除，只有存在时才回填，避免影响其他字段
            if (t != null) {
                // 构造主题信息对象
                Map<String, Object> topic = new LinkedHashMap<>();
                // 主题主键
                topic.put("id", t.getId());
                // 主题标题，详情页头部展示
                topic.put("title", t.getTitle());
                // 主题描述，详情页概览展示
                topic.put("description", t.getDescription());
                // 主题状态（创建中/就绪等），前端据此决定按钮可用性
                topic.put("status", t.getStatus());
                // 写入响应
                resp.put("topic", topic);
            // if 块结束：主题存在时已填充 topic 字段
            }
        // if 块结束：topicId 为空则整段跳过
        }
        // 3) 子主题：当前 TopicFile 记录的 sub_topic_id 只是个 id；查 sub_topic 表
        if (tf.getSubTopicId() != null) {
            // 简化：直接返 subTopicId 字符串，避免额外依赖 SubTopicMapper
            //   文档管理详情里展示"子主题: g0X_人物与文献"已经够用
            resp.put("subTopicId", tf.getSubTopicId());
        // if 块结束：未归属子主题时不输出该字段
        }
        // 4) 抽取进度：找该文件最新一条 ingest_track
        List<IngestTrack> tracks = ingestTrackMapper.selectList(
                // 续行：用 MyBatis-Plus QueryWrapper 拼条件，等价于 where topic_id=? and filename=?
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<IngestTrack>()
                        // 续行：限定同一主题
                        .eq("topic_id", tf.getTopicId())
                        // 续行：限定同一文件名
                        .eq("filename", tf.getFilename())
                        // 续行：按更新时间倒序，最新记录排第一
                        .orderByDesc("updated_at")
                        // 续行：SQL 末尾直接追加 LIMIT 1，只取最新一条
                        .last("LIMIT 1")
        // 结束 selectList 的参数列表：Wrapper 构建完毕，交给 MyBatis-Plus 执行
        );
        // 有历史抽取记录才回填 track 字段
        if (!tracks.isEmpty()) {
            // 取最新一条抽取进度记录
            IngestTrack tr = tracks.get(0);
            // 进度对象：前端轮询/展示用
            Map<String, Object> track = new LinkedHashMap<>();
            // trackId 供前端继续轮询该任务的实时进度
            track.put("trackId", tr.getId());
            // 当前阶段（如 parsing / extracting / done）
            track.put("stage", tr.getStage());
            // 百分比进度 0~100
            track.put("progress", tr.getProgress());
            // 阶段说明文案
            track.put("note", tr.getNote());
            // events 反序列化
            track.put("events", parseEvents(tr.getEvents()));
            // 最近更新时间，前端显示"x 分钟前"
            track.put("updatedAt", tr.getUpdatedAt());
            // 任务创建时间
            track.put("createdAt", tr.getCreatedAt());
            // 写入响应
            resp.put("track", track);
        // if 块结束：无抽取记录时不输出 track 字段
        }
        // 5) 跨主题引用（share_key 相同的记录）：让用户知道这个文件还被谁用
        if (tf.getShareKey() != null && !tf.getShareKey().isBlank()) {
            // 查询所有引用该文件的记录
            List<TopicFile> refs = topicFileMapper.selectByShareKey(tf.getShareKey());
            // 给引用记录补充展示字段
            List<Map<String, Object>> refsOut = enrich(refs);
            // 标记"自己"
            for (Map<String, Object> r : refsOut) {
                // id 与请求参数相同的那条即当前文档，前端据此高亮
                if (id.equals(r.get("id"))) r.put("isSelf", true);
            // for 循环结束：引用列表逐条标记完毕
            }
            // 引用列表写回响应
            resp.put("references", refsOut);
            // 回显 shareKey，前端可据此调 by_share 接口
            resp.put("shareKey", tf.getShareKey());
        // if 块结束：无 shareKey 说明是单主题独有文件
        }
        // 6) 子主题名 + 子主题描述（前端"概览"弹窗展示用）
        if (tf.getSubTopicId() != null && !tf.getSubTopicId().isBlank()) {
            // 查询子主题信息
            var st = subTopicMapper.selectById(tf.getSubTopicId());
            // 子主题被删时跳过，避免空指针
            if (st != null) {
                // 子主题名，概览弹窗标题
                resp.put("subTopicName", st.getName() == null ? "" : st.getName());
                // 子主题描述，概览弹窗正文；null 归一为空串防止前端 undefined
                resp.put("subTopicDescription", st.getDescription() == null ? "" : st.getDescription());
            // if 块结束：子主题存在时才输出名称与描述
            }
        // if 块结束
        }
        // 7) 实体 / 关系数（前端"概览"弹窗展示用；跟 list 用同一份算法）
        //    chunks_count=0 → 返 null（前端显示"未抽取"）
        Integer[] er = entityRelationCountOf(tf);
        // 第 0 位是实体数；数组为 null 表示未抽取，输出 null 让前端显示"—"
        resp.put("entityCount", er == null ? null : er[0]);
        // 第 1 位是关系数
        resp.put("relationCount", er == null ? null : er[1]);
        // 返回完整元数据
        return resp;
    // info 方法结束：返回文档详情页所需的全部区块
    }

    /**
     * GET /api/docs/{id}/detail —— 文档详情页数据（块 + 实体 + 关系，来自克隆图）。
     *
     * 数据链路（用户要求"点击文件跳转详情，能看到块、实体列表、关系列表"）：
     *   1) topic_file 拿 shareKey（= LightRAG docId 前 32 位）+ 归属（topic/subTopic）
     *   2) Neo4j 克隆图按 source_id CONTAINS 'doc-{shareKey}' 过滤：
     *      - 实体：该文档贡献的全部实体（name/type/description/filePath）
     *      - 关系：两端实体都来自该文档的边（source/rel/target）
     *      - 块：   从实体 source_id 拆出的 chunk id 全集（doc-xxx-chunk-000…）
     *   3) 检索范围：文档挂在子图则只查该子图；挂在主题（subTopicId 空）则遍历所有子图
     *      （并集），Java 层按 name 去重。
     *
     * 响应：{
     *   ok, file:{…}, topic, subTopicId, subTopicLabel,
     *   chunks: ["doc-xxx-chunk-000", …],
     *   entities: [{name, type, description, filePath}],
     *   relations: [{source, rel, target}]
     * }
     */
    // Spring MVC 注解，映射 GET 请求到该端点，路径参数为文档 id
    @GetMapping("/{id}/detail")
    // 获取文档详情页数据，包括块、实体、关系
    public Map<String, Object> detail(@PathVariable String id) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 按 id 查询文档记录
        TopicFile tf = topicFileMapper.selectById(id);
        // 映射不存在就没法拿到 shareKey/docId，只能直接返回失败
        if (tf == null) {
            // 文档不存在，返回错误
            resp.put("ok", false);
            // 中文错误文案直接给前端提示
            resp.put("error", "文档不存在");
            // 提前结束方法
            return resp;
        // if 块结束：映射不存在时已提前返回
        }
        // 记录已查到，先置成功标记
        resp.put("ok", true);
        // 1) 基础元数据（复用 enrich：含 topicTitle/subTopicName 等展示字段）
        List<Map<String, Object>> enriched = enrich(List.of(tf));
        // 空列表兜底成空 Map，保证 JSON 结构稳定（前端不用判空）
        resp.put("file", enriched.isEmpty() ? Map.of() : enriched.get(0));
        // 查询主题信息
        Topic t = topicMapper.selectById(tf.getTopicId());
        // 主题不存在时给空 Map，避免响应中出现 null 字段
        resp.put("topic", t != null ? t : Map.of());
        // 顶层冗余一份 subTopicName（详情页直接用，免得到 file 字段里翻）
        String subName = "";
        // 只有归属子主题时才去查名称
        if (tf.getSubTopicId() != null && !tf.getSubTopicId().isBlank()) {
            // 查询子主题信息
            var st = subTopicMapper.selectById(tf.getSubTopicId());
            // 子主题存在才覆盖，name 为 null 时归一为空串
            if (st != null) subName = st.getName() == null ? "" : st.getName();
        // if 块结束：subName 保持 "" 表示未归类
        }
        // 顶层子主题名，详情页标题旁展示
        resp.put("subTopicName", subName);
        // 顶层子主题 id，空值时给空串而非 null
        resp.put("subTopicId", tf.getSubTopicId() != null ? tf.getSubTopicId() : "");

        // 1.5) 原文内容（Markdown 渲染用；用户要求"原文页签显示原文"）
        //      与 download 端点同样的取文件逻辑，转字符串返回
        try {
            // 获取存储路径
            String sp = tf.getStoragePath() == null ? "" : tf.getStoragePath();
            // 先声明字节容器，两条读取路径都往它里面写
            byte[] bytes = null;
            // MinIO key 的判定：非空且不是 LightRAG 内部前缀
            if (!sp.isBlank() && !sp.startsWith("lightrag-internal/")) {
                // 路径 1：从 MinIO 对象存储读取
                bytes = fileStorageService.read(sp);
            // else 分支：storage_path 是 LightRAG 内部记录，去挂载目录找原文
            } else {
                // 路径 2：从容器内 /var/lightrag/originals/ 找原文
                java.io.File originalFile = locateOriginalInMountedDir(tf);
                // 找到且确实存在才读，避免 NoSuchFileException
                if (originalFile != null && originalFile.exists()) {
                    // 读取本地文件字节
                    bytes = java.nio.file.Files.readAllBytes(originalFile.toPath());
                // if 块结束：未命中则 bytes 仍为 null
                }
            // if-else 块结束：两条读取路径已尝试
            }
            // 转成 UTF-8 字符串返回
            resp.put("rawContent", bytes != null ? new String(bytes, java.nio.charset.StandardCharsets.UTF_8) : "");
        // catch 分支：原文读不到时给空串，详情页其他区块照常展示
        } catch (Exception e) {
            // 读取失败，返回空字符串
            resp.put("rawContent", "");
        // catch 块结束
        }

        // 2) 确定检索范围 label（：一个 scope 只对应一个 label）
        //    - 文档挂在子图 → sub_<subTopicId>（子图节点是 topic_<tid> 的子集，够用）
        //    - 文档挂在主题   → topic_<topicId>（主题总图，含全部子图节点）
        //    注意：这里只用来圈定"从哪片图里找这篇文档的节点"，随后还会用
        //    source_id CONTAINS doc-<id> 精确收窄到本文档，所以范围宁可大不要小。
        String scopeLabel;
        // subLabel 单独留一份：响应里要回给前端做跳转（未归子图时为空串）
        String subLabel = "";
        // 归属子主题时优先用更窄的 sub_* label
        if (tf.getSubTopicId() != null && !tf.getSubTopicId().isBlank()) {
            // 计算子主题的 Neo4j label
            subLabel = subLabelOf(tf.getSubTopicId());
            // scope 收敛到该子图的节点集合
            scopeLabel = subLabel;
        // else 分支：未归子主题，用主题大图 label 作为检索范围
        } else {
            // 计算主题的 Neo4j label
            scopeLabel = topicLabelOf(tf.getTopicId());
        // if-else 块结束：scopeLabel 已确定
        }
        // 回给前端，便于"查看子图"按钮直接拼路由
        resp.put("subTopicLabel", subLabel);

        // 3) 从克隆图抽该文档的实体 / 关系 / 块
        //    文档的 docId 优先用台账里记录的 LightRAG document_id；
        //    历史数据（未回填 doc_id）退回 "doc-" + shareKey 的老口径。
        String docId = (tf.getDocId() != null && !tf.getDocId().isBlank())
                // 续行：首选台账里回填的 LightRAG document_id
                ? tf.getDocId()
                // 续行：兜底用 doc- + shareKey 拼出老口径 id；shareKey 也为空则给空串
                : (tf.getShareKey() != null ? "doc-" + tf.getShareKey() : "");
        // 实体结果先放进可变 List，便于后续批量追加
        List<Map> entities = new java.util.ArrayList<>();
        // 关系结果同理
        List<Map> relations = new java.util.ArrayList<>();
        // 块 id 用 TreeSet：天然去重且按字典序输出（chunk-000、chunk-001…）
        java.util.Set<String> chunkIds = new java.util.TreeSet<>();
        // 两个关键参数都有效才查图，避免空 label / 空 id 触发全图扫描
        if (!scopeLabel.isBlank() && !docId.isBlank()) {
            // 实体（上限 2000：一篇长文档可能抽出上千实体）
            entities.addAll(neo4j.entitiesByDocId(scopeLabel, docId, 2000));
            // 关系（两端都来自本文档；上限 5000）
            relations.addAll(neo4j.relationsByDocId(scopeLabel, docId, 5000));
            // chunk id 全集（TreeSet 自动排序）
            chunkIds.addAll(neo4j.chunkIdsByDocId(scopeLabel, docId));
        // if 块结束：参数缺失时三个集合保持空
        }
        // 块 id 列表（详情页"块"页签的键）
        resp.put("chunks", new java.util.ArrayList<>(chunkIds));

        // 3.5) 把 chunk id 列表转成"块原文文本"（用户要求"看的块只是块名称而不是块具体文本，请修正"）。
        // 数据源：LightRAG PG 表 lightrag_doc_chunks（id → content）。
        // 流程：先按 chunk id 一次性查 PG 拿文本，存成 Map<id, content>；
        //       然后按 chunk idx 顺序输出 [{chunkId, chunkIdx, content, contentPreview}]，
        //       其中 contentPreview = 前 200 字（UI 列表用），content = 完整文本（展开后看）。
        java.util.Map<String, String> chunkTexts = new java.util.LinkedHashMap<>();
        // 有块才查 PG，避免一次无意义的全表往返
        if (!chunkIds.isEmpty()) {
            // 批量查询 chunk 文本
            for (Map<String, String> c : lightragPg.getChunkTexts(new java.util.ArrayList<>(chunkIds))) {
                // 以 chunkId 为键缓存原文，下面按 id 取用
                chunkTexts.put(c.get("chunkId"), c.get("content"));
            // for 循环结束：PG 返回的每一行都已进 map
            }
        // if 块结束：无块时 chunkTexts 为空 map
        }
        // 块展示项列表，最终序列化成前端"块"页签的数组
        List<Map<String, Object>> chunkItems = new java.util.ArrayList<>();
        // 正则表达式提取 chunk 索引
        java.util.regex.Pattern idxPat = java.util.regex.Pattern.compile("-chunk-(\\d+)$");
        // 按 TreeSet 的字典序输出，块顺序稳定
        for (String cid : chunkIds) {
            // 构造 chunk 对象
            Map<String, Object> it = new java.util.LinkedHashMap<>();
            // 块 id 原样返回，前端点击可再查详情
            it.put("chunkId", cid);
            // 索引默认 -1：解析失败时前端显示"—"而不是报错
            int idx = -1;
            // try 包住正则与数字解析：非法 id 不应打断整个列表
            try {
                // 从 chunk id 中提取索引
                java.util.regex.Matcher m = idxPat.matcher(cid);
                // 命中 -chunk-NNN 才取第 1 组并转 int
                if (m.find()) idx = Integer.parseInt(m.group(1));
            // catch 分支：正则或数字转换失败就保留 -1
            } catch (Exception ignore) {}
            // 块序号，前端用于"第 N 块"标题
            it.put("chunkIdx", idx);
            // 获取 chunk 文本
            String text = chunkTexts.getOrDefault(cid, "");
            // 完整原文，展开块详情时使用
            it.put("content", text);
            // 预览：去掉换行 + 截前 160 字（保证一屏内能看到开头）
            String preview = text == null ? "" : text.replaceAll("\\s+", " ").trim();
            // 超长则截断并补省略号，避免单行撑爆列表
            if (preview.length() > 160) preview = preview.substring(0, 160) + "…";
            // 列表用的短文本
            it.put("contentPreview", preview);
            // 加入块列表
            chunkItems.add(it);
        // for 循环结束：所有块 id 都已转成展示项
        }
        // 块展示项写回响应
        resp.put("chunkItems", chunkItems);

        // 实体列表（来源 Neo4j 克隆图）
        resp.put("entities", entities);
        // 关系列表
        resp.put("relations", relations);
        // 块总数
        resp.put("chunkCount", chunkIds.size());
        // 实体总数（与列表长度一致，便于前端展示徽标）
        resp.put("entityCount", entities.size());
        // 关系总数
        resp.put("relationCount", relations.size());
        // 返回文档详情页响应
        return resp;
    // detail 方法结束：返回文件信息 + 主题 + 原文 + 块/实体/关系
    }

    /**
     * GET /api/docs/{id}/download —— 下载文件本体。
     *
     * 路径（用户要求"放对象存储 + 允许下载"）：
     *   1) storagePath 不以 lightrag-internal/ 开头（= MinIO key） → FileStorageService.read
     *   2) storagePath 以 lightrag-internal/ 开头（= LightRAG 内部记录）→ 文件本体其实在容器内
     *      "/var/lightrag/originals/{sub_topic_chinese_name}/Markdown转写/xxx.md"。
     *      用 shareKey 反查 Neo4j 拿 sub_topic_label → sub_topic.name → 拼路径，
     *      然后用 "最长公共子串" 在该子目录里找最匹配文件，读字节给用户。
     *      （原文目录是宿主机 bind 进来的只读卷，import-originals 已经验证存在）。
     */
    // Spring MVC 注解，映射 GET 请求到该端点，路径参数为文档 id
    @GetMapping("/{id}/download")
    // 下载文件本体，支持从 MinIO 或本地原文目录读取
    public ResponseEntity<?> download(@PathVariable String id) {
        // 按 id 查询文档记录
        TopicFile tf = topicFileMapper.selectById(id);
        // 映射不存在直接回 404 空体，浏览器拿到的是标准未找到状态
        if (tf == null) return ResponseEntity.notFound().build();
        // 获取存储路径
        String sp = tf.getStoragePath() == null ? "" : tf.getStoragePath();
        // 获取文件名（用于下载时的响应头）
        String filename = tf.getFilename() == null ? "document.md" : tf.getFilename();
        // try 包住 IO：磁盘/对象存储异常统一转 500 而不是抛栈
        try {
            // 字节容器：两条读取路径共用
            byte[] bytes = null;
            // 路径 1：MinIO object key
            if (!sp.isBlank() && !sp.startsWith("lightrag-internal/")) {
                // 从 MinIO 读取文件字节
                bytes = fileStorageService.read(sp);
            // else 分支：走容器内挂载目录
            } else {
                // 路径 2：从容器内 /var/lightrag/originals/ 找原文
                java.io.File originalFile = locateOriginalInMountedDir(tf);
                // 只有找到真实文件才读
                if (originalFile != null && originalFile.exists()) {
                    // 读取本地文件字节
                    bytes = java.nio.file.Files.readAllBytes(originalFile.toPath());
                    // 使用本地文件的真实文件名
                    filename = originalFile.getName();
                // if 块结束：未命中时 filename 保持台账里的名字
                }
            // if-else 块结束
            }
            // 两条路径都没拿到内容，说明文件确实不存在
            if (bytes == null) {
                // 文件不存在，返回 404
                return ResponseEntity.status(404).body(Map.of(
                    // 失败标记
                    "ok", false,
                    // 说明两条查找路径都试过了
                    "error", "找不到原文（既不在对象存储也不在本地原文目录）"
                // 结束 Map.of 的键值对列表
                ));
            // if 块结束：文件确实不存在，已返回 404
            }
            // URL 编码文件名（支持中文文件名）
            String encoded = java.net.URLEncoder.encode(filename, java.nio.charset.StandardCharsets.UTF_8)
                    // 续行：URLEncoder 会把空格编成 +，这里换成 %20 以符合 RFC 3986
                    .replace("+", "%20");
            // 构造下载响应（设置响应头）
            return ResponseEntity.ok()
                    // 续行：声明二进制流，浏览器按附件下载
                    .header("Content-Type", "application/octet-stream")
                    // 续行：filename* 的 UTF-8 形式，中文文件名才不会乱码
                    .header("Content-Disposition", "attachment; filename*=UTF-8''" + encoded)
                    // 续行：响应体即文件字节
                    .body(bytes);
        // catch 分支：读取失败统一 500，并把异常消息带回前端便于排查
        } catch (Exception e) {
            // 读取失败，返回 500
            return ResponseEntity.status(500).body(Map.of(
                // 失败标记
                "ok", false,
                // 原始异常信息（含文件路径等线索）
                "error", "读取失败：" + e.getMessage()
            // 结束 Map.of 的键值对列表
            ));
        // catch 块结束
        }
    // download 方法结束：正常时返回 200 + 文件字节流
    }

    /**
     * GET /api/docs/{id}/validation —— 读取这篇文档的校验报告（准入 / 保真）。
     *
     * <p>背景：LightRAG 侧有两道校验闸门——
     *   - <b>准入校验（admission）</b>：文件入队前判断"允不允许进流水线"
     *     （格式是否支持、是否为空、是否加密、是否需要 OCR 分支）；
     *   - <b>保真校验（fidelity）</b>：转成 Markdown 之后判断"转换过程有没有丢信息"
     *     （覆盖率、乱码比例、表格/公式/标题结构差异、缺页）。
     *   两份报告落在 {@code doc_status.metadata["validation_reports"]} 下，
     *   LightRAG 用 {@code GET /documents/{doc_id}/validation} 原样吐出。
     *   报告算出来却没人看得见，等于没算——这个端点就是把它接到前端。
     *
     * <p>id 是 <b>EasyGraph 的 topic_file.id</b>，不是 LightRAG 的 doc_id：
     *   前端手上只有 topic_file.id，LightRAG 的 doc_id 要靠台账里的 doc_id 列换。
     *   台账里 doc_id 为空 = 这篇文档还没被抽取过，自然没有报告。
     *
     * <p>响应（camelCase，前端友好）：
     * <pre>
     * {
     *   ok: true,
     *   docId: "doc-xxx",          // 台账里记录的 LightRAG 文档 id
     *   hasReports: true,          // 是否存在任一份报告
     *   status: "PROCESSED",       // LightRAG 侧的文档状态
     *   parseEngine: "native",     // 解析引擎
     *   parseFormat: "lightrag",   // 解析格式
     *   errorMsg: null,            // 失败原因（状态为 FAILED 时有值）
     *   admission: {...},          // 准入报告（可为 null）
     *   fidelity: {...},           // 保真报告（可为 null）
     *   diagnostic: {...},         // 结构化失败诊断（可为 null）
     *   updatedAt: "..."           // 上游最后更新时间
     * }
     * </pre>
     *
     * <p>{@code diagnostic} 是 F7 的失败诊断包（阶段 / 原因 / 说明 / 修复建议 /
     * 证据），由 LightRAG 原样透传：上游有就带上，没有就是 null。它与两份报告
     * 是互补的两件事——报告说"闸门发现了什么"，诊断说"这次为什么失败、该做什么"。
     *
     * <p>降级语义（重要）：
     *   - LightRAG 不可达 / 超时 → 返回 {@code {ok:true, hasReports:false, degraded:true,
     *     message:"暂无法获取校验报告，请确认 LightRAG 服务状态"}}，
     *     <b>不抛 500</b>——前端要能展示"降级态"而不是整页报错；
     *   - LightRAG 里没有这篇文档（404）→ 同样按"没有报告"处理。
     */
    // Spring MVC 注解，映射 GET 请求到本端点
    @GetMapping("/{id}/validation")
    // 读取校验报告；不可达时降级返回而不是 500
    public Map<String, Object> validation(@PathVariable String id) {
        // 响应容器（保持字段顺序，前端读起来稳定）
        Map<String, Object> resp = new LinkedHashMap<>();
        // ok 恒为 true：本端点不失败，只表达"有没有报告"
        resp.put("ok", true);
        // 按 id 查询文档台账
        TopicFile tf = topicFileMapper.selectById(id);
        // 台账不存在：没有这篇文档，自然也没有报告
        if (tf == null) {
            // 没有报告
            resp.put("hasReports", false);
            // 文档 id 回传（就是路径里的 id）
            resp.put("docId", null);
            // 说明原因
            resp.put("message", "文档不存在或已被删除");
            // 返回
            return resp;
        // if 块结束：台账存在时继续
        }
        // 台账里记录的 LightRAG 文档 id（抽取成功后才会有值）
        String docId = tf.getDocId();
        // docId 为空 = 尚未完成抽取，LightRAG 那边还没有这条记录
        if (docId == null || docId.isBlank()) {
            // 没有报告（不是错误，是"还没抽完"）
            resp.put("hasReports", false);
            // docId 为空
            resp.put("docId", null);
            // 台账状态回传，前端可据此显示"处理中"
            resp.put("status", tf.getStatus());
            // 友好提示
            resp.put("message", "该文档尚未完成抽取，暂时没有校验报告");
            // 返回
            return resp;
        // if 块结束：docId 存在时才去问 LightRAG
        }
        // 有 docId：回传它，前端可用于跳转/排查
        resp.put("docId", docId);
        // try 包住远端调用：LightRAG 挂了不能连带把详情页弄挂
        try {
            // 调 LightRAG 的校验报告端点（内部已有 10s 超时与错误翻译）
            Map<String, Object> raw = lightragClient
                    .validationReport(lightragClient.baseUrl(), docId)
                    // 同步取回结果（控制器是同步模型）
                    .block();
            // 上游返回空（异常已被 onErrorMap 处理，这里是正常但无内容）
            if (raw == null || raw.isEmpty()) {
                // 按"没有报告"处理
                resp.put("hasReports", false);
                // 提示
                resp.put("message", "校验报告暂不可用");
                // 返回
                return resp;
            // if 结束
            }
            // 正常路径：把上游字段转成 camelCase 回传
            // 注意：LightRAG 的 DocumentValidationResponse 没有 ok 字段，
            // 能走到这里说明上游是 2xx，直接按业务字段取值即可。
            resp.put("hasReports", Boolean.TRUE.equals(raw.get("has_reports")));
            // 文档状态（PROCESSED / FAILED / PENDING …）
            resp.put("status", raw.get("status"));
            // 解析引擎（native / mineru / docling / legacy）
            resp.put("parseEngine", raw.get("parse_engine"));
            // 解析格式（lightrag / raw）
            resp.put("parseFormat", raw.get("parse_format"));
            // 错误信息（失败时有值）
            resp.put("errorMsg", raw.get("error_msg"));
            // 准入报告（可能是 null）
            resp.put("admission", raw.get("admission"));
            // 保真报告（可能是 null）
            resp.put("fidelity", raw.get("fidelity"));
            // F7：结构化失败诊断（上游给的原样透传；可能是 null）。
            // 报告说"哪两道闸门发现了什么"，诊断说"这次为什么失败、怎么办"——
            // 前端一个请求就能同时拿到两者，不用再调一次接口。
            resp.put("diagnostic", raw.get("diagnostic"));
            // F9：解析引擎降级记录（"百度解析失败，已自动改用本地 docling 引擎"）。
            // 非空说明这篇文档是**降级路径**跑出来的 —— 版面质量与在线解析不同，
            // 用户需要知道这件事（可能是 null = 一次就成功）。
            resp.put("fallback", raw.get("fallback"));
            // 上游最后更新时间
            resp.put("updatedAt", raw.get("updated_at"));
            // 没有报告时给一句提示，前端据此展示空态文案
            if (!Boolean.TRUE.equals(raw.get("has_reports"))) {
                // 提示语
                resp.put("message", "该文档没有校验报告，可能尚未完成抽取");
            // if 结束
            }
        // catch 分支：网络不可达 / 超时 / 上游 404 —— 一律不 500
        } catch (Exception e) {
            // 上游 404 = LightRAG 里没有这篇文档（还没入库或已被删）：
            //   这不是"服务不可用"，而是"没有报告"，不该显示成降级态。
            //   从异常链里找 LightRagUpstreamException 判断状态码。
            Integer upstreamStatus = upstreamStatusOf(e);
            // 是 404 且确实拿到了状态码
            if (upstreamStatus != null && upstreamStatus == 404) {
                // 没有报告
                resp.put("hasReports", false);
                // 不是降级（上游活着，只是没这篇文档）
                resp.put("degraded", false);
                // 提示
                resp.put("message", "该文档没有校验报告，可能尚未完成抽取");
                // 返回
                return resp;
            // if 结束
            }
            // 打 warn 便于排查（带 docId 与原因）
            log.warn("[DocController] validation 降级 docId={}：{}", docId, e.getMessage());
            // 没有报告
            resp.put("hasReports", false);
            // 降级标记：前端据此展示"暂不可用"而不是"没有报告"
            resp.put("degraded", true);
            // 友好提示（前端直接展示这句）
            resp.put("message", "暂无法获取校验报告，请确认 LightRAG 服务状态");
        // catch 结束
        }
        // 返回响应体
        return resp;
    // validation 方法结束
    }

    /**
     * GET /api/docs/{id}/diagnosis —— 读取这篇文档的**失败诊断包**。
     *
     * <p>与 {@code GET /api/docs/{id}/validation} 的分工：
     *   - validation 端点回答"两道闸门**发现了什么**"（准入 / 保真报告）；
     *   - 本端点回答"这次**为什么失败、该怎么做**"——失败在哪一层、原因是什么、
     *     以及**可执行的修复建议**（换文件 / 换引擎 / 改配置）。
     *
     * <p>诊断包由 LightRAG 在 FAILED 跃迁时写进
     * {@code doc_status.metadata["failure_diagnostic"]}，本端点原样透出，
     * 并把字段名转成 camelCase 供前端直接用。
     *
     * <p>响应（camelCase，前端友好）：
     * <pre>
     * {
     *   ok: true,
     *   available: true,          // 有没有诊断信息（没有则前端展示空态）
     *   docId: "doc-xxx",
     *   status: "failed",
     *   stage: "fidelity",        // 失败层：admission/conversion/fidelity/
     *   stageLabel: "保真校验",    //            parse/analyze/extract/merge
     *   reason: "ZERO_OUTPUT",    // 主原因码
     *   diagnosisMessage: "转换后仅剩原文 21% 的字符量……",
     *   codes: ["ZERO_OUTPUT"],
     *   suggestions: ["转换后仅剩原文 21% 的字符量，建议更换文件版本或改用其它解析引擎。"],
     *   admission: {...},
     *   fidelity: {...},
     *   errorMsg: "…",
     *   createdAt: "…",
     *   updatedAt: "…"
     * }
     * </pre>
     *
     * <p>降级语义（与 validation 端点一致）：
     *   - LightRAG 不可达 / 超时 → 返回 {@code {ok:true, available:false,
     *     degraded:true, message:"暂无法获取失败诊断，请确认 LightRAG 服务状态"}}，
     *     <b>不抛 500</b>；
     *   - LightRAG 里没有这篇文档（404）→ 同样按"没有诊断"处理。
     */
    // Spring MVC 注解，映射 GET 请求到本端点
    @GetMapping("/{id}/diagnosis")
    // 读取失败诊断；上游不可达时降级返回而不是 500
    public Map<String, Object> diagnosis(@PathVariable String id) {
        // 响应容器（保持字段顺序，前端读起来稳定）
        Map<String, Object> resp = new LinkedHashMap<>();
        // ok 恒为 true：本端点不失败，只表达"有没有诊断"
        resp.put("ok", true);
        // 按 id 查询文档台账
        TopicFile tf = topicFileMapper.selectById(id);
        // 台账不存在：没有这篇文档，自然也没有诊断
        if (tf == null) {
            // 没有诊断
            resp.put("available", false);
            // 文档 id 回传（就是路径里的 id）
            resp.put("docId", null);
            // 说明原因
            resp.put("message", "文档不存在或已被删除");
            // 返回
            return resp;
        // if 块结束：台账存在时继续
        }
        // 台账里记录的 LightRAG 文档 id（抽取成功后才会有值）
        String docId = tf.getDocId();
        // docId 为空 = 尚未完成抽取，LightRAG 那边还没有这条记录
        if (docId == null || docId.isBlank()) {
            // 没有诊断（不是错误，是"还没抽完"）
            resp.put("available", false);
            // docId 为空
            resp.put("docId", null);
            // 台账状态回传，前端可据此显示"处理中"
            resp.put("status", tf.getStatus());
            // 友好提示
            resp.put("message", "该文档尚未完成抽取，暂时没有失败诊断");
            // 返回
            return resp;
        // if 块结束：docId 存在时才去问 LightRAG
        }
        // 有 docId：回传它，前端可用于跳转/排查
        resp.put("docId", docId);
        // try 包住远端调用：LightRAG 挂了不能连带把详情页弄挂
        try {
            // 调 LightRAG 的诊断端点（内部已有 10s 超时与错误翻译）
            Map<String, Object> raw = lightragClient
                    .diagnosisReport(lightragClient.baseUrl(), docId)
                    // 同步取回结果（控制器是同步模型）
                    .block();
            // 上游返回空（异常已被 onErrorMap 处理，这里是正常但无内容）
            if (raw == null || raw.isEmpty()) {
                // 按"没有诊断"处理
                resp.put("available", false);
                // 提示
                resp.put("message", "失败诊断暂不可用");
                // 返回
                return resp;
            // if 结束
            }
            // 正常路径：把上游字段转成 camelCase 回传
            // 注意：LightRAG 的 DocumentDiagnosisResponse 没有 ok 字段，
            // 能走到这里说明上游是 2xx，直接按业务字段取值即可。
            // 有没有诊断信息（上游用 available 表达）
            resp.put("available", Boolean.TRUE.equals(raw.get("available")));
            // 文档状态（PROCESSED / FAILED / PENDING …）
            resp.put("status", raw.get("status"));
            // 失败层：机器读 + 中文名
            resp.put("stage", raw.get("stage"));
            resp.put("stageLabel", raw.get("stage_label"));
            // 主原因码 + 全部原因码
            resp.put("reason", raw.get("reason"));
            resp.put("codes", raw.get("codes"));
            // 一句可读的中文说明。
            // 注意：诊断的说明叫 diagnosisMessage，不占用 message —— message
            // 是给前端的"整体状态提示"，两者的语义不同，混用会互相覆盖。
            resp.put("diagnosisMessage", raw.get("message"));
            // 修复建议列表（可执行的中文行动指引）
            resp.put("suggestions", raw.get("suggestions"));
            // 两份校验报告（诊断与报告互补，一起给前端）
            resp.put("admission", raw.get("admission"));
            resp.put("fidelity", raw.get("fidelity"));
            // 错误信息与时间戳
            resp.put("errorMsg", raw.get("error_msg"));
            resp.put("filePath", raw.get("file_path"));
            resp.put("parseEngine", raw.get("parse_engine"));
            resp.put("parseFormat", raw.get("parse_format"));
            resp.put("createdAt", raw.get("created_at"));
            resp.put("updatedAt", raw.get("updated_at"));
            // 没有诊断时给一句提示，前端据此展示空态文案
            if (!Boolean.TRUE.equals(raw.get("available"))) {
                // 提示语
                resp.put("message", "该文档没有失败诊断，可能尚未完成抽取");
            // if 结束
            }
        // catch 分支：网络不可达 / 超时 / 上游 404 —— 一律不 500
        } catch (Exception e) {
            // 上游 404 = LightRAG 里没有这篇文档（还没入库或已被删）：
            //   这不是"服务不可用"，而是"没有诊断"，不该显示成降级态。
            //   从异常链里找 LightRagUpstreamException 判断状态码。
            Integer upstreamStatus = upstreamStatusOf(e);
            // 是 404 且确实拿到了状态码
            if (upstreamStatus != null && upstreamStatus == 404) {
                // 没有诊断
                resp.put("available", false);
                // 不是降级（上游活着，只是没这篇文档）
                resp.put("degraded", false);
                // 提示
                resp.put("message", "该文档没有失败诊断，可能尚未完成抽取");
                // 返回
                return resp;
            // if 结束
            }
            // 打 warn 便于排查（带 docId 与原因）
            log.warn("[DocController] diagnosis 降级 docId={}：{}", docId, e.getMessage());
            // 没有诊断
            resp.put("available", false);
            // 降级标记：前端据此展示"暂不可用"而不是"没有诊断"
            resp.put("degraded", true);
            // 友好提示（前端直接展示这句）
            resp.put("message", "暂无法获取失败诊断，请确认 LightRAG 服务状态");
        // catch 结束
        }
        // 返回响应体
        return resp;
    // diagnosis 方法结束
    }

    /**
     * upstreamStatusOf —— 从异常链里找 LightRAG 上游异常的状态码。
     *
     * <p>找不到就返回 null（调用方按"不是上游 404"处理）。
     * 为什么要沿 cause 链找：Reactor 的 block() 会把异常包一层
     * （ReactiveException / CompletionException），直接 instanceof 常常判不到。
     *
     * @param e 异常
     * @return 上游 HTTP 状态码；找不到返回 null
     */
    // 私有静态方法：从异常链里取上游状态码
    private static Integer upstreamStatusOf(Throwable e) {
        // 沿 cause 链逐层解包
        Throwable t = e;
        // 层数上限，防止异常链成环导致死循环
        int guard = 0;
        // 逐层找
        while (t != null && guard++ < 6) {
            // 找到上游拒绝异常就返回它的状态码
            if (t instanceof com.lightrag.easygraph.client.LightRagUpstreamException) {
                // 返回状态码
                return ((com.lightrag.easygraph.client.LightRagUpstreamException) t).getStatusCode();
            // if 结束
            }
            // 继续往下一层
            t = t.getCause();
        // while 结束
        }
        // 没找到上游异常
        return null;
    // upstreamStatusOf 方法结束
    }

    /**
     * GET /api/docs/{id}/markdown —— 取这篇文档"转换后的 Markdown 正文"。
     *
     * <p>和"原文"页签的区别很重要：
     *   - 原文页签读的是 <b>用户上传的那个文件</b>（MinIO 里的原件）；
     *   - 本端点读的是 <b>LightRAG 解析引擎转换后的产物</b>——
     *     也就是准入/保真校验实际检查的那份正文（full_docs.content）。
     *   保真校验报告说"表格丢了 30%"，指的就是这份正文；只看原件看不出问题。
     *
     * <p>数据来源：LightRAG 的 PG 表 lightrag_doc_full（full_docs）。
     *   为什么不是 sidecar 目录？sidecar 在 LightRAG 容器自己的文件系统里，
     *   backend 容器没有挂载它，读不到；而 full_docs 存的就是 sidecar writer
     *   合并出来的同一份正文，是块切分的实际来源，读它才是"用户真正被抽进去的东西"。
     *
     * <p>响应：{ok, docId, available, content, parseFormat, sidecarLocation, message}
     *   - available=false 表示拿不到（没抽取过 / PG 不可达），message 说明原因。
     */
    // Spring MVC 注解，映射 GET 请求到本端点
    @GetMapping("/{id}/markdown")
    // 取转换后的 Markdown 正文；取不到时返回 available=false 而不是 500
    public Map<String, Object> markdown(@PathVariable String id) {
        // 响应容器
        Map<String, Object> resp = new LinkedHashMap<>();
        // 按 id 查询文档台账
        TopicFile tf = topicFileMapper.selectById(id);
        // 台账不存在
        if (tf == null) {
            // 标记不可用
            resp.put("ok", false);
            // 没有内容
            resp.put("available", false);
            // 原因说明
            resp.put("message", "文档不存在或已被删除");
            // 返回
            return resp;
        // if 块结束：台账存在时继续
        }
        // LightRAG 文档 id
        String docId = tf.getDocId();
        // 还没有 docId = 尚未抽取完成，没有转换产物
        if (docId == null || docId.isBlank()) {
            // 标记成功但内容不可用（这是正常状态，不是错误）
            resp.put("ok", true);
            // 明确告诉前端没有内容
            resp.put("available", false);
            // docId 为空
            resp.put("docId", null);
            // 原因说明
            resp.put("message", "该文档尚未完成抽取，暂无转换后的 Markdown");
            // 返回
            return resp;
        // if 结束：docId 存在时才去读
        }
        // 回传 docId
        resp.put("docId", docId);
        // 读 LightRAG 的 full_docs（内部已 try 住异常，查不到就返回空 map）
        Map<String, String> full = lightragPg.getFullDocMarkdown(docId);
        // 正文（可能为 null —— 表里没有这行，或内容为空）
        String content = full.get("content");
        // 正文有内容才算可用
        boolean available = content != null && !content.isBlank();
        // 标记成功
        resp.put("ok", true);
        // 是否可用
        resp.put("available", available);
        // 正文（不可用时给空串，前端不用判 null）
        resp.put("content", available ? content : "");
        // 解析格式（lightrag / raw）
        resp.put("parseFormat", full.getOrDefault("parseFormat", ""));
        // sidecar 位置（供溯源展示）
        resp.put("sidecarLocation", full.getOrDefault("sidecarLocation", ""));
        // 不可用时说明原因
        if (!available) {
            // 提示语
            resp.put("message", "暂未找到该文档转换后的 Markdown（可能尚未完成抽取）");
        // if 结束
        }
        // 返回响应体
        return resp;
    // markdown 方法结束
    }

    /**
     * locateOriginalInMountedDir —— 在 /var/lightrag/originals/ 整个目录下扫所有 .md/.txt，
     *                              找文件最匹配的本地原文（按"原文所在子目录名/文件名"与 LightRAG
     *                              文件名/子主题名/Neo4j label 三方做最长公共子串打分）。
     *
     * 背景：原文目录是中文目录名（"地点与交通"），sub_topic.name 也是中文（"地点与贡道"），
     *       两者命名略不同。所以干脆不做目录精确匹配，而是扫整个 originals 目录的所有 md，
     *       对每条文件做"和 LightRAG 文件名 + 子主题候选名"的最长公共子串打分，挑最佳。
     */
    // 私有方法，在容器内挂载的原文目录中查找最匹配的本地文件
    private java.io.File locateOriginalInMountedDir(TopicFile tf) {
        // 容器内原文目录挂载点
        java.io.File originals = new java.io.File("/var/lightrag/originals");
        // 目录没挂载（本地开发常见）时直接返回 null，调用方会降级
        if (!originals.exists()) return null;
        // 收集所有候选名（LightRAG 文件名 + sub_topic.name + Neo4j label）
        java.util.List<String> candidateNames = new java.util.ArrayList<>();
        // 台账里的原始文件名，作为第一候选
        String lightragFilename = tf.getFilename() == null ? "" : tf.getFilename();
        // 去掉后缀转小写作为候选名
        candidateNames.add(stripExt(lightragFilename).toLowerCase());
        // 只有归属子主题时才有额外候选
        if (tf.getSubTopicId() != null && !tf.getSubTopicId().isBlank()) {
            // 查询子主题信息
            var st = subTopicMapper.selectById(tf.getSubTopicId());
            // 子主题存在才加候选
            if (st != null) {
                // 把子主题名作为候选名
                candidateNames.add(stripExt(st.getName()).toLowerCase());
                // Neo4j label 也可能与目录名同源，一并作为弱候选
                if (st.getNeo4jLabel() != null) candidateNames.add(st.getNeo4jLabel().toLowerCase());
            // if 块结束
            }
        // if 块结束
        }
        // 有 shareKey 时再补一个从图里反查出来的 label 候选
        if (tf.getShareKey() != null) {
            // 从 Neo4j 查文档的子主题 label
            String label = neo4j.subTopicLabelOfDocId("doc-" + tf.getShareKey());
            // 查到才加入候选，避免 null 参与打分
            if (label != null) candidateNames.add(label.toLowerCase());
        // if 块结束
        }
        // 扫所有 md/txt
        java.util.List<java.io.File> all = new java.util.ArrayList<>();
        // 列出子目录
        java.io.File[] subDirs = originals.listFiles();
        // listFiles 在 IO 异常时返回 null，必须判空后再遍历
        if (subDirs == null) return null;
        // 逐个一级子目录扫描
        for (java.io.File sub : subDirs) {
            // 只处理目录，跳过散落文件
            if (!sub.isDirectory()) continue;
            // 优先 "Markdown转写/" 子目录；否则直接子目录
            java.io.File mdDir = new java.io.File(sub, "Markdown转写");
            // 有转写目录就用它，否则退回子目录本身
            java.io.File scan = mdDir.exists() ? mdDir : sub;
            // 目标不是目录则跳过
            if (!scan.isDirectory()) continue;
            // 过滤出 .md 和 .txt 文件
            java.io.File[] files = scan.listFiles((f) -> f.isFile() && (f.getName().endsWith(".md") || f.getName().endsWith(".txt")));
            // listFiles 可能返回 null（权限问题），判空后再合并
            if (files != null) all.addAll(java.util.Arrays.asList(files));
        // for 循环结束：所有子目录已扫描
        }
        // 一个候选文件都没有，无法匹配
        if (all.isEmpty()) return null;
        // 打分
        java.io.File best = null;
        // 目前最高分，0 表示尚未匹配到任何公共子串
        int bestScore = 0;
        // 逐个候选文件打分，取最高者
        for (java.io.File f : all) {
            // 去掉后缀转小写
            String key = stripExt(f.getName()).toLowerCase();
            // 当前文件对多个候选名取最高分
            int sc = 0;
            // 与每个候选名逐一比较
            for (String cand : candidateNames) {
                // 空候选不参与，否则公共子串恒为 0 浪费计算
                if (cand.isEmpty()) continue;
                // 计算最长公共子串长度
                int cur = longestCommonPrefixSuffix(key, cand);
                // 记录本轮最大值
                if (cur > sc) sc = cur;
            // for 循环结束：该文件对所有候选名都比较完
            }
            // 刷新全局最优
            if (sc > bestScore) { bestScore = sc; best = f; }
        // for 循环结束：全部候选文件打分完毕
        }
        // 阈值 6（避免误把不相关文件当作命中）
        return bestScore >= 6 ? best : null;
    // locateOriginalInMountedDir 方法结束：返回最匹配的文件，找不到返 null
    }

    /**
     * enrichPublic —— enrich 的公开版（供 ChunkController 复用）。
     * enrich 是私有辅助方法（给文档行补 topicTitle/subTopicName）；
     * 块详情页也要同样的富化，故暴露一个公开入口，避免复制代码。
     */
    // 公开方法，为文档列表补充展示字段（供其他控制器复用）
    public List<Map<String, Object>> enrichPublic(List<TopicFile> files) {
        // 直接委托私有 enrich，保证两个控制器算出的展示字段完全一致
        return enrich(files);
    // enrichPublic 方法结束
    }

    /**
     * parseEvents —— 反序列化 events JSON 字符串（失败返空 list）。
     */
    // 抑制未检查类型转换警告（Jackson 反序列化泛型类型）
    @SuppressWarnings("unchecked")
    // 私有方法，反序列化 events JSON 字符串为 List<Map>
    private List<Map<String, Object>> parseEvents(String json) {
        // 空值/空串直接给空列表，前端不用判空
        if (json == null || json.isBlank()) return List.of();
        // try 包住反序列化：历史脏数据不应让详情页整体失败
        try {
            // 用 Jackson 把 JSON 字符串反序列化成 List<Map>
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    // 续行：TypeReference 匿名子类保留泛型信息，否则会擦除成 List<Object>
                    .readValue(json, new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
        // catch 分支：格式错误时降级为空列表
        } catch (Exception e) {
            // 反序列化失败，返回空列表
            return List.of();
        // catch 块结束
        }
    // parseEvents 方法结束
    }

    /**
     * GET /api/docs/search —— ES 多字段全文检索。
     *
     * 查询参数：
     *   q           关键词（NULL 时退化为按 topicId/status/shareKey 过滤的 MySQL 查询）
     *   topicId     按主题过滤
     *   status      按状态过滤
     *   shareKey    按 share_key 过滤
     *   limit       上限（默认 50）
     *
     * 响应：{ok, source, count, hits, query}
     *   source = "elasticsearch" 或 "mysql-fallback"
     */
    // Spring MVC 注解，映射 GET 请求到该端点
    @GetMapping("/search")
    // ES 多字段全文检索，支持关键词和过滤条件
    public Map<String, Object> search(@RequestParam(required = false) String q,
                                      // 标记参数从查询参数中提取，表示要筛选的主题 id
                                      @RequestParam(required = false) String topicId,
                                      // 标记参数从查询参数中提取，表示要筛选的文档状态
                                      @RequestParam(required = false) String status,
                                      // 标记参数从查询参数中提取，表示要按分享键查找
                                      @RequestParam(required = false) String shareKey,
                                      // 标记参数从查询参数中提取，表示返回结果上限，默认 50
                                      @RequestParam(defaultValue = "50") int limit) {
        // try 包住检索：ES 不可用时服务层内部会兜底 MySQL，这里再兜一层意外异常
        try {
            // 调用文档搜索服务进行 ES 全文检索（兜底到 MySQL）
            Map<String, Object> r = docSearchService.search(q, topicId, status, shareKey, Math.max(1, Math.min(limit, 200)));
            // 服务层返回的 map 里补一个成功标记
            r.put("ok", true);
            // 原样透传给前端（含 source 字段说明数据来自 ES 还是 MySQL）
            return r;
        // catch 分支：检索服务整体异常时返回结构化错误，而不是 500 HTML
        } catch (Exception e) {
            // 搜索失败，返回错误信息
            Map<String, Object> err = new LinkedHashMap<>();
            // 失败标记
            err.put("ok", false);
            // 异常消息帮助前端定位（如 ES 连接被拒）
            err.put("error", e.getMessage());
            // 返回错误对象
            return err;
        // catch 块结束
        }
    // search 方法结束
    }

    /**
     * GET /api/docs/by_share/{key} —— 跨主题共享视图。
     *
     * 用于"这份文件还被哪些主题引用"的反向查询。
     */
    // Spring MVC 注解，映射 GET 请求到该端点，路径参数为分享键
    @GetMapping("/by_share/{key}")
    // 查询跨主题共享视图，返回所有引用该文件的记录
    public Map<String, Object> byShare(@PathVariable String key) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 按分享键查询所有引用该文件的记录
        List<TopicFile> files = topicFileMapper.selectByShareKey(key);
        // 查询成功
        resp.put("ok", true);
        // 回显查询用的 shareKey
        resp.put("shareKey", key);
        // 给引用记录补充展示字段
        resp.put("files", enrich(files));
        // 引用条数
        resp.put("count", files.size());
        // 返回跨主题共享视图
        return resp;
    // byShare 方法结束
    }

    /**
     * GET /api/docs/by-file —— 按原文件路径回查台账。
     *
     * 用途：问答正文里的引用角标 [n] 点击后，需要直接打开"这份文档的详情页原文页签"，
     *       而不是文档管理列表页。LightRAG chunk 里只有 file_path，没有 topic_file.id，
     *       所以这里用文件名（basename）做一次反查。
     *
     * @param path    原文件路径（可能带目录前缀，如 university-physics/mechanics.md）
     * @param topicId 可选：同一文件被多个主题引用时，优先返回当前主题下的那条
     * 响应：{ok, id, filename, topicId} 或 {ok:false, error}
     */
    @GetMapping("/by-file")
    public Map<String, Object> byFile(@RequestParam String path,
                                      @RequestParam(required = false) String topicId) {
        // 统一响应结构
        Map<String, Object> resp = new LinkedHashMap<>();
        // 空路径直接返回失败，避免 LIKE '%%' 把整表带出来
        if (path == null || path.isBlank()) {
            resp.put("ok", false);
            resp.put("error", "path 不能为空");
            return resp;
        }
        // 兼容 Windows 反斜杠，再取最后一段作为文件名
        String name = path.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        // 取不出文件名（如以 / 结尾）就报错，避免无意义查询
        if (name.isBlank()) {
            resp.put("ok", false);
            resp.put("error", "无法从路径解析文件名");
            return resp;
        }
        // SQL 里已用 LIKE '%name' 兜底并让完全同名排在最前
        List<TopicFile> files = topicFileMapper.selectByFilename(name, emptyToNull(topicId));
        // 没查到：前端会退回"打开原文/文档管理页"的旧逻辑
        if (files == null || files.isEmpty()) {
            resp.put("ok", false);
            resp.put("error", "未找到文件：" + name);
            return resp;
        }
        // 取第一条（完全同名优先，其次最近更新）
        TopicFile hit = files.get(0);
        resp.put("ok", true);
        resp.put("id", hit.getId());
        resp.put("filename", hit.getFilename());
        resp.put("topicId", hit.getTopicId());
        return resp;
    }

    // POST /api/docs/share 端点已删除（用户不需要跨主题分享按钮）
//   by_share 视图保留（后端 / 其他模块仍可按文件编号查找跨主题引用）

    /**
     * DELETE /api/docs/{id} —— 删除文档映射。
     *
     * 用户要求的删除逻辑：
     *   - 该文档只有 1 条 topic_file 映射 → 全删（topic_file 行 + lightrag PG/Neo4j/Qdrant 数据）
     *   - 该文档有多条映射（被多个子主题/主题引用）→ 只删这一条映射（壳删除），lightrag 数据保留
     */
    // Spring MVC 注解，映射 DELETE 请求到该端点，路径参数为文档 id
    @DeleteMapping("/{id}")
    // 删除文档映射，根据引用数量决定全删或仅删映射
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 按 id 查询文档记录
        TopicFile tf = topicFileMapper.selectById(id);
        // 映射不存在就没有可删的东西，按 HTTP 语义返回 404
        if (tf == null) {
            // 文档不存在，返回 404
            resp.put("ok", false);
            // 稳定错误码
            resp.put("error", "file not found");
            // 404 + 错误体
            return ResponseEntity.status(404).body(resp);
        // if 块结束：映射不存在时已返回 404
        }
        // 获取分享键
        String shareKey = tf.getShareKey();
        // 统计该 shareKey 对应的活跃映射数（排除已软删的）
        int activeCount = 0;
        // 没有 shareKey 说明是老数据/未共享文件，跳过统计
        if (shareKey != null && !shareKey.isBlank()) {
            // 查询所有引用该文件的记录，过滤未删除的
            activeCount = (int) topicFileMapper.selectByShareKey(shareKey).stream()
                    // 续行：deleted_at 为空才是活跃映射，软删过的不计入
                    .filter(f -> f.getDeletedAt() == null)
                    // 续行：终端操作，统计剩余条数
                    .count();
        // if 块结束：无 shareKey 时 activeCount 保持 0，走全删分支
        }
        // 只有一条（或没有）活跃映射：说明这份原文没人再用了
        if (activeCount <= 1) {
            // 唯一映射 → 全删：删 topic_file 行 + 尝试删 lightrag 中的文档数据
            // 硬删（不再软删）
            topicFileMapper.deleteById(id);
            // 清 ES 索引，否则文档管理页还能搜到已删文档
            docIndexService.removeDocument(id);
            // 有 shareKey 才有对应的 LightRAG 文档可删
            if (shareKey != null && !shareKey.isBlank()) {
                // 拼接 LightRAG 文档 id
                String docId = "doc-" + shareKey;
                // 调用 LightRAG 删除文档
                boolean lightragOk = lightragClient.deleteDocument(docId);
                // 把删除结果回给前端，便于提示"图数据是否清干净"
                resp.put("lightragDeleted", lightragOk);
            // if 块结束
            }
            // 告诉前端本次执行的是"整份删除"
            resp.put("mode", "full");
        // else 分支：还有别的映射在用这份原文，只做映射级删除
        } else {
            // 多条映射 → 壳删除：只删这条 topic_file 映射，lightrag 数据保留（其他子主题还在用）
            topicFileMapper.softDeleteById(id);
            // 告诉前端本次只删了一条映射
            resp.put("mode", "mapping");
            // 还剩多少条映射仍在引用这份原文
            resp.put("remainingMappings", activeCount - 1);
        // if-else 块结束：删除策略已执行
        }
        // 删除完成
        resp.put("ok", true);
        // 回显被删的映射 id
        resp.put("id", id);
        // 200 + 操作结果
        return ResponseEntity.ok(resp);
    // delete 方法结束：返回 { ok, mode, id, 可选 lightragDeleted/remainingMappings }
    }

    /**
     * POST /api/docs/{id}/reextract —— 用"主题当前提示词"重新抽取这一篇旧文档。
     *
     * 业务需求（用户原话）：
     *   "旧文档也可以用新提示词重新抽取，不影响已抽取的。"
     *
     * 语义拆解：
     *   - "用新提示词"：先生成一次提示词快照，把主题归档版 yml 激活成 LightRAG 生效版。
     *                   注意 IngestService.runPipeline 内部也会 activateForTopic 一次（幂等），
     *                   这里提前调只是为了把快照写进响应，让前端立刻能看到"这次用的是哪版"。
     *   - "重新抽取"：删掉 LightRAG 里的旧文档 → 重新上传 → 重新打 topic_/sub_ label
     *                 → 重新回填实体数/关系数/抽取时间。
     *   - "不影响已抽取的"：只按这一行的 doc_id 删除，其它文档各自的 doc_id 不受影响；
     *                      同一主题下其它文档也不会重新触发抽取。
     *
     * 异步执行：HTTP 立刻返回 {ok, trackId}，前端用 GET /api/ingest/{trackId} 轮询进度。
     * 这样长耗时（LLM 抽取可能几分钟）不会把浏览器请求挂住。
     *
     * 响应：{ok, id, topicId, subTopicId, trackId, promptSnapshot}
     */
    // Spring MVC 注解，映射 POST 请求到该端点，路径参数为文档 id
    @PostMapping("/{id}/reextract")
    // 用主题当前提示词重新抽取旧文档，异步执行
    public Map<String, Object> reextract(@PathVariable String id) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 按 id 查询文档记录
        TopicFile tf = topicFileMapper.selectById(id);
        // 没有这条映射就无法定位原文与主题，直接返回失败
        if (tf == null) {
            // 文档不存在，返回错误
            resp.put("ok", false);
            // 带上 id 方便前端定位是哪个文件
            resp.put("error", "文档不存在：" + id);
            // 结束方法
            return resp;
        // if 块结束：映射不存在时不继续
        }
        // 1) 校验原文还在（MinIO key 或 lightrag-internal）
        if (tf.getStoragePath() == null || tf.getStoragePath().isBlank()) {
            // 没有原文路径，重抽取时无处读取文件
            resp.put("ok", false);
            // 明确提示原因，避免用户反复点击
            resp.put("error", "这条记录没有原文路径（storage_path 为空），无法重抽取");
            // 结束方法
            return resp;
        // if 块结束：无原文路径时不入队
        }
        // 2) 取主题当前提示词快照（只用于回显；真正激活在流水线里做，幂等）
        String snapshot = null;
        // 激活失败不阻断主流程，只把告警塞进响应
        try {
            // 激活主题的提示词配置并获取快照
            snapshot = promptProfileService.activateForTopic(tf.getTopicId());
        // catch 分支：提示词服务异常时记录告警字段
        } catch (Exception e) {
            // 不阻断：流水线里还会再试一次
            resp.put("promptWarning", "激活提示词失败：" + e.getMessage());
        // catch 块结束
        }
        // 3) 状态先置回 processing，前端列表能立刻看到"进行中"
        try {
            // 构造更新对象
            TopicFile upd = new TopicFile();
            // 只更新这一条映射，避免误改其它行
            upd.setId(id);
            // 状态改为处理中
            upd.setStatus("processing");
            // 记录状态变更时间
            upd.setUpdatedAt(java.time.Instant.now());
            // 更新文档状态
            topicFileMapper.updateById(upd);
        // catch 分支：状态更新失败不影响后续入队，故意忽略
        } catch (Exception ignored) { }
        // 4) 建 trackId + 入队到抽取管线（mode=reextract → worker 先删旧文档）
        String trackId = ingestTracker.newTrackId();
        // 初始化抽取进度记录
        ingestTracker.init(trackId, tf.getTopicId(), tf.getFilename());
        // 创建管线运行记录（重抽取模式）
        String runId = pipelineRunService.enqueue("extract", tf.getTopicId(), tf.getSubTopicId(),
                // 续行：文件主键
                tf.getId(), tf.getFilename() + "（重抽取）", trackId,
                // 续行：MODE_REEXTRACT 让 worker 先删 LightRAG 旧文档再重新上传
                com.lightrag.easygraph.pipeline.PipelineRunService.MODE_REEXTRACT);
        // enqueue 返回 null 代表台账写入失败，无法追踪本次任务
        if (runId == null) {
            // 管线记录创建失败
            resp.put("ok", false);
            // 提示可能是 pipeline_run 表不可用
            resp.put("error", "创建管线记录失败（pipeline_run 表不可用）");
            // 结束方法
            return resp;
        // if 块结束：台账没建成，任务无法追踪
        }
        // 把任务推入队列
        if (!pipelineQueue.submit("extract", runId)) {
            // 队列已满，标记失败
            pipelineRunService.fail(runId, "队列已满，请稍后重试");
            // 告诉前端本次重抽取没排上
            resp.put("ok", false);
            // 建议稍后重试
            resp.put("error", "抽取队列已满，请稍后重试");
            // 结束方法
            return resp;
        // if 块结束：队列满时不返回 trackId，前端直接提示重试
        }

        // 入队成功，HTTP 立即返回
        resp.put("ok", true);
        // 回显文档 id
        resp.put("id", id);
        // 回显主题 id，前端可跳主题页
        resp.put("topicId", tf.getTopicId());
        // 回显子主题 id（可能为 null）
        resp.put("subTopicId", tf.getSubTopicId());
        // trackId 给老进度条轮询用
        resp.put("trackId", trackId);
        // runId 用于轮询新管线进度（GET /api/pipeline/{id}）
        resp.put("runId", runId);
        // 提示词快照（用于前端展示）
        resp.put("promptSnapshot", (snapshot == null || snapshot.isBlank())
                // 续行：没有自定义提示词时给一句可读说明，而不是 null
                ? "（该主题未设置自定义提示词，将使用 LightRAG 内置默认提示词）" : snapshot);
        // 返回异步受理结果
        return resp;
    // reextract 方法结束：返回 { ok, id, topicId, subTopicId, trackId, runId, promptSnapshot }
    }

    /**
     * POST /api/docs/fix-mapping —— 批量修正子主题映射。
     *
     * 实现方式：
     *   不靠 `sub_topic.neo4j_label` 判断"文档属于哪个子图"——当前架构下 LightRAG
     *   只有单一 label（all_topics），sub_topic.neo4j_label 已无意义。
     *   改为按壳自己打的 `sub_<subTopicId>` 额外 label 判断：
     *     对每个候选子主题，数一数 `MATCH (n:sub_<sid>) WHERE n.source_id CONTAINS doc-xxx`
     *     命中多少节点，取最多的那个。
     *
     * 只处理 sub_topic_id 为空的文档；已有归属的不动（避免覆盖人工修正）。
     *
     * 所有子图都是 0 实体（确实判不出来）的文档，落进该主题的「其他」子主题
     * 而不是继续 skipped——用户需求："文档管理里面，所有记录必须有子主题，而不能是主题总图"。
     * 留着 NULL 的唯一后果是这篇文档在任何子图里都看不到。
     *
     * 响应：{ok, total, fixed, skipped, toOther}
     */
    // Spring MVC 注解，映射 POST 请求到该端点
    @PostMapping("/fix-mapping")
    // 批量修正子主题映射，根据 Neo4j label 自动推断文档归属
    public Map<String, Object> fixMapping() {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 找所有 subTopicId=null、未删除的文档
        List<TopicFile> orphans = topicFileMapper.listWithFilters(null, null, null, 1000, 0)
                // 续行：在内存里过滤出"没有子主题且未软删"的孤儿文档
                .stream().filter(f -> (f.getSubTopicId() == null || f.getSubTopicId().isBlank()) && f.getDeletedAt() == null)
                // 续行：终端操作，收集成 List 便于后续遍历逐个修正
                .collect(java.util.stream.Collectors.toList());
        // 三个计数器：fixed=自动修正数，skipped=跳过数，toOther=兜底归入「其他」数
        int fixed = 0, skipped = 0, toOther = 0;
        // 逐个孤儿文档尝试推断归属
        for (TopicFile tf : orphans) {
            // docId 优先用抽取台账里的真值（），兜底才用 shareKey 拼
            String docId = (tf.getDocId() != null && !tf.getDocId().isBlank())
                    // 续行：台账里的 LightRAG document_id 最可靠
                    ? tf.getDocId()
                    // 续行：兜底拼 doc-<shareKey>，连 shareKey 都没有则给 null
                    : (tf.getShareKey() != null && !tf.getShareKey().isBlank() ? "doc-" + tf.getShareKey() : null);
            // 没有 docId 就无法在图里定位节点，只能跳过
            if (docId == null) { skipped++; continue; }
            // 查询该主题的所有子主题
            List<SubTopic> subs = subTopicMapper.selectByTopicId(tf.getTopicId());
            // 主题下没有子主题时也判不出来，跳过
            if (subs == null || subs.isEmpty()) { skipped++; continue; }
            // 找命中节点最多的子图（：按 sub_<sid> label 数）
            String bestSubId = null;
            // 当前最高命中数，0 表示一个都没匹配上
            int bestCount = 0;
            // 逐个候选子主题打分
            for (SubTopic st : subs) {
                // id 为空的脏数据直接跳过
                if (st.getId() == null) continue;
                // try 包住单次图查询：某个子图查询失败不影响其它候选
                try {
                    // 统计该子图中本文档的实体数
                    int cnt = neo4j.entitiesByDocId(subLabelOf(st.getId()), docId, 500).size();
                    // 命中更多则刷新最优候选
                    if (cnt > bestCount) { bestCount = cnt; bestSubId = st.getId(); }
                // catch 分支：单个子图查询异常就当作 0 命中
                } catch (Exception ignored) {}
            // for 循环结束：所有候选子主题已比较完
            }
            // 暂定目标子主题
            String targetId = bestSubId;
            // 没有任何子图命中（或根本没找到候选）
            if (bestSubId == null || bestCount == 0) {
                // 所有子图都是 0 实体 → 归到「其他」，不许留 NULL
                SubTopic other = topicService.ensureSystemSubTopic(tf.getTopicId());
                // 取「其他」的 id；创建失败则为 null
                targetId = other == null ? null : other.getId();
                // 连「其他」都建不出来，只能跳过这条文档
                if (targetId == null) { skipped++; continue; }
                // 计入"兜底归位"的统计
                toOther++;
            // if 块结束：targetId 已确定
            }
            // 构造更新对象
            TopicFile upd = new TopicFile();
            // 只更新这条文档
            upd.setId(tf.getId());
            // 写入推断出的子主题归属
            upd.setSubTopicId(targetId);
            // 记录更新时间
            upd.setUpdatedAt(java.time.Instant.now());
            // 更新子主题归属
            topicFileMapper.updateById(upd);
            // 补打 Neo4j sub_ label（图视图的数据源）；bestCount>0 说明已打过，幂等
            try {
                // 按 docId 给节点补 topic_/sub_ 标签
                neo4j.tagDocumentToTopic(baseLabel, docId, tf.getTopicId(), targetId);
            // catch 分支：打标签失败不阻断台账更新，下次再补
            } catch (Exception ignored) { }
            // 目标不是图里推断出来的（而是兜底的「其他」）
            if (!targetId.equals(bestSubId)) {
                // 不是靠 label 猜出来的，属于兜底归位，单独计数
                // 跳过本次循环剩余代码，直接进入下一次循环
                continue;
            // if 块结束：兜底归位这条不算 fixed
            }
            // 真正靠图推断修正的才计入 fixed
            fixed++;
        // for 循环结束：所有孤儿文档处理完毕
        }
        // 批量修正完成
        resp.put("ok", true);
        // 本次扫描到的孤儿文档总数
        resp.put("total", orphans.size());
        // 真正按图推断修正的条数
        resp.put("fixed", fixed);
        // 兜底归入「其他」的条数
        resp.put("toOther", toOther);
        // 无法处理的条数（无 docId / 无子主题 / 「其他」创建失败）
        resp.put("skipped", skipped);
        // 返回统计结果
        return resp;
    // fixMapping 方法结束
    }

    /**
     * PATCH /api/docs/{id}/subtopic —— 修改一篇文档的子主题归属（并同步重打 Neo4j label）。
     *
     * 背景（用户需求）：
     *   - 上传时前端可能没传 subTopicId，或传错了 → topic_file.sub_topic_id 是 NULL / 错的；
     *   - 用户后来在文档管理页 / 主题页想把这篇文档改归到另一个子主题；
     *   - 这时光改 MySQL 不够：Neo4j 里这篇文档的节点还挂着旧的 sub_<id> label，
     *     图视图（子图）会继续按旧归属渲染 → 前后端数据不一致。
     *
     * 所以本端点做"三件事"：
     *   1) 校验 subTopicId 确实属于该文档的主题（防止跨主题乱挂）
     *   2) 更新 topic_file.sub_topic_id（壳自己的台账）
     *   3) 调 Neo4jClient.retagDocument 摘旧 label + 打新 label（图视图的数据源）
     *
     * subTopicId 传空串 / null 会被拒绝（用户需求："所有记录必须有子主题，而不能是主题总图"）：
     *   以前允许置空，语义是"移出所有子图"，但那样这篇文档的实体就只剩 topic_ 大图归属，
     *   在任何子图视图里都查不到——等于数据隐身。现在改为**自动落到该主题的「其他」**，
     *   既满足"必须有子主题"，又不丢失用户"我要把它挪走"的意图。
     *
     * 不需要重新抽取：实体/关系早已在 LightRAG 里抽好，本操作只改"归属标签"，
     * 符合用户"旧文档不影响已抽取的"要求。
     *
     * 入参（JSON body）：{ "subTopicId": "xxx" }（空串 / null = 落到「其他」）
     * 响应：{ ok, id, topicId, oldSubTopicId, subTopicId, subTopicName, retaggedNodes }
     */
    // Spring MVC 注解，映射 PATCH 请求到该端点，路径参数为文档 id
    @PatchMapping("/{id}/subtopic")
    // 修改文档的子主题归属，同步更新 Neo4j label
    public Map<String, Object> updateSubtopic(
            // 路径参数：要改归属的 topic_file 主键
            @PathVariable("id") String id,
            // 注解，标记这个参数从请求体 JSON 中获取
            @org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 按 id 查询文档记录
        TopicFile tf = topicFileMapper.selectById(id);
        // 已软删的记录不再允许改归属，避免"复活"已删除文档
        if (tf == null || tf.getDeletedAt() != null) {
            // 文档不存在或已删除，返回错误
            resp.put("ok", false);
            // 用一句统一文案覆盖两种情况
            resp.put("error", "文档不存在或已删除");
            // 结束方法
            return resp;
        // if 块结束：记录不可用时已提前返回
        }
        // 从请求体中提取 subTopicId 参数
        Object raw = body == null ? null : body.get("subTopicId");
        // 统一转成字符串并去空白；body 里没有该字段时为 null
        String newSub = (raw == null) ? null : String.valueOf(raw).trim();
        // 空串等同于没传，统一归一为 null
        if (newSub != null && newSub.isEmpty()) newSub = null;
        // 没给子主题 / 给空 → 落到该主题的「其他」（不允许"无归属"）
        if (newSub == null) {
            // 确保该主题有系统子主题「其他」
            SubTopic other = topicService.ensureSystemSubTopic(tf.getTopicId());
            // 取「其他」的 id；理论上不应为 null
            newSub = other == null ? null : other.getId();
            // 给前端一条提示，说明系统自动做了兜底归位
            resp.put("notice", "已归入系统子主题「" + TopicService.SYSTEM_SUB_TOPIC_NAME + "」（文档必须有子主题）");
        // if 块结束：newSub 已确定为具体子主题 id
        }

        // 1) 子主题必须属于同一主题（防跨主题挂错）
        if (newSub != null) {
            // 查询子主题信息
            SubTopic st = subTopicMapper.selectById(newSub);
            // 子主题不存在、或 topicId 对不上，都是非法请求
            if (st == null || !tf.getTopicId().equals(st.getTopicId())) {
                // 子主题不存在或不属于该文档的主题
                resp.put("ok", false);
                // 明确告知校验失败原因
                resp.put("error", "子主题不存在或不属于该文档的主题");
                // 结束方法，不落库
                return resp;
            // if 块结束：校验通过
            }
        // if 块结束：newSub 为 null 时（「其他」创建失败）跳过校验
        }

        // 获取旧的子主题 id
        String oldSub = (tf.getSubTopicId() == null || tf.getSubTopicId().isBlank())
                // 续行：老值为空/空白时归一为 null
                ? null : tf.getSubTopicId().trim();

        // 2) 更新壳自己的台账
        TopicFile upd = new TopicFile();
        // 只更新这一条映射
        upd.setId(tf.getId());
        // 写入新的子主题归属
        upd.setSubTopicId(newSub);
        // 记录更新时间
        upd.setUpdatedAt(java.time.Instant.now());
        // 更新数据库
        topicFileMapper.updateById(upd);

        // 3) 同步 Neo4j label（先摘旧 sub_，再打新 sub_）
        int retagged = -1;
        // 获取文档的 LightRAG docId
        String docId = (tf.getDocId() != null && !tf.getDocId().isBlank()) ? tf.getDocId() : null;
        // 有 docId 才谈得上改图里的标签
        if (docId != null) {
            // try 包住图操作：Neo4j 抖动时台账已改成功，不能整体回滚
            try {
                // 调用 Neo4j 客户端重新打标签
                retagged = neo4j.retagDocument(baseLabel, docId, tf.getTopicId(), oldSub, newSub);
            // catch 分支：打标签失败仅告警，前端会看到 retaggedNodes=-1
            } catch (Exception e) {
                // 记录警告日志
                log.warn("[DocController] retagDocument 失败 docId={}: {}", docId, e.getMessage());
            // catch 块结束：图打标失败但台账已更新
            }
            // 3.1) 同步 topic_binding 的 sub_topic_id：问答按子主题过滤靠这张表，
            //      不同步的话会读到旧归属（内容留在老子主题、新子主题里又没有）。
            try {
                // 调用映射服务改归属（只改表，不动图）
                topicBindingService.retagDocSubTopic(tf.getTopicId(), docId, newSub);
            // catch 分支：映射同步失败只告警，不影响本次改归属的成功返回
            } catch (Exception e) {
                // 记录警告日志：排查"子主题过滤不准"时先看这里
                log.warn("[DocController] 同步 topic_binding 归属失败 docId={}: {}", docId, e.getMessage());
            // catch 块结束
            }
        // else 分支：没有 docId，说明这篇文档还没被 LightRAG 抽取过
        } else {
            // 没有 docId 说明这篇文档还没成功抽取过，只改台账即可（Neo4j 里没有它的节点）
            retagged = 0;
            // 打一条 info 日志，便于排查"为什么图里没变"
            log.info("[DocController] 文档 {} 无 docId，仅更新台账 subTopicId {} → {}",
                    // 续行：日志参数——文档 id、旧子主题、新子主题
                    tf.getId(), oldSub, newSub);
        // if-else 块结束：标签同步路径已跑完
        }

        // 图缓存失效：子图节点数变了，让下次统计重算
        try {
            // 清掉该主题的 stats/insights 缓存
            graphCache.invalidateTopic(tf.getTopicId());
        // catch 分支：缓存清失败不影响本次修改结果
        } catch (Exception ignore) {}

        // 改归属成功
        resp.put("ok", true);
        // 被修改的映射 id
        resp.put("id", tf.getId());
        // 所属主题 id
        resp.put("topicId", tf.getTopicId());
        // 修改前的子主题 id（可能为 null）
        resp.put("oldSubTopicId", oldSub);
        // 修改后的子主题 id
        resp.put("subTopicId", newSub);
        // 查询新子主题的名字
        resp.put("subTopicName", subTopicNameOf(tf.getTopicId(), newSub));
        // Neo4j 里重新打标的节点数；-1 表示打标失败/未知
        resp.put("retaggedNodes", retagged);
        // 返回修改结果
        return resp;
    // updateSubtopic 方法结束
    }

    // ================ 私有 ================

    /**
     * enrich —— 给每条文件记录加 topicTitle / subTopicName（前端展示不用再查）。
     */
    // 私有方法，为文档列表补充展示字段（主题标题、子主题名等）
    private List<Map<String, Object>> enrich(List<TopicFile> files) {
        // 创建输出列表
        List<Map<String, Object>> out = new ArrayList<>();
        // 入参为 null 时直接返回空列表，避免 for-each 空指针
        if (files == null) return out;
        // 缓存 topic 标题（一次请求里多个文件可能同主题）
        Map<String, String> titleCache = new HashMap<>();
        // 子主题名缓存（同一次请求里多行可能同子主题；key = sub_topic_id）
        Map<String, String> subTitleCache = new HashMap<>();
        // 子主题图谱标识缓存（neo4j_label，前端"子主题"按钮跳子图用）
        Map<String, String> subLabelCache = new HashMap<>();
        // 逐条把实体转成前端友好的 Map
        for (TopicFile f : files) {
            // 构造单条文档的展示对象
            Map<String, Object> m = new LinkedHashMap<>();
            // 主键
            m.put("id", f.getId());
            // 所属主题 id
            m.put("topicId", f.getTopicId());
            // 所属子主题 id（可能为 null，前端做"未归类"提示）
            m.put("subTopicId", f.getSubTopicId());
            // 文件名，列表主列
            m.put("filename", f.getFilename());
            // 内容哈希，用于判断重复上传
            m.put("contentHash", f.getContentHash());
            // shareKey，跨主题引用查询的键
            m.put("shareKey", f.getShareKey());
            // 块数（抽取产生的 chunk 数）
            m.put("chunksCount", f.getChunksCount());
            // 状态：pending / processing / extracted / failed
            m.put("status", f.getStatus());
            // 上传时间
            m.put("uploadedAt", f.getUploadedAt());
            // 最近更新时间
            m.put("updatedAt", f.getUpdatedAt());

            /*
             * ---------- 抽取台账字段（用户要求"文档管理页要有提示词反馈"） ----------
             * docId            ：LightRAG 侧的 document_id。前端"重抽取"按钮要把它
             *                    传给 /api/docs/{id}/reextract，后端据此先删旧文档。
             * extractPrompt    ：这篇文档**被抽取那一刻**用的提示词快照全文。
             *                    前端文档详情页「抽取提示词」页签直接渲染它。
             * entityCountFromLedger / relationCountFromLedger ：
             *                    抽取完成时壳回填的权威计数（只数这篇文档自己产出的）。
             *                    entityCount / relationCount 是本接口计算后的展示值，
             *                    正常情况下两者相同；分开是为了让前端能区分
             *                    "台账有数（抽取完成）" 和 "台账为空（未抽取/历史数据）"。
             * extractedAt      ：抽取完成时间（区别于 uploadedAt）。
             */
            m.put("docId", f.getDocId());
            // 抽取时使用的提示词快照全文，详情页"抽取提示词"页签直接渲染
            m.put("extractPrompt", f.getExtractPrompt());
            // 台账里回填的实体数（只统计本文档贡献的）
            m.put("entityCountFromLedger", f.getEntityCount());
            // 台账里回填的关系数
            m.put("relationCountFromLedger", f.getRelationCount());
            // 抽取完成时间（区别于上传时间）
            m.put("extractedAt", f.getExtractedAt());
            // 实体/关数量（用户要求："文档管理页增加抽取多少个实体、关系的统计"）
            //   用 shareKey 在 Neo4j 中 CONTAINS 源 chunk id 的实体/边做去重计数；
            //   多子图（sub_topic=NULL 即主题总图）→ 遍历所有子图 label 合并去重。
            //   chunks_count=0 → 返 null（前端显示"未抽取"）
            Integer[] er = entityRelationCountOf(f);
            // 实体数：数组为 null 说明未抽取，输出 null 让前端显示"未抽取"
            m.put("entityCount", er == null ? null : er[0]);
            // 关系数同理
            m.put("relationCount", er == null ? null : er[1]);
            // topicTitle
            String tid = f.getTopicId();
            // 先查缓存，避免列表里每行都查一次主题表
            String title = titleCache.get(tid);
            // 缓存未命中且 topicId 有效时才查库
            if (title == null && tid != null) {
                // 查询主题信息获取标题
                Topic t = topicMapper.selectById(tid);
                // 主题不存在时给 null（前端显示"—"）
                title = t == null ? null : t.getTitle();
                // 缓存主题标题
                titleCache.put(tid, title);
            // if 块结束
            }
            // 主题标题，列表"主题"列
            m.put("topicTitle", title);
            // subTopicName（用户要求："子主题名字不对，应该像'荔枝品种'这样的有意义的表述"）
            // 前端不再从 id 猜名字，直接用 sub_topic.name
            String stId = f.getSubTopicId();
            // 子主题名默认 null，后面填不到再统一输出空串
            String stName = null;
            // 子主题图谱标识默认 null
            String stLabel = null;
            // 有子主题才查名字与 label
            if (stId != null && !stId.isBlank()) {
                // 从缓存获取子主题名
                stName = subTitleCache.get(stId);
                // 从缓存获取子主题 label
                stLabel = subLabelCache.get(stId);
                // 名字缓存未命中说明这一批还没查过
                if (stName == null) {
                    // 缓存未命中，查询数据库
                    var st = subTopicMapper.selectById(stId);
                    // 子主题不存在时保持 null
                    stName = st == null ? null : st.getName();
                    // 一并取 Neo4j label
                    stLabel = st == null ? null : st.getNeo4jLabel();
                    // 缓存子主题名和 label
                    subTitleCache.put(stId, stName);
                    // 缓存 label，下一次同子主题直接命中
                    subLabelCache.put(stId, stLabel);
                // if 块结束
                }
            // if 块结束
            }
            // 子主题名：null 归一为空串，前端可直接展示
            m.put("subTopicName", stName == null ? "" : stName);
            // 子主题的图谱标识（前端"子主题"按钮点击 → 直接进入该子图）
            m.put("subTopicLabel", stLabel == null ? "" : stLabel);
            // 添加到输出列表
            out.add(m);
        // for 循环结束：所有文档行都已富化
        }
        // 返回富化后的列表
        return out;
    // enrich 方法结束
    }

    /**
     * POST /api/docs/sync-lightrag —— 把单例 LightRAG 已抽取的文档同步回填到 topic_file。
     *
     * 背景：现有 83 篇荔枝文档是直接克隆进 PG/Neo4j/Qdrant 的（没走本系统上传流程），
     * 所以 topic_file 表里只有一条通过本系统上传的记录。文档管理页看不到其余 83 篇。
     * 本端点把 LightRAG /documents 的 processed 文档逐条回填到 topic_file：
     *   - topicId 固定为当前 singleWorkspace 对应的示范主题
     *   - storagePath = null（文件本体在 lightrag rag_storage，不在 MinIO）
     *   - content_hash = docId（用 docId 前 32 字符做 share_key 去重）
     *   - chunks_count = LightRAG 报告的数字
     *   - status = extracted
     *
     * 调一次即可（幂等：已存在的 filename+topicId 不重复插入）。
     *
     * @param topicId 给文档挂到哪个主题（必填，不设默认值，避免绑定到已废弃的示范主题）
     */
    // Spring MVC 注解，映射 POST 请求到该端点
    @PostMapping("/sync-lightrag")
    // 抑制未检查类型转换警告（LightRAG 响应的泛型类型）
    @SuppressWarnings("unchecked")
    // 从 LightRAG 同步已抽取的文档到 topic_file 表
    public Map<String, Object> syncFromLightrag(
            // 标记参数从查询参数中提取，表示要归档的主题 id
            @RequestParam String topicId) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // try 包住整个同步过程：网络/数据库异常统一转 ok=false
        try {
            // 1) 拿 LightRAG 文档列表（带 LIGHTRAG-WORKSPACE g00_master_all）
            var mono = lightragClient.health(lightragClient.baseUrl()).onErrorReturn(Map.of());
            // 等一下确认连接
            mono.block();

            // 同步拉 /documents
            Map<String, Object> docResp = org.springframework.web.reactive.function.client.WebClient.builder()
                    // 续行：LightRAG 服务基地址（由 client 从配置读出来）
                    .baseUrl(lightragClient.baseUrl())
                    // 续行：构建不可变的 WebClient 实例
                    .build()
                    // 续行：发起 GET
                    .get()
                    // 续行：目标端点 /documents
                    .uri("/documents")
                    // 续行：带上 workspace 头，LightRAG 靠它区分不同知识库
                    .header("LIGHTRAG-WORKSPACE", singleWorkspace)
                    // 续行：把 HTTP 状态码转成异常（4xx/5xx）
                    .retrieve()
                    // 续行：响应体反序列化成 Map
                    .bodyToMono(Map.class)
                    // 续行：最多等 30 秒，避免同步接口被拖死
                    .timeout(java.time.Duration.ofSeconds(30))
                    // 续行：任何错误都降级成空 Map，便于下面统一判空
                    .onErrorReturn(Map.of())
                    // 续行：阻塞等待结果（本端点本身就是同步批处理）
                    .block();

            // 空响应说明 LightRAG 不可达或返回空体
            if (docResp == null || docResp.isEmpty()) {
                // 无法访问 LightRAG 端点
                resp.put("ok", false);
                // 明确指出是 /documents 端点的问题
                resp.put("error", "无法访问 LightRAG /documents 端点");
                // 结束方法
                return resp;
            // if 块结束
            }

            // 获取 statuses 字段
            Object statuses = docResp.get("statuses");
            // statuses 必须是 Map（形如 {processed:[], pending:[], failed:[]}）
            if (!(statuses instanceof Map)) {
                // LightRAG 响应格式不对
                resp.put("ok", false);
                // 说明缺的是哪个字段
                resp.put("error", "LightRAG 响应格式不对（缺 statuses）");
                // 结束方法
                return resp;
            // if 块结束
            }

            // 新插入的记录数
            int inserted = 0;
            // 因已存在而跳过的记录数
            int skipped = 0;
            // 遍历 processed + pending + failed 三个列表
            for (String key : List.of("processed", "pending", "failed")) {
                // 获取该状态的文档列表
                Object listObj = ((Map<String, Object>) statuses).get(key);
                // 该状态没有列表就跳过（LightRAG 可能只返回部分键）
                if (!(listObj instanceof List)) continue;
                // 强转成 Map 列表，元素即单篇文档
                List<Map<String, Object>> docs = (List<Map<String, Object>>) listObj;
                // 逐篇处理
                for (Map<String, Object> doc : docs) {
                    // 从 content_summary 第一行提取 filename（"# 01a-妃子笑-xxx.md\n..."）
                    String contentSummary = doc.get("content_summary") == null ? "" : String.valueOf(doc.get("content_summary"));
                    // 文件名默认空，后面解析不到再兜底
                    String filename = "";
                    // 有摘要才解析第一行
                    if (!contentSummary.isBlank()) {
                        // 取第一行并去掉可能的 "# " 前缀
                        String firstLine = contentSummary.split("\n")[0].trim();
                        // Markdown 标题前缀不属文件名，需要剥掉
                        if (firstLine.startsWith("# ")) firstLine = firstLine.substring(2).trim();
                        // 赋给 filename
                        filename = firstLine;
                    // if 块结束
                    }
                    // 仍为空说明摘要异常，用 doc id/时间戳造一个可辨识的占位名
                    if (filename.isBlank()) filename = "unknown_" + (doc.get("id") == null ? System.currentTimeMillis() : doc.get("id"));

                    // 用 filename + topicId 去重（查 topic_file 表）
                    List<TopicFile> existing = topicFileMapper.selectByTopicId(topicId);
                    // 是否已存在同主题同名记录
                    boolean exists = false;
                    // 逐个比对文件名
                    for (TopicFile ef : existing) {
                        // 命中即标记并跳出，减少无谓比较
                        if (filename.equals(ef.getFilename())) { exists = true; break; }
                    // for 循环结束
                    }
                    // 已存在就跳过，保证本端点可重复调用（幂等）
                    if (exists) { skipped++; continue; }

                    // docId 形如 "doc-{32位md5}" → shareKey 存完整 id（去掉 "doc-" 前缀也行，
                    // 但存完整 id 让前端在详情页直接拼 prefix；详情端点的 Neo4j 查询会用它 CONTAINS）
                    String docId = doc.get("id") == null ? "" : String.valueOf(doc.get("id"));
                    // 兼容老逻辑（之前用 substring(0,32) 存了截断版本，会造成 Neo4j CONTAINS 漏匹配）
                    // 这里取"doc-" 后面的真实 md5（恰好 32 字符），保证跟 Neo4j source_id 精确匹配
                    String shareKey = docId.startsWith("doc-") ? docId.substring(4) : docId;

                    // status 映射
                    String status = key.equals("processed") ? "extracted"
                                 // 续行：pending 状态原样保留，前端显示"排队中"
                                 : key.equals("pending")   ? "pending"
                                 // 续行：其余一律视为 failed
                                 : "failed";

                    // 子主题归属（用户要求"壳应该维护所属主题和子主题，而不是都是全部"）：
                    //   去 Neo4j 克隆图里查"这个 doc-id 出现在哪个子图 label"，
                    //   反查 sub_topic 表得到 sub_topic_id。
                    //   - 若只有一个子图 label → 精确归属该子主题
                    //   - 跨多个子图 或 找不到 → 留 NULL（表示"主题总图"范围）
                    String subTopicId = null;
                    // try 包住图查询：查不到归属不应影响文档入库
                    try {
                        // 从 Neo4j 查文档的子主题 label
                        String subLabel = neo4j.subTopicLabelOfDocId(docId);
                        // 有 label 才需要反查 sub_topic 表
                        if (subLabel != null && !subLabel.isBlank()) {
                            // 查询该主题的所有子主题
                            var subs = subTopicMapper.selectByTopicId(topicId);
                            // 逐个比对 neo4j_label
                            for (var st : subs) {
                                // 找到 label 匹配的子主题
                                if (subLabel.equals(st.getNeo4jLabel())) {
                                    // 记录其主键
                                    subTopicId = st.getId();
                                    // 跳出当前循环或switch分支
                                    break;
                                // if 块结束：已找到匹配子主题
                                }
                            // for 循环结束
                            }
                        // if 块结束
                        }
                    // catch 分支：Neo4j 异常时保持 subTopicId=null
                    } catch (Exception ignore) {}

                    // 构造文档记录
                    TopicFile tf = new TopicFile();
                    // 给文档生成 24 位随机短 id 当主键：UUID 去横线截前 24 位，够全局唯一又省存储
                    tf.setId(java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 24));
                    // 归属到本次同步指定的主题
                    tf.setTopicId(topicId);
                    // 上面推断出的子主题（可能为 null）
                    tf.setSubTopicId(subTopicId);
                    // LightRAG 侧解析出的文件名
                    tf.setFilename(filename);
                    // 文件本体在 LightRAG rag_storage，不在 MinIO
                    tf.setStoragePath("lightrag-internal/" + docId);
                    // 内容哈希用 shareKey 顶替（历史文件没有原始摘要）
                    tf.setContentHash(shareKey);
                    // shareKey 是跨主题引用与详情查询的键
                    tf.setShareKey(shareKey);
                    // 获取块数量
                    tf.setChunksCount(doc.get("chunks_count") instanceof Number ? ((Number) doc.get("chunks_count")).intValue() : 0);
                    // 状态（extracted/pending/failed）
                    tf.setStatus(status);
                    // 同步入库时间即"上传时间"
                    tf.setUploadedAt(java.time.Instant.now());
                    // 更新时间同样取当前
                    tf.setUpdatedAt(java.time.Instant.now());
                    // 插入数据库
                    topicFileMapper.insert(tf);
                    // 计数 +1
                    inserted++;
                // for 循环结束：该状态列表处理完
                }
            // for 循环结束：三种状态都处理完
            }
            // 同步完成
            resp.put("ok", true);
            // 新插入条数
            resp.put("inserted", inserted);
            // 重复跳过条数
            resp.put("skipped", skipped);
            // 回显目标主题
            resp.put("topicId", topicId);
            // 同步后该主题下的总记录数，便于前端核对
            resp.put("totalInTopic", topicFileMapper.selectByTopicId(topicId).size());
        // catch 分支：任何异常都转成结构化错误
        } catch (Exception e) {
            // 同步失败
            resp.put("ok", false);
            // 返回异常消息
            resp.put("error", e.getMessage());
        // catch 块结束
        }
        // 返回同步结果
        return resp;
    // syncFromLightrag 方法结束
    }

    /**
     * POST /api/docs/reindex-subtopic —— 把某主题的所有 topic_file 反查 Neo4j 填 sub_topic_id。
     *
     * 用户要求："壳应该维护所属主题和子主题，而不是都是现在的全部"。
     * sync-lightrag 只对新插入的行做映射；存量 78 行是历史没填的。
     * 本端点做"事后回填"：遍历该主题下 sub_topic_id IS NULL 的所有记录，
     * 去 Neo4j 查 docId 出现在哪个子图 label，反查 sub_topic.id 写回。
     *
     * 响应：{ok, scanned, updated, skipped}
     */
    // Spring MVC 注解，映射 POST 请求到该端点
    @PostMapping("/reindex-subtopic")
    // 反查 Neo4j 填充子主题 id
    public Map<String, Object> reindexSubtopic(@RequestParam String topicId) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // try 包住批处理：任何一条出错都不希望整个接口抛 500
        try {
            // 取该主题下所有无 sub_topic_id 的记录
            List<TopicFile> all = topicFileMapper.selectByTopicId(topicId);
            // 查询该主题的所有子主题
            var subs = subTopicMapper.selectByTopicId(topicId);
            // scanned=扫描数，updated=回填成功数，skipped=跳过数
            int scanned = 0, updated = 0, skipped = 0;
            // 逐条尝试回填
            for (TopicFile tf : all) {
                // 扫描计数 +1
                scanned++;
                // 没有 shareKey 就无法拼 docId，跳过
                if (tf.getShareKey() == null || tf.getShareKey().isBlank()) { skipped++; continue; }
                // 拼接 LightRAG 文档 id
                String docId = "doc-" + tf.getShareKey();
                // 从 Neo4j 查文档的子主题 label
                String subLabel = neo4j.subTopicLabelOfDocId(docId);
                // 图里没有 label 说明无法判断归属，跳过
                if (subLabel == null || subLabel.isBlank()) { skipped++; continue; }
                // 待查出的子主题主键
                String foundSubTopicId = null;
                // 反查子主题 id
                for (var st : subs) {
                    // label 与 sub_topic.neo4j_label 相同即命中，记录并跳出
                    if (subLabel.equals(st.getNeo4jLabel())) { foundSubTopicId = st.getId(); break; }
                // for 循环结束
                }
                // 没匹配到任何子主题，跳过
                if (foundSubTopicId == null) { skipped++; continue; }
                // 已经在该子主题里 → 跳过
                if (foundSubTopicId.equals(tf.getSubTopicId())) { skipped++; continue; }
                // 构造更新对象
                TopicFile upd = new TopicFile();
                // 只更新这条映射
                upd.setId(tf.getId());
                // 写入反查出来的子主题
                upd.setSubTopicId(foundSubTopicId);
                // 记录更新时间
                upd.setUpdatedAt(java.time.Instant.now());
                // 更新数据库
                topicFileMapper.updateById(upd);
                // 回填成功计数 +1
                updated++;
            // for 循环结束：所有记录已处理
            }
            // 回填完成
            resp.put("ok", true);
            // 扫描条数
            resp.put("scanned", scanned);
            // 实际回填条数
            resp.put("updated", updated);
            // 跳过条数
            resp.put("skipped", skipped);
            // 回显主题 id
            resp.put("topicId", topicId);
        // catch 分支：批量回填异常统一转 ok=false
        } catch (Exception e) {
            // 回填失败
            resp.put("ok", false);
            // 返回异常消息
            resp.put("error", e.getMessage());
        // catch 块结束
        }
        // 返回回填结果
        return resp;
    // reindexSubtopic 方法结束
    }

    /**
     * POST /api/docs/import-originals —— 把本机 "知识图谱/{子主题}/Markdown转写/*.md" 批量迁移到 MinIO，
     *                                  同时把对应 topic_file.storagePath 从 lightrag-internal/... 替换成 MinIO key。
     *
     * 业务背景：
     *   LightRAG 的 83 篇荔枝原文是直接克隆到 PG/Neo4j 的（没经过 上传流程），
     *   topic_file.storagePath 一直是 'lightrag-internal/doc-{md5}' 形式，下载功能因此打不开。
     *   现在仓库里的 "知识图谱/" 文件夹就是这批原文。我们遍历它们 → 上传到 MinIO → 回填 storagePath。
     *
     * 入参（可选）：
     *   topicId    归属主题 id（必填）
     *   rootPath   知识图谱根目录（绝对路径；默认 = 后端进程工作目录下 "知识图谱"）
     *
     * 匹配策略：
     *   - 子主题中文目录名 → sub_topic.name 匹配 → 取 sub_topic.id
     *   - 文件名（去后缀） → topic_file.filename LIKE/再startsWith 匹配 → 命中的行更新 storagePath
     *   - 命中的同一份字节 hash 算出来若跟 lightrag-internal 行的 share_key 一致 → 直接覆盖；
     *     不一致（理论上不会发生） → 当成新文件再插一行（兜底）
     *
     * 响应：{ok, scanned, uploaded, mapped, skipped, items:[{sub, filename, fileId, key}]}
     */
    // Spring MVC 注解，映射 POST 请求到该端点
    @PostMapping("/import-originals")
    // 批量导入本地原文到 MinIO，更新 topic_file.storagePath
    public Map<String, Object> importOriginals(
            // 注解，标记这个参数从请求参数中获取
            @org.springframework.web.bind.annotation.RequestParam String topicId,
            // 注解，标记这个参数从请求参数中获取，表示本地根目录路径
            @org.springframework.web.bind.annotation.RequestParam(required = false) String rootPath) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // try 包住整批导入：中途异常也要给前端一个结构化结果
        try {
            // 1) 解析根目录
            java.io.File root;
            // 调用方显式传了 rootPath 就优先用它（方便本地调试）
            if (rootPath != null && !rootPath.isBlank()) {
                // 使用用户指定的根目录
                root = new java.io.File(rootPath);
            // else 分支：调用方没指定路径，按固定候选顺序探测
            } else {
                // 优先容器内挂载点；兜底再扫宿主机工作目录
                root = new java.io.File("/var/lightrag/originals");
                // 目录不存在或不是目录，就要换候选
                if (!root.exists() || !root.isDirectory()) {
                    // 容器内不存在，尝试宿主机工作目录
                    String cwd = System.getProperty("user.dir");
                    // 先试"工作目录/知识图谱"
                    java.io.File try1 = new java.io.File(cwd, "知识图谱");
                    // 还找不到就试父目录下的同名文件夹
                    if (!try1.exists()) {
                        // 尝试父目录
                        try1 = new java.io.File(new java.io.File(cwd).getParentFile(), "知识图谱");
                    // if 块结束
                    }
                    // 采用最终候选
                    root = try1;
                // if 块结束
                }
            // if-else 块结束：root 已确定
            }
            // 最终仍不存在就明确报错，避免后面遍历空指针
            if (!root.exists() || !root.isDirectory()) {
                // 根目录不存在
                resp.put("ok", false);
                // 把尝试过的绝对路径带回，便于排查挂载问题
                resp.put("error", "知识图谱根目录不存在：" + root.getAbsolutePath());
                // 结束方法
                return resp;
            // if 块结束：根目录不可用时已提前返回
            }
            // 2) 扫描本地原文树：构建 {小写文件名 → File} 索引 + {小写目录名 → 子主题} 映射
            var subs = subTopicMapper.selectByTopicId(topicId);
            // 子主题名 → id 的映射，用于按目录名反查归属
            java.util.Map<String, String> subNameToId = new java.util.HashMap<>();
            // 构建子主题名到 id 的映射
            for (var st : subs) subNameToId.put(st.getName(), st.getId());
            // 文件名（小写）→ 本地文件，便于 O(1) 查找
            java.util.Map<String, java.io.File> localIndex = new java.util.HashMap<>();
            // 所有本地文件平铺列表（用于后续统计/兜底匹配）
            java.util.List<java.io.File> localAll = new java.util.ArrayList<>();
            // 扫描到的文件数
            int scanned = 0;
            // 列出子目录
            java.io.File[] subDirs = root.listFiles();
            // listFiles 可能因权限问题返回 null
            if (subDirs == null) {
                // 无法读取子目录
                resp.put("ok", false);
                // 明确是权限/IO 问题
                resp.put("error", "无法读取子目录");
                // 结束方法
                return resp;
            // if 块结束：目录不可读时已提前返回
            }
            // 逐个一级子目录（= 子主题目录）扫描
            for (java.io.File subDir : subDirs) {
                // 跳过非目录项
                if (!subDir.isDirectory()) continue;
                // 先看 "Markdown转写/"（的命名），没有就直接扫子目录
                java.io.File mdDir = new java.io.File(subDir, "Markdown转写");
                // 有"Markdown转写"子目录就扫它，否则扫子主题目录本身
                java.io.File[] files = mdDir.exists() ? mdDir.listFiles() : subDir.listFiles();
                // 读不到文件列表就跳过该目录
                if (files == null) continue;
                // 逐个文件入索引
                for (java.io.File f : files) {
                    // 跳过目录
                    if (!f.isFile()) continue;
                    // 统一小写，抵消大小写差异
                    String lower = f.getName().toLowerCase();
                    // 只收 Markdown / 纯文本
                    if (!(lower.endsWith(".md") || lower.endsWith(".txt"))) continue;
                    // 计一个扫描数
                    scanned++;
                    // 建立文件名到文件对象的索引
                    localIndex.putIfAbsent(f.getName().toLowerCase(), f);
                    // 同时保留平铺列表
                    localAll.add(f);
                // for 循环结束：该目录文件已入索引
                }
            // for 循环结束：所有子主题目录扫描完毕
            }
            // uploaded=上传成功数，mapped=回填成功数，renamed=改文件名数，skipped=跳过，notFound=本地找不到
            int uploaded = 0, mapped = 0, renamed = 0, skipped = 0, notFound = 0;
            // 明细列表，返回给前端逐条展示
            java.util.List<Map<String, Object>> items = new java.util.ArrayList<>();
            // 已使用的本地文件，防止同一文件被两行记录重复上传
            java.util.Set<String> usedLocalFiles = new java.util.HashSet<>();

            // 3) 正向遍历 topic_file 行：用 Neo4j 的 file_path 找真实原文件名（带 .md 后缀）
            for (TopicFile tf : topicFileMapper.selectByTopicId(topicId)) {
                // 无 shareKey 无法定位 LightRAG 文档，跳过
                if (tf.getShareKey() == null || tf.getShareKey().isBlank()) { skipped++; continue; }
                // 已指向对象存储（非 lightrag-internal）的行：跳过（已迁移过）
                if (tf.getStoragePath() != null && !tf.getStoragePath().startsWith("lightrag-internal/")) continue;
                // try 包住单行迁移：一个文件失败不影响整批
                try {
                    // 3.1) 权威原文件名：从 LightRAG 自己的 doc_status 表查（lightrag_doc_status.file_path）。
                    //   这是 LightRAG 上传/克隆时记录的真实原始文件名（带 .md 后缀），
                    //   比按 Neo4j 的 file_path（多文件 <SEP> 列表，反猜不可靠）准确得多。
                    String realName = lightragPg.docFilePath("doc-" + tf.getShareKey());
                    // 待匹配到的本地文件
                    java.io.File localFile = null;
                    // 只有查到权威文件名才走索引查找
                    if (!realName.isBlank()) {
                        // 从索引中查找文件
                        localFile = localIndex.get(realName.toLowerCase());
                        // 兜底：file_path 可能带路径前缀（如 "../原始资料/xxx.md"）→ 只取文件名
                        if (localFile == null) {
                            // 兼容 / 与 \ 两种分隔符，取最后一段
                            int slash = Math.max(realName.lastIndexOf('/'), realName.lastIndexOf('\\'));
                            // 无分隔符时整串即文件名
                            String base = slash >= 0 ? realName.substring(slash + 1) : realName;
                            // 用纯文件名再查一次索引
                            localFile = localIndex.get(base.toLowerCase());
                        // if 块结束
                        }
                    // if 块结束
                    }
                    // 3.2) 权威名找不到 → 用当前 filename（标题）精确比对
                    if (localFile == null && tf.getFilename() != null) {
                        // 用台账里的显示名再试一次
                        localFile = localIndex.get(tf.getFilename().toLowerCase());
                    // if 块结束：标题兜底匹配已尝试
                    }
                    // 本地确实没有这篇原文，计入 notFound 并跳过
                    if (localFile == null) { notFound++; continue; }
                    // 标记文件已使用
                    usedLocalFiles.add(localFile.getAbsolutePath());

                    // 3.3) 读字节 → S3 put → 更新 filename（真实原名，带 .md）+ storagePath
                    byte[] bytes = java.nio.file.Files.readAllBytes(localFile.toPath());
                    // 对象键里的子主题段；未归属时用 unmapped 占位
                    String subForPath = tf.getSubTopicId() != null ? tf.getSubTopicId() : "unmapped";
                    // 构造 MinIO 对象键
                    String objectKey = topicId + "/originals/" + subForPath + "/" + localFile.getName();
                    // 上传到 MinIO
                    putObject(objectKey, bytes);
                    // 构造更新对象
                    TopicFile upd = new TopicFile();
                    // 只更新这条映射
                    upd.setId(tf.getId());
                    // 指向新的对象存储 key
                    upd.setStoragePath(objectKey);
                    // 文件名改成真实原名（带 .md 后缀）→ 前端"格式"列正确显示 Markdown
                    if (!localFile.getName().equals(tf.getFilename())) {
                        // 写回真实文件名
                        upd.setFilename(localFile.getName());
                        // 改名计数 +1
                        renamed++;
                    // if 块结束：文件名是否需要同步已判断完
                    }
                    // 计算文件 hash
                    upd.setContentHash(FileStorageService.sha256Hex(bytes));
                    // 记录更新时间
                    upd.setUpdatedAt(java.time.Instant.now());
                    // 更新数据库
                    topicFileMapper.updateById(upd);
                    // 回填成功计数 +1
                    mapped++;
                    // 记录一条成功明细
                    items.add(java.util.Map.of(
                        // 明细：文件主键
                        "fileId", tf.getId(),
                        // 明细：旧文件名
                        "oldName", tf.getFilename() == null ? "" : tf.getFilename(),
                        // 明细：新文件名
                        "filename", localFile.getName(),
                        // 明细：MinIO key 与操作类型
                        "key", objectKey, "op", "mapped"));
                // catch 分支：单行迁移失败（读文件/上传异常）只记跳过明细
                } catch (Throwable ex) {
                    // 跳过计数 +1
                    skipped++;
                    // 记录失败原因，便于前端提示
                    items.add(java.util.Map.of(
                        // 明细：涉及的文件主键
                        "fileId", tf.getId(),
                        // 明细：操作类型与异常消息
                        "op", "skipped", "reason", String.valueOf(ex.getMessage())));
                // catch 块结束：这一行已记录失败明细，继续下一行
                }
            // for 循环结束：所有 topic_file 行已尝试迁移
            }

            // 4) 反向补齐：本地存在但没有任何 topic_file 行引用的 md → 补插新行（防止漏）
            //   dup 检查改为"预载文件名 Set"（逐行查库曾漏拦造成重复）；每插一行立刻登记。
            java.util.Set<String> knownNames = new java.util.HashSet<>();
            // 预载所有已知文件名
            for (TopicFile tf0 : topicFileMapper.selectByTopicId(topicId)) {
                // 统一小写存，比较时不受大小写影响
                if (tf0.getFilename() != null) knownNames.add(tf0.getFilename().toLowerCase());
            // for 循环结束：已登记全部已知文件名
            }
            // 遍历本地文件，补齐未入库的
            for (java.io.File f : localAll) {
                // 已在上一步被引用的文件不再处理
                if (usedLocalFiles.contains(f.getAbsolutePath())) continue;
                // 已有同名行 → 不重复插
                if (knownNames.contains(f.getName().toLowerCase())) continue;
                // try 包住单文件补插
                try {
                    // 读取文件字节
                    byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
                    // 计算 hash
                    String hash = FileStorageService.sha256Hex(bytes);
                    // 截取前 32 位作为 shareKey
                    String shareKey = hash.substring(0, Math.min(32, hash.length()));
                    // 目录名 → sub_topic_id
                    String parentDir = f.getParentFile() == null ? "" : f.getParentFile().getName();
                    // 若父目录是"Markdown转写"，真正子主题是它的上一级
                    if ("Markdown转写".equals(parentDir) && f.getParentFile().getParentFile() != null) {
                        // 上移一级取子主题目录名
                        parentDir = f.getParentFile().getParentFile().getName();
                    // if 块结束：子主题目录名已归一
                    }
                    // 按目录名映射到子主题 id（映射不到则为 null）
                    String subTopicId = subNameToId.get(parentDir);
                    // 构造 MinIO 对象键
                    String objectKey = topicId + "/originals/" + (subTopicId == null ? "unmapped" : subTopicId) + "/" + f.getName();
                    // 上传到 MinIO
                    putObject(objectKey, bytes);
                    // 构造新文档记录
                    TopicFile nt = new TopicFile();
                    // 给文档生成 24 位随机短 id 当主键：UUID 去横线截前 24 位，够全局唯一又省存储
                    nt.setId(java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 24));
                    // 归属主题
                    nt.setTopicId(topicId);
                    // 归属子主题（可能为 null）
                    nt.setSubTopicId(subTopicId);
                    // 文件名
                    nt.setFilename(f.getName());
                    // 指向 MinIO key
                    nt.setStoragePath(objectKey);
                    // 内容 hash 全文保存
                    nt.setContentHash(hash);
                    // shareKey 取 hash 前 32 位
                    nt.setShareKey(shareKey);
                    // 本次只是搬运原文，块数为 0
                    nt.setChunksCount(0);
                    // 历史文档默认视为已抽取，避免前端显示待处理
                    nt.setStatus("extracted");
                    // 入库时间
                    nt.setUploadedAt(java.time.Instant.now());
                    // 更新时间
                    nt.setUpdatedAt(java.time.Instant.now());
                    // 插入数据库
                    topicFileMapper.insert(nt);
                    // 登记，防止同名文件重复插
                    knownNames.add(f.getName().toLowerCase());
                    // 新增计数 +1
                    uploaded++;
                    // 记录一条新增明细
                    items.add(java.util.Map.of(
                        // 明细：所属子主题目录名
                        "sub", parentDir, "filename", f.getName(),
                        // 明细：新行主键、对象 key、操作类型
                        "fileId", nt.getId(), "key", objectKey, "op", "new"));
                // catch 分支：补插失败只记跳过数
                } catch (Throwable ex) {
                    // 跳过计数 +1
                    skipped++;
                // catch 块结束：该文件补插失败，继续下一个
                }
            // for 循环结束：本地文件补齐完成
            }
            // 导入完成
            resp.put("ok", true);
            // 回显主题
            resp.put("topicId", topicId);
            // 回显实际使用的根目录，便于确认挂载是否正确
            resp.put("root", root.getAbsolutePath());
            // 扫描到的本地文件数
            resp.put("scanned", scanned);
            // 反向补插的新行数
            resp.put("uploaded", uploaded);
            // 正向回填的行数
            resp.put("mapped", mapped);
            // 改名的行数
            resp.put("renamed", renamed);
            // 本地找不到原文的行数
            resp.put("notFound", notFound);
            // 跳过的行数
            resp.put("skipped", skipped);
            // 逐条明细
            resp.put("items", items);
        // catch 分支：整批异常统一转 ok=false
        } catch (Exception e) {
            // 导入失败
            resp.put("ok", false);
            // 返回异常消息
            resp.put("error", e.getMessage());
        // catch 块结束
        }
        // 返回导入结果
        return resp;
    // importOriginals 方法结束
    }

    /** 把 bytes 直接打到 MinIO（FileStorageService.store 会插一行，本端点要的是"只放字节不插行"）。 */
    // 定义无返回值的方法，执行操作但不返回结果
    private void putObject(String objectKey, byte[] bytes) {
        // 把字节数组转换成 S3 RequestBody 对象
        software.amazon.awssdk.core.sync.RequestBody body = software.amazon.awssdk.core.sync.RequestBody.fromBytes(bytes);
        // 构造 S3 PutObject 请求
        software.amazon.awssdk.services.s3.model.PutObjectRequest req = software.amazon.awssdk.services.s3.model.PutObjectRequest.builder()
                // 续行：目标桶名（由 FileStorageService 从配置读）
                .bucket(fileStorageService.getBucket())
                // 续行：对象键，形如 topicId/originals/subId/xxx.md
                .key(objectKey)
                // 续行：统一按二进制流存，避免 S3 端二次推断 MIME
                .contentType("application/octet-stream")
                // 续行：构建不可变请求对象
                .build();
        // 调用 S3 客户端上传对象
        fileStorageService.getS3().putObject(req, body);
    // putObject 方法结束
    }

    /**
     * entityRelationCountOf —— 取一份 topic_file 的实体/关系数（文档管理页列表列）。
     *
     * 数据优先级（）：
     *   1) 台账：topic_file.entity_count / relation_count
     *      —— 抽取完成时由 IngestService.finishIngest 回填，是"这篇文档自己产出的"数字，
     *         既准确又零查询成本。绝大多数情况走这里。
     *   2) 兜底：按 label 现算
     *      —— 历史数据（之前入库、台账字段为空）才会走。
     *         挂在子图 → MATCH (n:sub_<sid>) 里按 docId 数；
     *         挂在主题 → MATCH (n:topic_<tid>) 里按 docId 数。
     *
     * 未抽取的判定：用 status + doc_id，而不是 chunks_count。
     *   chunks_count 此前从未在正常抽取链路里回填过（一直停在建表默认 0），
     *   拿它当"未抽取"判据会把所有已完成抽取的文档一律误判成未抽取，
     *   导致实体/关系列整片显示"—"、段落列显示 0。真正的判据是
     *   "有没有 doc_id"——doc_id 是抽取成功后才由 finishIngest 写进去的。
     *
     * 返类型 Integer[]：null 表示未抽取（前端显示"—"），非 null 是真实计数。
     */
    private Integer[] entityRelationCountOf(TopicFile f) {
        // try 包住图查询：取不到数字时返回 null，页面显示"—"即可
        try {
            // 1) 台账优先（抽取时回填，最准）
            if (f.getEntityCount() != null && f.getRelationCount() != null) {
                // 直接返回台账里的两个计数
                return new Integer[]{f.getEntityCount(), f.getRelationCount()};
            // if 块结束：台账有数就不再查图
            }
            // 2) 没有台账计数 → 判是否真抽过：既没 doc_id 又不是 extracted 状态 → 未抽取
            String docId = (f.getDocId() != null && !f.getDocId().isBlank())
                    // 续行：优先台账里的 document_id
                    ? f.getDocId()
                    // 续行：兜底用 doc-<shareKey>，都没有则空串
                    : (f.getShareKey() != null && !f.getShareKey().isBlank() ? "doc-" + f.getShareKey() : "");
            // 状态是否为已抽取
            boolean extracted = "extracted".equalsIgnoreCase(f.getStatus());
            // 无 docId 或未抽取，一律视为"还没有数字"
            if (docId.isBlank() || !extracted) return null;
            // 3) 兜底：按 label + docId 现算
            String label = (f.getSubTopicId() != null && !f.getSubTopicId().isBlank())
                    // 续行：挂在子图就用 sub_* label
                    ? subLabelOf(f.getSubTopicId())
                    // 续行：挂在主题就用 topic_* label
                    : topicLabelOf(f.getTopicId());
            // label 拼不出来（topicId 为空等）也没法查
            if (label.isBlank()) return null;
            // 统计实体数（上限 5000）
            int ent = neo4j.entitiesByDocId(label, docId, 5000).size();
            // 统计关系数（上限 20000）
            int rel = neo4j.relationsByDocId(label, docId, 20000).size();
            // 返回现算结果
            return new Integer[]{ent, rel};
        // catch 分支：Neo4j 不可用时返回 null，避免整页 500
        } catch (Exception ex) {
            // 查询失败，返回 null
            return null;
        // catch 块结束
        }
    // entityRelationCountOf 方法结束
    }

/** 模糊匹配文件名（去掉 .md/.txt 后缀做"长公共子串"对比）。
     * 背景：sync-lightrag 时 LightRAG 文件名可能跟原文 .md 不完全一致
     *   原"01a-妃子笑-百科品种词条-百度百科.md"
     *   LightRAG "妃子笑-百科品种词条_形态产地分布-百度百科.md"
     * 两者的核心信息"百科品种词条-百度百科"是一致的，按"最长公共子串 ≥ 12 字符"命中。
     */
    private TopicFile findByFilename(java.util.Map<String, TopicFile> index, String name) {
        // 先精确匹配文件名
        if (index.containsKey(name)) return index.get(name);
        // 去掉后缀转小写
        String base = stripExt(name).toLowerCase();
        // 当前最佳候选
        TopicFile best = null;
        // 当前最高分
        int bestScore = 0;
        // 与索引里每个文件名比一次公共子串
        for (var e : index.entrySet()) {
            // 去掉后缀转小写
            String kb = stripExt(e.getKey()).toLowerCase();
            // 计算最长公共子串长度
            int score = longestCommonPrefixSuffix(base, kb);
            // 更高分则替换候选
            if (score > bestScore) {
                // 更新最高分
                bestScore = score;
                // 更新候选对象
                best = e.getValue();
            // if 块结束
            }
        // for 循环结束：索引遍历完
        }
        // 阈值：≥ 12 字符才认；否则视为不命中（避免误把"01a-..."匹配到"01b-..."）
        return bestScore >= 12 ? best : null;
    // findByFilename 方法结束
    }

    /** 去掉 .md / .txt 后缀。 */
    private static String stripExt(String s) {
        // 转小写判断后缀
        String l = s.toLowerCase();
        // .md 只有 3 个字符，直接截掉
        if (l.endsWith(".md")) return s.substring(0, s.length() - 3);
        // .txt 是 4 个字符
        if (l.endsWith(".txt")) return s.substring(0, s.length() - 4);
        // 其它后缀原样返回
        return s;
    // stripExt 方法结束
    }

    /** 两字符串"最长公共连续段"长度（粗略 LCS 但用滑动窗口）。 */
    private static int longestCommonPrefixSuffix(String a, String b) {
        // 任一为空则没有公共段
        if (a.isEmpty() || b.isEmpty()) return 0;
        // 记录目前找到的最长公共段长度
        int max = 0;
        // 以 a 的每个位置为窗口起点
        for (int i = 0; i < a.length(); i++) {
            // 段至少 6 字符
            for (int j = i + 6; j <= a.length(); j++) {
                // 取子串
                String sub = a.substring(i, j);
                // 如果 b 包含该子串且长度更大，更新最大值
                if (b.contains(sub) && sub.length() > max) max = sub.length();
            // 内层 for 结束：以 i 为起点的所有窗口都试过
            }
            // 优化：如果已经找到足够长的公共段，提前退出
            if (max >= 24) break;
        // 外层 for 结束
        }
        // 返回最长公共段长度
        return max;
    // longestCommonPrefixSuffix 方法结束
    }

    /**
     * POST /api/docs/preview —— 解析结果在线预览（F4，只转换不抽取）。
     *
     * <p>教师上传 PDF/PPTX 之后，正式入库（跑 LLM 抽取、消耗额度）之前，
     * 可以先看看"解析出来的 Markdown 长什么样"，并把明显的 OCR 错字改掉。
     *
     * <p>这个端点**只调 LightRAG 的预览端点**（{@code POST /documents/preview}），
     * 它跑的是与抽取链路同一套转换器与两道闸门，但停在转换结束的位置：
     * 不跑 LLM、不写图谱、不写 doc_status、不落 sidecar。
     *
     * <p>入参（multipart/form-data）：
     *   file    文件本体（不落对象存储，不进台账）
     *
     * <p>响应：{ok, filename, markdown, engine, admission, fidelity, metrics}
     *   - markdown：转换后的 Markdown，前端在弹窗里渲染 + 可编辑
     *   - admission / fidelity：两道闸门的报告（准入 / 保真）
     *   - metrics：转换指标（字符量、表格数、公式数、覆盖率…）
     *
     * <p>失败语义：
     *   - 上游 400：文件本身不合格 / 转换失败 → ok=false + error（含原因码）
     *   - 上游 503：本部署缺百度密钥等能力 → ok=false + error + skipAllowed=true
     *     （前端据此让用户"跳过预览直接上传"）
     */
    // 映射 POST 请求到本方法，完整路径为 /api/docs/preview
    @org.springframework.web.bind.annotation.PostMapping("/preview")
    // 返回一个 Map，前端直接读 markdown / admission / fidelity / metrics
    public Map<String, Object> preview(
            // 注解，标记这个参数从请求的 multipart/form-data 中获取
            @org.springframework.web.bind.annotation.RequestParam("file") org.springframework.web.multipart.MultipartFile file) {
    // 方法体开始
        // 响应体
        Map<String, Object> resp = new LinkedHashMap<>();
        // 原始文件名：出错的提示里要用它定位是哪份文件
        String origName = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        // try 包住整条链路：任何异常都转成 ok=false 的 JSON，前端不会白屏
        try {
            // 调 LightRAG 的预览端点：只转换不抽取
            Map<String, Object> r = lightragClient.previewFile(
                            // LightRAG 根地址
                            lightragClient.baseUrl(),
                            // 原始文件名（后缀与 hint 决定用哪个转换器）
                            origName,
                            // 文件字节
                            file.getBytes())
                    // 预览可能触发百度在线解析，放宽超时（与客户端一致：30s）
                    .timeout(java.time.Duration.ofSeconds(30))
                    // 阻塞拿结果（控制器是同步模型）
                    .block();
            // 上游没给结果：判失败，不让前端拿空 Markdown 往下走
            if (r == null || r.isEmpty()) {
                // 标记失败
                resp.put("ok", false);
                // 给出可读原因
                resp.put("error", "解析预览未返回结果，请稍后重试");
                // 返回
                return resp;
            // if 块结束
            }
            // 标记成功
            resp.put("ok", true);
            // 回显文件名
            resp.put("filename", r.get("filename") == null ? origName : r.get("filename"));
            // 转换后的 Markdown（前端渲染 + 可编辑）
            resp.put("markdown", r.get("markdown") == null ? "" : r.get("markdown"));
            // 实际使用的转换器（native / mdconv / baidu / legacy…）
            resp.put("engine", r.get("engine") == null ? "" : r.get("engine"));
            // 准入校验报告
            resp.put("admission", r.get("admission"));
            // 保真校验报告
            resp.put("fidelity", r.get("fidelity"));
            // 转换指标
            resp.put("metrics", r.get("metrics"));
        // catch 分支：上游拒绝 / 网络异常统一转结构化错误
        } catch (Exception e) {
            // 提取上游的中文 detail（LightRagUpstreamException 里有）
            String detail = upstreamDetail(e);
            // 上游是 503：能力缺失（缺百度密钥等），允许用户跳过预览直接上传
            boolean skipAllowed = upstreamStatus(e) == 503;
            // 标记失败
            resp.put("ok", false);
            // 返回可读原因
            resp.put("error", detail == null || detail.isBlank() ? ("预览失败：" + e.getMessage()) : detail);
            // 是否允许跳过预览（前端据此显示"直接上传"按钮）
            resp.put("skipAllowed", skipAllowed);
        // catch 块结束
        }
        // 返回预览结果
        return resp;
    // preview 方法结束
    }

    /**
     * upstreamStatus —— 从异常链里取 LightRAG 的 HTTP 状态码。
     *
     * <p>找不到时返回 0（表示"不是上游拒绝"，而是网络异常之类）。
     */
    // 私有静态方法：取上游状态码
    private static int upstreamStatus(Exception e) {
    // 方法体开始
        // 沿 cause 链找上游异常（包装层可能把它埋了一层）
        Throwable t = e;
        // 层数上限，防止异常链成环
        int guard = 0;
        // 逐层解包
        while (t != null && guard++ < 6) {
            // 找到上游拒绝异常就返回它的状态码
            if (t instanceof com.lightrag.easygraph.client.LightRagUpstreamException) {
                // 直接返回状态码
                return ((com.lightrag.easygraph.client.LightRagUpstreamException) t).getStatusCode();
            // if 结束
            }
            // 继续往下一层找
            t = t.getCause();
        // while 结束
        }
        // 没找到上游异常：0 表示"不是上游拒绝"
        return 0;
    // upstreamStatus 方法结束
    }

    /**
     * upstreamDetail —— 从异常链里取 LightRAG 的中文 detail。
     *
     * <p>LightRAG 的错误约定是 {@code {"detail": "中文说明"}}，这比
     * "400 Bad Request" 有用得多（用户能知道到底该换文件还是该换引擎）。
     */
    // 私有静态方法：取上游中文 detail
    private static String upstreamDetail(Exception e) {
    // 方法体开始
        // 沿 cause 链找上游异常
        Throwable t = e;
        // 层数上限，防止异常链成环
        int guard = 0;
        // 逐层解包
        while (t != null && guard++ < 6) {
            // 找到上游拒绝异常就取它的 detail
            if (t instanceof com.lightrag.easygraph.client.LightRagUpstreamException) {
                // detail 可能为 null：上游有时只给状态码
                return ((com.lightrag.easygraph.client.LightRagUpstreamException) t).getDetail();
            // if 结束
            }
            // 继续往下一层找
            t = t.getCause();
        // while 结束
        }
        // 没找到上游异常：返回 null（调用方退回原始异常消息）
        return null;
    // upstreamDetail 方法结束
    }

    /**
     * POST /api/docs/upload —— 新增文档（前端文档管理页的"＋新增文档"用这个端点）。
     *
     * 入参（multipart/form-data）：
     *   file         文件本体（支持 .docx/.pdf/.md/.txt）
     *   topicId      必填：所属主题
     *   subTopicId   可选：所属子主题；**不传 / 传空则自动归到该主题的「其他」子主题**
     *   markdownOverride 可选：人工订正后的 Markdown（F4）
     *
     * 业务流：
     *   1) 校验主题存在 + 文件后缀在白名单内
     *   2) 存到对象存储并写 topic_file（status=pending）
     *   3) 入队到抽取管线（与 /api/upload 走同一条链路）
     *   4) 抽取完成后由管线统一打 topic_/sub_ 标签、写 ES 索引、回填实体/关系数
     *
     * markdownOverride 怎么用（F4）：
     *   用户在预览弹窗里订正了 Markdown → 把订正后的全文带上 → 后端把它
     *   单独存成一个 .md 对象，写进 topic_file.markdown_path → 抽取链路
     *   **改读这一份**（.md 走 LightRAG 的 native 引擎，是最保真的入队路径）。
     *   原始文件仍然完整保留在 storage_path（下载原文、文档详情都指它）。
     *
     * 为什么不再直接调 LightRAG？
     *   直调 LightRAG 会绕过三件事，导致"文档进去了但图里看不到"：
     *     - 主题提示词没切换（抽出来的实体类型不贴合该主题）
     *     - 没打 topic_/sub_ 标签（图切片切不出来）
     *     - 没写 ES 索引（文档管理页搜不到）
     *   统一走管线后，这些步骤一个都不会漏。
     *
     * 响应：{ok, filename, topicId, subTopicId, runId, note}
     *   runId 用于轮询管线进度（GET /api/pipeline/{runId}）
     */
    // 注解，标记这个端点处理 POST 请求
    @org.springframework.web.bind.annotation.PostMapping("/upload")
    // 新增文档入口：校验 → 落盘记账 → 入队抽取，全程异步
    public Map<String, Object> upload(
            // 注解，标记这个参数从请求的 multipart/form-data 中获取
            @org.springframework.web.bind.annotation.RequestParam("file") org.springframework.web.multipart.MultipartFile file,
            // 注解，标记这个参数从请求参数中获取
            @org.springframework.web.bind.annotation.RequestParam("topicId") String topicId,
            // 注解，标记这个参数从请求参数中获取，可选
            @org.springframework.web.bind.annotation.RequestParam(required = false) String subTopicId,
            // 注解，标记这个参数从请求参数中获取，默认值为 false
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "false") boolean autoSubTopic,
            // 注解，标记这个参数从请求参数中获取，可选：人工订正后的 Markdown（F4）
            @org.springframework.web.bind.annotation.RequestParam(required = false) String markdownOverride) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // 原始文件名：提到 try 外面，catch 里写诊断日志时还要用它（定位是哪次上传）
        String origName = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        // try 包住整个新增流程：任何异常都转成 ok=false 的 JSON
        try {
            // 1) 校验主题
            Topic topic = topicMapper.selectById(topicId);
            // 主题不存在则无法归属，直接打回
            if (topic == null) {
                // 主题不存在
                resp.put("ok", false);
                // 带上 topicId 便于定位
                resp.put("error", "主题 id 不存在：" + topicId);
                // 结束方法
                return resp;
            // if 块结束：主题不存在时已提前返回
            }
            // 2) 校验文件后缀
            //    白名单来自 LightRAG 的 supported_file_types（服务端实际能力），
            //    不再在这里硬编码一份——硬编码的清单必然会与解析路由漂移。
            // 用白名单服务判定后缀是否受支持
            if (!supportedFormatsService.isSupported(origName)) {
            // if 体开始
                // 文件格式不支持
                resp.put("ok", false);
                // 列出当前实际支持的后缀（读自 LightRAG，附带兜底清单）
                resp.put("error", "暂不支持的文件格式，当前支持：" + supportedFormatsService.describeSupported());
                // 结束方法
                return resp;
            // if 块结束：后缀不在白名单时已提前返回
            }
            // 3) 定归属：用户没选（或前端漏传）→ 归到该主题的系统兜底子主题「其他」
            //    用户需求："文档上传后，用户选主题后，子主题默认是其他，除非他修改"
            //    这是后端兜底，即使前端将来改了默认逻辑也不会漏。
            String subId = (subTopicId != null && !subTopicId.isBlank()) ? subTopicId : null;
            // 没传子主题 → 自动落「其他」
            if (subId == null) {
                // 确保该主题有系统子主题「其他」
                SubTopic other = topicService.ensureSystemSubTopic(topicId);
                // 取「其他」的 id
                subId = other == null ? null : other.getId();
            // else 分支：调用方传了子主题，需要校验归属
            } else {
                // 校验子主题确实属于这个主题（防跨主题乱挂）
                SubTopic st = subTopicMapper.selectById(subId);
                // 子主题不存在或 topicId 对不上都拒绝
                if (st == null || !topicId.equals(st.getTopicId())) {
                    // 子主题不存在或不属于该主题
                    resp.put("ok", false);
                    // 说明校验失败
                    resp.put("error", "子主题不存在或不属于该主题");
                    // 结束方法
                    return resp;
                // if 块结束：子主题校验失败时已提前返回
                }
            // if-else 块结束：subId 已确定
            }
            // 存储文件并创建 topic_file 记录
            TopicFile tf = fileStorageService.store(topicId, subId, origName, file.getBytes());
            // F4：人工订正后的 Markdown 单独存一份 .md 对象，指针写进 topic_file.markdown_path。
            // 抽取链路（IngestService）在 markdown_path 非空时改读这一份 —— .md 走 LightRAG 的
            // native 引擎，是最保真的入队路径（标题层级 / 表格 / 公式都还在）。
            // 原件仍然完整保留在 storage_path（下载原文、文档详情都指它），不覆盖。
            if (markdownOverride != null && !markdownOverride.isBlank()) {
                // 存订正稿（只放字节、不插行），返回 object key
                String mdKey = fileStorageService.storeCorrectedMarkdown(topicId, origName, markdownOverride);
                // 指针回写台账：只更新 markdown_path 一列
                TopicFile upd = new TopicFile();
                upd.setId(tf.getId());
                upd.setMarkdownPath(mdKey);
                upd.setUpdatedAt(java.time.Instant.now());
                topicFileMapper.updateById(upd);
                // 内存对象也补上：后面的响应与入队都用同一份记录
                tf.setMarkdownPath(mdKey);
            }
            // 落盘 + 台账成功
            resp.put("ok", true);
            // 回显最终文件名
            resp.put("filename", tf.getFilename());
            // 回显主题
            resp.put("topicId", topicId);
            // 回显最终子主题（可能是自动补的「其他」）
            resp.put("subTopicId", tf.getSubTopicId());
            // 子主题中文名，前端可直接提示"已归到『其他』"
            resp.put("subTopicName", subId == null ? null : subTopicNameOf(topicId, subId));

            // 4) 入队到抽取管线（mode=new → 直接抽，不删旧文档）
            String trackId = ingestTracker.newTrackId();
            // 初始化抽取进度记录
            ingestTracker.init(trackId, topicId, tf.getFilename());
            // 创建管线运行记录（新建模式）
            String runId = pipelineRunService.enqueue("extract", topicId, tf.getSubTopicId(),
                    // 续行：文件主键 + 文件名 + 老进度条 trackId
                    tf.getId(), tf.getFilename(), trackId,
                    // 续行：MODE_NEW 表示首次抽取，worker 不会先删文档
                    com.lightrag.easygraph.pipeline.PipelineRunService.MODE_NEW);
            // 台账没建成说明无法追踪任务
            if (runId == null) {
                // 管线记录创建失败
                resp.put("ok", false);
                // 提示表不可用
                resp.put("error", "创建管线记录失败（pipeline_run 表不可用）");
                // 结束方法
                return resp;
            // if 块结束：台账创建失败时已提前返回
            }
            // 把任务推入队列
            if (!pipelineQueue.submit("extract", runId)) {
                // 队列已满，标记失败
                pipelineRunService.fail(runId, "队列已满，请稍后重试");
                // 告诉前端没排上
                resp.put("ok", false);
                // 建议稍后重试
                resp.put("error", "抽取队列已满，请稍后重试");
                // 结束方法
                return resp;
            // if 块结束：队列满时已提前返回
            }
            // runId 给新管线进度轮询用
            resp.put("runId", runId);
            // trackId 给老进度条轮询用
            resp.put("trackId", trackId);
            // 一句人类可读的提示
            resp.put("note", "已入队，正在抽取");
        // catch 分支：IO/数据库异常统一转结构化错误
        } catch (Exception e) {
            // 上传失败
            resp.put("ok", false);
            // 返回异常消息
            resp.put("error", e.getMessage());
            // F7：如果异常里带得出结构化诊断（原因码 + 中文说明 + 修复建议），
            //    一并返回给前端直接展示，并落一份进 service_log 供事后复盘。
            //    拿不到诊断时（磁盘满、DB 断等非上游问题）就跳过，不编造原因。
            Map<String, Object> diag = uploadDiagnosticService.build(e);
            // 有诊断才加字段（新增字段是加法，不破坏既有契约）
            if (diag != null) {
                // diagnostic 字段：结构化诊断包
                resp.put("diagnostic", diag);
                // 把中文说明 + 修复建议拼进 error，前端不改也能直接显示
                resp.put("error", com.lightrag.easygraph.service.ingest.UploadDiagnosticService.friendly(diag));
                // 落库：写入 service_log（运维日志中心可见）
                uploadDiagnosticService.record(diag, topicId, null, origName);
            // if 结束
            }
        // catch 块结束
        }
        // 返回受理结果
        return resp;
    // upload 方法结束
    }

    /**
     * GET /api/docs/suggest-subtopic —— AI 辅助决定子主题。
     *
     * 让 LLM 在该主题的子主题列表里挑一个最匹配文档的。
     * 走 llm-service 的 /llm/prompt/classify-document（提示词在 Python 侧）。
     *
     * 入参 query：{topicId, filename, content?}
     * 响应：{ok, suggested, reason}
     */
    @GetMapping("/suggest-subtopic")
    // AI 辅助选子主题：把候选列表塞进 prompt，让 LLM 挑一个
    public Map<String, Object> suggestSubtopic(
            // 注解，标记这个参数从请求参数中获取
            @org.springframework.web.bind.annotation.RequestParam String topicId,
            // 注解，标记这个参数从请求参数中获取
            @org.springframework.web.bind.annotation.RequestParam String filename,
            // 注解，标记这个参数从请求参数中获取，可选
            @org.springframework.web.bind.annotation.RequestParam(required = false) String content) {
        // 创建响应对象
        Map<String, Object> resp = new LinkedHashMap<>();
        // try 包住整个 AI 辅助流程
        try {
            // 取子主题列表
            var subs = subTopicMapper.selectByTopicId(topicId);
            // 没有子主题就没什么可推荐的
            if (subs == null || subs.isEmpty()) {
                // 该主题没有子主题，无需 AI 辅助
                resp.put("ok", false);
                // 说明原因
                resp.put("error", "该主题没有子主题，无需 AI 辅助");
                // 结束方法
                return resp;
            // if 块结束：无候选时已提前返回
            }
            // 候选列表：id / name / description，交给 llm-service 组织提示词
            List<Map<String, String>> options = new ArrayList<>();
            for (var st : subs) {
                Map<String, String> o = new LinkedHashMap<>();
                o.put("id", st.getId());
                o.put("name", st.getName() == null ? "" : st.getName());
                o.put("description", st.getDescription() == null ? "" : st.getDescription());
                options.add(o);
            }
            // 提示词与解析都在 llm-service（prompts/classify_document.txt）；
            // 返回的 id 已在 Python 侧校验过属于候选列表，Java 不再做正则解析
            String suggested = llmService.classifyDocument(
                    filename, content == null ? "" : content, options);
            // AI 辅助成功（模型没给出有效建议也是成功，suggested 为空串）
            resp.put("ok", true);
            // 建议的子主题 id
            resp.put("suggested", suggested);
            // 给前端展示一句选择结果（模型原始输出不再回传，避免暴露提示词细节）
            resp.put("reason", suggested.isEmpty() ? "AI 未给出有效建议" : "AI 选择子主题 " + suggested);
        // catch 分支：整体异常转结构化错误
        } catch (Exception e) {
            // AI 辅助失败
            resp.put("ok", false);
            // 返回异常消息
            resp.put("error", e.getMessage());
        // catch 块结束
        }
        // 返回建议结果
        return resp;
    // suggestSubtopic 方法结束
    }
// 类体结束：DocController 定义完毕
}