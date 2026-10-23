// 定义当前类所属的 Java 包路径（client.llm 存放与 LLM 服务通信的 DTO）
package com.lightrag.easygraph.client.llm;

/**
 * 健康检查响应（GET /llm 的 body）。
 * llm-service 自检四项依赖后汇总；壳的探活只看 status。
 */
// 声明健康检查响应 DTO，由 Jackson 直接把 JSON 字段填进 public 字段
public class HealthResponse {
    /** 总体状态："ok" = 全部就绪；"degraded" = 至少一项依赖不可用（探活判定关键）。 */
    public String status;
    /** LLM（模型 API）是否就绪；false 会导致 status=degraded。 */
    public boolean llm_ready;
    /** LightRAG Python 服务是否就绪；问答/抽取依赖它。 */
    public boolean lightrag_ready;
    /** llm-service 版本号（排障比对用）。 */
    public String version;

    // Jackson 反序列化必需：Jackson 反序列化时先 new 出空对象再逐字段填值，缺无参构造器会抛异常
    public HealthResponse() {}
// 类的右花括号
}
