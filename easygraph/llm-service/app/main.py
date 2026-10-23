# 模块定位：进程的组装车间——建 app、装中间件、挂路由、管生命周期。
"""EasyGraph LLM Service —— FastAPI 入口与可观测性初始化。"""
# ================================================================================
# 一句定位
# ================================================================================
# 本服务是 EasyGraph 全部 LLM/AI 行为的"唯一出口"。Java 壳不直接调 LLM，
# 而是把要做的事（拆子主题 / AI 描述润色 / 4 路召回 + rerank + 答题）转发到本服务。
#
# ================================================================================
# 与旧架构的关键变化
# ================================================================================
# (旧)：LLM 调用散落在 Java 端（TopicService、IngestService 等），各自调 OpenAI
#         兼容 API，每次都重复 "build request + send + parse response" 模板。
# (新)：所有 LLM 行为集中在 langgraph 工作流里，Java 壳通过 HTTP 把意图传给
#         Python，Python 编排多步（multi_recall → topic_filter → merge_dedup →
#         rerank → build_prompt → stream_chat → build_evidence），每步都有埋点。
#
# ================================================================================
# 端点清单（与 Java 端契约）
# ================================================================================
# 1. GET  /llm/health          健康检查（Java 启动时 poll）
# 2. POST /llm/extract         文档抽取（langgraph；论文里 4 节点工作流）
# 3. POST /llm/extract/stream  SSE 流式抽取（Java IngestService 调用）
# 4. POST /llm/chat/stream     流式问答（SSE；Java ChatController 流式调）
# 5. POST /llm/prompt          Prompt 生成/预览（Java PromptProfileService）
# 6. POST /llm/polish          描述润色
#
# Java 端调用栈：
#    ChatController.chatStream
#        ↓ (HTTP)
#        LlmServiceClient.chatStream  →  POST /llm/chat/stream (SSE)
#        ↓
#        langgraph 工作流（9 节点：build_bm25_index → multi_recall → topic_filter →
#                               merge_dedup → rerank → build_prompt →
#                               stream_chat → build_evidence）
#        ↓
#        LightRAG HTTP 4 路召回（workspace=all_topics） + reranker 重排 + prompt 拼装 + GPT 流式
#        ↓
#        流式回 Java → Java 写 qa_trace → 转发 SSE 到前端
#
# ================================================================================
# 可观测性设计
# ================================================================================
# 本文件最关键的代码是 `log_request_middleware` 中间件：
#    - 每个 HTTP 请求进来时分配唯一 request_id
#    - 整个请求生命周期内所有埋点都挂这个 id
#    - 结束时 POST 到 Java 后端 `/admin/log`（写入 MySQL easygraph_log 表）
#    - 前端 /admin/logs /admin/chunk-trace 按 request_id 追溯完整调用链
#
# 事件类型：
#    http_request / http_response / http_response_error
#    llm_chat_call / llm_chat_done（带 prompt 预览 + token 估算 + 耗时）
#    rerank_start / rerank_done（top_score）
#    recall_done_{pure_rag|graph_local|graph_mix|bm25}
#    multi_recall_done（去重前 chunk 总数 + entity/relation 数）
#    lightrag_extract_start / lightrag_extract_done（抽到的 entity/chunk 数 + 耗时）
#
# ================================================================================
# 依赖
# ================================================================================
# - FastAPI 0.110+   Web 框架
# - structlog         结构化日志（按 key=value 输出，便于后端聚合）
# - langgraph         状态图节点编排（见 graphs/*）
# - lightrag          被 graphs/extract.py 直接 import（不通过 HTTP，更快）
#
# ================================================================================
# 本文件关键代码
# ================================================================================
# - lifespan()         启动时打 "llm_service.starting"，关闭时发 "llm_service.shutdown"
# - log_request_middleware  每个请求级别的埋点（最关键的可观测性入口）
# - app.include_router 注册 4 个业务 router（health/extract/chat/prompt）
#
# 被调用方：uvicorn 入口（Dockerfile CMD / docker-compose 启动命令）直接加载
# 本模块的 `app` 对象；Java 壳通过 HTTP 调用本服务暴露的各 router。
from __future__ import annotations

# logging：给 structlog 的过滤级别提供标准 logging 常量
import logging
# uuid：为没有 X-Request-Id 头的请求生成唯一 request_id（链路追踪的根）
import uuid
# asynccontextmanager：把普通 async 生成器包装成 FastAPI lifespan 生命周期钩子
from contextlib import asynccontextmanager

# structlog：结构化日志库，输出 key=value 便于后端按字段聚合检索
import structlog
# FastAPI：Web 框架本体；Request：中间件里读请求头/路径/查询参数要用
from fastapi import FastAPI, Request
# CORSMiddleware：跨域中间件，前端直连调试时避免浏览器拦截
from fastapi.middleware.cors import CORSMiddleware

# 可观测性三件套：初始化 sink / 拿当前请求的 sink / 关停时 flush 残留日志
from app.observability import init_log_sink, get_log_sink, shutdown_log_sink
# 全局配置单例：端口、Java 后端地址等都从这里读（FastAPI 依赖注入之外的普通读取）
from app.settings import get_settings


# structlog.configure 必须在第一次 get_logger() 之前执行，
# 否则 processor 链不生效（structlog 只在 logger 首次使用时绑定配置，出错则日志缺时间戳/级别字段）
structlog.configure(
    # processors：日志处理管道，按顺序执行
    processors=[
        # merge_contextvars：从 contextvars（类似 ThreadLocal 的协程级存储）合并绑定变量，
        # 这样各协程可以往日志里挂 request_id 等上下文而不需要层层传参
        structlog.contextvars.merge_contextvars,
        # add_log_level：自动在每条日志里补 level 字段（info/warning/error）
        structlog.processors.add_log_level,
        # TimeStamper：补 ISO8601 时间戳，后端日志表按时间排序依赖它
        structlog.processors.TimeStamper(fmt="iso"),
        # ConsoleRenderer：开发友好的彩色控制台输出；生产换 JSONRenderer 即可
        structlog.dev.ConsoleRenderer()],
    # 低于 INFO 的日志直接在包装层丢弃，省掉格式化开销；埋点漏 DEBUG 不影响业务
    wrapper_class=structlog.make_filtering_bound_logger(logging.INFO),
    # cache_logger_on_first_use：首次使用时缓存 logger 配置，后续调用零开销；
    # 副作用是改配置必须重启进程
    cache_logger_on_first_use=True)

# 模块级 logger：本文件的启动/关闭/兜底异常日志都走它
log = structlog.get_logger()


# 装饰器把下面的 async 生成器函数登记为 FastAPI 的启停钩子（不是 langgraph 节点）
@asynccontextmanager
# 应用生命周期钩子：启动时初始化资源，关闭时释放连接
async def lifespan(app: FastAPI):
    """FastAPI 生命周期钩子（包裹所有 langgraph 工作流执行）：启动前和关闭后各执行一次。"""
    # 原理：FastAPI 在 ASGI 服务起来时进入 yield 之前的代码，进程收到 SIGTERM
    # （docker stop）时执行 yield 之后的代码。
    # 业务含义：启动时声明"我活了"，关闭时把 LogSink 缓冲区里的日志 flush 到
    # Java 后端，避免最后一批日志丢失。
    # 出错后果：若不 flush，容器停止瞬间缓冲区里的整批埋点会丢失。
    # get_settings() 读环境变量（pydantic-settings），启动期就暴露配置错误，早失败
    s = get_settings()
    # 启动事件：Java 壳 poll /llm/health 前可先看这条日志确认服务已加载
    log.info("llm_service.starting", service=s.service_name, port=s.service_port)
    # yield 之前是启动逻辑，yield 期间服务对外提供服务，yield 之后是关闭逻辑
    yield
    # 关闭事件：告诉运维侧服务正在下线（Java 端可据此摘流量）
    log.info("llm_service.shutdown")
    # 等待 LogSink 后台任务收尾 + 把缓冲日志 POST 到 Java 后端；失败只丢日志不影响退出
    await shutdown_log_sink()


# FastAPI 应用实例：uvicorn 加载 "app.main:app" 时就是找这个对象
app = FastAPI(
    # title/version/description 会出现在 /docs 自动生成的 Swagger 页面上
    title="EasyGraph - LLM Service",
    # 版本号：仅用于文档展示，不参与任何业务判断
    version="0.1.0",
    # 接口总说明：打开 /docs 时显示在页面顶部
    description="All LLM interactions in go through this service (langgraph orchestrated + log observability).",
    # 挂载生命周期钩子：没有它 shutdown_log_sink 不会执行，日志会丢
    lifespan=lifespan)

# 跨域中间件：开发期前端（不同端口/域名）直连本服务调试时浏览器会先发 OPTIONS 预检，
# 没有这层会直接被浏览器拦下；allow_origins=["*"] 仅限内网部署，暴露公网需收紧
app.add_middleware(
    # 使用的中间件类
    CORSMiddleware,
    # 允许所有来源：内网调试方便，公网部署必须收紧成白名单
    allow_origins=["*"],
    # 不允许携带 cookie：与 allow_origins=["*"] 搭配才合法（浏览器规范限制）
    allow_credentials=False,
    # 允许所有 HTTP 方法（GET/POST/OPTIONS 等）
    allow_methods=["*"],
    # 允许所有请求头（包括自定义的 X-Request-Id）
    allow_headers=["*"])


# ===== 中间件：每个请求开 LogSink 埋点 =====
@app.middleware("http")
# HTTP 中间件：记录每个请求的方法/路径/耗时，便于排障
async def log_request_middleware(request: Request, call_next):
    """HTTP 中间件（比 langgraph 九节点更外层）：每个请求 → 唯一 request_id → LogSink 后续埋点都挂这个 id。"""
    # 这是全链路追踪的根：它包在 FastAPI 路由外面，比 langgraph 的九个节点更外层，
    # 所以 bm25 → ... → build_evidence 里所有埋点都能带同一个 requestId。
    #
    # 业务含义：Java 壳转发时会带 X-Request-Id（透传用户侧 trace），没有就自己生成。
    # langgraph 各节点里 get_log_sink() 拿到的都是同一个 sink 实例，埋点天然同链。
    # 原理：FastAPI 的 @app.middleware("http") 是 ASGI 中间件的语法糖，包裹
    # 整个请求处理管道；call_next(request) 会把请求交给下一个中间件/路由。
    # 出错后果：这里抛异常 = 整个请求 500，所以 sink 初始化要尽量稳。
    # 读配置（Java 后端地址）；每次请求都读一次虽然 settings 有 lru_cache，开销极小
    s = get_settings()
    # 优先复用上游的 X-Request-Id（跨服务串联同一 trace），没有则生成 16 位短 id；
    # 若上游 id 重复会导致日志串链（uuid 本身不会生成失败）
    rid = request.headers.get("X-Request-Id") or f"rid_{uuid.uuid4().hex[:16]}"
    # 初始化 LogSink（每请求一份）：把 rid 绑进 sink，后续所有 emit 都带它；
    # init_log_sink 是模块级单例，重复调用返回同一实例
    sink = init_log_sink(java_backend_url=s.llm_service_java_backend_url, request_id=rid)
    # start() 创建 httpx 异步客户端 + 后台 flush task；不 start 则日志只进内存缓冲
    await sink.start()
    # 记录请求进入事件：方法 + 路径 + query 全量，排查"请求到底传了什么"时靠它
    sink.event(
        # 事件名：与退出时的 http_response / http_response_error 配对
        event="http_request",
        # 文案：HTTP 方法 + 路径，日志列表里一眼看出是哪个接口
        message=f"{request.method} {request.url.path}",
        # 模块名：后端按 module 过滤入口层日志
        module="llm.api",
        # 结构化明细：方法、路径、查询参数（慢查询/参数错时直接看这里）
        payload={"method": request.method, "path": request.url.path, "query": dict(request.query_params)})

    # 局部 import time：避免模块顶层多一个依赖，别名 _t 防止与其他 time 用法冲突
    import time as _t
    # 记开始时间（秒，浮点），用于算请求总耗时（毫秒）
    start = _t.time()
    # 下游路由抛出的异常要被抓到并记错误事件，所以整段包 try
    try:
        # call_next 把请求交给下游（路由函数），返回 Response；这是中间件的核心
        resp = await call_next(request)
        # 计算耗时：转成 int 毫秒，方便 Java 端 easygraph_log 表的 duration_ms 列
        duration = int((_t.time() - start) * 1000)
        # 响应事件：带上状态码和耗时，前端 /admin/logs 可按 requestId 看到完整时序
        sink.event(
            # 事件名：请求正常返回
            event="http_response",
            # 文案：方法 + 路径 + 状态码
            message=f"{request.method} {request.url.path} -> {resp.status_code}",
            # 模块名
            module="llm.api",
            # 请求总耗时（毫秒），含中间件与路由全部开销
            duration_ms=duration,
            # 只带状态码，避免把整个响应体打进日志
            payload={"status": resp.status_code})
        # 把 rid 回写到响应头，Java 壳/前端可以在响应里拿到这个 id 去查日志
        resp.headers["X-Request-Id"] = rid
        # 原样返回响应，中间件不修改 body
        return resp
    # 走到这里说明下游路由抛了未捕获异常
    except Exception as e:
        # 记 ERROR 事件并原样上抛，让 FastAPI 全局 exception_handler 接手返回 500；
        # 吞掉异常会变成静默失败
        sink.event(
            # 事件名：请求异常结束
            event="http_response_error",
            # ERROR 级别：后端告警按 level 过滤
            level="ERROR",
            # 文案：方法 + 路径 + error，方便一眼定位哪个接口出错
            message=f"{request.method} {request.url.path} error",
            # 模块名
            module="llm.api",
            # 异常文本：堆栈摘要进日志表
            error_stack=str(e))
        # 继续往上抛，交给全局异常处理器统一出 500
        raise


# ===== 路由注册 =====
# 放在中间件定义之后 import（避免循环依赖：routers 里 import 了 app.settings 等），
# noqa: E402 压掉 linter 的"import 不在顶部"告警
# noqa: E402
from app.routers import health, extract, chat, prompt, generate, openai_proxy, answer

# 注册健康检查路由：/llm/health，Java 壳启动时 poll 它判断服务就绪
app.include_router(health.router, prefix="/llm", tags=["health"])
# 注册抽取路由：/llm/extract 和 /llm/extract/stream，文档抽取工作流入口
app.include_router(extract.router, prefix="/llm/extract", tags=["extract"])
# 注册聊天路由：/llm/chat/stream，4 路召回问答工作流入口
app.include_router(chat.router, prefix="/llm/chat", tags=["chat"])
# 注册提示词路由：润色/预览/子主题推荐三个轻量 LLM 端点
app.include_router(prompt.router, prefix="/llm/prompt", tags=["prompt"])
# 注册 Java 编排用的两个能力节点：/llm/rerank、/llm/generate/stream
app.include_router(generate.router, prefix="/llm", tags=["generate"])
# 注册 OpenAI 兼容代理：/v1/chat/completions、/v1/embeddings、/v1/rerank
#   —— LightRAG 容器的 LLM/Embedding/Rerank 绑定全部指向这里
app.include_router(openai_proxy.router, prefix="/v1", tags=["openai-proxy"])

# 注册问答子管道：/llm/answer/stream（langgraph：过滤→合并→重排→拼词→生成）
#   —— Java 总管道召回后调用，是本服务"自己的管道"的落地
app.include_router(answer.router, prefix="/llm/answer", tags=["answer"])


# 注册兜底异常处理器：捕获类型写 Exception 即接管所有未被路由捕获的异常
@app.exception_handler(Exception)
# 全局异常处理器：兜住未捕获异常，避免把堆栈泄露给前端
async def unhandled_exception_handler(request, exc):
    """全局兜底异常处理器：任何路由抛出的未捕获异常最后都到这里。"""
    # 原理：FastAPI 的 exception_handler 注册表，注册 Exception 类型即兜底。
    # 业务含义：保证任何崩溃都留下日志痕迹（Java 端 easygraph_log 可查），
    # 同时返回结构化 JSON 而不是裸 500 HTML。
    # 出错后果：不注册的话未捕获异常会直接冒泡到 uvicorn，日志格式不统一。
    # structlog 记一条本地日志（容器 stdout，docker logs 可看）
    log.error("unhandled_exception", path=str(request.url), error=str(exc))
    # 二次埋点可能失败（sink 未初始化），单独包 try 防止掩盖原始异常
    try:
        # 同时往 LogSink 埋一条：跟随 requestId 上报到 Java 后端日志表；
        # 若请求没经过中间件（如 lifespan 阶段异常）sink 可能未初始化，所以包 try
        get_log_sink().event(
            # 事件名：与本地日志同名，便于两侧对照
            event="unhandled_exception",
            # ERROR 级别
            level="ERROR",
            # 模块名
            module="llm.api",
            # 异常文本作为 message
            message=str(exc),
            # 堆栈摘要
            error_stack=str(exc))
    # 埋点链路的任何异常都吞掉
    except Exception:
        # 埋点失败不能掩盖原始异常，静默放行——可观测性组件绝不能反过来拖垮业务
        pass
    # 返回结构化错误体；注意 detail 里带异常文本方便排障，生产可换成模糊文案防泄漏
    return {"error": "internal_error", "detail": str(exc)}
