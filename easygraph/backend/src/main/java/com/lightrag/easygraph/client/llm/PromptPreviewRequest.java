// 定义当前类所属的 Java 包路径（client.llm 存放与 LLM 服务通信的 DTO）
package com.lightrag.easygraph.client.llm;

// 导入 Java List 接口：子主题是多值，需要列表承载
import java.util.List;

/**
 * prompt 预览请求（POST /llm/prompt/preview 的 body）。
 * 按主题名/描述/子主题生成 LightRAG prompt 配置预览（主题创建流程用）。
 * 字段是 public 的 snake_case，直接赋值序列化（与 Python FastAPI 模型同名映射）。
 */
// 声明 prompt 预览请求 DTO，字段名与 Python 侧保持一致以省去 @JsonProperty 映射
public class PromptPreviewRequest {
    /** 主题标题：写入 prompt 的 persona/entity_types 上下文。 */
    public String title;
    /** 主题描述：限定 prompt 抽取范围与口吻。 */
    public String description;
    /** 子主题名列表：让 LLM 生成更贴合各子主题的 entity_types。 */
    public List<String> sub_topic_names;

    // 无参构造器：Jackson 反序列化请求体时需要先建空对象
    public PromptPreviewRequest() {}
    // 带参构造器：调用方一次性传入主题标题、描述与子主题名
    public PromptPreviewRequest(String title, String description, List<String> sub_topic_names) {
        // 三个字段逐个赋值，随后由 HTTP 客户端序列化成 JSON 发给 LLM 服务
        this.title = title; this.description = description; this.sub_topic_names = sub_topic_names;
    // 带参构造器的右花括号
    }
// 类的右花括号
}
