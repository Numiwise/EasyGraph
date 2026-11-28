"""The ``mdconv`` engine — structure-preserving document → Markdown.

An engine in the LightRAG sense: it is registered in
:data:`lightrag.parser.registry._REGISTRY` and can be selected by a
filename hint (``x.[mdconv].pdf``) or a ``LIGHTRAG_PARSER`` rule
(``pdf:mdconv``).

The engine converts the source document to Markdown, runs the fidelity
gate over the result, and then hands the Markdown to the native markdown
parser — so every format ends up in the same sidecar / chunking pipeline.
"""

from __future__ import annotations

from lightrag.parser.mdconv.converters import (
    ConversionResult,
    SUPPORTED_SUFFIXES,
    convert_to_markdown,
)
from lightrag.parser.mdconv.parser import ENGINE_NAME, MdConvParser

__all__ = [
    "ENGINE_NAME",
    "ConversionResult",
    "MdConvParser",
    "SUPPORTED_SUFFIXES",
    "convert_to_markdown",
]
