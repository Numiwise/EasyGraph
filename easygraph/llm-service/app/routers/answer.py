# 模块定位：问答子管道的 HTTP 入口，只跑 AI 段，召回与落库都归 Java 总管道
"""/llm/answer —— llm-service 的问答子管道入口（langgraph）。"""
# 调用方是 Java ChatController（总管道）：Java 负责鉴权、会话、LightRAG 召回、
# 主题范围解析（查 MySQL 的 topic_binding）、落库与可观测；本端点只跑 AI 子管道，
# 顺序是 过滤 → 合并 → 重排 → 拼提示词 → 流式生成。
#
# 请求体字段与 Java 侧一致：Java 只传主题元数据与召回结果，
# 回答提示词由本服务从 app/prompts/answer_system.txt 渲染（Java 不持有提示词）。
#
# 响应是 NDJSON（每行一个 JSON 对象），帧类型：
#   stage / references / evidence / delta / error / stream_end。
# 相比 SSE，NDJSON 只是"按行切分"的裸格式，Java 用 BufferedReader 逐行读即可，
# 前端也能直接按 \n 拆包，不需要额外的 event/data 解析。
from __future__ import annotations

# json：把一帧序列化成一行文本
import json
# structlog：结构化日志（key=value），错误路径上用它避免 stdlib logger 抛 TypeError
import structlog
# Any / AsyncIterator：请求体字段宽松用 Any，流式生成器返回类型用 AsyncIterator
from typing import Any, AsyncIterator

# APIRouter：把本文件的路由挂到 main.py 的应用上
from fastapi import APIRouter
# StreamingResponse：边产边发，不把整个响应缓冲在内存里
from fastapi.responses import StreamingResponse
# pydantic 请求模型与默认值工厂
from pydantic import BaseModel, Field

# 问答子管道（langgraph）：取编译好的图，后面直接 astream
from app.graphs.answer import get_answer_graph
# 上游异常分类：Key 失效 / 额度限流 / 其它
from app.clients.error_map import classify_llm_error

 
# 模块级 logger：路由内出错且无法改状态码时，靠它留痕。
# 用 structlog：下面要按 key=value 打结构化字段，stdlib logging 的
# .error(msg, **kwargs) 不接受任意关键字参数，传 error=... 会抛 TypeError；
# 而这行在异常处理路径上，日志自己炸掉会盖住真正的原始异常。
log = structlog.get_logger()

# main.py 以 prefix="/llm/answer" 挂载
router = APIRouter()


# 请求体模型：字段与 Java 侧 AnswerRequest 同名同义，校验与默认值都交给 Pydantic
class AnswerRequest(BaseModel):
    """问答子管道请求体。"""
    # pydantic 会在进函数体之前完成类型转换和缺省值填充，
    # 所以下面函数里可以放心 req.model_dump()，不用再逐个判空。

    # 用户问题（必填，缺了 FastAPI 直接返回 422）
    question: str
    # 用户所选主题（Java 只传元数据）：[{id, title, description}]
    topics: list[dict[str, Any]] = Field(default_factory=list)
    # 多轮历史，元素形如 {"role": "user"/"assistant", "content": "..."}
    history: list[dict[str, Any]] = Field(default_factory=list)
    # LightRAG 原始召回的文档片段
    chunks: list[dict[str, Any]] = Field(default_factory=list)
    # LightRAG 召回的实体
    entities: list[dict[str, Any]] = Field(default_factory=list)
    # LightRAG 召回的关系
    relations: list[dict[str, Any]] = Field(default_factory=list)
    # 是否按主题过滤（用户选没选主题）
    scoped: bool = False
    # 允许的文档 md5 / 实体 key / 关系 key（Java 从 topic_binding 解析）
    # 主题内的文档 md5 白名单
    allowed_doc_md5s: list[str] = Field(default_factory=list)
    # 主题内的实体名白名单（已归一化）
    allowed_entity_keys: list[str] = Field(default_factory=list)
    # 主题内的关系 key 白名单（两端排序后用 U+0001 拼接）
    allowed_relation_keys: list[str] = Field(default_factory=list)
    # 本次生效的子主题 id（空 = 只做主题级过滤）。
    # Java 侧已把三类白名单收窄到「主题 ∩ 子主题」，本字段只用于阶段帧标注，
    # 以及让 BM25 那一路的收窄口径与 LightRAG 那一路保持一致。
    sub_topic_id: str = ""
    # 采样温度（用户可调）；null 用服务端默认值
    temperature: float | None = None
    # 最终进入提示词的片段条数（用户可调）；null 用默认值
    top_k: int | None = None
    # 检索模式：带 bm25 的模式会在子管道里额外做关键词召回
    mode: str = "mix"
    # LightRAG workspace（BM25 拉语料时用于日志/定位）
    workspace: str = "all_topics"


# POST /llm/answer/stream：唯一入口，用 POST 是因为请求体里有召回结果，GET 放不下
@router.post("/stream")
# 处理函数：接收召回结果与问题，跑子管道并逐帧下发（decorator 已声明路由，这里紧跟实现）
async def answer_stream(req: AnswerRequest):
    """跑子管道并逐帧下发。"""
    # 原理：graph.astream(..., stream_mode="custom") 只产出节点里
    # get_stream_writer() 写出的自定义帧——正好对应约定的 stage/delta 协议，
    # 路由层不需要再解析节点返回值，节点想说什么就说什么。
    # 出错后果：异常包成 error 帧后补 stream_end，保证前端一定能收尾。
    # 取进程级单例图（首次调用时才 compile）
    graph = get_answer_graph()
    # 请求体已通过 Pydantic 校验，直接转 dict 当 langgraph 的初始 state
    state = req.model_dump()

    # 流式生成器：先发 stage 帧表明接管，再逐帧转发图里 writer 推的自定义帧
    async def gen() -> AsyncIterator[bytes]:
        # 异步生成器：yield 一个字节块就发一个，响应头早已返回，之后出错也只能走帧
        # 先给一帧 stage：让 Java/前端立刻知道子管道已接管
        yield _ndjson({"type": "stage", "stage": "subpipeline", "label": "AI 子管道",
                       # note 写清整条链路顺序，前端可直接展示成面包屑
                       "note": "过滤 → 合并 → 重排 → 生成"})
        # 包住流式迭代：图里的异常在这个生成器内部就要处理掉，不能抛回 ASGI 服务器
        try:
            # stream_mode="custom"：只吐节点里 writer 写的帧，不含内部状态快照，
            # 体积小、也不会把 state 里的原始召回数据意外泄露给前端
            async for frame in graph.astream(state, stream_mode="custom"):
                # frame 就是节点 writer 推的 dict
                if isinstance(frame, dict):
                    # 序列化成一行 JSON 字节后立刻下发
                    yield _ndjson(frame)
        # 图里任一节点抛异常都会落到这里；此时响应头已发出，改不了 HTTP 状态码
        except Exception as e:
            # 已开始响应，只能帧内报错；同时留日志方便回查
            log.error("answer_pipeline_failed", error=str(e))
            # 分类：Key 失效 / 额度限流 / 其它上游故障 → 稳定错误码，Java 据此给管理员提示
            info = classify_llm_error(e)
            # 把错误码与可读提示包成 error 帧下发；此时改不了 HTTP 状态码，只能帧内报错
            yield _ndjson({"type": "error", "code": info["code"], "error": info["error"]})
        # finally 兜底：客户端提前断开时这里也可能被触发，不做额外 IO，只补一帧
        finally:
            # 无论成功、失败还是客户端断开都补一帧结束标记，
            # 前端收到 stream_end 才能收尾、停止 loading
            yield _ndjson({"type": "stream_end"})

    # StreamingResponse 不缓冲：每 yield 一块就 flush；media_type 声明 NDJSON
    return StreamingResponse(gen(), media_type="application/x-ndjson")


# 帧编码工具：一个 dict 变成一行 JSON 字节，是 NDJSON 协议的最小编码单元
def _ndjson(obj: dict[str, Any]) -> bytes:
    """一行 JSON + 换行（ensure_ascii=False 保留中文）。"""
    # dumps 后手动补 \n：NDJSON 靠换行分帧，缺了换行前端会把两帧粘成一条坏 JSON
    return (json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8")
