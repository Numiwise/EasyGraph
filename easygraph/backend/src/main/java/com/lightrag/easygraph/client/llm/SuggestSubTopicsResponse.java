// 定义当前类所属的 Java 包路径（client.llm 存放与 LLM 服务通信的 DTO）
package com.lightrag.easygraph.client.llm;

// 导入 Java List 接口：推荐结果是一组子主题，天然用列表表达
import java.util.List;

/**
 * 子主题推荐响应（POST /llm/prompt/suggest-subtopics 的 body）。
 *
 * 字段名用 snake_case 是为了与 Python FastAPI 的 Pydantic 模型
 * 字段一一对应——Jackson 默认按字段名做 JSON 映射，不加 @JsonProperty 就必须同名。
 */
// 声明子主题推荐响应 DTO，只做 JSON 承载，解析逻辑交给调用方
public class SuggestSubTopicsResponse {
    /** LLM 推荐出的子主题列表（建议数 = 请求里的 count，但 LLM 可能少给，调用方须容忍）。 */
    public List<SubTopicRef> sub_topics;
    /** 主题级徽标：LLM 按主题名挑的 1 个代表字（首页主题卡右上角）。空串时调用方按主题名首字兜底。 */
    public String topic_icon;

    // Jackson 反序列化必需的无参构造器：Jackson 先 new 出空对象再逐字段填值，缺它会抛异常
    public SuggestSubTopicsResponse() {}
    // 带参构造器：只传子主题列表，topic_icon 留给 Jackson 填或调用方后续赋值
    public SuggestSubTopicsResponse(List<SubTopicRef> sub_topics) { this.sub_topics = sub_topics; }

    /** 单个推荐子主题。 */
    // 静态内部类：描述一个子主题的三要素（名字、描述、徽标）
    public static class SubTopicRef {
        /** 子主题名（会成为 Neo4j 里的 SubTopic 节点 title，建节点前壳会做去重校验）。 */
        public String name;
        /** 子主题一句话描述（建节点时写入 description 属性，润色接口可再加工）。 */
        public String description;
        /** 子主题卡片右上角徽标：LLM 挑的 1 个汉字（可空，壳侧按名字首字兜底）。 */
        public String icon;
        // 无参构造器：Jackson 反序列化嵌套对象时也需要空构造器
        public SubTopicRef() {}
        // 带参构造器：名字 + 描述即可建一个推荐子主题，icon 之后按需回填
        public SubTopicRef(String name, String description) { this.name = name; this.description = description; }
    // SubTopicRef 内部类的右花括号
    }
// SuggestSubTopicsResponse 类的右花括号
}
