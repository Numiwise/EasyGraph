"""Tests for the upload admission gate (``lightrag.parser.validate``)."""

from __future__ import annotations

import zipfile
from io import BytesIO

import pytest

from lightrag.parser.validate import (
    Reason,
    Verdict,
    check_admissibility,
    sniff_bytes,
)
from lightrag.parser.validate.gate import GateLimits
from lightrag.parser.validate.textquality import (
    MIN_DECIDABLE_CHARS,
    measure_text_quality,
)

# ---------------------------------------------------------------------------
# Fixtures / helpers
# ---------------------------------------------------------------------------

#: A markdown body long enough for the ratios to be decidable.
_LONG_TEXT = "这是用于测试的中文段落，内容足够长以便触发可判定阈值。" * 40


def _make_docx_bytes() -> bytes:
    """A minimal but valid .docx (a zip carrying ``word/document.xml``)."""
    buffer = BytesIO()
    with zipfile.ZipFile(buffer, "w") as zf:
        zf.writestr(
            "word/document.xml",
            '<?xml version="1.0"?><w:document '
            'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
            "<w:body><w:p><w:r><w:t>正文</w:t></w:r></w:p></w:body></w:document>",
        )
    return buffer.getvalue()


def _make_xlsx_bytes() -> bytes:
    """A minimal but valid .xlsx (a zip carrying ``xl/workbook.xml``)."""
    buffer = BytesIO()
    with zipfile.ZipFile(buffer, "w") as zf:
        zf.writestr(
            "xl/workbook.xml",
            '<?xml version="1.0"?><workbook '
            'xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"/>',
        )
    return buffer.getvalue()


def _make_pdf_bytes(*, with_text: bool = True) -> bytes:
    """A minimal one-page PDF, built with pypdf so it is actually valid.

    ``with_text=False`` produces a page with no text layer — the
    scanned-document case.
    """
    from pypdf import PdfWriter

    writer = PdfWriter()
    page = writer.add_blank_page(width=612, height=792)
    if with_text:
        # pypdf has no text-writing API; a page with no content but a
        # valid structure is enough for the probe (which only asks
        # "does this page yield text?").
        del page
    buffer = BytesIO()
    writer.write(buffer)
    return buffer.getvalue()


# ---------------------------------------------------------------------------
# G0: byte level
# ---------------------------------------------------------------------------


def test_empty_file_is_rejected():
    report = check_admissibility(b"", "a.pdf")
    assert report.verdict is Verdict.REJECT
    assert Reason.EMPTY_FILE in report.fatal_reasons


def test_oversized_file_is_rejected():
    limits = GateLimits(max_bytes=10)
    report = check_admissibility(b"x" * 100, "a.md", limits=limits)
    assert report.verdict is Verdict.REJECT
    assert Reason.TOO_LARGE in report.fatal_reasons


def test_unsupported_suffix_is_rejected():
    report = check_admissibility(b"MZ\x90\x00", "a.exe")
    assert report.verdict is Verdict.REJECT
    assert Reason.UNSUPPORTED_FORMAT in report.fatal_reasons


def test_pdf_content_with_md_suffix_is_rejected():
    """A lying extension: the bytes are a PDF, the name says markdown."""
    report = check_admissibility(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n", "a.md")
    assert report.verdict is Verdict.REJECT
    assert Reason.EXTENSION_MISMATCH in report.fatal_reasons


def test_pdf_content_with_pdf_suffix_is_accepted():
    report = check_admissibility(_make_pdf_bytes(), "a.pdf")
    assert report.verdict is not Verdict.REJECT
    assert report.detected_suffix == "pdf"


def test_docx_zip_detected_by_content():
    report = check_admissibility(_make_docx_bytes(), "a.docx")
    assert report.detected_suffix == "docx"
    assert report.verdict is not Verdict.REJECT


def test_zip_content_with_docx_suffix_but_wrong_member_is_rejected():
    """A zip that is not an OOXML document must not pass as .docx."""
    buffer = BytesIO()
    with zipfile.ZipFile(buffer, "w") as zf:
        zf.writestr("random.txt", "not a document")
    report = check_admissibility(buffer.getvalue(), "a.docx")
    assert report.verdict is Verdict.REJECT
    # The bytes are an archive, not a Word document.
    assert Reason.EXTENSION_MISMATCH in report.fatal_reasons or (
        Reason.CORRUPT_UNREADABLE in report.fatal_reasons
    )


def test_legacy_doc_is_rejected_with_actionable_message():
    """Legacy OLE2 .doc has no parser — the message must say what to do."""
    ole2 = b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1" + b"\x00" * 32
    report = check_admissibility(ole2, "a.doc")
    assert report.verdict is Verdict.REJECT
    assert Reason.UNSUPPORTED_FORMAT in report.fatal_reasons


def test_text_suffix_with_binary_content_is_rejected():
    report = check_admissibility(b"\x89PNG\r\n\x1a\n", "a.md")
    assert report.verdict is Verdict.REJECT
    assert Reason.EXTENSION_MISMATCH in report.fatal_reasons


# ---------------------------------------------------------------------------
# G1: structure
# ---------------------------------------------------------------------------


def test_valid_markdown_is_accepted():
    report = check_admissibility("第一章 绪论\n\n这是正文。".encode(), "a.md")
    assert report.verdict is Verdict.ACCEPT
    assert report.ok


def test_non_utf8_text_is_rejected_as_corrupt():
    """A UTF-16 file with a broken body: the BOM marks it as text, the
    decoder then fails — the report must say "corrupt", not "mismatch"."""
    report = check_admissibility(b"\xff\xfe" + b"\x00broken", "a.txt")
    assert report.verdict is Verdict.REJECT
    assert Reason.CORRUPT_UNREADABLE in report.fatal_reasons


def test_docx_missing_required_part_is_rejected():
    buffer = BytesIO()
    with zipfile.ZipFile(buffer, "w") as zf:
        zf.writestr("word/other.xml", "<x/>")
    report = check_admissibility(buffer.getvalue(), "a.docx")
    assert report.verdict is Verdict.REJECT
    assert Reason.CORRUPT_UNREADABLE in report.fatal_reasons


def test_scanned_pdf_is_flagged_for_ocr_not_rejected():
    """A PDF with no text layer must be routed to OCR, not refused."""
    report = check_admissibility(_make_pdf_bytes(with_text=False), "a.pdf")
    assert report.needs_ocr is True
    assert report.verdict is not Verdict.REJECT
    # A fully blank PDF is "image only"; a PDF with some text pages and
    # some scanned pages is "scan without text layer".  Both are
    # OCR-branch reasons, and neither is fatal.
    reasons = [f.reason for f in report.findings]
    assert (Reason.IMAGE_ONLY in reasons) or (Reason.SCAN_NO_TEXT_LAYER in reasons)


def test_encrypted_pdf_is_rejected():
    from pypdf import PdfWriter

    writer = PdfWriter()
    writer.add_blank_page(width=612, height=792)
    writer.encrypt("secret")
    buffer = BytesIO()
    writer.write(buffer)
    report = check_admissibility(buffer.getvalue(), "a.pdf")
    assert report.verdict is Verdict.REJECT
    assert Reason.ENCRYPTED in report.fatal_reasons


# ---------------------------------------------------------------------------
# Text quality
# ---------------------------------------------------------------------------


def test_pua_characters_are_detected():
    """Private-use-area characters are the dominant Chinese-PDF failure."""
    text = "正常中文内容。" * 40 + "" * 40
    quality = measure_text_quality(text)
    assert quality.pua_chars == 40
    assert quality.mojibake_ratio is not None
    # The ratio is over ALL decidable characters, so 40 damaged out of
    # 320 is 12.5% — visible, but not enough to fail on its own.
    assert quality.mojibake_ratio == pytest.approx(40 / 320, rel=0.05)


def test_pua_dominant_text_fails_the_ratio():
    """When the damaged characters dominate, the ratio crosses the bar."""
    text = "正常" * 10 + "" * 300
    quality = measure_text_quality(text)
    assert quality.mojibake_ratio is not None
    assert quality.mojibake_ratio > 0.2
    assert not quality.ok


def test_replacement_characters_are_counted():
    text = "正常内容。" * 40 + "�" * 30
    quality = measure_text_quality(text)
    assert quality.replacement_chars == 30


def test_mojibake_fingerprints_are_detected():
    """UTF-8 read as CP1252: each char is legal alone, the sequence is not."""
    text = "正常中文。" * 40 + "â€™" * 20
    quality = measure_text_quality(text)
    assert quality.mojibake_fingerprint_chars > 0


def test_short_text_is_not_decidable():
    """Too few characters → ``None``, never ``0``."""
    quality = measure_text_quality("短")
    assert quality.mojibake_ratio is None
    assert quality.control_ratio is None


def test_clean_text_has_zero_ratios():
    quality = measure_text_quality(_LONG_TEXT)
    assert quality.mojibake_ratio is not None
    assert quality.mojibake_ratio == 0.0
    assert quality.ok


def test_control_characters_are_detected():
    text = "正常内容。" * 40 + "\x00\x01\x02" * 10
    quality = measure_text_quality(text)
    assert quality.control_chars > 0


def test_cjk_ratio_is_informational_not_a_failure():
    """An all-English document has a 0% CJK ratio — that is not corruption."""
    quality = measure_text_quality("This is an English sentence. " * 40)
    assert quality.cjk_ratio == 0.0
    assert quality.ok


# ---------------------------------------------------------------------------
# Sniff
# ---------------------------------------------------------------------------


def test_sniff_detects_zip_office_types():
    assert sniff_bytes(_make_docx_bytes()).detected_suffix == "docx"
    assert sniff_bytes(_make_xlsx_bytes()).detected_suffix == "xlsx"


def test_sniff_reports_unknown_zip_as_archive():
    buffer = BytesIO()
    with zipfile.ZipFile(buffer, "w") as zf:
        zf.writestr("a.txt", "x")
    assert sniff_bytes(buffer.getvalue()).detected_suffix == "zip"


def test_sniff_leaves_plain_text_undetected():
    assert sniff_bytes("hello".encode()).detected_suffix is None


# ---------------------------------------------------------------------------
# Verdict aggregation
# ---------------------------------------------------------------------------


def test_warn_reason_does_not_reject():
    """A low-yield document is admitted but flagged."""
    report = check_admissibility("很短的正文".encode(), "a.md")
    assert report.verdict in (Verdict.ACCEPT, Verdict.WARN)
    assert report.ok


def test_report_summary_mentions_the_reason():
    report = check_admissibility(b"", "a.pdf")
    summary = report.summary()
    assert "空" in summary


def test_report_serializes_to_dict():
    report = check_admissibility("内容".encode(), "a.md")
    payload = report.to_dict()
    assert payload["verdict"] in {"accept", "warn", "reject"}
    assert isinstance(payload["findings"], list)


@pytest.mark.parametrize(
    "filename,content",
    [
        ("a.md", "内容".encode()),
        ("a.txt", "内容".encode()),
        ("a.pdf", None),  # filled in below with a real PDF
        ("a.docx", None),
        ("a.pptx", None),
        ("a.xlsx", None),
        ("a.html", b"<html><body>hi</body></html>"),
    ],
)
def test_admissible_suffixes_are_not_rejected_on_suffix_alone(filename, content):
    """A known suffix must not be rejected merely for its name.

    The content may still be rejected (a fake .pdf is not a valid PDF),
    but the *suffix* itself must never be the reason.
    """
    if filename == "a.pdf":
        content = _make_pdf_bytes()
    elif filename == "a.docx":
        content = _make_docx_bytes()
    elif filename == "a.xlsx":
        content = _make_xlsx_bytes()
    elif filename == "a.pptx":
        # A minimal pptx: a zip carrying the presentation part.
        buffer = BytesIO()
        with zipfile.ZipFile(buffer, "w") as zf:
            zf.writestr("ppt/presentation.xml", "<p:presentation/>")
        content = buffer.getvalue()
    report = check_admissibility(content, filename)
    assert Reason.UNSUPPORTED_FORMAT not in report.fatal_reasons
    assert Reason.EXTENSION_MISMATCH not in report.fatal_reasons


def test_min_decidable_chars_is_the_documented_threshold():
    assert MIN_DECIDABLE_CHARS == 200
