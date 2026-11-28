"""失败诊断包（F7）的结构与分层测试。

背景
----
文档抽取失败时，用户原本只能看到一句 ``error_msg``：不知道是"文件本身不合格"
（准入）、"转换器坏了"（转换）、"转换丢了信息"（保真），还是"引擎/抽取阶段
出错"。F7 把这句话变成一份机器可读的诊断包::

    {
      "stage": "fidelity",       # 失败在哪一层
      "stageLabel": "保真校验",   # 同上，中文
      "reason": "TABLE_DEGRADATION",
      "message": "转换后表格结构降级……",
      "hint": "表格结构未被完整还原……",
      "codes": ["TABLE_DEGRADATION"],
      "details": {"metrics": {...}},
      "engine": "mdconv"
    }

本文件覆盖两件最容易做错的事：

1. **诊断必须跨状态跃迁存活** —— 文档 FAILED 之后还要能查到"当初为什么失败"，
   所以诊断键必须在 carry-over 白名单里，而重试（FAILED→PENDING）必须整体清掉。
2. **失败分层必须真的分得开** —— "转换失败"与"保真未过"是两种完全不同的
   用户动作（换文件 vs 换引擎），不能都退化成同一个 ``parse``。
"""

from __future__ import annotations

import pytest

from lightrag.constants import FAILURE_DIAGNOSTIC_METADATA_KEY
from lightrag.parser.validate.failure import (
    FailureStage,
    ParseFailure,
    build_failure_diagnostic,
    classify_parse_failure,
    repair_suggestions,
    stage_label,
)
from lightrag.parser.validate.gate_runner import fidelity_failure
from lightrag.parser.validate.report import Reason, Severity
from lightrag.utils_pipeline import (
    _DOC_STATUS_METADATA_ATTEMPT_KEYS,
    _DOC_STATUS_METADATA_CARRY_OVER_KEYS,
    doc_status_parse_failure_fields,
    doc_status_reset_metadata,
    doc_status_transition_metadata,
)

pytestmark = pytest.mark.offline


class _StubStatusDoc:
    """最小 doc_status 替身：只需要一个 metadata 字典。"""

    def __init__(self, metadata: dict | None = None) -> None:
        self.metadata = metadata if metadata is not None else {}


# ---------------------------------------------------------------------------
# 1. 诊断结构本身
# ---------------------------------------------------------------------------


def test_diagnostic_has_the_agreed_shape():
    """诊断包的字段集合是契约：前端与 Java 壳都按这些键读。"""
    failure = ParseFailure(
        stage=FailureStage.FIDELITY,
        reason="转换后表格结构降级",
        codes=[Reason.TABLE_DEGRADATION.value],
        engine="mdconv",
        hint="表格结构未被完整还原，请人工核对",
        details={"metrics": {"coverage": 0.21}},
    )

    diagnostic = build_failure_diagnostic(failure)

    assert diagnostic["stage"] == "fidelity"
    assert diagnostic["stageLabel"] == "保真校验"
    assert diagnostic["reason"] == Reason.TABLE_DEGRADATION.value
    assert diagnostic["message"] == "转换后表格结构降级"
    assert diagnostic["hint"] == "表格结构未被完整还原，请人工核对"
    assert diagnostic["codes"] == [Reason.TABLE_DEGRADATION.value]
    assert diagnostic["engine"] == "mdconv"
    # 证据：调用方给的指标 + 原始异常文本
    assert diagnostic["details"]["metrics"] == {"coverage": 0.21}
    assert "转换后表格结构降级" in diagnostic["details"]["error"]


def test_diagnostic_hint_falls_back_to_stage_default():
    """没有结构化 hint 时，按阶段给一句兜底建议——诊断包永远带得上行动指引。"""
    failure = ParseFailure(stage=FailureStage.MERGE, reason="写入图谱失败")

    diagnostic = build_failure_diagnostic(failure)

    assert diagnostic["stage"] == "merge"
    assert diagnostic["hint"]
    assert "Neo4j" in diagnostic["hint"]


def test_plain_exception_is_classified_into_a_stage():
    """普通异常（第三方引擎抛的 RuntimeError）也能落到某一层，而不是没有诊断。"""
    diagnostic = build_failure_diagnostic(RuntimeError("engine exploded"))

    assert diagnostic["stage"] == FailureStage.PARSE.value
    assert diagnostic["message"] == "engine exploded"
    # 没有原因码时用阶段名兜底，字段永远存在
    assert diagnostic["reason"] == FailureStage.PARSE.value
    assert diagnostic["codes"] == []


def test_stage_label_of_unknown_stage_is_parse():
    """未知阶段不抛异常，回落到"引擎解析"。"""
    assert stage_label("not-a-stage") == "引擎解析"
    assert stage_label(None) == "引擎解析"


# ---------------------------------------------------------------------------
# 2. 失败分层：转换失败 vs 保真失败必须分得开
# ---------------------------------------------------------------------------


def test_conversion_failure_and_fidelity_failure_are_different_stages():
    """两种失败的行动指引完全不同，不能退化成同一个阶段。

    - 转换失败：转换器本身处理不了这个文件 → 换引擎 / 换文件；
    - 保真未过：转换成功了，但信息丢了 → 换引擎保住信息。
    """
    conversion_failure = ParseFailure(
        stage=FailureStage.CONVERSION,
        reason="mdconv 转换失败：不支持的压缩格式",
        engine="mdconv",
        message="mdconv 转换失败：不支持的压缩格式",
    )
    fidelity_failure_ = ParseFailure(
        stage=FailureStage.FIDELITY,
        reason="表格结构降级",
        codes=[Reason.TABLE_DEGRADATION.value],
        engine="mdconv",
        message="mdconv 保真校验未通过：表格结构降级",
    )

    conversion_diag = build_failure_diagnostic(conversion_failure)
    fidelity_diag = build_failure_diagnostic(fidelity_failure_)

    assert conversion_diag["stage"] == "conversion"
    assert fidelity_diag["stage"] == "fidelity"
    assert conversion_diag["stageLabel"] != fidelity_diag["stageLabel"]
    assert conversion_diag["hint"] != fidelity_diag["hint"]


def test_gate_runner_fidelity_failure_is_tagged_as_fidelity():
    """保真闸门自己抛出的异常必须带 FIDELITY 阶段 + 原因码。"""
    from lightrag.parser.validate.fidelity import FidelityResult, SourceFacts

    report = _fidelity_report_with_fatal_finding()
    result = FidelityResult(report=report, metrics={"coverage": 0.1})

    failure = fidelity_failure("mdconv", result)

    assert failure.stage is FailureStage.FIDELITY
    assert Reason.TABLE_DEGRADATION.value in failure.codes
    # 诊断包能把它读成"保真未过"，并带上闸门量化指标作为证据
    diagnostic = build_failure_diagnostic(failure)
    assert diagnostic["stage"] == "fidelity"
    assert diagnostic["reason"] == Reason.TABLE_DEGRADATION.value
    assert diagnostic["details"]["metrics"] == {"coverage": 0.1}


def test_conversion_failure_keeps_its_own_stage_through_classification():
    """结构化异常在分类时不被阶段前缀猜测覆盖。"""
    failure = ParseFailure(
        stage=FailureStage.CONVERSION,
        reason="转换失败：文件损坏",
        message="mdconv 转换失败：文件损坏",
    )

    stage, reason, codes = classify_parse_failure(failure)

    assert stage is FailureStage.CONVERSION
    assert reason == "转换失败：文件损坏"
    assert codes == []


# ---------------------------------------------------------------------------
# 3. 诊断跨状态跃迁存活
# ---------------------------------------------------------------------------


def test_diagnostic_key_is_carried_over():
    """诊断必须在 carry-over 白名单里 —— FAILED 之后还要能查到。"""
    assert FAILURE_DIAGNOSTIC_METADATA_KEY in _DOC_STATUS_METADATA_CARRY_OVER_KEYS
    # 平铺的失败字段与诊断包是同一事实的两个视图，寿命必须一致
    assert "failure_stage" in _DOC_STATUS_METADATA_CARRY_OVER_KEYS
    assert "failure_reason" in _DOC_STATUS_METADATA_CARRY_OVER_KEYS
    assert "failure_codes" in _DOC_STATUS_METADATA_CARRY_OVER_KEYS


def test_diagnostic_survives_a_state_transition():
    """PARSING → ANALYZING → … → FAILED 的跃迁不能把诊断冲掉。"""
    diagnostic = build_failure_diagnostic(
        ParseFailure(stage=FailureStage.FIDELITY, reason="表格结构降级")
    )
    status_doc = _StubStatusDoc(
        {
            FAILURE_DIAGNOSTIC_METADATA_KEY: diagnostic,
            "failure_stage": "fidelity",
            "failure_reason": "表格结构降级",
            "failure_codes": [],
        }
    )

    carried = doc_status_transition_metadata(status_doc)

    assert carried[FAILURE_DIAGNOSTIC_METADATA_KEY] == diagnostic
    assert carried["failure_stage"] == "fidelity"


def test_diagnostic_is_dropped_on_retry_reset():
    """重试（FAILED→PENDING）必须清掉上一次的诊断，否则旧原因会盖住新一次。"""
    diagnostic = build_failure_diagnostic(
        ParseFailure(stage=FailureStage.FIDELITY, reason="表格结构降级")
    )
    status_doc = _StubStatusDoc(
        {
            FAILURE_DIAGNOSTIC_METADATA_KEY: diagnostic,
            "failure_stage": "fidelity",
            "failure_reason": "表格结构降级",
            "failure_codes": [],
            "process_options": "i",
        }
    )

    reset = doc_status_reset_metadata(status_doc)

    assert FAILURE_DIAGNOSTIC_METADATA_KEY not in reset
    assert "failure_stage" not in reset
    # 但处理指令必须留着
    assert reset["process_options"] == "i"
    # 它仍属"本次尝试"的字段（触发已 PENDING 文档的元数据规范化）
    assert FAILURE_DIAGNOSTIC_METADATA_KEY in _DOC_STATUS_METADATA_ATTEMPT_KEYS


def test_parse_failure_fields_write_the_diagnostic():
    """解析失败落 doc_status 时要同时写平铺字段与完整诊断包。"""
    failure = ParseFailure(
        stage=FailureStage.CONVERSION,
        reason="转换失败：不支持的格式",
        codes=[Reason.ZERO_OUTPUT.value],
        engine="mdconv",
    )

    _extra, metadata = doc_status_parse_failure_fields(
        failure,
        status_doc=_StubStatusDoc({}),
        engine_hint="mdconv",
    )

    assert metadata["failure_stage"] == "conversion"
    assert metadata["failure_codes"] == [Reason.ZERO_OUTPUT.value]
    diagnostic = metadata[FAILURE_DIAGNOSTIC_METADATA_KEY]
    assert diagnostic["stage"] == "conversion"
    assert diagnostic["reason"] == Reason.ZERO_OUTPUT.value
    assert diagnostic["hint"]
    assert diagnostic["engine"] == "mdconv"


# ---------------------------------------------------------------------------
# 4. error_stage 必须跟着失败阶段走（不再恒为 "parse"）
# ---------------------------------------------------------------------------


def test_error_stage_follows_the_failure_stage():
    """``metadata.error_stage`` 必须与 ``failure_stage`` 同值。

    之前它恒为 ``"parse"``，于是"转换失败""保真未过""引擎不可达"
    在下游看来是同一件事——用户分不清该换文件还是该换引擎。
    """
    failure = ParseFailure(
        stage=FailureStage.FIDELITY,
        reason="表格结构降级",
        codes=[Reason.TABLE_DEGRADATION.value],
    )

    _extra, metadata = doc_status_parse_failure_fields(
        failure,
        status_doc=_StubStatusDoc({}),
    )

    assert metadata["error_stage"] == "fidelity"
    assert metadata["error_stage"] == metadata["failure_stage"]
    # 旧消费者仍认得 error_type
    assert metadata["error_type"] == "file_extraction_error"


def test_error_stage_is_parse_for_an_unclassifiable_failure():
    """认不出阶段的普通异常仍归到 parse（向后兼容的兜底）。"""
    _extra, metadata = doc_status_parse_failure_fields(
        RuntimeError("engine exploded"),
        status_doc=_StubStatusDoc({}),
    )

    assert metadata["error_stage"] == "parse"
    assert metadata["failure_stage"] == "parse"


# ---------------------------------------------------------------------------
# 5. 修复建议：按阶段给出可执行的中文指引
# ---------------------------------------------------------------------------


def test_admission_failure_suggests_changing_the_file():
    """准入失败 → 建议换一份文件（另存为标准格式）。"""
    suggestions = repair_suggestions(
        FailureStage.ADMISSION,
        codes=[Reason.EXTENSION_MISMATCH.value],
    )

    assert suggestions
    assert any("另存为" in s for s in suggestions)


def test_fidelity_failure_reports_the_coverage_loss():
    """保真失败 → 建议里要带上"仅剩原文 X%"这个量化结论。"""
    suggestions = repair_suggestions(
        FailureStage.FIDELITY,
        fidelity={"metrics": {"coverage_ratio": 0.21}},
    )

    assert any("21%" in s for s in suggestions)
    assert any("引擎" in s for s in suggestions)


def test_unreachable_engine_suggests_fixing_the_service():
    """引擎连不上 → 建议指向服务本身，而不是让用户去改文件。"""
    suggestions = repair_suggestions(
        FailureStage.PARSE,
        message="Baidu PaddleOCR-VL submit failed: error_code=17",
        engine="baidu",
    )

    assert any("配额" in s or "鉴权" in s for s in suggestions)


def test_unknown_stage_yields_no_fabricated_suggestion():
    """阶段认不出来时不给建议——宁可空着，也不编一句像回事的话。"""
    assert repair_suggestions("not-a-stage") == []
    assert repair_suggestions(None) == []


def test_suggestions_are_deduplicated_and_ordered():
    """同一句建议只出现一次；最具体的（异常自带的 hint）在最前。"""
    suggestions = repair_suggestions(
        FailureStage.FIDELITY,
        hint="请人工核对表格内容",
        codes=[Reason.TABLE_DEGRADATION.value],
    )

    assert suggestions[0] == "请人工核对表格内容"
    assert len(suggestions) == len(set(suggestions))


# ---------------------------------------------------------------------------
# 辅助
# ---------------------------------------------------------------------------


def _fidelity_report_with_fatal_finding():
    """构造一份带致命发现的校验报告（表格降级）。"""
    from lightrag.parser.validate.report import AdmissibilityReport

    report = AdmissibilityReport()
    report.add(
        Reason.TABLE_DEGRADATION,
        "转换后表格结构降级，丢失了大部分单元格",
        hint="表格结构未被完整还原，该文档的表格类知识点会失真",
        severity=Severity.FATAL,
        lost=30,
        source_cells=100,
    )
    return report
