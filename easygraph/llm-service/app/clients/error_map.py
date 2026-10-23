"""把 LLM 上游异常翻译成"能指导运维"的错误码。"""
# 为什么需要：
#   厂商 SDK 抛出的原始异常是英文（401 Invalid API Key / 429 rate limit），
#   Java 壳和前端拿到后只能显示"服务不可用"，管理员并不知道该改哪里。
#   这里统一归类成稳定错误码，随 NDJSON error 帧一起下发：
#     - LLM_AUTH_FAILED    Key 无效 / 过期 / 被禁用（401/403）
#     - LLM_QUOTA_EXCEEDED 余额不足 / 配额耗尽 / 限流（429 或文案命中）
#     - LLM_UPSTREAM       其它上游故障
# 约定：本模块只做分类，不打印密钥内容。
# 让类型注解在旧版本 Python 上也能用（dict[str, Any] 这类写法需要它）
from __future__ import annotations

# Any：异常类型来自不同 SDK（openai / httpx / langchain），字段形态不统一，只能用动态访问
from typing import Any


# 内部工具：从异常对象里挖出 HTTP 状态码，挖不到返回 0
def _status_of(e: Exception) -> int:
    """尽力从异常里取 HTTP 状态码（不同 SDK 字段位置不同）。"""
    # openai / langchain 风格：异常对象自带 status_code
    status = getattr(e, "status_code", None)
    # 取到整数才认，否则可能是 None 或者其他奇怪类型，继续往 response 上找
    if isinstance(status, int):
        # 直接命中，返回状态码给上层做 401/403/429 判断
        return status
    # httpx.HTTPStatusError：状态码在 response 上
    resp = getattr(e, "response", None)
    # 只有真的挂了 response 对象才继续往下取
    if resp is not None:
        # 从 response 上取状态码，字段名同样是 status_code
        code = getattr(resp, "status_code", None)
        # 同样要求是整数，避免取到 Mock 或字符串
        if isinstance(code, int):
            # 拿到 HTTP 状态码，后续按它分类
            return code
    # 三条路都没取到：返回 0 表示"未知状态码"，让上层只按文案关键字判断
    return 0


# 内部工具：提取异常的可读文案，兼容上下游多层包装
def _message_of(e: Exception) -> str:
    """取异常文本（含 cause 链），统一小写方便关键字匹配。"""
    # 先把异常本身的文本放进列表；有的 SDK 真正原因在外层文案里
    parts: list[str] = [str(e)]
    # 取 cause（被包装的原始异常），openai SDK 常把 httpx 异常包一层
    cause = getattr(e, "__cause__", None)
    # 有 cause 就把它的文本也拼进来，否则像"connection error"这种外层文案会丢掉真正原因
    if cause is not None:
        # 追加内层异常的文本
        parts.append(str(cause))
    # 用空格拼接并整体转小写，后面做大小写无关的关键字匹配
    return " ".join(parts).lower()


# 对外入口：把任意 LLM 异常分类成前端可直接消费的错误码结构
def classify_llm_error(e: Exception) -> dict[str, Any]:
    """返回可直接放进 error 帧的 {code, error}。"""
    # 先取 HTTP 状态码，能取到就优先按码分类，最准确
    status = _status_of(e)
    # 再取异常文本，状态码取不到时靠关键字兜底
    text = _message_of(e)

    # 1) 认证类：Key 无效 / 过期 / 被禁用
    if status in (401, 403) or any(k in text for k in (
            # 各种厂商的认证失败文案，命中任意一个都归到"密钥问题"
            "invalid api key", "invalid_api_key", "unauthorized",
            # authentication 覆盖 "authentication failed" 这类句式
            "authentication", "incorrect api key", "api key not valid")):
        # 返回稳定错误码 + 面向管理员的可操作提示（让运维知道去改 .env）
        return {
            # 前端/Java 壳按这个码决定展示"密钥无效"而不是笼统的"服务不可用"
            "code": "LLM_AUTH_FAILED",
            # 提示里明确说明要改 .env 的 API Key，重试没用
            "error": "AI 服务密钥无效或已过期，请联系管理员更新 .env 中的 API Key",
        # 字典到此结束，两个字段构成一帧 error 帧的载荷
        }

    # 2) 额度/限流类
    if status == 429 or any(k in text for k in (
            # 429 状态码最直接；有些厂商用 200 包错误体，只能靠文案关键字识别
            "rate limit", "rate_limit", "too many requests",
            # 余额/配额相关文案：insufficient_quota、balance、exceeded your current quota
            "insufficient", "quota", "balance", "exceeded your current quota")):
        # 返回额度类错误码：这类问题通常等一会儿或充值就能恢复
        return {
            # 前端据此提示"稍后重试或联系管理员"，而不是让用户反复点重试
            "code": "LLM_QUOTA_EXCEEDED",
            # 明确告知是额度/限流，不是系统故障
            "error": "AI 服务额度不足或触发限流，请稍后重试或联系管理员",
        # 字典到此结束，同样是 code + error 两个字段
        }

    # 3) 其它上游故障
    # 既不是认证也不是额度问题：统一归到上游故障，原文透出便于排障
    return {"code": "LLM_UPSTREAM", "error": str(e)}
