// 定义当前类所属的 Java 包路径（client.llm 存放与 LLM 服务通信的 DTO）
package com.lightrag.easygraph.client.llm;

/**
 * 主题描述润色请求（POST /llm/prompt/polish 的 body）。
 * 把用户的简短描述发给 LLM 润色成完整主题简介（建主题流程用）。
 * 字段名 snake_case 与 Python FastAPI 模型一致。
 */
// 声明润色请求 DTO，只携带标题与被润色的原始描述
public class PolishRequest {
    /** 主题标题：给 LLM 提供润色的主语上下文。 */
    public String title;
    /** 用户原始输入的简短描述（润色对象；LLM 只改写不增删事实）。 */
    public String user_desc;

    // 无参构造器：Jackson 反序列化请求体时需要先建空对象
    public PolishRequest() {}
    // 带参构造器：标题 + 原始描述两项即可构造一次润色请求
    public PolishRequest(String title, String user_desc) {
        // 保存标题与描述，HTTP 层随后序列化为 JSON 发给 LLM 服务
        this.title = title; this.user_desc = user_desc;
    // 带参构造器的右花括号
    }
// 类的右花括号
}
