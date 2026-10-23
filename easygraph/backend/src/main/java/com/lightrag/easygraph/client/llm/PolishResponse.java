// 定义当前类所属的 Java 包路径（client.llm 存放与 LLM 服务通信的 DTO）
package com.lightrag.easygraph.client.llm;

/**
 * 主题描述润色响应（POST /llm/prompt/polish 的 body）。
 * 字段名 snake_case 与 Python FastAPI 模型一致。
 */
// 声明润色响应 DTO，只有一个字段：润色后的描述文本
public class PolishResponse {
    /** 润色后的主题简介（空/缺字段时调用方回退显示用户原文，见 LlmServiceClient.polishDescription）。 */
    public String description;

    // Jackson 反序列化必需：Jackson 反序列化时先 new 出空对象再逐字段填值，缺无参构造器会抛异常
    public PolishResponse() {}
    // 带参构造器：直接用一个描述字符串构造响应对象
    public PolishResponse(String description) { this.description = description; }
// 类的右花括号
}
