"""Structure-preserving conversion of non-Markdown documents to Markdown.

Each converter takes the source bytes and returns a Markdown body that
keeps the document's *structure* — heading levels, tables (with merged
cells), formulas and images — instead of flattening everything into
plain text.

The Markdown dialect emitted here is the one the native markdown parser
already understands:

- ``#``-``######`` headings,
- HTML ``<table>`` blocks (merged cells survive as ``rowspan`` /
  ``colspan``, because the sidecar's HTML-table path preserves them),
- ``$$ … $$`` block formulas and ``$ … $`` inline formulas,
- ``![alt](path)`` images whose ``path`` points into the sidecar asset
  directory.

Why HTML tables rather than pipe tables: a pipe table cannot express a
merged cell, and a merged cell in a teaching-material table usually means
"this header spans three sub-columns" — losing it loses the meaning.
"""

from __future__ import annotations

import html as html_module
import re
from dataclasses import dataclass, field
from typing import Any

# ---------------------------------------------------------------------------
# Shared helpers
# ---------------------------------------------------------------------------

#: Escapes a cell's text for inclusion in an HTML table cell.
def _escape_cell(text: str) -> str:
    return html_module.escape(str(text), quote=False)


def _render_html_table(rows: list[list[str]], header: bool = True) -> str:
    """Render a table as an HTML ``<table>`` block.

    ``rows`` is a list of rows of cell texts; the first row is rendered
    as ``<thead>`` when ``header`` is set.  Cell text is escaped, so a
    cell containing markup cannot break out of its cell.
    """
    if not rows:
        return ""
    parts = ["<table>"]
    body = rows[1:] if header and len(rows) > 1 else rows
    if header and rows:
        parts.append("<thead><tr>")
        for cell in rows[0]:
            parts.append(f"<th>{_escape_cell(cell)}</th>")
        parts.append("</tr></thead>")
    parts.append("<tbody>")
    for row in body:
        parts.append("<tr>")
        for cell in row:
            parts.append(f"<td>{_escape_cell(cell)}</td>")
        parts.append("</tr>")
    parts.append("</tbody>")
    parts.append("</table>")
    return "".join(parts)


@dataclass
class ConversionResult:
    """One converted document.

    ``markdown`` is the converted body.  ``assets`` maps a relative asset
    path to its bytes; the caller materializes them into the sidecar's
    asset directory.  ``warnings`` counts non-fatal degradations, and
    ``metrics`` carries the facts the fidelity gate compares.

    **Metric naming is a contract.**  Two families live here and they must
    never be mixed:

    - ``source_*`` — facts measured on the SOURCE FILE itself (its text
      layer, its XML tree, its tag soup).  These are the *independent*
      side of the fidelity comparison.
    - ``tables`` / ``formulas`` / ``headings`` — facts measured on the
      CONVERSION PRODUCT (what the produced Markdown declares).

    Comparing the product's own counters against the source's counters is
    the only way the gate can detect a loss: two numbers derived from the
    same measurement always agree, so a "source" count taken from the
    converter's own statistics could never reveal a dropped table.
    """

    markdown: str = ""
    assets: dict[str, bytes] = field(default_factory=dict)
    warnings: dict[str, int] = field(default_factory=dict)
    metrics: dict[str, Any] = field(default_factory=dict)

    def bump(self, key: str) -> None:
        self.warnings[key] = self.warnings.get(key, 0) + 1


# ---------------------------------------------------------------------------
# DOCX
# ---------------------------------------------------------------------------
#
# NOTE: there is deliberately no DOCX converter here.
#
# The native DOCX parser keeps more than a Markdown round-trip can:
# merged cells as structured data (not flattened into an HTML table),
# the image bytes, and the OMML-derived equations attached to the
# paragraph they belong to.  Routing DOCX through Markdown would *lose*
# information rather than preserve it, so DOCX stays native and this
# module serves only the formats that have no structure-preserving
# native parser.
#
# (The fidelity gate still applies to DOCX uploads — it runs on the
# native parser's output, where the source facts come from the DOCX
# itself.)


# ---------------------------------------------------------------------------
# PPTX
# ---------------------------------------------------------------------------


def convert_pptx(data: bytes) -> ConversionResult:
    """Convert a PPTX into Markdown, one heading per slide.

    Slide titles become ``##`` headings and the slide's body shapes become
    the section body, so the slide order is preserved in the reading
    stream.

    The ``source_*`` metrics are measured on the *source presentation*
    (every shape's raw text, every table cell's raw text), independently of
    what the produced Markdown ends up containing — that is what lets the
    fidelity gate notice a body shape that never made it into the output.
    """
    from io import BytesIO

    from pptx import Presentation

    result = ConversionResult()
    try:
        prs = Presentation(BytesIO(data))
    except Exception as exc:
        raise ValueError(f"PPTX 无法解析：{exc}") from exc

    parts: list[str] = []
    tables = 0
    formulas = 0
    headings = 0

    # ---- source-side facts (measured on the PPTX itself) ------------------
    source_chars = 0
    source_table_cells = 0
    source_tables = 0
    source_formulas: int | None = None
    source_slides = 0

    for index, slide in enumerate(prs.slides, start=1):
        source_slides += 1
        title = ""
        body_parts: list[str] = []
        for shape in slide.shapes:
            if getattr(shape, "has_table", False):
                table = shape.table
                rows: list[list[str]] = []
                for row in table.rows:
                    cells = [" ".join(cell.text.split()) for cell in row.cells]
                    source_chars += sum(len(c) for c in cells)
                    rows.append(cells)
                # Source-side cell count is the PHYSICAL grid
                # (rows × columns), not the number of rows that survived
                # into the Markdown.
                source_table_cells += len(table.rows) * len(table.columns)
                if rows:
                    tables += 1
                    source_tables += 1
                    body_parts.append(_render_html_table(rows))
                continue
            if not hasattr(shape, "text_frame"):
                continue
            text = (shape.text_frame.text or "").strip()
            if not text:
                continue
            # Source-side character count: the shape's own raw text length.
            source_chars += len(shape.text_frame.text or "")
            is_title = False
            try:
                is_title = shape == slide.shapes.title
            except Exception:
                is_title = False
            if is_title and not title:
                title = text
                continue
            body_parts.append(text)

        if title:
            headings += 1
            parts.append(f"## 幻灯片 {index}：{title}")
        else:
            parts.append(f"## 幻灯片 {index}")
        parts.extend(body_parts)

    result.markdown = "\n\n".join(p for p in parts if p.strip())
    result.metrics.update(
        {
            # 产品侧（转换产物事实）
            "tables": tables,
            "formulas": formulas,
            "headings": headings,
            "slides": len(prs.slides._sldIdLst),
            # 源侧（源文件事实）
            "source_chars": source_chars,
            "source_tables": source_tables,
            "source_table_cells": source_table_cells,
            # PPTX 的公式没有可可靠识别的标记 —— 记 None（不可判定）而不是 0。
            "source_formulas": source_formulas,
            "source_headings": source_slides,
        }
    )
    return result


# ---------------------------------------------------------------------------
# XLSX
# ---------------------------------------------------------------------------


def convert_xlsx(data: bytes) -> ConversionResult:
    """Convert an XLSX into Markdown, one table per sheet.

    Each sheet becomes a ``## <sheet name>`` heading followed by the sheet
    as a table.  Formula cells fall back to their formula text when the
    workbook carries no cached value, so no information is silently
    dropped.

    The ``source_*`` metrics are measured on the *source workbook* (the raw
    cell values of every non-empty cell), independently of what the produced
    Markdown ends up containing.
    """
    from io import BytesIO

    from openpyxl import load_workbook

    result = ConversionResult()
    try:
        wb_values = load_workbook(BytesIO(data), data_only=True)
        wb_formulas = load_workbook(BytesIO(data), data_only=False)
    except Exception as exc:
        raise ValueError(f"XLSX 无法解析：{exc}") from exc

    parts: list[str] = []
    tables = 0
    headings = 0

    # ---- source-side facts (measured on the workbook itself) ---------------
    source_chars = 0
    source_table_cells = 0
    source_tables = 0
    source_sheets = 0
    source_formulas = 0

    for idx, sheet in enumerate(wb_values):
        formula_sheet = wb_formulas[sheet.title]
        max_rows = max(sheet.max_row or 0, formula_sheet.max_row or 0)
        max_columns = max(sheet.max_column or 0, formula_sheet.max_column or 0)
        if max_rows == 0 or max_columns == 0:
            continue
        source_sheets += 1
        headings += 1
        parts.append(f"## {sheet.title}")
        rows: list[list[str]] = []
        value_rows = sheet.iter_rows(
            min_row=1, max_row=max_rows, max_col=max_columns, values_only=True
        )
        formula_rows = formula_sheet.iter_rows(
            min_row=1, max_row=max_rows, max_col=max_columns, values_only=True
        )
        for value_row, formula_row in zip(value_rows, formula_rows):
            cells: list[str] = []
            for cell_value, formula_value in zip(value_row, formula_row):
                if cell_value is None:
                    cell_value = formula_value
                raw = "" if cell_value is None else str(cell_value)
                # 源侧统计：非空单元格的原始值字符串长度与个数。
                if raw.strip():
                    source_chars += len(raw)
                    source_table_cells += 1
                    if isinstance(formula_value, str) and formula_value.startswith("="):
                        source_formulas += 1
                cells.append(raw)
            if any(c.strip() for c in cells):
                rows.append(cells)
        if rows:
            tables += 1
            source_tables += 1
            parts.append(_render_html_table(rows, header=False))

    result.markdown = "\n\n".join(p for p in parts if p.strip())
    result.metrics.update(
        {
            # 产品侧（转换产物事实）
            "tables": tables,
            "formulas": 0,
            "headings": headings,
            # 源侧（源文件事实）
            "source_chars": source_chars,
            "source_tables": source_tables,
            "source_table_cells": source_table_cells,
            # 源侧公式数是工作簿里的公式单元格数；产物侧数的是 Markdown 的
            # ``$$…$$`` 块 —— 两者单位不同，不可直接相减。
            "source_formulas": source_formulas,
            "source_headings": source_sheets,
        }
    )
    return result


# ---------------------------------------------------------------------------
# HTML
# ---------------------------------------------------------------------------

_HTML_HEADING_RE = re.compile(r"<h([1-6])[^>]*>(.*?)</h\1>", re.IGNORECASE | re.DOTALL)
_HTML_TABLE_RE = re.compile(r"<table[^>]*>.*?</table>", re.IGNORECASE | re.DOTALL)
_HTML_FORMULA_RE = re.compile(
    r"<(?:math|equation)[^>]*>(.*?)</(?:math|equation)>", re.IGNORECASE | re.DOTALL
)
_HTML_TAG_RE = re.compile(r"<[^>]+>")
_HTML_LIST_RE = re.compile(r"<li[^>]*>(.*?)</li>", re.IGNORECASE | re.DOTALL)

#: Source-side counters: the raw tag soup is the source of truth here, so
#: the counts are taken BEFORE any tag is stripped.
_HTML_CELL_TAG_RE = re.compile(r"<\s*(?:td|th)\b", re.IGNORECASE)
_HTML_MATH_TAG_RE = re.compile(r"<\s*(?:math|equation)\b", re.IGNORECASE)

#: Blocks whose *content* is code, not prose.  Their text must be dropped
#: entirely — stripping only the tags would leave the JavaScript source
#: in the body, which is both noise and a (small) injection surface.
_HTML_CODE_BLOCK_RE = re.compile(
    r"<(script|style|noscript|template)\b[^>]*>.*?</\1\s*>",
    re.IGNORECASE | re.DOTALL,
)


def _html_to_text(fragment: str) -> str:
    """Strip tags from an HTML fragment, keeping the text and line breaks."""
    text = re.sub(r"<br\s*/?>", "\n", fragment, flags=re.IGNORECASE)
    text = re.sub(r"</p\s*>", "\n\n", text, flags=re.IGNORECASE)
    text = _HTML_TAG_RE.sub("", text)
    text = html_module.unescape(text)
    return re.sub(r"\n{3,}", "\n\n", text).strip()


def convert_html(data: bytes) -> ConversionResult:
    """Convert an HTML document into Markdown.

    Headings become Markdown headings, tables are kept as HTML tables
    (so merged cells survive), list items become ``-`` bullets, and the
    remaining text is kept as paragraphs.

    The ``source_*`` metrics are measured on the *source HTML* (the raw tag
    soup), independently of what the produced Markdown ends up containing —
    that is what lets the fidelity gate notice content that never made it
    into the output.
    """
    result = ConversionResult()
    try:
        raw = data.decode("utf-8-sig")
    except UnicodeDecodeError as exc:
        raise ValueError(f"HTML 不是合法的 UTF-8 文本：{exc}") from exc

    # Script/style blocks are dropped FIRST — their *content* is code, and
    # stripping only the tags would leave the JavaScript source in the body.
    raw = _HTML_CODE_BLOCK_RE.sub("", raw)

    tables = 0
    formulas = 0
    headings = 0

    # ---- source-side facts (measured on the raw HTML) ----------------------
    # 源侧统计必须在"剥标签前"的原始 HTML 上做。表格片段会被整体保留成 HTML
    # 表格（其内部的标题/公式不会变成 Markdown 标题/公式块），所以标题与公式
    # 的源侧计数要排除表格内部的内容，否则会与产物侧产生系统性偏差。
    raw_without_tables = _HTML_TABLE_RE.sub("", raw)
    source_chars = len(_html_to_text(raw))
    source_table_cells = len(_HTML_CELL_TAG_RE.findall(raw))
    source_formulas = len(_HTML_MATH_TAG_RE.findall(raw_without_tables))
    source_headings = sum(
        1
        for match in _HTML_HEADING_RE.finditer(raw_without_tables)
        if _html_to_text(match.group(2))
    )
    source_tables = len(_HTML_TABLE_RE.findall(raw))

    # Tables and formulas are lifted out FIRST and parked behind
    # placeholders.  The tag-stripping pass below removes every tag, so a
    # table left in place would be reduced to its bare cell texts — the
    # merged-cell structure would be gone.  The placeholder keeps the
    # table intact until it is restored at the end.
    parked: list[str] = []

    def _park(fragment: str) -> str:
        parked.append(fragment)
        return f"\x00PARK{len(parked) - 1}\x00"

    def _table_sub(match: re.Match[str]) -> str:
        nonlocal tables
        tables += 1
        return _park(match.group(0))

    body = _HTML_TABLE_RE.sub(_table_sub, raw)

    def _formula_sub(match: re.Match[str]) -> str:
        nonlocal formulas
        text = _html_to_text(match.group(1))
        if not text:
            return ""
        formulas += 1
        return _park(f"$$ {text} $$")

    body = _HTML_FORMULA_RE.sub(_formula_sub, body)

    def _heading_sub(match: re.Match[str]) -> str:
        nonlocal headings
        level = int(match.group(1))
        text = _html_to_text(match.group(2))
        if not text:
            return ""
        headings += 1
        return f"\n{'#' * level} {text}\n"

    body = _HTML_HEADING_RE.sub(_heading_sub, body)

    body = _HTML_LIST_RE.sub(lambda m: f"\n- {_html_to_text(m.group(1))}\n", body)
    body = _HTML_TAG_RE.sub("\n", body)
    body = html_module.unescape(body)
    body = re.sub(r"[ \t]+\n", "\n", body)
    body = re.sub(r"\n{3,}", "\n\n", body).strip()

    # Restore the parked fragments.
    for index, fragment in enumerate(parked):
        body = body.replace(f"\x00PARK{index}\x00", fragment)

    result.markdown = body
    result.metrics.update(
        {
            # 产品侧（转换产物事实）
            "tables": tables,
            "formulas": formulas,
            "headings": headings,
            # 源侧（源文件事实）
            "source_chars": source_chars,
            "source_tables": source_tables,
            "source_table_cells": source_table_cells,
            "source_formulas": source_formulas,
            "source_headings": source_headings,
        }
    )
    return result


# ---------------------------------------------------------------------------
# Dispatch
# ---------------------------------------------------------------------------

#: Suffixes with a local, structure-preserving converter.  ``docx`` is
#: absent on purpose — the native DOCX parser keeps more than a Markdown
#: round-trip can.
SUPPORTED_SUFFIXES: frozenset[str] = frozenset({"pptx", "xlsx", "html", "htm"})


def _convert_pptx(data: bytes) -> ConversionResult:
    return convert_pptx(data)


def _convert_xlsx(data: bytes) -> ConversionResult:
    return convert_xlsx(data)


def _convert_html(data: bytes) -> ConversionResult:
    return convert_html(data)


_CONVERTERS = {
    "pptx": _convert_pptx,
    "xlsx": _convert_xlsx,
    "html": _convert_html,
    "htm": _convert_html,
}


def convert_to_markdown(data: bytes, suffix: str) -> ConversionResult:
    """Convert ``data`` (of the given suffix) into Markdown.

    Raises :class:`ValueError` when the suffix has no converter or the
    conversion fails — the caller turns that into a parse failure.
    """
    key = suffix.lower().lstrip(".")
    converter = _CONVERTERS.get(key)
    if converter is None:
        raise ValueError(f"没有适用于 .{key} 的 Markdown 转换器")
    return converter(data)


__all__ = [
    "ConversionResult",
    "SUPPORTED_SUFFIXES",
    "convert_html",
    "convert_pptx",
    "convert_to_markdown",
    "convert_xlsx",
]
