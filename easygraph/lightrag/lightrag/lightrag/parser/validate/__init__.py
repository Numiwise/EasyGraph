"""Upload admission + fidelity gates for the document ingestion pipeline.

Two gates, both judge-only (they decide, they never repair):

- :func:`check_admissibility` — **before** ingestion.  "May this file
  enter the pipeline?"  Byte-level sniff + structural probe.
- :func:`check_fidelity` — **after** conversion.  "Did the conversion
  keep the information?"  Deterministic deltas and corruption ratios.

Both return a report carrying the evidence (reason taxonomy, measured
ratios, per-finding details) rather than a bare boolean, so the decision
can be explained to the user and audited later.
"""

from __future__ import annotations

from lightrag.parser.validate.failure import (
    FailureStage,
    ParseFailure,
    STAGE_HINTS,
    STAGE_LABELS,
    build_failure_diagnostic,
    classify_parse_failure,
    repair_suggestions,
    stage_label,
)
from lightrag.parser.validate.fidelity import (
    FidelityResult,
    SourceFacts,
    check_fidelity,
    count_formulas,
    count_headings,
    count_tables,
)
from lightrag.parser.validate.gate import (
    ADMISSIBLE_SUFFIXES,
    GateLimits,
    check_admissibility,
    check_file,
)
from lightrag.parser.validate.report import (
    AdmissibilityReport,
    Finding,
    Reason,
    Severity,
    Verdict,
)
from lightrag.parser.validate.sniff import SniffResult, sniff_bytes
from lightrag.parser.validate.structure import StructureProbe
from lightrag.parser.validate.textquality import TextQuality, measure_text_quality
from lightrag.parser.validate.vlm_audit import (
    AuditItem,
    AuditReport,
    audit_document,
    audit_sample_rate,
    derive_verdict,
    render_pdf_page_png,
    should_sample,
)

__all__ = [
    "ADMISSIBLE_SUFFIXES",
    "STAGE_HINTS",
    "STAGE_LABELS",
    "AdmissibilityReport",
    "AuditItem",
    "AuditReport",
    "FailureStage",
    "FidelityResult",
    "Finding",
    "GateLimits",
    "ParseFailure",
    "Reason",
    "Severity",
    "SniffResult",
    "SourceFacts",
    "StructureProbe",
    "TextQuality",
    "Verdict",
    "audit_document",
    "audit_sample_rate",
    "build_failure_diagnostic",
    "check_admissibility",
    "check_fidelity",
    "check_file",
    "classify_parse_failure",
    "count_formulas",
    "count_headings",
    "count_tables",
    "derive_verdict",
    "measure_text_quality",
    "render_pdf_page_png",
    "repair_suggestions",
    "should_sample",
    "sniff_bytes",
    "stage_label",
]
