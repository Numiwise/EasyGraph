// 包声明：pipeline 包负责"抽取管线"的编排、执行与消费
package com.lightrag.easygraph.pipeline;

/*
 * ============================================================================
 * ExtractPipeline —— 抽取管线编排器
 * ============================================================================
 *
 * 一句话：套住 LightRAG 的抽取流程，壳在前后加自己的步骤，并全程上报进度。
 *
 * 与 IngestService 的分工：
 *   ExtractPipeline —— 决定"按什么顺序做、每步叫什么、进度多少"，
 *                      并在每步前后调PipelineRunService.stage() 上报。
 *   IngestService   —— 负责"具体怎么做"（读文件、调 LightRAG、打label、写台账）。
 *   两者的阶段名共用PipelineStage 枚举，前端和日志都按它渲染，不会写歪。
 *
 * 壳在 LightRAG 之外额外做的四件事（这是"壳套住 LightRAG 管线"的具体含义）：
 *   1. ACTIVATING_PROMPT —— 切换到该主题的抽取提示词
 *      （LightRAG 只有一份生效提示词，收到上传请求后立刻用它抽取，所以必须先切）
 *   2. TAGGING            —— 给产出节点打 topic_/sub_ 标签
 *      （LightRAG 不认识"主题"这个概念，主题隔离是壳加的）
 *   3. INDEXING           —— 写 Elasticsearch，供文档管理页关键词检索
 *   4. 全程进度上报        —— LightRAG 内部进度前端看不到，壳补上
 *
 * 为什么上传不再直接 @Async跑，而是入队？
 *   一次上传一个后台线程，多个文件同时传就并发调 LightRAG，
 *   抽取很吃 LLM 额度，并发会互相拖慢甚至触发限流。
 *   队列把并发压成串行，代价是等待，但结果稳定可控；
 *   也让"同时上传 5 个文档"这种场景有明确的排队顺序和进度可见。
 *
 * ============================================================================
 */

// Neo4jClient —— 图库客户端，按 docId 取出实体名与类型给 ES 当 tags
import com.lightrag.easygraph.client.Neo4jClient;
// Topic —— 主题实体，用来给 ES 补一个可读的 topic_title
import com.lightrag.easygraph.domain.Topic;
// TopicFile —— 文件台账实体，承载 filename / status / docId / storagePath 等关键字段
import com.lightrag.easygraph.domain.TopicFile;
// TopicFileMapper —— topic_file 表的 MyBatis-Plus Mapper，用来查记录与回查最新状态
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// TopicMapper —— topic 表的 Mapper，按 topicId 取主题标题
import com.lightrag.easygraph.repository.mapper.TopicMapper;
// DocIndexService —— Elasticsearch 索引服务，负责把文档写进检索索引
import com.lightrag.easygraph.search.DocIndexService;
// IngestService —— 具体执行者：读文件、调 LightRAG、打标签、写台账
import com.lightrag.easygraph.service.ingest.IngestService;
// IngestTracker —— 内存进度账本，抽取失败时读它写的可读诊断文案
import com.lightrag.easygraph.service.ingest.IngestTracker;
// FileStorageService —— 对象存储（MinIO）读写，用来取原文开头做摘要
import com.lightrag.easygraph.storage.FileStorageService;

// Logger —— SLF4J 日志门面
import org.slf4j.Logger;
// LoggerFactory —— 按类名创建 Logger
import org.slf4j.LoggerFactory;
// Value —— 从配置注入字段值（主 label 等）
import org.springframework.beans.factory.annotation.Value;
// Component —— 标记 Spring 组件，注册为单例 Bean
import org.springframework.stereotype.Component;

// StandardCharsets —— 提供 UTF_8 常量，读原文摘要时按它解码
import java.nio.charset.StandardCharsets;
// ArrayList —— tags 列表的初始实现（空列表起步）
import java.util.ArrayList;
// List —— tags 集合类型
import java.util.List;
// Map —— 进度账本快照的承载类型
import java.util.Map;

/**
 * 抽取管线。
 */
@Component
// 编排者本体：只安排顺序和进度，真正的抽取动作全部委托给 IngestService
public class ExtractPipeline {

    // 日志句柄：完成/失败都要留痕，方便按 runId 反查整条链路
    private static final Logger log = LoggerFactory.getLogger(ExtractPipeline.class);

    /**
     * 写 ES 的 tags 上限。
     * 一篇文档可能抽出几百个实体，全塞进 ES 单文档没意义（检索只要头部高频词），
     * 而且会让 _source 体积失控。取前 40 个：实体名 + 实体类型交替填充。
     */
    private static final int ES_TAG_LIMIT = 40;

    /**
     * 写 ES 的正文摘要长度（字符）。
     * 只用于兜底匹配，真正定位文档靠 filename / tags；DocIndexService 还会再截一次 8000。
     */
    private static final int ES_BODY_CHARS = 4000;

    // 真正干活的 service：读文件、调 LightRAG、打标签、写台账都在它里面
    private final IngestService ingestService;
    // topic_file 表 mapper：执行前查文件记录，执行后回查 status 判断成败
    private final TopicFileMapper topicFileMapper;
    // topic 表 mapper：写 ES 时补上人可读的主题标题
    private final TopicMapper topicMapper;
    // ES 索引服务：把文档写进检索索引，文档管理页才能搜到它
    private final DocIndexService docIndexService;
    // 进度上报服务：每推进一步写一行 pipeline_run，供前端轮询
    private final PipelineRunService runService;
    // Neo4j 客户端：按 docId 取实体标签，供 ES 的 tags 字段使用
    private final Neo4jClient neo4jClient;
    // 对象存储：读原文开头当 ES 的正文摘要
    private final FileStorageService fileStorageService;
    // 内存进度账本：抽取失败时读它的 note（那里写的是可读的诊断文案），
    //   让 pipeline_run 的 error 字段也能给出"为什么失败 + 怎么改"，
    //   而不是只有一句"抽取未成功（status=failed）"。
    private final IngestTracker ingestTracker;

    /** LightRAG 写 Neo4j 用的主 label，与 IngestService 保持同一个配置键。 */
    @Value("${lightrag.base-label:all_topics}")
    // 主 label 的值：Neo4j 里靠它区分环境/租户，没配就用 all_topics
    private String baseLabel;

    // 构造器注入：8 个依赖全是单例，编排器本身不持有任何请求级状态
    public ExtractPipeline(IngestService ingestService,
                           // 具体执行者：负责读文件、调 LightRAG、打标签、写台账
                           TopicFileMapper topicFileMapper,
                           // 文件台账：查文件记录与最新 status
                           TopicMapper topicMapper,
                           // 主题表：补 ES 里的 topic_title
                           DocIndexService docIndexService,
                           // ES 索引：让文档管理页能搜到
                           PipelineRunService runService,
                           // 进度上报：驱动前端进度条
                           Neo4jClient neo4jClient,
                           // 图库：按 docId 取实体标签
                           FileStorageService fileStorageService,
                           // 进度账本：抽取失败时读它的失败原因（可读诊断文案）
                           IngestTracker ingestTracker) {
        // 全部赋给 final 字段，执行期间只读，天然线程安全
        this.ingestService = ingestService;
        // 文件台账 mapper 引用
        this.topicFileMapper = topicFileMapper;
        // 主题 mapper 引用
        this.topicMapper = topicMapper;
        // ES 索引服务引用
        this.docIndexService = docIndexService;
        // 进度服务引用
        this.runService = runService;
        // Neo4j 客户端引用
        this.neo4jClient = neo4jClient;
        // 对象存储引用
        this.fileStorageService = fileStorageService;
        // 进度账本引用
        this.ingestTracker = ingestTracker;
    // 构造器结束：8 个依赖都成了 final 字段，execute 期间无需加锁
    }

    /**
     * 执行一次抽取（同步，由队列 worker 调用）。
     *
     * @param runId          pipeline_run.id（进度上报到这一行）
     * @param topicFileId    topic_file.id
     * @param trackId        ingest_track.id（老进度条保持可用，前端两处都能看）
     * @param deleteOldFirst true = 重抽取（先删 LightRAG 旧文档）
     */
    public void execute(String runId, String topicFileId, String trackId, boolean deleteOldFirst) {
        // 先查文件记录：查不到说明 id 无效或记录已被删，直接把管线标失败收工
        TopicFile tf = topicFileMapper.selectById(topicFileId);
        // 没有文件记录就没有原文可抽，判失败并写明原因
        if (tf == null) {
            // 写失败状态，前端不会一直转圈等一个不可能完成的任务
            runService.fail(runId, "topic_file 不存在: " + topicFileId);
            // 结束本次执行
            return;
        // if 结束：文件记录存在时才进入下面的抽取主流程
        }
        // 从这里开始任何异常都要落到 pipeline_run，否则前端会永远停在 running
        try {
            // 上报第一个阶段：前端进度条从这里开始动，消息带上文件名方便对号
            runService.stage(runId, PipelineStage.UPLOADING, "开始处理 " + tf.getFilename());

            // 同步跑完（队列已保证串行，不需要 @Async）
            // 分支依据入队时记录的 mode：重抽取要先清旧图数据，否则新旧实体会混在一起
            if (deleteOldFirst) {
                // 重抽取：先把 LightRAG 里的旧文档删掉，再从头跑一遍抽取
                ingestService.reextractInline(trackId, tf);
            // 其余情况（含历史记录 mode 为空）一律按首次抽取处理
            } else {
                // 首次抽取：直接跑完整流程（读文件 → 调 LightRAG → 打标签 → 写台账）
                ingestService.runInline(trackId, tf);
            // if/else 结束：两种模式都已同步跑完，下面统一回查结果
            }

            // 回到这里说明抽取链路已结束；判断结果决定走成功还是失败分支
            TopicFile after = topicFileMapper.selectById(topicFileId);
            // 重新查一次拿到最新状态：IngestService 抽完会把 status 写成 extracted，只认这个值算成功
            boolean ok = after != null && "extracted".equals(after.getStatus());
            // 状态不是 extracted 就判失败并把真实状态回写到管线记录，方便前端排查
            if (!ok) {
                // 失败原因：优先用进度账本里那条"可读诊断文案"（IngestService 写的
                //   "为什么失败 + 怎么改"），读不到才退回状态值。
                //   前端轮询的是 pipeline_run，诊断文案必须落到这里用户才看得到。
                runService.fail(runId, failureReason(trackId, after));
                // 失败分支到此结束，不再往下建索引
                return;
            // if 结束：状态为 extracted 才算成功，继续走索引与收尾阶段
            }

            // 壳的收尾：建 ES 索引，让文档管理页能搜到这篇文档。
            // 这里必须填实 tags / body —— DocSearchService 的 multi_match 查的是
            // filename^3 / tags^2 / body，写空就等于索引里只有文件名可搜。
            runService.stage(runId, PipelineStage.INDEXING, "写入检索索引");
            // 真正执行 ES 写入（失败只 warn，不影响抽取结果）
            indexToSearchEngine(after);

            // 上报结束阶段：把实体/关系数量带进消息，前端进度条收尾时能展示成果
            runService.stage(runId, PipelineStage.DONE,
                    // 数量为 null（抽取没产出）时按 0 显示，避免出现 "实体 null"
                    "实体 " + nvl(after.getEntityCount()) + " / 关系 " + nvl(after.getRelationCount()));
            // 把管线记录置为成功终态（写 finished_at、stages_json 落盘）
            runService.finish(runId);
            // 打一条完成日志，方便按 runId 反查整条链路的耗时和产出
            log.info("[ExtractPipeline] 完成 runId={} fileId={} 实体={} 关系={}",
                    // 原样打数量（可能为 null），便于发现抽取产出异常
                    runId, topicFileId, after.getEntityCount(), after.getRelationCount());
        // 抽取过程中任何异常都在这里收口，统一判管线失败
        } catch (Exception e) {
            // 先记完整堆栈，排查时能看到是哪一步炸的
            log.error("[ExtractPipeline] 执行失败 runId={}", runId, e);
            // 再把"异常类名+消息"写进管线记录，前端能看到可读的失败原因，不向外抛
            runService.fail(runId, e.getClass().getSimpleName() + ": " + e.getMessage());
        // catch 结束：异常已落成 failed 记录，不再向上抛给 worker
        }
    // 方法结束：成功走 finish，失败走 fail，管线状态一定有终态
    }

    /**
     * failureReason —— 组装抽取失败的原因文案。
     *
     * <p>为什么要绕一圈进度账本？
     *   IngestService 在失败时会把可读诊断（"文件已加密，请去掉打开密码后重新导出"）
     *   写进 ingest_track.note；而前端轮询的是 pipeline_run。
     *   不把这条文案搬到 pipeline_run.error，用户在进度条上看到的就只剩
     *   "抽取未成功（status=failed）"，等于白翻译了。
     *
     * @param trackId 老进度条 id（能定位到那条 note）
     * @param after   回查到的文件记录（读不到就退回报状态值）
     * @return 失败原因文案
     */
    // 私有方法：拼失败原因
    private String failureReason(String trackId, TopicFile after) {
        // try 包住读账本：账本读不到不该让失败分支再抛一次
        try {
            // 读进度账本快照
            Map<String, Object> snap = ingestTracker.get(trackId);
            // note 字段是失败时写入的可读诊断文案
            Object note = snap == null ? null : snap.get("note");
            // note 非空且不像默认文案时才用（stage='failed' 时 note 就是失败原因）
            if (note != null && !String.valueOf(note).isBlank()) {
                // 返回这条可读诊断
                return String.valueOf(note);
            // if 结束
            }
        // catch 分支：账本读失败时退回报状态值
        } catch (Exception ignored) { }
        // 兜底：只有状态值，没有更细的原因
        return "抽取未成功（status="
                // 记录已被删时状态无从取起，用 null 兜住避免空指针
                + (after == null ? "null" : after.getStatus()) + "）";
    // failureReason 方法结束
    }

    /**
     * 把文档写进 Elasticsearch（topic_title / tags / body 全部填实）。
     *
     * 三个字段分别从哪来：
     *   topic_title —— topic 表 title（让搜索结果对人可读）
     *   tags        —— Neo4j 里这篇文档的实体名 + 实体类型（检索权重 tags^2）
     *   body        —— 对象存储里原文的开头（兜底匹配；二进制文件解码失败就给 null）
     *
     * 为什么这里自己取而不是让 IngestService 返回？
     *   IngestService 的职责是"抽取"，ES 是壳的检索设施。
     *   索引失败不该影响抽取结果，所以放在这里单独 try 住，失败只 warn。
     */
    private void indexToSearchEngine(TopicFile tf) {
        // 整段单独 try：索引只是检索加分项，失败绝不能把已成功的抽取拖成 failed
        try {
            // 主题标题先置 null：拿不到也不会报错，ES 那边 topic_title 就是个可选可读字段
            String topicTitle = null;
            // 文件有关联主题才去查标题（手动上传的散文件可能没主题）
            if (tf.getTopicId() != null) {
                // 用 topicId 查主题表，拿人可读的标题供搜索结果展示
                Topic topic = topicMapper.selectById(tf.getTopicId());
                // 主题被删了就退回 null，不让索引环节因此失败
                topicTitle = topic == null ? null : topic.getTitle();
            // if 结束：无关联主题时 topicTitle 保持 null，ES 里该字段留空
            }

            // tags 从 Neo4j 里取：默认空列表，取不到就是没有标签，不影响写入
            List<String> tags = new ArrayList<>();
            // 只有抽取产出了 docId（LightRAG 文档标识）才谈得上去 Neo4j 找它的实体标签
            if (tf.getDocId() != null && !tf.getDocId().isBlank()) {
                // 走 Cypher 取该文档下实体名+类型，最多 5000 条候选、最终写 ES 只留前 40（ES_TAG_LIMIT）
                tags = neo4jClient.entityTagsByDocId(
                        // baseLabel 没配就用默认 all_topics，和 IngestService 写库时保持一致
                        baseLabel == null || baseLabel.isBlank() ? "all_topics" : baseLabel,
                        // 只取这篇文档（docId）挂的实体；5000 是候选上限，40 是最终写入上限
                        tf.getDocId(), 5000, ES_TAG_LIMIT);
            // if 结束：docId 为空时 tags 保持空列表，索引里就没有 tags 可搜
            }

            // 交给 DocIndexService 建索引：正文摘要用 readBodyPrefix 现读现截，避免这里再持有大对象
            docIndexService.indexDocument(tf, topicTitle, tags, readBodyPrefix(tf));
            // 索引成功打一条 info，记录这次写了多少 tags、关联哪个 docId，方便核对检索效果
            log.info("[ExtractPipeline] 索引完成 fileId={} tags={} docId={}",
                    // tags 数量与 docId：任一为空都说明抽取产出不完整
                    tf.getId(), tags.size(), tf.getDocId());
        // 检索是加分项，绝不能因为 ES 挂了就让整条抽取判失败
        } catch (Exception e) {
            // 只 warn 带原因：索引失败可以事后重建，抽取结果已经落库
            log.warn("[ExtractPipeline] 写 Elasticsearch 失败 fileId={}: {}", tf.getId(), e.getMessage());
        // catch 结束：索引失败只留痕迹，抽取结果已经落库
        }
    // 方法结束：无论索引成败，execute 都会继续往下走收尾阶段
    }

    /**
     * 读原文开头做正文摘要。
     *
     * 只取前 ES_BODY_CHARS 个字符：二进制（pdf/docx）按 UTF-8 硬解会出乱码，
     * 但 ES 只拿它做兜底匹配，乱码不影响 filename/tags 的命中；
     * 真要全文检索应该由后续的 chunk 级索引负责，不在这一步。
     */
    private String readBodyPrefix(TopicFile tf) {
        // 对象存储路径为空就别读了，直接返回 null（ES 那边 body 字段可空）
        if (tf.getStoragePath() == null || tf.getStoragePath().isBlank()) return null;
        // 读文件可能因路径不存在/存储不可用失败，失败按"没有摘要"处理
        try {
            // 从对象存储（MinIO）把文件原始字节读回来
            byte[] content = fileStorageService.read(tf.getStoragePath());
            // 文件是空的（0 字节）也没必要建摘要，返回 null
            if (content == null || content.length == 0) return null;
            // 按 UTF-8 解码成字符串（二进制文件会出乱码，但只做兜底匹配，可接受）
            String text = new String(content, StandardCharsets.UTF_8);
            // 只截前 ES_BODY_CHARS 个字符，避免把整篇正文塞进 ES 让 _source 膨胀
            return text.length() <= ES_BODY_CHARS ? text : text.substring(0, ES_BODY_CHARS);
        // 读取失败（路径不存在 / 存储不可用）在这里收口
        } catch (Exception e) {
            // 只记 debug 并返回 null，不能连累抽取主流程
            log.debug("[ExtractPipeline] 读原文失败 fileId={}: {}", tf.getId(), e.getMessage());
            // 没有摘要时 ES 的 body 为空，只影响兜底匹配，不影响索引本身
            return null;
        // catch 结束：读原文失败已降级为"没有摘要"
        }
    // 方法结束：返回正文前 N 个字符，或 null 表示没有摘要
    }

    /** Integer 转基本类型，null 当 0（日志里展示实体/关系数量用）。 */
    // 空值折算工具：包装类型可能为 null，直接拆箱会空指针
    private int nvl(Integer v) {
        // null 一律按 0 计数，保证进度文案总是可读的数字
        return v == null ? 0 : v;
    // 方法结束：null 安全地折算成 int，进度文案不会出现空值
    }
// 类结束：抽取管线的阶段推进、结果判定、ES 收尾到此收束
}
