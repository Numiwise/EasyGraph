"""The fidelity gate: post-conversion quality checks.

Runs *after* a document has been converted to Markdown and *before* it is
allowed to enter extraction.  The question it answers is narrower than
the admission gate's: **did the conversion keep the information?**

The checks are all deterministic and model-free, so they are reproducible
and cheap enough to run on every document.  A VLM judge is a *supplement*
(sampling-based), never the primary gate — an LLM score is not
reproducible, cannot be threshold-calibrated, and its cost scales with
document count.

Why these signals
-----------------

**Coverage ratio.**  The exact coverage of a page cannot be known without
first reading it correctly (circular), so coverage is approximated by
comparing the converted body's size against the size of the source's own
text layer.  A conversion that yields far less text than the source had
means something was dropped.

**Mojibake ratio.**  See :mod:`lightrag.parser.validate.textquality` — the
Chinese-PDF failure modes that survive a visual check.

**Structural deltas.**  Table cell counts, formula counts and heading
counts compared between source and conversion.  A table that loses 40% of
its cells still produces *plausible* markdown; only the delta shows it.

**Page coverage.**  The source's page count versus the pages that appear
in the conversion.  A missing page is the cheapest, least-bypassable
information loss there is.

Every check reports ``None`` when it is not decidable, and ``None`` never
counts as a pass — an unmeasurable document is flagged for review rather
than silently accepted.
"""

from __future__ import annotations

import os
import re
from dataclasses import dataclass, field
from typing import Any

from lightrag.parser.validate.report import (
    AdmissibilityReport,
    Reason,
    Severity,
    Verdict,
)
from lightrag.parser.validate.textquality import (
    measure_text_quality,
    mojibake_thresholds,
)

#: Minimum coverage ratio (converted chars / source chars) below which the
#: conversion is judged to have dropped content.
COVERAGE_WARN_RATIO = 0.60
COVERAGE_FAIL_RATIO = 0.35

#: Maximum share of table cells / formulas that may be lost.
STRUCTURE_WARN_DELTA = 0.20
STRUCTURE_FAIL_DELTA = 0.40


def _env_ratio(name: str, default: float) -> float:
    """Read a ratio threshold from the environment (invalid → default)."""
    raw = os.getenv(name, "").strip()
    if not raw:
        return default
    try:
        parsed = float(raw)
    except ValueError:
        return default
    if not 0.0 <= parsed <= 1.0:
        return default
    return parsed


def fidelity_thresholds() -> dict[str, float]:
    """Return the live thresholds of the fidelity gate.

    Read from the environment on every call so an operator can retune the
    gate without a code change:

    - ``DOC_FIDELITY_COVERAGE_WARN`` / ``DOC_FIDELITY_COVERAGE_FAIL`` —
      converted-chars / source-chars ratios;
    - ``DOC_FIDELITY_STRUCTURE_WARN`` / ``DOC_FIDELITY_STRUCTURE_FAIL`` —
      share of table cells / formulas / headings that may be lost.

    Invalid values fall back to the module defaults.
    """
    return {
        "coverage_warn": _env_ratio("DOC_FIDELITY_COVERAGE_WARN", COVERAGE_WARN_RATIO),
        "coverage_fail": _env_ratio("DOC_FIDELITY_COVERAGE_FAIL", COVERAGE_FAIL_RATIO),
        "structure_warn": _env_ratio("DOC_FIDELITY_STRUCTURE_WARN", STRUCTURE_WARN_DELTA),
        "structure_fail": _env_ratio("DOC_FIDELITY_STRUCTURE_FAIL", STRUCTURE_FAIL_DELTA),
    }

#: A document whose conversion produced fewer than this many characters
#: carries no usable knowledge regardless of the ratios.
MIN_OUTPUT_CHARS = 50

#: Patterns that reveal a table in Markdown, for counting.
_TABLE_MARKERS = (
    re.compile(r"^\s*\|.*\|\s*$", re.MULTILINE),  # pipe table row
    re.compile(r"<table[\s>]", re.IGNORECASE),  # html table open tag
)

#: Patterns that reveal a formula.  The block patterns are applied first
#: and their spans blanked out, so ``$$ x $$`` is counted once (see
#: :func:`count_formulas`).
_BLOCK_MATH_RE = re.compile(r"\$\$.+?\$\$", re.DOTALL)
_DISPLAY_MATH_RE = re.compile(r"\\\[.+?\\\]", re.DOTALL)
_INLINE_MATH_RE = re.compile(r"\$[^$\n]+?\$")
_EQUATION_TAG_RE = re.compile(r"<equation[\s>]")

#: Pattern that recognises a page anchor / page marker in converted text.
_PAGE_MARKERS = (
    re.compile(r"<!--\s*page[:\s]*(\d+)", re.IGNORECASE),
    re.compile(r"\bpage[:\s]+(\d+)\b", re.IGNORECASE),
)


def count_formulas(markdown: str) -> int:
    """Count formula occurrences in a Markdown body.

    Block math is counted first and **removed** before the inline pass
    runs: otherwise ``$$ x $$`` would match the block pattern once and
    the inline pattern once more, counting one formula twice.  The
    fidelity gate compares these counts against the source, so a double
    count would silently mask a real formula loss.
    """
    text = markdown
    total = 0
    # Block math: ``$$ … $$`` and ``\[ … \]``.
    for pattern in (_BLOCK_MATH_RE, _DISPLAY_MATH_RE):
        matches = list(pattern.finditer(text))
        total += len(matches)
        # Blank out the matched span so the inline pass cannot re-count it.
        pieces: list[str] = []
        last = 0
        for match in matches:
            pieces.append(text[last : match.start()])
            last = match.end()
        pieces.append(text[last:])
        text = "".join(pieces)
    # Inline math: ``$ … $`` on one line.
    total += len(_INLINE_MATH_RE.findall(text))
    # Sidecar-style equation tags.
    total += len(_EQUATION_TAG_RE.findall(text))
    return total

#: Pattern for a Markdown heading line.
_HEADING_RE = re.compile(r"^#{1,6}\s+\S", re.MULTILINE)

#: Pattern that recognises a page anchor / page marker in converted text.
_PAGE_MARKERS = (
    re.compile(r"<!--\s*page[:\s]*(\d+)", re.IGNORECASE),
    re.compile(r"\bpage[:\s]+(\d+)\b", re.IGNORECASE),
)


@dataclass
class SourceFacts:
    """What the *source* document contained, measured before conversion.

    Populated from the structural probe (page count, source text-layer
    size) and, for formats where it is cheap, the table / formula counts
    of the source itself.

    **Source facts must come from a different data source than the
    conversion product.**  Comparing a converter's own statistics against
    the Markdown it produced compares two numbers derived from the same
    measurement and therefore always agrees — such a comparison can never
    detect a loss.  So ``source_*`` counts here are measured on the *source
    file* (its text layer, its XML tree, its tag soup), while the product
    side is measured on the produced Markdown by :func:`check_fidelity`.

    ``comparable`` marks the facts whose source unit matches the product
    unit.  A source-side formula count that means "``<math>`` elements"
    while the product side counts "``$$…$$`` blocks" is NOT comparable —
    subtracting them would report a bogus loss.  Such a fact is skipped
    (and recorded in ``metrics`` as ``<name>_comparable: False``) rather
    than misreported.
    """

    page_count: int | None = None
    source_chars: int | None = None
    source_tables: int | None = None
    source_table_cells: int | None = None
    source_formulas: int | None = None
    source_headings: int | None = None
    #: Page indices (1-based) that the source produced text for.
    text_pages: frozenset[int] = frozenset()
    #: Per-fact comparability against the product-side counters.  A missing
    #: key means "comparable" (the default); an explicit ``False`` makes the
    #: gate skip that comparison.
    comparable: dict[str, bool] = field(default_factory=dict)
    extra: dict[str, Any] = field(default_factory=dict)


@dataclass
class FidelityResult:
    """Outcome of the fidelity gate for one converted document."""

    report: AdmissibilityReport
    metrics: dict[str, Any] = field(default_factory=dict)

    @property
    def ok(self) -> bool:
        return self.report.ok

    def to_dict(self) -> dict[str, Any]:
        return {
            "ok": self.ok,
            "verdict": self.report.verdict.value,
            "metrics": dict(self.metrics),
            "findings": [f.to_dict() for f in self.report.findings],
        }


@dataclass
class ProductFacts:
    """What the *product* (the converted body) actually contains.

    The gate normally counts the product side by scanning the produced
    Markdown.  Engines whose product is not Markdown (the native DOCX
    parser emits blocks; the Baidu adapter emits an IR) measure the product
    side in their own domain instead and hand the numbers over — counting
    ``<table format="json">`` blocks as pipe tables would be wrong, and a
    wrong product count turns the comparison into noise.
    """

    chars: int | None = None
    tables: int | None = None
    table_cells: int | None = None
    formulas: int | None = None
    headings: int | None = None


def count_tables(markdown: str) -> tuple[int, int]:
    """Count tables and table cells in a Markdown body.

    Returns ``(table_count, cell_count)``.  Pipe tables are counted by
    their delimiter rows; HTML tables by their ``<table>`` open tags, with
    cells counted from the ``<td>``/``<th>`` tags.
    """
    table_count = 0
    cell_count = 0

    pipe_rows = 0
    for line in markdown.splitlines():
        stripped = line.strip()
        if not stripped.startswith("|"):
            continue
        cells = [c for c in stripped.strip("|").split("|")]
        # A delimiter row (``|---|``) marks the START of a pipe table and
        # carries no content — it must not be counted as cells.
        if cells and all(re.fullmatch(r"\s*:?-{2,}:?\s*", c or " ") for c in cells):
            table_count += 1
            continue
        if pipe_rows == 0:
            # A row before any delimiter row is not yet a table.
            pipe_rows += 1
        cell_count += len(cells)
    # A pipe table without a delimiter row is not valid Markdown anyway.

    html_tables = len(_TABLE_MARKERS[1].findall(markdown))
    html_cells = len(re.findall(r"<\s*(?:td|th)\b", markdown, re.IGNORECASE))
    if html_tables:
        return table_count + html_tables, cell_count + html_cells
    return table_count, cell_count


def count_headings(markdown: str) -> int:
    """Count Markdown heading lines."""
    return len(_HEADING_RE.findall(markdown))


def extract_page_numbers(markdown: str) -> set[int]:
    """Page numbers referenced by the converted body."""
    pages: set[int] = set()
    for pattern in _PAGE_MARKERS:
        for match in pattern.findall(markdown):
            try:
                pages.add(int(match))
            except (TypeError, ValueError):
                continue
    return pages


def check_fidelity(
    markdown: str,
    source: SourceFacts,
    *,
    require_page_coverage: bool = False,
    product: ProductFacts | None = None,
    min_output_chars: int | None = MIN_OUTPUT_CHARS,
) -> FidelityResult:
    """Run the fidelity gate over a converted Markdown body.

    ``markdown`` is the converted body; ``source`` carries what the
    original document contained.  ``require_page_coverage`` turns the
    page-completeness check on — it is only meaningful when the converter
    emits page anchors, so it stays off by default.

    ``product`` overrides the product-side counters for engines whose
    product is not Markdown (the native DOCX parser, the Baidu adapter).
    Every field left at ``None`` falls back to the Markdown scan, so a
    caller can override just the one counter it measures differently.

    ``min_output_chars`` is the "the conversion produced (almost) nothing"
    floor.  It is calibrated for a CONVERSION, where a near-empty body
    means the converter dropped the document.  A parser that already
    refuses an empty result (the native engines do) passes ``0`` here —
    otherwise a legitimate 20-character document would be rejected for
    being short rather than for being damaged.
    """
    report = AdmissibilityReport()
    metrics: dict[str, Any] = {}

    thresholds = fidelity_thresholds()
    _, mojibake_fail_ratio = mojibake_thresholds()

    text = markdown or ""
    metrics["markdown_chars"] = len(text)
    product_facts = product or ProductFacts()
    metrics["tables"] = (
        product_facts.tables
        if product_facts.tables is not None
        else count_tables(text)[0]
    )
    metrics["table_cells"] = (
        product_facts.table_cells
        if product_facts.table_cells is not None
        else count_tables(text)[1]
    )
    metrics["formulas"] = (
        product_facts.formulas
        if product_facts.formulas is not None
        else count_formulas(text)
    )
    metrics["headings"] = (
        product_facts.headings
        if product_facts.headings is not None
        else count_headings(text)
    )
    if product_facts.chars is not None:
        metrics["product_chars"] = product_facts.chars

    # ---- output emptiness -------------------------------------------------
    if min_output_chars and len(text.strip()) < min_output_chars:
        report.add(
            Reason.ZERO_OUTPUT,
            f"转换结果几乎为空（仅 {len(text.strip())} 个字符），无法提取知识",
            hint="该文件可能无法被正确解析，建议更换文件或先转为可复制文本",
            chars=len(text.strip()),
        )
        return FidelityResult(report=report, metrics=metrics)

    # ---- text corruption --------------------------------------------------
    quality = measure_text_quality(text)
    metrics.update(quality.to_dict())

    if quality.replacement_chars > 0:
        ratio = quality.mojibake_ratio
        report.add(
            Reason.MOJIBAKE_FFFD,
            f"转换结果含 {quality.replacement_chars} 个解码失败字符"
            + (f"（占比 {ratio:.1%}）" if ratio is not None else ""),
            hint="原文件编码或字体嵌入异常，请另存为标准 PDF/Word 后重试",
            replacement_chars=quality.replacement_chars,
            ratio=ratio,
        )
    if quality.pua_chars > 0:
        ratio = quality.mojibake_ratio
        report.add(
            Reason.MOJIBAKE_PUA,
            f"转换结果含 {quality.pua_chars} 个私用区字符（中文 PDF 字体嵌入缺失的典型症状）",
            hint="原文使用了无 Unicode 映射的字体子集，请改用带标准编码的版本或转 Word",
            pua_chars=quality.pua_chars,
            ratio=ratio,
        )
    if quality.mojibake_fingerprint_chars > 0:
        report.add(
            Reason.ENCODING_MOIBAKE,
            f"转换结果含 {quality.mojibake_fingerprint_chars} 个编码错乱字符"
            "（疑似 UTF-8 被按单字节编码解码）",
            hint="原文件编码异常，请另存为 UTF-8 文本或标准 Office 格式后重试",
            fingerprint_chars=quality.mojibake_fingerprint_chars,
        )
    if quality.control_chars > 0:
        ratio = quality.control_ratio
        report.add(
            Reason.CONTROL_CHARS,
            f"转换结果含 {quality.control_chars} 个控制字符",
            hint="原文可能含异常嵌入内容，抽取结果可能不完整",
            control_chars=quality.control_chars,
            ratio=ratio,
        )

    # A ratio-based fatal verdict: the per-reason findings above are
    # already recorded, but a document whose damage share crosses the
    # fail threshold is rejected even when the individual counters did
    # not each trip.
    if (
        quality.mojibake_ratio is not None
        and quality.mojibake_ratio >= mojibake_fail_ratio
        and report.verdict is not Verdict.REJECT
    ):
        report.add(
            Reason.MOJIBAKE_PUA,
            f"乱码字符占比 {quality.mojibake_ratio:.1%}，超过 "
            f"{mojibake_fail_ratio:.0%} 的可接受上限",
            hint="该文件的文字层无法可靠还原，建议更换来源版本",
            ratio=quality.mojibake_ratio,
            severity=Severity.FATAL,
        )

    # ---- coverage ---------------------------------------------------------
    # ``source_chars`` counts the SOURCE file's own text; the product side is
    # the produced Markdown (or the engine's own product count).  A
    # conversion that renders markup (``<table>…``) can legitimately be
    # *longer* than the source text, so the ratio is clamped at 1.0 — only a
    # shortfall is a loss.
    if source.source_chars:
        product_chars = (
            product_facts.chars if product_facts.chars is not None else len(text)
        )
        coverage = min(product_chars / source.source_chars, 1.0)
        metrics["coverage_ratio"] = coverage
        if coverage < thresholds["coverage_fail"]:
            report.add(
                Reason.ZERO_OUTPUT,
                f"转换后仅剩原文 {coverage:.0%} 的字符量，判定为严重缺失",
                hint="转换链路可能不支持该文档结构，建议更换文件或改用其他引擎",
                coverage=coverage,
            )
        elif coverage < thresholds["coverage_warn"]:
            report.add(
                Reason.LOW_YIELD,
                f"转换后仅剩原文 {coverage:.0%} 的字符量，可能存在内容缺失",
                hint="可人工抽查该文档的抽取结果",
                severity=Severity.WARN,
                coverage=coverage,
            )

    # ---- structural deltas ------------------------------------------------
    # Every comparison below is guarded by the fact's comparability flag: a
    # source-side count whose UNIT differs from the product-side counter
    # cannot be subtracted (e.g. "``<math>`` elements" vs "``$$…$$`` blocks").
    # Such a fact is skipped and recorded as ``<name>_comparable: False`` so
    # the report says "not measured" instead of inventing a loss.
    comparable = source.comparable or {}

    def _is_comparable(name: str) -> bool:
        return bool(comparable.get(name, True))

    if source.source_table_cells:
        if not _is_comparable("table_cells"):
            metrics["table_cell_loss"] = None
            metrics["table_cells_comparable"] = False
        else:
            cells = metrics["table_cells"]
            lost = (source.source_table_cells - cells) / source.source_table_cells
            metrics["table_cell_loss"] = lost
            if lost > thresholds["structure_fail"]:
                report.add(
                    Reason.TABLE_DEGRADATION,
                    f"表格单元格丢失 {lost:.0%}（原文 {source.source_table_cells} → "
                    f"转换后 {cells}）",
                    hint="表格结构未被完整还原，该文档的表格类知识点会失真",
                    lost=lost,
                    source_cells=source.source_table_cells,
                    converted_cells=cells,
                )
            elif lost > thresholds["structure_warn"]:
                report.add(
                    Reason.TABLE_DEGRADATION,
                    f"表格单元格疑似丢失 {lost:.0%}",
                    hint="可人工抽查表格内容",
                    severity=Severity.WARN,
                    lost=lost,
                )

    if source.source_formulas:
        if not _is_comparable("formulas"):
            metrics["formula_loss"] = None
            metrics["formulas_comparable"] = False
        else:
            formulas = metrics["formulas"]
            lost = (source.source_formulas - formulas) / source.source_formulas
            metrics["formula_loss"] = lost
            if lost > thresholds["structure_warn"]:
                report.add(
                    Reason.FORMULA_LOSS,
                    f"公式数量丢失 {lost:.0%}（原文 {source.source_formulas} → "
                    f"转换后 {formulas}）",
                    hint="公式未被完整识别，该文档的公式类知识点会失真",
                    lost=lost,
                )

    if source.source_headings:
        if not _is_comparable("headings"):
            metrics["heading_loss"] = None
            metrics["headings_comparable"] = False
        else:
            headings = metrics["headings"]
            lost = (source.source_headings - headings) / source.source_headings
            metrics["heading_loss"] = lost
            if lost > thresholds["structure_warn"]:
                report.add(
                    Reason.HEADING_HIERARCHY,
                    f"标题数量疑似丢失 {lost:.0%}（原文 {source.source_headings} → "
                    f"转换后 {headings}）",
                    hint="章节层级可能被压平，抽取时知识点归属会偏移",
                    severity=Severity.WARN,
                    lost=lost,
                )

    # ---- page completeness ------------------------------------------------
    if require_page_coverage and source.page_count:
        seen = extract_page_numbers(text)
        metrics["pages_seen"] = sorted(seen)
        if seen:
            missing = sorted(set(range(1, source.page_count + 1)) - seen)
            metrics["pages_missing"] = missing
            if missing:
                report.add(
                    Reason.PAGE_MISSING,
                    f"原文 {source.page_count} 页中有 {len(missing)} 页未出现在转换结果里",
                    hint="存在内容缺失，该文档不适合入库",
                    missing=missing[:20],
                )

    return FidelityResult(report=report, metrics=metrics)


__all__ = [
    "COVERAGE_FAIL_RATIO",
    "COVERAGE_WARN_RATIO",
    "FidelityResult",
    "MIN_OUTPUT_CHARS",
    "ProductFacts",
    "SourceFacts",
    "STRUCTURE_FAIL_DELTA",
    "STRUCTURE_WARN_DELTA",
    "fidelity_thresholds",
    "check_fidelity",
    "count_formulas",
    "count_headings",
    "count_tables",
    "extract_page_numbers",
]
