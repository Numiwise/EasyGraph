"""Deterministic text-quality signals for the admission / fidelity gate.

These are the checks that catch the failure modes which *look* fine in a
terminal but are unusable downstream — the ones that matter most for a
Chinese teaching-material corpus:

**Private-use-area characters (U+E000–U+F8FF).** The dominant Chinese-PDF
failure.  A CJK font subset embedded without a ``ToUnicode`` table makes
the extractor return glyph codes in the private-use area.  The text renders
as plausible characters in a viewer and is completely unusable for search,
embedding and generation.  This is invisible to any check that only looks
for ``U+FFFD``.

**UTF-8 read as CP1252/Latin-1.**  Each resulting character is legal on
its own (``â€™``, ``â€œ``, ``ï¼ˆ``), so only the *combination* is
evidence — which is why the fingerprints are matched as multi-character
sequences.

**Control characters.**  C0 (except tab/newline/carriage return) and C1
(U+0080–U+009F) never occur in real teaching material.

Two rules the whole module obeys:

1. **``None`` means "not decidable", never "0".**  Below
   :data:`MIN_DECIDABLE_CHARS` the ratios are returned as ``None``.  Treating
   a missing measurement as zero is the classic bug that lets empty pages
   and cover pages pass silently.
2. **Absence of a target language is not corruption.**  A pure-English
   document has a 0% CJK ratio; that is not mojibake.  The mojibake
   measures count *damaged* characters, never "characters that are not
   Chinese".
"""

from __future__ import annotations

import os
import unicodedata
from dataclasses import dataclass
from typing import Any

#: Below this many decidable characters the ratios are not decidable.
MIN_DECIDABLE_CHARS = 200

#: Warn / fail thresholds for the mojibake ratio (share of decidable
#: characters that are damaged).  ``None`` = not decidable.
MOJIBAKE_WARN_RATIO = 0.05
MOJIBAKE_FAIL_RATIO = 0.20


def _env_ratio(name: str, default: float) -> float:
    """Read a ratio threshold from the environment.

    An unset / empty / non-numeric / out-of-range value falls back to
    ``default`` — a typo in the operator's env must not silently disable the
    corruption gate (nor crash the ingestion of a perfectly fine document).
    """
    raw = os.getenv(name, "").strip()
    if not raw:
        return default
    try:
        parsed = float(raw)
    except ValueError:
        return default
    if not 0.0 <= parsed <= 1.0:
        return default
    return parsed


def mojibake_thresholds() -> tuple[float, float]:
    """Return the live ``(warn_ratio, fail_ratio)`` for the mojibake gate.

    Read from the environment on every call so an operator can tighten or
    loosen the gate without a code change:

    - ``DOC_MOJIBAKE_WARN`` — share of damaged characters that raises a WARN;
    - ``DOC_MOJIBAKE_FAIL`` — share that refuses the document.

    Invalid values fall back to :data:`MOJIBAKE_WARN_RATIO` /
    :data:`MOJIBAKE_FAIL_RATIO`.
    """
    return (
        _env_ratio("DOC_MOJIBAKE_WARN", MOJIBAKE_WARN_RATIO),
        _env_ratio("DOC_MOJIBAKE_FAIL", MOJIBAKE_FAIL_RATIO),
    )

#: Multi-character fingerprints of UTF-8 bytes decoded as CP1252/Latin-1.
#: Each of these is a legal character on its own, so the combination is the
#: only evidence.
_MOJIBAKE_FINGERPRINTS: tuple[str, ...] = (
    "â€™",  # ' (right single quote)
    "â€œ",  # " (left double quote)
    "â€",  # " (right double quote)
    "â€“",  # – (en dash)
    "â€”",  # — (em dash)
    "â€¦",  # … (ellipsis)
    "Ã©",  # é
    "Ã¨",  # è
    "Ã¡",  # á
    "Ã ",  # à
    "Ã³",  # ó
    "Ãº",  # ú
    "ï¼ˆ",  # （ full-width left paren
    "ï¼‰",  # ） full-width right paren
    "ï¼Œ",  # ， full-width comma
    "ã€‚",  # 。 ideographic full stop
    "ã€‰",  # 、 ideographic comma
    "Â ",  # nbsp rendered as "Â "
    "Â°",  # degree
)

#: C0 control characters that are legitimate in text.
_ALLOWED_CONTROL = frozenset({"\t", "\n", "\r"})

#: Private-use area ranges (BMP + supplementary).
_PUA_RANGES: tuple[tuple[int, int], ...] = (
    (0xE000, 0xF8FF),
    (0xF0000, 0xFFFFD),
    (0x100000, 0x10FFFD),
)

#: C1 control block.
_C1_RANGE = (0x80, 0x9F)


def _in_pua(ch: str) -> bool:
    cp = ord(ch)
    return any(lo <= cp <= hi for lo, hi in _PUA_RANGES)


@dataclass(frozen=True)
class TextQuality:
    """Measured text-quality signals for one extracted body.

    Every ratio is ``float | None``: ``None`` means "not decidable" (too
    few characters to judge), which is distinct from ``0.0`` ("measured,
    nothing wrong").
    """

    total_chars: int
    decidable_chars: int
    replacement_chars: int
    pua_chars: int
    control_chars: int
    mojibake_fingerprint_chars: int
    mojibake_ratio: float | None
    control_ratio: float | None
    #: CJK ideograph share — informational only (NOT a corruption signal).
    cjk_ratio: float | None

    @property
    def ok(self) -> bool:
        """True when no decidable corruption signal was found."""
        _, fail_ratio = mojibake_thresholds()
        if self.mojibake_ratio is not None and self.mojibake_ratio >= fail_ratio:
            return False
        if self.control_ratio is not None and self.control_ratio >= fail_ratio:
            return False
        return True

    def to_dict(self) -> dict[str, Any]:
        return {
            "total_chars": self.total_chars,
            "decidable_chars": self.decidable_chars,
            "replacement_chars": self.replacement_chars,
            "pua_chars": self.pua_chars,
            "control_chars": self.control_chars,
            "mojibake_fingerprint_chars": self.mojibake_fingerprint_chars,
            "mojibake_ratio": self.mojibake_ratio,
            "control_ratio": self.control_ratio,
            "cjk_ratio": self.cjk_ratio,
        }


def _count_pua(text: str) -> int:
    return sum(1 for ch in text if _in_pua(ch))


def _count_control(text: str) -> int:
    count = 0
    for ch in text:
        if ch in _ALLOWED_CONTROL:
            continue
        cp = ord(ch)
        if cp < 0x20 or 0x7F <= cp <= 0x9F:
            count += 1
            continue
        # A "control" that unicode reports as Cc/Cf is still not text
        # content; zero-width joiners and the like are Cf but ARE
        # legitimate in some CJK text, so only the explicit blocks count.
        if unicodedata.category(ch) == "Cc":
            count += 1
    return count


def _count_fingerprint_chars(text: str) -> int:
    """Characters covered by any mojibake fingerprint.

    Counts the *characters* (not the occurrences) that participate in a
    fingerprint match, so a run of ``â€™`` counts once per character
    rather than inflating the ratio by the fingerprint length.
    """
    covered: set[int] = set()
    for fingerprint in _MOJIBAKE_FINGERPRINTS:
        start = 0
        while True:
            idx = text.find(fingerprint, start)
            if idx < 0:
                break
            for offset in range(idx, idx + len(fingerprint)):
                covered.add(offset)
            start = idx + 1
    return len(covered)


def _count_cjk(text: str) -> int:
    count = 0
    for ch in text:
        cp = ord(ch)
        if 0x4E00 <= cp <= 0x9FFF or 0x3400 <= cp <= 0x4DBF:
            count += 1
        elif 0x3040 <= cp <= 0x30FF or 0xAC00 <= cp <= 0xD7AF:
            # Kana / Hangul count as CJK-ish for the informational ratio.
            count += 1
    return count


def measure_text_quality(text: str) -> TextQuality:
    """Measure the corruption signals in ``text``.

    The ratios are computed over *decidable* characters: the total minus
    the whitespace and the replacement characters (which are counted
    separately).  Below :data:`MIN_DECIDABLE_CHARS` the ratios come back
    ``None``.
    """
    if not text:
        return TextQuality(
            total_chars=0,
            decidable_chars=0,
            replacement_chars=0,
            pua_chars=0,
            control_chars=0,
            mojibake_fingerprint_chars=0,
            mojibake_ratio=None,
            control_ratio=None,
            cjk_ratio=None,
        )

    total = len(text)
    replacement = text.count("\ufffd")
    pua = _count_pua(text)
    control = _count_control(text)
    fingerprint = _count_fingerprint_chars(text)

    non_space = sum(1 for ch in text if not ch.isspace())
    decidable = non_space - replacement
    if decidable < MIN_DECIDABLE_CHARS:
        return TextQuality(
            total_chars=total,
            decidable_chars=max(decidable, 0),
            replacement_chars=replacement,
            pua_chars=pua,
            control_chars=control,
            mojibake_fingerprint_chars=fingerprint,
            mojibake_ratio=None,
            control_ratio=None,
            cjk_ratio=None,
        )

    # Damaged characters are counted once each: a PUA char is not also a
    # replacement char, and the fingerprint set is disjoint from the
    # other two in practice.  ``min`` guards the double-count case.
    damaged = min(decidable, pua + fingerprint + control)
    mojibake_ratio = damaged / decidable
    control_ratio = control / decidable
    cjk_ratio = _count_cjk(text) / decidable
    return TextQuality(
        total_chars=total,
        decidable_chars=decidable,
        replacement_chars=replacement,
        pua_chars=pua,
        control_chars=control,
        mojibake_fingerprint_chars=fingerprint,
        mojibake_ratio=mojibake_ratio,
        control_ratio=control_ratio,
        cjk_ratio=cjk_ratio,
    )


#: Number of characters per page below which the extraction is judged
#: "too thin to be trusted" — the low-yield signal.
LOW_YIELD_CHARS_PER_PAGE = 200


def chars_per_page(total_chars: int, page_count: int) -> float | None:
    """Average characters per page, or ``None`` when the page count is
    unknown (a single-page document has no meaningful per-page density)."""
    if page_count <= 0:
        return None
    return total_chars / page_count


__all__ = [
    "LOW_YIELD_CHARS_PER_PAGE",
    "MIN_DECIDABLE_CHARS",
    "MOJIBAKE_FAIL_RATIO",
    "MOJIBAKE_WARN_RATIO",
    "TextQuality",
    "chars_per_page",
    "measure_text_quality",
    "mojibake_thresholds",
]
