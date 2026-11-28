"""Magic-byte / content sniffing for the upload admission gate.

The gate's first (cheapest) layer: what the file *is*, as opposed to what
its name claims.  Two properties matter:

1. **A declared suffix that lies.** A ``.pdf`` that is actually a ZIP, or a
   ``.docx`` that is actually a legacy ``.doc`` OLE container, must not be
   admitted — the converter would either fail cryptically or, worse,
   silently mis-parse it.
2. **A file whose real type is fine but whose suffix is unknown.** The
   suffix drives routing (which engine handles it), so a mismatch has to be
   reported rather than silently re-typed.

Everything here is pure byte inspection: no parsing, no models, no I/O
beyond reading the head of the file.  Cost is microseconds.
"""

from __future__ import annotations

from dataclasses import dataclass

# ---------------------------------------------------------------------------
# Signatures
# ---------------------------------------------------------------------------

#: ``(offset, signature, canonical suffix)`` — the canonical suffix is what
#: the content actually is, used to detect a lying extension.
_SIGNATURES: tuple[tuple[int, bytes, str], ...] = (
    (0, b"%PDF-", "pdf"),
    (0, b"\x89PNG\r\n\x1a\n", "png"),
    (0, b"\xff\xd8\xff", "jpg"),
    (0, b"GIF87a", "gif"),
    (0, b"GIF89a", "gif"),
    (0, b"BM", "bmp"),
    (0, b"\x00\x00\x01\x00", "ico"),
    (0, b"{\\rtf", "rtf"),
    (0, b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1", "doc"),  # OLE2 (legacy .doc/.xls)
    (0, b"\xef\xbb\xbf", "txt"),  # UTF-8 BOM
    (0, b"\xff\xfe", "txt"),  # UTF-16 LE BOM
    (0, b"\xfe\xff", "txt"),  # UTF-16 BE BOM
)

#: OOXML content types.  A ``.docx`` / ``.xlsx`` / ``.pptx`` that is NOT a
#: zip (e.g. an HTML page saved with a Word extension) still declares its
#: real type in the ``[Content_Types].xml`` member — which is what this
#: marker detects.
_OOXML_TYPE_MARKERS: tuple[tuple[str, str], ...] = (
    ("wordprocessingml", "docx"),
    ("spreadsheetml", "xlsx"),
    ("presentationml", "pptx"),
)

#: ZIP-based formats distinguished by their first member name.  The members
#: are read from the ZIP central directory, which is metadata only — nothing
#: is decompressed.
_ZIP_MEMBER_SUFFIX: dict[str, str] = {
    "word/document.xml": "docx",
    "xl/workbook.xml": "xlsx",
    "ppt/presentation.xml": "pptx",
}

#: Suffixes that are plain text and therefore have no reliable magic bytes.
#: Their presence is checked by UTF-8 decodability instead.
TEXTUAL_SUFFIXES: frozenset[str] = frozenset(
    {
        "txt",
        "md",
        "mdx",
        "csv",
        "json",
        "xml",
        "yaml",
        "yml",
        "log",
        "conf",
        "ini",
        "properties",
        "sql",
        "bat",
        "sh",
        "c",
        "h",
        "cpp",
        "hpp",
        "py",
        "java",
        "js",
        "ts",
        "swift",
        "go",
        "rb",
        "php",
        "css",
        "scss",
        "less",
        "tex",
        "epub",
    }
)

#: Suffixes whose container is a ZIP but whose *content* type cannot be
#: told apart from the ZIP magic alone (a bare ``.zip`` is not a document).
ZIP_LIKE_SUFFIXES: frozenset[str] = frozenset({"docx", "xlsx", "pptx", "odt"})

#: Detected types that are genuinely binary — a textual suffix carrying one
#: of these is a real mismatch.  ``txt`` is NOT in this set: a UTF-8/UTF-16
#: BOM makes a text file detect as ``txt``, which is not a mismatch at all.
BINARY_DETECTED_SUFFIXES: frozenset[str] = frozenset(
    {"pdf", "png", "jpg", "gif", "bmp", "ico", "doc", "rtf", "zip"}
)


@dataclass(frozen=True)
class SniffResult:
    """Outcome of the byte-level sniff.

    ``detected_suffix`` is ``None`` when the bytes match no known
    signature (and the suffix is textual, so decodability decides
    instead).  ``zip_members`` holds the first few central-directory member
    names — enough to tell a ``.docx`` from a ``.xlsx``.
    """

    detected_suffix: str | None
    is_zip: bool
    zip_members: tuple[str, ...] = ()
    # Raw head bytes, kept for the error message ("looked like X").
    head: bytes = b""


def _looks_like_zip(head: bytes) -> bool:
    """True iff the bytes start with a local-file-header or empty-archive sig.

    ``PK\\x03\\x04`` is a non-empty archive; ``PK\\x05\\x06`` is the
    end-of-central-directory record of an empty one.
    """
    return head[:4] in (b"PK\x03\x04", b"PK\x05\x06", b"PK\x07\x08")


def _read_zip_members(head: bytes) -> tuple[str, ...]:
    """Best-effort read of the first central-directory member names.

    Only the ZIP *central directory* is consulted — member names live in
    the file's tail, so this needs the whole file, not just the head.
    The reader therefore tolerates a truncated file and returns whatever
    it could read.

    Returns an empty tuple when the central directory is unreadable; the
    caller then treats the archive as an unrecognised container.
    """
    try:
        import zipfile
        from io import BytesIO

        with zipfile.ZipFile(BytesIO(head)) as zf:
            return tuple(zf.namelist()[:20])
    except Exception:
        return ()


def _detect_ooxml_from_content_types(head: bytes) -> str | None:
    """Detect an OOXML type from a ``[Content_Types].xml`` declaration.

    Covers the case of an OOXML file that is NOT a zip — e.g. an HTML
    page saved with a ``.docx`` extension still declares its real type
    in the content-types part.
    """
    try:
        text = head.decode("utf-8", errors="ignore").lower()
    except Exception:
        return None
    for marker, suffix in _OOXML_TYPE_MARKERS:
        if marker in text:
            return suffix
    return None


def sniff_bytes(data: bytes, *, max_bytes: int = 1 << 20) -> SniffResult:
    """Sniff the leading bytes of ``data``.

    ``data`` may be the whole file or just its head; ZIP member detection
    needs the whole file, so callers that want that should pass it.
    """
    head = data[:max_bytes]
    if _looks_like_zip(head):
        members = _read_zip_members(data)
        detected = None
        for member in members:
            normalized = member.replace("\\", "/")
            for marker, suffix in _ZIP_MEMBER_SUFFIX.items():
                if normalized.startswith(marker) or f"/{marker}" in normalized:
                    detected = suffix
                    break
            if detected:
                break
        if detected is None:
            # A ZIP with no recognizable document member: keep the ZIP
            # marker so the caller can report "archive, not a document".
            detected = "zip"
        return SniffResult(
            detected_suffix=detected, is_zip=True, zip_members=members, head=head
        )

    for offset, signature, suffix in _SIGNATURES:
        if head[offset : offset + len(signature)] == signature:
            return SniffResult(
                detected_suffix=suffix, is_zip=False, head=head
            )

    # No fixed signature matched.  An OOXML file may still declare its
    # type in a content-types part, and an HTML document may declare it
    # in a doctype/meta — both are detected here so a renamed file does
    # not slip past the suffix check.
    ooxml = _detect_ooxml_from_content_types(head)
    if ooxml:
        return SniffResult(detected_suffix=ooxml, is_zip=False, head=head)

    lowered = head[:2048].lower()
    if b"<html" in lowered or b"<!doctype html" in lowered:
        return SniffResult(detected_suffix="html", is_zip=False, head=head)

    return SniffResult(detected_suffix=None, is_zip=False, head=head)


#: Human-readable names for the error message.
_SUFFIX_LABELS: dict[str, str] = {
    "pdf": "PDF",
    "docx": "Word (.docx)",
    "doc": "Word 97-2003 (.doc)",
    "xlsx": "Excel (.xlsx)",
    "pptx": "PowerPoint (.pptx)",
    "txt": "纯文本",
    "md": "Markdown",
    "zip": "压缩包",
    "png": "PNG 图片",
    "jpg": "JPEG 图片",
    "gif": "GIF 图片",
    "bmp": "BMP 图片",
    "ico": "图标",
    "rtf": "RTF",
    "html": "网页",
    "htm": "网页",
}


def suffix_label(suffix: str) -> str:
    """Human-readable label for a suffix (used in rejection messages)."""
    key = suffix.lower().lstrip(".")
    return _SUFFIX_LABELS.get(key, f".{key} 文件")


__all__ = [
    "SniffResult",
    "TEXTUAL_SUFFIXES",
    "ZIP_LIKE_SUFFIXES",
    "sniff_bytes",
    "suffix_label",
]
