// 定义当前类所属的 Java 包路径（client.llm 存放与 LLM 服务通信的 DTO）
package com.lightrag.easygraph.client.llm;

/**
 * 子主题推荐请求（POST /llm/prompt/suggest-subtopics 的 body）。
 * 让 LLM 按主题名/描述推荐 count 个子主题（建主题流程用）。
 * 字段名 snake_case 与 Python FastAPI 模型保持一致，Jackson 同名映射。
 */
// 声明子主题推荐请求 DTO：主题信息 + 期望产出数量
public class SuggestSubTopicsRequest {
    /** 主题标题：LLM 以它为根概念发散子主题。 */
    public String title;
    /** 主题描述：限定发散范围，避免子主题跑偏到无关领域。 */
    public String description;
    /** 期望的子主题数量（LLM 尽力而为，可能少于该值）。 */
    public int count;

    // 无参构造器：Jackson 反序列化请求体时需要先建空对象
    public SuggestSubTopicsRequest() {}
    // 带参构造器：标题、描述、数量三项构成一次推荐请求
    public SuggestSubTopicsRequest(String title, String description, int count) {
        // 逐字段赋值，序列化后由 Python 侧用于构造 prompt
        this.title = title; this.description = description; this.count = count;
    // 带参构造器的右花括号
    }
// 类的右花括号
}
