"""保真闸门的接入层：把闸门接到各解析引擎的产物上。

闸门本身在 :mod:`lightrag.parser.validate.fidelity`；本模块负责的是
**怎么把闸门接到引擎上**，并保证三件事：

1. **源侧事实来自源文件本身**，不是转换器自己的统计 —— 否则差分恒等，
   永远测不出丢失（见 ``SourceFacts`` 的说明）。
2. **正常文档不被拒**：闸门只在**致命**发现时拒绝；WARN 级发现照常入库，
   但写进报告供人工抽查。
3. **错误信息能区分三层**：准入（admission）/ 转换（conversion）/ 保真
   （fidelity）。用户看到「保真校验未通过」才知道该换文件还是该换引擎。

引擎分两类：

- **native docx / native markdown**：DOCX 的源侧事实来自 OOXML 解析
  （原始表格 cell 数、公式数、标题数、字符数）；Markdown 的源侧就是
  产物侧，因此**跳过结构差分**，只做文本质量检查。
- **外部引擎（baidu 等）**：源侧事实来自引擎自己的结构化 JSON —— 比
  Markdown twin 更权威。
"""

from __future__ import annotations

import re
from typing import Any

from lightrag.parser.validate.failure import (
    FailureStage,
    ParseFailure,
)
from lightrag.parser.validate.fidelity import (
    FidelityResult,
    ProductFacts,
    SourceFacts,
    check_fidelity,
)
from lightrag.parser.validate.report import Severity
from lightrag.utils import logger

#: metadata key under which the fidelity report travels.
FIDELITY_METADATA_KEY = "fidelity"

#: metadata key under which an engine publishes its SOURCE-side facts.
SOURCE_FACTS_METADATA_KEY = "source_facts"

#: Placeholder tokens the IR builders embed in a block's content template.
_PLACEHOLDER_RE = re.compile(r"\{\{(TBL|IMG|EQ|EQI):([A-Za-z0-9_\-]+)\}\}")


def source_facts_from_metadata(
    metadata: dict[str, Any] | None,
) -> SourceFacts | None:
    """Read the engine-published source facts out of the parse metadata.

    Returns ``None`` when the engine published none — the caller then runs
    the gate in text-quality-only mode (no structural diff), which is the
    right behaviour for a source that IS the product (a ``.md`` upload).
    """
    if not isinstance(metadata, dict):
        return None
    raw = metadata.get(SOURCE_FACTS_METADATA_KEY)
    if not isinstance(raw, dict):
        return None
    comparable = raw.get("comparable")
    return SourceFacts(
        source_chars=raw.get("source_chars"),
        source_tables=raw.get("source_tables"),
        source_table_cells=raw.get("source_table_cells"),
        source_formulas=raw.get("source_formulas"),
        source_headings=raw.get("source_headings"),
        comparable=dict(comparable) if isinstance(comparable, dict) else {},
    )


def _table_body_text(table: Any) -> str:
    """The readable body of one IR table."""
    override = getattr(table, "body_override", None)
    if override is not None:
        return str(override)
    rows = getattr(table, "rows", None)
    if rows:
        return "\n".join(
            " ".join(str(cell) for cell in row) for row in rows
        )
    return str(getattr(table, "html", None) or "")


def ir_body_text(ir: Any) -> str:
    """The IR's merged body text — what the text-quality checks look at.

    The block templates carry placeholder tokens (``{{TBL:tb1}}``) where the
    real table / equation content lives in the IR objects.  The tokens are
    expanded here so the body the gate measures is the *readable* content —
    the same thing a reader would see — and not a bag of placeholders.
    """
    parts: list[str] = []
    for block in getattr(ir, "blocks", []) or []:
        template = str(getattr(block, "content_template", "") or "")
        tables = {
            str(getattr(t, "placeholder_key", "")): t
            for t in (getattr(block, "tables", []) or [])
        }
        equations = {
            str(getattr(e, "placeholder_key", "")): e
            for e in (getattr(block, "equations", []) or [])
        }

        def _replace(match: "re.Match[str]") -> str:
            kind, key = match.group(1), match.group(2)
            if kind == "TBL":
                table = tables.get(key)
                return _table_body_text(table) if table is not None else ""
            equation = equations.get(key)
            return str(getattr(equation, "latex", "") or "") if equation else ""

        parts.append(_PLACEHOLDER_RE.sub(_replace, template))
    return "\n\n".join(p for p in parts if p.strip())


def product_facts_from_ir(ir: Any) -> ProductFacts:
    """Measure the product side from the IR the engine produced.

    The IR is the engine's own structured output, so its table / equation /
    heading counts are the authoritative product-side numbers.  Counting
    them out of the rendered Markdown would be wrong for every engine whose
    product is not Markdown (``<table format="json">`` is not a pipe table).

    ``chars`` is the length of the *readable* body (see :func:`ir_body_text`)
    — the same thing a reader would see, so a coverage ratio against the
    source's text length compares like with like.
    """
    blocks = list(getattr(ir, "blocks", []) or [])
    tables = 0
    table_cells = 0
    formulas = 0
    headings = 0
    for block in blocks:
        for table in getattr(block, "tables", []) or []:
            tables += 1
            rows = getattr(table, "rows", None)
            if rows:
                table_cells += sum(len(row) for row in rows)
            else:
                num_rows = int(getattr(table, "num_rows", 0) or 0)
                num_cols = int(getattr(table, "num_cols", 0) or 0)
                table_cells += num_rows * num_cols
        formulas += len(getattr(block, "equations", []) or [])
        if int(getattr(block, "level", 0) or 0) > 0:
            headings += 1
    return ProductFacts(
        chars=len(ir_body_text(ir)),
        tables=tables,
        table_cells=table_cells,
        formulas=formulas,
        headings=headings,
    )


def fidelity_failure_message(engine: str, result: FidelityResult) -> str:
    """Render the gate's refusal as one actionable, layered message.

    The message names the stage so the operator can tell an admission
    refusal ("this file may not enter") from a conversion failure ("the
    converter broke") from a fidelity refusal ("the conversion lost
    information").
    """
    fatal = [f for f in result.report.findings if f.severity is Severity.FATAL]
    detail = "；".join(f.message for f in fatal) or result.report.summary()
    return f"{engine} 保真校验未通过：{detail}"


def fidelity_failure(engine: str, result: FidelityResult) -> ParseFailure:
    """Build the structured refusal for a failed fidelity gate.

    The message is byte-identical to :func:`fidelity_failure_message`
    (so existing assertions and log greps keep working), but the
    exception additionally carries the stage, a plain-Chinese reason and
    the machine-readable reason codes — which is what
    ``doc_status.metadata`` ends up carrying (F7).

    The failing finding's own ``hint`` travels along as the repair
    advice ("表格结构未被完整还原……"), and the gate's ``metrics`` as
    the evidence — together they answer "what was lost" and "what to
    do" without the operator having to re-run the gate.
    """
    fatal = [f for f in result.report.findings if f.severity is Severity.FATAL]
    detail = "；".join(f.message for f in fatal) or result.report.summary()
    # 修复建议：取第一条致命发现自带的 hint
    hint = next((f.hint for f in fatal if f.hint), "")
    return ParseFailure(
        stage=FailureStage.FIDELITY,
        reason=detail,
        codes=[f.reason.value for f in fatal],
        engine=engine,
        message=f"{engine} 保真校验未通过：{detail}",
        hint=hint,
        # 量化指标作为证据带进诊断包
        details={"metrics": dict(result.metrics)},
    )


def run_fidelity_gate(
    *,
    engine: str,
    body: str,
    source: SourceFacts,
    product: ProductFacts | None = None,
    min_output_chars: int | None = None,
) -> FidelityResult:
    """Run the gate and raise :class:`ValueError` when it refuses.

    WARN-level findings are logged and returned (the caller records them in
    the report) — they never block a document.  Only a FATAL finding raises,
    and the message names the engine so the three failure layers stay
    distinguishable in ``doc_status.error_msg``.

    ``min_output_chars`` defaults to ``None`` — i.e. the "the body is
    almost empty" floor is OFF here.  That floor is calibrated for a
    CONVERSION (a near-empty body means the converter dropped the
    document), but this runner is also used by the native engines, which
    ALREADY refuse an empty result in their own extract step.  Applying
    the conversion-calibrated floor to them would reject a legitimate
    20-character document for being short rather than for being damaged.
    """
    result = check_fidelity(
        body,
        source,
        product=product,
        min_output_chars=min_output_chars,
    )
    if result.report.findings:
        logger.info(
            "[fidelity] %s: %d finding(s): %s",
            engine,
            len(result.report.findings),
            result.report.summary(),
        )
    if not result.ok:
        raise fidelity_failure(engine, result)
    return result


def markdown_only_fidelity(
    *,
    engine: str,
    body: str,
) -> FidelityResult:
    """Fidelity check for a source that IS the product (Markdown).

    A ``.md`` upload is already Markdown: there is no conversion step, so a
    structural diff would compare the document against itself.  Only the
    text-quality checks (mojibake / control characters) are meaningful.
    """
    return run_fidelity_gate(
        engine=engine,
        body=body,
        source=SourceFacts(),
    )


def fidelity_report_payload(result: FidelityResult | None) -> dict[str, Any] | None:
    """The JSON-serializable payload persisted onto ``doc_status``."""
    if result is None:
        return None
    return result.to_dict()


__all__ = [
    "FIDELITY_METADATA_KEY",
    "SOURCE_FACTS_METADATA_KEY",
    "fidelity_failure",
    "fidelity_failure_message",
    "fidelity_report_payload",
    "ir_body_text",
    "markdown_only_fidelity",
    "product_facts_from_ir",
    "run_fidelity_gate",
    "source_facts_from_metadata",
]
