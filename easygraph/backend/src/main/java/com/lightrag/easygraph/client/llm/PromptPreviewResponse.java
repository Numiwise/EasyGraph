// 定义当前类所属的 Java 包路径（client.llm 存放与 LLM 服务通信的 DTO）
package com.lightrag.easygraph.client.llm;

/**
 * prompt 预览响应（POST /llm/prompt/preview 的 body）。
 * 生成的 LightRAG prompt yml 文本 + 主题画像摘要。
 * 字段名 snake_case 与 Python FastAPI 模型一致。
 */
// 声明 prompt 预览响应 DTO，只承载 LLM 返回的两段文本
public class PromptPreviewResponse {
    /** 生成的 LightRAG prompt yml 全文（只预览不落库；确认后走 applyPromptAndRestart 才生效）。 */
    public String yml_text;
    /** LLM 生成的主题画像一句话摘要（前端预览面板展示用）。 */
    public String profile_summary;

    // Jackson 反序列化必需：Jackson 反序列化时先 new 出空对象再逐字段填值，缺无参构造器会抛异常
    public PromptPreviewResponse() {}
    // 带参构造器：yml 全文 + 画像摘要，供单元测试或内部构造响应
    public PromptPreviewResponse(String yml_text, String profile_summary) {
        // 两个文本字段分别保存，前端据此渲染预览面板
        this.yml_text = yml_text; this.profile_summary = profile_summary;
    // 带参构造器的右花括号
    }
// 类的右花括号
}
