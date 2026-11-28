"""回归测试：保真闸门必须真的能检出「转换丢内容」。

缺陷背景
--------
``mdconv`` 的三个转换器（pptx / xlsx / html）过去只产出 ``tables`` /
``formulas`` / ``headings``，**从不产出** ``source_chars`` 与
``table_cells``。``mdconv/parser.py`` 从 ``conversion.metrics`` 取
``source_chars`` / ``table_cells`` 传给 ``check_fidelity``，于是
``fidelity.py`` 里 ``if source.source_chars:`` 与
``if source.source_table_cells:`` **恒为假** —— 覆盖率门禁与表格退化检测
**从未触发过**。

更根本的是：源侧数字与产物侧数字**同源**（都来自转换器自己的统计），
恒等，永远测不出丢失。

这些测试钉住两件事：

1. 转换器必须产出**源侧独立事实**（``source_*``），其单位与产物侧不同源；
2. 保真闸门在转换真的丢内容时**必须报错**。
"""

from __future__ import annotations

import pytest

from lightrag.parser.mdconv.converters import (
    convert_html,
    convert_pptx,
    convert_xlsx,
)
from lightrag.parser.validate.fidelity import SourceFacts, check_fidelity
from lightrag.parser.validate.report import Reason

pytestmark = pytest.mark.offline

_LONG_BODY = "这是转换后的正文内容，用于测试保真闸门的判定逻辑。" * 20


def _make_html_bytes(body: str) -> bytes:
    return f"<html><body>{body}</body></html>".encode("utf-8")


def _make_xlsx_bytes() -> bytes:
    from io import BytesIO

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
    from io import BytesIO

    from pptx import Presentation

    prs = Presentation()
    slide = prs.slides.add_slide(prs.slide_layouts[1])
    slide.shapes.title.text = "第一章 绪论"
    slide.placeholders[1].text = "本章要点：知识图谱与检索增强。"
    buffer = BytesIO()
    prs.save(buffer)
    return buffer.getvalue()


# ---------------------------------------------------------------------------
# 1) 转换器必须产出源侧独立事实
# ---------------------------------------------------------------------------


def test_html_converter_reports_source_side_facts():
    """HTML 转换器必须报告源侧事实（剥标签前的正文长度 / 单元格数）。"""
    html = (
        "<h1>第一章</h1><p>正文内容。</p>"
        "<table><tr><th>a</th><th>b</th></tr><tr><td>1</td><td>2</td></tr></table>"
    )
    result = convert_html(_make_html_bytes(html))

    # 源侧事实存在且为正。
    assert result.metrics["source_chars"] > 0
    assert result.metrics["source_table_cells"] == 4
    assert result.metrics["source_tables"] == 1
    assert result.metrics["source_headings"] == 1

    # 源侧字符数不能等于产物 Markdown 的长度（那会让差分恒等）。
    assert result.metrics["source_chars"] != len(result.markdown)


def test_xlsx_converter_reports_source_side_facts():
    result = convert_xlsx(_make_xlsx_bytes())

    assert result.metrics["source_chars"] > 0
    assert result.metrics["source_table_cells"] == 4
    assert result.metrics["source_tables"] == 1
    assert result.metrics["source_headings"] == 1


def test_pptx_converter_reports_source_side_facts():
    result = convert_pptx(_make_pptx_bytes())

    assert result.metrics["source_chars"] > 0
    assert result.metrics["source_headings"] == 1
    # PPTX 没有可可靠识别的公式标记 —— 必须是 None（不可判定），不是 0。
    assert result.metrics["source_formulas"] is None


def test_source_chars_is_independent_of_the_markdown_length():
    """源侧字符数来自源文件，不能是产物长度的复刻。

    一个「表格撑大产物」的 HTML 会让产物比源侧文本长；若源侧数字等于产物
    长度，覆盖率差分就恒为 1，闸门形同虚设。
    """
    html = "<p>短</p><table>" + "<tr><td>x</td></tr>" * 200 + "</table>"
    result = convert_html(_make_html_bytes(html))

    assert result.metrics["source_chars"] < len(result.markdown)


# ---------------------------------------------------------------------------
# 2) 保真闸门在真的丢内容时必须报错
# ---------------------------------------------------------------------------


def test_fidelity_gate_detects_a_dropped_table():
    """转换丢掉表格单元格时，闸门必须检出（过去的实现恒不触发）。"""
    # 源侧有 100 个单元格，产物侧只有 1 个 —— 99% 丢失。
    source = SourceFacts(source_table_cells=100)
    body = f"# 标题\n\n{_LONG_BODY}\n\n<table><tr><td>a</td></tr></table>"

    result = check_fidelity(body, source)

    # TABLE_DEGRADATION 默认是 WARN 级：不拒绝入库，但必须**检出**并记录比例。
    assert Reason.TABLE_DEGRADATION in [f.reason for f in result.report.findings]
    assert result.metrics["table_cell_loss"] > 0.9


def test_fidelity_gate_detects_a_missing_body():
    """转换只留下原文一小部分时，覆盖率门禁必须触发。"""
    source = SourceFacts(source_chars=10000)
    body = "短文本。" * 20  # 长过 MIN_OUTPUT_CHARS，但只有原文约 1%

    result = check_fidelity(body, source)

    assert not result.ok
    assert Reason.ZERO_OUTPUT in result.report.fatal_reasons
    assert result.metrics["coverage_ratio"] < 0.35


def test_converter_output_with_real_source_facts_passes_the_gate():
    """正常转换在接上真实源侧事实后必须通过闸门（不能误杀）。"""
    html = (
        "<h1>第一章</h1><p>" + _LONG_BODY + "</p>"
        "<table><tr><th>a</th><th>b</th></tr><tr><td>1</td><td>2</td></tr></table>"
    )
    conversion = convert_html(_make_html_bytes(html))

    source = SourceFacts(
        source_chars=conversion.metrics["source_chars"],
        source_table_cells=conversion.metrics["source_table_cells"],
    )
    result = check_fidelity(conversion.markdown, source)

    assert result.ok, [f.message for f in result.report.findings]


# ---------------------------------------------------------------------------
# 3) 语义不对齐的项要跳过，不能误报
# ---------------------------------------------------------------------------


def test_incomparable_formula_counts_are_skipped_not_misreported():
    """源侧 ``<math>`` 元素数与产物侧 ``$$…$$`` 块数单位不同 —— 必须跳过。

    直接相减会凭空造出一次「公式丢失」，那比不检查更糟：它会让正常文档
    被拒。
    """
    source = SourceFacts(source_formulas=5, comparable={"formulas": False})
    body = f"# 标题\n\n{_LONG_BODY}"

    result = check_fidelity(body, source)

    assert result.ok
    assert Reason.FORMULA_LOSS not in [f.reason for f in result.report.findings]
    assert result.metrics["formula_loss"] is None
    assert result.metrics["formulas_comparable"] is False


def test_incomparable_heading_counts_are_skipped():
    source = SourceFacts(source_headings=20, comparable={"headings": False})
    body = f"# 标题\n\n{_LONG_BODY}"

    result = check_fidelity(body, source)

    assert result.ok
    assert Reason.HEADING_HIERARCHY not in [f.reason for f in result.report.findings]
    assert result.metrics["heading_loss"] is None


def test_comparable_formula_counts_are_still_checked():
    """单位一致时，公式丢失仍必须被检出。"""
    source = SourceFacts(source_formulas=20)
    body = f"# 标题\n\n{_LONG_BODY}"

    result = check_fidelity(body, source)

    assert Reason.FORMULA_LOSS in [f.reason for f in result.report.findings]
    assert result.metrics["formula_loss"] == 1.0
