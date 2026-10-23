// 声明当前类所在的包路径
package com.lightrag.easygraph.controller;

/*
 * ============================================================================
 * TopicController —— "/api/topics" 主题 / 子主题 CRUD 入口
 * ============================================================================
 *
 * 一句话：把 URL（/api/topics/*）映射到 TopicService 的方法。
 *
 * 谁调它？
 *   - 前端 HomeView.vue / TopicView.vue（通过 composables/useTopics.js）
 *
 * 它调谁？
 *   - TopicService（业务逻辑）
 *
 * 关键 Spring 概念（给初学者看）
 *
 * (1) @RestController
 *     REST 风格 controller。Spring 看到这个注解会：
 *       a) 把类 new 一个实例放进 IOC 容器
 *       b) 自动接收 HTTP 请求
 *       c) 返回值（Map / List / Object）自动序列化成 JSON 响应体
 *
 * (2) @RequestMapping("/api/topics")
 *     类级路径。所有方法的 URL 都在 /api/topics 之下。
 *     下面的 @GetMapping("/{id}") 加起来就是 /api/topics/{id}。
 *
 * (3) @GetMapping / @PostMapping / @DeleteMapping
 *     标注方法处理什么 HTTP 动词 + 什么路径。
 *     不指定 method 默认 GET。
 *
 * (4) @PathVariable
 *     URL 路径里的 {xxx} 自动绑到方法参数。
 *     比如 GET /api/topics/t_123  →  id="t_123"
 *
 * (5) @RequestBody
 *     告诉 Spring：HTTP 请求的 body 是 JSON，把它反序列化到方法参数（这里是 Map）。
 *     前端如果没设 Content-Type: application/json 会返 415 Unsupported Media Type。
 *
 * (6) ResponseEntity<?>
 *     Spring 的"响应包装器"。可以设 HTTP 状态码（200/404/500）+ 响应体。
 *     找不到数据时返 404 + 错误体，比直接 return Map (永远 200) 更准。
 *     ResponseEntity.ok(...) = .status(200).body(...) 的简写。
 *
 * (7) 构造器注入
 *     private final TopicService topicService;
 *     public TopicController(TopicService topicService) { this.topicService = topicService; }
 *     Spring 看到构造器需要 TopicService 就从容器里找实例传进来。
 *     你没 new，Spring 帮你 new。
 *
 * ============================================================================
 */

// 导入 SubTopic 领域模型类
import com.lightrag.easygraph.domain.SubTopic;
// 导入 Topic 领域模型类
import com.lightrag.easygraph.domain.Topic;
// 导入 TopicService 业务服务类
import com.lightrag.easygraph.service.topic.TopicService;
// 导入 PromptProfileService 提示词配置服务类
import com.lightrag.easygraph.service.topic.PromptProfileService;
// 导入 LightRagOccupancyService 占用锁服务类
import com.lightrag.easygraph.client.LightRagOccupancyService;
// 导入 Spring ResponseEntity 响应包装类
import org.springframework.http.ResponseEntity;
// 导入 Spring Web 注解（包含 @RequestMapping、@GetMapping、@PostMapping 等）
import org.springframework.web.bind.annotation.*;

// 导入 LinkedHashMap 类
import java.util.LinkedHashMap;
// 导入 List 接口
import java.util.List;
// 导入 Map 接口
import java.util.Map;
// 导入 Instant 时间类
import java.time.Instant;
// 导入 Jackson ObjectMapper JSON 处理类
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 主题 / 子主题 CRUD 入口。
 *
 * 一句话总结：所有"主题"相关的 HTTP 接口都在这个 controller 里。
 */
// 标记该类为 Spring REST 控制器，自动注册到 IOC 容器并启用 JSON 序列化
@RestController
// 设置类级别的请求映射前缀，该类下所有方法的路径都会加上/api/topics前缀
@RequestMapping("/api/topics")
// 定义主题控制器类
public class TopicController {

    /** 提示词素材（entity_types_json）的解析工具。 */
    // 声明静态常量 ObjectMapper，用于解析提示词素材的 JSON
    private static final ObjectMapper PROFILE_JSON = new ObjectMapper();

    // 业务逻辑委托给 service（不直接操作 mapper）
    // 声明 final 字段，存储 TopicService 依赖
    private final TopicService topicService;
    // 声明 final 字段，存储 PromptProfileService 依赖
    private final PromptProfileService promptProfileService;
    // 声明 final 字段，存储 LightRagOccupancyService 依赖
    private final LightRagOccupancyService occupancy;
    // AI 辅助撰写专题描述（用户最新要求："用户自定义 + LLM 辅助"）
    // 声明 final 字段，存储 LightRagClient 依赖
    private final com.lightrag.easygraph.client.LightRagClient lightragClient;

    /**
     * 构造器注入。Spring 启动时自动传 TopicService 实例进来。
     */
    // 定义构造函数，Spring 容器会自动注入所需的依赖 bean
    public TopicController(TopicService topicService,
                          // 第二个参数：提示词配置服务，负责模板 / 素材 / 激活文件的读写
                          PromptProfileService promptProfileService,
                          // 第三个参数：占用锁服务，创建主题前要先抢锁，避免并发写同一份 prompt 文件
                          LightRagOccupancyService occupancy,
                          // 第四个参数：LightRAG HTTP 客户端，AI 辅助撰写描述时直接调它的 /chat/completions
                          com.lightrag.easygraph.client.LightRagClient lightragClient) {
        // final 字段必须在构造器里赋值一次
        // 将注入的 TopicService 赋值给实例字段
        this.topicService = topicService;
        // 将注入的 PromptProfileService 赋值给实例字段
        this.promptProfileService = promptProfileService;
        // 将注入的 LightRagOccupancyService 赋值给实例字段
        this.occupancy = occupancy;
        // 将注入的 LightRagClient 赋值给实例字段
        this.lightragClient = lightragClient;
    // 结束构造器：四个依赖都已注入并成为不可变的 final 字段
    }

    /**
     * POST /api/topics/suggest-description —— AI 辅助撰写专题描述。
     *
     * 用户最新要求："用户自定义 + LLM 辅助"。
     *   入口：title 必填；hint 选填（实体类型/抽取风格的提示词）
     *   出参：{ ok, description } —— description 直接用作 form.description
     *
     * 实现：
     *   调 LightRagClient.simpleLLM（OpenAI 兼容 /chat/completions 端点），
     *   prompt 让 AI 用 80-160 字中文描述主题研究范围/关注点。
     *   返回内容若是自然语言，就当 description。
     */
    // 映射 POST 请求到该方法
    @PostMapping("/suggest-description")
    // 定义方法，接收请求体参数，返回 Map 类型响应体
    public Map<String, Object> suggestDescription(@RequestBody Map<String, Object> body) {
        // 用 LinkedHashMap 构造响应：保留插入顺序，前端拿到的 JSON 字段顺序稳定，方便调试
        Map<String, Object> resp = new LinkedHashMap<>();
        // 整段包 try：LLM 调用、正则清洗都可能抛异常，统一在末尾兜底成 ok=false
        try {
            // 取 title：getOrDefault 防 key 缺失抛 NPE；trim 去掉前后空白防止"纯空格标题"绕过校验
            String title = String.valueOf(body.getOrDefault("title", "")).trim();
            // 取 hint（可选）：用户给 LLM 的补充要求，比如"偏重科技史"
            String hint = String.valueOf(body.getOrDefault("hint", "")).trim();
            // 标题为空直接短路返回：LLM 没法凭空写描述，且后续 prompt 拼接会变成无意义文本
            if (title.isEmpty()) {
                // 先告诉前端这次没成功
                resp.put("ok", false);
                // 再给一句人话原因，前端直接弹提示
                resp.put("error", "标题不能为空");
                // 提前返回：不往下调 LLM，省一次网络往返
                return resp;
            // 结束“标题为空”的短路分支：本次请求到此为止
            }
            // 拼中文 prompt：字数约束 80-160 是防止 LLM 输出过长撑爆前端卡片布局
            String prompt = "请为一个名为「" + title + "」的知识图谱专题撰写简短描述。\n" +
                    // 换行后开始列要求，编号列在下面三行
                    "要求：\n" +
                    // 要求 1：限字数，并规定先讲主题、再讲范围与意义
                    "1) 80-160 字之间，先讲它关注什么主题，再讲它的研究范围与意义；\n" +
                    // 要求 2：限制用词，避免输出"LLM / 抽取"这类术语
                    "2) 用通俗中文（避免 LLM / 抽取等专业术语），让非技术读者也能懂；\n" +
                    // hint 为空时不拼第 3 条，避免出现悬空的编号让 LLM 输出混乱
                    (hint.isEmpty() ? "" : "3) 用户额外提示：" + hint + "\n") +
                    // 明确要求"直接返回正文"：否则 LLM 常带"描述："前缀，前端展示要多一步清洗
                    "请直接返回描述正文，不要带任何前缀（如\"描述：\"）或前后空行。";
            // 先给 desc 一个空串默认值：LLM 抛异常时后面也不会留 null
            String desc = "";
            // 内层 try 只包 LLM 调用：失败文案要具体，和外层的未知异常区分开
            try {
                // 走 OpenAI 兼容 /chat/completions 端点；200 是 max_tokens 上限（略高于 160 字需求）
                // 失败后果：AI 生成失败不影响主题 CRUD，只影响本次"AI 改写"按钮的体验
                desc = lightragClient.simpleLLM(prompt, 200);
            // 捕获 LLM 异常：转成 ok=false 返回，不让整个接口 500
            } catch (Exception ex) {
                // LLM 超时/断连：返回 ok=false 让前端提示用户手动填写描述
                resp.put("ok", false);
                // 把底层异常信息带回前端，便于区分是超时还是鉴权失败
                resp.put("error", "AI 生成失败：" + ex.getMessage());
                // 直接返回：不用再往下做清洗和打包
                return resp;
            // 结束内层 catch：AI 生成失败已转成 ok=false 返回
            }
            // null 防御：某些 LLM 客户端在异常路径返回 null 而非抛异常
            desc = desc == null ? "" : desc.trim();
            // 去掉可能的多余换行（保留段间单换行）——连续 3+ 换行在前端卡片里会显得空洞
            desc = desc.replaceAll("\\n{3,}", "\n\n");
            // 标记本次调用成功
            resp.put("ok", true);
            // 回传描述正文，前端直接塞进表单 description
            resp.put("description", desc);
        // 外层兜底：prompt 拼接等未知异常统一转成 ok=false
        } catch (Exception e) {
            // 兜底：prompt 拼接等未知异常也不让 controller 抛 500 裸栈，统一 ok=false 协议
            resp.put("ok", false);
            // 把未知异常信息一并回传，便于排查
            resp.put("error", e.getMessage());
        // 结束外层 catch：未知异常同样被收敛成 ok=false
        }
        // 两条路径（成功 / 兜底）最终都从这里返回同一个结构
        return resp;
    // 结束 suggestDescription：成功与失败共用同一份响应结构
    }

    /**
     * POST /api/topics —— 创建主题（自动调 LLM 拆子主题）。
     *
     * 请求体（JSON）：
     *   {
     *     "title": "苏轼《惠州一绝》与荔枝文化",
     *     "description": "围绕荔枝文化的宋诗研究专题",
     *     "sub_topic_strategy": "llm_auto"
     *   }
     *   sub_topic_strategy 取值：llm_auto（默认，让 LLM 拆子主题）/ user_defined（用户自己填）
     *
     * 响应（JSON）：
     *   {
     *     "ok": true,
     *     "topic": { ... 主题对象 ... },
     *     "sub_topics": [ ... 子主题数组 ... ]
     *   }
     *
     * @param body Spring 自动反序列化的 JSON body
     * @return 包含 topic 和 sub_topics 的 Map
     */
    // 映射 POST 请求到该方法
    @PostMapping
    // 定义方法，接收请求体参数，返回 Map 类型响应体
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        // body.getOrDefault(key, default) —— key 不存在时返 default，防止 NPE
        // Object 强转 String：@RequestBody Map 反序列化时 value 默认是 String
        // strategy 缺省 llm_auto：多数用户不会手动传，默认让 LLM 自动拆子主题
        // 主题标题：之后会作为子主题拆分、抽取提示词生成、图视图分组的语义锚点
        String title = (String) body.getOrDefault("title", "");
        // 主题描述：允许空串，为空时 LLM 只能靠标题推断研究范围
        String description = (String) body.getOrDefault("description", "");
        // 拆分策略：llm_auto=交给 LLM 自动拆，user_defined=用户自己维护子主题
        String strategy = (String) body.getOrDefault("sub_topic_strategy", "llm_auto");

        // ===== 占用 LightRAG =====
        // 创建主题内部会触发 LightRAG 重启/prompt 落盘 → 并发写会互相踩踏，先以互斥锁占坑
        // tryAcquire 带 60s 超时：即使持锁方卡死，60s 后锁自动可夺，避免请求无限阻塞
        // 失败后果：直接以 ok=false 返回，前端提示"稍后再试"，本次创建未发生
        if (!occupancy.tryAcquire("create_topic", "user", 60)) {
            // busy 响应里带 currentBusy()：前端能展示"谁在占用"，方便用户判断等待时间
            Map<String, Object> busy = new LinkedHashMap<>();
            // 明确告知这次没创建成功
            busy.put("ok", false);
            // 给出人话原因，提示用户稍后重试
            busy.put("error", "LightRAG 正在被其它操作占用（创建主题 / 重启 prompt），请稍后再试");
            // 回传当前占用方（操作名 / 用户），前端可直接显示
            busy.put("current", occupancy.currentBusy());
            // 直接返回，不再往下写库
            return busy;
        // 结束“抢锁失败”分支：本次创建请求未执行任何写操作
        }
        // 抢到锁后必须保证释放：用 try/finally 包住全部业务逻辑
        try {
            // ===== 1) 业务层创建主题 =====
            // TopicService.create 带 @Transactional 事务代理：主题 + N 个子主题要么全插入要么全回滚
            // （Spring 事务默认只回滚 RuntimeException，业务层需注意抛 unchecked 异常才能触发回滚）
            // 失败后果：抛异常 → 走 finally 释放占用 → 前端拿到 500
            Topic t = topicService.create(title, description, strategy);

            // ===== 2) 初始化该主题的抽取提示词 =====
            // 初始化流程（见 PromptProfileService 类头注释）：
            //   - LLM 从 title/description 提炼"实体类型清单"
            //   - 拼成三段式 YAML，写库 topic.extract_prompt + 写归档文件 entity_type/{topicId}.yml
            //   - 同时写激活文件 entity_type/{workspace}.yml（LightRAG 下一次抽取就读到）
            // 注意：**不重启 lightrag 容器**，LightRAG 按 mtime 热加载。
            // 失败不阻断主题创建（用户仍可进主题页手动编辑提示词）。
            // 提示词成品先置 null：初始化失败时前端拿到的就是"暂无提示词"
            String extractPrompt = null;
            // 单独 try 包住提示词初始化：它失败不该把已经建好的主题整体搞挂
            try {
                // ensurePrompt 内部会再调一次 LLM（提炼实体类型），是本接口的耗时大头
                extractPrompt = promptProfileService.ensurePrompt(t);
            // 提示词初始化异常：只记录不抛出，主题已建成不能被这次失败拖累
            } catch (Exception pe) {
                // 提示词初始化失败只打日志不抛：主题已建成，提示词可后续在设置抽屉里补
                System.err.println("[TopicController] 抽取提示词初始化失败（不影响主题创建）：" + pe.getMessage());
            // 结束提示词初始化的内层 try/catch：失败已降级为日志
            }

            // LinkedHashMap 保留插入顺序：ok / topic / sub_topics，前端按序渲染
            Map<String, Object> resp = new LinkedHashMap<>();
            // 打包成功标记
            resp.put("ok", true);
            // Spring 会序列化成 JSON
            resp.put("topic", t);
            // 重新查一次子主题：create 内部已由 LLM 拆好，这里取最新列表回显
            resp.put("sub_topics", topicService.findSubTopicsByTopicId(t.getId()));
            // 把刚初始化好的提示词一并返回，前端创建向导可直接展示/编辑
            resp.put("extract_prompt", extractPrompt);
            // 返回给前端：创建向导据此跳转到主题详情页
            return resp;
        // finally 无论成功还是抛异常都会执行，用来保证占用锁一定被释放
        } finally {
            // finally 保证异常路径也释放占用：若漏释放，后续所有创建主题请求会一直被拒
            occupancy.release();
        // 结束 finally 块：无论成功还是异常，占用锁都已归还
        }
    // 结束 create 方法：主题、子主题、提示词已一并返回
    }

    /**
     * GET /api/topics —— 列出全部"未软删"主题（按 createdAt 倒序）。
     *
     * 响应（JSON）：
     *   {
     *     "ok": true,
     *     "count": 5,
     *     "topics": [ {topic1}, {topic2}, ... ]
     *   }
     */
    // 映射 GET 请求到该方法
    @GetMapping
    // 定义方法，返回 Map 类型响应体
    public Map<String, Object> list() {
        // service.listAll() 已经过滤 status != 'deleted'
        // 一次性取全部未软删主题，倒序由 service 层 SQL 的 order by createdAt desc 保证
        List<Topic> all = topicService.listAll();
        // 保留字段顺序，前端按 ok / count / topics 读取
        Map<String, Object> resp = new LinkedHashMap<>();
        // 打包成功标记
        resp.put("ok", true);
        // 给前端做"共 X 个"展示
        resp.put("count", all.size());
        // 主题数组本体，Jackson 逐个序列化成 JSON 对象（Instant 字段默认输出 ISO-8601 字符串）
        resp.put("topics", all);
        // 返回列表响应
        return resp;
    // 结束 list 方法：ok / count / topics 三段式响应组装完毕
    }

    /**
     * PATCH /api/topics/{id} —— 部分更新主题（title / description）。
     *
     * 允许用户后期修改主题信息（前期可由 LLM 生成，用户随时可覆写）。
     *
     * 请求体（JSON，至少一个字段）：
     *   { "title": "新标题", "description": "新描述" }
     *
     * 响应：{ ok, topic }；找不到 → 404。
     */
    // 映射 PATCH 请求到该方法
    @PatchMapping("/{id}")
    // 定义方法，接收路径变量和请求体参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> patch(@PathVariable String id,
                                                     // 请求体：只传要改的字段，没传的字段保持原值（部分更新语义）
                                                     @RequestBody Map<String, Object> body) {
        // 先查再改：不存在直接 404，避免拿着脏对象做无意义更新
        Topic t = topicService.findById(id);
        // MyBatis selectById 查不到返回 null（不抛异常），这里显式判空
        if (t == null) {
            // 404 + 错误体：前端据此提示"主题不存在或已被删除"
            Map<String, Object> err = new LinkedHashMap<>();
            // 标记本次更新失败
            err.put("ok", false);
            // 带上 id，方便用户核对是不是点错了主题
            err.put("error", "topic not found: " + id);
            // 用 404 而不是 200：让前端拦截器能识别"资源不存在"
            return ResponseEntity.status(404).body(err);
        // 结束“主题不存在”分支：未做任何更新
        }
        // 取出可选字段；null/blank 表示不修改
        // 【业务约束】已设定（status != draft）的主题，名称锁定，不允许改名。
        // 原因：主题名参与"子主题拆分 / 抽取提示词生成 / 图视图分组"的语义锚点，
        //       改名会让历史抽取结果与新名字对不上（用户原话："已设定的主题不能删改名称，描述可以改"）。
        if (body.containsKey("title")) {
            // trim 后判空：空串视为"未传"，不触发改名也不报错
            String newTitle = String.valueOf(body.get("title")).trim();
            // 只有真的填了新名字才继续处理，空串直接跳过
            if (!newTitle.isEmpty()) {
                // 非 draft 状态锁名：绕过这个检查会导致历史抽取结果与图视图分组对不上
                if (!"draft".equals(t.getStatus())) {
                    // 用 LinkedHashMap 拼错误体，保持字段顺序
                    Map<String, Object> err = new LinkedHashMap<>();
                    // 标记失败
                    err.put("ok", false);
                    // 解释为什么不让改：已设定的主题只允许改描述
                    err.put("error", "主题已设定，名称不可修改（仅描述可改）");
                    // 400 表示请求本身不合业务约束，不是服务器错误
                    return ResponseEntity.badRequest().body(err);
                // 结束“已设定主题禁止改名”分支：请求被拒绝
                }
                // 仅内存修改；真正落库在下面 topicService.update
                t.setTitle(newTitle);
            // 结束“新标题非空”分支：空串视为未传，不改名
            }
        // 结束 title 字段处理块：未传 title 时主题名保持原样
        }
        // 描述字段是可选更新：没传就不动，传了就整段覆盖
        if (body.containsKey("description")) {
            // 描述允许空字符串（用户清空描述是合法操作）
            String newDesc = String.valueOf(body.get("description")).trim();
            // description 允许空字符串（用户清空）
            t.setDescription(newDesc);
        // 结束 description 字段处理块：允许清空为 ""
        }
        // 主题徽标：AI 重建子主题时会顺带产出 topic_icon，前端 PATCH 回来落库；
        // normalizeIcon 兜底成标题首字，防止脏值进库
        if (body.containsKey("icon")) {
            // 图标归一化：空串 / 超长 / 整段文字都会落到标题首字
            t.setIcon(com.lightrag.easygraph.client.LlmClient.normalizeIcon(
                    // 第二个参数是兜底来源：主题标题，保证返回值一定是 1 个字
                    String.valueOf(body.get("icon")), t.getTitle()));
        // 结束 icon 字段处理块：徽标已归一化为 1 个汉字
        }
        // 手动刷 updatedAt：MyBatis 若未配置自动填充，就靠这里维护"最后修改时间"
        t.setUpdatedAt(Instant.now());
        // 落库。失败后果：抛异常 → Spring 返回 500，前端提示保存失败
        topicService.update(t);
        // 拼成功响应，字段顺序 ok → topic
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记成功
        resp.put("ok", true);
        // 回传落库后的完整主题对象，前端直接用它刷新卡片
        resp.put("topic", t);
        // 200 + 响应体
        return ResponseEntity.ok(resp);
    // 结束 patch 方法：PATCH 的“部分更新”语义到此完成
    }

    /**
     * PATCH /api/topics/{topicId}/sub_topics/{subId} —— 部分更新子主题（name / description）。
     *
     * 允许用户后期改子主题名/描述。body 可只含一个字段。
     *
     * 系统子主题「其他」（is_system=TRUE）例外：
     *   - **名字锁死**，传了 name 也忽略 —— 名字是它在界面上唯一的识别标识，
     *     改了用户就认不出哪个是兜底桶（逻辑识别靠 is_system 列，但人会看名字）；
     *   - 描述允许改（用户可能想写更贴合本主题的话），不影响任何逻辑。
     *
     * 注意：改 name 不影响 lightrag sub-workspace 标签（neo4j_label 由 topicId 生成）；
     *      如果要重抽，须删子主题后重建。
     */
    // 映射 PATCH 请求到该方法
    @PatchMapping("/{topicId}/sub_topics/{subId}")
    // 定义方法，接收路径变量和请求体参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> patchSubTopic(
            // 父主题 id：只用来校验子主题归属，防止跨主题越权改数据
            @PathVariable String topicId,
            // 子主题 id：真正要改的那条记录
            @PathVariable String subId,
            // 请求体：可只含 name / description / icon 中的一个
            @RequestBody Map<String, Object> body) {
        // 查子主题并校验归属：subId 必须真的挂在 topicId 下，防止跨主题越权改数据
        SubTopic st = topicService.findSubTopicById(subId);
        // 两类异常一起判：查不到（null）或归属对不上，都按"不存在"处理
        if (st == null || !st.getTopicId().equals(topicId)) {
            // 归属不匹配按 404 处理（不暴露"存在但属于别的主题"的信息）
            Map<String, Object> err = new LinkedHashMap<>();
            // 标记失败
            err.put("ok", false);
            // 错误信息带上两个 id，方便排查是哪个参数传错了
            err.put("error", "sub_topic not found: " + subId + " under " + topicId);
            // 404 + 错误体
            return ResponseEntity.status(404).body(err);
        // 结束“子主题不存在或归属不符”分支：未做任何修改
        }
        // isSystem 判断要在改字段之前做：Boolean.TRUE.equals 同时防 null 拆箱 NPE
        boolean isSystem = Boolean.TRUE.equals(st.getIsSystem());
        // 系统子主题锁名：传了 name 也直接跳过（下面 notice 里会提示用户）
        if (body.containsKey("name") && !isSystem) {
            // 取新名字并去空白，避免把带空格的脏名字写进库
            String n = String.valueOf(body.get("name")).trim();
            // 单行 if 也要判空：空名字会让界面上出现无名子主题
            if (!n.isEmpty()) st.setName(n);
        // 结束 name 字段处理块：系统子主题在此被整体跳过
        }
        // 描述字段：允许改，包括改成空串
        if (body.containsKey("description")) {
            // 描述允许改：不影响任何逻辑判断，纯展示字段
            st.setDescription(String.valueOf(body.get("description")).trim());
        // 结束 description 字段处理块：子主题描述允许清空
        }
        // 徽标：手动改 / 重新让 LLM 改（前端有可能让用户自己挑一个字）。
        // 走 normalizeIcon 防御：空串/超长/整段文字都会落到名字首字，避免把脏值写进库
        if (body.containsKey("icon")) {
            // 先把原始图标值取出来，再交给 normalizeIcon 归一
            String rawIcon = String.valueOf(body.get("icon"));
            // 兜底来源是子主题名：保证最终一定是 1 个汉字
            st.setIcon(com.lightrag.easygraph.client.LlmClient.normalizeIcon(rawIcon, st.getName()));
        // 结束 icon 字段处理块：徽标已归一化为 1 个汉字
        }
        // 手动维护最后修改时间（库表若没配自动填充就靠这里）
        st.setUpdatedAt(Instant.now());
        // 落库；失败后果：抛异常 → 500，前端提示保存失败
        topicService.updateSubTopic(st);
        // 拼成功响应
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记成功
        resp.put("ok", true);
        // 回传更新后的子主题，前端直接替换卡片内容
        resp.put("sub_topic", st);
        // 系统子主题传了 name 时温和提示（而非报错）：告诉用户"名字没改成，描述已改"
        if (isSystem && body.containsKey("name")) {
            // notice 是软提示字段，前端用 toast 展示即可，不影响 ok=true
            resp.put("notice", "系统子主题「" + TopicService.SYSTEM_SUB_TOPIC_NAME + "」的名字不可修改，描述可以改");
        // 结束“系统子主题改名提示”分支：用 notice 软提示而非报错
        }
        // 200 + 响应体
        return ResponseEntity.ok(resp);
    // 结束 patchSubTopic 方法：子主题部分更新完成
    }

    /**
     * POST /api/topics/{topicId}/sub_topics/{subId}/suggest-description —— AI 辅助撰写子主题描述。
     *
     * 输入：{ "hint": "..." }（可选提示词）
     * 输出：{ ok, description } —— description 用作 form.sub_topic.description
     *
     * 用例：
     *   - 用户在 TopicNewView / TopicView 编辑子主题卡时，点 "✨ AI 改写"
     *   - 前端拿到 description 后再 PATCH 入库（允许用户继续微调 / 覆盖）
     */
    // 映射 POST 请求到该方法
    @PostMapping("/{topicId}/sub_topics/{subId}/suggest-description")
    // 定义方法，接收路径变量和请求体参数，返回 Map 类型响应体
    public Map<String, Object> suggestSubTopicDescription(
            // 父主题 id：用于校验归属 + 取主题标题作为 prompt 上下文
            @PathVariable String topicId,
            // 子主题 id：要写描述的那一条
            @PathVariable String subId,
            // 请求体：目前只用到 hint（可选补充要求）
            @RequestBody Map<String, Object> body) {
        // 响应容器先建好：成功和失败都往这一个对象里塞结果
        Map<String, Object> resp = new LinkedHashMap<>();
        // 整段包 try：LLM 调用与字符串拼接都可能出异常，统一兜底成 ok=false
        try {
            // 查子主题并校验归属，与 patchSubTopic 同样的防越权逻辑
            SubTopic st = topicService.findSubTopicById(subId);
            // 查不到或不属于该主题 → 直接返回错误，不调 LLM（省一次费用）
            if (st == null || !st.getTopicId().equals(topicId)) {
                // 标记失败
                resp.put("ok", false);
                // 带上两个 id，便于定位是哪个参数不对
                resp.put("error", "sub_topic not found: " + subId + " under " + topicId);
                // 提前返回，响应体已组装好
                return resp;
            // 结束“子主题不存在或不属于该主题”分支：省掉一次 LLM 调用
            }
            // 查父主题取标题：父主题可能已被删（findById 返 null），此时空标题也能生成 prompt
            Topic parent = topicService.findById(topicId);
            // 三级兜底取标题：父主题不存在 / 标题为 null 都退化成空串，避免拼出 "null"
            String topicTitle = parent == null ? "" : (parent.getTitle() == null ? "" : parent.getTitle());
            // 子主题名同样做 null 兜底
            String subName = st.getName() == null ? "" : st.getName();
            // 取可选 hint 并去空白：为空说明用户没提额外要求
            String hint = String.valueOf(body.getOrDefault("hint", "")).trim();

            // 拼子主题描述 prompt：带上主题标题做上下文，LLM 生成的描述才贴合专题整体
            String prompt = "你是一个知识图谱专题的【子主题描述撰写助手】。\n" +
                    // 交代上下文：主题名 + 子主题名，LLM 才知道在哪个语境里写
                    "主题是「" + topicTitle + "」，子主题名为「" + subName + "」。\n" +
                    // 核心指令：字数区间 + 先讲关注点再讲范围
                    "请为这个子主题写一段 60-120 字的中文描述，先讲它关注什么，再讲它的研究范围与意义。\n" +
                    // 要求段落标题
                    "要求：\n" +
                    // 要求 1：限制用词，面向非技术读者
                    "1) 用通俗中文（避免 LLM / 抽取等专业术语），让非技术读者也能懂；\n" +
                    // 要求 2：禁止前缀和空行，前端拿到即可直接展示
                    "2) 不要带前缀（如\"描述：\"）或前后空行；\n" +
                    // hint 为空就不拼第 3 条，避免出现空编号
                    (hint.isEmpty() ? "" : "3) 用户额外提示：" + hint);
            // 先给空串默认值，LLM 调用失败时不会留下 null
            String desc = "";
            // 内层 try 只包 LLM 调用，方便区分"AI 失败"和"其它未知异常"
            try {
                // 调 LLM；失败后果：只影响本次 AI 改写，不写库、不影响已有子主题数据
                desc = lightragClient.simpleLLM(prompt, 200);
            // 捕获 LLM 异常：转成 ok=false，保留用户原有描述
            } catch (Exception ex) {
                // 标记失败：前端保留原描述，提示用户手动输入
                resp.put("ok", false);
                // 带回底层异常信息
                resp.put("error", "AI 生成失败：" + ex.getMessage());
                // 提前返回
                return resp;
            // 结束 LLM 调用失败的 catch：用户原有描述保持不变
            }
            // 清洗输出：null 防御 + trim + 压缩多余换行（LLM 偶发输出空行堆叠）
            desc = desc == null ? "" : desc.trim();
            // 连续 3 个以上换行压成 2 个，避免前端卡片里出现大片空白
            desc = desc.replaceAll("\\n{3,}", "\n\n");
            // 标记成功
            resp.put("ok", true);
            // 回传描述正文
            resp.put("description", desc);
            // 回传子主题 id：前端可能同时编辑多张卡片，靠它定位写回哪一个
            resp.put("sub_topic_id", subId);
        // 外层兜底：未知异常统一转成 ok=false
        } catch (Exception e) {
            // 兜底未知异常，维持统一 ok=false 协议
            resp.put("ok", false);
            // 带回异常信息，便于排查
            resp.put("error", e.getMessage());
        // 结束外层 catch：子主题描述接口不会向调用方抛裸异常
        }
        // 统一出口：成功 / 兜底两条路径都返回同一个 resp
        return resp;
    // 结束 suggestSubTopicDescription 方法
    }

    /**
     * POST /api/topics/{topicId}/suggest-sub-topics —— AI 重生成子主题列表。
     *
     * 输入：{ "count": 3-6, "hint": "..." }
     * 输出：{ ok, topic_icon: "...", sub_topics: [{name, description, icon}, ...] }
     *
     * 与"创建主题时自动拆子主题"的差别：
     *   - 创建时拆子主题走 TopicService.create() → autoSplitWithLlm()
     *   - 本端点是用户已创建主题后想换一组子主题时调用；
     *     前端拿到 sub_topics 后用 PATCH 一个个改，或者用"重建子主题"流。
     *
     * 当前实现：直接调 lightragClient.simpleLLM（与创建时相同 prompt），不写库。
     * 写库的逻辑留给前端按需触发（PATCH /sub_topics/{id}）。
     */
    // 映射 POST 请求到该方法
    @PostMapping("/{topicId}/suggest-sub-topics")
    // 定义方法，接收路径变量和请求体参数，返回 Map 类型响应体
    public Map<String, Object> suggestSubTopicsForExisting(
            // 主题 id：先查主题拿到标题 / 描述，作为拆分 prompt 的上下文
            @PathVariable String topicId,
            // 请求体：count（想要几个）与 hint（补充要求）
            @RequestBody Map<String, Object> body) {
        // 响应容器：成功与失败共用
        Map<String, Object> resp = new LinkedHashMap<>();
        // 整段包 try：正则解析、LLM 调用都可能抛异常
        try {
            // 先查主题，404 短路：避免对不存在的主题白调一次 LLM（慢且费钱）
            Topic t = topicService.findById(topicId);
            // 主题不存在 → 返回 ok=false（本接口约定用 200 + ok 字段表达失败）
            if (t == null) {
                // 标记失败
                resp.put("ok", false);
                // 带上 id 方便排查
                resp.put("error", "topic not found: " + topicId);
                // 提前返回
                return resp;
            // 结束“主题不存在”分支：不调用 LLM
            }
            // count 解析失败回退默认 4：不让一个坏参数让整个建议流程 500
            int count = 4;
            // 解析失败直接忽略：保持默认值继续，坏参数不该让整个建议流程 500
            try { count = Integer.parseInt(String.valueOf(body.getOrDefault("count", "4"))); } catch (Exception ignore) {}
            // 钳制到 3-6：与"一个主题拆 3-6 个子主题"的产品约定一致，防 LLM 被要求拆 100 个
            count = Math.max(3, Math.min(count, 6));
            // 取可选 hint 并去空白
            String hint = String.valueOf(body.getOrDefault("hint", "")).trim();

            // 与 TopicService.autoSplitWithLlm 同样的输出契约（JSON 对象，保持两处产出一致）
            // topic_icon 一并要：主题卡片右上角徽标由 LLM 定（用户需求），创建/重建两条路都要有
            String prompt = "你是一个知识图谱专题设计助手。\n" +
                    // 给主题名作为拆分依据
                    "主题名：" + t.getTitle() + "\n" +
                    // 给主题描述；null 时用空串，避免拼出 "null" 干扰 LLM
                    "主题描述：" + (t.getDescription() == null ? "" : t.getDescription()) + "\n" +
                    // 主指令：先定徽标字，再按 count 拆子主题
                    "请先给主题定 1 个徽标字，再把该主题拆成 " + count + " 个子主题（专题内的研究方向 / 章节）。\n" +
                    // 要求段落标题
                    "要求：\n" +
                    // 要求 1：主题徽标规则（1 个汉字、禁用序数）
                    "1) topic_icon 填 1 个汉字，最能代表主题名的那个字（如\"高中物理\"→\"物\"），不要用序数；\n" +
                    // 要求 2：子主题名字数与描述字数的约束
                    "2) 子主题名简洁（4-12 字），描述 30-80 字，描述先讲关注什么再讲范围；\n" +
                    // 要求 3：避免子主题之间内容重叠
                    "3) 子主题之间覆盖尽量不重叠；\n" +
                    // 要求 4：子主题徽标规则，与主题徽标同源
                    "4) 子主题的 icon 填 1 个汉字，取该子主题最有代表性、最核心的那个字，不要用序数；\n" +
                    // hint 为空就不拼第 5 条，避免出现空编号
                    (hint.isEmpty() ? "" : "5) 用户额外提示：" + hint + "\n") +
                    // 输出格式硬约束：只要 JSON，前端才敢直接 JSON.parse
                    "最后只输出 JSON 对象：{\"topic_icon\":\"...\",\"sub_topics\":[{\"name\":\"...\",\"description\":\"...\",\"icon\":\"...\"}, ...]}，不要带任何前缀。";
            // 先给空串默认值，LLM 调用失败时不会留下 null
            String raw = "";
            // 一次性生成整组 JSON，所以 token 上限给到 800
            try { raw = lightragClient.simpleLLM(prompt, 800); } catch (Exception ex) {
                // LLM 失败：token 上限因为要生成整组 JSON；失败只影响本端点
                resp.put("ok", false);
                // 带回底层异常信息
                resp.put("error", "AI 生成失败：" + ex.getMessage());
                // 提前返回
                return resp;
            // 结束“整组 JSON 生成失败”的 catch：子主题列表保持原样
            }
            // 解析：兼容两种输出——新格式是对象 {"topic_icon":"...","sub_topics":[...]}，
            // 旧格式（LLM 不听话时）是纯数组 [...]。先试对象再退数组。
            // (?s) 让 . 匹配换行：LLM 输出的 JSON 常带换行缩进
            String src = raw == null ? "" : raw;
            // 主题徽标先置空：解析不出时后面 normalizeIcon 会用主题名首字兜底
            String topicIcon = "";
            // body2 是"只含子主题数组内容"的文本，后续用 {} 块正则逐条抠
            String body2 = src;
            // 先找最外层 {...}：匹配到说明 LLM 按新格式返回了对象
            java.util.regex.Matcher objM = java.util.regex.Pattern.compile("(?s)\\{.*\\}").matcher(src);
            // 命中对象格式的分支
            if (objM.find()) {
                // 对象格式：取 topic_icon 字段，子主题列表取对象内的 [...]
                // 整个对象文本，后续用字符串正则抠字段
                String objText = objM.group();
                // 抠出 topic_icon 的值，抠不到就返回空串
                topicIcon = jsonField(objText, "topic_icon");
                // 在对象文本里找 [...]，得到子主题数组的内容部分
                java.util.regex.Matcher arrInObj = java.util.regex.Pattern.compile("(?s)\\[(.*)\\]").matcher(objText);
                // 找到就取括号内文本，找不到就置空（后面会走 fallback）
                body2 = arrInObj.find() ? arrInObj.group(1) : "";
            // 没匹配到对象 → 按旧版纯数组格式解析
            } else {
                // 数组格式：整段就是 [...]，切片方式与旧版一致
                // 直接在全文中找 [...]
                java.util.regex.Matcher arrM = java.util.regex.Pattern.compile("(?s)\\[(.*)\\]").matcher(src);
                // 找到就取括号内文本，找不到就退回原文（后面自然走 fallback）
                body2 = arrM.find() ? arrM.group(1) : src;
            // 结束“旧版纯数组格式”的 else 分支：两种 LLM 输出格式都已归一成子主题数组文本
            }
            // 逐个 {...} 块解析，块内按字段名取值：
            // 比一条"name 在前 description 在后"的大正则稳——LLM 字段顺序不固定，
            // 而且现在多了 icon，字段顺序更不可控。
            java.util.regex.Matcher blk = java.util.regex.Pattern.compile("\\{[^{}]*\\}").matcher(body2);
            // 结果列表：每个元素是一条 {name, description, icon}
            java.util.List<java.util.Map<String, String>> out = new java.util.ArrayList<>();
            // while 循环逐个提取，最多取 count 个：防止 LLM 超发导致前端卡片溢出
            while (blk.find() && out.size() < count) {
                // 当前这一个子主题的 JSON 片段
                String obj = blk.group();
                // 取名字：名字是必填项，没有名字的条目直接丢弃
                String nm = jsonField(obj, "name");
                // 名字为空说明这块不是子主题（比如夹带的解释文字），跳过
                if (nm.isEmpty()) continue;
                // 单条结果用 LinkedHashMap：保证 name / description / icon 的输出顺序稳定
                java.util.Map<String, String> e = new LinkedHashMap<>();
                // 写入名字
                e.put("name", nm);
                // 写入描述，抠不到就是空串，前端显示空描述而不是报错
                e.put("description", jsonField(obj, "description"));
                // icon 归一 + 兜底成名字首字：前端拿到即可直接渲染，不做二次加工
                e.put("icon", com.lightrag.easygraph.client.LlmClient.normalizeIcon(jsonField(obj, "icon"), nm));
                // 收集这一条
                out.add(e);
            // 结束 while 循环：子主题条目提取完毕或已取满 count 条
            }
            // 万一 JSON 没匹配出来，至少给一个 fallback 子主题名：前端不至于渲染空列表无提示
            if (out.isEmpty()) {
                // Map.of 产出不可变 Map，字段与正常条目保持一致
                out.add(java.util.Map.of("name", "子主题1", "description", "AI 返回异常，已停在 fallback，请手动填写", "icon", "子"));
            // 结束“解析结果为空”的兜底分支：至少给前端一条可编辑的占位子主题
            }
            // 标记成功
            resp.put("ok", true);
            // 主题徽标一并返回：normalizeIcon 兜底成主题名首字，前端 PATCH /topics/{id} 落库
            resp.put("topic_icon", com.lightrag.easygraph.client.LlmClient.normalizeIcon(topicIcon, t.getTitle()));
            // 建议的子主题列表：前端渲染候选卡片，用户确认后再逐个 PATCH 落库
            resp.put("sub_topics", out);
        // 外层兜底：正则解析/LLM 调用的未知异常统一转成 ok=false
        } catch (Exception e) {
            // 兜底未知异常，统一 ok=false 协议
            resp.put("ok", false);
            // 带回异常信息，便于排查
            resp.put("error", e.getMessage());
        // 结束外层 catch：正则解析等意外异常也不会冒到 Spring 变成 500
        }
        // 统一出口：成功 / 兜底都返回同一个 resp
        return resp;
    // 结束 suggestSubTopicsForExisting 方法
    }

    /**
     * jsonField —— 从一段 JSON 对象文本里取某个字符串字段的值。
     *
     * 用于解析 LLM 返回的 {"name":"...","description":"...","icon":"..."}。
     * 没找到 / 值为空统一返 ""，由调用方决定兜底（不抛异常：LLM 输出不可全信）。
     */
    // 定义私有静态方法，从 JSON 对象文本中提取指定字段的值
    private static String jsonField(String jsonObj, String field) {
        // 用字段名动态拼正则："name"\s*:\s*"..."，只取双引号内的值
        java.util.regex.Matcher m = java.util.regex.Pattern
                // 正则本体：允许冒号两侧有空白，值是"到下一个双引号"之间的内容
                .compile("\"" + field + "\"\\s*:\\s*\"([^\"]*)\"")
                // 在该对象文本上执行匹配
                .matcher(jsonObj);
        // 找到就返回第一个捕获组并去空白，找不到返回空串（LLM 输出不可全信，不抛异常）
        return m.find() ? m.group(1).trim() : "";
    // 结束 jsonField：只负责取一个字符串字段，找不到统一返空串
    }

    // ========================================================================
    // 抽取提示词（Extract Prompt）—— 用户需求：
    //   "进入主题页能改抽取提示词…对后续抽取生效" +
    //   "关于主题抽取 prompt，应该按照 lightrag 官方示例改写，然后又占位符，
    //    这些占位符是根据主题填。主题的信息是创建时保存的，
    //    用户与 LLM 配合下得到的，如子主题、实体类型等。"
    // ------------------------------------------------------------------------
    // 数据流的三个层次（PromptProfileService 类头注释有完整版）：
    //   template  —— 骨架，带 {{...}} 占位符（topic.prompt_template）
    //   materials —— 占位符素材：实体类型 / 关系类型 / 抽取风格
    //                 （topic.entity_types + topic.entity_types_json）
    //   yml       —— 两者填充后的成品（topic.extract_prompt + 落盘给 LightRAG）
    // LightRAG 部署一次即可：成品落盘到 PROMPT_DIR/entity_type/all_topics.yml，
    // LightRAG 按 mtime 热加载，改完不用重启容器。
    // ========================================================================

    /**
     * GET /api/topics/{id}/extract_prompt —— 读该主题当前的抽取提示词（YAML 全文）。
     *
     * 响应：
     *   { ok:true, topic_id, title, yml, activated:bool }
     *
     * 说明：
     *   - 数据库有值就用数据库（用户最后一次保存的版本）
     *   - 数据库为空但归档文件在 → 用归档文件
     *   - 都没有 → 现场渲染一份默认值返回（只返回不落盘，用户点保存才落）
     */
    // 映射 GET 请求到该方法
    @GetMapping("/{id}/extract_prompt")
    // 定义方法，接收路径变量参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> getExtractPrompt(@PathVariable String id) {
        // 查主题；404 短路避免对不存在的主题做无意义的文件读取
        Topic t = topicService.findById(id);
        // 主题不存在：直接 404，用 Map.of 拼一个最小错误体
        if (t == null) {
            // 404 + {ok:false, error}
            return ResponseEntity.status(404).body(Map.of("ok", false, "error", "topic not found: " + id));
        // 结束“主题不存在”分支：省掉一次文件读取
        }
        // 读库/归档里的提示词成品；返回 null 表示从未保存过
        String yml = promptProfileService.readPrompt(id);
        // activated 标记前端 textarea 里显示的是"已激活版本"还是"草稿预览"
        boolean activated = false;
        // 没有成品：现场渲染一份默认值给前端看
        if (yml == null || yml.isBlank()) {
            // 现场渲染默认值（不落盘），让前端 textarea 不为空
            // 失败后果：renderTopic 内部已兜底，最差返回官方模板占位
            yml = promptProfileService.renderTopic(t, subTopicNames(id));
        // 库里/归档里有成品 → 走"已激活"分支
        } else {
            // 库里/归档里有 → 说明是用户确认过的版本
            // 标记为已激活，前端可显示"生效中"角标
            activated = true;
        // 结束“已有成品”分支：数据库或归档里已有用户确认过的版本
        }
        // 响应容器：字段顺序固定 ok / topic_id / title / yml / activated
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记成功
        resp.put("ok", true);
        // 回传主题 id，前端据此知道这份提示词属于谁
        resp.put("topic_id", id);
        // 回传标题，抽屉标题栏可直接用
        resp.put("title", t.getTitle());
        // YAML 全文，直接塞进 textarea
        resp.put("yml", yml);
        // activated 告诉前端 textarea 显示的是"已激活版本"还是"草稿预览"
        resp.put("activated", activated);
        // 200 + 响应体
        return ResponseEntity.ok(resp);
    // 结束 getExtractPrompt 方法：文本域所需的 YAML 与激活标记已备齐
    }

    /**
     * GET /api/topics/{id}/prompt_materials —— 读「模板 + 素材 + 填充预览」。
     *
     * 前端"主题设置 → 抽取提示词"抽屉一次拿全三样，用户可以：
     *   - 看骨架里的占位符有哪些（模板 textarea）
     *   - 编辑素材（实体类型 / 关系类型 / 抽取风格）
     *   - 实时预览填充后的成品（yml，只读 pre）
     *
     * 响应：
     *   { ok, template, entity_types, relation_types, extraction_style, language,
     *     sub_topics:[...], yml, entity_type_names:[...] }
     */
    // 映射 GET 请求到该方法
    @GetMapping("/{id}/prompt_materials")
    // 定义方法，接收路径变量参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> getPromptMaterials(@PathVariable String id) {
        // 查主题，404 短路
        Topic t = topicService.findById(id);
        // 主题不存在：直接 404，避免后面拿 null 去渲染
        if (t == null) {
            // 404 + 错误体
            return ResponseEntity.status(404).body(Map.of("ok", false, "error", "topic not found: " + id));
        // 结束“主题不存在”分支：不返回任何素材
        }
        // 取子主题名列表（{{sub_topics}} 占位符素材）；读失败已由 helper 兜底为空表
        List<String> subs = subTopicNames(id);
        // 解析 entity_types_json 里的关系类型/抽取风格/语言等素材；非法 JSON 时 helper 返回空表
        Map<String, Object> profile = parseProfile(t.getEntityTypesJson());

        // 实体类型清单：库里有就用库，没有则现场由 LLM 提炼（resolveEntityTypes 内部兜底）
        String entityTypes = promptProfileService.resolveEntityTypes(t);

        // 响应容器
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记成功
        resp.put("ok", true);
        // 回传主题 id
        resp.put("topic_id", id);
        // 回传主题标题，抽屉里展示"正在编辑哪个主题"
        resp.put("topic_title", t.getTitle());
        // 骨架：没存过就给官方模板，前端 textarea 里立刻能看到占位符
        String template = t.getPromptTemplate();
        // 库里模板为空（新建主题常见）→ 退化成官方模板，保证 textarea 有内容可改
        resp.put("template", (template == null || template.isBlank())
                // 三目第二支：直接返回内置官方模板
                ? promptProfileService.officialTemplate() : template);
        // 实体类型清单原文（多行文本），前端用大 textarea 展示
        resp.put("entity_types", entityTypes);
        // 类型名数组：给前端渲染"标签墙"，从清单文本里拆出来
        resp.put("entity_type_names", entityTypeNames(entityTypes));
        // 以下三项是占位符素材，缺省时给空串/默认值，前端表单仍可渲染
        // 关系类型素材：库里没有就给空串
        resp.put("relation_types", nzstr(profile.get("relationTypes")));
        // 抽取风格素材：库里没有就给空串
        resp.put("extraction_style", nzstr(profile.get("extractionStyle")));
        // 语言素材：默认"中文"，影响最终 prompt 里要求的输出语言
        resp.put("language", profile.getOrDefault("language", "中文"));
        // 子主题名列表：{{sub_topics}} 占位符的填充素材
        resp.put("sub_topics", subs);
        // 填充预览：用当前素材渲染，不落盘——用户点保存（PUT）才真正写库写文件
        resp.put("yml", promptProfileService.renderTopic(t, subs));
        // 200 + 响应体
        return ResponseEntity.ok(resp);
    // 结束 getPromptMaterials 方法：模板 / 素材 / 预览一次取全
    }

    /**
     * PUT /api/topics/{id}/prompt_materials —— 保存占位符素材并重新填充落盘。
     *
     * 请求体（全部可选，缺省表示"沿用现值"）：
     *   { entity_types:"...", relation_types:"...", extraction_style:"...", language:"中文" }
     *
     * 保存后后端立刻：
     *   1) 写库 topic.entity_types / entity_types_json
     *   2) 用模板填充出成品 → 写 topic.extract_prompt + 归档 {topicId}.yml
     *   3) 写激活文件 all_topics.yml（LightRAG 下次抽取就读到）
     *
     * 响应：{ ok, yml（填充后的成品）, profile }
     */
    // 映射 PUT 请求到该方法
    @PutMapping("/{id}/prompt_materials")
    // 定义方法，接收路径变量和请求体参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> putPromptMaterials(@PathVariable String id,
                                                                   // 请求体：四个素材字段都可选，缺省表示"沿用现值"
                                                                   @RequestBody Map<String, Object> body) {
        // 查主题，404 短路
        Topic t = topicService.findById(id);
        // 主题不存在：不写任何东西，直接 404
        if (t == null) {
            // 404 + 错误体
            return ResponseEntity.status(404).body(Map.of("ok", false, "error", "topic not found: " + id));
        // 结束“主题不存在”分支：素材与文件均未改动
        }
        // 写库 + 写文件都可能失败，统一在这里兜成 500
        try {
            // 保存素材 + 重新填充 + 落盘三合一（service 内部顺序完成，缺省字段沿用现值）
            // 失败后果：写库或写文件失败都会抛异常 → 走 catch 返回 500，素材保持旧版不变
            Map<String, Object> r = promptProfileService.saveMaterials(
                    // 主题 id：service 据此定位记录与归档文件
                    id,
                    // 实体类型清单：空串表示不更新
                    str(body.get("entity_types")),
                    // 关系类型清单：空串表示不更新
                    str(body.get("relation_types")),
                    // 抽取风格说明：空串表示不更新
                    str(body.get("extraction_style")),
                    // 语言：空串表示不更新
                    str(body.get("language")));
            // 响应容器
            Map<String, Object> resp = new LinkedHashMap<>();
            // 标记成功
            resp.put("ok", true);
            // 回传主题 id
            resp.put("topic_id", id);
            // 填充后的 YAML 成品，前端右栏预览可直接刷新
            resp.put("yml", r.get("yml"));
            // 最新素材快照，前端用它刷新表单，避免本地状态和库里不一致
            resp.put("profile", r.get("profile"));
            // 给用户看的一句确认文案，说明已立即生效
            resp.put("message", "素材已保存，占位符已重新填充并激活（对后续抽取立即生效，无需重启 LightRAG）");
            // 200 + 响应体
            return ResponseEntity.ok(resp);
        // 保存失败（写库或写文件异常）统一兜成 500
        } catch (Exception e) {
            // 500 + 错误体：前端提示保存失败，用户可重试；不会出现"半保存"状态由 service 保证
            return ResponseEntity.status(500).body(Map.of("ok", false, "error", "保存失败：" + e.getMessage()));
        // 结束素材保存的 catch：失败已转成 500 结构化错误体
        }
    // 结束 putPromptMaterials 方法
    }

    /**
     * PUT /api/topics/{id}/prompt_template —— 保存模板骨架并重新填充落盘。
     *
     * 请求体：{ "template": "<带 {{...}} 占位符的 YAML 骨架>" }
     *
     * 占位符清单（前后端共用同一份约定）：
     *   {{topic_title}} {{topic_description}} {{sub_topics}}
     *   {{entity_types}} {{relation_types}} {{extraction_style}} {{language}}
     *
     * LightRAG 的 {tuple_delimiter} / {completion_delimiter} 是它自己的占位符，
     * 在模板里必须**保持单花括号原样保留**，不要改写 —— 少了会让整次抽取失败。
     */
    // 映射 PUT 请求到该方法
    @PutMapping("/{id}/prompt_template")
    // 定义方法，接收路径变量和请求体参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> putPromptTemplate(@PathVariable String id,
                                                                 // 请求体：template 是带 {{...}} 占位符的 YAML 骨架
                                                                 @RequestBody Map<String, Object> body) {
        // 查主题，404 短路
        Topic t = topicService.findById(id);
        // 主题不存在：不写文件，直接 404
        if (t == null) {
            // 404 + 错误体
            return ResponseEntity.status(404).body(Map.of("ok", false, "error", "topic not found: " + id));
        // 结束“主题不存在”分支：模板与激活文件均未改动
        }
        // 写库 + 重渲染 + 写激活文件，任一步失败都走 catch
        try {
            // 保存模板骨架 → 立即用素材填充 → 落库 + 落盘激活文件（service 内完成）
            // 失败后果：模板里的 {tuple_delimiter} 等单花括号占位符被误改时 service 会原样保留；
            //          真正写失败才抛异常 → 500
            String saved = promptProfileService.saveTemplate(id, str(body.get("template")));
            // 响应容器
            Map<String, Object> resp = new LinkedHashMap<>();
            // 标记成功
            resp.put("ok", true);
            // 回传主题 id
            resp.put("topic_id", id);
            // 填充后的 YAML 成品，前端用它刷新预览
            resp.put("yml", saved);
            // 给用户看的确认文案
            resp.put("message", "模板已保存，占位符已填充并激活（对后续抽取立即生效）");
            // 200 + 响应体
            return ResponseEntity.ok(resp);
        // 模板保存 / 填充失败时兜成 500，旧模板继续生效
        } catch (Exception e) {
            // 保存失败时旧模板仍生效（文件未覆盖），前端提示用户重试
            return ResponseEntity.status(500).body(Map.of("ok", false, "error", "保存失败：" + e.getMessage()));
        // 结束模板保存的 catch：异常已转成 500，旧模板未被覆盖
        }
    // 结束 putPromptTemplate 方法
    }

    /**
     * PUT /api/topics/{id}/extract_prompt —— 保存抽取提示词，立即激活（对后续抽取生效）。
     *
     * 请求体：
     *   { "yml": "<完整 YAML 或者一段纯中文实体类型说明>" }
     *
     * 兼容两种输入：
     *   - 完整 YAML（含 entity_types_guidance:）→ 原样使用，缺 examples 自动补
     *   - 纯中文说明 → 自动包成三段式 YAML
     * 这样前端只需要一个 textarea，不必强迫用户懂 YAML。
     *
     * 响应：{ ok, yml } —— yml 是实际落盘的规范化文本，前端应回显它
     */
    // 映射 PUT 请求到该方法
    @PutMapping("/{id}/extract_prompt")
    // 定义方法，接收路径变量和请求体参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> putExtractPrompt(@PathVariable String id,
                                                                // 请求体：yml 字段是完整 YAML 或一段纯中文说明
                                                                @RequestBody Map<String, Object> body) {
        // 查主题，404 短路
        Topic t = topicService.findById(id);
        // 主题不存在：不写文件，直接 404
        if (t == null) {
            // 404 + 错误体
            return ResponseEntity.status(404).body(Map.of("ok", false, "error", "topic not found: " + id));
        // 结束“主题不存在”分支：提示词文件未改动
        }
        // 取 yml 原文：允许是完整 YAML 或纯中文说明，savePrompt 内部会规范化
        String raw = body.get("yml") == null ? "" : String.valueOf(body.get("yml"));
        // 规范化 + 写库 + 写文件，任一失败都兜成 500
        try {
            // savePrompt：规范化 + 写 topic.extract_prompt + 写归档/激活文件，保存即激活
            // 失败后果：文件写失败抛异常 → 500，旧提示词继续生效（LightRAG 读的是旧文件）
            String saved = promptProfileService.savePrompt(id, raw);
            // 响应容器
            Map<String, Object> resp = new LinkedHashMap<>();
            // 标记成功
            resp.put("ok", true);
            // 回传主题 id
            resp.put("topic_id", id);
            // 实际落盘的规范化文本，前端应回显它（用户看到的才是真正生效的内容）
            resp.put("yml", saved);
            // 说明生效范围：只影响后续上传的文档，已抽取的不变
            resp.put("message", "已保存并激活，对后续上传的文档抽取生效（已抽取的文档不受影响）");
            // 200 + 响应体
            return ResponseEntity.ok(resp);
        // 规范化或写文件失败 → 500，LightRAG 仍读旧文件
        } catch (Exception e) {
            // 500 + 错误体：前端展示具体失败原因（如磁盘只读、路径不存在）
            Map<String, Object> err = new LinkedHashMap<>();
            // 标记失败
            err.put("ok", false);
            // 带回底层异常信息
            err.put("error", "保存失败：" + e.getMessage());
            // 500 + 错误体
            return ResponseEntity.status(500).body(err);
        // 结束提示词保存的 catch：LightRAG 仍读旧文件
        }
    // 结束 putExtractPrompt 方法：保存即激活的语义到此结束
    }

    /**
     * POST /api/topics/{id}/extract_prompt/suggest —— 让 LLM 重新提炼一版实体类型清单。
     *
     * 输入：{ "hint": "可选，补充说明想看哪类实体" }
     * 输出：{ ok, guidance } —— 只是"建议文本"，不回写库
     *
     * 用法：主题页点"✨ AI 重新生成" → 把 guidance 填进 textarea → 用户确认后点保存（PUT）。
     * 之所以不直接保存：LLM 生成的内容用户可能想改，直接覆盖会破坏已调好的提示词。
     */
    // 映射 POST 请求到该方法
    @PostMapping("/{id}/extract_prompt/suggest")
    // 定义方法，接收路径变量和请求体参数，返回 Map 类型响应体
    public Map<String, Object> suggestExtractPrompt(@PathVariable String id,
                                                    // 请求体可整体省略：Spring 传 null，方法内必须做 null 判断
                                                    @RequestBody(required = false) Map<String, Object> body) {
        // 响应容器
        Map<String, Object> resp = new LinkedHashMap<>();
        // 查主题；不存在时不必调 LLM，直接短路返回
        Topic t = topicService.findById(id);
        // 主题不存在 → 返回 ok=false（本接口用 200 + ok 字段表达失败）
        if (t == null) {
            // 标记失败
            resp.put("ok", false);
            // 带上 id 方便排查
            resp.put("error", "topic not found: " + id);
                // 提前返回
                return resp;
            // 结束“主题不存在”分支：不调用 LLM
            }
        // hint 可选（body 可能整体缺省，required=false 时 Spring 传 null）
        String hint = body == null ? "" : String.valueOf(body.getOrDefault("hint", "")).trim();
        // 取主题描述做上下文；null 时用空串，避免拼出 "null"
        String desc = (t.getDescription() == null ? "" : t.getDescription());
        // 把 hint 追加到描述后面：LLM 在主题上下文里理解补充要求更准确
        if (!hint.isEmpty()) desc = desc + "\n补充要求：" + hint;
        // 调 LLM 提炼实体类型清单；只返回建议不写库——用户确认后才走 PUT 保存
        String guidance = promptProfileService.suggestGuidance(t.getTitle(), desc);
        // 标记成功
        resp.put("ok", true);
        // 回传建议文本，前端填进 textarea 等用户确认
        resp.put("guidance", guidance);
        // 返回
        return resp;
    // 结束 suggestExtractPrompt 方法：只给建议，不回写数据库
    }

    // ========================================================================
    // 子主题的增量维护 —— 用户需求："可以新增子图" + "改子图分类数量"
    // ========================================================================

    /**
     * POST /api/topics/{topicId}/sub_topics —— 手动新增一个子主题（新增子图）。
     *
     * 请求体：{ "name": "中文名", "description": "可选描述" }
     * 响应：{ ok, sub_topic, actual_count }
     *
     * 注意：新增的子主题对"后续上传的文档"生效（上传时可选中它）；
     *       已抽取的文档不会自动归到新子主题（需要用户重抽或手动改归属）。
     */
    // 映射 POST 请求到该方法
    @PostMapping("/{topicId}/sub_topics")
    // 定义方法，接收路径变量和请求体参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> addSubTopic(@PathVariable String topicId,
                                                           // 请求体：name 必填，description / icon 可选
                                                           @RequestBody Map<String, Object> body) {
        // 查主题，404 短路
        Topic t = topicService.findById(topicId);
        // 主题不存在：不能再往下挂子主题，直接 404
        if (t == null) {
            // 404 + 错误体
            return ResponseEntity.status(404).body(Map.of("ok", false, "error", "topic not found: " + topicId));
        // 结束“主题不存在”分支：未插入任何子主题
        }
        // 名字必填：子主题名是上传文档时选择归属的依据，空名会让分配流程无法进行
        String name = String.valueOf(body.getOrDefault("name", "")).trim();
        // 空名字直接 400：这是用户输入错误，不是服务端问题
        if (name.isEmpty()) {
            // 400 + 错误体
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "子主题名称不能为空"));
        // 结束“名字为空”的校验分支
        }
        // 「其他」是系统兜底子主题的专属名字（每个主题已有且不可改名/删除），
        // 不允许用户再建一个同名的，否则界面上会有两个「其他」分不清。
        if (TopicService.SYSTEM_SUB_TOPIC_NAME.equals(name)) {
            // 400 + 错误体，错误文案较长所以拆两行拼
            return ResponseEntity.badRequest().body(Map.of("ok", false,
                    // 解释为什么不能重名：系统兜底桶每个主题已自带
                    "error", "「" + name + "」是系统兜底子主题，每个主题已自带一个，不能重复添加"));
        // 结束“与系统兜底子主题重名”的校验分支
        }
        // 业务层插入（重名校验也在 service 内）；失败后果：抛异常 → 500
        SubTopic st = topicService.addSubTopic(topicId, name,
                // 描述可选：不传就是空串
                String.valueOf(body.getOrDefault("description", "")),
                // 图标可选：空串会由 service 兜底成名字首字
                String.valueOf(body.getOrDefault("icon", "")));
        // 响应容器
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记成功
        resp.put("ok", true);
        // 回传新建的子主题（含生成的 id），前端直接插入列表
        resp.put("sub_topic", st);
        // actual_count 让前端更新"共 X 个子主题"的计数，不用再发一次列表请求
        resp.put("actual_count", topicService.findSubTopicsByTopicId(topicId).size());
        // 200 + 响应体
        return ResponseEntity.ok(resp);
    // 结束 addSubTopic 方法：新增子主题并回传最新计数
    }

    /**
     * POST /api/topics/{topicId}/sub_topics/regenerate —— 把子主题数量调整到目标值。
     *
     * 请求体：{ "count": 6 }
     * 响应：{ ok, added:[SubTopic], removed:[名], actual_count }
     *
     * 行为（详见 TopicService.adjustSubTopicCount 注释）：
     *   - 变多：LLM 补几条不重名的新子主题
     *   - 变少：从尾部删，且**跳过有文档的子主题**（保护数据）
     * 所以 actual_count 可能大于 count，前端应如实展示并提示原因。
     */
    // 映射 POST 请求到该方法
    @PostMapping("/{topicId}/sub_topics/regenerate")
    // 定义方法，接收路径变量和请求体参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> regenerateSubTopics(@PathVariable String topicId,
                                                                   // 请求体：count 是目标数量（必须是整数）
                                                                   @RequestBody Map<String, Object> body) {
        // 查主题，404 短路
        Topic t = topicService.findById(topicId);
        // 主题不存在：不调 LLM，直接 404
        if (t == null) {
            // 404 + 错误体
            return ResponseEntity.status(404).body(Map.of("ok", false, "error", "topic not found: " + topicId));
        // 结束“主题不存在”分支：子主题数量未做任何调整
        }
        // count 必须是整数：解析失败按 400 处理而不是默认值（数量调整是显式操作，猜默认值危险）
        int count;
        // 解析请求里的 count；非数字会抛 NumberFormatException，由下面 catch 转成 400
        try {
            // body 里没传 count 时按 4 处理
            count = Integer.parseInt(String.valueOf(body.getOrDefault("count", "4")));
        // 解析失败 → 400，本方法不吞坏参数
        } catch (Exception e) {
            // 400：参数格式不对，直接告诉前端"必须是整数"
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "count 必须是整数"));
        // 结束 count 解析的 catch：坏参数在此被拦下
        }
        // 委托 service：变多走 LLM 补条目，变少从尾部删（跳过有文档的子主题保护数据）
        // 失败后果：LLM 补条失败抛异常 → 500，已有子主题不受影响
        Map<String, Object> result = topicService.adjustSubTopicCount(topicId, count);
        // 响应容器
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记成功
        resp.put("ok", true);
        // 新增的子主题列表（可能为空）
        resp.put("added", result.get("added"));
        // 被删除的子主题名列表（可能为空）
        resp.put("removed", result.get("removed"));
        // 实际数量：可能大于目标值（有文档的子主题被跳过删除）
        resp.put("actual_count", result.get("actual"));
        // 返回全量子主题列表：前端直接替换渲染，省一次列表请求
        resp.put("sub_topics", topicService.findSubTopicsByTopicId(topicId));
        // 200 + 响应体
        return ResponseEntity.ok(resp);
    // 结束 regenerateSubTopics 方法：增删结果与最新列表一并返回
    }

    /**
     * GET /api/topics/{id} —— 单主题详情（含 sub_topics）。
     *
     * 找不到时返 404（ResponseEntity.status(404)）+ 错误体。
     * 找到时返 200 + topic + sub_topics。
     */
    // 映射 GET 请求到该方法
    @GetMapping("/{id}")
    // 定义方法，接收路径变量参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> get(@PathVariable String id) {
        // 调 service 查；MyBatis selectById，查不到返回 null（不抛异常）
        Topic t = topicService.findById(id);
        // 404 路径：找不到
        if (t == null) {
            // 错误体用 LinkedHashMap 保证字段顺序
            Map<String, Object> err = new LinkedHashMap<>();
            // 标记失败
            err.put("ok", false);
            // 带上 id 方便排查
            err.put("error", "topic not found: " + id);
            // ResponseEntity.status(404).body(...)
            return ResponseEntity.status(404).body(err);
        // 结束“主题不存在”分支：详情与子主题都不会返回
        }
        // 200 路径：找到 —— 顺带把子主题列表一起带回，省前端一次 /sub_topics 请求
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记成功
        resp.put("ok", true);
        // 主题本体
        resp.put("topic", t);
        // 子主题列表：详情页左侧目录直接渲染
        resp.put("sub_topics", topicService.findSubTopicsByTopicId(id));
        // status 200 简写
        return ResponseEntity.ok(resp);
    // 结束 get 方法：单主题详情与子主题列表一次返回
    }

    /**
     * DELETE /api/topics/{id} —— 软删除（status='deleted' + deleted_at=now）。
     *
     * 找不到时返 404 + 错误体；找到并软删成功返 200 + ok=true。
     */
    // 映射 DELETE 请求到该方法
    @DeleteMapping("/{id}")
    // 定义方法，接收路径变量参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        // service.softDelete 返 boolean：软删（status='deleted'）而非物理删，保留数据可恢复
        boolean ok = topicService.softDelete(id);
        // 404：softDelete 内部 update 影响 0 行说明记录不存在
        if (!ok) {
            // 先设状态码 404，再链式挂响应体
            return ResponseEntity.status(404)
                    // Map.of 是 JDK 不可变 Map
                    .body(Map.of("ok", false, "error", "not found"));
        // 结束“软删影响 0 行”的分支：记录不存在
        }
        // 200：软删成功。关联的子主题/文档由 service 层决定是否级联处理
        return ResponseEntity.ok(Map.of("ok", true));
    // 结束 delete 方法：软删语义（可恢复）而非物理删除
    }

    /**
     * GET /api/topics/{id}/sub_topics —— 单独列子主题。
     *
     * 响应（JSON）：
     *   {
     *     "ok": true,
     *     "count": 5,
     *     "sub_topics": [ ... ]
     *   }
     */
    // 映射 GET 请求到该方法
    @GetMapping("/{id}/sub_topics")
    // 定义方法，接收路径变量参数，返回 ResponseEntity 包装的响应体
    public ResponseEntity<Map<String, Object>> listSubTopics(@PathVariable String id) {
        // 按topicId查子主题（含系统兜底"其他"）；主题不存在时也返回空表而非 404（宽松语义）
        List<SubTopic> subs = topicService.findSubTopicsByTopicId(id);
        // 响应容器
        Map<String, Object> resp = new LinkedHashMap<>();
        // 标记成功
        resp.put("ok", true);
        // 数量：前端用来显示"共 X 个子主题"
        resp.put("count", subs.size());
        // 子主题数组
        resp.put("sub_topics", subs);
        // 200 + 响应体
        return ResponseEntity.ok(resp);
    // 结束 listSubTopics 方法：宽松语义，主题不存在也返回空数组
    }

    // ========================================================================
    // 提示词相关的小工具
    // ========================================================================

    /**
     * 某主题的子主题名列表（喂给 {{sub_topics}} 占位符）。
     *
     * 读失败时返回空表而不是抛异常：提示词渲染是辅助功能，
     * 不该因为子主题表的一次抖动就让整个设置抽屉打不开。
     */
    // 定义私有方法，获取某主题的子主题名列表
    private List<String> subTopicNames(String topicId) {
        // 初始空表：即使后面异常也返回有效对象，调用方不用判 null
        List<String> names = new java.util.ArrayList<>();
        // 查库可能失败（连接抖动），包一层 try 保证辅助功能不炸
        try {
            // 遍历子主题取名字；过滤 null/blank：空名字进占位符会渲染成空行干扰 LightRAG
            for (SubTopic st : topicService.findSubTopicsByTopicId(topicId)) {
                // 只收集有名字的：空名字会让 {{sub_topics}} 里出现空行
                if (st.getName() != null && !st.getName().isBlank()) {
                    // 收集这条名字
                    names.add(st.getName());
                // 结束“名字有效则收集”的判断块
                }
            // 结束子主题遍历循环
            }
        // 查库异常：降级为空表，不让提示词渲染整体失败
        } catch (Exception e) {
            // 清空返回：提示词渲染是辅助功能，不该因为子主题表抖动让设置抽屉打不开
            names.clear();
        // 结束查库失败的 catch：names 已被清空成有效空表
        }
        // 返回名字列表（可能为空表）
        return names;
    // 结束 subTopicNames 方法：异常也返回有效空表
    }

    /** 解析 topic.entity_types_json（非法 JSON 时返回空表）。 */
    // 定义私有方法，解析 JSON 字符串为 Map
    private Map<String, Object> parseProfile(String json) {
        // 结果容器：即使解析失败也返回空表，调用方无需判 null
        Map<String, Object> out = new LinkedHashMap<>();
        // 空串/null 直接返回空表：老数据该列可能尚未填充
        if (json == null || json.isBlank()) return out;
        // 反序列化可能抛 JsonProcessingException，统一吞掉降级成空表
        try {
            // Jackson 泛型反序列化：readValue 到 Map.class（擦除后是 Map<Object,Object>）
            Object o = PROFILE_JSON.readValue(json, Map.class);
            // instanceof 模式匹配 + key 统一转 String：JSON key 恒为字符串，此处防御性归一
            if (o instanceof Map<?, ?> m) {
                // 逐条拷进 LinkedHashMap：保持 JSON 里的原始字段顺序
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    // key 统一 String.valueOf，value 原样保留（可能是 String / List / Map）
                    out.put(String.valueOf(e.getKey()), e.getValue());
                // 结束 entrySet 遍历循环
                }
            // 结束 instanceof 判断块：o 不是 Map 时直接跳过拷贝
            }
        // 非法 JSON 不影响主流程：吞掉异常，返回已解析部分（这里即空表）
        } catch (Exception ignored) {
            // 非法 JSON 静默降级为空表：提示词渲染是只读展示，坏数据不该让接口 500
        }
        // 返回解析结果（可能是空表）
        return out;
    // 结束 parseProfile 方法：非法 JSON 也返回有效空表
    }

    /** Object → String（null → 空串）。 */
    // 定义私有静态方法，将 Object 转换为 String（null 返回空串）
    private static String nzstr(Object v) {
        // 三目替代 String.valueOf(v) 是因为后者对 null 输出 "null" 字符串会污染前端展示
        return v == null ? "" : String.valueOf(v);
    // 结束 nzstr：null → 空串，其它值走 String.valueOf
    }

    /** body 取值 → String（null → 空串，空串表示"沿用现值"）。 */
    // 定义私有静态方法，将 Object 转换为 String（null 返回空串）
    private static String str(Object v) {
        // 同 nzstr；与 PUT 保存语义绑定：空串传给 service 表示"不更新该素材"
        return v == null ? "" : String.valueOf(v);
    // 结束 str：请求体字段转字符串的统一入口
    }

    /**
     * 把「- 类型名：说明」的清单拆成类型名数组（前端渲染成标签墙）。
     *
     * 纯展示用途，拆不出来就跳过那一行，不影响主流程。
     */
    // 定义私有静态方法，从实体类型清单中提取类型名数组
    private static List<String> entityTypeNames(String guidance) {
        // 结果容器：装拆出来的类型名
        List<String> out = new java.util.ArrayList<>();
        // 空清单直接返回：前端拿到空数组渲染空标签墙即可
        if (guidance == null || guidance.isBlank()) return out;
        // 统一换行符后逐行解析：Windows 文件可能带 \r\n，不统一会残留 \r 干扰判断
        for (String raw : guidance.replace("\r\n", "\n").split("\n")) {
            // 当前行去掉首尾空白
            String line = raw.trim();
            // 空行跳过：清单里常用空行分隔
            if (line.isEmpty()) continue;
            // 剥掉列表符号（- / • / *）：LLM 输出的清单风格不统一，兼容三种常见前缀
            if (line.startsWith("-") || line.startsWith("•") || line.startsWith("*")) {
                // 去掉首字符后再 trim，得到"类型名：说明"本体
                line = line.substring(1).trim();
            // 结束“剥掉列表符号”的判断块
            }
            // 再判一次空：剥符号后可能只剩空串（如单独一个 "-"）
            if (line.isEmpty()) continue;
            // 冒号前段是类型名：中英文冒号都支持（LLM 两种都可能输出）
            int colon = line.indexOf('：');
            // 中文冒号没找到就再找英文冒号
            if (colon < 0) colon = line.indexOf(':');
            // 找到冒号就截取前半段；没找到说明整行就是类型名
            if (colon > 0) line = line.substring(0, colon).trim();
            // 再判一次空：剥符号后可能剩空串
            if (!line.isEmpty()) out.add(line);
        // 结束逐行解析循环：类型名已全部收集
        }
        // 返回类型名数组，前端渲染成标签墙
        return out;
    // 结束 entityTypeNames 方法
    }
// 结束 TopicController 类：主题 / 子主题相关的全部 HTTP 入口
}
