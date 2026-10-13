package com.lightrag.v4.controller;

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

// SubTopic —— 子主题实体（一个 Topic 拆出 3-6 个 SubTopic，每个对应一个 LightRAG 子容器）
import com.lightrag.v4.domain.SubTopic;
// Topic —— 主题实体（用户级）
import com.lightrag.v4.domain.Topic;
// TopicService —— 业务逻辑层：负责创建主题 + 调 LLM 自动拆子主题 + 事务管理
import com.lightrag.v4.service.topic.TopicService;
// PromptProfileService —— 主题级 prompt 生成 + 重启 LightRAG
import com.lightrag.v4.service.topic.PromptProfileService;
// LightRagOccupancyService —— LightRAG 占用状态（写接口拒绝/读图不受影响）
import com.lightrag.v4.client.LightRagOccupancyService;
// ResponseEntity —— 包装 HTTP 响应（可同时控制 status code + headers + body）
//   用它可在异常时返 400/404/500，正常时返 200
import org.springframework.http.ResponseEntity;
// 通配导入 web.bind.annotation 下面的所有常用注解：
//   @RestController = @Controller + @ResponseBody（自动 JSON 序列化）
//   @RequestMapping 类级路径；@GetMapping / @PostMapping / @DeleteMapping / @PatchMapping 方法级
//   @PathVariable 路径段；@RequestBody JSON body；@RequestParam URL 参数
import org.springframework.web.bind.annotation.*;

// LinkedHashMap —— 保留插入顺序的 HashMap（保证响应 JSON 字段顺序稳定，便于调试）
import java.util.LinkedHashMap;
// List —— java.util.List 接口（按顺序存元素）
import java.util.List;
// Map —— 键值对映射（构造 JSON 响应体）
import java.util.Map;

/**
 * 主题 / 子主题 CRUD 入口。
 *
 * 一句话总结：所有"主题"相关的 HTTP 接口都在这个 controller 里。
 */
@RestController
@RequestMapping("/api/topics")
public class TopicController {

    // 业务逻辑委托给 service（不直接操作 mapper）
    private final TopicService topicService;
    private final PromptProfileService promptProfileService;
    private final LightRagOccupancyService occupancy;
    // AI 辅助撰写专题描述（用户最新要求："用户自定义 + LLM 辅助"）
    private final com.lightrag.v4.client.LightRagClient lightragClient;

    /**
     * 构造器注入。Spring 启动时自动传 TopicService 实例进来。
     */
    public TopicController(TopicService topicService,
                          PromptProfileService promptProfileService,
                          LightRagOccupancyService occupancy,
                          com.lightrag.v4.client.LightRagClient lightragClient) {
        // final 字段必须在构造器里赋值一次
        this.topicService = topicService;
        this.promptProfileService = promptProfileService;
        this.occupancy = occupancy;
        this.lightragClient = lightragClient;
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
    @PostMapping("/suggest-description")
    public Map<String, Object> suggestDescription(@RequestBody Map<String, Object> body) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            String title = String.valueOf(body.getOrDefault("title", "")).trim();
            String hint = String.valueOf(body.getOrDefault("hint", "")).trim();
            if (title.isEmpty()) {
                resp.put("ok", false);
                resp.put("error", "标题不能为空");
                return resp;
            }
            String prompt = "请为一个名为「" + title + "」的知识图谱专题撰写简短描述。\n" +
                    "要求：\n" +
                    "1) 80-160 字之间，先讲它关注什么主题，再讲它的研究范围与意义；\n" +
                    "2) 用通俗中文（避免 LLM / 抽取等专业术语），让非技术读者也能懂；\n" +
                    (hint.isEmpty() ? "" : "3) 用户额外提示：" + hint + "\n") +
                    "请直接返回描述正文，不要带任何前缀（如\"描述：\"）或前后空行。";
            String desc = "";
            try {
                desc = lightragClient.simpleLLM(prompt, 200);
            } catch (Exception ex) {
                resp.put("ok", false);
                resp.put("error", "AI 生成失败：" + ex.getMessage());
                return resp;
            }
            desc = desc == null ? "" : desc.trim();
            // 去掉可能的多余换行（保留段间单换行）
            desc = desc.replaceAll("\\n{3,}", "\n\n");
            resp.put("ok", true);
            resp.put("description", desc);
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }

    /**
     * POST /api/topics —— 创建主题（自动调 LLM 拆子主题）。
     *
     * 请求体（JSON）：
     *   {
     *     "title": "苏轼《惠州一绝》与荔枝文化",
     *     "description": "围绕荔枝文化的宋诗研究专题",
     *     "sub_topic_strategy": "llm_auto"     // llm_auto | user_defined
     *   }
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
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        // body.getOrDefault(key, default) —— key 不存在时返 default
        // Object 强转 String：Map 反序列化默认 value 是 String
        String title = (String) body.getOrDefault("title", "");
        String description = (String) body.getOrDefault("description", "");
        String strategy = (String) body.getOrDefault("sub_topic_strategy", "llm_auto");

        // ===== 占用 LightRAG =====
        // 创建主题需要重启 LightRAG → 占用期间拒绝其它写操作
        // 占着超时 60s（即使卡死也不会无限阻塞）
        if (!occupancy.tryAcquire("create_topic", "user", 60)) {
            Map<String, Object> busy = new LinkedHashMap<>();
            busy.put("ok", false);
            busy.put("error", "LightRAG 正在被其它操作占用（创建主题 / 重启 prompt），请稍后再试");
            busy.put("current", occupancy.currentBusy());
            return busy;
        }
        try {
            // ===== 1) 业务层创建主题 =====
            Topic t = topicService.create(title, description, strategy);

            // ===== 2) 生成专属 prompt + 写文件 + 重启 LightRAG =====
            // 这里可能耗时（LLM 调用 + 文件 IO），已经在占用期内
            String promptFile = null;
            try {
                promptFile = promptProfileService.applyAndRestart(t.getId(), t.getTitle(), t.getDescription());
            } catch (Exception pe) {
                // prompt 生成失败不阻断主题创建；只 warn
                System.err.println("[TopicController] prompt 生成失败（不影响主题创建）：" + pe.getMessage());
            }

            // LinkedHashMap 保留插入顺序：ok / topic / sub_topics
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("ok", true);
            resp.put("topic", t);                                          // Spring 会序列化成 JSON
            resp.put("sub_topics", topicService.findSubTopicsByTopicId(t.getId()));
            if (promptFile != null) {
                resp.put("promptFile", promptFile);
            }
            return resp;
        } finally {
            // ===== 释放占用 =====
            occupancy.release();
        }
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
    @GetMapping
    public Map<String, Object> list() {
        // service.listAll() 已经过滤 status != 'deleted'
        List<Topic> all = topicService.listAll();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("count", all.size());     // 给前端做"共 X 个"展示
        resp.put("topics", all);
        return resp;
    }

    /**
     * GET /api/topics/{id} —— 单主题详情（含 sub_topics）。
     *
     * 找不到时返 404（ResponseEntity.status(404)）+ 错误体。
     * 找到时返 200 + topic + sub_topics。
     */
    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String id) {
        // 调 service 查
        Topic t = topicService.findById(id);
        // 404 路径：找不到
        if (t == null) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("ok", false);
            err.put("error", "topic not found: " + id);
            // ResponseEntity.status(404).body(...)
            return ResponseEntity.status(404).body(err);
        }
        // 200 路径：找到
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("topic", t);
        resp.put("sub_topics", topicService.findSubTopicsByTopicId(id));
        return ResponseEntity.ok(resp);   // status 200 简写
    }

    /**
     * DELETE /api/topics/{id} —— 软删除（status='deleted' + deleted_at=now）。
     *
     * 找不到时返 404 + 错误体；找到并软删成功返 200 + ok=true。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        // service.softDelete 返 boolean
        boolean ok = topicService.softDelete(id);
        // 404
        if (!ok) {
            return ResponseEntity.status(404)
                    .body(Map.of("ok", false, "error", "not found"));   // Map.of 是 JDK 不可变 Map
        }
        // 200
        return ResponseEntity.ok(Map.of("ok", true));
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
    @GetMapping("/{id}/sub_topics")
    public ResponseEntity<Map<String, Object>> listSubTopics(@PathVariable String id) {
        List<SubTopic> subs = topicService.findSubTopicsByTopicId(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("count", subs.size());
        resp.put("sub_topics", subs);
        return ResponseEntity.ok(resp);
    }
}
