# 模块定位：LLM 访问的唯一收口，别处一律通过 get_chat_model() 取实例。
"""LLM 客户端（langchain ChatOpenAI）—— 全服务唯一的 LLM 接入点。"""

# 职责：封装 OpenAI 兼容 API 的客户端构造（base_url/api_key/model/temperature
# 等全部来自 settings），对外暴露 get_chat_model() 单例入口。
#
# 被谁调用：graphs/answer.py（流式生成）、graphs/prompt_simple.py（所有轻量 AI 能力）、
# routers/chat.py（纯 LLM 对话）。
#
# 原理（进程级单例）：lru_cache(maxsize=1) 保证全进程只有一个 ChatOpenAI 实例
# ——底层 httpx 连接池只建一次，避免每请求握手 TLS 的开销；同时配置改了必须
# 重启进程才生效（与 settings 单例的语义一致）。
# 出错后果：构造时只校验参数格式不发起网络请求，所以配置错 key 不会在这里
# 暴露，而是延迟到第一次 ainvoke/astream 时以 401/超时形式失败——排障时
# "客户端建得出来"≠"LLM 可用"，健康检查不要只看这一层。
from __future__ import annotations

# lru_cache：把 get_chat_model() 的返回值缓存成进程级单例，所有节点共享同一连接池
from functools import lru_cache

# ChatOpenAI：langchain 的 OpenAI 兼容客户端，统一 ainvoke/astream 消息协议
from langchain_openai import ChatOpenAI

# get_settings：配置唯一事实来源（base_url/key/model 等 6 项全从这里读）
from app.settings import get_settings


# 装饰器在 import 时就执行：函数体只会在第一次调用时跑一次，之后直接返回缓存
@lru_cache(maxsize=1)
# 处理函数：首次调用时按配置构造 ChatOpenAI，之后复用同一实例（连接池也复用）
def get_chat_model() -> ChatOpenAI:
    """单例 ChatOpenAI（langgraph 各节点共享）。"""

    # 在问答流水线里的位置：召回 → 融合 → rerank 都完成后，最终由这里拿到的
 
    # 客户端做流式生成（astream 逐 delta 推给 SSE），所有节点共用同一份超时/温度配置。
    #
    # 原理：lru_cache 缓存首次构造结果，并发协程拿到同一个实例——httpx
    # AsyncClient 连接池天然支持并发复用，无需加锁。
    # 业务含义：本服务所有 LLM 行为（问答生成/抽取 prompt 之外的轻量任务/
    # rerank）都必须经这个工厂拿客户端，保证超时/模型/温度策略全局一致。
    # 出错后果：settings 校验失败会在 get_settings() 处先抛（构造不到这里）；
    # key 无效则第一次调用时 401，属于运行期故障而非构造期故障。
    #
    # 读全局配置单例（lru_cache 缓存过，纯内存读取零开销）
    s = get_settings()
    # 构造 ChatOpenAI：以下每个参数都直接决定 LLM 行为，缺一不可
    #
    # reasoning_effort：推理强度（none/low/medium/high）。留空则不传该字段，
    # 由厂商按模型默认行为决定。设成 "none" 可关闭推理模型的思考过程，
    # 实测能把首字延迟从 1.55s 压到 0.41s（DeepSeek-V4.1-Flash）。
    # 注意：ChatOpenAI 会把它放进请求体顶层（与 OpenAI 兼容协议一致），
    # 而厂商在同时收到 reasoning_effort 与 enable_thinking 时以 reasoning_effort 为准。
    extra: dict = {}
    if s.llm_reasoning_effort:
        extra["reasoning_effort"] = s.llm_reasoning_effort
    return ChatOpenAI(
        # base_url：OpenAI 兼容网关地址（如 SiliconFlow），决定请求打到哪家服务
        base_url=s.llm_base_url,
        # api_key：鉴权凭据；配错时第一次调用 401（构造期不校验）
        api_key=s.llm_api_key,
        # model：模型名，问答/抽取/rerank 共用一个，保证行为可预期
        model=s.llm_model,
        # temperature：低值（0.3）让抽取/问答输出稳定不发散
        temperature=s.llm_temperature,
        # max_tokens：单次生成上限，防长回答拖垮 SSE 超时和成本
        max_tokens=s.llm_max_tokens,
        # timeout：单请求超时（秒），超时抛 httpx.TimeoutException，上层降级
        timeout=s.llm_request_timeout,
        # streaming=True：开启流式通道，astream 才能逐 delta 消费（SSE 的前提）
        streaming=True,
        # 推理强度：仅在配置了非空值时传（避免给非推理模型塞无效字段）
        **extra,
    # 客户端构造完成：此后再改 settings 需要重启进程才会生效
    )
