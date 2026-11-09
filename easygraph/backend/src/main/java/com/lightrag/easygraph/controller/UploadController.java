// 声明当前类所在的包路径
package com.lightrag.easygraph.controller;

/**
 * ============================================================================
 * UploadController —— 文件上传与抽取进度查询
 * ============================================================================
 *
 * 【业务域】"上传抽取"流程的入口：用户在主题详情页（TopicView）选择文件上传，
 * 后端把文件落盘、记录台账、并把抽取任务塞进 RabbitMQ 队列，交给后台 worker
 * 串行地调用 LightRAG 做知识图谱抽取。
 *
 * 【路由】本类没有类级 @RequestMapping 前缀，每个方法直接写完整路径
 * （/api/upload、/api/ingest/{trackId}、/api/files/{topicId}）。
 * 两种写法效果一样：类级前缀 + 方法级相对路径，或方法级直接写全路径。
 *
 * 【端点】共 3 个：
 *   - POST /api/upload          多文件上传并入队抽取
 *   - GET  /api/ingest/{trackId} 轮询单文件抽取进度（老进度条）
 *   - GET  /api/files/{topicId}  列出某主题下的全部文件
 *
 * 【前端调用方】主题详情页的上传 tab（el-upload 组件 + 进度轮询）。
 *
 * 【出错后果】上传失败 → 用户重传；入队失败（队列满 / 表不可用）→ 前端
 * 收到 5xx，文件已落盘但不会被抽取，需走"重抽取"修复。
 * ============================================================================
 */

// 导入 IngestService 抽取服务类
import com.lightrag.easygraph.service.ingest.IngestService;
// 导入 IngestTracker 抽取进度跟踪器类
import com.lightrag.easygraph.service.ingest.IngestTracker;
// 导入 FileStorageService 文件存储服务类
import com.lightrag.easygraph.storage.FileStorageService;
// 导入 TopicFile 领域模型类
import com.lightrag.easygraph.domain.TopicFile;
// 导入 TopicFileMapper 数据访问层接口
import com.lightrag.easygraph.repository.mapper.TopicFileMapper;
// 导入 LightRagOccupancyService 占用锁服务类
import com.lightrag.easygraph.client.LightRagOccupancyService;

// 导入 SLF4J Logger 接口
import org.slf4j.Logger;
// 导入 SLF4J LoggerFactory 工厂类
import org.slf4j.LoggerFactory;
// 导入 Spring ResponseEntity 响应包装类
import org.springframework.http.ResponseEntity;
// 导入 Spring Web 注解（包含 @RequestMapping、@GetMapping、@PostMapping 等）
import org.springframework.web.bind.annotation.*;
// 导入 Spring MultipartFile 多文件上传类
import org.springframework.web.multipart.MultipartFile;

// 导入 ArrayList 类
import java.util.ArrayList;
// 导入 LinkedHashMap 类
import java.util.LinkedHashMap;
// 导入 List 接口
import java.util.List;
// 导入 Map 接口
import java.util.Map;
// 导入 RabbitPipelineClient RabbitMQ 队列客户端类
import com.lightrag.easygraph.client.RabbitPipelineClient;
// 导入 PipelineRunService 管线运行服务类
import com.lightrag.easygraph.pipeline.PipelineRunService;

// 标记该类为 Spring REST 控制器，自动注册到 IOC 容器并启用 JSON 序列化
@RestController
// 定义上传控制器类
public class UploadController {

// 声明日志记录器，用于输出日志信息
    private static final Logger log = LoggerFactory.getLogger(UploadController.class);

    // 依赖全部通过构造器注入（Spring 会从容器里找 bean 按参数类型传入）。
    // 用 final 字段保证依赖不可变，也是 Spring 官方推荐的注入方式。
    // 上传流水线服务
    // 声明 final 字段，存储 IngestService 依赖
    private final IngestService ingestService;
    // 内存里的进度账本（trackId → 进度）
    // 声明 final 字段，存储 IngestTracker 依赖
    private final IngestTracker tracker;
    // 文件落盘 + topic_file 台账
    // 声明 final 字段，存储 FileStorageService 依赖
    private final FileStorageService fileStorageService;
    // topic_file 表 DAO
    // 声明 final 字段，存储 TopicFileMapper 依赖
    private final TopicFileMapper topicFileMapper;
    // LightRAG 全局占用锁
    // 声明 final 字段，存储 LightRagOccupancyService 依赖
    private final LightRagOccupancyService occupancy;
    // RabbitMQ 抽取任务队列
    // 声明 final 字段，存储 RabbitPipelineClient 依赖
    private final RabbitPipelineClient pipelineQueue;
    // pipeline_run 台账（进度记录）
    // 声明 final 字段，存储 PipelineRunService 依赖
    private final PipelineRunService pipelineRunService;
    // 上传格式白名单（读自 LightRAG 实际解析能力，非硬编码）
    // 声明 final 字段，存储 SupportedFormatsService 依赖
    private final com.lightrag.easygraph.service.ingest.SupportedFormatsService supportedFormatsService;

    // 定义构造函数，Spring 容器会自动注入所需的依赖 bean
    public UploadController(IngestService ingestService,
                            // 续行参数：内存进度账本，按 trackId 记录抽取阶段
                            IngestTracker tracker,
                            // 续行参数：文件落盘服务，负责写磁盘并落 topic_file 台账
                            FileStorageService fileStorageService,
                            // 续行参数：topic_file 的 MyBatis-Plus Mapper，用于查文件列表
                            TopicFileMapper topicFileMapper,
                            // 续行参数：LightRAG 全局占用锁，上传前先判断是否有人在重建索引
                            LightRagOccupancyService occupancy,
                            // 续行参数：RabbitMQ 队列客户端，负责投递抽取任务
                            RabbitPipelineClient pipelineQueue,
                            // 续行参数：管线运行台账服务，负责建 run 记录与标记失败
                            PipelineRunService pipelineRunService,
                            // 续行参数：格式白名单服务，上传格式校验的唯一事实源
                            com.lightrag.easygraph.service.ingest.SupportedFormatsService supportedFormats) {
        // 将注入的 IngestService 赋值给实例字段
        this.ingestService = ingestService;
        // 将注入的 IngestTracker 赋值给实例字段
        this.tracker = tracker;
        // 将注入的 FileStorageService 赋值给实例字段
        this.fileStorageService = fileStorageService;
        // 将注入的 TopicFileMapper 赋值给实例字段
        this.topicFileMapper = topicFileMapper;
        // 将注入的 LightRagOccupancyService 赋值给实例字段
        this.occupancy = occupancy;
        // 将注入的 RabbitPipelineClient 赋值给实例字段
        this.pipelineQueue = pipelineQueue;
        // 将注入的 PipelineRunService 赋值给实例字段
        this.pipelineRunService = pipelineRunService;
        // 将注入的 SupportedFormatsService 赋值给实例字段
        this.supportedFormatsService = supportedFormats;
    // 构造器结束：八个依赖全部注入完毕，后续方法体只读使用
    }

    /**
     * POST /api/upload?topicId=xxx
     *
     * 【业务】上传抽取流程的主入口：前端 el-upload 把 multipart/form-data 的
     * 文件发到这里，后端对每个文件做"落盘 → 记台账 → 入队抽取"三步。
     *
     * 【参数】
     *   - topicId   必填，文件归属的主题
     *   - subTopicId 可选，文件归属的子主题
     *   - files     multipart 文件数组
     *
     * 【响应】{ ok, trackIds（老进度条轮询用）, runIds（新管线进度
     * GET /api/pipeline/{id} 轮询用）, count }
     *
     * 【出错后果】
     *   - 400：files 为空
     *   - 503：LightRAG 被占用（创建主题/重启 prompt 中）或抽取队列已满
     *   - 500：pipeline_run 表不可用
     *   - 单个文件处理异常只记日志、不中断整批（部分成功也算成功）
     */
    // 映射 POST 请求到该方法，完整路径为 /api/upload
    @PostMapping(value = "/api/upload")
    // 定义方法，接收查询参数和 multipart 文件数组，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> upload(
// 标记参数从查询参数中提取
            @RequestParam String topicId,
// 标记参数从查询参数中提取
            @RequestParam(value = "subTopicId", required = false) String subTopicId,
// 标记参数从查询参数中提取
            @RequestParam(value = "files", required = false) List<MultipartFile> files) {
        // 新建一个有序 Map 当响应体：后面逐个 put 状态字段，最后由 Spring 序列化成 JSON 返回
        Map<String, Object> resp = new LinkedHashMap<>();
        // 校验：没传任何文件就直接打回，避免空跑后面的落盘/入队流程
        if (files == null || files.isEmpty()) {
            // 响应体标记 ok=false，前端据此提示"请选择文件"
            resp.put("ok", false);
            // 带上具体错误文案，前端可直接展示
            resp.put("error", "files 不能为空");
            // 返回 HTTP 400（请求本身有问题），body 是上面的 resp
            return ResponseEntity.badRequest().body(resp);
        // if 块结束：files 为空时已提前返回 400
        }

        // ===== 检查 LightRAG 是否被占用（创建主题 / 重启 prompt）=====
        // 占用时禁止新增（避免 LightRAG 半重启状态时上传 → 抽取失败）
        if (occupancy.isBusy()) {
            // 响应体先标记 ok=false
            resp.put("ok", false);
            // 错误文案告诉用户"谁在占用、稍后再试"
            resp.put("error", "LightRAG 正在被其它操作占用（创建主题 / 重启 prompt），请稍后再试");
            // 附上当前占用者信息，方便用户判断还要等多久
            resp.put("current", occupancy.currentBusy());
            // 返回 HTTP 503（服务暂时不可用），body 是上面的 resp
            return ResponseEntity.status(503).body(resp);
        // if 块结束：LightRAG 忙时已提前返回 503
        }

        // subTopicId 兜底：传 "" 当 null 处理
        String subId = (subTopicId == null || subTopicId.isBlank()) ? null : subTopicId;

        // 两个收集器：trackIds 给老进度条轮询，runIds 给新管线详情页轮询
        List<String> trackIds = new ArrayList<>();
        // runIds 列表：保存每次 enqueue 返回的管线运行 id，前端按 id 查进度
        List<String> runIds = new ArrayList<>();
        // 成功处理的文件计数器，最后放进响应体给前端展示"传了几个"
        int count = 0;
        // 因格式不支持而被跳过的文件计数（前端据此提示"有 N 个文件未上传"）
        int skipped = 0;
        // 逐个文件处理：遍历前端上传的 multipart 文件数组
        for (MultipartFile f : files) {
            // 空文件（0 字节）直接跳过，不进落盘流程
            if (f.isEmpty()) continue;
            // 格式预检：白名单读自 LightRAG 的实际解析能力（不硬编码）。
            // 不支持的文件记一笔跳过，不中断整批——其它文件照常入队。
            String origName = f.getOriginalFilename();
            if (!supportedFormatsService.isSupported(origName)) {
                // 打警告日志说明跳过了哪个文件
                log.warn("[UploadController] 跳过不支持格式的文件: {}", origName);
                // 累计跳过数（响应里回给前端）
                skipped++;
                // 继续处理下一个文件
                continue;
            }
            // try 包住单文件的"落盘 + 台账 + 入队"，任何一步抛异常都只影响当前文件
            try {
                // 把上传的文件一次性读进内存字节数组（MultipartFile 拿内容的标准姿势），后面落盘用它
                byte[] content = f.getBytes();
                // 1) 后端存文件 + 写 topic_file（含 subTopicId 归属）
                TopicFile tf = fileStorageService.store(topicId, subId, f.getOriginalFilename(), content);
                // 2) 给每个文件一个 trackId，让前端能轮询老进度条
                String trackId = "trk_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                // 在内存进度账本里为这个 trackId 建一条初始记录，前端才能开始轮询进度
                tracker.init(trackId, topicId, tf.getFilename());
                // 3) 入队到抽取管线（多个文件同时传时排队串行执行，避免并发打爆 LLM 额度）
                String runId = pipelineRunService.enqueue("extract", topicId, subId,
                        // 续行参数：文件主键 + 原始文件名 + 老进度条 id + 管线模式（MODE_NEW 表示首次抽取）
                        tf.getId(), tf.getFilename(), trackId, PipelineRunService.MODE_NEW);
                // enqueue 返回 null 说明台账插入失败（表不可用/连接池耗尽），整批提前失败
                if (runId == null) {
                    // 标记整批失败
                    resp.put("ok", false);
                    // 错误原因：pipeline_run 表不可用，台账没写成
                    resp.put("error", "创建管线记录失败（pipeline_run 表不可用）");
                    // 返回 HTTP 500（服务端内部错误）
                    return ResponseEntity.status(500).body(resp);
                // if 块结束：runId 为空时已提前返回 500
                }
                // 把抽取任务投递到 RabbitMQ 队列；失败说明队列满了或 MQ 不通
                if (!pipelineQueue.submit("extract", runId)) {
                    // 把刚建的管线记录标记为失败，避免台账里留着"永远不执行"的任务
                    pipelineRunService.fail(runId, "队列已满，请稍后重试");
                    // 标记整批失败
                    resp.put("ok", false);
                    // 错误原因：抽取队列已满
                    resp.put("error", "抽取队列已满，请稍后重试");
                    // 返回 HTTP 503（暂时不可用），用户稍后重试
                    return ResponseEntity.status(503).body(resp);
                // if 块结束：队列投递失败时已标记 run 失败并返回 503
                }
                // 记录 trackId 供前端轮询老进度条
                trackIds.add(trackId);
                // 记录 runId 供前端轮询新管线进度
                runIds.add(runId);
                // 成功计数 +1
                count++;
            // catch 分支：当前文件处理失败（磁盘满、文件损坏等），吞掉异常继续下一个文件
            } catch (Exception e) {
                // 单个文件出错只记日志、不中断整批（部分成功也算成功），避免一个坏文件毁掉全部上传
                log.error("[UploadController] 处理文件 {} 失败", f.getOriginalFilename(), e);
            // catch 块结束：当前文件已跳过，循环继续
            }
        // for 循环结束：所有文件都已尝试处理
        }
        // 只要有一个成功就算 ok=true，前端据此决定是否继续轮询进度
        resp.put("ok", count > 0);
        // 返回所有 trackId 列表
        resp.put("trackIds", trackIds);
        // runIds 用于轮询新管线进度（GET /api/pipeline/{id}）
        resp.put("runIds", runIds);
        // 返回成功处理的文件数量
        resp.put("count", count);
        // 因格式不支持而被跳过的文件数：前端据此提示"有 N 个文件未上传"
        resp.put("skipped", skipped);
        // 当前实际支持的后缀清单（前端可据此解释为什么被跳过）
        resp.put("supportedExtensions", supportedFormatsService.supportedExtensions());
        // HTTP 200 + resp 作为 JSON body 返回
        return ResponseEntity.ok(resp);
    // upload 方法结束：返回 200 + 本批文件的 trackIds / runIds / 成功数
    }

    /**
     * GET /api/ingest/{trackId} —— 轮询单文件抽取进度（老进度条）。
     *
     * 【业务】上传后前端每隔几百毫秒请求一次，从内存账本 IngestTracker 里
     * 拿该文件的阶段/进度/事件流。@PathVariable 把 URL 里的 {trackId}
     * 截取出来当作方法参数。
     * 【出错后果】trackId 不存在时返回空结构（不报错），前端据此停止轮询。
     */
    // 映射 GET 请求到该方法，完整路径为 /api/ingest/{trackId}
    @GetMapping("/api/ingest/{trackId}")
    // 定义方法，接收路径变量参数，返回 Map 类型响应体
    public Map<String, Object> status(@PathVariable String trackId) {
        // 直接透传内存账本的数据，没有额外逻辑
        return tracker.get(trackId);
    // status 方法结束：原样返回内存账本里的进度对象
    }

    /**
     * GET /api/files/{topicId} —— 列某主题的所有文件。
     *
     * 【业务】主题详情页上传 tab 的文件列表数据源，直接查 topic_file 台账。
     * 【响应】{ ok, topicId, files: [TopicFile...], count }
     * 【出错后果】查库失败会抛异常 → 前端收到 500，列表加载不出来。
     */
    // 映射 GET 请求到该方法，完整路径为 /api/files/{topicId}
    @GetMapping("/api/files/{topicId}")
    // 定义方法，接收路径变量参数，返回 Map 类型响应体
    public Map<String, Object> listFiles(@PathVariable String topicId) {
        // 走 MyBatis-Plus Mapper 的自定义 SQL：按 topic_id 查 topic_file 全量记录
        List<TopicFile> files = topicFileMapper.selectByTopicId(topicId);
        // 有序 Map 组装响应，字段顺序与前端约定的契约一致
        Map<String, Object> resp = new LinkedHashMap<>();
        // 查询本身没抛异常即视为成功
        resp.put("ok", true);
        // 回显 topicId，便于前端校验拿到的是否是当前主题
        resp.put("topicId", topicId);
        // 文件实体列表，Jackson 会把 TopicFile 的 getter 逐字段序列化
        resp.put("files", files);
        // 条数：files 为 null 时给 0，防止前端遍历 null 报错
        resp.put("count", files == null ? 0 : files.size());
        // 返回组装好的响应
        return resp;
    // listFiles 方法结束：返回 { ok, topicId, files, count }
    }
// 类体结束：UploadController 定义完毕
}