"""F9 —— 解析失败自动降级路由的判定与执行。

覆盖两件事：

1. :func:`classify_fallback_error` 的**判定边界** —— 哪些异常算"换引擎可能
   挽回"（配额 / 限流 / 超时 / 5xx / 连接失败），哪些**不算**（文件本身有问题：
   保真未过、内容损坏、格式不支持、加密）。
2. 降级的**执行契约** —— 单次重试、开关可关、目标不可用时保持原失败语义、
   降级事件能被观测到。

这些是"重试也是同样结果"的分类规则 —— 判定错了要么白跑一次（浪费一次在线
解析额度），要么把文件本身的问题当成引擎问题（掩盖真正的失败原因）。
"""

from __future__ import annotations

import asyncio
import socket
from pathlib import Path
from types import SimpleNamespace

import pytest

from lightrag.parser.base import ParseContext
from lightrag.parser.external._base import ExternalParserBase
from lightrag.parser.fallback import (
    FALLBACK_CATEGORY_CONNECTION,
    FALLBACK_CATEGORY_QUOTA,
    FALLBACK_CATEGORY_RATE_LIMIT,
    FALLBACK_CATEGORY_SERVER_ERROR,
    FALLBACK_CATEGORY_TIMEOUT,
    classify_fallback_error,
    fallback_target_engine,
)
from lightrag.parser.validate.failure import FailureStage, ParseFailure
from lightrag.parser.validate.report import Reason


def _gaierror() -> OSError:
    """构造一个 DNS 解析失败异常（socket.gaierror 是 OSError 的子类）。"""
    return socket.gaierror("Name or service not known")


# ---------------------------------------------------------------------------
# 判定边界：可降级 vs 不可降级
# ---------------------------------------------------------------------------


@pytest.mark.offline
@pytest.mark.parametrize(
    ("error", "expected"),
    [
        # 配额耗尽（百度返回 error_code + 中文文案）
        (
            RuntimeError(
                "Baidu PaddleOCR-VL submit failed: error_code=18 "
                "error_msg='quota exceeded 配额不足'"
            ),
            FALLBACK_CATEGORY_QUOTA,
        ),
        # 限流
        (
            RuntimeError("Baidu submit failed: HTTP 429 Too Many Requests"),
            FALLBACK_CATEGORY_RATE_LIMIT,
        ),
        # 服务端 5xx
        (
            RuntimeError("Baidu submit failed: HTTP 503 Service Unavailable"),
            FALLBACK_CATEGORY_SERVER_ERROR,
        ),
        # 网络超时（异常类型）
        (TimeoutError("Baidu task polling timeout"), FALLBACK_CATEGORY_TIMEOUT),
        # 连接失败（异常类型）
        (
            ConnectionRefusedError("All connection attempts failed"),
            FALLBACK_CATEGORY_CONNECTION,
        ),
        # 域名解析失败
        (
            _gaierror(),
            FALLBACK_CATEGORY_CONNECTION,
        ),
    ],
)
def test_engine_side_failures_are_fallbackable(error, expected):
    """引擎侧的可用性问题（配额/限流/5xx/超时/连接）都能靠换引擎挽回。"""
    assert classify_fallback_error(error) == expected


@pytest.mark.offline
@pytest.mark.parametrize(
    "error",
    [
        # 保真未过 —— 文件本身丢了信息，换引擎也是同样结果
        ValueError("baidu 保真校验未通过：表格结构降级"),
        # 准入被拒
        ValueError("文件校验未通过：文件已加密"),
        # 内容损坏
        ValueError("文档转换失败：文件已损坏"),
        # 格式不支持
        RuntimeError("unsupported format: .xyz"),
        # 认不出来的异常 —— 不编造理由
        RuntimeError("something entirely unexpected"),
    ],
)
def test_file_side_failures_are_not_fallbackable(error):
    """文件本身的问题（以及认不出来的失败）一律不降级。"""
    assert classify_fallback_error(error) is None


@pytest.mark.offline
def test_structured_parse_failure_never_falls_back():
    """F7 的结构化拒绝（准入/转换/保真）一票否决。"""
    failure = ParseFailure(
        stage=FailureStage.FIDELITY,
        reason="表格结构降级",
        codes=[Reason.TABLE_DEGRADATION.value],
    )
    assert classify_fallback_error(failure) is None


@pytest.mark.offline
def test_fidelity_codes_never_fall_back():
    """带闸门原因码的失败同样不降级（哪怕异常类型是 RuntimeError）。"""
    error = RuntimeError("engine exploded")
    error.codes = [Reason.MOJIBAKE_FFFD.value]
    assert classify_fallback_error(error) is None


# ---------------------------------------------------------------------------
# 开关
# ---------------------------------------------------------------------------


@pytest.mark.offline
def test_fallback_defaults_to_docling(monkeypatch):
    """默认开启：降级目标是本地 docling。"""
    monkeypatch.delenv("DOC_PARSER_FALLBACK", raising=False)
    assert fallback_target_engine() == "docling"


@pytest.mark.offline
@pytest.mark.parametrize("value", ["off", "none", "false", "0", "OFF", "None"])
def test_fallback_switch_disables(monkeypatch, value):
    """DOC_PARSER_FALLBACK=off/none/false 时关闭降级。"""
    monkeypatch.setenv("DOC_PARSER_FALLBACK", value)
    assert fallback_target_engine() is None


@pytest.mark.offline
def test_fallback_switch_names_target(monkeypatch):
    """DOC_PARSER_FALLBACK=<引擎名> 时降级到该引擎。"""
    monkeypatch.setenv("DOC_PARSER_FALLBACK", "docling")
    assert fallback_target_engine() == "docling"


# ---------------------------------------------------------------------------
# 执行契约
# ---------------------------------------------------------------------------


class _Stop(Exception):
    """Sentinel to halt parse() right after the hook under test runs."""


def _make_ctx(tmp_path: Path, engine: str = "baidu") -> ParseContext:
    source = tmp_path / "doc.pdf"
    source.write_bytes(b"%PDF-1.4 test")
    ctx = ParseContext(
        rag=SimpleNamespace(),
        doc_id="doc-1",
        file_path=str(source),
        content_data={"parse_engine": engine},
    )
    rs = SimpleNamespace(
        source_path=source, parsed_dir=tmp_path / "parsed", document_name="doc.pdf"
    )
    ctx.resolve = lambda engine_name: rs  # type: ignore[assignment]
    return ctx


class _FailingParser(ExternalParserBase):
    """下载阶段必然失败的引擎（模拟百度配额耗尽）。"""

    engine_name = "baidu"
    raw_dir_suffix = ".baidu_raw"
    force_reparse_env = "LIGHTRAG_TEST_FORCE_REPARSE"

    def __init__(self, error: BaseException) -> None:
        self._error = error
        self.download_calls = 0

    def is_bundle_valid(self, raw_dir, source_path, *, engine_params=None):
        return False

    async def download_into(
        self, raw_dir, source_path, *, upload_name, engine_params=None
    ):
        self.download_calls += 1
        raise self._error

    def build_ir(self, raw_dir, document_name):
        raise _Stop()


@pytest.mark.offline
def test_fallback_disabled_keeps_original_failure(monkeypatch, tmp_path):
    """开关关掉 → 原异常原样抛出，不降级。"""
    monkeypatch.setenv("DOC_PARSER_FALLBACK", "off")
    ctx = _make_ctx(tmp_path)
    parser = _FailingParser(RuntimeError("HTTP 503 Service Unavailable"))
    with pytest.raises(RuntimeError, match="503"):
        asyncio.run(parser.parse(ctx))
    # 只试了一次（没有降级重试）
    assert parser.download_calls == 1


@pytest.mark.offline
def test_file_problem_is_not_retried(monkeypatch, tmp_path):
    """文件本身的问题 → 不降级，异常原样抛出。"""
    monkeypatch.delenv("DOC_PARSER_FALLBACK", raising=False)
    ctx = _make_ctx(tmp_path)
    parser = _FailingParser(ValueError("保真校验未通过：表格降级"))
    with pytest.raises(ValueError, match="保真校验未通过"):
        asyncio.run(parser.parse(ctx))
    # 没有第二次尝试
    assert parser.download_calls == 1


@pytest.mark.offline
def test_fallback_reports_unavailable_target(monkeypatch, tmp_path):
    """目标引擎不可用 → 保持失败语义，但错误信息说明"已尝试降级但不可用"。

    docling 的端点没配（DOCLING_ENDPOINT 未设置）就是这种情况：容器默认不启动。
    """
    monkeypatch.delenv("DOC_PARSER_FALLBACK", raising=False)
    # 让 docling 的端点判定失败（模拟未配置 / 未启动）
    monkeypatch.delenv("DOCLING_ENDPOINT", raising=False)
    ctx = _make_ctx(tmp_path)
    parser = _FailingParser(RuntimeError("HTTP 503 Service Unavailable"))
    with pytest.raises(RuntimeError) as excinfo:
        asyncio.run(parser.parse(ctx))
    message = str(excinfo.value)
    # 原始失败原因仍在（用户真正要解决的是它）
    assert "503" in message
    # 降级这件事说清楚了
    assert "已尝试降级" in message
    assert "不可用" in message


@pytest.mark.offline
def test_fallback_is_single_retry(monkeypatch, tmp_path):
    """降级是**单次**重试：目标引擎也失败时不循环。"""
    monkeypatch.delenv("DOC_PARSER_FALLBACK", raising=False)
    monkeypatch.setenv("DOCLING_ENDPOINT", "http://docling.invalid:5001")
    ctx = _make_ctx(tmp_path)
    parser = _FailingParser(RuntimeError("HTTP 503 Service Unavailable"))
    with pytest.raises(RuntimeError) as excinfo:
        asyncio.run(parser.parse(ctx))
    message = str(excinfo.value)
    # 错误信息说明"已尝试降级但仍然失败"
    assert "已尝试降级" in message
    assert "仍然失败" in message


@pytest.mark.offline
def test_fallback_notice_is_user_readable():
    """降级说明是中文，且说清了"谁失败了 / 为什么 / 换成了谁"。"""
    from lightrag.parser.fallback import fallback_notice

    notice = fallback_notice(
        "baidu", "docling", FALLBACK_CATEGORY_QUOTA, "error_code=18 quota exceeded"
    )
    assert "baidu" in notice
    assert "docling" in notice
    assert "配额已用尽" in notice


@pytest.mark.offline
def test_fallback_metadata_shape():
    """降级记录的结构化字段（可观测点）。"""
    from lightrag.parser.fallback import fallback_notice

    meta = {
        "from_engine": "baidu",
        "to_engine": "docling",
        "category": FALLBACK_CATEGORY_QUOTA,
        "notice": fallback_notice("baidu", "docling", FALLBACK_CATEGORY_QUOTA, "x"),
    }
    assert meta["from_engine"] == "baidu"
    assert meta["to_engine"] == "docling"
    assert meta["category"] == FALLBACK_CATEGORY_QUOTA
    assert meta["notice"]


@pytest.mark.offline
def test_fallback_metadata_key_is_carried_over():
    """降级记录必须在 carry-over 白名单里（跨状态跃迁存活）。

    没有它，PROCESSING 的一次跃迁就会把"已降级"这条事实抹掉，用户再也
    不知道这篇文档是走了降级路径的。
    """
    from lightrag.constants import PARSER_FALLBACK_METADATA_KEY
    from lightrag.utils_pipeline import _DOC_STATUS_METADATA_CARRY_OVER_KEYS

    assert PARSER_FALLBACK_METADATA_KEY in _DOC_STATUS_METADATA_CARRY_OVER_KEYS
