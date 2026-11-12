"""Baidu PaddleOCR-VL engine adapter (implements ExternalParserBase hooks)."""

from __future__ import annotations

from collections.abc import Mapping
from pathlib import Path
from typing import TYPE_CHECKING, Any

from lightrag.constants import BAIDU_RAW_DIR_SUFFIX, PARSER_ENGINE_BAIDU
from lightrag.parser.external._base import ExternalParserBase

if TYPE_CHECKING:
    from lightrag.sidecar.ir import IRDoc


class BaiduParser(ExternalParserBase):
    engine_name = PARSER_ENGINE_BAIDU
    raw_dir_suffix = BAIDU_RAW_DIR_SUFFIX
    force_reparse_env = "LIGHTRAG_FORCE_REPARSE_BAIDU"

    def is_bundle_valid(
        self,
        raw_dir: Path,
        source_path: Path,
        *,
        engine_params: "Mapping[str, Any] | None" = None,
    ) -> bool:
        from lightrag.parser.external.baidu import is_bundle_valid

        return is_bundle_valid(raw_dir, source_path, overrides=engine_params)

    async def download_into(
        self,
        raw_dir: Path,
        source_path: Path,
        *,
        upload_name: str,
        engine_params: "Mapping[str, Any] | None" = None,
    ) -> None:
        from lightrag.parser.external.baidu import (
            BaiduRawClient,
            build_and_write_baidu_manifest,
            compute_options_signature,
            current_endpoint_signature,
            snapshot_tunable_env,
        )

        client = BaiduRawClient(overrides=engine_params)
        outcome = await client.download_into(
            raw_dir, source_path, upload_name=upload_name
        )
        options_signature = compute_options_signature(
            tunable_env=snapshot_tunable_env(engine_params),
        )
        build_and_write_baidu_manifest(
            raw_dir,
            source_file_path=source_path,
            task_id=outcome["task_id"],
            endpoint_signature=current_endpoint_signature(),
            engine_version=client.engine_version,
            options_signature=options_signature,
            recorded_filename=upload_name,
        )

    def build_ir(self, raw_dir: Path, document_name: str) -> "IRDoc":
        from lightrag.parser.external.baidu import BaiduIRBuilder

        return BaiduIRBuilder().normalize_from_workdir(
            raw_dir, document_name=document_name
        )

    def validate_ir(self, ir: "IRDoc", *, file_path: str, raw_dir: Path) -> None:
        """Validate the built IR before it is written as a sidecar.

        Two layers:

        1. **Zero blocks** — a document that produced no blocks carries no
           knowledge.
        2. **Markdown-twin agreement** — the API returns the document twice
           (structured JSON + Markdown).  When the two renderings disagree
           about the document's table / formula / heading counts, one of
           them dropped content and the document must not enter the graph
           on the strength of the JSON alone.

        The twin is a *cross-check*, not a source of truth: a bundle
        without a twin is neither accepted nor rejected on this ground.
        """
        if not ir.blocks:
            raise ValueError(
                f"Baidu IR builder produced zero blocks for {file_path} "
                f"(raw_dir={raw_dir})"
            )

        from lightrag.parser.external._md_twin import compare_with_md_twin
        from lightrag.parser.external.baidu.manifest import select_main_md

        body = self._ir_body_text(ir)
        comparison = compare_with_md_twin(
            select_main_md(raw_dir, Path(file_path)), body
        )
        if comparison.available and not comparison.consistent:
            raise ValueError(
                f"Baidu Markdown 双渲染结构不一致，拒绝入库：{file_path} "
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
        """Async validation: the sync checks plus the VLM sampling audit."""
        self.validate_ir(ir, file_path=file_path, raw_dir=raw_dir)

        from lightrag.parser.external._audit import run_vlm_audit

        await run_vlm_audit(
            ctx,
            file_path=file_path,
            markdown=self._ir_body_text(ir),
            engine_name=self.engine_name,
        )

    @staticmethod
    def _ir_body_text(ir: "IRDoc") -> str:
        """The IR's merged body text, for the twin comparison."""
        return "\n\n".join(block.content_template for block in ir.blocks)


__all__ = ["BaiduParser"]
