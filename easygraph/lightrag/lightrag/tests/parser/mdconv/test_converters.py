"""Tests for the mdconv engine (document → structure-preserving Markdown)."""

from __future__ import annotations

from io import BytesIO

import pytest

from lightrag.parser.mdconv import convert_to_markdown
from lightrag.parser.mdconv.converters import (
    SUPPORTED_SUFFIXES,
    convert_html,
    convert_pptx,
    convert_xlsx,
)


def _make_html_bytes(body: str) -> bytes:
    return f"<html><body>{body}</body></html>".encode("utf-8")


def _make_xlsx_bytes() -> bytes:
    from openpyxl import Workbook

    book = Workbook()
    sheet = book.active
    sheet.title = "知识点"
    sheet["A1"] = "名称"
    sheet["B1"] = "值"
    sheet["A2"] = "牛顿第一定律"
    sheet["B2"] = 1
    buffer = BytesIO()
    book.save(buffer)
    return buffer.getvalue()


def _make_pptx_bytes() -> bytes:
    from pptx import Presentation

    prs = Presentation()
    slide = prs.slides.add_slide(prs.slide_layouts[1])
    slide.shapes.title.text = "第一章 绪论"
    slide.placeholders[1].text = "本章要点：知识图谱与检索增强。"
    buffer = BytesIO()
    prs.save(buffer)
    return buffer.getvalue()


# ---------------------------------------------------------------------------
# HTML
# ---------------------------------------------------------------------------


def test_html_headings_become_markdown_headings():
    result = convert_html(_make_html_bytes("<h1>第一章</h1><p>正文。</p>"))
    assert "# 第一章" in result.markdown
    assert "正文" in result.markdown
    assert result.metrics["headings"] == 1


def test_html_table_keeps_its_structure():
    """The table must survive as markup, not be flattened into cell texts."""
    html = (
        "<table><tr><th>名称</th><th>值</th></tr>"
        "<tr><td>牛顿第一定律</td><td>1</td></tr></table>"
    )
    result = convert_html(_make_html_bytes(html))
    assert "<table>" in result.markdown
    assert "<th>名称</th>" in result.markdown
    assert result.metrics["tables"] == 1


def test_html_merged_cells_keep_their_spans():
    """A merged cell carries meaning ("this header spans three columns")."""
    html = (
        '<table><tr><th colspan="2">力学</th></tr>'
        "<tr><td>速度</td><td>加速度</td></tr></table>"
    )
    result = convert_html(_make_html_bytes(html))
    assert 'colspan="2"' in result.markdown
    assert "力学" in result.markdown


def test_html_formula_is_extracted():
    html = "<math>x^2 + y^2 = z^2</math>"
    result = convert_html(_make_html_bytes(html))
    assert "$$" in result.markdown
    assert result.metrics["formulas"] == 1


def test_html_list_items_become_bullets():
    html = "<ul><li>要点一</li><li>要点二</li></ul>"
    result = convert_html(_make_html_bytes(html))
    assert "- 要点一" in result.markdown
    assert "- 要点二" in result.markdown


def test_html_entities_are_decoded():
    result = convert_html(_make_html_bytes("<p>1 &lt; 2 &amp; 3 &gt; 2</p>"))
    assert "1 < 2 & 3 > 2" in result.markdown


def test_html_script_content_is_dropped():
    html = "<script>alert(1)</script><p>正文</p>"
    result = convert_html(_make_html_bytes(html))
    assert "alert" not in result.markdown
    assert "正文" in result.markdown


# ---------------------------------------------------------------------------
# XLSX
# ---------------------------------------------------------------------------


def test_xlsx_sheets_become_sections_with_tables():
    result = convert_xlsx(_make_xlsx_bytes())
    assert "## 知识点" in result.markdown
    assert "<table>" in result.markdown
    assert "牛顿第一定律" in result.markdown
    assert result.metrics["tables"] == 1


# ---------------------------------------------------------------------------
# PPTX
# ---------------------------------------------------------------------------


def test_pptx_slides_become_sections():
    result = convert_pptx(_make_pptx_bytes())
    assert "第一章 绪论" in result.markdown
    assert "知识图谱与检索增强" in result.markdown
    assert result.metrics["headings"] >= 1


# ---------------------------------------------------------------------------
# Dispatch
# ---------------------------------------------------------------------------


def test_dispatch_rejects_unknown_suffix():
    with pytest.raises(ValueError, match="没有适用于"):
        convert_to_markdown(b"x", "exe")


def test_docx_has_no_converter():
    """DOCX stays native — a Markdown round-trip would lose information."""
    assert "docx" not in SUPPORTED_SUFFIXES
    with pytest.raises(ValueError):
        convert_to_markdown(b"x", "docx")


@pytest.mark.parametrize("suffix", sorted(SUPPORTED_SUFFIXES))
def test_every_declared_suffix_has_a_converter(suffix):
    """A declared capability must be backed by an implementation.

    The check is "the dispatch table knows this suffix" — which is what
    distinguishes a real converter from a declared-but-missing one.
    """
    # A converter exists iff the dispatch table knows the suffix.
    with pytest.raises(ValueError):
        convert_to_markdown(b"not a real document", "not_a_real_suffix")
    # And the declared suffix must not raise the "no converter" error.
    try:
        convert_to_markdown(b"not a real document", suffix)
    except ValueError as exc:
        assert "没有适用于" not in str(exc)
