"""Sampling VLM fidelity audit shared by the external parsing engines.

The deterministic checks in :mod:`lightrag.parser.validate.fidelity` are the
primary gate: they are reproducible, cheap, and thresholdable.  The audit is
the supplement — a **sampling** audit that catches what statistics cannot:
a table whose cells are all present but attached to the wrong labels, a
paragraph whose reading order is wrong.

Why sampling, and not "VLM for every document":

- An LLM score is **not reproducible** — the same document can score
  differently across runs, so it cannot be a gate that blocks or admits
  a specific document.
- It is **not thresholdable** without a labelled calibration set.
- Its cost **scales linearly** with the corpus.

So the VLM judges a *sample* (5–10% by default) and produces a report for
human review.  A failing sample is a signal to investigate the whole batch,
not to reject one document.

The audit never blocks a document: a failure is logged and the document
proceeds.
"""

from __future__ import annotations

import asyncio
from pathlib import Path
from typing import Any

from lightrag.utils import logger


async def run_vlm_audit(
    ctx: Any,
    *,
    file_path: str,
    markdown: str,
    engine_name: str = "",
) -> None:
    """Run the VLM sampling audit for this document, if it is sampled.

    Never blocks the document: a failure here is logged and recorded, and
    the document proceeds.  The audit is a *sampling* quality signal for
    human review, not a gate.
    """
    from lightrag.parser.validate.vlm_audit import (
        MAX_AUDIT_PAGES,
        audit_document,
        audit_sample_rate,
        render_pdf_page_png,
        should_sample,
    )

    rate = audit_sample_rate()
    if rate <= 0:
        return

    doc_id = getattr(ctx, "doc_id", "") or ""
    if not should_sample(doc_id, rate=rate):
        return

    rag = getattr(ctx, "rag", None)
    if rag is None:
        return
    role_llm_funcs = getattr(rag, "role_llm_funcs", None) or {}
    vlm_func = role_llm_funcs.get("vlm")
    if vlm_func is None:
        # No VLM role configured: the audit cannot run.  Logged once at debug
        # level — it is a configuration state, not an error.
        logger.debug(
            "[%s] VLM 抽检跳过：未配置 vlm role（doc_id=%s）", engine_name, doc_id
        )
        return

    source_path = Path(file_path)
    if source_path.suffix.lower() != ".pdf":
        # Only PDFs can be rendered to page images; other formats have no
        # rendered counterpart to compare against.
        return

    page_images: list[bytes] = []
    for page_index in range(MAX_AUDIT_PAGES):
        payload = await asyncio.to_thread(
            render_pdf_page_png, str(source_path), page_index
        )
        if payload is None:
            break
        page_images.append(payload)
    if not page_images:
        return

    item = await audit_document(
        doc_id=doc_id,
        file_path=file_path,
        markdown=markdown,
        page_images=page_images,
        vlm_func=vlm_func,
        judge_model=str(getattr(rag, "llm_model", "") or ""),
    )
    label = engine_name or "external"
    if item.verdict in {"fail", "warn"}:
        logger.warning(
            "[%s] VLM 抽检 %s：verdict=%s scores=%s note=%s",
            label,
            file_path,
            item.verdict,
            item.score,
            item.note,
        )
    else:
        logger.info(
            "[%s] VLM 抽检 %s：verdict=%s scores=%s",
            label,
            file_path,
            item.verdict,
            item.score,
        )


__all__ = ["run_vlm_audit"]
