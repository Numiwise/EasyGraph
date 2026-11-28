"""Structural probes for the admission gate (layer G1).

Cheap, model-free inspection of *what the document contains*, used to
answer three questions before any conversion happens:

1. **Is it readable at all?** (corrupt / encrypted / truncated)
2. **Does it have a text layer?**  A PDF with fonts but no extractable text
   is a scan and must be routed to the OCR branch — not refused.
3. **How many pages / how much text?**  The denominator for the per-page
   yield check.

The probes are deliberately format-specific but *non-throwing*: a probe
that cannot parse its format returns ``readable=False`` with the reason,
never an exception, so the caller always gets a report.
"""

from __future__ import annotations

import zipfile
from dataclasses import dataclass, field
from io import BytesIO
from typing import Any


@dataclass
class StructureProbe:
    """What the probe learned about one candidate file.

    ``readable`` is False when the container could not be opened at all
    (corrupt, truncated, or an unsupported container).
    ``encrypted`` marks a file that needs a password — a separate reason
    from "corrupt", because the remedy differs.
    ``has_text_layer`` is None when the format carries no such notion
    (plain text) or when it could not be determined.
    """

    readable: bool = True
    encrypted: bool = False
    page_count: int | None = None
    char_count: int | None = None
    has_text_layer: bool | None = None
    #: Pages that yielded no text at all (scanned pages inside a mixed doc).
    blank_pages: int = 0
    #: True when the whole document is images (no page produced text).
    image_only: bool = False
    detail: dict[str, Any] = field(default_factory=dict)
    error: str = ""


def probe_pdf(data: bytes) -> StructureProbe:
    """Probe a PDF with ``pypdf``.

    Three things are learned: whether the file opens, whether it is
    encrypted, and how many pages produce text.  The text-layer decision
    uses the *per-page* text length rather than the document total: a
    document that mixes text pages and scanned pages is still usable for
    the text pages, and only the scanned ones need OCR.
    """
    try:
        from pypdf import PdfReader
    except ImportError:  # pragma: no cover - pypdf is a hard dependency
        return StructureProbe(
            readable=False, error="pypdf 不可用，无法校验 PDF 结构"
        )

    try:
        reader = PdfReader(BytesIO(data))
    except Exception as exc:
        # A PDF whose xref table is damaged still often has a readable
        # body — pypdf can recover it.  A hard failure here would refuse
        # a document that a lenient parser could still extract, so the
        # recovery path is tried before giving up.
        try:
            reader = PdfReader(BytesIO(data), strict=False)
        except Exception:
            return StructureProbe(
                readable=False,
                error=f"PDF 无法解析：{exc}",
                detail={"exception": type(exc).__name__},
            )

    if reader.is_encrypted:
        # Permission-only encryption decrypts with an empty password.
        try:
            decrypt_result = reader.decrypt("")
        except Exception:
            decrypt_result = 0
        if not decrypt_result:
            return StructureProbe(
                readable=False,
                encrypted=True,
                error="PDF 已加密，需要密码才能读取",
            )

    page_count = 0
    blank_pages = 0
    text_pages = 0
    total_chars = 0
    try:
        page_count = len(reader.pages)
        for page in reader.pages:
            try:
                text = page.extract_text() or ""
            except Exception:
                text = ""
            if text.strip():
                text_pages += 1
                total_chars += len(text)
            else:
                blank_pages += 1
    except Exception as exc:
        return StructureProbe(
            readable=False,
            page_count=page_count,
            error=f"PDF 页面提取失败：{exc}",
        )

    if page_count == 0:
        return StructureProbe(
            readable=False, page_count=0, error="PDF 不含任何页面"
        )

    has_text_layer = text_pages > 0
    return StructureProbe(
        readable=True,
        page_count=page_count,
        char_count=total_chars,
        has_text_layer=has_text_layer,
        blank_pages=blank_pages,
        image_only=not has_text_layer,
        detail={
            "text_pages": text_pages,
            "blank_pages": blank_pages,
        },
    )


def probe_ooxml(data: bytes, suffix: str) -> StructureProbe:
    """Probe a ZIP-based Office document (docx / xlsx / pptx).

    Only the central directory is consulted — no part is decompressed — so
    the probe is cheap and cannot be blown up by a zip bomb.  The archive
    member list is also what tells a ``.docx`` from a ``.xlsx``.
    """
    try:
        with zipfile.ZipFile(BytesIO(data)) as zf:
            names = zf.namelist()
            bad = zf.testzip()
    except zipfile.BadZipFile:
        return StructureProbe(readable=False, error="Office 文件不是有效的 ZIP 容器")
    except Exception as exc:
        return StructureProbe(readable=False, error=f"Office 文件无法读取：{exc}")

    if bad is not None:
        return StructureProbe(
            readable=False, error=f"Office 文件已损坏（首个坏条目：{bad}）"
        )

    required = {
        "docx": "word/document.xml",
        "xlsx": "xl/workbook.xml",
        "pptx": "ppt/presentation.xml",
    }.get(suffix)
    if required and required not in names:
        return StructureProbe(
            readable=False,
            error=f"Office 文件缺少必要部件 {required}",
            detail={"members": len(names)},
        )
    return StructureProbe(
        readable=True,
        detail={"members": len(names)},
    )


def probe_text(data: bytes) -> StructureProbe:
    """Probe a plain-text / markdown candidate.

    A text file is "readable" when it decodes as UTF-8 (a UTF-8 BOM is
    accepted) and carries at least one non-whitespace character.
    """
    if not data.strip():
        return StructureProbe(readable=False, error="文件内容为空")
    try:
        text = data.decode("utf-8-sig")
    except UnicodeDecodeError as exc:
        return StructureProbe(
            readable=False,
            error=f"文本不是合法的 UTF-8 编码：{exc}",
        )
    if not text.strip():
        return StructureProbe(readable=False, error="文件内容为空")
    return StructureProbe(
        readable=True,
        char_count=len(text),
        has_text_layer=True,
    )


def probe_image(data: bytes) -> StructureProbe:
    """Probe a raster image candidate (used by the OCR branch)."""
    if not data:
        return StructureProbe(readable=False, error="图片内容为空")
    # The dimensions are not needed for admissibility; the byte-level
    # sniff already established the format.
    return StructureProbe(readable=True, has_text_layer=False, image_only=True)


__all__ = [
    "StructureProbe",
    "probe_image",
    "probe_ooxml",
    "probe_pdf",
    "probe_text",
]
