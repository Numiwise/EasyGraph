// 声明本类所属的包路径（ingest 子包，负责文件抽取入库）
package com.lightrag.easygraph.service.ingest;

/*
 * ============================================================================
 * IngestService —— EasyGraph 上传流水线（单 LightRAG 方案）
 * ============================================================================
 *
 * 一句话：用户上传文件后，由队列 worker 在后台线程里跑"读盘 → 推单 LightRAG → 写状态"。
 *
 * 与老版（per-sub_topic 容器）的区别：
 *   - 老版：每个 sub_topic 起独立 LightRAG 容器；按 subTopicId 路由到对应容器
 *   - 新版（单 LightRAG）：所有文件都推到 SingleLightRagManager.BASE_URL，
 *           workspace 字段传 topicId，LightRAG 自己按 workspace 隔离
 *
 * 谁调它？
 *   - PipelineQueueWorker → extractPipeline.execute() → runInline / reextractInline
 *     （HTTP 线程只负责入队，真正抽取在 pipeline-extract-worker 线程上串行跑）
 *
 * 它依赖谁？
 *   - FileStorageService   —— 读文件字节
 *   - LightRagClient       —— HTTP 推单 LightRAG
 *   - TopicFileMapper      —— 写 topic_file 状态 (processing → extracted)
 *   - IngestTracker        —— 写进度给前端轮询
 *
 * ============================================================================
 */

// FileStorage —— 读后端对象存储（S3 mock / MinIO / AWS S3）上的文件
import com.lightrag.easygraph.storage.FileStorageService;
// LightRagClient —— HTTP 胶水
import com.lightrag.easygraph.client.LightRagClient;
// Neo4jClient —— Neo4j Bolt 客户端（写 sub_topic_id 属性 / 读图）
import com.lightrag.easygraph.client.Neo4jClient;
// TopicFile —— 文件实体
import com.lightrag.easygraph.domain.TopicFile;
// TopicFileMapper —— DAO
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// GraphCacheService —— Redis 缓存
import com.lightrag.easygraph.cache.GraphCacheService;
// PromptProfileService —— 主题级抽取提示词（上传前激活到 {workspace}.yml）
import com.lightrag.easygraph.service.topic.PromptProfileService;
// Logger
import org.slf4j.Logger;
// LoggerFactory —— 按类名生成 Logger 实例
import org.slf4j.LoggerFactory;
// Service —— Spring Bean 注册注解
import org.springframework.stereotype.Service;

// 标准字符集常量，文件字节转字符串时用
import java.nio.charset.StandardCharsets;
// Instant —— UTC 时间戳，写 updated_at/extracted_at
import java.time.Instant;
// Map —— 承载 LightRAG 上传响应
import java.util.Map;

/**
 * 单 LightRAG 方案下的"文件 → 主题"抽取流水线。
 *
 * 步骤：
 *   stage 1 (10%) uploading             —— 入口
 *   stage 2 (30%) reading               —— 读盘
 *   stage 3 (70%) uploading_to_lightrag —— 推单 LightRAG
 *   stage 4 (100%) done                 —— 完成
 *
 * 失败：tracker.fail(trackId, note) 写 failed
 */
// @Service：注册为 Spring 单例 Bean，由队列 worker 注入使用
@Service
// 声明公共类 IngestService
public class IngestService {
// 类体开始的花括号

    // 本类专属 SLF4J Logger（static final：类级别唯一）
    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    // 日志字段声明结束

    // 依赖：LightRAG HTTP 客户端，final 保证构造后不变（线程安全）
    private final LightRagClient lightRagClient;
    // 字段声明结束
    // 依赖：文件存储服务（读磁盘/对象存储字节）
    private final FileStorageService fileStorageService;
    // 字段声明结束
    // 依赖：topic_file 表 DAO（MyBatis Mapper）
    private final TopicFileMapper topicFileMapper;
    // 字段声明结束
    // 依赖：进度上报器（前端轮询读取）
    private final IngestTracker tracker;
    // 字段声明结束
    // 依赖：Redis 图缓存服务；抽取完成 → invalidate 缓存
    private final GraphCacheService graphCache;
    // 字段声明结束
    // 依赖：Neo4j Bolt 客户端；抽取完成后给节点打 topic_/sub_ 额外 label
    private final Neo4jClient neo4jClient;
    // 字段声明结束
    // ：上传前把该主题的抽取提示词"激活"成 LightRAG 当前 workspace 的 yml
    // 依赖：主题提示词服务（激活 yml + 返回快照）
    private final PromptProfileService promptProfileService;
    // 字段声明结束
    // ：重抽取时按文件名反查 LightRAG 真实 doc_id（PG 是权威源）
    // 依赖：LightRAG PG 直查客户端（doc_status 表）
    private final com.lightrag.easygraph.client.LightRagPgClient lightRagPgClient;
    // 字段声明结束
    // 依赖：主题映射服务——抽取完成后把实体/关系/chunk 与主题的对应关系写入 topic_binding，
    //   供问答时按用户勾选的主题精确过滤（LightRAG 本身不做主题映射）
    private final com.lightrag.easygraph.service.topic.TopicBindingService topicBindingService;
    // 字段声明结束
    // 依赖：llm-service 客户端——抽取完成后触发 BM25 倒排索引重建（异步，失败不影响抽取）
    private final com.lightrag.easygraph.client.LlmServiceClient llmServiceClient;
    // 字段声明结束
    // 依赖：上传失败诊断服务——把 LightRAG 的中文 detail 翻译成结构化诊断包（F7）
    //   为什么放在这里：真正调 LightRAG /documents/upload 的就是本类（后台 worker 线程），
    //   准入校验被拒（400）也是在这里发生的；DocController 的同步上传端点只负责入队，
    //   它自己碰不到上游拒绝。诊断必须落在真正失败的那一层才抓得到。
    private final UploadDiagnosticService uploadDiagnosticService;
    // 字段声明结束
    // 依赖：格式白名单服务 —— 后缀规则的唯一事实源。
    //   降级判据（"这个文件能不能按纯文本降级"）必须与上传准入白名单同源，
    //   否则两处各写一份清单必然漂移（本功能要消灭的正是这类漂移）。
    private final SupportedFormatsService supportedFormatsService;
    // 字段声明结束

    /**
     * baseLabel —— LightRAG 写 Neo4j 时用的主 label（容器 WORKSPACE=all_topics）。
     * 壳在打额外 label 时需要先 `MATCH (n:`<baseLabel>`)` 圈定候选节点，
     * 避免误改到别的东西（Neo4j 里可能还有 _-prefixed 的元数据节点）。
     */
    // 字段：LightRAG 的 Neo4j 主 label，final 由构造器赋值
    private final String baseLabel;
    // 字段声明结束

    // 公共构造器：Spring 按参数类型自动注入全部依赖
    public IngestService(LightRagClient lightRagClient,
    // 参数列表换行续写开始
                         FileStorageService fileStorageService,
    // 参数 2：文件存储
                         TopicFileMapper topicFileMapper,
    // 参数 3：topic_file DAO
                         IngestTracker tracker,
    // 参数 4：进度上报器
                         GraphCacheService graphCache,
    // 参数 6：Redis 缓存服务
                         Neo4jClient neo4jClient,
    // 参数 7：Neo4j 客户端
                         PromptProfileService promptProfileService,
    // 参数 8：提示词服务
                         com.lightrag.easygraph.client.LightRagPgClient lightRagPgClient,
    // 参数 9：PG 直查客户端
    // 参数 10：主题映射服务（抽取后写 topic_binding）
                         com.lightrag.easygraph.service.topic.TopicBindingService topicBindingService,
    // 参数 11：llm-service 客户端（抽取完成后触发 BM25 索引重建）
                         com.lightrag.easygraph.client.LlmServiceClient llmServiceClient,
    // 参数 12：上传失败诊断服务（F7）
                         UploadDiagnosticService uploadDiagnosticService,
    // 参数 13：从配置读 baseLabel，缺省 all_topics
                         @org.springframework.beans.factory.annotation.Value("${lightrag.base-label:all_topics}") String baseLabel,
    // 参数 14：格式白名单服务（后缀规则唯一事实源）
                         SupportedFormatsService supportedFormatsService) {
    // 参数列表结束，方法体开始
        // 保存 LightRagClient 引用
        this.lightRagClient = lightRagClient;
        // 保存 FileStorageService 引用
        this.fileStorageService = fileStorageService;
        // 保存 TopicFileMapper 引用
        this.topicFileMapper = topicFileMapper;
        // 保存 IngestTracker 引用
        this.tracker = tracker;
        // 保存 GraphCacheService 引用
        this.graphCache = graphCache;
        // 保存 Neo4jClient 引用
        this.neo4jClient = neo4jClient;
        // 保存 PromptProfileService 引用
        this.promptProfileService = promptProfileService;
        // 保存 LightRagPgClient 引用
        this.lightRagPgClient = lightRagPgClient;
        // 保存主题映射服务引用（抽取后写 topic_binding）
        this.topicBindingService = topicBindingService;
        // 保存 llm-service 客户端（抽取完成后触发 BM25 索引重建）
        this.llmServiceClient = llmServiceClient;
        // 保存上传失败诊断服务引用（F7）
        this.uploadDiagnosticService = uploadDiagnosticService;
        // 保存格式白名单服务引用（后缀规则唯一事实源）
        this.supportedFormatsService = supportedFormatsService;
        // 防御：baseLabel 为空时回退到默认 all_topics
        this.baseLabel = (baseLabel == null || baseLabel.isBlank()) ? "all_topics" : baseLabel;
    // 构造器方法体结束
    }
    // 构造器声明结束

    /**
     * 同步执行首次抽取（由壳的管线 worker 在消费队列时调用）。
     *
     * 为什么是同步的：队列里只有一个消费线程，"串行"这件事由队列保证。
     * 这里再套一层 @Async 只会把任务甩到线程池，反而破坏串行，
     * 让进度上报和"执行中"状态对不上。
     */
    // 公共方法：首次抽取入口，直接委托给 runPipeline（不删旧文档）
    public void runInline(String trackId, TopicFile tf) {
    // 方法体开始
        // 调用共用流水线，deleteOldFirst=false 表示首次抽取
        runPipeline(trackId, tf, false);
    // 方法体结束
    }
    // 方法声明结束

    /**
     * 同步执行重抽取（队列 worker 用，mode=reextract 时走它）。
     *
     * 与首次抽取的唯一区别：**先删掉 LightRAG 里的旧文档**。
     *   1) 不删的话，同名同内容的 /documents/upload 会被 LightRAG 判重复 → HTTP 409；
     *   2) 删掉后新旧抽取结果不会叠加（旧实体如果不被其它文档引用会一并消失）；
     *   3) 只影响这一篇文档，其它文档（各自的 doc_id）完全不受影响。
     *
     * 提示词取的是"主题当前的提示词"（activateForTopic），
     * 所以用户改完提示词后点重抽取，这篇文档就会按新提示词重抽。
     */
    // 公共方法：重抽取入口，委托 runPipeline 并标记先删旧文档
    public void reextractInline(String trackId, TopicFile tf) {
    // 方法体开始
        // 调用共用流水线，deleteOldFirst=true 触发前置删除
        runPipeline(trackId, tf, true);
    // 方法体结束
    }
    // 方法声明结束

    /**
     * 真正的流水线实现（两条入口共用）。
     *
     * 注意：方法名带 Pipeline，但它【不是】壳的统一管线编排器
     * （那是 pipeline 包下的 ExtractPipeline），而是"抽取这条链路的具体步骤"。
     * 调用方（UploadController / DocController）负责先入队，
     * 由 pipeline 包统一编排阶段与进度上报。
     *
     * @param deleteOldFirst true = 先把 LightRAG 里的旧文档删掉（重抽取）
     */
    // 私有方法：抽取流水线主体（trackId=进度任务 id，tf=文件记录，deleteOldFirst=是否先删旧）
    private void runPipeline(String trackId, TopicFile tf, boolean deleteOldFirst) {
    // 方法体开始
        // ===== stage 1：入口 =====
        // 上报第一阶段的进度（10%，uploading），文案按是否重抽取区分
        tracker.stage(trackId, "uploading", 10, deleteOldFirst ? "重新抽取：开始" : "start pipeline");
        // 阶段上报语句结束
        // try 块：整条流水线的异常统一兜底
        try {
        // try 体开始
            // ===== stage 1.5（仅重抽取）：删掉 LightRAG 里的旧文档 =====
            // 为什么必须在"上传之前"？
            //   LightRAG 的 doc_id 由文件内容算出（doc-<md5>），同名同内容再次上传会被
            //   判定为重复文档直接返 409；先删掉才能"原地重抽"。
            // 仅重抽取模式才需要前置删除
            if (deleteOldFirst) {
            // if 体开始
                // 按优先级定位这篇文件在 LightRAG 里的旧 doc_id
                String oldDocId = resolveExistingDocId(tf);
                // 变量声明结束
                // 找到了有效 doc_id 才执行删除
                if (oldDocId != null && !oldDocId.isBlank()) {
                // if 体开始
                    // 上报"清理旧文档"阶段（15%）
                    tracker.stage(trackId, "cleaning_old", 15,
                    // tracker.stage 参数换行续写
                            "删除 LightRAG 旧文档 " + oldDocId + "（避免 409 重复）");
                    // 文案参数结束
                    // 调 LightRAG 删除接口（异步受理），拿到是否受理成功
                    boolean deleted = lightRagClient.deleteDocument(oldDocId);
                    // 变量声明结束
                    // 打日志记录删除受理结果
                    log.info("[IngestService] 重抽取前置删除 docId={} 受理={}", oldDocId, deleted);
                    // 日志语句结束
                    // 受理成功才需要等待删除落库
                    if (deleted) {
                    // if 体开始
                        // LightRAG 的删除是后台异步任务：HTTP 200 只代表"已受理"。
                        // 不等它落库就去上传，409 依旧会命中。这里最多等 30s。
                        // 轮询等待 PG 里旧文档记录消失（最多 30 秒）
                        awaitDocumentGone(trackId, oldDocId, tf.getFilename(), 30);
                    // if 体结束
                    }
                    // if 语句结束
                // if 体结束
                } else {
                // else 体开始：没找到旧 doc_id
                    // 打警告日志，说明继续上传并在 409 时再兜底
                    log.warn("[IngestService] 重抽取：未能定位旧 doc_id（topic_file.doc_id 为空且 PG 无同名记录），"
                    // 日志消息换行续写
                            + "将直接尝试上传；若 LightRAG 仍返回 409 会再兜底删一次");
                    // 消息拼接结束
                // else 体结束
                }
                // if-else 语句结束
            // if 体结束
            }
            // if 语句结束
            // ===== stage 2：读盘 =====
            // 上报"读取文件"阶段（30%）
            tracker.stage(trackId, "reading", 30, "读取后端磁盘文件");
            // 阶段上报语句结束
            // F4：人工订正稿优先。
            //   markdown_path 非空 = 教师在预览弹窗里订正过内容（DocController.upload
            //   存的那份 .md）。这时**真正进抽取的是订正稿**，不是原件 —— 原件仍留在
            //   storage_path（下载原文 / 文档详情都指它），不被覆盖。
            //   走 /documents/text 入库而不是再传原件：原件是 PDF，再传一次会重新
            //   触发一次在线版面解析（费额度），而订正稿已经是结构化 Markdown，
            //   直接当正文提交即可。
            String correctedPath = tf.getMarkdownPath();
            // 是否走订正稿路径
            boolean useCorrected = correctedPath != null && !correctedPath.isBlank();
            // 从存储服务按路径读出文件全部字节（订正稿优先）
            byte[] content = fileStorageService.read(useCorrected ? correctedPath : tf.getStoragePath());
            // 变量声明结束
            // 空内容直接判失败：LightRAG 没法抽空文档
            if (content == null || content.length == 0) {
            // if 体开始
                // 上报任务失败及原因
                tracker.fail(trackId, "文件内容为空");
                // 失败上报语句结束
                // 数据库状态同步置 failed
                updateStatus(tf.getId(), "failed");
                // 状态更新语句结束
                // 提前结束流水线
                return;
            // return 语句结束
            }
            // if 语句结束
            // 订正稿路径：正文就是这份 Markdown（UTF-8），后面直接走 /documents/text
            if (useCorrected) {
            // if 体开始
                // 打日志说明走的是订正稿（运维能对上"图里那篇是订正后的"）
                log.info("[IngestService] {} 使用人工订正稿入库（原始文件仍保留在 storage_path）", tf.getFilename());
                // 日志语句结束
                // 上报阶段说明，让前端进度条能看出走的是订正稿
                tracker.stage(trackId, "reading", 30, "读取人工订正后的 Markdown");
                // 阶段上报语句结束
            // if 体结束
            }
            // ===== stage 2.6：纯文本降级载荷（只对文本类文件准备）=====
            // 为什么不能对所有文件都做这个降级？
            //   multipart 上传失败时，doUpload 会降级调 /documents/text（纯文本入口）。
            //   但 /documents/text 只能接受 UTF-8 文本——把 PDF/Word 的字节直接
            //   按 UTF-8 解码，得到的不是"文本稍差"，而是一堆替换字符与乱码，
            //   照样进图谱污染召回。实测这正是旧版的行为。
            // 所以降级载荷只对**本来就是文本**的文件准备；二进制格式
            // （pdf/docx/pptx/xlsx）上传失败就直接判失败，不降级。
            //
            // 判据分两层（缺一不可）：
            //   1) 后缀判据 —— 走 SupportedFormatsService（后缀规则唯一事实源），
            //      与上传准入白名单同源，避免两处各写一份清单导致漂移；
            //   2) 内容嗅探 —— 后缀可以骗人：把 PDF 改名成 .md 仍会被后缀判据放行，
            //      于是构造出一份乱码降级载荷。这里再嗅探一次字节内容，
            //      确认它确实是 UTF-8 文本才允许降级。
            String text = null;
            // 变量声明结束
            if (useCorrected) {
            // if 体开始
                // 订正稿本身就是 UTF-8 编码的 Markdown，直接作为正文提交。
                // 注意：这里不能用 isTextualFormat 判 —— 原件后缀可能是 .pdf，
                // 但**进抽取的内容**是订正后的 Markdown，它本来就是文本。
                text = new String(content, StandardCharsets.UTF_8);
            // if 体结束
            } else if (isTextualFormat(tf.getFilename(), content)) {
            // if 体开始
                // 文本类文件：按 UTF-8 解码，作为 text 端点的降级载荷
                text = new String(content, StandardCharsets.UTF_8);
            // if 体结束
                // 打日志说明二进制文件不走降级
                log.info("[IngestService] {} 是二进制格式（或内容与后缀不符），multipart 失败时不做文本降级（避免乱码入库）",
                // 日志参数换行
                        tf.getFilename());
            // if 体结束
            }
            // 变量声明结束

            // ===== stage 2.5：激活本主题的抽取提示词（关键步骤） =====
            // 为什么必须在"上传之前"？
            //   LightRAG 物理上只有一份生效的提示词（PROMPT_DIR/entity_type/{workspace}.yml），
            //   它在收到 /documents/upload 后会**立刻**用当前生效的提示词去抽取。
            //   所以壳要在每次上传前把"这篇文档所属主题"的归档版提示词复制过去。
            // 返回 yml 快照，稍后写进 topic_file.extract_prompt 留档（可追溯"当初用的哪版"）。
            // 快照变量先置 null（激活失败时保持 null）
            String promptSnapshot = null;
            // 变量声明结束
            // try 块：激活失败不阻断主流程
            try {
            // try 体开始
                // 把该主题归档的提示词激活成 LightRAG 当前生效 yml，并拿回快照
                promptSnapshot = promptProfileService.activateForTopic(tf.getTopicId());
            // try 体结束
            } catch (Exception pe) {
            // catch 体开始：激活异常
                // 激活失败不阻断抽取：会用上一次生效的提示词（至少能跑完）
                // 打警告日志说明沿用旧提示词
                log.warn("[IngestService] 激活主题抽取提示词失败（沿用当前生效版本）: {}", pe.getMessage());
            // catch 体结束
            }
            // try-catch 语句结束

            // 快照立刻落库：万一后面抽取失败，也能知道"当时用的是哪版提示词"
            // 把提示词快照写入 topic_file.extract_prompt
            snapshotPrompt(tf.getId(), promptSnapshot);
            // 快照落库语句结束

            // ===== stage 3：推单 LightRAG =====
            // 单 LightRAG 方案：所有文件都走 BASE_URL + workspace=topicId
            // ：lightrag 容器独立（http://lightrag:9621），取代 本地 9721 Python REST
            // workspace 就用主题 id（LightRAG 按它隔离文档）
            String workspace = tf.getTopicId();
            // 变量声明结束
            // 子主题 id 取出并清洗：null → 空串，否则 trim
            String subTopicId = tf.getSubTopicId() == null ? "" : tf.getSubTopicId().trim();
            // 变量声明结束
            // 拼出单 LightRAG 服务地址（环境变量给主机名，端口固定 9621）
            String baseUrl = LightRagClient.buildBaseUrl(System.getenv().getOrDefault("LIGHTRAG_SINGLE_HOST", "lightrag"), 9621);
            // 变量声明结束
            // 上报"推送 LightRAG"阶段（70%），文案带 workspace 和子主题信息
            tracker.stage(trackId, "uploading_to_lightrag", 70,
            // tracker.stage 参数换行续写
                    "推单 LightRAG workspace=" + workspace
                    // 文案拼接续行
                            + (subTopicId.isEmpty() ? "" : (" sub_topic=" + subTopicId)));
                    // 三目拼接结束
            // 阶段上报语句结束

            // LightRAG HTTP multipart 上传。
            // ：409 兜底 —— /documents/upload 的 409 语义是"同名 file_path 已存在"
            //   或"同内容已在 doc_status 里"。重抽取时前置删除是异步的，可能还没落库；
            //   这里在 409 时再删一次、等一会儿、重传一次，最多一次，避免死循环。
            // 执行上传（内置 409 冲突兜底重试）
            // F4：有订正稿时直接走 /documents/text（订正稿已经是结构化 Markdown，
            //     再传一次原件只会重复触发一次在线版面解析、白费额度）。
            Map<String, Object> resp = uploadWithConflictRetry(trackId, baseUrl, workspace, tf, content, text, useCorrected);
            // 变量声明结束
            // lightrag 响应只有 track_id（doc_id 是后台异步生成）
            // 通过 track_id 轮询 track_status 拿到 doc_id，用来后续给 Neo4j 节点打 topic_/sub_topic 额外 label
            // 注意：这里的变量不能叫 trackId —— 形参已经占了这个名字（那是壳自己的上传任务 id）
            // 取 LightRAG 返回的 track_id（可能为 null）
            String lrTrackId = resp == null ? null : (String) resp.getOrDefault("track_id", null);
            // 变量声明结束
            // 取 LightRAG 返回的 doc_id（同步返回时可能直接有）
            String docId = resp == null ? null : (String) resp.getOrDefault("doc_id", null);
            // 变量声明结束
            // LightRAG 侧的终态（processed / failed）；轮询拿到后才知道这篇文档到底抽成了没有
            String lrStatus = "";
            // doc_id 缺失但有 track_id 时需要轮询换取 doc_id
            if ((docId == null || docId.isBlank()) && lrTrackId != null && !lrTrackId.isBlank()) {
            // if 体开始
                // 300 次 × 2s = 10 分钟：必须等到抽取终态（processed/failed），
                // 提前拿到 docId 会让后面打 label / 统计全部落空
                // 按 track_id 轮询 LightRAG 直到拿到终态（最多 300 次）
                Map<String, Object> terminal = lightRagClient.awaitDocTerminalState(workspace, lrTrackId, 300);
                // 取 doc_id
                docId = String.valueOf(terminal.get("id"));
                // 取终态状态
                lrStatus = String.valueOf(terminal.get("status"));
            // if 体结束
            }
            // if 语句结束
            // 打日志记录抽取终态的关键信息
            log.info("[IngestService] LightRAG 抽完 docId={} lrTrackId={} workspace={} sub_topic={} status={}",
            // 日志参数换行续写
                    docId, lrTrackId, workspace, subTopicId.isEmpty() ? "<none>" : subTopicId, lrStatus);
                    // 三目显示空子主题占位符
            // 日志语句结束

            // ===== F7：抽取失败（LightRAG 侧终态是 failed）=====
            // 为什么在这里判：LightRAG 的抽取是异步的，HTTP 200 只代表"文件已入队"。
            // 真正的失败（转换 / 保真 / 解析 / 抽取 / 合并）发生在后台，壳只能从
            // track_status 的终态看到。之前壳不看终态，失败也一路走到 finishIngest
            // 把状态置成 extracted —— 用户看到"抽取成功"却查不到任何实体。
            //
            // 现在：拿到 failed 就去 LightRAG 取结构化诊断包（失败在哪一层 / 为什么 /
            // 怎么办），落一条 service_log，并把 topic_file 置 failed。
            if ("failed".equalsIgnoreCase(lrStatus)) {
            // if 体开始：抽取失败
                // 向 LightRAG 取这篇文档的失败诊断包（可能为 null：文档没进 doc_status）
                Map<String, Object> diag = lightRagClient.failureDiagnostic(baseUrl, docId);
                // 有诊断时落库（service_log → 运维日志中心可见）
                if (diag != null) {
                // if 体开始
                    // 写一条 ERROR 级抽取失败诊断（module=extract / event=parse_failed）
                    uploadDiagnosticService.recordFailure(diag, tf.getTopicId(), docId, tf.getFilename());
                // if 结束
                }
                // 组装给用户看的一句话：有诊断用诊断的中文说明，否则用兜底文案
                String failNote = diag != null
                        ? UploadDiagnosticService.friendly(diag)
                        : "LightRAG 抽取失败（未取到详细诊断，请查看运行日志）";
                // 上报任务失败
                tracker.fail(trackId, failNote);
                // 失败上报语句结束
                // 数据库状态同步置 failed
                updateStatus(tf.getId(), "failed");
                // 状态更新语句结束
                // 提前结束流水线：失败文档不该去打 label / 统计 / 写 topic_binding
                return;
            // if 体结束
            }

            // ===== stage 3.5：抽取后给节点打"主题/子主题"额外 label =====
            // LightRAG 自己只用单一 workspace（all_topics），不认识"主题/子主题"概念。
            // 壳负责切片：这篇文档产出的节点（source_id 里含 doc-<docId>）额外打上
            //   :topic_<topicId>   —— 主题大图用
            //   :sub_<subTopicId>  —— 子主题子图用（子主题为空则不打）
            // 这样前端 GraphView / TopicGraphCropService 用 label 索引就能秒切子图。
            // 拿到有效 doc_id 才能定位节点打 label
            if (docId != null && !docId.isBlank()) {
            // if 体开始
                // try 块：打 label 失败不阻断主流程
                try {
                // try 体开始
                    // 给本文档产出的 Neo4j 节点 SET topic_<id> 与 sub_<id> 额外 label
                    neo4jClient.tagDocumentToTopic(baseLabel, docId, tf.getTopicId(), subTopicId);
                // try 体结束
                } catch (Exception tagErr) {
                // catch 体开始：打 label 异常
                    // 打 label 失败不阻断主流程 —— 只是图视图切不到，可用 /retag 端点补
                    // 打警告日志，抽取结果不受影响
                    log.warn("[IngestService] 打 topic/sub_topic label 失败（不影响抽取结果）: {}", tagErr.getMessage());
                // catch 体结束
                }
                // try-catch 语句结束
            }
            // if 语句结束

            // 说明：主题映射（topic_binding）放在下面"等节点入库"之后写，
            // 因为 Neo4j 写入相对 doc_status 终态有毫秒级延迟，早写会漏对象。

            // ===== 回填抽取台账 + 状态 =====
            // 用户需求："记录每个被抽取的文档所对应的抽取提示词，在文档管理页有反馈" +
            //           "大学物理这个主题还是没显示正确的实体、关系数量"
            //
            // 计数口径：**只数这篇文档自己产出的**节点/关系，而不是整个主题的总数。
            // Neo4jClient.entitiesByDocId / relationsByDocId 用 source_id CONTAINS doc-<id>
            // 精确定位（同一实体被多篇文档共享时会各算一次，符合"这篇文档抽出多少"的语义）。
            // 实体计数先置 0（拿不到 doc_id 时保持 0）
            int entityCount = 0;
            // 变量声明结束
            // 关系计数先置 0
            int relationCount = 0;
            // 变量声明结束
            // 有 doc_id 才做统计
            if (docId != null && !docId.isBlank()) {
            // if 体开始
                // 双保险：track_status 到终态后 Neo4j 写入可能仍有毫秒级延迟，
                // 轮询等节点真正入库再统计（最多 15 次 × 2s = 30s）。
                // 实体数暂存变量
                int ent = 0;
                // 变量声明结束
                // 最多轮询 15 次，每次间隔 2 秒
                for (int i = 0; i < 15; i++) {
                // 循环体开始
                    // try 块：单次统计失败不终止轮询
                    try {
                    // try 体开始
                        // 按文档 source_id 查本文档产出的实体并计数（上限 5000）
                        ent = neo4jClient.entitiesByDocId(baseLabel, docId, 5000).size();
                    // try 体结束
                    } catch (Exception ce) {
                    // catch 体开始：查询异常
                        // 打警告日志记录第几次失败
                        log.warn("[IngestService] 统计 docId={} 实体数失败（第 {} 次）: {}", docId, i + 1, ce.getMessage());
                        // 日志语句结束
                        // 本轮计数归零，继续下一轮
                        ent = 0;
                    // catch 体结束
                    }
                    // try-catch 语句结束
                    // 查到非零即认为节点已入库，跳出轮询
                    if (ent > 0) break;
                    // 跳出判断语句结束
                    // 未入库则睡眠 2 秒再试（被中断时恢复中断标志并退出）
                    try { Thread.sleep(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    // 睡眠语句结束
                // 循环体结束
                }
                // for 循环声明结束
                // try 块：统计回填的异常兜底
                try {
                // try 体开始
                    // 保存轮询得到的实体数
                    entityCount = ent;
                    // 赋值语句结束
                    // 按文档 source_id 查本文档产出的关系并计数（上限 20000）
                    relationCount = neo4jClient.relationsByDocId(baseLabel, docId, 20000).size();
                // try 体结束
                } catch (Exception ce) {
                // catch 体开始：统计异常
                    // 打警告日志，计数保持 0
                    log.warn("[IngestService] 统计 docId={} 实体/关系数失败: {}", docId, ce.getMessage());
                // catch 体结束
                }
                // try-catch 语句结束
            }
            // if 语句结束
            // 一次性回填 doc_id/计数/时间并把状态置 extracted
            finishIngest(tf.getId(), docId, entityCount, relationCount);

            // ===== stage 3.6：写「主题 ↔ 实体/关系/chunk」映射 =====
            // 时机：等 Neo4j 节点确认入库（上面的轮询）之后再写，避免漏对象。
            // 与 3.5 的 Neo4j label 是两件事：
            //   3.5 的 label 只服务"看图切片"（前端 GraphView 按 label 读图）；
            //   3.6 的 topic_binding 服务"问答过滤"（按勾选主题裁剪召回结果）。
            if (docId != null && !docId.isBlank()) {
                // 用 try 包住：映射写失败不能让整条抽取流水线失败，属于可降级的辅助步骤
                try {
                    // bindDoc 先清该主题下这篇文档的旧映射，再按图侧结果重建
                    topicBindingService.bindDoc(tf.getTopicId(), subTopicId, docId);
                // 捕获任何映射异常，只告警不抛出，保证抽取主流程继续往下走
                } catch (Exception bindErr) {
                    // 映射失败不阻断抽取：首次问答时 ensureBindings 会自动回填
                    log.warn("[IngestService] 写 topic_binding 失败（可回填）: {}", bindErr.getMessage());
                // catch 块结束：映射失败已被吞掉，抽取主流程继续
                }
            // if (docId 非空) 结束：无 docId 时跳过映射写入，问答侧按需回填
            }
            // 回填语句结束

            // ===== invalidate Redis 图缓存 =====
            // 新文件入库后，Neo4j 实体/关系数会变 → 删掉 stats 缓存让下次重算
            // 删除该主题的图统计缓存，保证前端下次读到新数据
            graphCache.invalidateTopic(tf.getTopicId());
            // 缓存失效语句结束

            // ===== stage 4：完成 =====
            // 上报完成阶段（100%），文案带 docId/主题/子主题
            tracker.stage(trackId, "done", 100,
            // tracker.stage 参数换行续写
                    "OK docId=" + docId + " topic=" + tf.getTopicId()
                    // 文案拼接续行
                            + (subTopicId.isEmpty() ? "" : (" sub_topic=" + subTopicId)));
                    // 三目拼接结束
            // 阶段上报语句结束
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：整条流水线的异常兜底
            // 打错误日志（带完整堆栈）
            log.error("[IngestService] pipeline 异常", e);
            // 日志语句结束
            // F7：把上游拒绝（准入校验被拒等）翻译成结构化诊断包并落库。
            //     没有诊断包时（磁盘满 / DB 断等非上游问题）走下面的友好文案兜底。
            Map<String, Object> diag = uploadDiagnosticService.build(e);
            // 有诊断时用诊断的中文说明（比裸异常消息有用得多）
            String failNote = diag != null
                    ? UploadDiagnosticService.friendly(diag)
                    : friendlyLlmError(e);
            // 有诊断时落库（service_log → 运维日志中心可见）
            if (diag != null) {
                // 写一条 ERROR 级诊断日志
                uploadDiagnosticService.record(diag, tf.getTopicId(), null, tf.getFilename());
            // if 结束
            }
            // 上报任务失败（把 Key 失效/额度不足/准入拒绝翻译成可执行的提示，而不是裸 401 文本）
            tracker.fail(trackId, failNote);
            // 失败上报语句结束
            // 数据库状态同步置 failed
            updateStatus(tf.getId(), "failed");
        // catch 体结束
        }
        // try-catch 语句结束
    }
    // 方法体结束

    /**
     * 定位"这篇文件在 LightRAG 里的旧 doc_id"（重抽取前置删除用）。
     *
     * 为什么要按优先级找而不是直接信 topic_file.doc_id？
     *   LightRAG 的 doc_id 规则（lightrag/pipeline.py:995-1005）是
     *     known_source → doc-md5(规范化 file_path)
     *     否则         → doc-md5(文件内容)
     *   而壳的 topic_file.share_key 是 FileStorageService 算的
     *   sha256(content) 的前 32 位，两者**语义完全无关**。
     *   历史数据里 doc_id 还可能是 NULL（抽取失败过的行），
     *   所以必须按可靠度从高到低找：
     *
     *   ① topic_file.doc_id       —— 上一次抽取成功时回填的，最准
     *   ② PG lightrag_doc_status   —— 按 file_path（原始文件名）反查，权威一手数据
     *   ③ 本地算 doc-md5(filename) —— 与 LightRAG 的 known_source 分支一致（理论兜底）
     *
     * 注意：share_key 不再参与拼接 —— 它就是错的。
     */
    // 私有方法：按可靠度从高到低定位旧 doc_id
    private String resolveExistingDocId(TopicFile tf) {
    // 方法体开始
        // ① 台账里已经回填过的
        // 台账有 doc_id 直接用（最准）
        if (tf.getDocId() != null && !tf.getDocId().isBlank()) {
        // if 体开始
            // 返回去空格后的 doc_id
            return tf.getDocId().trim();
        // return 语句结束
        }
        // if 语句结束
        // ② 去 LightRAG 的 PG 按文件名反查
        // try 块：PG 查询异常兜底
        try {
        // try 体开始
            // 按 file_path（原始文件名）从 LightRAG 的 PG 反查 doc_id
            String byPg = lightRagPgClient.docIdByFilePath(tf.getFilename());
            // 变量声明结束
            // 查到非空即返回
            if (byPg != null && !byPg.isBlank()) {
            // if 体开始
                // 打日志记录反查成功
                log.info("[IngestService] 按 file_path={} 从 PG 反查到 docId={}", tf.getFilename(), byPg);
                // 日志语句结束
                // 返回 PG 权威 doc_id
                return byPg;
            // return 语句结束
            }
            // if 语句结束
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：PG 查询异常
            // 打警告日志，继续下一级兜底
            log.warn("[IngestService] PG 反查 docId 失败: {}", e.getMessage());
        // catch 体结束
        }
        // try-catch 语句结束
        // ③ 本地复算 doc-<md5(filename)>
        // try 块：MD5 计算异常兜底
        try {
        // try 体开始
            // 获取 MD5 摘要算法实例
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            // 变量声明结束
            // 对文件名 UTF-8 字节做 MD5 摘要（与 LightRAG known_source 分支一致）
            byte[] d = md.digest(tf.getFilename().getBytes(StandardCharsets.UTF_8));
            // 变量声明结束
            // StringBuilder 拼 "doc-" 前缀
            StringBuilder sb = new StringBuilder("doc-");
            // 变量声明结束
            // 每个字节格式化成两位十六进制追加
            for (byte b : d) sb.append(String.format("%02x", b));
            // 循环拼接语句结束
            // 生成最终复算的 doc_id
            String computed = sb.toString();
            // 变量声明结束
            // 打日志记录复算结果
            log.info("[IngestService] 本地复算 docId={} (filename={})", computed, tf.getFilename());
            // 日志语句结束
            // 返回复算的 doc_id
            return computed;
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：复算异常
            // 打警告日志
            log.warn("[IngestService] 本地复算 docId 失败: {}", e.getMessage());
        // catch 体结束
        }
        // try-catch 语句结束
        // 三级都没找到返回 null（调用方跳过前置删除）
        return null;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 等待 LightRAG 真正把文档从 doc_status 里删掉（删除是异步后台任务）。
     *
     * 判定标准：PG 里 `lightrag_doc_status.id = oldDocId` 查不到，或同名 file_path 消失。
     * 最多等 maxSeconds 秒，每 2s 探一次；超时不报错（后面 409 兜底还会再处理一次）。
     */
    // 私有方法：轮询等待 PG 中旧文档记录消失
    private void awaitDocumentGone(String trackId, String oldDocId, String filename, int maxSeconds) {
    // 方法体开始
        // 计算轮询轮数（每轮 2 秒，至少 1 轮）
        int rounds = Math.max(1, maxSeconds / 2);
        // 变量声明结束
        // 逐轮探测
        for (int i = 0; i < rounds; i++) {
        // 循环体开始
            // 睡 2 秒再查（被中断时恢复中断标志并直接返回）
            try { Thread.sleep(2000); } catch (InterruptedException ie) {
            // try 语句跨行开始
                // 恢复中断状态（不吞掉中断信号）
                Thread.currentThread().interrupt();
                // 中断恢复语句结束
                // 被中断则放弃等待
                return;
            // return 语句结束
            }
            // try-catch 语句结束
            // "是否仍存在"标志
            boolean stillThere;
            // 变量声明结束
            // try 块：PG 探测异常兜底
            try {
            // try 体开始
                // 按 doc_id 查 PG 记录的 file_path（非空说明记录还在）
                String byId = lightRagPgClient.docFilePath(oldDocId);
                // 变量声明结束
                // 按文件名反查 doc_id（非空说明同名记录还在）
                String byName = lightRagPgClient.docIdByFilePath(filename);
                // 变量声明结束
                // 两个探测任一命中都算"还没删干净"
                stillThere = (byId != null && !byId.isBlank()) || (byName != null && !byName.isBlank());
            // try 体结束
            } catch (Exception e) {
            // catch 体开始：PG 探测异常
                // PG 探不动就当它删完了，交给上传 + 409 兜底
                // 视为已删除
                stillThere = false;
            // catch 体结束
            }
            // try-catch 语句结束
            // 已删除则结束等待
            if (!stillThere) {
            // if 体开始
                // 打日志记录等待了多久
                log.info("[IngestService] 旧文档已从 LightRAG 删除 docId={}（等待 {}s）", oldDocId, (i + 1) * 2);
                // 日志语句结束
                // 上报清理阶段进度推进到 20%
                tracker.stage(trackId, "cleaning_old", 20, "旧文档已删除：" + oldDocId);
                // 阶段上报语句结束
                // 提前返回
                return;
            // return 语句结束
            }
            // if 语句结束
        // 循环体结束
        }
        // for 循环声明结束
        // 超时打警告：继续走上传，409 兜底还会再处理
        log.warn("[IngestService] 等待删除超时 docId={}，继续尝试上传（409 会再兜底一次）", oldDocId);
    // 方法体结束
    }
    // 方法声明结束

    /**
     * 上传到 LightRAG，并对 409（重复文档）做一次"再删→再传"兜底。
     *
     * 为什么需要？
     *   /documents/delete_document 是异步的；紧接着 upload 时，
     *   doc_status 里可能还残留旧记录，upload 会立刻 409。
     *   这里把 409 当成"还需要清一次"的信号，而不是直接判任务失败。
     *
     * 流程：
     *   1) 先 multipart 上传，失败（含 409）降级 /documents/text
     *   2) 若两次都失败且错误信息含 409/Conflict：重新定位旧 docId → 删 → 等 → 再传一次
     *
     * @param useCorrected true = 有 F4 人工订正稿，直接走 /documents/text（不传原件）
     */
    // 私有方法：上传 + 409 冲突兜底（最多重试一次）
    private Map<String, Object> uploadWithConflictRetry(String trackId, String baseUrl, String workspace,
    // 方法签名过长换行续写
                                                        TopicFile tf, byte[] content, String text,
                                                        boolean useCorrected) {
    // 参数列表结束，方法体开始
        // try 块：首次上传
        try {
        // try 体开始
            // 直接执行上传（multipart，失败降级 text）
            return doUpload(baseUrl, workspace, tf, content, text, useCorrected);
        // try 体结束
        } catch (Exception first) {
        // catch 体开始：首次上传异常
            // 取异常消息字符串
            String msg = String.valueOf(first.getMessage());
            // 变量声明结束
            // 判断是否 409 冲突类错误（消息含 "409" 或 "conflict"）
            boolean conflict = msg.contains("409") || msg.toLowerCase().contains("conflict");
            // 变量声明结束
            // 非冲突错误直接上抛（没有兜底意义）
            if (!conflict) throw first;
            // 上抛语句结束

            // 打警告日志说明进入兜底流程
            log.warn("[IngestService] 上传命中 409（{}），执行『删旧文档 → 等待 → 重传』兜底", msg);
            // 日志语句结束
            // 上报清理阶段（60%）
            tracker.stage(trackId, "cleaning_old", 60, "检测到重复文档，先删除旧版本再重传");
            // 阶段上报语句结束
            // 重新定位旧 doc_id
            String oldDocId = resolveExistingDocId(tf);
            // 变量声明结束
            // 找到有效 doc_id 才执行删旧 + 等待
            if (oldDocId != null && !oldDocId.isBlank()) {
            // if 体开始
                // 再次调 LightRAG 删除旧文档
                lightRagClient.deleteDocument(oldDocId);
                // 删除语句结束
                // 等待删除落库（最多 20 秒）
                awaitDocumentGone(trackId, oldDocId, tf.getFilename(), 20);
            // if 体结束
            }
            // if 语句结束
            // 上报重传阶段（70%）
            tracker.stage(trackId, "uploading_to_lightrag", 70, "重传 LightRAG workspace=" + workspace);
            // 阶段上报语句结束
            // 重试一次上传（再失败就真抛出去）
            return doUpload(baseUrl, workspace, tf, content, text, useCorrected);
        // catch 体结束
        }
        // try-catch 语句结束
    }
    // 方法体结束

    /** 单纯执行一次上传（multipart，失败降级 text），把异常往上抛给冲突判断。 */
    // 私有方法：单次上传（multipart 优先，异常时降级 text 端点）
    private Map<String, Object> doUpload(String baseUrl, String workspace, TopicFile tf,
    // 方法签名过长换行续写
                                         byte[] content, String text, boolean useCorrected) {
    // 参数列表结束，方法体开始
        // F4：有订正稿 → 直接走 /documents/text。
        //   订正稿是已经结构化好的 Markdown（标题层级 / 表格 / 公式都在），
        //   再传一次原件只会重复触发一次在线版面解析（费额度、也更容易失败）。
        if (useCorrected && text != null) {
        // if 体开始
            // 调 LightRagClient 的纯文本上传并阻塞等待结果
            return lightRagClient.uploadText(baseUrl, workspace, tf.getFilename(), text).block();
        // if 体结束
        }
        // try 块：multipart 上传
        try {
        // try 体开始
            // 调 LightRagClient 的 multipart 上传并阻塞等待结果
            return lightRagClient.uploadFile(baseUrl, workspace, tf.getFilename(), content).block();
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：multipart 失败
            // 取异常消息字符串
            String msg = String.valueOf(e.getMessage());
            // 变量声明结束
            // 409 不要降级成 text：text 端点对同内容同样 409，会掩盖真实冲突
            // 冲突错误直接上抛交由兜底流程处理
            if (msg.contains("409") || msg.toLowerCase().contains("conflict")) throw e;
            // 上抛语句结束
            // 4xx 的其它"明确拒绝"也不降级：上游已经做出了裁决（格式不支持 /
            // 准入校验未通过 / 文件过大），再降级成 text 上传等于绕过这道闸门，
            // 把一份乱码当正文写进图谱——比明确失败糟得多。
            // 这些异常带着上游的中文 detail，上抛后诊断层才能给出"为什么 + 怎么改"。
            if (isExplicitRejection(e)) throw e;
            // 二进制格式没有可用的文本降级载荷：直接上抛，让这篇文档判失败。
            // 降级上传一份乱码进图谱，比明确失败糟得多——它会污染召回，
            // 而且从图谱上看不出问题来源。
            if (text == null) {
            // if 体开始
                // 打错误日志说明为什么不降级
                log.error("[IngestService] uploadFile 失败且该格式无文本降级路径，直接判失败: {}", msg);
                // 日志语句结束
                // 上抛原异常，交由上层标记 failed 并写入失败原因
                throw e;
            // if 体结束
            }
            // 非冲突错误打警告日志
            log.warn("[IngestService] uploadFile 失败 fallback text: {}", msg);
            // 日志语句结束
            // 降级为 /documents/text 纯文本上传（仅文本类格式走到这里）
            return lightRagClient.uploadText(baseUrl, workspace, tf.getFilename(), text).block();
        // catch 体结束
        }
        // try-catch 语句结束
    }
    // 方法体结束

    /**
     * isExplicitRejection —— 这个异常是不是"上游明确拒绝"（4xx）。
     *
     * <p>用于判断能不能走"降级成纯文本上传"这条路：
     * 4xx 是上游对这份文件的明确裁决（不支持 / 校验未通过 / 太大），
     * 降级会绕过它的准入闸门；5xx 与网络故障才是"换个方式再试"的情形。
     */
    // 私有静态方法：是否 4xx 明确拒绝
    private static boolean isExplicitRejection(Exception e) {
        // 沿 cause 链找上游异常（包装层可能把它埋了一层）
        Throwable t = e;
        // 层数上限，防止异常链成环
        int guard = 0;
        // 逐层解包
        while (t != null && guard++ < 6) {
            // 找到上游拒绝异常就按状态码判断
            if (t instanceof com.lightrag.easygraph.client.LightRagUpstreamException) {
                // 状态码在 400~499 之间 = 明确拒绝
                int code = ((com.lightrag.easygraph.client.LightRagUpstreamException) t).getStatusCode();
                return code >= 400 && code < 500;
            // if 结束
            }
            // 继续往下一层找
            t = t.getCause();
        // while 结束
        }
        // 没找到上游异常：不是明确拒绝（老异常类型，保留原有降级行为）
        return false;
    // 方法体结束
    }

    /**
     * 判断这个文件能不能按纯文本降级到 {@code /documents/text}。
     *
     * <p>两层判据，缺一不可：
     * <ol>
     *   <li><b>后缀判据</b>：委托 {@link SupportedFormatsService#isTextualFormat(String)}。
     *       那里是后缀规则的唯一事实源（与上传准入白名单同源），
     *       本类不再另写一份 {@code endsWith} 清单——两处各写一份必然漂移。</li>
     *   <li><b>内容嗅探</b>：委托 {@link SupportedFormatsService#looksTextualContent(byte[])}。
     *       后缀可以骗人：把 PDF 改名成 {@code .md} 仍会被后缀判据放行，
     *       于是就会构造出一份乱码降级载荷塞进图谱。嗅探确认字节确实是
     *       UTF-8 文本后才允许降级。</li>
     * </ol>
     *
     * <p>两层都通过才返回 true：任一层不通过都按二进制处理（宁可不降级，
     * 也不把乱码写进图谱）。
     *
     * @param filename 文件名（可含路径）
     * @param content  文件字节（用于内容嗅探）
     * @return true 表示可以按纯文本降级
     */
    // 实例方法：需要访问 supportedFormatsService（后缀事实源 + 嗅探实现）
    private boolean isTextualFormat(String filename, byte[] content) {
    // 方法体开始
        // 第一层：后缀判据（后缀规则来自唯一事实源）
        if (!supportedFormatsService.isTextualFormat(filename)) {
        // if 体开始
            // 后缀就不是文本类，直接判否
            return false;
        // if 体结束
        }
        // 第二层：内容嗅探（确认字节确实是文本，防止"改后缀的二进制"混进来）
        return supportedFormatsService.looksTextualContent(content);
    // 方法体结束
    }

    /**
     * 把抽取链路的异常翻译成"能直接照做"的失败原因。
     *
     * 为什么要翻译：抽取时 LightRAG 会经 llm-service 调厂商，Key 失效/欠费时
     * 它只回 401/429 或 500 带英文文本。直接落库会让文档管理页显示一串英文，
     * 管理员不知道要改哪个环境变量。
     *
     * @param e 抽取任意环节抛出的异常
     * @return 面向运维的中文原因
     */
    private static String friendlyLlmError(Exception e) {
        // 沿 cause 链拼文本：SDK 常把真实原因包在 cause 里
        StringBuilder sb = new StringBuilder();
        // 从最外层异常开始，逐层往内看真正的原因
        Throwable t = e;
        // 计数器：最多往下挖 6 层，防止异常链成环导致死循环
        int guard = 0;
        // 只要还有 cause 且没超过层数上限就继续
        while (t != null && guard++ < 6) {
            // 本层有消息就拼进缓冲；为空则跳过，避免拼出一串空格
            if (t.getMessage() != null) sb.append(' ').append(t.getMessage());
            // 移到下一层 cause，继续挖
            t = t.getCause();
        // while (沿异常链上溯) 结束：6 层上限或 cause 为 null 时退出
        }
        // 统一转小写，后面做大小写无关的关键字匹配
        String text = sb.toString().toLowerCase();

        // Key 无效 / 过期 / 被禁用
        if (text.contains("401") || text.contains("403")
                // 各厂商认证失败的英文文案，命中任意一个都算密钥问题
                || text.contains("invalid api key") || text.contains("unauthorized")
                // authentication 覆盖 "authentication failed" 这类句式
                || text.contains("authentication")) {
            // 直接告诉运维改哪两个环境变量、改完要重启谁，避免只回一串英文
            return "AI 密钥无效或已过期：请管理员更新 .env 的 LLM_BINDING_API_KEY / "
                    // 续行：把 embedding 的 Key 与重启步骤一起说清
                    + "EMBEDDING_BINDING_API_KEY，重启 llm-service 后重新抽取";
        // if (认证类关键字) 结束：已返回运维可执行的修复步骤
        }
        // 余额不足 / 配额耗尽 / 限流
        if (text.contains("429") || text.contains("insufficient")
                // quota / balance 覆盖各家"余额不足"的英文文案
                || text.contains("quota") || text.contains("balance")
                // rate limit 是标准限流措辞
                || text.contains("rate limit")) {
            // 提示检查账户余额与限流配置，这类问题通常充值或稍后重试即可
            return "AI 服务额度不足或触发限流：请检查厂商账户余额与限流配置后重试";
        // if (额度/限流类关键字) 结束：已返回用户可理解的重试建议
        }
        // 其它：保留原始异常信息，方便日志排查
        return e.getClass().getSimpleName() + ": " + e.getMessage();
    // friendlyError 方法结束：四种分支都已有返回值
    }

    /**
     * 更新 topic_file 的 status + updated_at（minimal update）。
     */
    // 私有方法：最小化更新 topic_file 状态
    private void updateStatus(String fileId, String status) {
    // 方法体开始
        // try 块：DB 更新异常兜底
        try {
        // try 体开始
            // 新建仅含更新字段的实体（避免覆盖其它列）
            TopicFile upd = new TopicFile();
            // 变量声明结束
            // 设置主键定位行
            upd.setId(fileId);
            // 赋值语句结束
            // 设置目标状态
            upd.setStatus(status);
            // 赋值语句结束
            // 设置更新时间为当前 UTC 时间
            upd.setUpdatedAt(Instant.now());
            // 赋值语句结束
            // 执行按主键更新（只更新非空字段）
            topicFileMapper.updateById(upd);
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：更新失败
            // 打警告日志（不影响主流程）
            log.warn("[IngestService] 更新 topic_file 状态失败 fileId={}", fileId, e);
        // catch 体结束
        }
        // try-catch 语句结束
    }
    // 方法体结束

    /**
     * 把"抽取那一刻的提示词"写进 topic_file.extract_prompt（快照留档）。
     *
     * 为什么用快照而不是"关联到 topic 当前提示词"？
     *   主题的提示词会被用户随时修改。若只存引用，事后就永远看不到"这篇文档当初
     *   用哪版抽的"，也就无法解释"为什么两篇文档抽出来的实体类型不一样"。
     *   存全文虽然占空间（一篇几 KB），但换来的是完整的可追溯性。
     *
     * @param fileId  topic_file.id
     * @param yml     提示词全文；null 表示"当时用的是 LightRAG 内置默认提示词"
     */
    // 私有方法：写提示词快照留档
    private void snapshotPrompt(String fileId, String yml) {
    // 方法体开始
        // 没有 fileId 无法落库，直接返回
        if (fileId == null) return;
        // 防御语句结束
        // try 块：DB 更新异常兜底
        try {
        // try 体开始
            // 新建仅含更新字段的实体
            TopicFile upd = new TopicFile();
            // 变量声明结束
            // 设置主键定位行
            upd.setId(fileId);
            // 赋值语句结束
            // 没激活成功时写一句占位说明，前端据此展示"使用 LightRAG 默认提示词"
            // 快照为空时写占位文案，否则写 yml 全文
            upd.setExtractPrompt(yml == null || yml.isBlank()
            // setExtractPrompt 参数换行续写
                    ? "（未设置主题级提示词，使用 LightRAG 内置默认提示词）"
                    // 三目真分支文案
                    : yml);
                    // 三目假分支为快照原文
            // 赋值语句结束
            // 更新时间为当前 UTC 时间
            upd.setUpdatedAt(Instant.now());
            // 赋值语句结束
            // 执行按主键更新
            topicFileMapper.updateById(upd);
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：写快照失败
            // 打警告日志（不影响主流程）
            log.warn("[IngestService] 写提示词快照失败 fileId={}", fileId, e);
        // catch 体结束
        }
        // try-catch 语句结束
    }
    // 方法体结束

    /**
     * 抽取成功：一次性回填 doc_id / 实体数 / 关系数 / 完成时间，并把状态置 extracted。
     *
     * 为什么合成一个方法而不是调多次 updateStatus？
     *   减少 UPDATE 次数（每篇文档只写一次），也避免"状态变成 extracted 了但计数还是空"
     *   这种中间态被前端读到。
     */
    // 私有方法：抽取成功后一次性回填台账
    private void finishIngest(String fileId, String docId, int entityCount, int relationCount) {
    // 方法体开始
        // try 块：DB 更新异常兜底
        try {
        // try 体开始
            // 新建仅含更新字段的实体
            TopicFile upd = new TopicFile();
            // 变量声明结束
            // 设置主键定位行
            upd.setId(fileId);
            // 赋值语句结束
            // 状态置为 extracted（抽取完成）
            upd.setStatus("extracted");
            // 赋值语句结束
            // 回填 LightRAG 的 doc_id
            upd.setDocId(docId);
            // 赋值语句结束
            // 回填实体数量
            upd.setEntityCount(entityCount);
            // 赋值语句结束
            // 回填关系数量
            upd.setRelationCount(relationCount);
            // 赋值语句结束
            // 记录抽取完成时间
            upd.setExtractedAt(Instant.now());
            // 赋值语句结束
            // 记录行更新时间
            upd.setUpdatedAt(Instant.now());
            // 赋值语句结束
            // 执行按主键更新
            topicFileMapper.updateById(upd);
            // 新块已落 PG：异步通知 llm-service 重建 BM25 倒排索引（失败只告警）
            llmServiceClient.reindexBm25Async();
        // try 体结束
        } catch (Exception e) {
        // catch 体开始：回填失败
            // 打警告日志（不影响抽取结果本身）
            log.warn("[IngestService] 回填抽取台账失败 fileId={}", fileId, e);
        // catch 体结束
        }
        // try-catch 语句结束
    }
    // 方法体结束
// 类体结束的花括号
}
