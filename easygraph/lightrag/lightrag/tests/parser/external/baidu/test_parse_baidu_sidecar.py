"""Integration tests for the ``baidu`` engine with the unified sidecar pipeline.

Stubs :meth:`BaiduRawClient.download_into` so no real Baidu API is contacted;
the focus is on:

- happy path: cache miss → fake bundle written → sidecar emitted with all
  expected files at the spec-compliant locations
- cache hit: a pre-existing valid ``*.baidu_raw/`` + manifest causes
  ``BaiduRawClient.download_into`` NOT to be called
- ``LIGHTRAG_FORCE_REPARSE_BAIDU=true`` forces a re-download
- source content swap → cache miss
- options_signature change (``BAIDU_MERGE_TABLES`` toggle) → cache miss
- the Markdown twin disagreeing with the JSON → the document is refused
- zero blocks → parse fails loudly (no half-baked sidecar)
"""

from __future__ import annotations

import asyncio
import json
from pathlib import Path
from typing import Any

import numpy as np
import pytest

from lightrag import LightRAG
from lightrag.constants import FULL_DOCS_FORMAT_LIGHTRAG
from lightrag.parser.base import ParseContext
from lightrag.parser.registry import get_parser
from lightrag.utils import EmbeddingFunc, Tokenizer


async def _parse_via_registry(rag, engine, doc_id, file_path, content_data):
    """Drive a parser the way the pipeline worker does (registry dispatch)."""
    result = await get_parser(engine).parse(
        ParseContext(rag, doc_id, file_path, content_data)
    )
    return result.to_dict()


class _SimpleTokenizerImpl:
    def encode(self, content: str) -> list[str]:
        return [ord(ch) for ch in content]

    def decode(self, tokens: list[int]) -> str:
        return "".join(chr(t) for t in tokens)


async def _mock_embedding(texts: list[str]) -> np.ndarray:
    return np.random.rand(len(texts), 32)


async def _mock_llm(prompt: Any, **kwargs: Any) -> str:
    return '{"name":"x","summary":"s","detail_description":"d"}'


def _new_rag(tmp_path: Path) -> LightRAG:
    return LightRAG(
        working_dir=str(tmp_path),
        workspace=f"test-baidu-sidecar-{tmp_path.name}",
        llm_model_func=_mock_llm,
        embedding_func=EmbeddingFunc(
            embedding_dim=32,
            max_token_size=4096,
            func=_mock_embedding,
        ),
        tokenizer=Tokenizer("mock-tokenizer", _SimpleTokenizerImpl()),
        vlm_process_enable=False,
    )


#: The structured parse result the service produces.
_FAKE_BAIDU_JSON = {
    "file_name": "demo.pdf",
    "pages": [
        {
            "page_num": 1,
            "meta": {"page_width": 1000.0, "page_height": 2000.0},
            "layouts": [
                {
                    "layout_id": "l0",
                    "type": "doc_title",
                    "text": "第一章 总则",
                    "position": [100, 100, 800, 60],
                },
                {
                    "layout_id": "l1",
                    "type": "text",
                    "text": "Body paragraph.",
                    "position": [100, 200, 800, 40],
                },
                {
                    "layout_id": "l2",
                    "type": "table",
                    "position": [100, 300, 800, 200],
                },
                {
                    "layout_id": "l3",
                    "type": "display_formula",
                    "text": "E = mc^2",
                    "position": [100, 600, 400, 40],
                },
                {
                    "layout_id": "l4",
                    "type": "image",
                    "position": [500, 600, 300, 200],
                },
            ],
            "tables": [
                {
                    "layout_id": "l2",
                    "markdown": "",
                    "cells": [
                        {"text": "h1"},
                        {"text": "h2"},
                        {"text": "a"},
                        {"text": "b"},
                    ],
                    "matrix": [[0, 1], [2, 3]],
                }
            ],
            "images": [
                {
                    "layout_id": "l4",
                    "data_url": "https://example.test/l4.png",
                    "position": [500, 600, 300, 200],
                }
            ],
        }
    ],
}

#: The Markdown twin the service produces alongside the JSON.  It must be a
#: *faithful* rendering of :data:`_FAKE_BAIDU_JSON` — the adapter
#: cross-checks the two renderings and refuses the document when they
#: disagree about their table / formula / heading counts.
_FAKE_BAIDU_MD = """# 第一章 总则

Body paragraph.

<table><tr><th>h1</th><th>h2</th></tr><tr><td>a</td><td>b</td></tr></table>

$$ E = mc^2 $$
"""


def _install_fake_download(monkeypatch: pytest.MonkeyPatch) -> dict[str, int]:
    """Replace ``BaiduRawClient.download_into`` with a recorder that writes
    a synthetic raw bundle.

    The manifest is deliberately **not** written here: the production
    ``BaiduParser.download_into`` writes it from the bundle that was just
    downloaded, so the stub returns only the outcome the real client
    returns and the manifest path stays under test.
    """
    import lightrag.parser.external.baidu.client as client_mod

    counters = {"calls": 0}

    async def _fake_download(self, raw_dir: Path, source_file_path: Path, **_kwargs):
        counters["calls"] += 1
        raw_dir.mkdir(parents=True, exist_ok=True)
        main_json = raw_dir / "demo.json"
        main_json.write_text(json.dumps(_FAKE_BAIDU_JSON), encoding="utf-8")
        (raw_dir / "demo.md").write_text(_FAKE_BAIDU_MD, encoding="utf-8")
        images = raw_dir / "images"
        images.mkdir(exist_ok=True)
        (images / "l4.png").write_bytes(b"\x89PNG fake")
        return {
            "task_id": f"fake-{counters['calls']}",
            "file_name": "demo.pdf",
            "options": {},
        }

    monkeypatch.setattr(client_mod.BaiduRawClient, "download_into", _fake_download)
    return counters


def _stub_pipeline(monkeypatch: pytest.MonkeyPatch, rag: LightRAG, src: Path) -> None:
    """Common pipeline-level stubs: avoid moving the source file and pin
    the file resolver to the synthetic path."""

    async def _noop_archive(_p: str) -> None:
        return None

    import lightrag.pipeline as pipeline_module

    monkeypatch.setattr(
        pipeline_module,
        "archive_docx_source_after_full_docs_sync",
        _noop_archive,
    )
    monkeypatch.setattr(rag, "_resolve_source_file_for_parser", lambda _p: str(src))


def _seed_doc_status(rag: LightRAG, doc_id: str) -> Any:
    return rag.doc_status.upsert(
        {
            doc_id: {
                "status": "PARSING",
                "content_summary": "",
                "content_length": 0,
                "chunks_count": 0,
                "chunks_list": [],
                "created_at": "2026-05-18T00:00:00+00:00",
                "updated_at": "2026-05-18T00:00:00+00:00",
                "file_path": "demo.pdf",
                "track_id": "trk",
                "content_hash": "",
                "metadata": {},
            }
        }
    )


@pytest.fixture(autouse=True)
def baidu_credentials(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("BAIDU_API_KEY", "ak")
    monkeypatch.setenv("BAIDU_SECRET_KEY", "sk")
    monkeypatch.delenv("LIGHTRAG_FORCE_REPARSE_BAIDU", raising=False)
    for name in (
        "BAIDU_MERGE_TABLES",
        "BAIDU_RELEVEL_TITLES",
        "BAIDU_RECOGNIZE_SEAL",
        "BAIDU_ANALYSIS_CHART",
        "BAIDU_RETURN_SPAN_BOXES",
        "BAIDU_ENGINE_VERSION",
    ):
        monkeypatch.delenv(name, raising=False)


# ---------------------------------------------------------------------------
# Tests
# ---------------------------------------------------------------------------


@pytest.mark.offline
def test_parse_baidu_emits_compliant_sidecar(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def _run() -> None:
        counters = _install_fake_download(monkeypatch)

        input_dir = tmp_path / "inputs" / "ws"
        input_dir.mkdir(parents=True)
        src = input_dir / "demo.pdf"
        src.write_bytes(b"PDFPDF" * 256)

        rag = _new_rag(tmp_path)
        await rag.initialize_storages()
        try:
            _stub_pipeline(monkeypatch, rag, src)
            doc_id = "doc-abcdef0123456789abcdef0123456789"
            await _seed_doc_status(rag, doc_id)

            parsed = await _parse_via_registry(
                rag,
                "baidu",
                doc_id=doc_id,
                file_path="demo.pdf",
                content_data={},
            )
            assert counters["calls"] == 1

            parsed_dir = Path(parsed["blocks_path"]).parent
            assert parsed["parse_format"] == FULL_DOCS_FORMAT_LIGHTRAG
            assert parsed_dir.name == "demo.pdf.parsed"

            files = {p.name for p in parsed_dir.iterdir() if p.is_file()}
            assert "demo.blocks.jsonl" in files
            assert "demo.tables.json" in files
            assert "demo.drawings.json" in files
            assert "demo.equations.json" in files
            assert (parsed_dir / "demo.blocks.assets").is_dir()
            assert (parsed_dir / "demo.blocks.assets" / "l4.png").is_file()

            blocks_raw = (parsed_dir / "demo.blocks.jsonl").read_text()
            lines = blocks_raw.splitlines()
            meta = json.loads(lines[0])
            rows = [json.loads(line) for line in lines[1:]]
            assert meta["parse_engine"] == "baidu"
            assert meta["doc_title"] == "第一章 总则"
            assert meta["table_file"] is True
            assert meta["drawing_file"] is True
            assert meta["equation_file"] is True

            contents = " ".join(row.get("content", "") for row in rows)
            assert '<table id="tb-' in contents
            assert "<drawing" in contents
            assert "<equation" in contents

            # Raw bundle preserved next to the sidecar.
            raw_dir = parsed_dir.parent / "demo.pdf.baidu_raw"
            assert (raw_dir / "_manifest.json").is_file()
            assert (raw_dir / "demo.json").is_file()
            assert (raw_dir / "demo.md").is_file()
            assert (raw_dir / "images" / "l4.png").is_file()

            # The table's merged cells survived as HTML.
            tables = json.loads((parsed_dir / "demo.tables.json").read_text())["tables"]
            (_, table_item) = next(iter(tables.items()))
            assert "h1" in table_item["content"]
        finally:
            await rag.finalize_storages()

    asyncio.new_event_loop().run_until_complete(_run())


@pytest.mark.offline
def test_parse_baidu_cache_hit_skips_download(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def _run() -> None:
        counters = _install_fake_download(monkeypatch)

        input_dir = tmp_path / "inputs" / "ws"
        input_dir.mkdir(parents=True)
        src = input_dir / "demo.pdf"
        src.write_bytes(b"PDFPDF" * 256)

        rag = _new_rag(tmp_path)
        await rag.initialize_storages()
        try:
            _stub_pipeline(monkeypatch, rag, src)
            doc_id = "doc-abcdef0123456789abcdef0123456789"
            await _seed_doc_status(rag, doc_id)

            await _parse_via_registry(
                rag, "baidu", doc_id=doc_id, file_path="demo.pdf", content_data={}
            )
            assert counters["calls"] == 1

            await _parse_via_registry(
                rag, "baidu", doc_id=doc_id, file_path="demo.pdf", content_data={}
            )
            assert counters["calls"] == 1, "cache hit must not re-download"

            monkeypatch.setenv("LIGHTRAG_FORCE_REPARSE_BAIDU", "true")
            await _parse_via_registry(
                rag, "baidu", doc_id=doc_id, file_path="demo.pdf", content_data={}
            )
            assert counters["calls"] == 2
        finally:
            await rag.finalize_storages()

    asyncio.new_event_loop().run_until_complete(_run())


@pytest.mark.offline
def test_parse_baidu_cache_invalidates_on_source_change(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def _run() -> None:
        counters = _install_fake_download(monkeypatch)

        input_dir = tmp_path / "inputs" / "ws"
        input_dir.mkdir(parents=True)
        src = input_dir / "demo.pdf"
        src.write_bytes(b"PDFPDF" * 256)

        rag = _new_rag(tmp_path)
        await rag.initialize_storages()
        try:
            _stub_pipeline(monkeypatch, rag, src)
            doc_id = "doc-abcdef0123456789abcdef0123456789"
            await _seed_doc_status(rag, doc_id)

            await _parse_via_registry(
                rag, "baidu", doc_id=doc_id, file_path="demo.pdf", content_data={}
            )
            assert counters["calls"] == 1

            data = src.read_bytes()
            src.write_bytes(b"\x00" + data[1:])

            await _parse_via_registry(
                rag, "baidu", doc_id=doc_id, file_path="demo.pdf", content_data={}
            )
            assert counters["calls"] == 2
        finally:
            await rag.finalize_storages()

    asyncio.new_event_loop().run_until_complete(_run())


@pytest.mark.offline
def test_parse_baidu_options_signature_invalidates_cache(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def _run() -> None:
        counters = _install_fake_download(monkeypatch)

        input_dir = tmp_path / "inputs" / "ws"
        input_dir.mkdir(parents=True)
        src = input_dir / "demo.pdf"
        src.write_bytes(b"PDFPDF" * 256)

        rag = _new_rag(tmp_path)
        await rag.initialize_storages()
        try:
            _stub_pipeline(monkeypatch, rag, src)
            doc_id = "doc-abcdef0123456789abcdef0123456789"
            await _seed_doc_status(rag, doc_id)

            await _parse_via_registry(
                rag, "baidu", doc_id=doc_id, file_path="demo.pdf", content_data={}
            )
            assert counters["calls"] == 1

            # Cross-page table merging changes the produced structure, so the
            # bundle must not be reused.
            monkeypatch.setenv("BAIDU_MERGE_TABLES", "false")
            await _parse_via_registry(
                rag, "baidu", doc_id=doc_id, file_path="demo.pdf", content_data={}
            )
            assert counters["calls"] == 2, (
                "BAIDU_MERGE_TABLES change must invalidate the bundle cache"
            )
        finally:
            await rag.finalize_storages()

    asyncio.new_event_loop().run_until_complete(_run())


@pytest.mark.offline
def test_parse_baidu_refuses_a_document_whose_twin_disagrees(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """The Markdown twin is missing the table the JSON declares.

    One of the two renderings dropped content, so the document must not
    enter the graph on the strength of the JSON alone.
    """

    async def _run() -> None:
        import lightrag.parser.external.baidu.client as client_mod

        async def _fake_download(self, raw_dir: Path, source_file_path: Path, **_kwargs):
            raw_dir.mkdir(parents=True, exist_ok=True)
            (raw_dir / "demo.json").write_text(
                json.dumps(_FAKE_BAIDU_JSON), encoding="utf-8"
            )
            # The twin lost the table.
            (raw_dir / "demo.md").write_text(
                "# 第一章 总则\n\nBody paragraph.\n\n$$ E = mc^2 $$\n",
                encoding="utf-8",
            )
            images = raw_dir / "images"
            images.mkdir(exist_ok=True)
            (images / "l4.png").write_bytes(b"\x89PNG fake")
            return {
                "task_id": "fake-mismatch",
                "file_name": "demo.pdf",
                "options": {},
            }

        monkeypatch.setattr(
            client_mod.BaiduRawClient, "download_into", _fake_download
        )

        input_dir = tmp_path / "inputs" / "ws"
        input_dir.mkdir(parents=True)
        src = input_dir / "demo.pdf"
        src.write_bytes(b"PDFPDF" * 256)

        rag = _new_rag(tmp_path)
        await rag.initialize_storages()
        try:
            _stub_pipeline(monkeypatch, rag, src)
            doc_id = "doc-abcdef0123456789abcdef0123456789"
            await _seed_doc_status(rag, doc_id)

            with pytest.raises(ValueError, match="双渲染结构不一致"):
                await _parse_via_registry(
                    rag, "baidu", doc_id=doc_id, file_path="demo.pdf", content_data={}
                )

            blocks_files = list(tmp_path.rglob("*.blocks.jsonl"))
            assert not blocks_files, (
                f"sidecar emitted despite the twin mismatch: {blocks_files}"
            )
        finally:
            await rag.finalize_storages()

    asyncio.new_event_loop().run_until_complete(_run())


@pytest.mark.offline
def test_parse_baidu_zero_blocks_raises(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """A bundle whose pages carry no content elements must fail loudly so
    the document is marked failed — never persist a half-baked sidecar."""

    async def _run() -> None:
        import lightrag.parser.external.baidu.client as client_mod

        empty_result = {"file_name": "demo.pdf", "pages": []}

        async def _fake_download(self, raw_dir: Path, source_file_path: Path, **_kwargs):
            raw_dir.mkdir(parents=True, exist_ok=True)
            (raw_dir / "demo.json").write_text(
                json.dumps(empty_result), encoding="utf-8"
            )
            # The twin must agree with the JSON (both are empty).
            (raw_dir / "demo.md").write_text("", encoding="utf-8")
            return {
                "task_id": "fake-empty",
                "file_name": "demo.pdf",
                "options": {},
            }

        monkeypatch.setattr(
            client_mod.BaiduRawClient, "download_into", _fake_download
        )

        input_dir = tmp_path / "inputs" / "ws"
        input_dir.mkdir(parents=True)
        src = input_dir / "demo.pdf"
        src.write_bytes(b"PDFPDF" * 256)

        rag = _new_rag(tmp_path)
        await rag.initialize_storages()
        try:
            _stub_pipeline(monkeypatch, rag, src)
            doc_id = "doc-abcdef0123456789abcdef0123456789"
            await _seed_doc_status(rag, doc_id)

            with pytest.raises(ValueError, match="zero blocks"):
                await _parse_via_registry(
                    rag, "baidu", doc_id=doc_id, file_path="demo.pdf", content_data={}
                )

            blocks_files = list(tmp_path.rglob("*.blocks.jsonl"))
            assert not blocks_files, (
                f"sidecar emitted despite zero-blocks failure: {blocks_files}"
            )
        finally:
            await rag.finalize_storages()

    asyncio.new_event_loop().run_until_complete(_run())
