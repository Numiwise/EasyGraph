"""Tests for :class:`BaiduIRBuilder`.

The builder turns the PaddleOCR-VL parse result into the sidecar IR.  The
tests pin the conversion rules that decide whether the document enters the
graph with its structure intact:

- headings open their own block and carry their level,
- page furniture (header / footer / page number) never reaches the body,
- a table's merged cells survive as ``rowspan`` / ``colspan``,
- a display formula becomes a block equation, an inline formula an inline
  one, and the equation *number* is dropped,
- an image whose bytes were not downloaded is skipped rather than
  rendered with an empty path,
- positions are normalized to the 1000-unit grid.
"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

from lightrag.parser.external.baidu.ir_builder import BaiduIRBuilder


def _write_bundle(
    raw_dir: Path,
    *,
    stem: str = "demo",
    payload: dict[str, Any] | None = None,
) -> Path:
    raw_dir.mkdir(parents=True, exist_ok=True)
    document = payload if payload is not None else {"pages": []}
    path = raw_dir / f"{stem}.json"
    path.write_text(json.dumps(document, ensure_ascii=False), encoding="utf-8")
    return path


def _page(
    layouts: list[dict[str, Any]],
    *,
    page_num: int = 1,
    page_width: float = 1000.0,
    page_height: float = 2000.0,
) -> dict[str, Any]:
    return {
        "page_num": page_num,
        "meta": {"page_width": page_width, "page_height": page_height},
        "layouts": layouts,
        "tables": [],
        "images": [],
    }


def test_ir_builder_reads_text_and_headings(tmp_path: Path) -> None:
    raw_dir = tmp_path / "demo.baidu_raw"
    _write_bundle(
        raw_dir,
        payload={
            "pages": [
                _page(
                    [
                        {
                            "layout_id": "l0",
                            "type": "doc_title",
                            "text": "第一章 总则",
                        },
                        {
                            "layout_id": "l1",
                            "type": "paragraph_title",
                            "sub_type": "2",
                            "text": "1.1 适用范围",
                        },
                        {"layout_id": "l2", "type": "text", "text": "正文内容。"},
                    ]
                )
            ]
        },
    )

    ir = BaiduIRBuilder().normalize_from_workdir(raw_dir, document_name="demo.pdf")

    assert ir.doc_title == "第一章 总则"
    assert len(ir.blocks) == 2
    first, second = ir.blocks
    assert first.heading == "第一章 总则"
    assert first.level == 1
    assert second.heading == "1.1 适用范围"
    assert second.level == 2
    assert second.parent_headings == ["第一章 总则"]
    assert "正文内容。" in second.content_template


def test_ir_builder_drops_page_furniture(tmp_path: Path) -> None:
    raw_dir = tmp_path / "demo.baidu_raw"
    _write_bundle(
        raw_dir,
        payload={
            "pages": [
                _page(
                    [
                        {"layout_id": "h", "type": "header", "text": "某某出版社"},
                        {"layout_id": "f", "type": "footer", "text": "第 3 页"},
                        {"layout_id": "n", "type": "number", "text": "3"},
                        {"layout_id": "b", "type": "text", "text": "正文"},
                    ]
                )
            ]
        },
    )

    ir = BaiduIRBuilder().normalize_from_workdir(raw_dir, document_name="demo.pdf")

    body = "\n".join(block.content_template for block in ir.blocks)
    assert "正文" in body
    assert "某某出版社" not in body
    assert "第 3 页" not in body


def test_ir_builder_renders_a_table_with_merged_cells(tmp_path: Path) -> None:
    raw_dir = tmp_path / "demo.baidu_raw"
    _write_bundle(
        raw_dir,
        payload={
            "pages": [
                _page(
                    [
                        {"layout_id": "t", "type": "table"},
                    ]
                )
            ]
        },
    )
    # The table object the layout points at: a 2x3 grid whose first cell
    # spans two rows.
    payload = json.loads((raw_dir / "demo.json").read_text(encoding="utf-8"))
    payload["pages"][0]["tables"] = [
        {
            "layout_id": "t",
            "markdown": "",
            "cells": [
                {"text": "跨行单元格"},
                {"text": "B1"},
                {"text": "C1"},
                {"text": "A2"},
                {"text": "B2"},
                {"text": "C2"},
            ],
            "matrix": [[0, 1, 2], [0, 3, 4]],
        }
    ]
    (raw_dir / "demo.json").write_text(
        json.dumps(payload, ensure_ascii=False), encoding="utf-8"
    )

    ir = BaiduIRBuilder().normalize_from_workdir(raw_dir, document_name="demo.pdf")

    assert ir.blocks
    block = ir.blocks[0]
    assert len(block.tables) == 1
    table = block.tables[0]
    assert table.html is not None
    assert "<table>" in table.html
    assert 'rowspan="2"' in table.html
    assert "跨行单元格" in table.html
    assert table.num_rows == 2


def test_ir_builder_falls_back_to_markdown_table(tmp_path: Path) -> None:
    raw_dir = tmp_path / "demo.baidu_raw"
    _write_bundle(
        raw_dir,
        payload={"pages": [_page([{"layout_id": "t", "type": "table"}])]},
    )
    payload = json.loads((raw_dir / "demo.json").read_text(encoding="utf-8"))
    payload["pages"][0]["tables"] = [
        {
            "layout_id": "t",
            "markdown": "| 姓名 | 分数 |\n| --- | --- |\n| 张三 | 90 |",
        }
    ]
    (raw_dir / "demo.json").write_text(
        json.dumps(payload, ensure_ascii=False), encoding="utf-8"
    )

    ir = BaiduIRBuilder().normalize_from_workdir(raw_dir, document_name="demo.pdf")

    assert ir.blocks
    table = ir.blocks[0].tables[0]
    assert table.rows == [["姓名", "分数"], ["张三", "90"]]
    assert table.num_rows == 2
    assert table.num_cols == 2


def test_ir_builder_splits_block_and_inline_formulas(tmp_path: Path) -> None:
    raw_dir = tmp_path / "demo.baidu_raw"
    _write_bundle(
        raw_dir,
        payload={
            "pages": [
                _page(
                    [
                        {
                            "layout_id": "e1",
                            "type": "display_formula",
                            "text": "E = mc^2",
                        },
                        {"layout_id": "e2", "type": "inline_formula", "text": "x^2"},
                        {"layout_id": "e3", "type": "formula_number", "text": "(1)"},
                    ]
                )
            ]
        },
    )

    ir = BaiduIRBuilder().normalize_from_workdir(raw_dir, document_name="demo.pdf")

    assert ir.blocks
    block = ir.blocks[0]
    assert len(block.equations) == 2
    block_eq = [eq for eq in block.equations if eq.is_block]
    inline_eq = [eq for eq in block.equations if not eq.is_block]
    assert len(block_eq) == 1
    assert block_eq[0].latex == "$$ E = mc^2 $$"
    assert inline_eq[0].latex == "x^2"
    # The equation number is a label, not content.
    assert "(1)" not in block.content_template


def test_ir_builder_skips_image_without_local_bytes(tmp_path: Path) -> None:
    raw_dir = tmp_path / "demo.baidu_raw"
    _write_bundle(
        raw_dir,
        payload={"pages": [_page([{"layout_id": "im1", "type": "image"}])]},
    )
    payload = json.loads((raw_dir / "demo.json").read_text(encoding="utf-8"))
    payload["pages"][0]["images"] = [
        {"layout_id": "im1", "data_url": "https://example.test/im1.png"}
    ]
    (raw_dir / "demo.json").write_text(
        json.dumps(payload, ensure_ascii=False), encoding="utf-8"
    )

    ir = BaiduIRBuilder().normalize_from_workdir(raw_dir, document_name="demo.pdf")

    # No local file -> the drawing is dropped rather than pointing at an
    # empty asset path.
    assert not any(block.drawings for block in ir.blocks)


def test_ir_builder_keeps_image_with_local_bytes(tmp_path: Path) -> None:
    raw_dir = tmp_path / "demo.baidu_raw"
    _write_bundle(
        raw_dir,
        payload={"pages": [_page([{"layout_id": "im1", "type": "image"}])]},
    )
    payload = json.loads((raw_dir / "demo.json").read_text(encoding="utf-8"))
    payload["pages"][0]["images"] = [
        {"layout_id": "im1", "data_url": "https://example.test/im1.png"}
    ]
    (raw_dir / "demo.json").write_text(
        json.dumps(payload, ensure_ascii=False), encoding="utf-8"
    )
    images_dir = raw_dir / "images"
    images_dir.mkdir(parents=True, exist_ok=True)
    (images_dir / "im1.png").write_bytes(b"\x89PNG\r\n\x1a\n")

    ir = BaiduIRBuilder().normalize_from_workdir(raw_dir, document_name="demo.pdf")

    assert ir.blocks
    drawings = ir.blocks[0].drawings
    assert len(drawings) == 1
    assert drawings[0].asset_ref == "baidu://im1"
    assert len(ir.assets) == 1
    assert ir.assets[0].source is not None


def test_ir_builder_normalizes_positions_to_the_1000_grid(tmp_path: Path) -> None:
    raw_dir = tmp_path / "demo.baidu_raw"
    _write_bundle(
        raw_dir,
        payload={
            "pages": [
                _page(
                    [
                        {
                            "layout_id": "t",
                            "type": "text",
                            "text": "正文",
                            "position": [100, 200, 100, 50],
                        }
                    ],
                    page_num=3,
                    page_width=2000.0,
                    page_height=4000.0,
                )
            ]
        },
    )

    ir = BaiduIRBuilder().normalize_from_workdir(raw_dir, document_name="demo.pdf")

    positions = ir.blocks[0].positions
    assert positions
    position = positions[0]
    assert position.anchor == "3"
    # A box at x=100 of width 100 on a 2000px-wide page → 50..100 units of
    # the 1000-unit grid.
    assert position.range is not None
    assert position.range[0] == 50.0
    assert position.range[2] == 100.0
