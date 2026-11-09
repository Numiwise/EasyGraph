"""The upload admission gate.

Composes the byte-level sniff (:mod:`lightrag.parser.validate.sniff`) and
the structural probe (:mod:`lightrag.parser.validate.structure`) into one
verdict per candidate file.  The gate is **judge-only**: it never repairs
a file and never converts one.  It answers one question — *may this file
enter the ingestion pipeline?* — and reports the evidence.

The ordering is cheap-to-expensive, and each layer short-circuits the
ones below it:

- **G0 byte level** — magic vs. declared suffix, emptiness, size.
- **G1 structure** — can the container be opened?  Is it encrypted?
  Does it have a text layer?  How many pages?

A document that fails G0 or G1 is never probed further.

Scanned documents are **not** failures: they are flagged ``needs_ocr`` so
the caller can route them to the OCR branch.  The gate refuses only what
genuinely cannot be turned into knowledge.
"""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

from lightrag.parser.validate.report import (
    AdmissibilityReport,
    Reason,
    Verdict,
)
from lightrag.parser.validate.sniff import (
    TEXTUAL_SUFFIXES,
    ZIP_LIKE_SUFFIXES,
    SniffResult,
    sniff_bytes,
    suffix_label,
)
from lightrag.parser.validate.structure import (
    StructureProbe,
    probe_image,
    probe_ooxml,
    probe_pdf,
    probe_text,
)

#: Suffixes the gate accepts.  Mirrors the engines' declared capabilities
#: but is deliberately a *separate* list: the gate answers "can this be
#: read at all", the registry answers "which engine will handle it".
ADMISSIBLE_SUFFIXES: frozenset[str] = frozenset(
    {
        "pdf",
        "docx",
        "pptx",
        "xlsx",
        "md",
        "txt",
        "html",
        "htm",
        "csv",
        "rtf",
        "epub",
    }
)

#: Suffixes that are routed to the OCR branch when they carry no text.
IMAGE_SUFFIXES: frozenset[str] = frozenset(
    {"png", "jpg", "jpeg", "bmp", "tif", "tiff", "webp", "gif"}
)


@dataclass(frozen=True)
class GateLimits:
    """Operator-tunable limits for the gate.

    ``max_bytes`` mirrors the upload-size ceiling; it is applied by the
    API layer already, but the gate repeats it so a direct caller cannot
    bypass it.
    """

    max_bytes: int = 100 * 1024 * 1024
    #: Minimum characters per page before the extraction is judged
    #: "too thin" (the low-yield signal).
    min_chars_per_page: int = 200


def _limits_from_env() -> GateLimits:
    """Read the gate limits from the environment.

    ``DOC_GATE_MAX_BYTES`` and ``DOC_GATE_MIN_CHARS_PER_PAGE`` are read
    live so an operator can tighten the gate without a code change.
    """
    max_bytes = GateLimits.max_bytes
    raw = os.getenv("DOC_GATE_MAX_BYTES", "").strip()
    if raw:
        try:
            parsed = int(raw)
            if parsed > 0:
                max_bytes = parsed
        except ValueError:
            pass
    min_cpp = GateLimits.min_chars_per_page
    raw = os.getenv("DOC_GATE_MIN_CHARS_PER_PAGE", "").strip()
    if raw:
        try:
            parsed = int(raw)
            if parsed > 0:
                min_cpp = parsed
        except ValueError:
            pass
    return GateLimits(max_bytes=max_bytes, min_chars_per_page=min_cpp)


def _probe_for(
    suffix: str, data: bytes, sniff: SniffResult
) -> StructureProbe:
    """Dispatch the structural probe by suffix."""
    if suffix == "pdf":
        return probe_pdf(data)
    if suffix in ZIP_LIKE_SUFFIXES:
        return probe_ooxml(data, suffix)
    if suffix in TEXTUAL_SUFFIXES or suffix in {"md", "mdx", "html", "htm", "csv"}:
        return probe_text(data)
    if suffix in IMAGE_SUFFIXES:
        return probe_image(data)
    # A suffix we do not know how to probe (rtf, epub, ...) — the byte
    # sniff already told us whether the container looks sane.
    return StructureProbe(readable=True, has_text_layer=None)


def _check_magic(
    report: AdmissibilityReport,
    declared_suffix: str,
    sniff: SniffResult,
) -> None:
    """G0: does the content match the declared suffix?"""
    detected = sniff.detected_suffix
    report.detected_suffix = detected

    if detected is None:
        # No signature matched.  For a textual suffix that is expected
        # (plain text has no magic bytes); for a binary format it means
        # the file is not what it claims to be.
        if declared_suffix not in TEXTUAL_SUFFIXES:
            report.add(
                Reason.EXTENSION_MISMATCH,
                f"文件内容与扩展名 .{declared_suffix} 不符，无法识别真实格式",
                hint="请确认文件是否损坏，或另存为受支持的格式后重试",
                detected=detected,
                head=sniff.head[:16].hex(),
            )
        return

    if detected == "zip":
        # A ZIP that is not one of the OOXML formats — could still be a
        # legit ``.epub`` / ``.odt``, so only report when the declared
        # suffix disagrees with "archive".
        if declared_suffix not in ZIP_LIKE_SUFFIXES and declared_suffix not in {
            "epub",
            "odt",
        }:
            report.add(
                Reason.EXTENSION_MISMATCH,
                f"文件是压缩包，但扩展名为 .{declared_suffix}",
                hint="请上传受支持的文档格式（PDF / Word / Markdown / 文本）",
                detected=detected,
                members=list(sniff.zip_members[:5]),
            )
        return

    if detected == "doc":
        # Legacy OLE2 .doc — the engine only handles OOXML.
        report.add(
            Reason.UNSUPPORTED_FORMAT,
            "旧版 Word 97-2003 (.doc) 不受支持",
            hint="请用 Word 打开后另存为 .docx，或另存为 PDF 后上传",
            detected=detected,
        )
        return

    if detected == "txt":
        # A BOM-marked text file.  Compatible with any textual suffix.
        return

    if declared_suffix in TEXTUAL_SUFFIXES:
        # A textual suffix whose content is binary: refuse.
        report.add(
            Reason.EXTENSION_MISMATCH,
            f"扩展名 .{declared_suffix} 表示文本文件，但内容是 {suffix_label(detected)}",
            hint="请上传真正的文本文件，或把文件后缀改成与内容一致的格式",
            detected=detected,
        )
        return

    if detected != declared_suffix:
        report.add(
            Reason.EXTENSION_MISMATCH,
            f"文件内容是 {suffix_label(detected)}，与扩展名 .{declared_suffix} 不符",
            hint="请把文件后缀改成与内容一致的格式后重新上传",
            detected=detected,
            declared=declared_suffix,
        )


def check_admissibility(
    data: bytes,
    filename: str,
    *,
    limits: GateLimits | None = None,
) -> AdmissibilityReport:
    """Run the admission gate over ``data`` / ``filename``.

    Returns an :class:`AdmissibilityReport`; it never raises for a bad
    file — a rejection is reported, not thrown.  The caller decides what
    to do with the verdict.
    """
    report = AdmissibilityReport()
    lim = limits or _limits_from_env()
    suffix = Path(filename).suffix.lower().lstrip(".")

    # ---- G0: byte level ---------------------------------------------------
    if not data:
        report.add(
            Reason.EMPTY_FILE,
            "文件内容为空",
            hint="请重新选择文件",
        )
        return report

    if len(data) > lim.max_bytes:
        report.add(
            Reason.TOO_LARGE,
            f"文件大小 {len(data) / 1024 / 1024:.1f}MB 超过上限 "
            f"{lim.max_bytes / 1024 / 1024:.0f}MB",
            hint="请压缩或拆分后再上传",
            size=len(data),
            limit=lim.max_bytes,
        )
        return report

    if suffix not in ADMISSIBLE_SUFFIXES:
        report.add(
            Reason.UNSUPPORTED_FORMAT,
            f"暂不支持 .{suffix or '（无扩展名）'} 格式",
            hint="支持 .pdf / .docx / .pptx / .xlsx / .md / .txt / .html / .csv",
            suffix=suffix,
        )
        return report

    sniff = sniff_bytes(data)
    _check_magic(report, suffix, sniff)

    # A fatal byte-level finding (mismatch / unsupported) already decides
    # the verdict; probing further only wastes time.
    if report.verdict is Verdict.REJECT:
        return report

    # ---- G1: structure ----------------------------------------------------
    probe = _probe_for(suffix, data, sniff)
    report.metrics.update(
        {
            "suffix": suffix,
            "size_bytes": len(data),
            "page_count": probe.page_count,
            "char_count": probe.char_count,
            "blank_pages": probe.blank_pages,
        }
    )

    if not probe.readable:
        if probe.encrypted:
            report.add(
                Reason.ENCRYPTED,
                probe.error or "文件已加密，无法读取",
                hint="请提供未加密的文件，或先在本地去掉密码保护",
            )
        else:
            report.add(
                Reason.CORRUPT_UNREADABLE,
                probe.error or "文件无法读取，可能已损坏",
                hint="请在本地打开确认文件完好后重新上传",
            )
        return report

    if probe.has_text_layer is False:
        # Scanned / image-only: route it, do not refuse it.
        report.needs_ocr = True
        if probe.image_only:
            report.add(
                Reason.IMAGE_ONLY,
                "文件没有文本层（整页是图片），需要走 OCR/图像解析分支",
                hint="系统会自动改用图像解析引擎；识别质量取决于文档清晰度",
                severity=None,
            )
        else:
            report.add(
                Reason.SCAN_NO_TEXT_LAYER,
                "文档包含没有文本层的扫描页，需要走 OCR 分支",
                hint="系统会自动对扫描页使用图像解析引擎",
                severity=None,
            )

    if (
        probe.page_count
        and probe.char_count is not None
        and probe.page_count > 0
    ):
        per_page = probe.char_count / probe.page_count
        report.metrics["chars_per_page"] = per_page
        if per_page < lim.min_chars_per_page and probe.has_text_layer:
            report.add(
                Reason.LOW_YIELD,
                f"平均每页仅 {per_page:.0f} 个字符，低于 {lim.min_chars_per_page} 的下限，"
                "内容可能被漏抽取",
                hint="可先确认文档是否为纯图片；若为扫描件系统会改用图像解析",
                severity=None,
                chars_per_page=per_page,
            )

    return report


def check_file(path: str | Path, *, limits: GateLimits | None = None) -> AdmissibilityReport:
    """Run the gate over a file on disk."""
    p = Path(path)
    try:
        data = p.read_bytes()
    except OSError as exc:
        report = AdmissibilityReport()
        report.add(
            Reason.CORRUPT_UNREADABLE,
            f"文件无法读取：{exc}",
            hint="请确认文件路径与权限",
        )
        return report
    return check_admissibility(data, p.name, limits=limits)


__all__ = [
    "ADMISSIBLE_SUFFIXES",
    "IMAGE_SUFFIXES",
    "GateLimits",
    "check_admissibility",
    "check_file",
]
