"""结构化的解析失败诊断（F7）。

问题
----
用户上传失败时，光有 ``error_msg`` 一句文本是不够的：

- 准入被拒（admission）、转换失败（conversion）、保真未过（fidelity）、
  引擎解析失败（parse）—— 四种失败对用户的行动建议完全不同，
  但如果都只写成一句"解析失败"，用户就不知道该换文件还是该换引擎；
- 文本也不是机器可读的：运维想统计"上周有多少文档死在保真闸门上"，
  只能去正则匹配中文句子。

本模块提供
----------
- :class:`FailureStage` —— 失败发生在哪一层（准入/转换/保真/解析/抽取/合并）；
- :class:`ParseFailure` —— 带 ``stage`` / ``reason`` / ``codes`` 三个结构化字段
  的异常。``reason`` 是一句可读的中文说明，``codes`` 是机器可读的原因码列表
  （取自 :class:`~lightrag.parser.validate.report.Reason` 枚举）；
- :func:`classify_parse_failure` —— 把任意异常归类成一个
  ``(stage, reason, codes)`` 三元组，让没有结构化异常的失败路径
  （比如第三方引擎抛的 RuntimeError）也能落进同一套字段里。
- :func:`repair_suggestions` —— 按阶段 + 报告内容生成**可执行的中文修复
  建议**列表（"该换文件"还是"该换引擎"），供诊断端点直接透给用户。

设计约束
--------
1. ``ParseFailure`` 继承 ``ValueError``：保真闸门与 mdconv 转换失败原本就抛
   ``ValueError``，继承它保证既有 ``except ValueError`` 的调用方不需要改。
2. ``codes`` 用 :class:`Reason` 的取值（``"TABLE_DEGRADATION"`` 这类大写码），
   与准入拒绝 detail 尾部括号里的原因码同源 —— 上游、Java 壳、前端
   三处因此可以共用一套码表。
3. 分类只做"尽力而为"：认不出来时归到 :attr:`FailureStage.PARSE`，
   绝不编造原因码。
"""

from __future__ import annotations

import re
from enum import Enum
from typing import Any

from lightrag.parser.validate.report import Reason, Severity


class FailureStage(str, Enum):
    """解析失败发生在哪一层。

    六个取值覆盖了从"文件进门"到"知识进图"的完整链路，
    用户据此判断该做什么：

    - ``ADMISSION`` —— 文件本身不合格（空文件/加密/格式不对），还没进流水线；
    - ``CONVERSION`` —— 文档转 Markdown 这一步失败（转换器坏了/不支持该结构）；
    - ``FIDELITY`` —— 转换成功了，但信息丢了（表格/公式/覆盖率不达标）；
    - ``PARSE`` —— 引擎解析本身失败（引擎报错、产物为空、双渲染不一致）；
    - ``ANALYZE`` —— 多模态分析（VLM）阶段失败；
    - ``EXTRACT`` —— 实体/关系抽取阶段失败；
    - ``MERGE`` —— 实体/关系合并入图阶段失败。
    """

    ADMISSION = "admission"
    CONVERSION = "conversion"
    FIDELITY = "fidelity"
    PARSE = "parse"
    ANALYZE = "analyze"
    EXTRACT = "extract"
    MERGE = "merge"


#: 各阶段对应的中文名（前端/诊断文案用）。
STAGE_LABELS: dict[FailureStage, str] = {
    FailureStage.ADMISSION: "准入校验",
    FailureStage.CONVERSION: "结构化转换",
    FailureStage.FIDELITY: "保真校验",
    FailureStage.PARSE: "引擎解析",
    FailureStage.ANALYZE: "多模态分析",
    FailureStage.EXTRACT: "实体抽取",
    FailureStage.MERGE: "图谱合并",
}


#: 消息里出现这些前缀时，可据此判定失败阶段（与各引擎抛出的文案约定一致）。
#: 顺序有意义：先匹配更具体的。
_STAGE_PREFIX_PATTERNS: tuple[tuple[re.Pattern[str], FailureStage], ...] = (
    (re.compile(r"文件校验未通过"), FailureStage.ADMISSION),
    (re.compile(r"保真校验未通过"), FailureStage.FIDELITY),
    (re.compile(r"转换失败"), FailureStage.CONVERSION),
)


#: 各阶段的兜底修复建议。用户在诊断包里最需要的就是"接下来该做什么"，
#: 而失败原因本身（"表格降级"）并不蕴含行动指引，所以按阶段给一句默认建议。
#: 具体的闸门发现自带更精确的 ``hint``，会覆盖这里的兜底文案。
STAGE_HINTS: dict[FailureStage, str] = {
    FailureStage.ADMISSION: "文件未通过准入校验，请确认格式、内容与加密状态后重新上传。",
    FailureStage.CONVERSION: "文档转换为 Markdown 失败，请检查文件结构是否损坏，或改用其他解析引擎重试。",
    FailureStage.FIDELITY: "转换后的内容未达到保真要求，请更换文件来源或改用其它解析引擎。",
    FailureStage.PARSE: "解析引擎处理该文件时出错，请查看错误消息并确认引擎服务可用。",
    FailureStage.ANALYZE: "多模态分析（VLM）阶段出错，请检查视觉模型配置与图片资源是否可访问。",
    FailureStage.EXTRACT: "实体/关系抽取阶段出错，请检查 AI 服务（llm-service）与模型密钥配置。",
    FailureStage.MERGE: "结果写入知识图谱时出错，请检查图数据库（Neo4j）连接与存储空间。",
}


def stage_label(stage: FailureStage | str | None) -> str:
    """返回阶段的中文名；未知阶段返回 ``"解析"``。"""
    if isinstance(stage, FailureStage):
        return STAGE_LABELS[stage]
    try:
        return STAGE_LABELS[FailureStage(str(stage))]
    except (ValueError, KeyError):
        return STAGE_LABELS[FailureStage.PARSE]


class ParseFailure(ValueError):
    """带结构化诊断信息的解析失败异常。

    参数：
    - ``stage``：失败阶段（:class:`FailureStage`）；
    - ``reason``：一句可读的中文说明（面向用户）；
    - ``codes``：机器可读的原因码列表（:class:`Reason` 的取值字符串）。
    """

    def __init__(
        self,
        *,
        stage: FailureStage,
        reason: str,
        codes: list[str] | None = None,
        engine: str | None = None,
        message: str | None = None,
        hint: str = "",
        details: dict[str, object] | None = None,
    ) -> None:
        # 父类消息：默认"阶段 + 原因"，便于旧调用方（只读 str(e)）也能看懂；
        # 调用方可以传 message 保留自己既有的文案约定（如"mdconv 转换失败：…"）
        super().__init__(message or f"{stage_label(stage)}失败：{reason}")
        # 失败阶段
        self.stage = stage
        # 可读原因
        self.reason = reason
        # 机器可读原因码（去重且保序）
        self.codes: list[str] = list(dict.fromkeys(codes or []))
        # 出错的引擎名（可空）
        self.engine = engine
        # 修复建议（面向用户；诊断包优先用它，没有才按阶段兜底）
        self.hint = hint
        # 结构化证据（各阶段指标等；诊断包的 details 会带上它）
        self.details: dict[str, object] = dict(details or {})

    def to_metadata(self) -> dict[str, object]:
        """转成可直接写进 ``doc_status.metadata`` 的字段。"""
        return {
            "failure_stage": self.stage.value,
            "failure_reason": self.reason,
            "failure_codes": list(self.codes),
        }


def _codes_from_report(report: object) -> list[str]:
    """从一个 ``AdmissibilityReport`` 里取致命原因码。"""
    # report 可能是 None（调用方没跑闸门）
    if report is None:
        return []
    # fatal_reasons 是列表
    fatal = getattr(report, "fatal_reasons", None)
    if not isinstance(fatal, list):
        return []
    # 只取致命项：WARN 级不影响入库，不该出现在"为什么失败"里
    return [getattr(r, "value", str(r)) for r in fatal]


def classify_parse_failure(
    error: BaseException,
    *,
    stage: FailureStage | None = None,
    engine: str | None = None,
) -> tuple[FailureStage, str, list[str]]:
    """把任意异常归类成 ``(stage, reason, codes)``。

    已经是 :class:`ParseFailure` 的异常直接用它的结构化字段。
    其它异常按消息前缀猜阶段（保真/转换/准入的中文前缀是各引擎的约定），
    猜不出来就归到 :attr:`FailureStage.PARSE`。

    ``reason`` 取异常的文本消息；消息为空时退回异常类名（与
    ``doc_status_parse_failure_fields`` 的既有行为一致，避免
    ``error_msg`` 变成空串）。
    """
    # 结构化异常：直接采信它的字段
    if isinstance(error, ParseFailure):
        return error.stage, error.reason, list(error.codes)

    # 异常文本（空则用类名）
    text = str(error).strip()
    if not text:
        text = type(error).__name__

    # 调用方给了阶段就采信（调用方比文本更了解上下文）
    if stage is not None:
        return stage, text, []

    # 按消息前缀猜阶段
    for pattern, guessed in _STAGE_PREFIX_PATTERNS:
        if pattern.search(text):
            return guessed, text, []

    # 猜不出来：归到引擎解析失败
    return FailureStage.PARSE, text, []


def reason_codes_of(report: object) -> list[str]:
    """公开入口：取一份校验报告里的致命原因码。"""
    return _codes_from_report(report)


def _report_hint(report: object) -> str:
    """从一份闸门报告里取最贴切的修复建议。

    闸门产出的每条发现都自带 ``hint``（"请去掉密码后重新导出"这种），
    比按阶段给的兜底文案有用得多。致命项优先——只有致命项才会让文档失败。
    """
    findings = list(getattr(report, "findings", None) or [])
    if not findings:
        return ""
    fatal = [f for f in findings if getattr(f, "severity", None) is Severity.FATAL]
    for finding in fatal or findings:
        hint = getattr(finding, "hint", "") or ""
        if hint:
            return hint
    return ""


#: 原因码 → 面向用户的修复建议。
#:
#: 闸门报告里的 ``hint`` 已经带了不少建议，但它们只覆盖闸门自己发现的那几类；
#: 这里补齐的是"同一个原因码在不同上下文里该怎么修"（换文件 / 换引擎 /
#: 换格式），让诊断包在只有原因码时也能给出可执行的行动指引。
_REASON_SUGGESTIONS: dict[str, str] = {
    "EXTENSION_MISMATCH": "文件内容与扩展名不符，请另存为标准 PDF / Word 后重新上传。",
    "UNSUPPORTED_FORMAT": "暂不支持该文件格式，请另存为标准 PDF / Word / Markdown 后重新上传。",
    "EMPTY_FILE": "文件内容为空，请重新选择文件后上传。",
    "TOO_LARGE": "文件超过大小上限，请压缩或拆分后再上传。",
    "CORRUPT_UNREADABLE": "文件无法读取（可能已损坏），请在本地打开确认完好后重新上传。",
    "ENCRYPTED": "文件已加密，请去掉密码保护后重新上传。",
    "SCAN_NO_TEXT_LAYER": "文档包含没有文本层的扫描页，需要走 OCR / 图像解析分支。",
    "IMAGE_ONLY": "整页都是图片，需要走 OCR / 图像解析分支。",
    "ZERO_OUTPUT": "转换后没有产出任何文字内容，请确认文件正文非空或更换文件版本。",
    "LOW_YIELD": "转换后内容偏少，建议人工抽查抽取结果。",
    "MOJIBAKE_PUA": "转换结果含私用区字符（原文字体嵌入缺失的典型症状），请改用带标准编码的文件版本。",
    "MOJIBAKE_FFFD": "转换结果含解码失败字符，请另存为标准 PDF / Word 后重试。",
    "ENCODING_MOIBAKE": "原文件编码异常，请另存为 UTF-8 文本或标准 Office 格式后重试。",
    "CONTROL_CHARS": "原文含异常控制字符，抽取结果可能不完整，建议更换文件版本。",
    "PAGE_MISSING": "有页面没有进入转换结果，该文档不适合入库，建议更换文件版本。",
    "TABLE_DEGRADATION": "表格结构未被完整还原，表格类知识点会失真，建议改用其它解析引擎或人工核对。",
    "FORMULA_LOSS": "公式未被完整识别，公式类知识点会失真，建议改用其它解析引擎或人工核对。",
    "READING_ORDER": "阅读顺序被打乱，建议改用其它解析引擎或人工核对。",
    "HEADING_HIERARCHY": "章节层级可能被压平，知识点归属会偏移，建议人工核对。",
}


#: 解析引擎"不可用"的判定规则：(引擎名, 报错特征, 建议)。
#:
#: "引擎没配好 / 配额用尽"与"文件本身有问题"是完全不同的两件事，用户要做的
#: 动作也完全不同（前者找运维，后者换文件）。这里按引擎各自的配置项与
#: 鉴权特征来识别，命中就给一句能直接照做的建议。
_ENGINE_UNAVAILABLE_RULES: tuple[tuple[str, tuple[str, ...], str], ...] = (
    (
        "baidu",
        ("BAIDU_API_KEY", "BAIDU_SECRET_KEY"),
        "百度解析服务未配置：请在 LightRAG 容器补齐 BAIDU_API_KEY / "
        "BAIDU_SECRET_KEY 后重试。",
    ),
    (
        "baidu",
        ("error_code=", "HTTP 401", "HTTP 403", "quota", "配额"),
        "百度解析服务配额已用尽或鉴权失败：请检查 BAIDU_API_KEY / "
        "BAIDU_SECRET_KEY 与账号配额后重试。",
    ),
    (
        "docling",
        ("DOCLING_ENDPOINT is required",),
        "Docling 解析服务未配置：请在 LightRAG 容器补齐 DOCLING_ENDPOINT 后重试。",
    ),
    (
        "mineru",
        ("MINERU_LOCAL_ENDPOINT is required", "MINERU_API_TOKEN"),
        "MinerU 解析服务未配置：请补齐端点地址 / API Token 后重试。",
    ),
)

#: 引擎"连不上"的判定特征（各引擎共用）。
_ENGINE_UNREACHABLE_MARKERS: tuple[str, ...] = (
    "Connection refused",
    "ConnectError",
    "All connection attempts failed",
    "Name or service not known",
    "Temporary failure in name resolution",
)


def _coerce_stage(stage: FailureStage | str | None) -> FailureStage | None:
    """把任意阶段表示收敛成 :class:`FailureStage`；认不出来返回 None。"""
    if isinstance(stage, FailureStage):
        return stage
    if stage is None:
        return None
    try:
        return FailureStage(str(stage))
    except (ValueError, TypeError):
        return None


def _admission_suggestion(report: dict[str, Any] | None) -> str:
    """从准入报告里取最贴切的修复建议（致命发现优先）。"""
    if not isinstance(report, dict):
        return ""
    findings = report.get("findings")
    if not isinstance(findings, list):
        return ""
    fatal = [f for f in findings if isinstance(f, dict) and f.get("severity") == "fatal"]
    for finding in fatal or findings:
        if isinstance(finding, dict):
            hint = str(finding.get("hint") or "").strip()
            if hint:
                return hint
    return ""


def _fidelity_suggestion(report: dict[str, Any] | None) -> str:
    """从保真报告里取最贴切的修复建议（覆盖率量化最能说明"丢了多少"）。"""
    if not isinstance(report, dict):
        return ""
    metrics = report.get("metrics")
    if not isinstance(metrics, dict):
        return ""
    coverage = metrics.get("coverage_ratio")
    if isinstance(coverage, (int, float)) and not isinstance(coverage, bool):
        return (
            f"转换后仅剩原文 {coverage:.0%} 的字符量，"
            "建议更换文件版本或改用其它解析引擎。"
        )
    return _report_hint(report)


def _engine_unavailable_suggestion(
    engine: str | None, message: str | None
) -> str:
    """识别"解析引擎不可用"（未配置 / 配额用尽 / 连不上）。"""
    text = message or ""
    if not text:
        return ""
    lowered = text.lower()
    # 连不上：所有引擎共用同一套网络错误特征
    if any(marker in text for marker in _ENGINE_UNREACHABLE_MARKERS):
        return (
            "解析服务不可达：请确认对应解析引擎已启动，且端点地址配置正确后重试。"
        )
    engine_key = (engine or "").strip().lower()
    for name, markers, suggestion in _ENGINE_UNAVAILABLE_RULES:
        # 引擎名要么来自 metadata，要么出现在报错文本里
        if engine_key and engine_key != name:
            continue
        if not engine_key and name not in lowered:
            continue
        if any(marker in text for marker in markers):
            return suggestion
    return ""


def repair_suggestions(
    stage: FailureStage | str | None,
    *,
    reason: str | None = None,
    codes: list[str] | None = None,
    message: str | None = None,
    hint: str | None = None,
    admission: dict[str, Any] | None = None,
    fidelity: dict[str, Any] | None = None,
    engine: str | None = None,
) -> list[str]:
    """生成可执行的中文修复建议列表（按优先级排列、去重）。

    建议的来源按"越具体越靠前"排序：

    1. 结构化异常自带的 ``hint`` —— 贴着这一次失败写的，最准；
    2. 原因码对应的建议（``TABLE_DEGRADATION`` → 换引擎 / 人工核对表格）；
    3. 阶段 + 报告内容推出的建议（准入的致命发现、保真的覆盖率、引擎不可用）；
    4. 阶段兜底建议（:data:`STAGE_HINTS`）。

    返回空列表表示"给不出任何指引"——调用方据此展示"暂无修复建议"，
    而不是编一句听起来像回事的话。
    """
    out: list[str] = []

    def _add(text: str | None) -> None:
        if not text:
            return
        cleaned = str(text).strip()
        if cleaned and cleaned not in out:
            out.append(cleaned)

    resolved = _coerce_stage(stage)

    # 1) 结构化异常自带的建议
    _add(hint)
    # 2) 原因码 → 建议
    for code in codes or []:
        _add(_REASON_SUGGESTIONS.get(str(code)))
    # 3) 阶段 + 报告 / 报错内容 → 建议
    if resolved is FailureStage.ADMISSION:
        _add(_admission_suggestion(admission))
    elif resolved is FailureStage.FIDELITY:
        _add(_fidelity_suggestion(fidelity))
    elif resolved is FailureStage.PARSE:
        _add(_engine_unavailable_suggestion(engine, message))
    # 4) 阶段兜底
    if resolved is not None:
        _add(STAGE_HINTS.get(resolved))

    return out


def build_failure_diagnostic(
    error: BaseException,
    *,
    stage: FailureStage | None = None,
    engine: str | None = None,
    report: object | None = None,
    details: dict[str, object] | None = None,
) -> dict[str, object]:
    """把一次失败翻译成可机器读取的诊断包。

    诊断包是写进 ``doc_status.metadata["failure_diagnostic"]`` 的结构，
    也是 ``GET /documents/{doc_id}/validation`` 响应里 ``diagnostic`` 字段的
    来源。形状固定：

    .. code-block:: json

        {
          "stage": "fidelity",
          "stageLabel": "保真校验",
          "reason": "TABLE_DEGRADATION",
          "message": "转换后表格结构降级……",
          "hint": "建议更换解析引擎或人工核对表格内容",
          "codes": ["TABLE_DEGRADATION"],
          "engine": "mdconv",
          "details": {"metrics": {"coverage": 0.21}}
        }

    - ``stage`` / ``stageLabel``：失败在哪一层（机器读 / 人读）；
    - ``reason``：主原因码（取 ``codes`` 的第一项，没有则用阶段名兜底）；
    - ``message``：一句中文说明（面向用户）；
    - ``hint``：修复建议（面向用户，这是最该被看见的字段）；
    - ``codes``：全部原因码；
    - ``details``：结构化证据（各阶段指标、原始异常文本等）。
    """
    failure_stage, failure_reason, failure_codes = classify_parse_failure(
        error, stage=stage
    )
    # 修复建议的优先级：结构化异常自带的 → 闸门报告里的 → 按阶段兜底。
    # 闸门的 hint 比阶段兜底精确，异常自带的又比两者都更贴近这一次失败。
    hint = getattr(error, "hint", "") or ""
    if not hint and report is not None:
        hint = _report_hint(report)
    if not hint:
        hint = STAGE_HINTS.get(failure_stage, "")
    # 主原因码：优先取闸门原因码，其次取结构化异常带的码
    codes = list(failure_codes)
    if report is not None:
        report_codes = _codes_from_report(report)
        if report_codes:
            codes = list(dict.fromkeys([*report_codes, *codes]))
    reason = codes[0] if codes else failure_stage.value
    # 引擎名：调用方给的优先，其次结构化异常自带的
    resolved_engine = engine or getattr(error, "engine", None)
    # 证据：结构化异常自带的指标 + 调用方给的指标 + 原始异常文本
    evidence: dict[str, object] = dict(getattr(error, "details", None) or {})
    evidence.update(details or {})
    raw_message = str(error).strip()
    if raw_message:
        evidence.setdefault("error", raw_message)
    diagnostic: dict[str, object] = {
        "stage": failure_stage.value,
        "stageLabel": stage_label(failure_stage),
        "reason": reason,
        "message": failure_reason,
        "hint": hint,
        "codes": codes,
        "details": evidence,
    }
    if resolved_engine:
        diagnostic["engine"] = resolved_engine
    return diagnostic


__all__ = [
    "FailureStage",
    "ParseFailure",
    "STAGE_HINTS",
    "STAGE_LABELS",
    "build_failure_diagnostic",
    "classify_parse_failure",
    "reason_codes_of",
    "repair_suggestions",
    "stage_label",
]

# Reason / Severity 被本模块的注释与调用方引用，显式导入以免 lint 误报
_ = (Reason, Severity)
