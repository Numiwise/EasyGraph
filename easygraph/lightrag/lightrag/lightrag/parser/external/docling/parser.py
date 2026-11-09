"""Docling engine adapter (implements ExternalParserBase hooks)."""

from __future__ import annotations

import asyncio
from collections.abc import Mapping
from pathlib import Path
from typing import TYPE_CHECKING, Any

from lightrag.constants import DOCLING_RAW_DIR_SUFFIX, PARSER_ENGINE_DOCLING
from lightrag.parser.external._base import ExternalParserBase
from lightrag.utils import logger

if TYPE_CHECKING:
    from lightrag.sidecar.ir import IRDoc


class DoclingParser(ExternalParserBase):
    engine_name = PARSER_ENGINE_DOCLING
    raw_dir_suffix = DOCLING_RAW_DIR_SUFFIX
    force_reparse_env = "LIGHTRAG_FORCE_REPARSE_DOCLING"

    def is_bundle_valid(
        self,
        raw_dir: Path,
        source_path: Path,
        *,
        engine_params: "Mapping[str, Any] | None" = None,
    ) -> bool:
        from lightrag.parser.external.docling import is_bundle_valid

        return is_bundle_valid(raw_dir, source_path, overrides=engine_params)

    async def download_into(
        self,
        raw_dir: Path,
        source_path: Path,
        *,
        upload_name: str,
        engine_params: "Mapping[str, Any] | None" = None,
    ) -> None:
        from lightrag.parser.external.docling import DoclingRawClient

        # Map the canonical ``upload_name`` onto docling-serve's multipart
        # filename so the bundle's main JSON is named ``<canonical_stem>.json``
        # (the IR builder locates it via that canonical stem).
        await DoclingRawClient(overrides=engine_params).download_into(
            raw_dir, source_path, upload_filename=upload_name
        )

    def build_ir(self, raw_dir: Path, document_name: str) -> "IRDoc":
        from lightrag.parser.external.docling import DoclingIRBuilder

        return DoclingIRBuilder().normalize_from_workdir(
            raw_dir, document_name=document_name
        )

    def validate_ir(self, ir: "IRDoc", *, file_path: str, raw_dir: Path) -> None:
        """Validate the built IR before it is written as a sidecar.

        Three layers:

        1. **Zero blocks** — the pre-existing check.  A document that
           produced no blocks carries no knowledge.

        2. **Markdown-twin agreement** — docling-serve is asked for
           ``to_formats=["json","md"]``, so the bundle carries a second
           rendering of the same document.  When the two renderings
           disagree about the document's size or its table / formula
           counts, one of them dropped content, and the document must not
           enter the graph on the strength of the JSON alone.

        3. **VLM sampling audit** — a sampled subset of documents is
           additionally checked against the *rendered source pages* by a
           vision model.  This is the supplement to the deterministic
           checks above: it catches what statistics cannot (a cell
           attached to the wrong label, a paragraph in the wrong order).
           It never blocks a document — an audit failure is a signal to
           investigate the batch, not to reject one file.

        The twin is a *cross-check*, not a source of truth: a bundle
        without a twin (an older deployment, a JSON-only endpoint) is
        neither accepted nor rejected on this ground — it simply has no
        second opinion.
        """
        if not ir.blocks:
            raise ValueError(
                f"Docling IR builder produced zero blocks for {file_path} "
                f"(raw_dir={raw_dir})"
            )

        from lightrag.parser.external.docling.md_twin import compare_with_md_twin

        body = self._ir_body_text(ir)
        comparison = compare_with_md_twin(raw_dir, Path(file_path), body)
        if comparison.available and not comparison.consistent:
            raise ValueError(
                f"Docling Markdown 双渲染结构不一致，拒绝入库：{file_path} "
                f"(tables json={comparison.json_tables}/md={comparison.md_tables}, "
                f"formulas json={comparison.json_formulas}/md={comparison.md_formulas}, "
                f"headings json={comparison.json_headings}/md={comparison.md_headings}) "
                f"(raw_dir={raw_dir})"
            )

    async def validate_ir_async(
        self,
        ir: "IRDoc",
        *,
        file_path: str,
        raw_dir: Path,
        ctx: Any,
    ) -> None:
        """Async validation: the sync checks plus the VLM sampling audit.

        The audit needs to *call* a vision model, so it cannot live in
        the synchronous :meth:`validate_ir`.
        """
        self.validate_ir(ir, file_path=file_path, raw_dir=raw_dir)

        await self._run_vlm_audit(ctx, file_path=file_path, markdown=self._ir_body_text(ir))

    async def _run_vlm_audit(
        self, ctx: Any, *, file_path: str, markdown: str
    ) -> None:
        """Run the VLM sampling audit for this document, if it is sampled.

        Never blocks the document: a failure here is logged and recorded,
        and the document proceeds.  The audit is a *sampling* quality
        signal for human review, not a gate.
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
            # No VLM role configured: the audit cannot run.  Logged once
            # at debug level — it is a configuration state, not an error.
            logger.debug(
                "[docling] VLM 抽检跳过：未配置 vlm role（doc_id=%s）", doc_id
            )
            return

        source_path = Path(file_path)
        if source_path.suffix.lower() != ".pdf":
            # Only PDFs can be rendered to page images; other formats have
            # no rendered counterpart to compare against.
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
        if item.verdict in {"fail", "warn"}:
            logger.warning(
                "[docling] VLM 抽检 %s：verdict=%s scores=%s note=%s",
                file_path,
                item.verdict,
                item.score,
                item.note,
            )
        else:
            logger.info(
                "[docling] VLM 抽检 %s：verdict=%s scores=%s",
                file_path,
                item.verdict,
                item.score,
            )

    @staticmethod
    def _ir_body_text(ir: "IRDoc") -> str:
        """The IR's merged body text, for the twin comparison.

        The blocks' content templates are used verbatim — the comparison
        is about *scale* (how much content the two renderings carry), so
        the placeholder tokens (``{{TBL:…}}``) are acceptable stand-ins
        for the rendered tags.
        """
        return "\n\n".join(block.content_template for block in ir.blocks)


__all__ = ["DoclingParser"]
