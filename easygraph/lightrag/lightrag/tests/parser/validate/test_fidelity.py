"""Tests for the fidelity gate (post-conversion quality checks)."""

from __future__ import annotations

import pytest

from lightrag.parser.validate import (
    Reason,
    Verdict,
    check_fidelity,
    count_formulas,
    count_headings,
    count_tables,
)
from lightrag.parser.validate.fidelity import SourceFacts

#: A body long enough for the ratios to be decidable.
_LONG_BODY = "这是转换后的正文内容，用于测试保真闸门的判定逻辑。" * 20


def test_clean_conversion_is_accepted():
    result = check_fidelity(f"# 标题\n\n{_LONG_BODY}\n", SourceFacts())
    assert result.ok
    assert result.report.verdict is Verdict.ACCEPT


def test_empty_output_is_rejected():
    result = check_fidelity("", SourceFacts())
    assert not result.ok
    assert Reason.ZERO_OUTPUT in result.report.fatal_reasons


def test_near_empty_output_is_rejected():
    result = check_fidelity("短", SourceFacts())
    assert not result.ok
    assert Reason.ZERO_OUTPUT in result.report.fatal_reasons


def test_pua_garbage_is_rejected():
    body = "正常内容。" * 20 + "" * 200
    result = check_fidelity(body, SourceFacts())
    assert not result.ok
    assert Reason.MOJIBAKE_PUA in result.report.fatal_reasons


def test_coverage_below_fail_ratio_is_rejected():
    """The conversion kept far less than the source had."""
    body = "短文本。" * 20  # long enough to clear MIN_OUTPUT_CHARS
    result = check_fidelity(body, SourceFacts(source_chars=10000))
    assert not result.ok
    assert result.metrics["coverage_ratio"] < 0.35


def test_coverage_below_warn_ratio_is_flagged_but_accepted():
    body = "转换后的正文内容，需要足够长以便通过可判定阈值。" * 10
    source_chars = int(len(body) / 0.5)  # 50% coverage
    result = check_fidelity(body, SourceFacts(source_chars=source_chars))
    assert result.ok
    assert result.report.verdict is Verdict.WARN


def test_table_cell_loss_is_flagged():
    body = "# 标题\n\n" + _LONG_BODY + "\n\n<table><tr><td>a</td></tr></table>"
    result = check_fidelity(body, SourceFacts(source_table_cells=100))
    assert result.ok  # a WARN-level finding does not block
    assert result.report.verdict is Verdict.WARN
    assert Reason.TABLE_DEGRADATION in [f.reason for f in result.report.findings]


def test_table_cell_loss_branch_runs_without_a_name_error():
    """The WARN branch must be reachable.

    It once referenced an undefined constant, which raised a NameError
    the moment a document lost 20%~40% of its table cells — a crash
    inside the gate, on the exact documents the gate exists to catch.
    """
    body = "# 标题\n\n" + _LONG_BODY + "\n\n<table><tr><td>a</td></tr></table>"
    # 30% loss → the WARN branch (between STRUCTURE_WARN_DELTA and
    # STRUCTURE_FAIL_DELTA).
    result = check_fidelity(body, SourceFacts(source_table_cells=10))
    assert result.ok
    reasons = [f.reason for f in result.report.findings]
    assert Reason.TABLE_DEGRADATION in reasons


def test_formula_loss_is_flagged():
    body = "# 标题\n\n" + _LONG_BODY
    result = check_fidelity(body, SourceFacts(source_formulas=20))
    assert Reason.FORMULA_LOSS in [f.reason for f in result.report.findings]


def test_page_missing_is_flagged_when_anchors_present():
    body = "<!-- page: 1 -->\n\n" + _LONG_BODY + "\n\n<!-- page: 3 -->"
    result = check_fidelity(
        body, SourceFacts(page_count=4), require_page_coverage=True
    )
    assert not result.ok
    assert Reason.PAGE_MISSING in result.report.fatal_reasons


def test_page_coverage_is_off_by_default():
    """Page completeness is only meaningful when the converter emits
    page anchors — it must not fire on a converter that does not."""
    body = "<!-- page: 1 -->\n\n" + _LONG_BODY
    result = check_fidelity(body, SourceFacts(page_count=4))
    assert result.ok
    assert Reason.PAGE_MISSING not in result.report.fatal_reasons


# ---------------------------------------------------------------------------
# Counters
# ---------------------------------------------------------------------------


def test_pipe_table_is_counted():
    md = "| a | b |\n| --- | --- |\n| 1 | 2 |\n"
    tables, cells = count_tables(md)
    assert tables == 1
    # The delimiter row carries no content: 2 header + 2 body = 4 cells.
    assert cells == 4


def test_html_table_is_counted():
    md = "<table><tr><td>a</td><td>b</td></tr></table>"
    tables, cells = count_tables(md)
    assert tables == 1
    assert cells == 2


def test_formulas_are_counted():
    md = "行内 $x^2$ 与块级\n\n$$ y^2 $$\n"
    assert count_formulas(md) >= 2


def test_headings_are_counted():
    md = "# 一\n\n## 二\n\n### 三\n\n正文\n"
    assert count_headings(md) == 3


def test_heading_like_text_without_space_is_not_a_heading():
    """``#无空格`` is not a Markdown heading."""
    assert count_headings("#无空格\n") == 0


@pytest.mark.parametrize(
    "markdown,expected_formulas",
    [
        ("$$ x $$", 1),
        ("$x$", 1),
        ("no math here", 0),
    ],
)
def test_formula_counting_cases(markdown, expected_formulas):
    assert count_formulas(markdown) == expected_formulas
