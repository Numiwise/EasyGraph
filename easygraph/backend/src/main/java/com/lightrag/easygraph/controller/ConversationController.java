// 声明包名：本类属于 controller 包，Spring 组件扫描会注册该包下的控制器
package com.lightrag.easygraph.controller;

// 声明包名，定义该类属于 controller 包
/**
 * ============================================================================
 * ConversationController —— 会话管理 API（/api/conversations/*）
 * ============================================================================
 *
 * 【业务域】"问答"流程里的会话管理：服务端把多轮对话持久化到 conversation
 * / message 两张表，前端侧栏（ChatView）展示历史会话并支持重命名/归档/摘要。
 *
 * 【路由】类级 @RequestMapping("/api/conversations") 是所有方法的前缀，
 * 方法上的 @GetMapping / @PatchMapping 等只写相对路径。
 *
 * 【端点】共 7 个：
 *   GET    /api/conversations?topicId=xxx    列主题的全部会话
 *   POST   /api/conversations                创建会话（含 getOrCreate 语义）
 *   PATCH  /api/conversations/{id}           重命名
 *   POST   /api/conversations/{id}/archive   归档
 *   POST   /api/conversations/{id}/summarize 手动触发摘要
 *   GET    /api/conversations/{id}/messages  列该会话的所有消息（按 position ASC）
 *   DELETE /api/conversations/{id}           归档（软删：当前实现就是 archive）
 *
 * 【前端调用方】聊天页（ChatView）的会话侧栏与历史会话列表页。
 *
 * 【出错后果】归档/删除是软删（status=archived），数据还在库里，误操作可恢复；
 * 摘要失败（LLM 调用出错）返回 ok=false，不影响已有消息。
 * ============================================================================
 */

// 导入 Conversation 领域模型，表示会话实体
import com.lightrag.easygraph.domain.Conversation;
// 导入 Message 领域模型，表示消息实体
import com.lightrag.easygraph.domain.Message;
// 导入 SubTopic 领域模型，表示子主题实体
import com.lightrag.easygraph.domain.SubTopic;
// 导入 Topic 领域模型，表示主题实体
import com.lightrag.easygraph.domain.Topic;
// 导入 MessageMapper，用于消息数据库操作
import com.lightrag.easygraph.repository.mapper.MessageMapper;
// 导入 SubTopicMapper，用于子主题数据库操作
import com.lightrag.easygraph.repository.mapper.SubTopicMapper;
// 导入 TopicMapper，用于主题数据库操作
import com.lightrag.easygraph.repository.mapper.TopicMapper;
// 导入 ConversationService，处理会话业务逻辑
import com.lightrag.easygraph.service.conversation.ConversationService;
// 导入 ResponseEntity，用于控制 HTTP 响应状态码
import org.springframework.http.ResponseEntity;
// 导入 springframework.web.bind.annotation 包下的所有注解
import org.springframework.web.bind.annotation.*;

// 导入 ArrayList，用于列表集合
import java.util.ArrayList;
// 导入 LinkedHashMap，用于保持插入顺序的 Map
import java.util.LinkedHashMap;
// 导入 List 接口
import java.util.List;
// 导入 Map 接口
import java.util.Map;

/**
 * 会话管理 API。
 *
 * 依赖（构造器注入）：ConversationService 是业务逻辑所在（创建/归档/摘要），
 * 三个 Mapper 供本类直接查表补齐展示字段。
 */
// 使用 RestController 注解标记该类为 REST 控制器
@RestController
// 设置类级别的请求映射前缀
@RequestMapping("/api/conversations")
// 声明公共类 ConversationController，集中提供会话管理相关 API
public class ConversationController {

    // 声明 ConversationService 依赖，处理会话业务逻辑
    private final ConversationService service;
    // 声明 MessageMapper 依赖，用于消息数据库操作
    private final MessageMapper messageMapper;
    // 声明 TopicMapper 依赖，用于主题数据库操作
    private final TopicMapper topicMapper;
    // 声明 SubTopicMapper 依赖，用于子主题数据库操作
    private final SubTopicMapper subTopicMapper;

    // 定义构造函数，Spring 容器自动注入依赖
    // 构造器声明：构造器注入是 Spring 推荐的方式，依赖不可变且创建即就绪
    public ConversationController(ConversationService service, MessageMapper messageMapper,
                                  // 构造参数续行：剩余两个 Mapper 依赖（topic / sub_topic 表）
                                  TopicMapper topicMapper, SubTopicMapper subTopicMapper) {
        // 将注入的 ConversationService 赋值给实例字段
        this.service = service;
        // 将注入的 MessageMapper 赋值给实例字段
        this.messageMapper = messageMapper;
        // 将注入的 TopicMapper 赋值给实例字段
        this.topicMapper = topicMapper;
        // 将注入的 SubTopicMapper 赋值给实例字段
        this.subTopicMapper = subTopicMapper;
        // 结束构造器方法体：依赖注入完成
    }

    /**
     * GET /api/conversations?topicId=xxx —— 列会话。
     *
     * 【业务】历史会话列表的数据源。topicId 可选：传了按主题过滤，
     * 不传返回全部。返回前逐行补齐 topicTitle / subTopicName / messageCount
     * 三个展示字段（都是前端不好自己查的数据）。
     * 【出错后果】某行对应的 topic 已被删时 topicTitle 留空，不报错。
     */
    // 映射 GET 请求到该方法
    @GetMapping
    // 定义方法，接收可选的 topicId 查询参数
    public Map<String, Object> list(@RequestParam(required = false) String topicId) {
        // 创建响应 Map
        Map<String, Object> resp = new LinkedHashMap<>();
        // 声明会话列表变量
        List<Conversation> list;
        // topicId 有值走主题过滤，否则全量
        if (topicId != null && !topicId.isBlank()) {
            // 按主题查询会话列表
            list = service.listByTopic(topicId);
        // if 分支结束，进入 else：topicId 为空时走全量查询
        } else {
            // 查询全部会话
            list = service.listAll();
        // 结束 if-else 分支
        }
        // 补主题/子主题名称（历史会话列表页展示用）
        List<Map<String, Object>> rows = new ArrayList<>();
        // 遍历会话列表，逐行补齐展示字段
        for (Conversation c : (list == null ? List.<Conversation>of() : list)) {
            // 创建单行数据 Map
            Map<String, Object> row = new LinkedHashMap<>();
            // 填充会话 ID
            row.put("id", c.getId());
            // 填充主题 ID
            row.put("topicId", c.getTopicId());
            // 填充子主题 ID（空则转空字符串）
            row.put("subTopicId", c.getSubTopicId() == null ? "" : c.getSubTopicId());
            // 填充会话标题
            row.put("title", c.getTitle());
            // 填充创建时间
            row.put("createdAt", c.getCreatedAt());
            // 填充更新时间
            row.put("updatedAt", c.getUpdatedAt());
            // 主题名
            Topic t = topicMapper.selectById(c.getTopicId());
            // 填充主题标题（找不到则空字符串）
            row.put("topicTitle", t != null && t.getTitle() != null ? t.getTitle() : "");
            // 子主题名
            if (c.getSubTopicId() != null && !c.getSubTopicId().isBlank()) {
                // 查询子主题实体
                SubTopic st = subTopicMapper.selectById(c.getSubTopicId());
                // 填充子主题名称（找不到则空字符串）
                row.put("subTopicName", st != null && st.getName() != null ? st.getName() : "");
            // if 分支结束，进入 else：没有子主题 id 时给空字符串占位
            } else {
                // 无子主题则空字符串
                row.put("subTopicName", "");
            // 结束 if-else 分支
            }
            // 消息数（历史会话列表显示"X 条消息"）
            row.put("messageCount", messageMapper.countByConversationId(c.getId()));
            // 将单行数据加入结果列表
            rows.add(row);
        // 结束 for 循环：所有会话行的展示字段补齐完毕
        }
        // 填充响应状态
        resp.put("ok", true);
        // 填充会话列表
        resp.put("conversations", rows);
        // 填充会话数量
        resp.put("count", rows.size());
        // 返回响应
        return resp;
        // 结束 list 方法体：响应组装完毕
    }

    /**
     * POST /api/conversations —— 创建或获取会话。
     *
     * 【业务】聊天页打开/发消息前调用，保证有一个会话可用。getOrCreate 语义：
     *   conversationId 存在则直接返回旧会话，为 null/不存在则新建。
     * 这样前端无需先判断"会话是否已存在"。
     * 【参数（@RequestBody 的 JSON）】
     *   conversationId —— 可空；若存在则直接返
     *   topicId        —— 必填
     *   subTopicId     —— 可空
     *   title          —— 会话标题
     *   memoryTurns    —— 记忆轮数（默认 12，控制多轮对话带上多少历史）
     * 【出错后果】topicId 缺失返回 ok=false；service 抛异常原样回传错误信息。
     */
    // 映射 POST 请求到该方法
    @PostMapping
    // 定义方法，接收请求体 JSON
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        // 创建响应 Map
        Map<String, Object> resp = new LinkedHashMap<>();
        // 从请求体提取 topicId
        String topicId = (String) body.get("topicId");
        // 必填校验：没有主题归属的会话没有意义
        if (topicId == null || topicId.isBlank()) {
            // 返回错误响应
            resp.put("ok", false);
            // 填充错误说明
            resp.put("error", "topicId 必填");
            // 提前返回，终止后续执行
            return resp;
        // 结束 topicId 校验 if 块
        }
        // 从请求体提取 conversationId
        String conversationId = (String) body.get("conversationId");
        // 从请求体提取 subTopicId
        String subTopicId = (String) body.get("subTopicId");
        // 从请求体提取 title
        String title = (String) body.get("title");
        // 从请求体提取 memoryTurns，默认值使用 ConversationService 的默认记忆轮数
        int memoryTurns = body.get("memoryTurns") instanceof Number ? ((Number) body.get("memoryTurns")).intValue() : ConversationService.DEFAULT_MEMORY_TURNS;
        // 开启 try 块：创建会话可能因参数非法或数据库异常失败，需统一兜底
        try {
            // 调用服务层创建或获取会话
            Conversation c = service.getOrCreate(conversationId, topicId, subTopicId, title, memoryTurns);
            // 填充响应状态
            resp.put("ok", true);
            // 填充会话对象
            resp.put("conversation", c);
        // 捕获任意异常：service 抛错（参数非法或 DB 异常）时统一兜底
        } catch (Exception e) {
            // 捕获异常，返回错误响应
            resp.put("ok", false);
            // 填充异常信息：把 service 抛出的错误说明原样回传给前端
            resp.put("error", e.getMessage());
        // 结束 catch 块：异常兜底完成
        }
        // 返回响应
        return resp;
        // 结束 create 方法体：创建/获取会话流程完毕
    }

    /**
     * PATCH /api/conversations/{id} —— 重命名。
     *
     * 【业务】会话侧栏的"重命名"按钮。PATCH 语义：只改部分字段。
     * 【出错后果】title 缺失返回 ok=false；会话不存在也返回 ok=false。
     */
    // 映射 PATCH 请求到该方法
    @PatchMapping("/{id}")
    // 定义方法，接收路径参数 id 和请求体
    public Map<String, Object> rename(@PathVariable String id, @RequestBody Map<String, Object> body) {
        // 创建响应 Map
        Map<String, Object> resp = new LinkedHashMap<>();
        // 从请求体提取 title
        String title = (String) body.get("title");
        // 校验 title 必填
        if (title == null || title.isBlank()) {
            // 返回错误响应
            resp.put("ok", false);
            // 填充错误说明：重命名必须提供新标题
            resp.put("error", "title 必填");
            // 提前返回，终止后续执行
            return resp;
        // 结束 title 校验 if 块
        }
        // 调用服务层重命名会话
        boolean ok = service.rename(id, title);
        // 填充响应状态
        resp.put("ok", ok);
        // 如果失败则补充错误信息
        if (!ok) resp.put("error", "conversation not found");
        // 返回响应
        return resp;
        // 结束 rename 方法体：重命名流程完毕
    }

    /**
     * POST /api/conversations/{id}/archive —— 归档。
     *
     * 【业务】把会话标记为 archived（软删）：不在侧栏显示但数据保留。
     * 【出错后果】会话不存在时返回 ok=false。
     */
    // 映射 POST 请求到该方法
    @PostMapping("/{id}/archive")
    // 定义方法，接收路径参数 id
    public Map<String, Object> archive(@PathVariable String id) {
        // 创建响应 Map
        Map<String, Object> resp = new LinkedHashMap<>();
        // 调用服务层归档会话
        boolean ok = service.archive(id);
        // 填充响应状态
        resp.put("ok", ok);
        // 如果失败则补充错误信息
        if (!ok) resp.put("error", "conversation not found");
        // 返回响应
        return resp;
        // 结束 archive 方法体：归档结果已写入 resp
    }

    /**
     * POST /api/conversations/{id}/summarize —— 手动触发摘要。
     *
     * 【业务】把会话历史交给 LLM 压缩成一段摘要（后续提问会引用摘要来
     * 省上下文 token）。自动摘要在轮数达到阈值时触发，这里是手动兜底。
     * 【出错后果】LLM 调用失败或会话不存在时返回 ok=false，不改动原消息。
     */
    // 映射 POST 请求到该方法
    @PostMapping("/{id}/summarize")
    // 定义方法，接收路径参数 id
    public Map<String, Object> summarize(@PathVariable String id) {
        // 创建响应 Map
        Map<String, Object> resp = new LinkedHashMap<>();
        // 开启 try 块：摘要是对 LLM 的远程调用，可能超时/限流/上下文超长
        try {
            // 调用服务层手动触发摘要
            String newSummary = service.manualSummarize(id);
            // 填充响应状态
            resp.put("ok", true);
            // 填充新摘要
            resp.put("summary", newSummary);
        // 捕获任意异常：LLM 失败时只回错误信息，不清空已有历史消息
        } catch (Exception e) {
            // 捕获异常，返回错误响应
            resp.put("ok", false);
            // 填充异常说明：把 LLM/服务层抛出的原始错误信息透传给前端
            resp.put("error", e.getMessage());
        // 结束 catch 块：摘要失败兜底完成
        }
        // 返回响应
        return resp;
        // 结束 summarize 方法体：摘要结果或错误说明已写入 resp
    }

    /**
     * GET /api/conversations/{id}/messages —— 列会话的所有消息。
     *
     * 【业务】切换到某个历史会话时，前端用这个接口回放聊天记录。
     * 【响应】{ ok, messages: [Message...], count }（Message 按 position 升序）
     */
    // 映射 GET 请求到该方法
    @GetMapping("/{id}/messages")
    // 定义方法，接收路径参数 id
    public Map<String, Object> messages(@PathVariable String id) {
        // 创建响应 Map
        Map<String, Object> resp = new LinkedHashMap<>();
        // 查询该会话的所有消息
        List<Message> msgs = messageMapper.selectByConversationId(id);
        // 填充响应状态
        resp.put("ok", true);
        // 填充消息列表
        resp.put("messages", msgs);
        // 填充消息数量
        resp.put("count", msgs == null ? 0 : msgs.size());
        // 返回响应
        return resp;
        // 结束 messages 方法体：历史消息回放数据组装完毕
    }

    /**
     * DELETE /api/conversations/{id} —— 删除（软删）。
     *
     * 【业务】当前实现就是归档（archive）：HTTP DELETE 只对前端表达
     * "删掉"，服务端用状态位软删，数据仍可审计/恢复。
     * 【出错后果】会话不存在时返回 404（这里是少数用了 ResponseEntity
     * 控制 status code 的地方——默认 Map 返回总是 200，404 需要显式设置）。
     */
    // 映射 DELETE 请求到该方法，返回 ResponseEntity 控制状态码
    @DeleteMapping("/{id}")
    // 定义方法，接收路径参数 id
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        // 创建响应 Map
        Map<String, Object> resp = new LinkedHashMap<>();
        // 调用服务层归档会话（软删）
        boolean ok = service.archive(id);
        // 如果会话不存在
        if (!ok) {
            // 填充错误响应
            resp.put("ok", false);
            // 填充错误说明：让前端能区分"已被删除/不存在"
            resp.put("error", "conversation not found");
            // 返回 404 状态码
            return ResponseEntity.status(404).body(resp);
        // 结束 if 块：会话不存在分支已在上面提前返回
        }
        // 填充成功响应
        resp.put("ok", true);
        // 标记已归档：前端据此把该会话从侧栏移除
        resp.put("archived", true);
        // 回填被归档的会话 id，方便前端定位要移除的条目
        resp.put("id", id);
        // 返回 200 状态码
        return ResponseEntity.ok(resp);
        // 结束 delete 方法体：软删流程以 200/404 两种状态码收尾
    }
// 结束 ConversationController 类：会话管理 API 的全部端点定义完毕
}
