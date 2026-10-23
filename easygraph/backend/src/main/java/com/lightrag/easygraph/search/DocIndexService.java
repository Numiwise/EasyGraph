// 定义当前类所属的 Java 包路径（search 包存放文档索引与检索逻辑）
package com.lightrag.easygraph.search;

/*
 * ============================================================================
 * DocIndexService —— 把文档写进 Elasticsearch 索引
 * ============================================================================
 *
 * 一句话：抽取流水线成功后调indexDocument()，让文档能被关键词检索到。
 *
 * 为什么需要它？
 *   ES 是"写入一次、之后可查"的索引。没有写入侧，索引永远是空的，
 *   文档管理页的搜索框永远返回 0 条 —— 这是本项目此前的一个断链。
 *
 * 与谁配合：
 *   - EsClient           —— 底层 HTTP（index / delete）
 *   - DocSearchService   —— 读侧（/api/docs/search）
 *   - IngestService      —— 抽取完成后调本服务
 *   - DocController      —— 删除文档时调 removeDocument
 *
 * 为什么索引字段与读侧要对齐？
 *   DocSearchService 的 multi_match 查 filename^3 / tags^2 / body，
 *   所以这里写入的字段名必须一致，否则搜不到。
 *
 * ES 不可用时的行为：静默跳过（warn 日志），绝不让抽取流水线失败。
 *
 * ============================================================================
 */

// EsClient —— 本项目对 Elasticsearch REST API 的薄封装（index / delete 两个操作）
import com.lightrag.easygraph.client.EsClient;
// TopicFile —— 文档台账实体（本服务索引的数据源）
import com.lightrag.easygraph.domain.TopicFile;

// Value —— Spring 属性注入注解（读索引名配置）
import org.springframework.beans.factory.annotation.Value;
// Service —— Spring 构造型注解，注册为业务层 Bean
import org.springframework.stereotype.Service;

// ArrayList —— 可变列表实现（tags 为空时的默认值）
import java.util.ArrayList;
// LinkedHashMap —— 保持插入顺序的 Map（索引 _source 字段顺序稳定）
import java.util.LinkedHashMap;
// List —— 列表接口
import java.util.List;
// Map —— 索引 _source 文档体的容器
import java.util.Map;

/**
 * 文档索引服务（写入侧）。
 */
// @Service 注册为 Spring Bean，供抽取流水线与文档管理页调用
@Service
// 声明 DocIndexService 类
public class DocIndexService {

    // 依赖注入：底层 ES HTTP 客户端封装
    private final EsClient es;

    /**
     * 索引名。必须与 DocSearchService 的 INDEX 一致，
     * 否则读侧查的是一个空索引。
     */
    // 从配置读索引名，冒号后是未配置时的默认值
    @Value("${lightrag.elasticsearch.index:lightrag-doc-files}")
    // 索引名字段：所有写入都落到这个 ES 索引
    private String index;

    // 构造器注入：Spring 自动传入 EsClient Bean
    public DocIndexService(EsClient es) {
        // 保存 ES 客户端引用
        this.es = es;
    // 构造器的右花括号
    }

    /**
     * 把一篇文档写进索引（同id 覆盖，幂等）。
     *
     * @param tf       文档记录（topic_file 行）
     * @param topicTitle 主题名（用于 topic_title 字段，让搜索结果更可读）
     * @param tags     实体标签列表（抽取完成后从Neo4j 拿；没有就传空表）
     * @param body     正文摘要（可选；太长会撑爆 ES 单文档体积）
     */
    // 写入方法：把一条 topic_file 记录转换成 ES 文档并 PUT 进索引
    public void indexDocument(TopicFile tf, String topicTitle, List<String> tags, String body) {
        // 无 id 无法索引（ES _id 必需），静默跳过
        if (tf == null || tf.getId() == null) return;

        // 组装 _source 文档体：字段名必须与 DocSearchService 的 multi_match 字段一致
        // LinkedHashMap 保证字段插入顺序，调试时看 JSON 更直观
        Map<String, Object> src = new LinkedHashMap<>();
        // 主题过滤字段（filter term 用）
        src.put("topic_id", tf.getTopicId());
        // 子主题过滤字段（按子主题搜文件用）
        src.put("sub_topic_id", tf.getSubTopicId());
        // 搜索结果展示用（评分不参与）
        src.put("topic_title", topicTitle);
        // 主搜索字段（读侧权重 ^3）
        src.put("filename", tf.getFilename());
        // 状态过滤字段（pending / extracted / failed）
        src.put("status", tf.getStatus());
        // 共享过滤字段（跨主题引用查询用）
        src.put("share_key", tf.getShareKey());
        // 内容哈希（文档指纹，排障用）
        src.put("content_hash", tf.getContentHash());
        // LightRAG 文档 id（点开详情再查图用）
        src.put("doc_id", tf.getDocId());
        // 实体标签（读侧权重 ^2）
        src.put("tags", tags == null ? new ArrayList<>() : tags);
        // 正文摘要（兜底匹配）
        src.put("body", truncate(body));
        // 排序/展示用
        src.put("updated_at", String.valueOf(tf.getUpdatedAt()));

        // PUT /{index}/_doc/{id}：同 id 覆盖即幂等（重抽取后重索引不会产生重复）
        // 调底层客户端写入 ES：以 topic_file 的 id 作为 ES 文档 _id
        es.index(index, tf.getId(), src);
    // indexDocument 方法的右花括号
    }

    /**
     * 从索引里删掉一篇文档（软删/物理删都要调，保证搜索结果不残留）。
     */
    // 删除方法：文档被删/软删时同步清索引
    public void removeDocument(String docId) {
        // DELETE /{index}/_doc/{docId}：不删会让搜索结果残留已删文档
        // 调底层客户端按 _id 删除 ES 文档
        es.delete(index, docId);
    // removeDocument 方法的右花括号
    }

    /** 取出索引名（给运维端点/排障用）。 */
    // getter：暴露当前索引名
    public String index() {
        // 返回注入的索引名
        return index;
    // index 方法的右花括号
    }

    /**
     * 截断正文。ES 默认单文档上限很大，但没必要把整本书塞进去 ——
     * 关键词检索靠 filename / tags 就够，正文只留开头用于兜底匹配。
     */
    // 私有工具方法：正文截断到固定长度
    private String truncate(String body) {
        // 空正文直接返回空串（ES 字段不允许 null 参与评分时更稳）
        if (body == null) return "";
        // 8k 字符封顶：正文只用于兜底匹配，省索引体积
        final int limit = 8000;
        // 未超长原样返回，超长截断前 limit 字符
        return body.length() <= limit ? body : body.substring(0, limit);
    // truncate 方法的右花括号
    }
// 类的右花括号
}
