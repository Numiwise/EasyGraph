package com.lightrag.v4.controller;

/*
 * ============================================================================
 * TopicController —— 主题 + 子主题的 CRUD 接口
 * ============================================================================
 *
 * 这是 V4 业务上"最忙"的一个 controller。它负责把"主题/子主题"这两张表
 * （MyBatis-Plus + H2）的 CRUD 暴露成 HTTP 接口。
 *
 * ----------------------------------------------------------------------------
 * 业务背景（为什么要这一层？）
 * ----------------------------------------------------------------------------
 * 所谓"主题"，是用户（一般是教师/资料员）要维护的一个大目录。打个比方：
 *   - "苏轼《惠州一绝》与荔枝文化" 是一个主题
 *   - 它会拆成 3-6 个子主题：
 *       《惠州一绝》文本解析 / 苏轼贬谪背景 / 荔枝的文化意涵 / 岭南风物 / 文学意象
 *   - 用户（学生/读者）进来后，对某个子主题发问 → 走 RAG 检索
 *
 * 所以主题/子主题这里是"配置层 / 路由层"，直接决定你的 LLM 检索会查哪一段。
 *
 * ----------------------------------------------------------------------------
 * 几个 Spring 概念（给初学者）
 * ----------------------------------------------------------------------------
 *
 * (1) @Autowired / 构造器注入
 *     这里我们用"构造器注入"。Spring 会扫描到 TopicController 需要
 *     一个 TopicService，就自动从 IOC 容器里把那个 Service 实例拿来传进来。
 *     你不用自己写"new TopicService()"。
 *
 * (2) @RequestMapping + @GetMapping / @PostMapping / @DeleteMapping
 *     与 HealthController 一样。HTTP 方法 + 路径。
 *
 * (3) @PathVariable
 *     路径里的 {id} 变量会绑定到这里声明的方法参数。
 *     例如 GET /api/topics/t_123  →  id="t_123"
 *
 * (4) @RequestBody
 *     表示 HTTP 请求 body 是 JSON，Spring 会自动反序列化成方法参数（本例的 Map<String, Object> body）。
 *     如果前端忘了写 Content-Type: application/json，后端会返 415。
 *
 * (5) ResponseEntity<?>
 *     比直接返回对象多一层控制：可以设 HTTP 状态码（200 / 404 / 500）。
 *     比如传了一个不存在的 id → 我们返 404 + 一个 JSON 错误体：
 *         return ResponseEntity.status(404).body(Map.of("ok", false, ...));
 *     直接 return Map 时默认 200，不容易表达"找不到"。
 *
 * (6) ResponseEntity.ok(...) 是个简写，等价于 .status(200).body(...)。
 *
 * (7) try { ... } catch 异常路径
 *     Service / Mapper 抛的异常一路冒泡过来，Spring 默认会返 500 + 一段栈追踪 JSON。
 *     这里没用 @ExceptionHandler，集中处理；如果你以后想做"统一错误格式"，可以加。
 *
 * ----------------------------------------------------------------------------
 * 接口一览
 * ----------------------------------------------------------------------------
 *
 * POST   /api/topics
 *   创建主题并自动拆子主题（LLM 调用）
 *   body: { "title": "...", "description": "...", "sub_topic_strategy": "llm_auto" }
 *
 * GET    /api/topics
 *   列所有未软删的主题
 *   返回: { ok, count, topics[] }
 *
 * GET    /api/topics/{id}
 *   拿一个主题的详细信息（含 sub_topics 数组）
 *   404 if not found
 *
 * GET    /api/topics/{id}/sub_topics
 *   只列这个主题的子主题
 *
 * DELETE /api/topics/{id}
 *   软删除（status="deleted"，将来可恢复）
 *
 * ============================================================================
 */

import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.service.topic.TopicService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 主题 / 子主题 CRUD 入口。
 *
 * 业务上：教师点击"新建主题"，前端打这个 controller；
 *         教师在主题页查 sub_topics，也打这个 controller。
 */
@RestController
@RequestMapping("/api/topics")
public class TopicController {

    private final TopicService topicService;

    /**
     * 构造器注入。Spring 看到 TopicController 需要 TopicService，
     * 就从 IOC 容器里把已经存在的那个 TopicService 实例传进来。
     * 你没在代码里 new，但 Spring 帮你做了。
     */
    public TopicController(TopicService topicService) {
        this.topicService = topicService;
    }

    /**
     * POST /api/topics —— 创建主题。
     *
     * 业务：
     *   1. 在 H2 topic 表里插一行
     *   2. 调用 LLM（langchain4j OpenAI 兼容），让 LLM 拆 3-6 个子主题
     *   3. 在 H2 sub_topic 表里插子主题
     *   4. 返回 {topic, sub_topics}
     *
     * 注意 sub_topic_strategy 字段：当前只支持 "llm_auto"。
     * 写 "user_defined" 时也会走 LLM 路径（user_defined 是给未来手动写准备的，目前还没启用 UI）。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        // body 形如：{"title":"...","description":"...","sub_topic_strategy":"llm_auto"}
        String title = (String) body.getOrDefault("title", "");
        String description = (String) body.getOrDefault("description", "");
        String strategy = (String) body.getOrDefault("sub_topic_strategy", "llm_auto");

        // Service 内部会用 @Transactional 包住"插 topic + 拆子主题 + 插 sub_topics"
        // 任何一个步骤失败都回滚整笔
        Topic t = topicService.create(title, description, strategy);

        // 返回里同时塞入"主题对象"和"它的子主题数组"
        // 前端通常用 'topic' 显示卡片，用 'sub_topics' 弹卡片"查看子主题"
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("topic", t);
        resp.put("sub_topics", topicService.findSubTopicsByTopicId(t.getId()));
        return resp;
    }

    /**
     * GET /api/topics —— 列出全部"未删"主题。
     *
     * Service 里已经按 createdAt 倒序排好了，前端拿到就能直接渲染。
     */
    @GetMapping
    public Map<String, Object> list() {
        List<Topic> all = topicService.listAll();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("count", all.size());
        resp.put("topics", all);
        return resp;
    }

    /**
     * GET /api/topics/{id} —— 单个主题详情。
     *
     * 用 ResponseEntity 是为了表达 404：没找到时 status 设为 404，
     * body 仍带 ok=false + error message，便于前端识别。
     */
    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String id) {
        // id 从 URL 路径里取（Spring 自动绑定）
        Topic t = topicService.findById(id);
        if (t == null) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("ok", false);
            err.put("error", "topic not found: " + id);
            // status(404) 比单纯 return Map 多给了"语义"：HTTP 层就能告诉客户端"找不到"
            return ResponseEntity.status(404).body(err);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("topic", t);
        resp.put("sub_topics", topicService.findSubTopicsByTopicId(id));
        return ResponseEntity.ok(resp);
    }

    /**
     * DELETE /api/topics/{id} —— 软删除。
     *
     * 业务：把 status 字段写成 "deleted"，deleted_at 写当前时间。
     * 数据其实还在表里，将来想做"回收站 / 恢复"还可以读回来。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        boolean ok = topicService.softDelete(id);
        if (!ok) {
            // 找不到时也返 404
            return ResponseEntity.status(404).body(Map.of("ok", false, "error", "not found"));
        }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /**
     * GET /api/topics/{id}/sub_topics —— 只列出这个主题的子主题。
     *
     * 这个接口主要是给前端"主题详情页"用的，比 list+filter 节约。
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
