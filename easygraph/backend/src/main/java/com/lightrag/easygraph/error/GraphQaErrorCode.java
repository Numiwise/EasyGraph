// 定义当前枚举所属的 Java 包路径（error 包统一存放错误码与异常类型）
package com.lightrag.easygraph.error;

/**
 * 错误码枚举：所有内部 API 与外部 LLM 调用统一返回的 code。
 *
 * 设计要点：
 *   - 前端按 code 决定展示什么语言（普通用户 / 管理员双语气泡）。
 *   - 中文友好消息直接放在这里，省去 i18n 引入。
 *   - 管理员侧附带 "adminHint"，告诉运维在哪里查（哪个日志、哪个 endpoint）。
 */
// 声明错误码枚举：每个枚举常量都是单例，携带五个字段（code/http/userMessage/adminHint/audience）
public enum GraphQaErrorCode {

    // ===== 内部 API 通用（控制器层抛）=====
    // 枚举常量 BAD_REQUEST：HTTP 400，参数不合法类错误
    BAD_REQUEST("BAD_REQUEST", 400,
            // 用户视角消息：提示检查输入
            "请求参数有误，请检查输入。",
            // 管理员视角提示：检查参数完整性
            "查看请求参数是否齐备、合规。",
            // 展示给普通用户
            "user"),
    // 枚举常量 NOT_FOUND：HTTP 404，资源不存在类错误
    NOT_FOUND("NOT_FOUND", 404,
            // 用户视角消息
            "没有找到对应资源，可能已被删除。",
            // 管理员视角提示
            "确认 resource id 是否仍在数据库。",
            // 展示给普通用户
            "user"),
    // 枚举常量 TOPIC_NOT_READY：HTTP 409，主题抽取未完成时问问题的预期内冲突
    TOPIC_NOT_READY("TOPIC_NOT_READY", 409,
            // 用户视角消息：引导先完成抽取
            "该主题尚未抽取完成，无法直接问答。请先上传文档并等待管线跑完。",
            // 管理员视角提示：查文件抽取状态
            "查 topic_file.status 是否全部 extracted；未抽取完是预期。",
            // 展示给普通用户
            "user"),
    // 枚举常量 CONFLICT：HTTP 409，资源状态冲突
    CONFLICT("CONFLICT", 409,
            // 用户视角消息：让用户刷新重试
            "当前资源状态冲突，请刷新页面后重试。",
            // 管理员视角提示：查冲突日志
            "可能是乐观锁或占用锁，检查 service_log 中带 conflict 的记录。",
            // 展示给普通用户
            "user"),

    // ===== LLM 通道（壳侧 LlmClient / LightRAG / llm-service）=====
    // 枚举常量 LLM_NO_HIT：知识库无素材（HTTP 用 200 + code 区分）
    LLM_NO_HIT("LLM_NO_HIT", 2001,
            // 用户视角消息：引导上传文档或换问法
            "当前知识库中还没有能回答这个问题的素材。建议先在相关主题里上传文档，或换个更具体的问法。",
            // 管理员视角提示：查向量库与图库
            "查 lightrag-vectors collection 是否为空、Neo4j 是否已写入实体。",
            // 展示给普通用户
            "user"),
    // 枚举常量 LLM_TIMEOUT：上游模型回答超时
    LLM_TIMEOUT("LLM_TIMEOUT", 2002,
            // 用户视角消息：说明已退回基础策略
            "回答生成超时，已经为你退回到基础策略。可以稍后再试，或在问题里给更明确的范围。",
            // 管理员视角提示：查监控指标
            "查 Prometheus histogram bot_answer_duration_seconds p95；超过 30s 找上游慢原因。",
            // 展示给普通用户
            "user"),
    // 枚举常量 LLM_UPSTREAM：上游模型服务不可用
    LLM_UPSTREAM("LLM_UPSTREAM", 2003,
            // 用户视角消息
            "上游模型服务暂时不可用，已为你停了本次回答。请稍候再试。",
            // 管理员视角提示：查健康检查与错误日志
            "查 llm-service /api/llm、lightrag /health；看 service_log 里 level=ERROR 的最近 10 条。",
            // 展示给普通用户
            "user"),
    // 枚举常量 LLM_INVALID_OUTPUT：模型输出格式非法
    LLM_INVALID_OUTPUT("LLM_INVALID_OUTPUT", 2004,
            // 用户视角消息：说明已重试仍失败
            "模型返回的内容格式异常，已自动重试一次，仍失败。已为你停止本次回答。",
            // 管理员视角提示：查输出截断记录
            "看 /api/admin/log?sources=lightrag 的 LLM 输出截断记录。",
            // 展示给普通用户
            "user"),
    // 枚举常量 LLM_RATE_LIMITED：触发上游速率限制
    LLM_RATE_LIMITED("LLM_RATE_LIMITED", 2005,
            // 用户视角消息
            "调用频率已超过上游模型速率，请稍候再试。",
            // 管理员视角提示：查限流日志并调阈值
            "看 service_log level=WARN event=rate_limit；考虑调整 qps 限流阈值。",
            // 展示给普通用户
            "user"),
    // 枚举常量 LLM_AUTH_FAILED：上游 401/403（Key 无效、被禁用、过期）
    // ★ 新增原因：Key 失效时上游只回 401，前端原来只能看到笼统的"服务不可用"，
    //   管理员也不知道该改哪里。单独一个错误码，直接告诉运维去改 .env。
    LLM_AUTH_FAILED("LLM_AUTH_FAILED", 2006,
            // 用户视角消息：明确是配置问题，重试没用，引导联系管理员
            "AI 服务密钥无效或已过期，已停止本次回答。请联系管理员更新密钥配置后重试。",
            // 管理员视角提示：指出具体该改哪个环境变量、改完怎么生效
            "检查 .env 的 LLM_BINDING_API_KEY / EMBEDDING_BINDING_API_KEY / RERANK_BINDING_API_KEY；"
                    // 续行：把常见的两种情况（Key 被删/过期、改完要重启服务）合并成一句提示
                    + "确认厂商控制台 Key 未删除/未过期，改完执行 docker compose up -d llm-service。",
            // 展示给普通用户（管理员额外看到 adminHint）
            "both"),
    // 枚举常量 LLM_QUOTA_EXCEEDED：余额不足 / 配额耗尽 / 429 限流
    LLM_QUOTA_EXCEEDED("LLM_QUOTA_EXCEEDED", 2007,
            // 用户视角消息：额度或限流问题，稍后重试可能恢复
            "AI 服务额度不足或触发限流，已停止本次回答。请稍后重试；若持续出现请联系管理员。",
            // 管理员视角提示：查厂商余额与限流
            "上游返回 429 / insufficient balance / quota；检查厂商账户余额、并发与限流配置。",
            // 展示给普通用户
            "user"),

    // ===== 检索通道（LightRAG 检索 / Neo4j / Qdrant）=====
    // 枚举常量 SEARCH_NO_HIT：图检索无结果
    SEARCH_NO_HIT("SEARCH_NO_HIT", 3001,
            // 用户视角消息
            "在当前知识图谱中没有匹配的实体或原文。",
            // 管理员视角提示：查向量库与图库 label
            "查 lightrag-vectors 是否为空、Neo4j 是否写入 topic_<id> label。",
            // 展示给普通用户
            "user"),
    // 枚举常量 SEARCH_TIMEOUT：检索超时
    SEARCH_TIMEOUT("SEARCH_TIMEOUT", 3002,
            // 用户视角消息
            "检索超过 10 秒未返回，已为你停止本次回答。",
            // 管理员视角提示：查健康与连接池
            "看 lightrag /api/health 与 Neo4j bolt 连接池使用率。",
            // 展示给普通用户
            "user"),
    // 枚举常量 SEARCH_UPSTREAM：检索后端不可用
    SEARCH_UPSTREAM("SEARCH_UPSTREAM", 3003,
            // 用户视角消息
            "检索后端不可用，已为你停止本次回答。",
            // 管理员视角提示：逐个查容器健康
            "查 lightrag、qdrant、Neo4j 三个容器的 health。",
            // 展示给普通用户
            "user"),

    // ===== 文件 / 抽取管线 =====
    // 枚举常量 FILE_TOO_LARGE：文件超过大小上限
    FILE_TOO_LARGE("FILE_TOO_LARGE", 4001,
            // 用户视角消息：提示拆分或压缩
            "文件超过单次 50MB 上限，请拆分或先压缩为 zip。",
            // 管理员视角提示：查网关与存储限额
            "检查 nginx client_max_body_size 与 MinIO bucket 限额。",
            // 展示给普通用户
            "user"),
    // 枚举常量 EXTRACT_BUSY：抽取任务并发冲突
    EXTRACT_BUSY("EXTRACT_BUSY", 4002,
            // 用户视角消息：让用户等当前任务完成
            "该主题的抽取任务正在执行，请等当前任务完成再发起重抽。",
            // 管理员视角提示：查台账与 Redis 队列
            "查 ingest_track 与 pipeline_run 队列 redis: easygraph:pipeline:extract。",
            // 展示给普通用户
            "user"),
    // 枚举常量 EXTRACT_FAILED：抽取失败
    EXTRACT_FAILED("EXTRACT_FAILED", 4003,
            // 用户视角消息：提示可重抽
            "本次抽取失败，已将文件标记为 failed。可在文档管理页点击重抽取。",
            // 管理员视角提示：查抽取错误日志
            "看 service_log 中 module=extract level=ERROR 的最近 10 条。",
            // 该错误主要给管理员看
            "admin"),

    // ===== 服务治理 =====
    // 枚举常量 SERVICE_BUSY：服务整体过忙
    SERVICE_BUSY("SERVICE_BUSY", 5001,
            // 用户视角消息
            "服务正忙，请稍候再试。",
            // 管理员视角提示：查 Redis 占用锁
            "查 Redis 占用锁 easygraph:lightrag:busy 是否长期持有。",
            // 展示给普通用户
            "user"),
    // 枚举常量 UNKNOWN：兜底错误码（未被识别的异常统一归到它）
    UNKNOWN("UNKNOWN", 5000,
            // 用户视角消息
            "出错了，问题已记录。请刷新页面后重试。",
            // 管理员视角提示：按 traceId 查日志
            "查 service_log 中 traceId 对应的 stacktrace。",
            // 展示给普通用户
            "user");

    // 错误码字符串字段，全局唯一（前端据此做分支）
    public final String code;
    // HTTP 状态码建议值（2001+ 这类业务码实际响应用 200，字段仅存约定值）
    public final int http;
    // 用户视角的友好消息字段
    public final String userMessage;
    // 管理员视角的调试提示字段
    public final String adminHint;
    // 默认展示对象字段：user / admin / both
    public final String audience;

    // 枚举构造器：JVM 保证每个枚举常量只调用一次，初始化五个 final 字段
    GraphQaErrorCode(String code, int http,
                     // 续行参数：用户消息、管理员提示、默认展示对象三个字符串
                     String userMessage, String adminHint, String audience) {
        // 把构造参数依次赋给对应的 final 字段
        this.code = code;
        // 存入建议 HTTP 状态码（业务码在响应体里体现）
        this.http = http;
        // 存入面向普通用户的中文友好消息
        this.userMessage = userMessage;
        // 存入面向管理员/运维的排查提示
        this.adminHint = adminHint;
        // 存入该错误默认展示给谁（user / admin / both）
        this.audience = audience;
    // 枚举构造器的右花括号
    }
// 枚举定义的右花括号
}
