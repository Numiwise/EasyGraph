"""DOCX 的**源侧事实**统计（保真闸门的独立一侧）。

闸门要能发现「转换丢了内容」，源侧数字就必须来自**源文件本身**，而不是
转换器自己的统计 —— 后者与产物侧同源，差分恒等，永远测不出丢失。

本模块直接读 OOXML 包，统计：

- ``source_chars``：所有 ``w:t`` 文本节点的原文长度之和（不含标记）；
- ``source_table_cells``：每个 ``w:tbl`` 的 ``w:tr`` × 物理 ``w:tc`` 数；
- ``source_formulas``：``m:oMath`` / ``m:oMathPara`` 元素数；
- ``source_headings``：带大纲级别（``w:outlineLvl`` / 标题样式）的段落数。

这些数字与产物侧（IR 的表格 / 公式 / 标题计数）单位一致，因此可比。
"""

from __future__ import annotations

import zipfile
from pathlib import Path
from typing import Any

from lightrag.utils import logger

#: OOXML namespaces used by the probe.
_W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
_M_NS = "http://schemas.openxmlformats.org/officeDocument/2006/math"

#: Cap the decompressed document.xml size the probe will read.  A DOCX whose
#: document part is bigger than this is pathological; the probe skips it
#: rather than burning memory on it.
_MAX_DOCUMENT_XML_BYTES = 64 * 1024 * 1024


def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def collect_docx_source_facts(path: str | Path) -> dict[str, Any]:
    """Measure the source-side facts of a DOCX package.

    Returns a dict with the ``source_*`` keys plus a ``comparable`` map.
    On any failure the facts are simply absent (``None``) — an unreadable
    probe must not fail the parse; the gate then simply has nothing to
    compare.
    """
    facts: dict[str, Any] = {
        "source_chars": None,
        "source_tables": None,
        "source_table_cells": None,
        "source_formulas": None,
        "source_headings": None,
        "comparable": {
            "table_cells": True,
            "formulas": True,
            "headings": True,
        },
    }
    try:
        with zipfile.ZipFile(Path(path)) as archive:
            try:
                info = archive.getinfo("word/document.xml")
            except KeyError:
                return facts
            if info.file_size > _MAX_DOCUMENT_XML_BYTES:
                logger.warning(
                    "[docx_source_facts] document.xml is %d bytes; skipping the "
                    "source-facts probe",
                    info.file_size,
                )
                return facts
            xml = archive.read("word/document.xml")
    except (OSError, zipfile.BadZipFile) as exc:
        logger.warning("[docx_source_facts] cannot read %s: %s", path, exc)
        return facts

    try:
        from lxml import etree
    except ImportError:  # pragma: no cover - lxml is a hard dependency
        return facts

    try:
        root = etree.fromstring(xml)
    except etree.XMLSyntaxError as exc:
        logger.warning("[docx_source_facts] malformed document.xml: %s", exc)
        return facts

    source_chars = 0
    source_table_cells = 0
    source_tables = 0
    source_formulas = 0
    source_headings = 0

    for element in root.iter():
        tag = _local(element.tag)
        if tag == "t":
            source_chars += len(element.text or "")
        elif tag == "tbl":
            source_tables += 1
            rows = element.findall(f"{{{_W_NS}}}tr")
            for row in rows:
                # Physical cells: a gridSpan-merged cell is ONE ``w:tc``.
                source_table_cells += len(row.findall(f"{{{_W_NS}}}tc"))
        elif tag in ("oMath", "oMathPara"):
            source_formulas += 1
        elif tag == "p":
            if _paragraph_is_heading(element):
                source_headings += 1

    facts["source_chars"] = source_chars
    facts["source_tables"] = source_tables
    facts["source_table_cells"] = source_table_cells
    facts["source_formulas"] = source_formulas
    facts["source_headings"] = source_headings
    return facts


def _paragraph_is_heading(paragraph: Any) -> bool:
    """True when the paragraph declares an outline level (0-8).

    A paragraph whose ``w:pPr`` carries ``w:outlineLvl`` with a value below
    9 is a heading in Word's own model — the same model the native parser
    uses to split blocks, so the source-side count matches the product's
    heading count.
    """
    pPr = paragraph.find(f"{{{_W_NS}}}pPr")
    if pPr is None:
        return False
    outline = pPr.find(f"{{{_W_NS}}}outlineLvl")
    if outline is None:
        return False
    raw = outline.get(f"{{{_W_NS}}}val")
    try:
        level = int(raw)
    except (TypeError, ValueError):
        return False
    return 0 <= level <= 8


__all__ = ["collect_docx_source_facts"]
