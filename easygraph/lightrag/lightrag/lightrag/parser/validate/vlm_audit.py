"""VLM-based fidelity audit — the *supplementary* quality gate.

The deterministic checks in :mod:`lightrag.parser.validate.fidelity` are
the primary gate: they are reproducible, cheap, and thresholdable.  This
module is the supplement — a **sampling** audit that catches what
statistics cannot: a table whose cells are all present but attached to
the wrong labels, a paragraph whose reading order is wrong, a formula
that was transcribed with the wrong sign.

Why sampling, and not "VLM for every document":

- An LLM score is **not reproducible** — the same document can score
  differently across runs, so it cannot be a gate that blocks or admits
  a specific document.
- It is **not thresholdable** without a labelled calibration set.
- Its cost **scales linearly** with the corpus.

So the VLM judges a *sample* (5–10% by default) and produces a report
for human review.  A failing sample is a signal to investigate the whole
batch, not to reject one document.

Judge-model independence matters: if the same model produced the
conversion and judges it, it is biased toward its own output (the
"provenance bias" the RCRR benchmark deliberately breaks by using a
different model family for the reader and the judge).  The audit
therefore records which model judged the sample so a reader can tell
whether the judge was independent.
"""

from __future__ import annotations

import base64
import json
import os
import re
from dataclasses import dataclass, field
from typing import Any

from lightrag.utils import logger

#: Default share of documents to audit (5%–10% is the industrial range).
DEFAULT_SAMPLE_RATE = 0.05

#: The audit prompt.  Deliberately asks for a *structured* verdict on
#: specific error classes rather than a free-form quality score — a
#: free-form score cannot be aggregated across documents.
AUDIT_PROMPT_TEMPLATE = """你是文档解析质量审核员。下面给出同一份文档的两种呈现：
【原始页面图像】与【解析后的 Markdown 文本】。

请只依据图像中可见的内容，逐项核对 Markdown 是否忠实反映了原文：

1. 内容缺失：图像里有的段落/句子，Markdown 里没有
2. 内容幻觉：Markdown 里有图像上不存在的内容
3. 表格退化：表格的行列数与单元格内容是否完整、对应关系是否正确
4. 公式失真：公式是否被正确转写（符号、上下标、上下标位置）
5. 阅读顺序：多栏或图文混排时，顺序是否与原页一致
6. 标题层级：标题的层级划分是否与原文的视觉层级一致

用 JSON 回答，不要有任何其它文字：
{"omission": 0-5, "hallucination": 0-5, "table": 0-5, "formula": 0-5, "reading_order": 0-5, "heading": 0-5, "verdict": "pass|warn|fail", "note": "不超过50字的中文说明"}

评分含义：0=完全正确，1=轻微偏差不影响理解，3=明显失真，5=严重错误。
verdict：任一项>=4 判 fail；任一项==3 判 warn；否则 pass。"""

#: Score at or above which an item counts as a hard failure.
HARD_FAIL_SCORE = 4

#: Score at or above which an item counts as a soft warning.
WARN_SCORE = 3

_JSON_RE = re.compile(r"\{.*\}", re.DOTALL)


@dataclass
class AuditItem:
    """One audited document.

    ``score`` maps the six audited dimensions to 0–5 scores; ``verdict``
    is the judge's own summary; ``judge_model`` records which model
    judged it, so an independent judge is distinguishable from the
    conversion model.
    """

    doc_id: str
    file_path: str
    verdict: str = "unknown"
    score: dict[str, int] = field(default_factory=dict)
    note: str = ""
    judge_model: str = ""
    error: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "doc_id": self.doc_id,
            "file_path": self.file_path,
            "verdict": self.verdict,
            "score": dict(self.score),
            "note": self.note,
            "judge_model": self.judge_model,
            "error": self.error,
        }


@dataclass
class AuditReport:
    """The outcome of a sampling audit."""

    sampled: int = 0
    items: list[AuditItem] = field(default_factory=list)
    #: Counts by verdict, for a quick read.
    summary: dict[str, int] = field(default_factory=dict)
    skipped_reason: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "sampled": self.sampled,
            "summary": dict(self.summary),
            "items": [i.to_dict() for i in self.items],
            "skipped_reason": self.skipped_reason,
        }


def _parse_judge_response(raw: str) -> tuple[dict[str, int], str, str]:
    """Parse the judge's JSON reply into ``(scores, verdict, note)``.

    Returns empty scores and ``verdict="unknown"`` when the reply cannot
    be parsed — an unparseable reply is a *failed audit*, not a pass.
    """
    text = (raw or "").strip()
    if not text:
        return {}, "unknown", ""
    match = _JSON_RE.search(text)
    if not match:
        return {}, "unknown", text[:200]
    try:
        payload = json.loads(match.group(0))
    except json.JSONDecodeError:
        return {}, "unknown", text[:200]
    if not isinstance(payload, dict):
        return {}, "unknown", text[:200]

    scores: dict[str, int] = {}
    for key in (
        "omission",
        "hallucination",
        "table",
        "formula",
        "reading_order",
        "heading",
    ):
        value = payload.get(key)
        if isinstance(value, (int, float)):
            scores[key] = max(0, min(5, int(value)))
    verdict = str(payload.get("verdict") or "unknown").strip().lower()
    note = str(payload.get("note") or "")[:200]
    return scores, verdict, note


def derive_verdict(scores: dict[str, int]) -> str:
    """Derive the verdict from the scores.

    Used when the judge's own verdict disagrees with its scores — the
    scores are the more objective signal, so a mismatch is resolved in
    their favour.  A judge that says "pass" while scoring a 5 must not
    be able to wave a failing document through.
    """
    if not scores:
        return "unknown"
    if any(v >= HARD_FAIL_SCORE for v in scores.values()):
        return "fail"
    if any(v >= WARN_SCORE for v in scores.values()):
        return "warn"
    return "pass"


def should_sample(doc_id: str, *, rate: float | None = None) -> bool:
    """Decide whether this document is in the audit sample.

    Deterministic: the same document always lands in the same bucket, so
    re-running the audit does not audit a different subset each time
    (which would make the results incomparable).  The bucket is derived
    from the document id, so it is stable across runs and machines.
    """
    effective = DEFAULT_SAMPLE_RATE if rate is None else rate
    if effective <= 0:
        return False
    if effective >= 1:
        return True
    import hashlib

    digest = hashlib.sha256(doc_id.encode("utf-8")).digest()
    # First 4 bytes → a uniform integer in [0, 1)
    bucket = int.from_bytes(digest[:4], "big") / 0xFFFFFFFF
    return bucket < effective


def render_pdf_page_png(
    pdf_path: str, page_index: int, *, scale: float = 2.0
) -> bytes | None:
    """Render one PDF page to PNG bytes.

    Uses ``pypdfium2`` (a self-contained wheel, no system deps).  Returns
    ``None`` when the library is unavailable or the page cannot be
    rendered — an unavailable renderer is not a failed audit.
    """
    try:
        import pypdfium2 as pdfium
    except ImportError:
        logger.warning("[vlm_audit] pypdfium2 未安装，无法渲染 PDF 页面")
        return None
    try:
        pdf = pdfium.PdfDocument(pdf_path)
    except Exception as exc:
        logger.warning("[vlm_audit] 无法打开 PDF %s: %s", pdf_path, exc)
        return None
    try:
        if page_index < 0 or page_index >= len(pdf):
            return None
        page = pdf[page_index]
        bitmap = page.render(scale=scale)
        image = bitmap.to_pil()
        from io import BytesIO

        buffer = BytesIO()
        image.save(buffer, format="PNG")
        return buffer.getvalue()
    except Exception as exc:
        logger.warning("[vlm_audit] 渲染 PDF 第 %d 页失败: %s", page_index + 1, exc)
        return None
    finally:
        try:
            pdf.close()
        except Exception:
            pass


async def audit_document(
    *,
    doc_id: str,
    file_path: str,
    markdown: str,
    page_images: list[bytes],
    vlm_func: Any,
    judge_model: str = "",
) -> AuditItem:
    """Audit one document against its rendered source pages.

    ``vlm_func`` is an async callable taking ``(prompt, image_inputs=...)``
    and returning the model's reply text.  ``page_images`` are the PNG
    payloads of the source pages, in order.

    The audit never raises: a failure is recorded on the returned item so
    one bad document cannot abort the batch.
    """
    item = AuditItem(doc_id=doc_id, file_path=file_path, judge_model=judge_model)
    if not page_images:
        item.error = "no page images available"
        item.verdict = "skipped"
        return item
    if not markdown.strip():
        item.error = "empty markdown"
        item.verdict = "fail"
        item.note = "转换结果为空"
        return item

    image_inputs = [
        {
            "base64": base64.b64encode(payload).decode("ascii"),
            "mime_type": "image/png",
            "source_id": f"{doc_id}-page-{index + 1}",
            "source_file": file_path,
            "modality": "audit",
            "doc_id": doc_id,
        }
        for index, payload in enumerate(page_images)
    ]

    # Cap the prompt's markdown excerpt: the judge needs the structure
    # (headings, tables, formulas), not the whole document, and an
    # unbounded prompt would blow the context window on a long document.
    excerpt = markdown[:_MAX_MARKDOWN_EXCERPT_CHARS]

    try:
        reply = await vlm_func(
            f"{AUDIT_PROMPT_TEMPLATE}\n\n【解析后的 Markdown 文本】\n{excerpt}",
            image_inputs=image_inputs,
        )
    except Exception as exc:
        item.error = f"judge call failed: {exc}"
        item.verdict = "unknown"
        logger.warning("[vlm_audit] 审核 %s 失败: %s", doc_id, exc)
        return item

    scores, verdict, note = _parse_judge_response(reply)
    item.score = scores
    item.note = note
    # The judge's own verdict is only kept when it does not contradict the
    # scores; otherwise the scores decide.
    derived = derive_verdict(scores)
    item.verdict = derived if derived != "unknown" else verdict
    return item


#: Maximum number of markdown characters included in the judge prompt.
_MAX_MARKDOWN_EXCERPT_CHARS = 12000

#: Maximum number of page images sent to the judge in one call.
MAX_AUDIT_PAGES = 3


def audit_sample_rate() -> float:
    """The configured audit sample rate (0 disables the audit)."""
    raw = os.getenv("DOC_VLM_AUDIT_RATE", "").strip()
    if not raw:
        return DEFAULT_SAMPLE_RATE
    try:
        value = float(raw)
    except ValueError:
        logger.warning("[vlm_audit] DOC_VLM_AUDIT_RATE=%r 不是数字，用默认值", raw)
        return DEFAULT_SAMPLE_RATE
    if value < 0 or value > 1:
        logger.warning(
            "[vlm_audit] DOC_VLM_AUDIT_RATE=%r 超出 [0,1]，用默认值", raw
        )
        return DEFAULT_SAMPLE_RATE
    return value


__all__ = [
    "AUDIT_PROMPT_TEMPLATE",
    "DEFAULT_SAMPLE_RATE",
    "HARD_FAIL_SCORE",
    "MAX_AUDIT_PAGES",
    "WARN_SCORE",
    "AuditItem",
    "AuditReport",
    "audit_document",
    "audit_sample_rate",
    "derive_verdict",
    "render_pdf_page_png",
    "should_sample",
]
