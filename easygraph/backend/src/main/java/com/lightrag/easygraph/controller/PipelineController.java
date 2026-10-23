// 声明该类所属的包名
package com.lightrag.easygraph.controller;

/**
 * ============================================================================
 * PipelineController —— 管线进度可视化（/api/pipeline/*）
 * ============================================================================
 *
 * 【业务域】把抽取（extract）/问答（answer）两条管线（pipeline）的进度
 * 暴露给前端，让上传/问答过程有可视化的步骤条。管线任务是异步执行的：
 * 上传接口只负责入队，worker 慢慢消费，前端靠这里轮询拿最新状态。
 *
 * 【路由】类级 @RequestMapping("/api/pipeline") 是所有方法的前缀——
 * Spring 会把"类前缀 + 方法路径"拼成完整路由，例如方法上的
 * @GetMapping("/{runId}") 最终匹配 GET /api/pipeline/{runId}。
 *
 * 【端点】共 4 个：
 *   GET /api/pipeline/{runId}   —— 轮询单条进度（前端上传后/问答中轮询这个）
 *   GET /api/pipeline/list      —— 列出最近的管线运行（管线监控页）
 *   GET /api/pipeline/queue     —— 队列积压概览（还有多少任务在排队）
 *   GET /api/pipeline/stages    —— 阶段定义（前端据此渲染步骤格，不用硬编码）
 *
 * 【前端调用方】管线监控页、上传/问答的进度步骤条。
 *
 * 【出错后果】这是纯读接口，查不到数据只影响页面显示，不会破坏业务数据。
 * ============================================================================
 */

// 导入 Jackson ObjectMapper 类，用于 JSON 序列化/反序列化
import com.fasterxml.jackson.databind.ObjectMapper;
// 导入 RabbitPipelineClient 客户端类，用于队列管理
import com.lightrag.easygraph.client.RabbitPipelineClient;
// 导入 PipelineRun 域类，表示管线运行记录
import com.lightrag.easygraph.domain.PipelineRun;
// 导入 PipelineRunService 服务类，用于管线台账管理
import com.lightrag.easygraph.pipeline.PipelineRunService;
// 导入 PipelineStage 枚举，定义管线阶段
import com.lightrag.easygraph.pipeline.PipelineStage;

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

/**
 * 管线进度查询。阶段名和进度集中定义在 PipelineStage 枚举里（唯一事实来源），
 * 前端从接口拿而不是写死在前端代码里——后端加一个阶段，前端不用改代码。
 *
 * 上传场景的完整闭环：
 *   POST /api/upload → 响应拿到 runIds[]
 *   循环 GET /api/pipeline/{runId} → 读 status / stage / progress / stages
 *   status=done 或 failed 时停止轮询
 */
// 标记该类为 REST 控制器，Spring 会自动处理 HTTP 请求并序列化返回值为 JSON
@RestController
// 设置类级别的请求映射前缀，所有方法路径都会加上 /api/pipeline 前缀
@RequestMapping("/api/pipeline")
// 声明 PipelineController 类
public class PipelineController {

    // 构造器注入：PipelineRunService 管台账（MySQL），RabbitPipelineClient 管队列（RabbitMQ）
    // 声明 PipelineRunService 依赖，使用 final 保证不可变
    private final PipelineRunService runService;
    // 声明 RabbitPipelineClient 依赖，使用 final 保证不可变
    private final RabbitPipelineClient queue;
    // LightRAG HTTP 客户端：用于代理它的内部抽取管道状态（套壳可观测）
    private final com.lightrag.easygraph.client.LightRagClient lightRagClient;
    // 自建的 Jackson 解析器，只用于解析 stagesJson 字段
    // 声明 ObjectMapper 依赖，用于 JSON 解析
    private final ObjectMapper json = new ObjectMapper();

    // 构造函数，通过依赖注入初始化服务
    public PipelineController(PipelineRunService runService, RabbitPipelineClient queue,
                              // 构造参数续行：LightRAG 客户端，用来代理它内部的抽取管道状态
                              com.lightrag.easygraph.client.LightRagClient lightRagClient) {
        // 将注入的 runService 赋值给类字段
        this.runService = runService;
        // 将注入的 queue 赋值给类字段
        this.queue = queue;
        // LightRAG 客户端：代理内部管道状态
        this.lightRagClient = lightRagClient;
    // 构造器结束：依赖注入完成
    }

    /**
     * GET /api/pipeline/lightrag —— LightRAG 内部抽取管道状态（套壳可观测）。
     *
     * 【业务】用户要求"LightRAG 内部流程也要能被外部管道看到"。
     * LightRAG 自己提供 /documents/pipeline_status（busy / job_name / progress），
     * 这里原样代理，前端日志中心与 Java 侧 pipeline_run 并列展示。
     *
     * 【响应】{ ok, upstream: {...} }；不可达时 upstream 里带 error（HTTP 仍是 200，
     * 让前端能渲染"LightRAG 连接失败"而不是整页报错）。
     */
    @GetMapping("/lightrag")
    // 纯读代理：把 LightRAG 自己的抽取管道状态转给前端，失败也回 200 以便页面降级展示
    public Map<String, Object> lightragPipeline() {
        // 有序 Map 组装响应体，字段顺序固定便于前端调试时肉眼比对
        Map<String, Object> resp = new LinkedHashMap<>();
        // 固定置 true：上游不可达也算"本次查询成功"，错误放在 upstream 里
        resp.put("ok", true);
        // 原样代理 LightRAG 的管道状态（busy / job_name / progress）；连不上时这里带 error
        resp.put("upstream", lightRagClient.pipelineStatus());
        // 返回给前端，由页面决定展示"正在抽取"还是"LightRAG 连接失败"
        return resp;
    // 管道状态代理方法结束：控制器只做转发，不解析上游状态
    }

    /**
     * GET /api/pipeline/{runId} —— 单条进度。
     *
     * 【业务】上传/问答后前端拿着 runId 周期性轮询这里，驱动步骤条动画。
     * 【响应】
     *   { ok, id, kind, status, stage, stageLabel, progress, error,
     *     stages:[{key,label,progress,note,at}], topicId, title, startedAt, finishedAt }
     * 【出错后果】runId 不存在时返回 ok=false，前端应停止轮询。
     */
    // 映射 GET 请求到 /api/pipeline/{runId} 路径
    @GetMapping("/{runId}")
    // 定义方法返回类型为 Map，Spring 会自动序列化为 JSON
    public Map<String, Object> get(@PathVariable String runId) {
        // 创建 LinkedHashMap 存储响应数据
        Map<String, Object> resp = new LinkedHashMap<>();
        // 根据 runId 查询管线运行记录
        PipelineRun run = runService.get(runId);
        // 如果记录不存在，返回错误响应
        if (run == null) {
            // 设置 ok 标志为 false
            resp.put("ok", false);
            // 设置错误信息
            resp.put("error", "管线记录不存在");
            // 返回错误响应
            return resp;
        // if 块结束：记录不存在时的兜底返回
        }
        // 设置 ok 标志为 true
        resp.put("ok", true);
        // 添加管线 ID
        resp.put("id", run.getId());
        // 添加管线类型
        resp.put("kind", run.getKind());
        // 添加管线状态
        resp.put("status", run.getStatus());
        // 添加当前阶段
        resp.put("stage", run.getStage());
        // 把 stage key 翻成人类可读的 label（前端直接显示，不用自己维护映射）
        // 根据 stage key 获取对应的 PipelineStage 枚举
        PipelineStage st = PipelineStage.of(run.getStage());
        // 设置阶段标签，如果枚举不存在则使用原始 stage 字符串
        resp.put("stageLabel", st == null ? run.getStage() : st.label());
        // 添加进度百分比
        resp.put("progress", run.getProgress());
        // 添加错误信息
        resp.put("error", run.getError());
        // 添加主题 ID
        resp.put("topicId", run.getTopicId());
        // 添加标题
        resp.put("title", run.getTitle());
        // 添加开始时间
        resp.put("startedAt", run.getStartedAt());
        // 添加结束时间
        resp.put("finishedAt", run.getFinishedAt());
        // 阶段快照（前端渲染已完成的步骤格）
        // 解析阶段 JSON 并添加到响应
        resp.put("stages", parseStages(run.getStagesJson()));
        // 返回响应
        return resp;
    // get 方法体结束
    }

    /**
     * GET /api/pipeline/list —— 列出最近运行（管线监控页的表格数据）。
     *
     * 【业务】按条件过滤 pipeline_run 表，按时间倒序返回最近的任务列表。
     * 【参数】
     *   @param kind   类型过滤 extract / answer（可空）
     *   @param status 状态过滤 queued/running/done/failed（可空）
     *   @param topicId 主题过滤（可空）
     *   @param limit  上游默认 50
     * 【出错后果】查库失败会抛异常 → 前端收到 500，监控页空白。
     */
    // 映射 GET 请求到 /api/pipeline/list 路径
    @GetMapping("/list")
    // 定义方法返回类型为 Map，Spring 会自动序列化为 JSON
    public Map<String, Object> list(@RequestParam(required = false) String kind,
// 标记参数从查询参数中提取
                                    @RequestParam(required = false) String status,
// 标记参数从查询参数中提取
                                    @RequestParam(required = false) String topicId,
// 标记参数从查询参数中提取
                                    @RequestParam(defaultValue = "50") int limit) {
        // 查询管线运行列表
        List<PipelineRun> runs = runService.list(kind, status, topicId, limit);
        // 创建 ArrayList 存储格式化后的列表项
        List<Map<String, Object>> items = new ArrayList<>();
        // 遍历每条管线运行记录
        for (PipelineRun r : runs) {
            // 创建 LinkedHashMap 存储单条记录
            Map<String, Object> m = new LinkedHashMap<>();
            // 添加管线 ID
            m.put("id", r.getId());
            // 添加管线类型
            m.put("kind", r.getKind());
            // 添加管线状态
            m.put("status", r.getStatus());
            // 添加当前阶段
            m.put("stage", r.getStage());
            // 根据 stage key 获取对应的 PipelineStage 枚举
            PipelineStage st = PipelineStage.of(r.getStage());
            // 设置阶段标签，如果枚举不存在则使用原始 stage 字符串
            m.put("stageLabel", st == null ? r.getStage() : st.label());
            // 添加进度百分比
            m.put("progress", r.getProgress());
            // 添加标题
            m.put("title", r.getTitle());
            // 添加主题 ID
            m.put("topicId", r.getTopicId());
            // 添加引用 ID
            m.put("refId", r.getRefId());
            // 添加模式
            m.put("mode", r.getMode());
            // 添加请求 ID
            m.put("requestId", r.getRequestId());
            // 添加错误信息
            m.put("error", r.getError());
            // 添加创建时间
            m.put("createdAt", r.getCreatedAt());
            // 添加开始时间
            m.put("startedAt", r.getStartedAt());
            // 添加结束时间
            m.put("finishedAt", r.getFinishedAt());
            // 将单条记录添加到列表
            items.add(m);
        // for 循环结束：所有记录都转成了列表项
        }
        // 创建 LinkedHashMap 存储响应数据
        Map<String, Object> resp = new LinkedHashMap<>();
        // 设置 ok 标志为 true
        resp.put("ok", true);
        // 设置记录数量
        resp.put("count", items.size());
        // 设置记录列表
        resp.put("items", items);
        // 返回响应
        return resp;
    // list 方法体结束
    }

    /**
     * GET /api/pipeline/queue —— 队列积压概览（运维排障用）。
     *
     * 【业务】读 RabbitMQ 队列深度 + pipeline_run 状态计数，判断系统健康度。
     * 【响应】{ ok, queueSizes:{extract:3}, processingSizes:{extract:1},
     *          statusCounts:{queued:3,running:1,...} }
     * 【排障提示】processingSizes 是"已取出、正在跑"的数量，长期大于 1
     * 说明 worker 卡住；queueSizes 持续增长说明消费速度跟不上入队速度。
     */
    // 映射 GET 请求到 /api/pipeline/queue 路径
    @GetMapping("/queue")
    // 定义方法返回类型为 Map，Spring 会自动序列化为 JSON
    public Map<String, Object> queueInfo() {
        // 创建 LinkedHashMap 存储响应数据
        Map<String, Object> resp = new LinkedHashMap<>();
        // 设置 ok 标志为 true
        resp.put("ok", true);
        // 设置队列大小
        resp.put("queueSizes", queue.sizes());
        // 设置正在处理的大小
        resp.put("processingSizes", queue.processingSizes());
        // 设置状态计数
        resp.put("statusCounts", runService.queueStats());
        // 返回响应
        return resp;
    // queueInfo 方法体结束
    }

    /**
     * GET /api/pipeline/stages —— 阶段定义。
     *
     * 【业务】返回抽取/问答两条管线各自的阶段序列（key/label/progress），
     * 前端用它在轮询数据之外先渲染出空白的步骤格。
     * 【响应】{ ok, extract:[{key,label,progress}...], answer:[...] }
     */
    // 映射 GET 请求到 /api/pipeline/stages 路径
    @GetMapping("/stages")
    // 定义方法返回类型为 Map，Spring 会自动序列化为 JSON
    public Map<String, Object> stages() {
        // 创建 LinkedHashMap 存储响应数据
        Map<String, Object> resp = new LinkedHashMap<>();
        // 设置 ok 标志为 true
        resp.put("ok", true);
        // 两个数组来自 PipelineStage 枚举的静态定义，纯配置读取
        // 设置抽取管线阶段列表
        resp.put("extract", stageList(PipelineStage.extractStages()));
        // 设置问答管线阶段列表
        resp.put("answer", stageList(PipelineStage.answerStages()));
        // 返回响应
        return resp;
    // stages 方法体结束
    }

    // ====== 内部工具 ======

    /** PipelineStage 枚举数组 → [{key,label,progress}]，给 stages 端点用。 */
    // 私有方法：将 PipelineStage 枚举数组转换为 Map 列表
    private List<Map<String, Object>> stageList(PipelineStage[] arr) {
        // 创建 ArrayList 存储转换后的阶段列表
        List<Map<String, Object>> l = new ArrayList<>();
        // 遍历枚举数组
        for (PipelineStage s : arr) {
            // 创建 LinkedHashMap 存储单个阶段信息
            Map<String, Object> m = new LinkedHashMap<>();
            // 添加阶段 key
            m.put("key", s.key());
            // 添加阶段标签
            m.put("label", s.label());
            // 添加阶段进度
            m.put("progress", s.progress());
            // 将单个阶段信息添加到列表
            l.add(m);
        // for 循环结束：枚举数组遍历完毕
        }
        // 返回阶段列表
        return l;
    // stageList 方法体结束
    }

    /** stagesJson（数据库里的 JSON 字符串）→ List；空或坏数据返回空列表。 */
    // 私有方法：解析 stagesJson 字符串为 List
    private List<Map<String, Object>> parseStages(String jsonText) {
        // 如果 JSON 文本为空或空白，返回空列表
        if (jsonText == null || jsonText.isBlank()) return List.of();
        // 尝试解析 JSON
        try {
            // 使用 ObjectMapper 解析 JSON 字符串为 List
            return json.readValue(jsonText, List.class);
        // try 结束，catch 兜底：解析失败统一返回空列表
        } catch (Exception e) {
            // 解析失败返回空列表
            return List.of();
        // try-catch 块结束：坏数据兜底完成
        }
    // parseStages 方法体结束
    }
// PipelineController 类声明结束
}
