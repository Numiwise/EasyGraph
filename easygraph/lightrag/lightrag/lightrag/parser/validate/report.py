"""Verdict + reason taxonomy for the upload admission gate.

The gate is **judge-only**: it decides *whether a file may enter the
ingestion pipeline*, never *how to fix it*.  A scanned PDF is not a bad
file — it is a file that needs a different branch (OCR / VLM), so it gets
its own flag instead of a rejection.

Three verdicts, mirroring the "graded" strictness policy:

- :attr:`Verdict.ACCEPT` — admissible, nothing to report.
- :attr:`Verdict.WARN` — admissible but flagged; the document enters the
  pipeline and the signals are recorded on ``doc_status`` for human review.
- :attr:`Verdict.REJECT` — not admissible; the upload is refused before it
  reaches the graph.

Severity is a property of the *reason*, not of the verdict: a single
FATAL reason makes the verdict REJECT, WARN reasons only ever produce
WARN.  This keeps the policy in one place — adding a reason with a
severity decides its effect automatically.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from enum import Enum
from typing import Any


class Verdict(str, Enum):
    """Outcome of the admission gate."""

    ACCEPT = "accept"
    WARN = "warn"
    REJECT = "reject"


class Severity(str, Enum):
    """How much a single finding matters.

    ``FATAL`` alone drives a REJECT; ``WARN`` findings are recorded but let
    the document through.
    """

    FATAL = "fatal"
    WARN = "warn"


class Reason(str, Enum):
    """Rejection / warning taxonomy.

    The input-side names mirror the categories used by production
    doc-ingest pipelines; the extraction-side names mirror the three
    failure modes that distinguish "characters are all correct" from
    "the meaning survived" (omission / disassociation / misattribution).

    ``SCAN_NO_TEXT_LAYER`` and ``IMAGE_ONLY`` are deliberately NOT fatal:
    they mark a document that must be routed to an OCR branch instead of
    being refused.
    """

    # ---- input side -------------------------------------------------------
    UNSUPPORTED_FORMAT = "UNSUPPORTED_FORMAT"
    EXTENSION_MISMATCH = "EXTENSION_MISMATCH"
    EMPTY_FILE = "EMPTY_FILE"
    TOO_LARGE = "TOO_LARGE"
    CORRUPT_UNREADABLE = "CORRUPT_UNREADABLE"
    ENCRYPTED = "ENCRYPTED"
    SCAN_NO_TEXT_LAYER = "SCAN_NO_TEXT_LAYER"
    IMAGE_ONLY = "IMAGE_ONLY"

    # ---- extraction side --------------------------------------------------
    ZERO_OUTPUT = "ZERO_OUTPUT"
    LOW_YIELD = "LOW_YIELD"
    MOJIBAKE_PUA = "MOJIBAKE_PUA"
    MOJIBAKE_FFFD = "MOJIBAKE_FFFD"
    ENCODING_MOIBAKE = "ENCODING_MOIBAKE"
    CONTROL_CHARS = "CONTROL_CHARS"

    # ---- structure side ---------------------------------------------------
    PAGE_MISSING = "PAGE_MISSING"
    TABLE_DEGRADATION = "TABLE_DEGRADATION"
    FORMULA_LOSS = "FORMULA_LOSS"
    READING_ORDER = "READING_ORDER"
    HEADING_HIERARCHY = "HEADING_HIERARCHY"


#: Reasons that describe a document which needs a different conversion
#: branch (OCR / VLM) rather than a rejection.  See :attr:`Reason` docs.
OCR_BRANCH_REASONS: frozenset[Reason] = frozenset(
    {
        Reason.SCAN_NO_TEXT_LAYER,
        Reason.IMAGE_ONLY,
    }
)

#: Severity per reason.  Anything not listed defaults to WARN, so a new
#: reason is never accidentally fatal.
_REASON_SEVERITY: dict[Reason, Severity] = {
    Reason.UNSUPPORTED_FORMAT: Severity.FATAL,
    Reason.EXTENSION_MISMATCH: Severity.FATAL,
    Reason.EMPTY_FILE: Severity.FATAL,
    Reason.TOO_LARGE: Severity.FATAL,
    Reason.CORRUPT_UNREADABLE: Severity.FATAL,
    Reason.ENCRYPTED: Severity.FATAL,
    Reason.ZERO_OUTPUT: Severity.FATAL,
    Reason.PAGE_MISSING: Severity.FATAL,
    Reason.FORMULA_LOSS: Severity.FATAL,
    Reason.MOJIBAKE_PUA: Severity.FATAL,
    Reason.MOJIBAKE_FFFD: Severity.FATAL,
    Reason.ENCODING_MOIBAKE: Severity.FATAL,
    Reason.READING_ORDER: Severity.FATAL,
    # A scanned page legitimately yields no text: route it, do not refuse it.
    Reason.SCAN_NO_TEXT_LAYER: Severity.WARN,
    Reason.IMAGE_ONLY: Severity.WARN,
    Reason.LOW_YIELD: Severity.WARN,
    Reason.CONTROL_CHARS: Severity.WARN,
    Reason.TABLE_DEGRADATION: Severity.WARN,
    Reason.HEADING_HIERARCHY: Severity.WARN,
}


def severity_of(reason: Reason) -> Severity:
    """Severity of one reason.  Unknown reasons default to WARN."""
    return _REASON_SEVERITY.get(reason, Severity.WARN)


@dataclass(frozen=True)
class Finding:
    """One gate finding.

    ``detail`` carries operator-facing specifics (the magic bytes seen, the
    page count, the measured ratio); ``message`` is the Chinese text shown
    to the user, and ``hint`` says what to do about it.
    """

    reason: Reason
    severity: Severity
    message: str
    hint: str = ""
    detail: dict[str, Any] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        return {
            "reason": self.reason.value,
            "severity": self.severity.value,
            "message": self.message,
            "hint": self.hint,
            "detail": dict(self.detail),
        }


@dataclass
class AdmissibilityReport:
    """Result of the admission gate for one candidate file.

    ``verdict`` is the single decision; ``findings`` carries the evidence.
    ``needs_ocr`` marks a document that must be routed to an OCR branch —
    it can be set together with any verdict, because a scanned PDF may
    also be corrupt.

    ``metrics`` holds machine-readable measurements (page counts, char
    counts, ratios) so the values can be persisted and compared later
    without re-parsing.
    """

    verdict: Verdict = Verdict.ACCEPT
    findings: list[Finding] = field(default_factory=list)
    needs_ocr: bool = False
    metrics: dict[str, Any] = field(default_factory=dict)
    # Suffix the gate actually recognised, when it differs from the
    # uploaded one (e.g. a .doc file that is really a .docx zip).
    detected_suffix: str | None = None

    @property
    def ok(self) -> bool:
        """True when the file may enter the pipeline (ACCEPT or WARN)."""
        return self.verdict is not Verdict.REJECT

    @property
    def fatal_reasons(self) -> list[Reason]:
        return [f.reason for f in self.findings if f.severity is Severity.FATAL]

    def add(
        self,
        reason: Reason,
        message: str,
        *,
        hint: str = "",
        severity: Severity | None = None,
        **detail: Any,
    ) -> None:
        """Record one finding and fold it into the verdict."""
        sev = severity if severity is not None else severity_of(reason)
        self.findings.append(
            Finding(
                reason=reason,
                severity=sev,
                message=message,
                hint=hint,
                detail=detail,
            )
        )
        if sev is Severity.FATAL:
            self.verdict = Verdict.REJECT
        elif self.verdict is Verdict.ACCEPT:
            self.verdict = Verdict.WARN

    def to_dict(self) -> dict[str, Any]:
        return {
            "verdict": self.verdict.value,
            "ok": self.ok,
            "needs_ocr": self.needs_ocr,
            "detected_suffix": self.detected_suffix,
            "findings": [f.to_dict() for f in self.findings],
            "metrics": dict(self.metrics),
        }

    def summary(self) -> str:
        """One-line, human-readable summary used in error messages."""
        if not self.findings:
            return "文件校验通过"
        head = "；".join(f.message for f in self.findings[:3])
        extra = len(self.findings) - 3
        if extra > 0:
            head += f"（另有 {extra} 项提示）"
        return head


__all__ = [
    "AdmissibilityReport",
    "Finding",
    "Reason",
    "Severity",
    "Verdict",
    "severity_of",
]
