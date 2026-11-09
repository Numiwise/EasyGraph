"""End-to-end test for the mdconv engine (document → sidecar)."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from lightrag.parser.base import ParseContext
from lightrag.parser.mdconv.parser import MdConvParser

pytestmark = pytest.mark.offline


_HTML = """<html><body>
<h1>第一章 力学基础</h1>
<h2>1.1 牛顿第一定律</h2>
<p>任何物体都要保持其原来的静止或匀速直线运动状态，直到有外力迫使它改变这种状态为止。</p>
<table><tr><th>物理量</th><th>符号</th><th>单位</th></tr>
<tr><td>力</td><td>F</td><td>N</td></tr>
<tr><td>加速度</td><td>a</td><td>m/s^2</td></tr></table>
<math>F = ma</math>
</body></html>"""


class _FakeRag:
    """Minimal rag stand-in: the parse path only needs two methods."""

    def __init__(self) -> None:
        self.persisted: dict = {}
        self.archived: list[str] = []

    def _resolve_source_file_for_parser(self, file_path, **kwargs) -> str:
        return str(file_path)

    async def _persist_parsed_full_docs(self, doc_id: str, record: dict) -> None:
        self.persisted = record

    async def archive_source(self, path: str) -> None:
        self.archived.append(path)


@pytest.mark.asyncio
async def test_mdconv_parses_html_into_a_sidecar(tmp_path: Path):
    """A document must reach the sidecar contract, not just a text blob."""
    source = tmp_path / "lesson.html"
    source.write_bytes(_HTML.encode("utf-8"))

    rag = _FakeRag()
    ctx = ParseContext(
        rag,
        "doc-mdconv-test",
        str(source),
        {"parse_format": "pending_parse", "parse_engine": "mdconv"},
    )
    result = await MdConvParser().parse(ctx)

    # The sidecar was written and the result points at it.
    assert result.blocks_path
    blocks_path = Path(result.blocks_path)
    assert blocks_path.is_file()

    # The sidecar carries blocks (one per heading), not zero.
    lines = blocks_path.read_text(encoding="utf-8").splitlines()
    meta = json.loads(lines[0])
    assert meta["type"] == "meta"
    assert meta["blocks"] >= 2

    # The table survived as a table (not flattened into prose).
    assert result.content.count("<table") == 1

    # The full_docs row was persisted with the lightrag format.
    assert rag.persisted["parse_format"] == "lightrag"
    assert rag.persisted["content"].startswith("{{LRdoc}}")


@pytest.mark.asyncio
async def test_mdconv_headings_become_separate_blocks(tmp_path: Path):
    """Each heading opens its own block — that is what the chunker needs."""
    source = tmp_path / "lesson.html"
    source.write_bytes(_HTML.encode("utf-8"))

    rag = _FakeRag()
    ctx = ParseContext(
        rag,
        "doc-mdconv-headings",
        str(source),
        {"parse_format": "pending_parse", "parse_engine": "mdconv"},
    )
    result = await MdConvParser().parse(ctx)

    rows = [
        json.loads(line)
        for line in Path(result.blocks_path).read_text(encoding="utf-8").splitlines()[1:]
    ]
    headings = [row["heading"] for row in rows if row.get("heading")]
    assert any("第一章" in h for h in headings)
    assert any("牛顿第一定律" in h for h in headings)
