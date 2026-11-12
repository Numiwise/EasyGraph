"""Baidu PaddleOCR-VL IR builder: parse-result JSON → :class:`IRDoc`.

Input contract: a ``*.baidu_raw/`` directory containing the two artifacts
the API produced for one document:

- ``<stem>.json`` — the structured result (``pages[]`` with ``layouts[]``,
  ``tables[]`` and ``images[]``),
- ``<stem>.md`` — the Markdown twin (used only for the cross-check, never
  for the IR itself),
- ``images/`` — the image bytes the client downloaded from the API's
  ``data_url`` fields.

Conversion rules:

- **Reading order is the API's.** The service already returns the layout
  elements in human reading order, so the builder walks them in order and
  never re-orders anything.
- **Headings** — ``doc_title`` is level 1; ``paragraph_title`` uses the
  level the API reports in ``sub_type`` (only populated when
  ``relevel_titles`` was requested).  Every heading starts a new block, so
  a section's content is attributed to that section.
- **Furniture is dropped** — ``header`` / ``footer`` / ``header_image`` /
  ``footer_image`` / ``number`` / ``seal`` are page furniture, not
  knowledge, and would otherwise be repeated on every page.
- **Tables** — the API's ``matrix`` (a 2-D grid of cell indices) plus its
  ``cells`` list is rendered into an HTML table with ``rowspan`` /
  ``colspan``, so merged cells survive.  A table whose ``markdown`` field
  is present but whose cell matrix is missing falls back to the pipe
  Markdown, parsed into a 2-D grid.
- **Formulas** — ``display_formula`` becomes a block equation, inline
  formula an inline equation; ``formula_number`` is the equation's label,
  not content, and is dropped.
- **Images** — the client downloads each ``data_url`` into
  ``images/<layout_id>.<ext>``; the builder references that local file.
  An image the client could not download is skipped (an empty path would
  render a broken drawing), and the reason is logged.
- **Coordinates** are normalized to a 1000-unit grid using the per-page
  ``meta.page_width`` / ``meta.page_height``, matching the MinerU
  convention so downstream consumers see one coordinate system.
"""

from __future__ import annotations

import json
import os
import re
from pathlib import Path
from typing import Any

from lightrag.parser._html_table import extract_html_table_info, extract_thead_html
from lightrag.parser._markdown import (
    render_heading_line,
    strip_heading_markdown_prefix,
)
from lightrag.parser.external._common import env_json
from lightrag.sidecar.ir import (
    AssetSpec,
    IRBlock,
    IRDoc,
    IRDrawing,
    IREquation,
    IRPosition,
    IRTable,
)
from lightrag.utils import logger

PREFACE_HEADING = "Preface/Uncategorized"

#: Layout types that are page furniture and carry no knowledge.
FURNITURE_TYPES: frozenset[str] = frozenset(
    {
        "header",
        "footer",
        "header_image",
        "footer_image",
        "number",
        "seal",
    }
)

#: Layout types rendered as a drawing rather than as text.
DRAWING_TYPES: frozenset[str] = frozenset({"image", "chart"})

#: Layout types rendered as body text.
BODY_TYPES: frozenset[str] = frozenset(
    {
        "text",
        "abstract",
        "footnote",
        "reference",
        "reference_content",
        "aside_text",
        "algorithm",
        "content",
        "vertical_text",
        "figure_title",
    }
)

#: Pipe-table delimiter row (``|---|---|``).
_PIPE_DELIMITER_RE = re.compile(r"^\s*\|?(?:\s*:?-{2,}:?\s*\|)+\s*$")

#: Coordinate grid the positions are normalized to.
COORD_MAX = 1000


class BaiduIRBuilder:
    """Stateless except for env-driven config. Reusable across calls."""

    def __init__(self) -> None:
        self.engine_version = os.getenv("BAIDU_ENGINE_VERSION", "").strip()
        self.bbox_attributes = self._load_bbox_attributes_env()

    @staticmethod
    def _load_bbox_attributes_env() -> dict[str, Any]:
        default = {"origin": "LEFTTOP", "max": COORD_MAX}
        parsed = env_json("BAIDU_BBOX_ATTRIBUTES", default)
        if not isinstance(parsed, dict):
            logger.warning(
                "[baidu_ir_builder] BAIDU_BBOX_ATTRIBUTES must decode to an object; "
                "falling back to %s",
                default,
            )
            return dict(default)
        return parsed

    # ------------------------------------------------------------------
    # Entry point
    # ------------------------------------------------------------------

    def normalize_from_workdir(
        self,
        raw_dir: Path,
        *,
        document_name: str,
    ) -> IRDoc:
        from lightrag.parser.external.baidu.manifest import select_main_json

        main_json = select_main_json(raw_dir, Path(document_name))
        try:
            doc = json.loads(main_json.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            raise ValueError(
                f"Baidu parse result malformed at {main_json}: {exc}"
            ) from exc
        if not isinstance(doc, dict):
            raise ValueError(f"Baidu parse result is not an object at {main_json}")
        return self._normalize(doc, raw_dir, document_name=document_name)

    # ------------------------------------------------------------------
    # Core traversal
    # ------------------------------------------------------------------

    def _normalize(
        self,
        doc: dict,
        raw_dir: Path,
        *,
        document_name: str,
    ) -> IRDoc:
        document_format = Path(document_name).suffix.lower().lstrip(".")
        pages = doc.get("pages") or []
        if not isinstance(pages, list):
            pages = []

        blocks: list[IRBlock] = []
        assets: list[AssetSpec] = []
        seen_asset_refs: dict[str, str] = {}
        doc_title = ""
        placeholder_counter = 0

        heading_stack: list[str] = []
        cb_lines: list[str] = []
        cb_tables: list[IRTable] = []
        cb_drawings: list[IRDrawing] = []
        cb_equations: list[IREquation] = []
        cb_positions: list[IRPosition] = []
        cb_heading = PREFACE_HEADING
        cb_level = 0
        cb_parents: list[str] = []

        def _next_key(prefix: str) -> str:
            nonlocal placeholder_counter
            placeholder_counter += 1
            return f"{prefix}{placeholder_counter}"

        def _flush_block() -> None:
            nonlocal cb_lines, cb_tables, cb_drawings, cb_equations, cb_positions
            has_payload = bool(cb_lines or cb_tables or cb_drawings or cb_equations)
            if not has_payload:
                return
            content = "\n".join(line for line in cb_lines if line)
            if not content.strip() and not (cb_tables or cb_drawings or cb_equations):
                cb_lines = []
                cb_positions = []
                return
            blocks.append(
                IRBlock(
                    content_template=content,
                    heading=cb_heading,
                    level=cb_level,
                    parent_headings=list(cb_parents),
                    positions=list(cb_positions),
                    tables=list(cb_tables),
                    drawings=list(cb_drawings),
                    equations=list(cb_equations),
                )
            )
            cb_lines = []
            cb_tables = []
            cb_drawings = []
            cb_equations = []
            cb_positions = []

        def _open_block(
            heading: str, level: int, parents: list[str], raw_heading: str | None = None
        ) -> None:
            nonlocal cb_heading, cb_level, cb_parents
            cb_heading = heading
            cb_level = level
            cb_parents = parents
            cb_lines.append(render_heading_line(level, raw_heading or heading))

        def _record_position(
            layout: dict, page_num: int | None, meta: dict
        ) -> None:
            position = layout.get("position")
            if not isinstance(position, (list, tuple)) or len(position) < 4:
                return
            try:
                x, y, w, h = (float(v) for v in position[:4])
            except (TypeError, ValueError):
                return
            page_w = _page_dim(meta, "page_width")
            page_h = _page_dim(meta, "page_height")
            if page_w > 0:
                x = x * COORD_MAX / page_w
                w = w * COORD_MAX / page_w
            if page_h > 0:
                y = y * COORD_MAX / page_h
                h = h * COORD_MAX / page_h
            cb_positions.append(
                IRPosition(
                    type="bbox",
                    anchor=str(page_num) if page_num is not None else None,
                    range=[round(x, 2), round(y, 2), round(x + w, 2), round(y + h, 2)],
                )
            )

        for page in pages:
            if not isinstance(page, dict):
                continue
            page_num = page.get("page_num")
            if not isinstance(page_num, int):
                page_num = None
            meta = page.get("meta") if isinstance(page.get("meta"), dict) else {}
            layouts = page.get("layouts") or []
            if not isinstance(layouts, list):
                continue

            tables_by_layout = _index_by_layout_id(page.get("tables"))
            images_by_layout = _index_by_layout_id(page.get("images"))

            for layout in layouts:
                if not isinstance(layout, dict):
                    continue
                layout_type = str(layout.get("type") or "").strip().lower()
                if layout_type in FURNITURE_TYPES:
                    continue
                text = str(layout.get("text") or "").strip()

                heading_level = _heading_level(layout_type, layout)
                if heading_level > 0 and text:
                    clean_heading = strip_heading_markdown_prefix(text)
                    heading_stack = heading_stack[: max(heading_level - 1, 0)]
                    parents = [h for h in heading_stack if h]
                    heading_stack.append(clean_heading)
                    _flush_block()
                    _open_block(clean_heading, heading_level, parents, text)
                    _record_position(layout, page_num, meta)
                    if not doc_title and heading_level == 1:
                        doc_title = clean_heading
                    continue

                if layout_type == "table":
                    table = _build_ir_table(
                        layout,
                        tables_by_layout.get(str(layout.get("layout_id") or "")),
                    )
                    if table is not None:
                        placeholder = _next_key("tb")
                        table.placeholder_key = placeholder
                        cb_tables.append(table)
                        cb_lines.append(f"{{{{TBL:{placeholder}}}}}")
                        _record_position(layout, page_num, meta)
                    continue

                if layout_type in DRAWING_TYPES:
                    drawing = _build_ir_drawing(
                        layout,
                        images_by_layout.get(str(layout.get("layout_id") or "")),
                        raw_dir=raw_dir,
                        seen_asset_refs=seen_asset_refs,
                        assets=assets,
                    )
                    if drawing is not None:
                        placeholder = _next_key("im")
                        drawing.placeholder_key = placeholder
                        cb_drawings.append(drawing)
                        cb_lines.append(f"{{{{IMG:{placeholder}}}}}")
                        _record_position(layout, page_num, meta)
                    continue

                if layout_type == "display_formula":
                    latex = _formula_text(layout)
                    if latex:
                        placeholder = _next_key("eq")
                        cb_equations.append(
                            IREquation(
                                placeholder_key=placeholder,
                                latex=f"$$ {latex} $$",
                                is_block=True,
                                self_ref=str(layout.get("layout_id") or ""),
                            )
                        )
                        cb_lines.append(f"{{{{EQ:{placeholder}}}}}")
                        _record_position(layout, page_num, meta)
                    continue

                if layout_type == "inline_formula":
                    latex = _formula_text(layout)
                    if latex:
                        placeholder = _next_key("eq")
                        cb_equations.append(
                            IREquation(
                                placeholder_key=placeholder,
                                latex=latex,
                                is_block=False,
                                self_ref=str(layout.get("layout_id") or ""),
                            )
                        )
                        cb_lines.append(f"{{{{EQI:{placeholder}}}}}")
                        _record_position(layout, page_num, meta)
                    continue

                if layout_type == "formula_number":
                    # The equation's label, not content.
                    continue

                if layout_type in BODY_TYPES and text:
                    cb_lines.append(text)
                    _record_position(layout, page_num, meta)
                    continue

                if text:
                    logger.warning(
                        "[baidu_ir_builder] unknown layout type %r; treating as body",
                        layout_type,
                    )
                    cb_lines.append(text)
                    _record_position(layout, page_num, meta)

        _flush_block()

        if not doc_title:
            doc_title = Path(document_name).stem or document_name

        split_option: dict[str, Any] = {}
        if self.engine_version:
            split_option["engine_version"] = self.engine_version

        return IRDoc(
            document_name=document_name,
            document_format=document_format,
            doc_title=doc_title,
            split_option=split_option,
            blocks=blocks,
            assets=assets,
            bbox_attributes=dict(self.bbox_attributes),
        )


# ---------------------------------------------------------------------------
# Module-level helpers
# ---------------------------------------------------------------------------


def _index_by_layout_id(items: Any) -> dict[str, dict]:
    """Map ``layout_id`` → the table / image object it refers to."""
    out: dict[str, dict] = {}
    if not isinstance(items, list):
        return out
    for item in items:
        if not isinstance(item, dict):
            continue
        key = str(item.get("layout_id") or "")
        if key:
            out[key] = item
    return out


def _page_dim(meta: dict, key: str) -> float:
    raw = meta.get(key)
    try:
        value = float(raw)
    except (TypeError, ValueError):
        return 0.0
    return value if value > 0 else 0.0


def _heading_level(layout_type: str, layout: dict) -> int:
    """Map a layout type to an IR heading level (0 = not a heading)."""
    if layout_type == "doc_title":
        return 1
    if layout_type == "paragraph_title":
        # ``relevel_titles`` puts the level into ``sub_type``.  The vendor
        # reports it as a plain number ("1".."6"); a non-numeric value
        # falls back to level 2 rather than flattening the heading away.
        raw = str(layout.get("sub_type") or "").strip()
        match = re.search(r"\d+", raw)
        if match:
            level = int(match.group(0))
            if 1 <= level <= 6:
                return level
        return 2
    return 0


def _formula_text(layout: dict) -> str:
    """The LaTeX of a formula layout element."""
    text = str(layout.get("text") or "").strip()
    if not text:
        return ""
    if text.startswith("$$") and text.endswith("$$"):
        return text[2:-2].strip()
    return text


def _cell_text(cell: Any) -> str:
    """The visible text of one table cell."""
    if isinstance(cell, str):
        return cell.strip()
    if not isinstance(cell, dict):
        return ""
    for key in ("text", "content", "markdown"):
        value = cell.get(key)
        if isinstance(value, str) and value.strip():
            return value.strip()
    return ""


def _build_ir_table(
    layout: dict,
    table_data: dict | None,
) -> IRTable | None:
    """Build an :class:`IRTable` from the API's table object.

    Prefers the ``matrix`` + ``cells`` representation because it carries
    merged-cell information (``rowspan`` / ``colspan``); falls back to the
    ``markdown`` rendering when the matrix is absent.
    """
    table_data = table_data or {}
    markdown = str(table_data.get("markdown") or "").strip()
    cells = table_data.get("cells")
    matrix = table_data.get("matrix")

    html: str | None = None
    rows: list[list[str]] | None = None

    if isinstance(matrix, list) and isinstance(cells, list) and matrix:
        html = _matrix_to_html(matrix, cells)
    if html is None and markdown:
        rows = _parse_pipe_table(markdown)

    if html is None and not rows:
        logger.info(
            "[baidu_ir_builder] dropping table with neither matrix nor markdown "
            "(layout_id=%s)",
            layout.get("layout_id"),
        )
        return None

    num_rows = 0
    num_cols = 0
    if html is not None:
        info = extract_html_table_info(html)
        num_rows, num_cols = info.num_rows, info.num_cols
    elif rows:
        num_rows = len(rows)
        num_cols = max((len(r) for r in rows), default=0)

    table_header: list[list[str]] | str | None = None
    if html is not None:
        table_header = extract_thead_html(html)
    elif rows and _markdown_has_header(markdown):
        table_header = [list(rows[0])]

    return IRTable(
        placeholder_key="",
        rows=rows,
        html=html,
        num_rows=num_rows,
        num_cols=num_cols,
        caption="",
        footnotes=[],
        table_header=table_header,
        self_ref=str(layout.get("layout_id") or ""),
    )


def _matrix_to_html(matrix: list, cells: list) -> str | None:
    """Render the API's cell matrix as an HTML table.

    ``matrix`` is a 2-D grid of indices into ``cells``; the same index
    appearing in several grid positions means the cell spans them.  The
    spans are recovered as ``colspan`` (consecutive repeats in one row)
    and ``rowspan`` (the index reappearing in later rows).
    """
    grid: list[list[int]] = []
    for row in matrix:
        if not isinstance(row, (list, tuple)):
            continue
        parsed: list[int] = []
        for value in row:
            try:
                parsed.append(int(value))
            except (TypeError, ValueError):
                parsed.append(-1)
        grid.append(parsed)
    if not grid:
        return None

    # Where each index first appears (its anchor cell) and on which rows.
    anchors: dict[int, tuple[int, int]] = {}
    rows_per_index: dict[int, set[int]] = {}
    for r, row in enumerate(grid):
        for c, index in enumerate(row):
            if index < 0:
                continue
            anchors.setdefault(index, (r, c))
            rows_per_index.setdefault(index, set()).add(r)

    # Cells already covered by a rowspan continuation are skipped.
    covered: set[tuple[int, int]] = set()
    for index, rows in rows_per_index.items():
        anchor_row, _ = anchors[index]
        for r in sorted(rows):
            if r == anchor_row:
                continue
            for c, value in enumerate(grid[r]):
                if value == index:
                    covered.add((r, c))

    parts: list[str] = ["<table>"]
    for r, row in enumerate(grid):
        parts.append("<tr>")
        c = 0
        while c < len(row):
            index = row[c]
            if (r, c) in covered:
                c += 1
                continue
            if index < 0:
                c += 1
                continue
            # colspan: consecutive repeats of the same index in this row.
            colspan = 1
            while c + colspan < len(row) and row[c + colspan] == index:
                colspan += 1
            # rowspan: the index also appears in later rows.  The span runs
            # from this row down to the last row that repeats the index —
            # the service repeats the index in every row the cell covers.
            spanned = sorted(other for other in rows_per_index.get(index, ()) if other >= r)
            rowspan = (spanned[-1] - r + 1) if spanned else 1
            attrs = ""
            if colspan > 1:
                attrs += f' colspan="{colspan}"'
            if rowspan > 1:
                attrs += f' rowspan="{rowspan}"'
            text = _cell_text(cells[index]) if index < len(cells) else ""
            parts.append(f"<td{attrs}>{_escape_cell(text)}</td>")
            c += colspan
        parts.append("</tr>")
    parts.append("</table>")
    return "".join(parts)


def _escape_cell(text: str) -> str:
    return (
        text.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
    )


def _parse_pipe_table(markdown: str) -> list[list[str]]:
    """Parse a Markdown pipe table into a 2-D grid."""
    rows: list[list[str]] = []
    for line in markdown.splitlines():
        stripped = line.strip()
        if not stripped.startswith("|"):
            continue
        if _PIPE_DELIMITER_RE.match(stripped):
            continue
        cells = [c.strip() for c in stripped.strip("|").split("|")]
        rows.append(cells)
    return rows


def _markdown_has_header(markdown: str) -> bool:
    """True when the pipe table declares a header row."""
    lines = [line.strip() for line in markdown.splitlines() if line.strip()]
    if len(lines) < 2:
        return False
    return bool(_PIPE_DELIMITER_RE.match(lines[1]))


def _build_ir_drawing(
    layout: dict,
    image_data: dict | None,
    *,
    raw_dir: Path,
    seen_asset_refs: dict[str, str],
    assets: list[AssetSpec],
) -> IRDrawing | None:
    """Build an :class:`IRDrawing` for an image / chart layout element."""
    image_data = image_data or {}
    layout_id = str(layout.get("layout_id") or "")
    data_url = str(image_data.get("data_url") or "").strip()
    if not data_url:
        logger.info(
            "[baidu_ir_builder] dropping image %s without a data_url",
            layout_id or "<unknown>",
        )
        return None

    local = _find_local_image(raw_dir, layout_id)
    if local is None:
        logger.warning(
            "[baidu_ir_builder] dropping image %s: no local file downloaded "
            "for it (an empty asset path would render a broken drawing)",
            layout_id or "<unknown>",
        )
        return None

    asset_ref = f"baidu://{layout_id}"
    if asset_ref not in seen_asset_refs:
        seen_asset_refs[asset_ref] = local.name
        assets.append(
            AssetSpec(
                ref=asset_ref,
                suggested_name=local.name,
                source=local,
            )
        )

    extras: dict[str, Any] = {}
    description = image_data.get("image_description")
    if description:
        extras["image_description"] = description
    caption = str(layout.get("text") or "").strip()
    if caption:
        extras["caption_text"] = caption

    return IRDrawing(
        placeholder_key="",
        asset_ref=asset_ref,
        fmt=local.suffix.lstrip(".").lower(),
        caption=caption,
        footnotes=[],
        src=data_url,
        self_ref=layout_id,
        extras=extras,
    )


def _find_local_image(raw_dir: Path, layout_id: str) -> Path | None:
    """Locate the downloaded image file for ``layout_id``."""
    if not layout_id:
        return None
    images_dir = raw_dir / "images"
    if not images_dir.is_dir():
        return None
    for candidate in sorted(images_dir.glob(f"{layout_id}.*")):
        if candidate.is_file():
            return candidate
    return None


__all__ = ["BaiduIRBuilder"]
