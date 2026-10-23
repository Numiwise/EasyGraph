// 定义当前类所属的 Java 包路径（error 包统一存放错误码与异常处理）
package com.lightrag.easygraph.error;

// Logger —— SLF4J 日志门面接口（只定 API，具体实现由 classpath 上的 logback 提供）
import org.slf4j.Logger;
// LoggerFactory —— SLF4J 工厂类，按传入的类名创建带名字的 Logger
import org.slf4j.LoggerFactory;
// HttpStatus —— Spring 的 HTTP 状态码枚举（500 等）
import org.springframework.http.HttpStatus;
// ResponseEntity —— Spring 的"状态码 + 响应头 + 响应体"封装，异常处理返回它就是自定义响应
import org.springframework.http.ResponseEntity;
// ControllerAdvice —— Spring MVC 全局控制器增强注解，声明本类的 @ExceptionHandler 对所有 controller 生效
import org.springframework.web.bind.annotation.ControllerAdvice;
// ExceptionHandler —— 标注某方法是特定异常类型的处理方法，Spring 按参数类型匹配路由
import org.springframework.web.bind.annotation.ExceptionHandler;

// LinkedHashMap —— 保持插入顺序的 HashMap（错误 JSON 字段顺序固定，日志好读）
import java.util.LinkedHashMap;
// Map —— 响应体容器接口
import java.util.Map;

/**
 * 全局异常拦截器：所有 controller 抛的异常都会回到这里，渲染成统一的 JSON：
 *
 * {
 *   "ok": false,
 *   "code": "LLM_TIMEOUT",
 *   "message": "回答生成超时，已经为你退回到基础策略。可以稍后再试，或在问题里给更明确的范围。",
 *   "adminHint": "查 Prometheus histogram bot_answer_duration_seconds p95；超过 30s 找上游慢原因。",
 *   "audience": "user",
 *   "traceId": "...",
 *   "detail": "可选：仅 audience=admin 时返回"
 * }
 *
 * - ApiException 直接按其枚举值渲染。
 * - 其它 RuntimeException 归到 UNKNOWN；detail 始终带（便于日志定位）。
 *
 * 【@ControllerAdvice 原理（初学者版）】
 *   @ControllerAdvice 是 Spring MVC 的"全局切面"注解：Spring 启动时会扫描所有
 *   带 @ControllerAdvice 的类并注册到 DispatcherServlet。当任意 controller 方法
 *   抛出异常、正常返回逻辑走到异常解析器（HandlerExceptionResolver）时，
 *   Spring 会按 @ExceptionHandler 的参数类型从近到远匹配本类里的处理方法，
 *   把异常对象交过来。效果：每个 controller 不用再写 try/catch + 手工拼错误 JSON，
 *   错误处理集中在一处。
 *
 * 【为什么要统一错误结构】
 *   前端只需要写一次错误处理逻辑：读 ok 判断成败、读 code 做分支（如
 *   LLM_TIMEOUT 提示稍后重试）、读 message 直接展示给用户、读 audience 判断
 *   这条错误是给用户看的还是给管理员的。如果每个接口错误格式不一样，
 *   前端每个调用点都要单独适配，漏一处就会出现"白屏无提示"。
 */
// @ControllerAdvice 注册为全局异常切面：所有 controller 抛出的异常都可被本类接住
@ControllerAdvice
// 声明 ApiExceptionHandler 类
public class ApiExceptionHandler {

    // SLF4J Logger：以本类名为名字创建日志对象，打日志时自动带类名前缀
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /**
     * 处理业务异常（ApiException）。
     *
     * 业务代码里 throw new ApiException(...) 后会被 Spring 路由到这里：
     * 按错误码上定义的 http 状态码返回，message 用抛出时的原始文案。
     * 级别是 warn——业务异常（找不到记录、参数不合法等）是预期内的，不算事故。
     */
    // @ExceptionHandler 声明：凡 controller 抛出 ApiException 一律路由到本方法
    @ExceptionHandler(ApiException.class)
    // 处理方法签名：入参是被抛出的异常，返回带 HTTP 状态码的 JSON 体
    public ResponseEntity<Map<String, Object>> handleApi(ApiException e) {
        // 从异常里取出预绑定的错误码枚举（含 http 状态码与 adminHint 等信息）
        GraphQaErrorCode c = e.getCode();
        // 业务异常是预期内的：warn 级别记录 code 与消息即可，不必打堆栈
        log.warn("[ApiException] code={}, msg={}", c.code, e.getMessage());
        // 按错误码建议的 HTTP 状态码返回统一结构的错误体
        return ResponseEntity
                // 设置响应状态码为错误码上约定的值（400 / 404 / 409 等）
                .status(c.http)
                // 响应体：message 用异常抛出时的原始文案，detail 传 null（不返回）
                .body(body(c, e.getMessage(), null));
    // handleApi 方法的右花括号
    }

    /**
     * 兜底处理：所有没被上面的 handleApi 接住的异常（NPE、数据库断连等）。
     *
     * 一律归到 UNKNOWN 错误码 + HTTP 500，detail 里带异常类名和 message
     * 方便管理员定位；级别是 error 并打印完整堆栈——这类异常说明代码或
     * 环境真的出了问题，需要人工排查。
     */
    // @ExceptionHandler 声明：参数是 Exception（所有异常的父类），作为最终兜底
    @ExceptionHandler(Exception.class)
    // 处理方法签名：Spring 还会把当前 HttpServletRequest 注进来，方便取请求路径
    public ResponseEntity<Map<String, Object>> handleAny(
            // 续行参数：请求对象用于取 method/URI，异常对象用于取消息与堆栈
            jakarta.servlet.http.HttpServletRequest req, Exception e) {
        // 【为什么把请求路径和方法记进日志】
        //   之前只有 e.getMessage()，像 "Request method 'POST' is not supported"
        //   这类异常完全看不出是哪个 URL 被打了 —— 没法定位是谁在发请求。
        //   把 method + URI 一并打出来，一次日志就能锁定来源。
        // error 级别 + 完整异常对象（最后一个参数 e 让日志框架打印堆栈）
        log.error("[ApiException] UNKNOWN: {} {} → {}",
                // 占位符 1：HTTP 方法（GET / POST 等）
                req.getMethod(),
                // 占位符 2：请求 URI
                req.getRequestURI(),
                // 占位符 3：异常消息；末尾的 e 让 logback 输出完整堆栈
                e.getMessage(), e);
        // 组装兜底错误体：错误码 UNKNOWN，detail 带异常类名便于定位
        Map<String, Object> body = body(GraphQaErrorCode.UNKNOWN,
                // 用户消息用 UNKNOWN 码预置文案
                GraphQaErrorCode.UNKNOWN.userMessage,
                // detail：异常简单类名 + 消息，给管理员排障用
                e.getClass().getSimpleName() + ": " + e.getMessage());
        // 返回 HTTP 500 + 兜底错误体
        return ResponseEntity
                // 设置状态码 500（内部服务器错误）
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                // 返回统一结构错误体
                .body(body);
    // handleAny 方法的右花括号
    }

    /**
     * 拼统一错误 JSON 体。用 LinkedHashMap 保证序列化后字段顺序固定
     * （ok → code → message → adminHint → audience → detail），方便人工看日志。
     */
    // 私有工具方法：把错误码、消息、detail 拼成统一 JSON 结构的 Map
    private Map<String, Object> body(GraphQaErrorCode c, String message, String detail) {
        // LinkedHashMap 按插入顺序序列化，字段顺序固定
        Map<String, Object> m = new LinkedHashMap<>();
        // ok 恒为 false：错误响应的统一标识
        m.put("ok", false);
        // code：错误码字符串，前端做分支用
        m.put("code", c.code);
        // message：展示给用户的友好文案
        m.put("message", message);
        // adminHint：给管理员的排障提示
        m.put("adminHint", c.adminHint);
        // audience：这条错误该给谁看（user / admin）
        m.put("audience", c.audience);
        // detail 仅在非空时返回（业务异常通常不带，未知异常才带）
        if (detail != null) m.put("detail", detail);
        // 返回拼好的错误体
        return m;
    // body 方法的右花括号
    }
// 类的右花括号
}
