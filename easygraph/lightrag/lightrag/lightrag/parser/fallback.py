"""F9 —— 解析失败自动降级路由（在线引擎 → 本地引擎）。

背景
----
PDF 默认走百度 PaddleOCR-VL **在线 API**（见 ``LIGHTRAG_PARSER`` 的 ``pdf:baidu``
规则）。在线服务会因为这些原因失败：

- 配额耗尽（个人免费 200 页 / 企业 1000 页，用完就 4xx）；
- 限流（并发超限、QPS 超限）；
- 网络超时 / 连接失败（本地到公网链路抖动）；
- 服务端 5xx（厂商侧故障）。

这些**都不是文件本身的问题** —— 换成本地 docling 引擎往往就能把这一篇文档救回来。
现在的行为是整篇失败，用户只能等配额恢复后重传。

本模块只回答两个问题
------------------
1. 这次失败**能不能**降级：:func:`classify_fallback_error`；
2. 降级到**哪个**引擎：:func:`fallback_target_engine`。

降级的执行在 :meth:`lightrag.parser.external._base.ExternalParserBase.parse`：
它是**单次重试**（不循环），且**不改变用户请求的引擎偏好** —— 路由规则与文件名
hint 一律不动，下次重抽仍先试原来的引擎。

必须排除的失败
--------------
重试也是同样结果的失败一律不降级：

- 文件本身有问题（保真未过、内容损坏、格式不支持、加密）→ 换引擎也是同样结果；
- 上游明确拒绝（4xx 鉴权/参数错误）→ 那是配置问题，换引擎只会掩盖它。

设计约束
--------
1. 本模块**不执行**降级，只做判定 —— 执行逻辑在引擎基类的模板方法里，
   那里才知道"这次失败发生在下载（引擎可用性）阶段还是内容校验阶段"。
2. 判定只看**异常类型 + 报错文本**，不依赖具体厂商的 SDK：任何一个在线引擎
   都能用同一套规则。
3. 判定结果带一个**类别**（quota / rate_limit / timeout / server_error /
   connection），便于日志与诊断包说清"为什么降级"。
"""

from __future__ import annotations

import os
import re
import socket

from lightrag.constants import PARSER_ENGINE_DOCLING
from lightrag.parser.validate.failure import ParseFailure
from lightrag.parser.validate.report import Reason

#: 环境变量名：降级目标引擎。
#: 值为引擎名（如 ``docling``）表示降级目标；``off`` / ``none`` / ``false``
#: 表示关闭降级。不设置 = 默认开启（降到本地 docling）。
FALLBACK_ENV = "DOC_PARSER_FALLBACK"

#: 默认降级目标：本地 docling 容器（compose 里挂在 ``profiles: ["docling"]`` 下）。
DEFAULT_FALLBACK_ENGINE = PARSER_ENGINE_DOCLING

#: 关掉降级的取值集合（大小写不敏感）。
_OFF_VALUES = frozenset(
    {"off", "none", "false", "0", "no", "disable", "disabled"}
)

#: HTTP 5xx 的状态码特征（Baidu 客户端把状态码写进 ``HTTP 503 ...`` 这样的文本）。
_HTTP_5XX_RE = re.compile(r"HTTP\s*5\d\d", re.IGNORECASE)

#: 限流特征（文本匹配，大小写不敏感）。
_RATE_LIMIT_MARKERS = (
    "429",
    "rate limit",
    "ratelimit",
    "too many requests",
    "限流",
    "频率限制",
    "请求过于频繁",
    "并发超限",
)

#: 配额耗尽特征（文本匹配，大小写不敏感）。
_QUOTA_MARKERS = (
    "quota",
    "配额",
    "resource exhausted",
    "资源配额",
    "额度已用尽",
    "额度耗尽",
)

#: 明确是"文件本身有问题"的原因码（F7 的闸门原因码）。
#: 这些重试也是同样结果 —— 换引擎也一样，绝不能降级。
_FILE_PROBLEM_CODES = frozenset(
    {
        Reason.UNSUPPORTED_FORMAT.value,
        Reason.EXTENSION_MISMATCH.value,
        Reason.EMPTY_FILE.value,
        Reason.TOO_LARGE.value,
        Reason.CORRUPT_UNREADABLE.value,
        Reason.ENCRYPTED.value,
        Reason.ZERO_OUTPUT.value,
        Reason.LOW_YIELD.value,
        Reason.MOJIBAKE_PUA.value,
        Reason.MOJIBAKE_FFFD.value,
        Reason.ENCODING_MOIBAKE.value,
        Reason.CONTROL_CHARS.value,
        Reason.PAGE_MISSING.value,
        Reason.TABLE_DEGRADATION.value,
        Reason.FORMULA_LOSS.value,
        Reason.READING_ORDER.value,
        Reason.HEADING_HIERARCHY.value,
    }
)

#: 明确是"文件本身有问题"的文本特征（闸门与各引擎的报错约定）。
_FILE_PROBLEM_MARKERS = (
    "保真校验未通过",
    "文件校验未通过",
    "转换失败",
    "双渲染结构不一致",
    "零输出",
    "加密",
    "损坏",
    "乱码",
    "不支持",
    "encrypted",
    "corrupt",
    "mojibake",
    "unsupported format",
    "zero blocks",
)

#: 降级类别（写进日志与诊断包，让用户知道"为什么换了引擎"）。
FALLBACK_CATEGORY_QUOTA = "quota"
FALLBACK_CATEGORY_RATE_LIMIT = "rate_limit"
FALLBACK_CATEGORY_TIMEOUT = "timeout"
FALLBACK_CATEGORY_SERVER_ERROR = "server_error"
FALLBACK_CATEGORY_CONNECTION = "connection"

#: 类别 → 中文说明（面向用户）。
CATEGORY_LABELS: dict[str, str] = {
    FALLBACK_CATEGORY_QUOTA: "配额已用尽",
    FALLBACK_CATEGORY_RATE_LIMIT: "被限流",
    FALLBACK_CATEGORY_TIMEOUT: "请求超时",
    FALLBACK_CATEGORY_SERVER_ERROR: "服务端错误",
    FALLBACK_CATEGORY_CONNECTION: "连接失败",
}


def fallback_target_engine() -> str | None:
    """返回降级目标引擎名；降级关闭时返回 ``None``。

    读环境变量 :data:`FALLBACK_ENV`：

    - 未设置 → 默认 :data:`DEFAULT_FALLBACK_ENGINE`（本地 docling），即**默认开启**；
    - ``off`` / ``none`` / ``false`` / ``0`` / ``no`` → 返回 ``None``（关闭）；
    - 其它非空值 → 视为引擎名（如 ``docling``）。

    每次调用都**实时读环境**（不做模块级缓存）：运维改完 compose 不必重启
    进程就能生效，与本仓库其它 env 开关的约定一致。
    """
    raw = os.getenv(FALLBACK_ENV, "").strip()
    # 未设置：默认开启，落到本地 docling
    if not raw:
        return DEFAULT_FALLBACK_ENGINE
    # 关闭开关
    if raw.lower() in _OFF_VALUES:
        return None
    # 其余按引擎名处理
    return raw


def _is_timeout_error(error: BaseException) -> bool:
    """是否是"超时"类异常。"""
    # asyncio.TimeoutError 在 3.11+ 就是内置 TimeoutError，socket.timeout 同理
    if isinstance(error, (TimeoutError, socket.timeout)):
        return True
    # httpx 的超时异常（httpx 可能没装 —— 它是可选依赖）
    try:
        import httpx
    except ImportError:
        return False
    return isinstance(error, httpx.TimeoutException)


def _is_connection_error(error: BaseException) -> bool:
    """是否是"连不上"类异常（连接被拒 / DNS 解析失败 / 链路中断）。"""
    # 内置 ConnectionError 覆盖 ConnectionRefusedError / ConnectionResetError 等
    if isinstance(error, ConnectionError):
        return True
    # DNS 解析失败
    if isinstance(error, socket.gaierror):
        return True
    # httpx 的传输层异常（ConnectError / ReadError / ProtocolError / ProxyError …）
    try:
        import httpx
    except ImportError:
        return False
    return isinstance(error, httpx.TransportError)


def _looks_like_file_problem(error: BaseException) -> bool:
    """这次失败是不是"文件本身有问题"（重试也是同样结果）。"""
    # F7 的结构化异常：准入 / 转换 / 保真三层的拒绝都是文件问题
    if isinstance(error, ParseFailure):
        return True
    # 原因码命中闸门原因码表
    codes = getattr(error, "codes", None)
    if isinstance(codes, (list, tuple, set)) and _FILE_PROBLEM_CODES.intersection(
        str(c) for c in codes
    ):
        return True
    # 报错文本命中文件问题特征
    text = str(error).lower()
    return any(marker in text for marker in _FILE_PROBLEM_MARKERS)


def classify_fallback_error(error: BaseException) -> str | None:
    """判断这次失败**能不能**靠换引擎挽回。

    返回可降级的类别名（见 :data:`FALLBACK_CATEGORY_*`），不可降级返回 ``None``。

    可降级 = 引擎侧的可用性问题，换个引擎可能就好了：

    - 配额耗尽（quota）；
    - 限流（rate_limit）；
    - 网络超时（timeout）；
    - 服务端 5xx（server_error）；
    - 连接失败（connection）。

    不可降级 = 换引擎也是同样结果的失败：

    - 文件本身有问题（保真未过、内容损坏、格式不支持、加密）；
    - 上游明确拒绝（4xx 鉴权 / 参数错误）—— 那是配置问题，换引擎只会掩盖它。
    """
    # 文件本身有问题：一票否决
    if _looks_like_file_problem(error):
        return None
    # 超时（先于文本判定：TimeoutError 的文本往往不含任何关键词）
    if _is_timeout_error(error):
        return FALLBACK_CATEGORY_TIMEOUT
    # 连接失败
    if _is_connection_error(error):
        return FALLBACK_CATEGORY_CONNECTION
    # 文本判定：在线引擎把状态码与厂商文案都写进异常消息里
    text = str(error)
    lowered = text.lower()
    # 5xx：服务端故障
    if _HTTP_5XX_RE.search(text):
        return FALLBACK_CATEGORY_SERVER_ERROR
    # 限流
    if any(marker in lowered for marker in _RATE_LIMIT_MARKERS):
        return FALLBACK_CATEGORY_RATE_LIMIT
    # 配额耗尽
    if any(marker in lowered for marker in _QUOTA_MARKERS):
        return FALLBACK_CATEGORY_QUOTA
    # 认不出来：不降级（宁可失败也不做没有依据的重试）
    return None


def category_label(category: str | None) -> str:
    """降级类别 → 中文说明；未知类别原样返回。"""
    if not category:
        return "未知原因"
    return CATEGORY_LABELS.get(category, category)


def fallback_notice(
    from_engine: str,
    to_engine: str,
    category: str | None,
    reason: str,
) -> str:
    """降级事件的中文说明（写进日志与 doc_status 的 ``parse_warnings``）。

    面向用户说清三件事：**谁失败了**、**为什么**、**换成了谁**。
    """
    return (
        f"{from_engine} 解析失败（{category_label(category)}），"
        f"已自动改用本地 {to_engine} 引擎继续处理。原因：{reason}"
    )


def augment_error(error: BaseException, note: str) -> BaseException:
    """给原异常追加一句说明，返回**同类**的新异常。

    用于"已尝试降级但本地引擎不可用"这类场景：既保留原始异常类型
    （诊断层按类型/前缀判阶段），又让 ``error_msg`` 里带上降级说明。

    构造失败时退回 :class:`RuntimeError`（异常链仍然完整）。
    """
    message = f"{error}；{note}"
    try:
        new_error: BaseException = type(error)(message)
    except TypeError:
        # 某些异常类的构造签名不接受单个字符串
        new_error = RuntimeError(message)
    except Exception:  # noqa: BLE001 — 构造失败一律退回 RuntimeError
        # 其它构造异常（签名不匹配等）同样退回 RuntimeError
        new_error = RuntimeError(message)
    # 保留原始异常链：诊断层可以顺藤摸瓜找到根因
    new_error.__cause__ = error
    return new_error


def describe_engine_unavailable(engine: str) -> str:
    """目标引擎不可用时的中文说明（含它需要的配置项）。"""
    from lightrag.parser.registry import engine_endpoint_requirement

    requirement = engine_endpoint_requirement(engine)
    if requirement:
        return f"{engine} 引擎不可用（{requirement} 未配置或服务未启动）"
    return f"{engine} 引擎不可用"


__all__ = [
    "CATEGORY_LABELS",
    "DEFAULT_FALLBACK_ENGINE",
    "FALLBACK_CATEGORY_CONNECTION",
    "FALLBACK_CATEGORY_QUOTA",
    "FALLBACK_CATEGORY_RATE_LIMIT",
    "FALLBACK_CATEGORY_SERVER_ERROR",
    "FALLBACK_CATEGORY_TIMEOUT",
    "FALLBACK_ENV",
    "augment_error",
    "category_label",
    "classify_fallback_error",
    "describe_engine_unavailable",
    "fallback_notice",
    "fallback_target_engine",
]
