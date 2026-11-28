"""Cache validation for ``*.baidu_raw/`` bundles.

Validation policy (mirrors the docling / mineru engines):

1. ``_manifest.json`` exists, parses, ``engine="baidu"`` ∧ schema version
   matches.
2. **Source size fast-path**: ``source_file.stat().st_size`` matches the
   manifest; mismatch → miss without hashing.
3. **Source content_hash**: full sha256 of the current source file matches
   the manifest.
4. **Engine version**: if ``BAIDU_ENGINE_VERSION`` is set and the manifest
   recorded a non-empty value, they must match.
5. **Endpoint signature**: if the active endpoint differs from what was
   recorded at parse time, miss (a bundle produced against a different
   service instance must not be reused).
6. **Options signature**: covers every switch that changes the produced
   bundle (cross-page table merging, title levels, …).  Any change → miss.
7. **Critical file**: the main JSON must exist with matching size **and**
   sha256 — the final tie-breaker against silent corruption.
8. **Other files**: size-only verification (cheap; covers most corruption
   modes).

Any failed step ⇒ cache miss; the caller wipes the directory contents and
re-runs the download.
"""

from __future__ import annotations

import hashlib
import json
import os
from collections.abc import Mapping
from pathlib import Path
from typing import Any

from lightrag.parser.external._common import compute_size_and_hash
from lightrag.parser.external._manifest import load_manifest
from lightrag.parser.external.baidu import MANIFEST_ENGINE

#: Envs that change the bytes the service produces.  Any change here must
#: invalidate the bundle cache.
BAIDU_TUNABLE_ENVS: tuple[str, ...] = (
    "BAIDU_MERGE_TABLES",
    "BAIDU_RELEVEL_TITLES",
    "BAIDU_RECOGNIZE_SEAL",
    "BAIDU_ANALYSIS_CHART",
    "BAIDU_RETURN_SPAN_BOXES",
)


def current_endpoint_signature() -> str:
    """The active Baidu endpoint, normalized to a base URL.

    Returns ``""`` when the endpoint env is unset — callers that need a
    real endpoint raise on empty; callers that only compare against a
    recorded manifest field silently skip the check when either side is
    empty.
    """
    return (
        os.getenv("BAIDU_TASK_ENDPOINT", "").strip().rstrip("/")
    )


def compute_options_signature(
    *,
    tunable_env: dict[str, str],
) -> str:
    """Stable signature over the functional options that shape the bundle.

    Storing the options in the signature means a future code change that
    flips e.g. ``merge_tables`` invalidates every existing cache without
    anyone having to remember to bump a version.
    """
    payload = json.dumps(
        {"env": tunable_env},
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )
    return "sha256:" + hashlib.sha256(payload.encode("utf-8")).hexdigest()


def snapshot_tunable_env(
    overrides: "Mapping[str, Any] | None" = None,
) -> dict[str, str]:
    """Read the effective Baidu switches so equivalent requests share a signature.

    ``overrides`` carries decoded per-file engine params and replaces the
    corresponding env value so the override feeds BOTH the live request
    and the cache signature.
    """
    overrides = overrides or {}

    def _flag(name: str, default: bool) -> str:
        if name in overrides:
            return str(bool(overrides[name])).lower()
        raw = os.getenv(f"BAIDU_{name.upper()}", "").strip().lower()
        if raw in {"1", "true", "yes", "on"}:
            return "true"
        if raw in {"0", "false", "no", "off"}:
            return "false"
        return str(default).lower()

    return {
        "BAIDU_MERGE_TABLES": _flag("merge_tables", True),
        "BAIDU_RELEVEL_TITLES": _flag("relevel_titles", True),
        "BAIDU_RECOGNIZE_SEAL": _flag("recognize_seal", False),
        "BAIDU_ANALYSIS_CHART": _flag("analysis_chart", False),
        "BAIDU_RETURN_SPAN_BOXES": _flag("return_span_boxes", False),
    }


def is_bundle_valid(
    raw_dir: Path,
    source_file: Path,
    *,
    overrides: "Mapping[str, Any] | None" = None,
) -> bool:
    """Return True iff the bundle matches the current source + env state."""
    if not raw_dir.is_dir():
        return False

    manifest = load_manifest(raw_dir, expected_engine=MANIFEST_ENGINE)
    if manifest is None:
        return False

    # 1. Source size fast-path
    try:
        cur_size = source_file.stat().st_size
    except OSError:
        return False
    if cur_size != int(manifest.source_size_bytes):
        return False

    # 2. Source content_hash
    _, cur_hash = compute_size_and_hash(source_file)
    if cur_hash != manifest.source_content_hash:
        return False

    # 3. Engine version — skipped when either side is empty.
    cur_engine_version = os.getenv("BAIDU_ENGINE_VERSION", "").strip()
    if (
        cur_engine_version
        and manifest.engine_version
        and cur_engine_version != manifest.engine_version
    ):
        return False

    # 4. Endpoint signature — skipped when either side is empty.
    cur_endpoint = current_endpoint_signature()
    if (
        cur_endpoint
        and manifest.endpoint_signature
        and cur_endpoint != manifest.endpoint_signature
    ):
        return False

    # 5. Options signature.  A bundle recorded without one predates the
    #    signature scheme and is treated as stale — except in the
    #    no-override case, where the deliberate leniency keeps older
    #    bundles usable.
    if overrides and not manifest.options_signature:
        return False
    if manifest.options_signature:
        cur_options = compute_options_signature(
            tunable_env=snapshot_tunable_env(overrides),
        )
        if cur_options != manifest.options_signature:
            return False

    # 6. Critical file: size + sha256
    crit = manifest.critical_file
    crit_path = raw_dir / crit.path
    try:
        if crit_path.stat().st_size != int(crit.size):
            return False
    except OSError:
        return False
    if crit.sha256:
        _, crit_actual = compute_size_and_hash(crit_path)
        if crit_actual != crit.sha256:
            return False

    # 7. Other files: size only
    for entry in manifest.files:
        ep = raw_dir / entry.path
        try:
            if ep.stat().st_size != int(entry.size):
                return False
        except OSError:
            return False

    return True


__all__ = [
    "BAIDU_TUNABLE_ENVS",
    "compute_options_signature",
    "current_endpoint_signature",
    "is_bundle_valid",
    "snapshot_tunable_env",
]
