// 定义当前类所属的 Java 包路径（client.llm 存放与 LLM 服务通信的 DTO）
package com.lightrag.easygraph.client.llm;

// 导入 Java List 接口：一次请求可能携带多个主题 id，也可能携带多条历史消息
import java.util.List;

/**
 * 聊天请求（壳 → LLM 服务，POST /llm/chat/stream）。
 * 字段语义与 Python FastAPI 的 ChatRequest 一一对应（snake_case 同名映射，无需 @JsonProperty）。
 */
// 声明聊天请求 DTO 类，仅用于承载 JSON 字段，不含业务方法
public class ChatRequest {
    /** 用户当前提问原文。 */
    public String question;
    /** 允许检索的主题 id 列表（跨主题问答时传多个；空 = 不限定）。 */
    public List<String> topic_ids;
    /** 检索模式：naive/local/global/hybrid/mix（透传给 LightRAG query 的 mode）。 */
    public String mode;
    /** 会话 id：服务端凭它关联多轮上下文与缓存。 */
    public String conv_id;
    /** 本地维护的历史消息（最近 N 条），多轮问答拼上下文用。 */
    public List<HistoryItem> history;

    // Jackson 反序列化必需：Jackson 反序列化时先 new 出空对象再逐字段填值，缺无参构造器会直接抛异常
    public ChatRequest() {}

    // 带参构造器：调用方一次性把所有检索参数塞进请求体
    public ChatRequest(String question, List<String> topic_ids, String mode,
                      // 续行参数：会话 id 与历史消息，前者定位会话，后者提供多轮上下文
                      String conv_id, List<HistoryItem> history) {
        // 把用户当前提问原文存进请求体，LLM 服务靠它知道这一轮要回答什么
        this.question = question;
        // 存入允许检索的主题 id 列表，问答时只在所选主题的知识图谱范围内召回
        this.topic_ids = topic_ids;
        // 存入检索模式（naive/local/global/hybrid/mix），决定 LightRAG 召回时走哪种索引
        this.mode = mode;
        // 存入会话 id，服务端凭它把这次问答挂到对应会话并复用历史/缓存
        this.conv_id = conv_id;
        // 存入本地维护的历史消息，供 LLM 拼多轮上下文，保证追问能接上前文
        this.history = history;
    // 带参构造器的右花括号
    }

    /** 一条历史消息（role+text 的极简对）。 */
    // 静态内部类：只服务于 ChatRequest 的 history 字段，独立文件反而增加噪声
    public static class HistoryItem {
        /** 角色标记："user" / "assistant"（OpenAI 风格约定）。 */
        public String role;
        /** 该轮消息文本内容。 */
        public String text;

        // 无参构造器：反序列化 JSON 时 Jackson 需要它先建空对象
        public HistoryItem() {}
        // 带参构造器：快速构造一条 role + text 的历史消息
        public HistoryItem(String role, String text) { this.role = role; this.text = text; }
    // HistoryItem 内部类的右花括号
    }
// ChatRequest 类的右花括号
}
