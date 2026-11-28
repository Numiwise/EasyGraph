// 包声明：client 包承担外部服务访问，本类是 LightRAG 返回非 2xx 时的结构化异常
package com.lightrag.easygraph.client;

/*
 * ============================================================================
 * LightRagUpstreamException —— LightRAG 明确拒绝时保留"人话"的异常
 * ============================================================================
 *
 * 一句话：把 LightRAG 的 4xx/5xx 响应原样带出来，别让它们只剩一句
 *        "400 Bad Request"。
 *
 * 为什么需要它？
 *   WebClient 的 retrieve() 在非 2xx 时抛 WebClientResponseException，
 *   它的 getMessage() 只有 "400 Bad Request from POST http://..."；
 *   真正的中文说明（LightRAG 的 detail 字段）躺在响应体里，不取就丢了。
 *   于是用户只看到 "400 Bad Request"，管理员也不知道该改什么。
 *   本类把 status / 原始响应体 / detail 三样都留住，
 *   上层（UploadDiagnosticService）据此拼出"原因码 + 中文说明 + 修复建议"。
 *
 * 它继承 RuntimeException：调用方不需要在方法签名上层层 throws。
 *
 * ============================================================================
 */

/**
 * LightRAG 上游返回非 2xx 时抛出的结构化异常。
 */
public class LightRagUpstreamException extends RuntimeException {

    // HTTP 状态码（如 400 / 409 / 413），前端据此分流不同的处置
    private final int statusCode;
    // 上游原始响应体（JSON 文本），排障时能看全貌
    private final String responseBody;
    // 从响应体里抽出来的 detail 字段：LightRAG 的中文说明（可能为 null）
    private final String detail;

    /**
     * 构造器：带上状态码、原始响应体、detail 与原始异常消息。
     *
     * @param statusCode   HTTP 状态码
     * @param responseBody 原始响应体（可为 null）
     * @param detail       上游 detail 字段（可为 null）
     * @param rawMessage   原始异常消息（保留 "409" 之类的关键词，供既有兜底逻辑判断）
     */
    public LightRagUpstreamException(int statusCode, String responseBody, String detail, String rawMessage) {
        // 父类消息：状态码 + detail，让既有按 "409" 关键字判断的兜底逻辑继续有效
        super("LightRAG 上游拒绝（HTTP " + statusCode + "）："
                + (detail != null && !detail.isBlank() ? detail : (rawMessage == null ? "" : rawMessage)));
        // 保存状态码
        this.statusCode = statusCode;
        // 保存原始响应体
        this.responseBody = responseBody;
        // 保存 detail
        this.detail = detail;
    // 构造器结束
    }

    // HTTP 状态码的 getter
    public int getStatusCode() {
        // 直接回传构造时保存的状态码
        return statusCode;
    // getter 结束
    }

    // 原始响应体的 getter
    public String getResponseBody() {
        // 直接回传构造时保存的响应体
        return responseBody;
    // getter 结束
    }

    // detail 字段的 getter
    public String getDetail() {
        // 直接回传构造时保存的 detail
        return detail;
    // getter 结束
    }
}
// 类结束
