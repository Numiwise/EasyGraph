// 声明本类所属的包路径（qa 子包，负责问答 trace 的落库）
package com.lightrag.easygraph.service.qa;

/*
 * ============================================================================
 * QaTraceService —— 问答 trace 写入业务层
 * ============================================================================
 *
 * 一句话：封装 "把一次问答的实体 / 关系 / 引用写到 qa_trace 表" 的业务逻辑。
 *        让 ChatController 在流式回答结束后调用，避免 HTTP 自调 QaController。
 *
 * 谁调它？
 *   - ChatController.streamFromLightrag()  流式结束后
 *   - ChatController.streamExact()        流式结束后
 *   - ChatController.streamFromLlm()      流式结束后（纯 LLM 也写一条 trace）
 *   - ChatController.chat()              同步结束后
 *
 * 它依赖谁？
 *   - QaTraceMapper（MyBatis-Plus）
 *
 * 关键约束：
 *   - 写库异常不能影响主链路（吞掉异常，记 warn）。
 *   - entityIds / referenceIds / relationIds / chunks 都序列化成 JSON 列。
 * ============================================================================
 */

// Jackson 的 TypeReference：反序列化泛型集合时保留元素类型信息
import com.fasterxml.jackson.core.type.TypeReference;
// Jackson 的 ObjectMapper：JSON 序列化/反序列化核心类
import com.fasterxml.jackson.databind.ObjectMapper;
// 问答 trace 的实体类（对应 qa_trace 表一行）
import com.lightrag.easygraph.domain.QaTrace;
// MyBatis-Plus 生成的 qa_trace 表 DAO
import com.lightrag.easygraph.repository.mapper.QaTraceMapper;
// SLF4J 日志接口
import org.slf4j.Logger;
// SLF4J 日志工厂
import org.slf4j.LoggerFactory;
// Spring 的 @Service：把本类注册为业务层 Bean
import org.springframework.stereotype.Service;

// Instant：记录 trace 创建时间（UTC 时间戳）
import java.time.Instant;
// List：存放提取出的实体名/关系标识/引用 id
import java.util.List;
// Map：LightRAG 返回的 entities/relationships 元素是 Map 结构
import java.util.Map;
// UUID：生成 trace 主键的随机来源
import java.util.UUID;

/**
 * 问答 trace 写入业务层。
 */
// @Service：交给 Spring 容器管理，可被 Controller 构造器注入
@Service
// 类声明：问答 trace 的写入逻辑
public class QaTraceService {

    // SLF4J 惯例：用当前类名做 logger 名，日志里能直接定位来源
    private static final Logger log = LoggerFactory.getLogger(QaTraceService.class);
    // 日志字段声明结束

    // 依赖：qa_trace 表的 mapper（构造器注入，final 保证不可变）
    private final QaTraceMapper mapper;
    // mapper 字段声明结束
    // Jackson 实例字段：线程安全，实例级复用即可（不必 static）
    private final ObjectMapper jackson = new ObjectMapper();
    // jackson 字段声明结束

    // 构造器注入：Spring 启动时按参数类型传入 QaTraceMapper Bean
    public QaTraceService(QaTraceMapper mapper) {
    // 方法体开始
        // 保存 mapper 引用到 final 字段
        this.mapper = mapper;
    // 赋值语句结束
    }
    // 构造器声明结束

    /**
     * record —— 写一条 trace（失败不抛异常）。
     *
     * @param conversationId  会话 id（可空）
     * @param topicId         主题 id（可空，但建议非空——前端列表按 topicId 过滤）
     * @param subTopicId      子主题 id（可空）
     * @param question        用户问题
     * @param answer          AI 回答（可空）
     * @param mode            模式（lightrag/local/global/...）
     * @param entities        LightRAG 返回的 entities 列表（Map 形态，从中取 entity_name）
     * @param relationships   LightRAG 返回的 relationships 列表
     * @param references      LightRAG 返回的 references 列表
     * @param chunks          LightRAG 返回的 chunks 列表
     * @return qaId（成功） / null（失败）
     */
    // 公共方法：写一条问答 trace，四个列表参数都来自 LightRAG 的原始响应
    public String record(String conversationId, String topicId, String subTopicId,
    // 方法签名换行：主题与子主题 id 参数行
                         String question, String answer, String mode,
    // 方法签名换行：问题/答案/模式参数行
                         Object entities, Object relationships, Object references, Object chunks) {
    // 方法签名换行：四个列表参数行，方法体开始
        // 整个方法体包在 try 里：trace 是旁路数据，任何异常都不能影响问答主链路
        try {
        // try 块开始
            // 新建 trace 实体（对应表的一行）
            QaTrace t = new QaTrace();
            // 实例化语句结束
            // 主键规则：qa_ + 16 位无连字符随机串（短且全局唯一）
            t.setId("qa_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            // 主键赋值结束
            // 会话 id 为 null 时统一转空串，避免库里出现 "null" 文本
            t.setConversationId(nullSafe(conversationId));
            // 会话 id 赋值结束
            // 主题 id 赋值（前端按它过滤 trace 列表）
            t.setTopicId(nullSafe(topicId));
            // 主题 id 赋值结束
            // 子主题 id 赋值
            t.setSubTopicId(nullSafe(subTopicId));
            // 子主题 id 赋值结束
            // 用户问题原文入库
            t.setQuestion(nullSafe(question));
            // 问题赋值结束
            // answer 截断 65535 字符（MySQL TEXT 容量上限）
            String ans = nullSafe(answer);
            // 局部变量：先取空串安全的答案文本
            t.setAnswer(ans.length() > 65535 ? ans.substring(0, 65535) : ans);
            // 三元表达式：超过 TEXT 上限就截断，防止 insert 报 Data too long
            t.setMode(nullSafe(mode));
            // 检索模式赋值结束

            // 提取 entity 名（优先 entity_name，否则 id）
            List<String> entityIds = extractEntityIds(entities);
            // 实体名列表：从 entities 响应里抽取
            // 提取关系 (source_id|TYPE|target_id)
            List<String> relationIds = extractRelationIds(relationships);
            // 关系标识列表：三段拼接格式与图谱裁剪逻辑约定一致
            // 提取 references reference_id
            List<String> referenceIds = extractReferenceIds(references);
            // 引用 id 列表：从 references 响应里抽取

            // 实体名列表序列化成 JSON 存 JSON/TEXT 列
            t.setEntityIdsJson(toJson(entityIds));
            // 实体 JSON 赋值结束
            // 关系列表序列化成 JSON
            t.setRelationIdsJson(toJson(relationIds));
            // 关系 JSON 赋值结束
            // 引用列表序列化成 JSON
            t.setReferenceIdsJson(toJson(referenceIds));
            // 引用 JSON 赋值结束
            // chunks 原样序列化（不做二次提取，检索溯源用）
            t.setChunksJson(toJson(chunks));
            // chunks JSON 赋值结束
            // 创建时间取当前时刻
            t.setCreatedAt(Instant.now());
            // 时间赋值结束

            // MyBatis-Plus 的 insert 方法：生成 INSERT INTO qa_trace ...
            mapper.insert(t);
            // 插入语句结束
            // 成功则返回刚生成的主键，调用方可回填到管线记录
            return t.getId();
        // 返回语句结束
        } catch (Exception e) {
        // catch 块：兜住所有异常
            // 写库失败不抛异常（不污染主链路）
            log.warn("[QaTraceService] 写 trace 失败: {}", e.getMessage());
            // 只记 warn 日志
            return null;
        // 失败返回 null
        }
    // try-catch 结束
    }
    // 方法体结束

    /**
     * 提取 entity 名 —— LightRAG 返回的 entities 每个元素 Map 含 entity_name 字段。
     */
    // @SuppressWarnings：下面有到 Map<String,Object> 的强制转换
    @SuppressWarnings("unchecked")
    // 私有方法：从 entities 响应对象里提取实体名列表
    private List<String> extractEntityIds(Object entities) {
    // 方法体开始
        // 防御：不是 List 就直接返回空列表（LightRAG 可能返回 null 或异常结构）
        if (!(entities instanceof List)) return List.of();
        // 类型判断语句结束
        // 结果收集容器（ArrayList 支持动态追加）
        List<String> out = new java.util.ArrayList<>();
        // 容器初始化结束
        // 遍历每个实体元素
        for (Object o : (List<Object>) entities) {
        // 循环体开始
            // 元素一般是 Map（LightRAG 的 JSON 对象），逐字段取名字
            if (o instanceof Map) {
            // 分支：Map 形态
                // 强转为字符串键的 Map
                Map<String, Object> m = (Map<String, Object>) o;
                // 强转语句结束
                // 首选字段：LightRAG 标准字段 entity_name
                Object name = m.get("entity_name");
                // 首选字段取值结束
                // 兜底字段 1：通用 name
                if (name == null) name = m.get("name");
                // 兜底 1 结束
                // 兜底字段 2：id（极少数只有 id 的场景）
                if (name == null) name = m.get("id");
                // 兜底 2 结束
                // 三级兜底后仍取到值就收集
                if (name != null) out.add(String.valueOf(name));
                // 收集语句结束
            } else if (o != null) {
            // 分支：非 Map 的标量元素
                // 直接把元素转成字符串收集
                out.add(String.valueOf(o));
            // 收集语句结束
            }
        // if-else 结束
        }
        // for 循环声明结束
        // 返回收集结果
        return out;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 提取关系 —— 拼接成 "source|TYPE|target" 形态（与 TopicGraphCropService.cropByQaTrace 约定一致）。
     */
    // @SuppressWarnings：方法内有到 Map<String,Object> 的强制转换
    @SuppressWarnings("unchecked")
    // 私有方法：把 relationships 响应转成 source|TYPE|target 字符串列表
    private List<String> extractRelationIds(Object relationships) {
    // 方法体开始
        // 防御：非 List 直接返回空列表
        if (!(relationships instanceof List)) return List.of();
        // 类型判断语句结束
        // 结果收集容器
        List<String> out = new java.util.ArrayList<>();
        // 容器初始化结束
        // 遍历每条关系
        for (Object o : (List<Object>) relationships) {
        // 循环体开始
            // 关系元素也是 Map 结构
            if (o instanceof Map) {
            // 分支：Map 形态
                // 强转为字符串键的 Map
                Map<String, Object> m = (Map<String, Object>) o;
                // 强转语句结束
                // 取源实体：标准字段 source_id
                Object src = m.get("source_id");
                // 源实体取值结束
                // 兜底字段：source
                if (src == null) src = m.get("source");
                // 源实体兜底结束
                // 取目标实体：标准字段 target_id
                Object tgt = m.get("target_id");
                // 目标实体取值结束
                // 兜底字段：target
                if (tgt == null) tgt = m.get("target");
                // 目标实体兜底结束
                // 取关系类型：标准字段 type
                Object type = m.get("type");
                // 类型取值结束
                // 兜底字段：relationship
                if (type == null) type = m.get("relationship");
                // 类型兜底结束
                // 源/目标都存在才拼关系串（缺一端没法在图里定位）
                if (src != null && tgt != null) {
                // 分支：源目标齐全
                    // 按约定格式拼接：缺类型时用 RELATED_TO 兜底
                    out.add(String.valueOf(src) + "|" + String.valueOf(type == null ? "RELATED_TO" : type) + "|" + String.valueOf(tgt));
                // 拼接语句结束
                }
            // if 结束
            }
        // Map 分支结束
        }
        // for 循环声明结束
        // 返回关系串列表
        return out;
    // 返回语句结束
    }
    // 方法体结束

    /**
     * 提取 reference_id —— references 列表里每个 Map 的 reference_id 字段。
     */
    // @SuppressWarnings：方法内有到 Map<String,Object> 的强制转换
    @SuppressWarnings("unchecked")
    // 私有方法：把 references 响应转成引用 id 列表
    private List<String> extractReferenceIds(Object references) {
    // 方法体开始
        // 防御：非 List 直接返回空列表
        if (!(references instanceof List)) return List.of();
        // 类型判断语句结束
        // 结果收集容器
        List<String> out = new java.util.ArrayList<>();
        // 容器初始化结束
        // 遍历每条引用
        for (Object o : (List<Object>) references) {
        // 循环体开始
            // 引用元素是 Map 结构
            if (o instanceof Map) {
            // 分支：Map 形态
                // 强转为字符串键的 Map
                Map<String, Object> m = (Map<String, Object>) o;
                // 强转语句结束
                // 首选字段：reference_id
                Object rid = m.get("reference_id");
                // 首选字段取值结束
                // 兜底字段：id
                if (rid == null) rid = m.get("id");
                // 兜底字段结束
                // 取到就收集成字符串
                if (rid != null) out.add(String.valueOf(rid));
                // 收集语句结束
            }
        // Map 分支结束
        }
        // for 循环声明结束
        // 返回引用 id 列表
        return out;
    // 返回语句结束
    }
    // 方法体结束

    /** 任意对象序列化成 JSON 字符串（存进 TEXT 列）；null 或失败都返回 null，不抛异常。 */
    // 私有工具方法：对象 → JSON 字符串
    private String toJson(Object o) {
    // 方法体开始
        // null 直接返回 null（数据库列允许 NULL，存 "null" 字符串反而难处理）
        if (o == null) return null;
        // 空值判断语句结束
        // 序列化也包 try：Jackson 抛的受检异常在这里吞掉
        try {
        // try 块开始
            // 执行序列化并返回
            return jackson.writeValueAsString(o);
        // 返回语句结束
        } catch (Exception e) {
        // catch 块：序列化失败
            // 返回 null 表示"没有该数据"，与空列表序列化出的 "[]" 区分开
            return null;
        // 失败返回 null
        }
    // try-catch 结束
    }
    // 方法体结束

    /** null 字符串统一转空串，避免存库时出现无意义的 "null" 文本。 */
    // 私有静态工具方法：null → 空串
    private static String nullSafe(String s) {
    // 方法体开始
        // 三元表达式完成空值兜底
        return s == null ? "" : s;
    // 返回语句结束
    }
    // 方法体结束
}
// 类体结束
