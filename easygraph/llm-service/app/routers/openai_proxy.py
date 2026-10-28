# 模块定位：OpenAI 协议网关，LightRAG 眼里的"模型厂商"其实就是本模块。
"""/v1/* —— OpenAI 兼容代理（LightRAG 的唯一模型出口）。"""
# 职责：LightRAG 容器自己不访问模型厂商，它的 LLM_BINDING_HOST /
# EMBEDDING_BINDING_HOST / RERANK_BINDING_HOST 全部指向本服务，由本模块把请求
# 原样转发到真正的上游（SiliconFlow 等），并在这里统一持有 API Key、统一记日志。
# 为什么需要它：一是「LLM 只能通过 llm-service 找」这条架构约束必须有 OpenAI 兼容
# 网关垫在 LightRAG 与厂商之间（LightRAG 只会说 OpenAI 协议）；二是 API Key 只留在
# 本服务环境变量里，LightRAG 容器拿不到真 key；三是所有模型调用（抽取、embedding、
# rerank）都能在同一处埋点。
# 端点：POST /v1/chat/completions 支持 stream=true（SSE 字节流原样透传）、
# POST /v1/embeddings 非流式、POST /v1/rerank 非流式（Cohere 风格，LightRAG 的 rerank 绑定）。
# 出错后果：上游非 2xx 时把上游状态码与响应体原样回传（LightRAG 会据此判定抽取失败），
# 连接级异常统一回 502 + OpenAI 风格 error 体，绝不返回 200 骗过调用方。
from __future__ import annotations

# json：构造/解析错误体
# Any：请求体是任意 JSON
from typing import Any

# httpx：代理转发用异步 HTTP 客户端（支持流式读取）
import httpx
# structlog：结构化日志（key=value），错误路径上用它避免 stdlib logger 抛 TypeError
import structlog
# APIRouter：把 /v1 下三个端点注册到 main.py
from fastapi import APIRouter, Request
# JSONResponse：非流式透传；Response：错误体原样回传
from fastapi.responses import JSONResponse, Response, StreamingResponse

# get_settings：读上游地址与密钥（lru_cache 单例）
from app.settings import get_settings

# 模块日志：用 structlog 而不是 stdlib logging。
# 为什么：下面几处日志要按 key=value 打结构化字段（stream/model/error），
#   stdlib logging 的 .info(msg, **kwargs) 不接受任意关键字参数，
#   传 error=... 会直接抛 TypeError —— 而这行日志恰好在**错误处理路径**上，
#   一旦上游连接失败，日志自己再炸一次，异常就会盖住真正的原始异常，
#   上游原本该收到的 502 也退化成 500 + ASGI 堆栈。
log = structlog.get_logger()

# 本模块路由实例；main.py 以 prefix="/v1" 挂载
router = APIRouter()

# 上游连接超时（秒）：连接阶段独立给短值，避免厂商 DNS 卡住整个抽取
_CONNECT_TIMEOUT = 10.0


# 工具函数：把「上游基地址 + OpenAI 端点路径」拼成完整 URL，三个代理端点共用
def _join(base: str, path: str) -> str:
    """拼上游 URL：base 去掉结尾斜杠，path 以 / 开头。"""
    # 先去掉 base 末尾斜杠，再接以 / 开头的 path，避免出现 // 这种畸形路径
    return base.rstrip("/") + path


# 工具函数：按配置拼上游鉴权头，chat 系列端点用它（embedding/rerank 各自拼自己的 key）
def _headers() -> dict[str, str]:
    """上游鉴权头：key 为空时只发 Content-Type（自建网关常见）。"""
    # 取配置单例（lru_cache，环境变量只读一次）
    s = get_settings()
    # 先放 Content-Type：OpenAI 协议要求 body 是 JSON
    h = {"Content-Type": "application/json"}
    # 配了 key 才追加鉴权头；空 key 时不少自建网关会直接拒绝空 Bearer
    if s.llm_api_key:
        # OpenAI 兼容网关统一走 Bearer 方案
        h["Authorization"] = f"Bearer {s.llm_api_key}"
    # 返回最终请求头，交给 httpx 发给上游
    return h


# 工具函数：把任意失败原因包成 OpenAI 错误体，保证调用方按统一协议解析失败
def _error_body(message: str) -> dict[str, Any]:
    """OpenAI 风格错误体：LightRAG 能从 error.message 读出失败原因。"""
    # 只给 message 与自定义 type：字段越简单，调用方解析越不容易踩空
    return {"error": {"message": message, "type": "llm_service_proxy_error"}}


# 工具函数：生成 httpx 超时配置，读超时给长值、连接超时给短值
def _timeout() -> httpx.Timeout:
    """整请求超时用 llm_request_timeout，连接阶段用 10s。"""
    # 取配置单例
    s = get_settings()
    # 读超时覆盖整次请求（抽取可能 1-2 分钟），连接阶段单独 10s 避免 DNS 卡住整条链路
    return httpx.Timeout(float(s.llm_request_timeout), connect=_CONNECT_TIMEOUT)


# 路由：LightRAG 的 LLM 绑定与 Java 侧问答生成都打这里，是模型调用的主入口
@router.get("/models")
# 端点处理函数：/v1/models —— 返回壳侧可用模型清单，OpenAI 兼容协议要求实现该路由
async def models():
    """模型列表：LightRAG 的 openai 绑定启动时会探它做连通性校验，返回配置里的模型名即可。"""
    # 取配置单例：对话模型与 embedding 模型名都来自环境变量
    s = get_settings()
    # 按 OpenAI /v1/models 的外形返回：object=list + data 数组
    return {
        # 固定写 list，调用方据此判定这是一份模型清单
        "object": "list",
        # 至少各列一个对话模型与 embedding 模型，缺了会被判"网关不可用"而拒绝启动
        "data": [
            # 对话模型：抽取与问答生成都走它
            {"id": s.llm_model, "object": "model", "owned_by": "llm-service"},
            # embedding 模型：知识入库与检索的向量化走它
            {"id": s.embedding_model, "object": "model", "owned_by": "llm-service"},
        # data 数组结束：模型条目到此为止
        ],
    # 响应体结束：整份模型清单交给调用方
    }


# 路由：对话补全代理，LightRAG 抽取与 Java 侧问答生成都打这个端点
@router.post("/chat/completions")
# 端点处理函数：/v1/chat/completions —— 兼容 OpenAI 的对话入口，内部转发给 langgraph 编排
async def chat_completions(request: Request):
    """对话补全代理（LightRAG 抽取与问答都会打这里）。"""
    # 原理：stream=false 时一次性拿上游 JSON 后原样返回；stream=true 时保持上游 SSE
    # 连接，把字节块逐段透传（不解析、不缓冲），流式体验与直连厂商完全一致。
    # 请求契约：body 完全沿用 OpenAI /v1/chat/completions（model/messages/stream…），
    # 本函数不做字段校验，坏 body 交给上游报 4xx 后原样回传。
    # 出错后果：上游 4xx/5xx 原样回传状态码与 body（LightRAG 据此判抽取失败）；
    # 连接异常回 502；任何情况下都不返回 200 假成功。
    # 取配置单例：上游地址、key、超时都来自环境变量
    s = get_settings()
    # 读原始请求体并解析 JSON：不建 Pydantic 模型，才能把厂商扩展字段原样转发
    body = await request.json()
    # stream 字段决定走一次性返回还是 SSE 透传；缺省按非流式处理
    stream = bool(body.get("stream"))
    # 拼上游 chat 端点 URL
    url = _join(s.llm_base_url, "/chat/completions")
    # 记一条代理日志：stream 与 model 是排障时判断「走的哪条分支、哪个模型」的关键
    log.info("proxy_chat", stream=stream, model=body.get("model"))

    # 独立 client：抽取是长请求，请求结束即释放；不复用连接池避免跨请求串流
    client = httpx.AsyncClient(timeout=_timeout())
    # 整个转发过程统一兜异常：连接级失败要回 502，而不是抛到 ASGI 层变成裸断连
    try:
        # 非流式分支：抽取的多数调用走这里，一次拿完整 JSON
        if not stream:
            # 直接 POST 上游并等完整响应（受读超时约束）
            resp = await client.post(url, json=body, headers=_headers())
            # 响应已拿全，立刻释放连接池
            await client.aclose()
            # 包一层 try：上游可能返回 HTML 错误页，JSON 解析会失败
            try:
                # 原样回传状态码：上游 401/429 必须让 LightRAG 感知到失败
                return JSONResponse(status_code=resp.status_code, content=resp.json())
            # 解析失败说明上游返回的不是 JSON
            except Exception:
                # 把上游纯文本前 500 字包成 OpenAI 风格错误体，既保留排障线索又不回超大 body
                return JSONResponse(status_code=resp.status_code, content=_error_body(resp.text[:500]))

        # 流式分支：先建请求对象再 send(stream=True)，拿到响应头后就能先判状态码
        req = client.build_request("POST", url, json=body, headers=_headers())
        # 只建连并拿响应头，不读 body：SSE 内容随后边收边转
        resp = await client.send(req, stream=True)
        # 上游直接拒绝（鉴权失败/限流/参数错）：不能当成流透传，要按错误回传
        if resp.status_code >= 400:
            # 读完整错误体（体积小），把厂商原始报错原样交给调用方
            text = (await resp.aread()).decode("utf-8", "ignore")
            # 释放上游响应连接
            await resp.aclose()
            # 释放客户端连接池（本次请求不再复用）
            await client.aclose()
            # 原样回传上游状态码 + JSON 错误体：LightRAG 据此把抽取判为失败
            return Response(status_code=resp.status_code, content=text, media_type="application/json")

        # 内部生成器：ASGI 层每取到一块就写一次 socket，实现边收边转
        async def relay():
            """字节级透传：上游每次吐多少就转发多少，保持 SSE 时序。"""
            # 无论正常结束、上游中断还是客户端断开，都必须释放两条连接
            try:
                # aiter_raw 给的是原始字节：不做解码、不重组分帧，SSE 事件边界才不被改写
                async for chunk in resp.aiter_raw():
                    # 收到多少立刻下发多少，前端才能按事件实时渲染
                    yield chunk
            # 清理逻辑放 finally：异常路径同样要执行
            finally:
                # 关闭上游响应流
                await resp.aclose()
                # 关闭 httpx 客户端，避免连接泄漏堆积
                await client.aclose()

        # 关键：media_type 用上游的 content-type（通常是 text/event-stream），
        # 写错会导致浏览器/前端不按 SSE 解析，流式回答卡住不出字
        return StreamingResponse(
            # 传异步生成器，而不是先缓冲整段内容
            relay(),
            # 状态码沿用上游 200
            status_code=resp.status_code,
            # 上游给什么 content-type 用什么，缺省回退 SSE
            media_type=resp.headers.get("content-type", "text/event-stream"))
    # 连接级异常（DNS 失败/超时/连接被重置）：统一转 502
    except Exception as e:
        # 兜底释放客户端连接池，异常路径也不能漏连接
        await client.aclose()
        # 记错误日志（含异常文本），容器 stdout 可检索
        log.error("proxy_chat_failed", error=str(e))
        # 回 OpenAI 风格 error 体，调用方按协议读出失败原因
        return JSONResponse(status_code=502, content=_error_body(str(e)))


# 路由：LightRAG 的 embedding 绑定指向这里，做向量化（知识入库与检索都要用）
@router.post("/embeddings")
# 端点处理函数：/v1/embeddings —— 兼容 OpenAI 的向量化入口，供 LightRAG 建索引用
async def embeddings(request: Request):
    """Embedding 代理。"""
    # 原理：LightRAG 的 embedding 绑定也是 OpenAI 协议，这里把 body 原样转发；
    # 若调用方没带 model（部分版本会省略），用 settings.embedding_model 兜底。
    # 请求契约：{model?, input}，响应原样回传 {data:[{embedding:[...]}], usage}。
    # 出错后果：与 chat 一致——非 2xx 原样回传状态码与 body，连接异常 502；
    # 向量维度若与索引时不一致，LightRAG 会在插入阶段报错，因此不做任何改写。
    # 取配置单例：embedding 可能走和 chat 不同的上游与 key
    s = get_settings()
    # 读原始请求体，保持 OpenAI 协议字段
    body = await request.json()
    # model 兜底：LightRAG 正常会带，但不同版本行为不一致
    if not body.get("model"):
        # 缺 model 时填配置里的默认 embedding 模型，避免上游 400
        body["model"] = s.embedding_model
    # 拼上游 embeddings 端点 URL
    url = _join(s.embedding_base_url, "/embeddings")

    # embedding 的 key 可能和 chat 不同（配置里分开写）
    headers = {"Content-Type": "application/json"}
    # 配了专用 key 才加鉴权头
    if s.embedding_api_key:
        # 同样走 Bearer 方案
        headers["Authorization"] = f"Bearer {s.embedding_api_key}"

    # 独立 client：embedding 是短请求，用完即释放
    client = httpx.AsyncClient(timeout=_timeout())
    # 统一兜异常：连接失败回 502，不让异常冒到 ASGI 层
    try:
        # 一次性 POST 上游，等完整向量结果
        resp = await client.post(url, json=body, headers=headers)
        # 结果已拿全，立即释放连接池
        await client.aclose()
        # 上游可能返回非 JSON（网关错误页），解析失败要兜底
        try:
            # 原样回传状态码与向量结果，调用方自己判断是否成功
            return JSONResponse(status_code=resp.status_code, content=resp.json())
        # 解析失败说明不是 JSON 响应
        except Exception:
            # 用纯文本前 500 字组错误体，保留厂商原始报错
            return JSONResponse(status_code=resp.status_code, content=_error_body(resp.text[:500]))
    # 连接级异常（超时/拒绝/重置）
    except Exception as e:
        # 兜底释放客户端
        await client.aclose()
        # 记错误日志，便于区分「上游挂了」与「参数错」
        log.error("proxy_embeddings_failed", error=str(e))
        # 回 502 + OpenAI 风格错误体
        return JSONResponse(status_code=502, content=_error_body(str(e)))


# 路由：LightRAG 的 rerank 绑定指向这里，对召回片段做 cross-encoder 重排
@router.post("/rerank")
# 端点处理函数：/v1/rerank —— 兼容 Cohere 风格的重排入口，供壳侧统一重排
async def rerank(request: Request):
    """Rerank 代理（Cohere / SiliconFlow 风格）。"""
    # 原理：LightRAG 的 RERANK_BINDING_HOST 配成本地址，body 形如
    # {model, query, documents, top_n}。这里不解析业务字段，原样转发到
    # settings.rerank_base_url（该配置给的是完整 URL，不再拼路径）。
    # 请求契约：Cohere 风格 rerank body；响应原样回传 {results:[{index, relevance_score}]}。
    # 出错后果：非 2xx 原样回传；连接异常 502；未配置上游时回 503 而不是假装成功。
    # 取配置单例：rerank 的地址、key、超时单独配置
    s = get_settings()
    # 读原始请求体，保持 Cohere 风格字段
    body = await request.json()
    # 没配上游地址时直接拒绝，避免静默返回空结果
    if not s.rerank_base_url:
        # 未配置上游：明确告知调用方，避免静默返回空结果造成"重排无效"
        return JSONResponse(status_code=503, content=_error_body("rerank upstream not configured"))
    # rerank 也可能走独立 key，先铺基础头
    headers = {"Content-Type": "application/json"}
    # 配了专用 key 才加鉴权头
    if s.rerank_api_key:
        # 同样走 Bearer 方案
        headers["Authorization"] = f"Bearer {s.rerank_api_key}"

    # 独立 client：rerank 超时用 rerank_timeout，连接阶段仍给短值
    client = httpx.AsyncClient(timeout=httpx.Timeout(float(s.rerank_timeout), connect=_CONNECT_TIMEOUT))
    # 统一兜异常：连接失败回 502
    try:
        # 直接 POST 完整 URL（配置里已含路径），等重排结果
        resp = await client.post(s.rerank_base_url, json=body, headers=headers)
        # 结果已拿全，立即释放连接池
        await client.aclose()
        # 上游可能返回非 JSON（网关错误页），解析失败要兜底
        try:
            # 原样回传状态码与重排结果
            return JSONResponse(status_code=resp.status_code, content=resp.json())
        # 解析失败说明不是 JSON 响应
        except Exception:
            # 用纯文本前 500 字组错误体，保留厂商原始报错
            return JSONResponse(status_code=resp.status_code, content=_error_body(resp.text[:500]))
    # 连接级异常（超时/拒绝/重置）
    except Exception as e:
        # 兜底释放客户端
        await client.aclose()
        # 记错误日志，便于判断是重排上游还是本服务的问题
        log.error("proxy_rerank_failed", error=str(e))
        # 回 502 + OpenAI 风格错误体
        return JSONResponse(status_code=502, content=_error_body(str(e)))
