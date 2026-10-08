package com.lightrag.v4.controller;

import com.lightrag.v4.domain.Topic;
import com.lightrag.v4.service.topic.TopicService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Topic CRUD demo（v1.0 内存版）。
 *
 * 端点：
 *   POST /api/topics         创建主题
 *   GET  /api/topics         列表
 *   GET  /api/topics/{id}    详情
 *   DELETE /api/topics/{id}  软删除
 *   POST /api/topics/{id}/sub_topics  添加子主题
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
        return Map.of("ok", true, "topic", t);
    }

    @GetMapping
    public Map<String, Object> list() {
        List<Topic> all = topicService.listAll();
        return Map.of("ok", true, "count", all.size(), "topics", all);
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String id) {
        return topicService.findById(id)
                .map(t -> ResponseEntity.ok(Map.of("ok", true, "topic", t)))
                .orElseGet(() -> ResponseEntity.status(404)
                        .body(Map.of("ok", false, "error", "topic not found: " + id)));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        boolean ok = topicService.softDelete(id);
        if (!ok) return ResponseEntity.status(404).body(Map.of("ok", false, "error", "not found"));
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/{id}/sub_topics")
    public ResponseEntity<Map<String, Object>> addSub(@PathVariable String id,
                                                    @RequestBody Map<String, Object> body) {
        String name = (String) body.getOrDefault("name", "");
        String description = (String) body.getOrDefault("description", "");
        Topic t = topicService.addSubTopic(id, name, description);
        if (t == null) {
            return ResponseEntity.status(404).body(Map.of("ok", false, "error", "topic not found"));
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("topic", t);
        resp.put("added_sub_topic", t.getSubTopics().get(t.getSubTopics().size() - 1));
        return ResponseEntity.ok(resp);
    }
}