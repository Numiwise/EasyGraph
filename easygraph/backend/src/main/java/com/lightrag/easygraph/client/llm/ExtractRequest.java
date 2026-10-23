// 定义当前类所属的 Java 包路径（client.llm 存放与 LLM 服务通信的 DTO）
package com.lightrag.easygraph.client.llm;

// 导入 Java List 接口：子主题名是多值，需要列表承载
import java.util.List;

/**
 * 抽取请求（POST /llm/extract 的 body）。
 * 当前壳的主抽取链路走 LightRAG /documents/upload，此 DTO 预留给收归 llm-service 的抽取入口。
 * 字段名 snake_case 与 Python FastAPI 模型一致。
 */
// 声明抽取请求 DTO，字段名与 Python Pydantic 模型同名以省去额外映射注解
public class ExtractRequest {
    /** 文档 id（doc-{md5}），Python 侧用于结果溯源与幂等去重。 */
    public String doc_id;
    /** 归属主题 id，抽取出的实体/关系打到该主题命名空间。 */
    public String topic_id;
    /** 待抽取的原文全文。 */
    public String text;
    /** 文件类型（md/pdf/txt...），影响 Python 侧预处理分支。 */
    public String file_type;
    /** 子主题名列表：提示 LLM 按子主题归类实体。 */
    public List<String> sub_topic_names;

    // 无参构造器：Jackson 反序列化请求体时需要先建空对象
    public ExtractRequest() {}
    // 带参构造器：把文档 id、主题 id、原文、文件类型、子主题名一次性打包
    public ExtractRequest(String doc_id, String topic_id, String text, String file_type,
                          // 续行参数：子主题名列表，用于提示 LLM 把实体归到对应子主题
                          List<String> sub_topic_names) {
        // 存入文档 id、主题 id 与原文全文：抽取结果按 doc_id 溯源、按 topic_id 归命名空间，text 是抽取素材
        this.doc_id = doc_id; this.topic_id = topic_id; this.text = text;
        // 存入文件类型与子主题名列表：file_type 决定 Python 侧预处理分支，子主题名提示 LLM 归类实体
        this.file_type = file_type; this.sub_topic_names = sub_topic_names;
    // 带参构造器的右花括号
    }
// 类的右花括号
}
