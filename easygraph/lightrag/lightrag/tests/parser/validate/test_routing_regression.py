"""Regression test: the routing must send structured formats to
structure-preserving engines.

Before the routing was configured, every document went to the ``legacy``
engine — which flattens headings, tables and formulas into plain text.
The loss is invisible in the graph (entities still appear) but the
knowledge is mis-attributed, so it has to be pinned by a test.
"""

from __future__ import annotations

import pytest

from lightrag.parser.routing import resolve_file_parser_engine

pytestmark = pytest.mark.offline


#: The routing the deployment ships with (mirrors the compose
#: ``LIGHTRAG_PARSER`` value).
_ROUTING = (
    "docx:native-teP;md:native-teP;textpack:native-teP;"
    "pptx:mdconv-teP;xlsx:mdconv-teP;html:mdconv-teP;htm:mdconv-teP;"
    "pdf:baidu-teP;*:legacy-R"
)


@pytest.fixture
def routing_env(monkeypatch):
    """Configure the deployment routing + the Baidu credentials."""
    monkeypatch.setenv("LIGHTRAG_PARSER", _ROUTING)
    monkeypatch.setenv("BAIDU_API_KEY", "ak")
    monkeypatch.setenv("BAIDU_SECRET_KEY", "sk")
    # A clean routing cache between tests.
    import lightrag.parser.routing as routing

    routing.lru_cache_clear() if hasattr(routing, "lru_cache_clear") else None
    yield
    monkeypatch.undo()


@pytest.mark.parametrize(
    "filename,expected",
    [
        ("lesson.docx", "native"),
        ("lesson.md", "native"),
        ("lesson.textpack", "native"),
        ("slides.pptx", "mdconv"),
        ("data.xlsx", "mdconv"),
        ("page.html", "mdconv"),
        ("paper.pdf", "baidu"),
    ],
)
def test_structured_formats_route_to_structure_preserving_engines(
    routing_env, filename: str, expected: str
):
    """Each format must reach an engine that keeps its structure.

    ``legacy`` (plain-text extraction) is only acceptable for formats
    that have no structure to lose.
    """
    assert resolve_file_parser_engine(filename) == expected


def test_plain_text_falls_back_to_legacy(routing_env):
    """A ``.txt`` has no structure, so plain-text extraction is correct."""
    assert resolve_file_parser_engine("notes.txt") == "legacy"


def test_the_routing_never_sends_a_structured_format_to_legacy(routing_env):
    """The core regression: no structured format may reach ``legacy``.

    Losing a table's merged cells or a formula is invisible in the graph
    but corrupts the knowledge attribution, so it must be pinned.
    """
    for filename in (
        "lesson.docx",
        "lesson.md",
        "slides.pptx",
        "data.xlsx",
        "paper.pdf",
    ):
        assert resolve_file_parser_engine(filename) != "legacy", (
            f"{filename} 落到了 legacy —— 结构信息会在抽取前被拍平"
        )
