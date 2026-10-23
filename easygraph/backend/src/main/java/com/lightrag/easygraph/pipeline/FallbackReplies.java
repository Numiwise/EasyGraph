// 定义当前类所属的 Java 包路径（pipeline 包存放抽取/回答两条管线的编排代码）
package com.lightrag.easygraph.pipeline;

// 导入自定义异常类
import com.lightrag.easygraph.error.ApiException;
// 导入问答错误码枚举
import com.lightrag.easygraph.error.GraphQaErrorCode;

// 导入List接口
import java.util.List;
// 导入Map接口
import java.util.Map;

/**
 * LLM 回答失败兜底话术。
 *
 * 三层（按用户原话分层）：
 *   - 无命中 SEARCH_NO_HIT          —— 知识库没有匹配，先用 leadA 兜底再返回用户
 *   - 超时   LLM_TIMEOUT            —— 上游慢，先给个 leadB 再回复具体策略
 *   - 上游异常 LLM_UPSTREAM / LLM_RATE_LIMITED / LLM_INVALID_OUTPUT
 *                                —— 引导重试
 *
 * 每层 3 条；按"哪条最贴用户当下问题 → 哪条最普适"排序。
 * 兜底回答由 AnswerPipeline 在写 trace 时随 answers 落库；前端若有 stream_end 拿不到
 * 答案就能拿到 fallback 文案，避免空白。
 *
 * 调用方式：
 *   String fb = FallbackReplies.pick(GraphQaErrorCode.LLM_TIMEOUT);
 *
 * 设计上不让 fallback 暗藏"已生成"的假象——文案里都明说是兜底。
 */
// 工具类：只提供静态方法，不允许被继承，也不允许实例化
public final class FallbackReplies {

    // 私有构造器，防止外部 new 出无意义的对象
    private FallbackReplies() {}

    // 知识库里没有任何可引用素材时说的话：引导用户补资料或换个问法，不假装知道答案
    private static final List<String> NO_HIT = List.of(
            // 第一条：最具体，直接建议上传文档或换问法
            "当前知识库中还没有能回答这个问题的素材。建议先在相关主题里上传文档，或换个更具体的问法。",
            // 第二条：泛化一点，提示补充资料后再试
            "这个问题在你的知识库中暂时没有匹配项。可以补充相关资料后再来尝试。",
            // 第三条：引导用户下次说明想围绕哪份文档
            "还没有足够的素材支撑这个问题；下次提问时先告诉我想围绕哪份文档展开。");

    // 模型慢/超时时的说法：明确告诉用户已经停了，并给出可执行的下一步
    private static final List<String> TIMEOUT = List.of(
            // 第一条：说明超时已停止，建议重问或把问题拆小
            "这次回答超时了，已经自动停了。可以再问一次，或者把问题拆成更小的两点。",
            // 第二条：说明超过预期时长已停止，建议稍后再试或缩小范围
            "回答生成超过预期时长已经停止。请稍候再试，或在问题里给更明确的范围。",
            // 第三条：说明模型没在时限内返回，建议缩小问题范围
            "模型这一轮没能在时限内返回答案。你可以缩小问题范围后再发起。");

    // 上游服务出错时的说法（5xx / 限流 / 输出解析失败都归到这里）：只承诺"停了"和"请重试"
    private static final List<String> UPSTREAM = List.of(
            // 第一条：上游服务不可用
            "上游模型服务暂时不可用，已经为你停止本次回答。请稍候再试。",
            // 第二条：调用过程出错（网络中断、响应异常等）
            "调用模型的过程出错了，已经为你停止本次回答。请稍候再试。",
            // 第三条：反复出现属于服务异常，引导联系管理员
            "模型服务异常，请稍候再试；如多次出现请联系管理员。");

    // 密钥失效时的说法：重试无用，必须让管理员改配置；措辞避免让用户以为自己操作错了
    private static final List<String> AUTH = List.of(
            // 第一条：直接说明是密钥问题并给出下一步
            "AI 服务密钥失效，本次回答已停止。请联系管理员更新密钥后再试。",
            // 第二条：强调不是用户的问题
            "当前无法调用 AI 服务（密钥配置问题），这不是你的操作问题，请联系管理员处理。",
            // 第三条：说明已停止并给出管理员动作
            "AI 服务认证失败，已停止本次回答。管理员更新 API Key 后即可恢复。");

    /**
     * 根据 errorCode 返回兜底文案首条；等价于 pick(code, 0)。
     *
     * @param code 失败原因归类的错误码
     */
    // 最常用的重载：调用方不关心"换一句"，默认取每层最贴合的第一条
    public static String pick(GraphQaErrorCode code) {
        // 取第 0 条，和带 index 的版本保持同一套选池逻辑
        return pick(code, 0);
    // pick(code) 重载的右花括号
    }

    /**
     * 带序号的版本：按 code 选出对应层的话术池，再取第 index 条。
     * Math.floorMod 让越界的 index 自动回绕，调用方可以拿随机数轮换话术，
     * 避免用户每次看到同一句"复读机"文案。
     *
     * @param index 第几条（默认 0，可由调用方随机化减轻"复读机"感）
     */
    // 选池入口：错误码决定"说什么类型的话"，index 决定"同一层里说第几句"
    public static String pick(GraphQaErrorCode code, int index) {
        // 先把错误码归到三层话术池之一，后面只处理"取第几条"
        List<String> pool = switch (code) {
            // 检索无命中：知识库确实没有相关内容
            case LLM_NO_HIT, SEARCH_NO_HIT -> NO_HIT;
            // 超时：链路太慢被主动掐断
            case LLM_TIMEOUT, SEARCH_TIMEOUT -> TIMEOUT;
            // 密钥失效：重试无意义，必须管理员改配置
            case LLM_AUTH_FAILED -> AUTH;
            // 上游异常/限流/额度/输出非法：不是用户的问题，只能引导重试
            case LLM_UPSTREAM, LLM_RATE_LIMITED, LLM_QUOTA_EXCEEDED, LLM_INVALID_OUTPUT, SEARCH_UPSTREAM -> UPSTREAM;
            // 兜底：未知错误码也按上游异常处理，至少给用户一句可读的话
            default -> UPSTREAM;
        // switch 表达式的右花括号
        };
        // floorMod 而不是 %：负数 index 也能安全回绕到池内下标
        int i = Math.floorMod(index, pool.size());
        // 从选中的池里取出这一条，保证返回的文案永远非空
        return pool.get(i);
    // pick(code, index) 重载的右花括号
    }

    /**
     * 把兜底转成"通道来源 = fallback"的元数据，前端可据此提示"该回答非检索结果"。
     */
    // 元数据入口：前端靠 source=fallback 区分"真答案"和"兜底话"，避免误导用户
    public static Map<String, Object> fallbackMeta(GraphQaErrorCode code) {
        // 三个键值对一次构造，Map.of 返回不可变 Map，调用方无法篡改
        return Map.of(
                // 标记来源为 fallback，前端据此加"非检索结果"提示
                "source", "fallback",
                // 带上具体错误码，便于前端/日志定位是哪类失败
                "fallbackCode", code.code,
                // 受众分类（用户/运营）：决定这句兜底展示给谁看
                "audience", code.audience);
    // fallbackMeta 方法的右花括号
    }

    /** 把异常包装成给前端的统一错误。 */
    // 转异常入口：需要走统一错误响应时，把错误码包成 ApiException 抛给上层
    public static ApiException toApi(GraphQaErrorCode code) {
        // 只带错误码构造：ApiException 内部会按 code 取消息和 HTTP 状态
        return new ApiException(code);
    // toApi 方法的右花括号
    }
// 类的右花括号
}
