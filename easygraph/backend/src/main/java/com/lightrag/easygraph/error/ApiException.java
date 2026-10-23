// 定义当前类所属的 Java 包路径（error 包统一存放错误码与异常类型）
package com.lightrag.easygraph.error;

/**
 * 业务异常。Controller / Service / Client 任意层都可抛。
 *
 * 用法：
 *   if (rows == 0) throw new ApiException(GraphQaErrorCode.NOT_FOUND, "topic_file/" + id);
 *
 * 触发后被 {@link com.lightrag.easygraph.error.ApiExceptionHandler} 拦截，
 * 统一渲染成 {code, message, adminHint, audience} JSON。
 */
// 声明 ApiException 类继承 RuntimeException——运行时异常不用在方法签名上层层 throws
public class ApiException extends RuntimeException {

    // 用 final 保存本异常绑定的错误码枚举（构造时定死，保证异常对象不可变）
    private final GraphQaErrorCode code;

    // 构造器一：只给错误码，异常消息直接用错误码里预置的用户友好文案
    public ApiException(GraphQaErrorCode code) {
        // 把父类 RuntimeException 的 message 字段设为错误码的 userMessage
        super(code.userMessage);
        // 保存错误码引用，供异常处理器取用
        this.code = code;
    // 构造器一的右花括号
    }

    // 构造器二：错误码 + 附加 detail（如资源 id），拼接在友好文案后面便于排障
    public ApiException(GraphQaErrorCode code, String detail) {
        // 消息 = 用户文案 + (detail)，用户能看懂、管理员能看到定位线索
        super(code.userMessage + " (" + detail + ")");
        // 保存错误码引用
        this.code = code;
    // 构造器二的右花括号
    }

    // getter 方法：返回本异常绑定的错误码枚举（ApiExceptionHandler 用它决定 HTTP 状态码）
    public GraphQaErrorCode getCode() {
        // 直接返回构造时保存的 code 字段
        return code;
    // getCode 方法的右花括号
    }
// 类的右花括号
}
