package com.lightrag.v4.controller;

/*
 * ============================================================================
 * ConversationController —— "/api/conversations/*" 会话管理 API（V4 新增）
 * ============================================================================
 *
 * 一句话：服务端持久化会话 + 前端会话侧栏展示 + 摘要手动触发。
 *
 * 端点：
 *   GET    /api/conversations?topicId=xxx          列主题的全部会话
 *   POST   /api/conversations                      创建会话（含 getOrCreate 语义）
 *                                                   body: {topicId, subTopicId, title, memoryTurns, conversationId(可空)}
 *   PATCH  /api/conversations/{id}                 重命名
 *                                                   body: {title}
 *   POST   /api/conversations/{id}/archive         归档
 *   POST   /api/conversations/{id}/summarize       手动触发摘要
 *   GET    /api/conversations/{id}/messages        列该会话的所有消息（按 position ASC）
 *   DELETE /api/conversations/{id}                 归档（软删当前=archive）
 *
 * ============================================================================
 */

import com.lightrag.v4.domain.Conversation;
import com.lightrag.v4.domain.Message;
import com.lightrag.v4.repository.mapper.MessageMapper;
import com.lightrag.v4.service.conversation.ConversationService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话管理 API。
 */
@RestController
@RequestMapping("/api/conversations")
public class ConversationController {

    private final ConversationService service;
    private final MessageMapper messageMapper;

    public ConversationController(ConversationService service, MessageMapper messageMapper) {
        this.service = service;
        this.messageMapper = messageMapper;
    }

    /**
     * GET /api/conversations?topicId=xxx —— 列主题的所有会话。
     */
    @GetMapping
    public Map<String, Object> list(@RequestParam String topicId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        List<Conversation> list = service.listByTopic(topicId);
        resp.put("ok", true);
        resp.put("conversations", list);
        resp.put("count", list == null ? 0 : list.size());
        return resp;
    }

    /**
     * POST /api/conversations —— 创建或获取会话。
     *
     * body:
     *   conversationId   —— 若存在则直接返；NULL/不存在则新建
     *   topicId           —— 必填
     *   subTopicId        —— 可空
     *   title             —— 会话标题
     *   memoryTurns       —— 记忆轮数（默认 12）
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        Map<String, Object> resp = new LinkedHashMap<>();
        String topicId = (String) body.get("topicId");
        if (topicId == null || topicId.isBlank()) {
            resp.put("ok", false);
            resp.put("error", "topicId 必填");
            return resp;
        }
        String conversationId = (String) body.get("conversationId");
        String subTopicId = (String) body.get("subTopicId");
        String title = (String) body.get("title");
        int memoryTurns = body.get("memoryTurns") instanceof Number ? ((Number) body.get("memoryTurns")).intValue() : ConversationService.DEFAULT_MEMORY_TURNS;
        try {
            Conversation c = service.getOrCreate(conversationId, topicId, subTopicId, title, memoryTurns);
            resp.put("ok", true);
            resp.put("conversation", c);
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }

    /**
     * PATCH /api/conversations/{id} —— 重命名。
     */
    @PatchMapping("/{id}")
    public Map<String, Object> rename(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Map<String, Object> resp = new LinkedHashMap<>();
        String title = (String) body.get("title");
        if (title == null || title.isBlank()) {
            resp.put("ok", false);
            resp.put("error", "title 必填");
            return resp;
        }
        boolean ok = service.rename(id, title);
        resp.put("ok", ok);
        if (!ok) resp.put("error", "conversation not found");
        return resp;
    }

    /**
     * POST /api/conversations/{id}/archive —— 归档。
     */
    @PostMapping("/{id}/archive")
    public Map<String, Object> archive(@PathVariable String id) {
        Map<String, Object> resp = new LinkedHashMap<>();
        boolean ok = service.archive(id);
        resp.put("ok", ok);
        if (!ok) resp.put("error", "conversation not found");
        return resp;
    }

    /**
     * POST /api/conversations/{id}/summarize —— 手动触发摘要。
     */
    @PostMapping("/{id}/summarize")
    public Map<String, Object> summarize(@PathVariable String id) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            String newSummary = service.manualSummarize(id);
            resp.put("ok", true);
            resp.put("summary", newSummary);
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", e.getMessage());
        }
        return resp;
    }

    /**
     * GET /api/conversations/{id}/messages —— 列会话的所有消息。
     */
    @GetMapping("/{id}/messages")
    public Map<String, Object> messages(@PathVariable String id) {
        Map<String, Object> resp = new LinkedHashMap<>();
        List<Message> msgs = messageMapper.selectByConversationId(id);
        resp.put("ok", true);
        resp.put("messages", msgs);
        resp.put("count", msgs == null ? 0 : msgs.size());
        return resp;
    }

    /**
     * DELETE /api/conversations/{id} —— 归档（软删当前=archive）。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        Map<String, Object> resp = new LinkedHashMap<>();
        boolean ok = service.archive(id);
        if (!ok) {
            resp.put("ok", false);
            resp.put("error", "conversation not found");
            return ResponseEntity.status(404).body(resp);
        }
        resp.put("ok", true);
        resp.put("archived", true);
        resp.put("id", id);
        return ResponseEntity.ok(resp);
    }
}