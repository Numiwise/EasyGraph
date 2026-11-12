"""Baidu PaddleOCR-VL parser integration (raw client, cache, manifest, IR adapter).

Public surface for the rest of the codebase.  ``get_parser`` imports only
from this facade so the inner module layout stays free to evolve.

The engine talks to Baidu Intelligent Cloud's **online** document-parsing
API — no local model is involved, which is what a CPU-only deployment
needs: the local machine (and the cloud host) only ship the file and
receive Markdown + JSON back.
"""

from lightrag.constants import BAIDU_RAW_DIR_SUFFIX
from lightrag.parser.external._common import (
    clear_dir_contents,
    raw_dir_for_parsed_dir as _raw_dir_for_parsed_dir,
)

MANIFEST_ENGINE = "baidu"


def raw_dir_for_parsed_dir(parsed_dir):
    """``foo.parsed/`` → ``foo.baidu_raw/`` (baidu-specific binding)."""
    return _raw_dir_for_parsed_dir(parsed_dir, suffix=BAIDU_RAW_DIR_SUFFIX)


# Imported after ``MANIFEST_ENGINE`` / ``BAIDU_RAW_DIR_SUFFIX`` because the
# submodules read those constants at import time.
from lightrag.parser.external.baidu.ir_builder import (  # noqa: E402
    BaiduIRBuilder,
)
from lightrag.parser.external.baidu.cache import (  # noqa: E402
    compute_options_signature,
    current_endpoint_signature,
    is_bundle_valid,
    snapshot_tunable_env,
)
from lightrag.parser.external.baidu.client import (  # noqa: E402
    BaiduRawClient,
)
from lightrag.parser.external.baidu.manifest import (  # noqa: E402
    build_and_write_baidu_manifest,
    select_main_json,
    select_main_md,
)

__all__ = [
    "BAIDU_RAW_DIR_SUFFIX",
    "MANIFEST_ENGINE",
    "BaiduIRBuilder",
    "BaiduRawClient",
    "build_and_write_baidu_manifest",
    "clear_dir_contents",
    "compute_options_signature",
    "current_endpoint_signature",
    "is_bundle_valid",
    "raw_dir_for_parsed_dir",
    "select_main_json",
    "select_main_md",
    "snapshot_tunable_env",
]
