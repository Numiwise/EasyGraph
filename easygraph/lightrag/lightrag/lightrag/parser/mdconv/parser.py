"""The ``mdconv`` engine: convert a document to Markdown, then parse it.

This engine is the **structure-preserving middle layer** the ingestion
pipeline runs before extraction.  Its job is threefold:

1. Convert the source document into Markdown that keeps its structure
   (heading levels, tables with merged cells, formulas, images) — see
   :mod:`lightrag.parser.mdconv.converters`.
2. Run the **fidelity gate** over the converted body, so a document whose
   information did not survive the conversion is refused *before* it
   reaches the graph.
3. Build the sidecar from that Markdown, reusing the native markdown
   splitter verbatim — so every format ends up in the same sidecar /
   chunking pipeline and a ``.pptx`` upload behaves exactly like a ``.md``
   upload.

Inheriting :class:`~lightrag.parser.native_base.NativeParserBase` is what
makes step 3 free: the base template already owns "resolve → pre-clean →
extract in a thread → build IR → write sidecar → persist → archive", and
the ``extract`` hook this engine implements is exactly step 1 + step 2.

The engine is deliberately *not* used for ``.docx``: the native DOCX
parser keeps more (merged cells as structured data, image bytes, the
OMML-derived equations attached to their paragraphs), so a Markdown
round-trip would lose information rather than preserve it.  DOCX stays
native; this engine serves the formats that have no native parser.
"""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any

from lightrag.constants import PARSER_ENGINE_MDCONV
from lightrag.parser.native_base import NativeExtractRuntime, NativeParserBase
from lightrag.utils import logger

#: Engine name.  Registered in :data:`lightrag.parser.registry._REGISTRY`
#: under this key, and selectable via a filename hint (``x.[mdconv].pptx``)
#: or a ``LIGHTRAG_PARSER`` rule (``pptx:mdconv``).
ENGINE_NAME = PARSER_ENGINE_MDCONV


def _env_bool(name: str, default: bool) -> bool:
    raw = os.getenv(name)
    if raw is None:
        return default
    return raw.strip().lower() in ("1", "true", "yes", "on", "t", "y")


class MdConvParser(NativeParserBase):
    """Convert to Markdown, gate on fidelity, then parse as Markdown."""

    engine_name = ENGINE_NAME
    empty_content_label = "Markdown 转换"

    def validate_source(self, source: Path, file_path: str) -> None:
        if not (source.exists() and source.is_file()):
            raise FileNotFoundError(f"mdconv source file not found: {source}")

    def extract(
        self,
        source: Path,
        *,
        parsed_dir: Path,
        asset_dir: Path,
        base_name: str,
        runtime: NativeExtractRuntime | None = None,
    ) -> tuple[list[dict[str, Any]], dict[str, Any], dict[str, Any]]:
        """Convert the source to Markdown and split it into blocks."""
        from lightrag.parser.mdconv.converters import convert_to_markdown
        from lightrag.parser.markdown.parser import NativeMarkdownParser
        from lightrag.parser.validate.fidelity import (
            SourceFacts,
            check_fidelity,
        )

        suffix = source.suffix.lower().lstrip(".")
        data = source.read_bytes()

        # ---- 1) convert ----------------------------------------------------
        try:
            conversion = convert_to_markdown(data, suffix)
        except ValueError as exc:
            raise ValueError(f"mdconv 转换失败：{exc}") from exc

        markdown = conversion.markdown
        if not markdown.strip():
            raise ValueError(f"mdconv 未从 {source.name} 转换出任何内容")

        # ---- 2) fidelity gate ---------------------------------------------
        source_facts = SourceFacts(
            source_chars=conversion.metrics.get("source_chars"),
            source_tables=conversion.metrics.get("tables"),
            source_table_cells=conversion.metrics.get("table_cells"),
            source_formulas=conversion.metrics.get("formulas"),
            source_headings=conversion.metrics.get("headings"),
        )
        fidelity = check_fidelity(markdown, source_facts)
        if not fidelity.ok:
            detail = "；".join(
                f.message
                for f in fidelity.report.findings
                if f.severity.value == "fatal"
            )
            raise ValueError(
                f"mdconv 保真校验未通过：{detail or fidelity.report.summary()}"
            )
        if fidelity.report.findings:
            logger.info(
                "[mdconv] %s converted with %d finding(s): %s",
                source.name,
                len(fidelity.report.findings),
                fidelity.report.summary(),
            )

        # ---- 3) split the Markdown into blocks ----------------------------
        # The native markdown splitter is reused verbatim: it owns the
        # heading tree, the HTML-table extraction (with rowspan/colspan),
        # the formula markers and the image resolution.  Reimplementing it
        # here would create a second, subtly different Markdown dialect.
        cancel_events = runtime.cancel_events if runtime else ()
        blocks, warnings, metadata = NativeMarkdownParser().extract_markdown_text(
            markdown,
            bundle_root=None,
            cancel_events=cancel_events,
        )
        if not blocks:
            raise ValueError(f"mdconv 转换结果为空：{source.name}")

        for key, value in (conversion.warnings or {}).items():
            if value:
                warnings[key] = warnings.get(key, 0) + value
        for finding in fidelity.report.findings:
            if finding.severity.value != "warn":
                continue
            key = f"fidelity_{finding.reason.value.lower()}"
            warnings[key] = warnings.get(key, 0) + 1

        metadata.setdefault("mdconv", {})
        metadata["mdconv"] = {
            "source_suffix": suffix,
            "source_bytes": len(data),
            "markdown_chars": len(markdown),
            "metrics": dict(conversion.metrics),
            "fidelity": fidelity.metrics,
        }
        return blocks, warnings, metadata

    def build_ir(
        self,
        blocks: list[dict[str, Any]],
        *,
        document_name: str,
        asset_dir_name: str,
        metadata: dict[str, Any],
    ) -> Any:
        from lightrag.parser.markdown.ir_builder import NativeMarkdownIRBuilder

        return NativeMarkdownIRBuilder().normalize(
            blocks,
            document_name=document_name,
            asset_dir_name=asset_dir_name,
            parse_metadata=metadata,
        )


__all__ = ["ENGINE_NAME", "MdConvParser"]
