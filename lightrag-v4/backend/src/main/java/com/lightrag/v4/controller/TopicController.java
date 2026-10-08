package com.lightrag.v4.controller;

import com.lightrag.v4.domain.SubTopic;
import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.service.topic.TopicService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Topic CRUD（v1.1 持久化版：topic / sub_topic 两表都存 H2）。
 *
 * 端点：
 *   POST   /api/topics            创建主题
 *   GET    /api/topics            列表
 *   GET    /api/topics/{id}       详情（含 sub_topics）
 *   DELETE /api/topics/{id}       软删除
 *   GET    /api/topics/{id}/sub_topics  单独列子主题
 */
@RestController
@RequestMapping("/api/topics")
public class TopicController {

    private final TopicService topicService;

    public TopicController(TopicService topicService) {
        this.topicService = topicService;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        String title = (String) body.getOrDefault("title", "");
        String description = (String) body.getOrDefault("description", "");
        String strategy = (String) body.getOrDefault("sub_topic_strategy", "llm_auto");
        Topic t = topicService.create(title, description, strategy);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("topic", t);
        resp.put("sub_topics", topicService.findSubTopicsByTopicId(t.getId()));
        return resp;
    }

    @GetMapping
    public Map<String, Object> list() {
        List<Topic> all = topicService.listAll();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("count", all.size());
        resp.put("topics", all);
        return resp;
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String id) {
        Topic t = topicService.findById(id);
        if (t == null) {
            return ResponseEntity.status(404)
                    .body(Map.of("ok", false, "error", "topic not found: " + id));
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("topic", t);
        resp.put("sub_topics", topicService.findSubTopicsByTopicId(id));
        return ResponseEntity.ok(resp);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        boolean ok = topicService.softDelete(id);
        if (!ok) return ResponseEntity.status(404).body(Map.of("ok", false, "error", "not found"));
        return ResponseEntity.ok(Map.of("ok", true));
    }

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