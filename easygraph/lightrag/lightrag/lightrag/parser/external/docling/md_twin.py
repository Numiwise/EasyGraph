"""Cross-validation against the Docling Markdown twin.

docling-serve is asked for ``to_formats=["json","md"]``, so every bundle
carries **two** renderings of the same document: the structured
``DoclingDocument`` JSON (which the IR builder consumes) and a Markdown
twin (which the repository previously downloaded and then ignored).

The comparison itself lives in :mod:`lightrag.parser.external._md_twin`
(shared with the Baidu engine); this module only locates the twin inside
the docling bundle.
"""

from __future__ import annotations

from pathlib import Path

from lightrag.parser.external._md_twin import (
    MAX_TWIN_STRUCTURAL_DELTA,
    TwinComparison,
    compare_with_md_twin as _compare_with_md_twin,
    count_json_side,
    count_md_side,
)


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

    return _compare_with_md_twin(select_main_md(raw_dir, source_file_path), json_body)


__all__ = [
    "MAX_TWIN_STRUCTURAL_DELTA",
    "TwinComparison",
    "compare_with_md_twin",
    "count_json_side",
    "count_md_side",
]
