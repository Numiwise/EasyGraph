"""闸门阈值可通过环境变量覆盖（默认不变，非法值回退默认）。"""

from __future__ import annotations

import pytest

from lightrag.parser.validate.fidelity import (
    COVERAGE_FAIL_RATIO,
    COVERAGE_WARN_RATIO,
    STRUCTURE_FAIL_DELTA,
    STRUCTURE_WARN_DELTA,
    SourceFacts,
    check_fidelity,
    fidelity_thresholds,
)
from lightrag.parser.validate.textquality import (
    MOJIBAKE_FAIL_RATIO,
    MOJIBAKE_WARN_RATIO,
    mojibake_thresholds,
)

pytestmark = pytest.mark.offline

_LONG_BODY = "这是转换后的正文内容，用于测试保真闸门的判定逻辑。" * 20


def test_defaults_are_unchanged(monkeypatch):
    monkeypatch.delenv("DOC_FIDELITY_COVERAGE_WARN", raising=False)
    monkeypatch.delenv("DOC_FIDELITY_COVERAGE_FAIL", raising=False)
    monkeypatch.delenv("DOC_FIDELITY_STRUCTURE_WARN", raising=False)
    monkeypatch.delenv("DOC_FIDELITY_STRUCTURE_FAIL", raising=False)
    monkeypatch.delenv("DOC_MOJIBAKE_WARN", raising=False)
    monkeypatch.delenv("DOC_MOJIBAKE_FAIL", raising=False)

    thresholds = fidelity_thresholds()
    assert thresholds["coverage_warn"] == COVERAGE_WARN_RATIO
    assert thresholds["coverage_fail"] == COVERAGE_FAIL_RATIO
    assert thresholds["structure_warn"] == STRUCTURE_WARN_DELTA
    assert thresholds["structure_fail"] == STRUCTURE_FAIL_DELTA
    assert mojibake_thresholds() == (MOJIBAKE_WARN_RATIO, MOJIBAKE_FAIL_RATIO)


def test_valid_env_values_override(monkeypatch):
    monkeypatch.setenv("DOC_FIDELITY_COVERAGE_WARN", "0.9")
    monkeypatch.setenv("DOC_FIDELITY_COVERAGE_FAIL", "0.8")
    monkeypatch.setenv("DOC_FIDELITY_STRUCTURE_WARN", "0.1")
    monkeypatch.setenv("DOC_FIDELITY_STRUCTURE_FAIL", "0.2")
    monkeypatch.setenv("DOC_MOJIBAKE_WARN", "0.01")
    monkeypatch.setenv("DOC_MOJIBAKE_FAIL", "0.02")

    thresholds = fidelity_thresholds()
    assert thresholds["coverage_warn"] == 0.9
    assert thresholds["coverage_fail"] == 0.8
    assert thresholds["structure_warn"] == 0.1
    assert thresholds["structure_fail"] == 0.2
    assert mojibake_thresholds() == (0.01, 0.02)


@pytest.mark.parametrize("bad", ["abc", "", "   ", "-1", "2", "1.5"])
def test_invalid_env_values_fall_back_to_defaults(monkeypatch, bad):
    monkeypatch.setenv("DOC_FIDELITY_COVERAGE_WARN", bad)
    monkeypatch.setenv("DOC_MOJIBAKE_FAIL", bad)

    thresholds = fidelity_thresholds()
    assert thresholds["coverage_warn"] == COVERAGE_WARN_RATIO
    assert mojibake_thresholds()[1] == MOJIBAKE_FAIL_RATIO


def test_env_thresholds_actually_change_the_gate(monkeypatch):
    """阈值必须真的影响判定，而不只是被读出来。"""
    body = "短文本。" * 20
    source = SourceFacts(source_chars=int(len(body) / 0.5))

    # 默认 60% 警告阈值 → 50% 覆盖率只 WARN。
    monkeypatch.delenv("DOC_FIDELITY_COVERAGE_WARN", raising=False)
    assert check_fidelity(body, source).ok

    # 收紧到 90% → 同样的覆盖率变成严重缺失（拒绝）。
    monkeypatch.setenv("DOC_FIDELITY_COVERAGE_WARN", "0.9")
    monkeypatch.setenv("DOC_FIDELITY_COVERAGE_FAIL", "0.9")
    result = check_fidelity(body, source)
    assert not result.ok


def test_mojibake_threshold_change_is_honoured(monkeypatch):
    """乱码阈值收紧后，含少量乱码的文档必须被拒。"""
    body = "正常内容。" * 40 + "�" * 30
    source = SourceFacts()

    monkeypatch.setenv("DOC_MOJIBAKE_FAIL", "0.9")
    assert not check_fidelity(body, source).ok
