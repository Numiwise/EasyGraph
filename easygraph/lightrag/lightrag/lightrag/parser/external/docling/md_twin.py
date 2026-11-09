"""Cross-validation against the Docling Markdown twin.

docling-serve is asked for ``to_formats=["json","md"]``, so every bundle
carries **two** renderings of the same document: the structured
``DoclingDocument`` JSON (which the IR builder consumes) and a Markdown
twin (which the repository previously downloaded and then ignored).

The twin is a free second opinion.  It is not a source of truth — the
JSON is, because it carries the table / picture / formula structure the
IR needs — but comparing the two renderings catches exactly the failure
mode that matters here: **the JSON says the document has structure the
Markdown twin does not**, i.e. one of the two renderings dropped
something and the document is not trustworthy enough to enter the graph.

What is compared, and why not characters
----------------------------------------

The two renderings are *not* character-comparable.  The JSON side is
read through the IR, whose body carries **placeholder tokens**
(``{{TBL:tb1}}``, ``{{EQ:eq1}}``) where the Markdown twin carries the
**expanded markup** (``<table>…</table>``, ``$$ … $$``).  A character
count would therefore measure markup verbosity, not information loss —
and the threshold that "works" would be arbitrary.

What *is* comparable is the **structure both renderings declare**: how
many tables, how many formulas, how many headings.  The check is
one-sided on purpose: the Markdown twin must declare **at least** as
many tables / formulas / headings as the JSON side does.  Fewer means
the Markdown rendering dropped structure that the JSON kept — which is
exactly the failure worth refusing.  More is fine (the Markdown twin
may render things the IR builder chose not to surface).

The comparison is deterministic and cheap (string counting on two files
that are already on disk), so it runs on every document.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from lightrag.utils import logger

#: Maximum share of tables / formulas / headings the Markdown twin may be
#: missing relative to the JSON side before the two are considered to
#: disagree.  A small tolerance absorbs the cases where the two
#: renderings legitimately classify one element differently (e.g. a
#: one-cell table the IR builder dropped as empty).
MAX_TWIN_STRUCTURAL_DELTA = 0.30

#: JSON-side placeholder tokens (the IR body's stand-ins for real markup).
_JSON_TABLE_TOKEN = re.compile(r"\{\{TBL:")
_JSON_BLOCK_FORMULA_TOKEN = re.compile(r"\{\{EQ:")
_JSON_INLINE_FORMULA_TOKEN = re.compile(r"\{\{EQI:")
_JSON_HEADING_LINE = re.compile(r"^#{1,6}\s+\S", re.MULTILINE)

#: Markdown-side markers.
_MD_HTML_TABLE = re.compile(r"<table[\s>]", re.IGNORECASE)
_MD_PIPE_TABLE_DELIMITER = re.compile(r"^\s*\|(?:\s*:?-{2,}:?\s*\|)+\s*$", re.MULTILINE)
_MD_BLOCK_FORMULA = re.compile(r"\$\$.+?\$\$", re.DOTALL)
_MD_INLINE_FORMULA = re.compile(r"\$[^$\n]+?\$")
_MD_HEADING_LINE = re.compile(r"^#{1,6}\s+\S", re.MULTILINE)


@dataclass
class TwinComparison:
    """The outcome of comparing the two Docling renderings."""

    available: bool = False
    #: Counts declared by the JSON side (read through the IR).
    json_tables: int = 0
    json_formulas: int = 0
    json_headings: int = 0
    #: Counts declared by the Markdown twin.
    md_tables: int = 0
    md_formulas: int = 0
    md_headings: int = 0
    #: Raw sizes, recorded for diagnostics only — NOT a gate.
    md_chars: int = 0
    json_chars: int = 0
    warnings: dict[str, int] = field(default_factory=dict)

    @property
    def consistent(self) -> bool:
        """True when the two renderings agree well enough to trust.

        A twin that is absent is NOT inconsistent — the comparison simply
        does not apply, and the caller must not treat "no second opinion"
        as "the document is bad".
        """
        if not self.available:
            return True
        return not (
            self._missing_ratio("tables") > MAX_TWIN_STRUCTURAL_DELTA
            or self._missing_ratio("formulas") > MAX_TWIN_STRUCTURAL_DELTA
            or self._missing_ratio("headings") > MAX_TWIN_STRUCTURAL_DELTA
        )

    def _missing_ratio(self, kind: str) -> float:
        """Share of a structural element the Markdown twin is missing.

        Zero when the JSON side declares none — an element the JSON does
        not have cannot be missing from the Markdown.
        """
        json_count = getattr(self, f"json_{kind}")
        md_count = getattr(self, f"md_{kind}")
        if json_count <= 0:
            return 0.0
        return max(0, json_count - md_count) / json_count

    def to_dict(self) -> dict[str, Any]:
        return {
            "available": self.available,
            "consistent": self.consistent,
            "json_tables": self.json_tables,
            "md_tables": self.md_tables,
            "json_formulas": self.json_formulas,
            "md_formulas": self.md_formulas,
            "json_headings": self.json_headings,
            "md_headings": self.md_headings,
            "md_chars": self.md_chars,
            "json_chars": self.json_chars,
            "warnings": dict(self.warnings),
        }


def count_json_side(body: str) -> tuple[int, int, int]:
    """Count the structures the JSON side declares.

    Returns ``(tables, formulas, headings)``.  Formulas count both block
    and inline placeholders — the Markdown twin renders both as math, so
    comparing the totals is the apples-to-apples comparison.
    """
    tables = len(_JSON_TABLE_TOKEN.findall(body))
    formulas = len(_JSON_BLOCK_FORMULA_TOKEN.findall(body)) + len(
        _JSON_INLINE_FORMULA_TOKEN.findall(body)
    )
    headings = len(_JSON_HEADING_LINE.findall(body))
    return tables, formulas, headings


def count_md_side(markdown: str) -> tuple[int, int, int]:
    """Count the structures the Markdown twin declares.

    Returns ``(tables, formulas, headings)``.
    """
    tables = len(_MD_HTML_TABLE.findall(markdown)) + len(
        _MD_PIPE_TABLE_DELIMITER.findall(markdown)
    )
    formulas = len(_MD_BLOCK_FORMULA.findall(markdown)) + len(
        _MD_INLINE_FORMULA.findall(markdown)
    )
    headings = len(_MD_HEADING_LINE.findall(markdown))
    return tables, formulas, headings


def compare_with_md_twin(
    raw_dir: Path,
    source_file_path: Path,
    json_body: str,
) -> TwinComparison:
    """Compare the JSON-derived body against the Markdown twin.

    ``json_body`` is the merged text the IR builder produced from the
    DoclingDocument JSON.  The Markdown twin is located in ``raw_dir``;
    when it is absent the comparison reports ``available=False`` and the
    caller treats it as "no second opinion" rather than as a failure.
    """
    from lightrag.parser.external.docling.manifest import select_main_md

    result = TwinComparison()
    md_path = select_main_md(raw_dir, source_file_path)
    if md_path is None or not md_path.is_file():
        return result

    try:
        md_text = md_path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as exc:
        logger.warning("[docling] md twin unreadable at %s: %s", md_path, exc)
        result.warnings["md_twin_unreadable"] = 1
        return result

    result.available = True
    result.md_chars = len(md_text)
    result.json_chars = len(json_body)
    (
        result.json_tables,
        result.json_formulas,
        result.json_headings,
    ) = count_json_side(json_body)
    (
        result.md_tables,
        result.md_formulas,
        result.md_headings,
    ) = count_md_side(md_text)
    return result


__all__ = [
    "MAX_TWIN_STRUCTURAL_DELTA",
    "TwinComparison",
    "compare_with_md_twin",
    "count_json_side",
    "count_md_side",
]
