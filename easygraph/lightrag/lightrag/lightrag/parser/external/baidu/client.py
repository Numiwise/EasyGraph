"""Baidu PaddleOCR-VL raw-bundle downloader (online API, no local model).

Talks to Baidu Intelligent Cloud's PaddleOCR-VL document-parsing API:

- ``POST /rest/2.0/brain/online/v2/paddle-vl-parser/task`` — submit a file
  (``file_data`` base64 or ``file_url``) and receive a ``task_id``;
- ``POST /rest/2.0/brain/online/v2/paddle-vl-parser/task/query`` — poll the
  task until it reaches a terminal state;
- ``GET <markdown_url>`` / ``GET <parse_result_url>`` — download the two
  renderings of the parsed document (Markdown + structured JSON).

The API is asynchronous and returns **two** renderings of the same
document, which is exactly what the sidecar layer wants: the JSON carries
the layout / table / formula structure the IR builder needs, and the
Markdown is a free second opinion (see
:mod:`lightrag.parser.external._md_twin`).

Authentication is the standard Baidu OAuth flow: the API key + secret key
are exchanged for a short-lived ``access_token``, which is then carried as
a URL parameter on every request.  The token is cached in-process until it
is close to expiry, so a batch of documents fetches one token, not one per
document.

Both product artifacts (``markdown_url`` / ``parse_result_url``) are
temporary (30 days per the vendor docs), so the bundle is downloaded
immediately and stored on disk — the cache layer then treats the local copy
as the source of truth.
"""

from __future__ import annotations

import asyncio
import base64
import json
import os
import time
from collections.abc import Mapping
from pathlib import Path
from typing import TYPE_CHECKING, Any

from lightrag.parser.external._common import (
    download_deadline_seconds,
    download_max_bytes,
    download_timeout,
    env_int,
    raise_for_status_with_detail,
    stream_capped_get,
)
from lightrag.utils import logger

if TYPE_CHECKING:
    import httpx
else:
    try:
        import httpx
    except ImportError:  # pragma: no cover
        httpx = None

# ---------------------------------------------------------------------------
# Endpoints and constants
# ---------------------------------------------------------------------------

DEFAULT_TOKEN_ENDPOINT = "https://aip.baidubce.com/oauth/2.0/token"
DEFAULT_TASK_ENDPOINT = (
    "https://aip.baidubce.com/rest/2.0/brain/online/v2/paddle-vl-parser/task"
)
DEFAULT_QUERY_ENDPOINT = (
    "https://aip.baidubce.com/rest/2.0/brain/online/v2/paddle-vl-parser/task/query"
)

#: Vendor-documented maximum sizes.  ``file_data`` is base64-encoded, so the
#: wire payload is ~4/3 of the raw file size; the vendor caps the *file* at
#: 100 MB for layout documents and 50 MB for stream documents.
MAX_FILE_BYTES = 100 * 1024 * 1024

#: Vendor-documented PDF page cap.
MAX_PDF_PAGES = 500

#: Poll cadence.  The vendor suggests starting to poll 5–10 s after
#: submission with a 5 s interval and a 300 s ceiling.
DEFAULT_POLL_INTERVAL_SECONDS = 5
DEFAULT_MAX_POLLS = 120  # 120 * 5 s ≈ 10 min

#: Terminal task states reported by the query endpoint.
SUCCESS_STATES = {"success"}
FAILED_STATES = {"failed"}

#: Access tokens are valid for 30 days; refresh well before that.
DEFAULT_TOKEN_TTL_SECONDS = 25 * 24 * 3600

#: The functional options the API accepts.  Fixed by the vendor contract:
#: ``recognize_formula`` / ``parse_image_layout`` / ``language_type`` need
#: no explicit value (the VLM handles them by default), while the three
#: boolean switches below change the *shape* of the result and therefore
#: belong in the cache signature.
DEFAULT_MERGE_TABLES = True
DEFAULT_RELEVEL_TITLES = True
DEFAULT_RECOGNIZE_SEAL = False
DEFAULT_ANALYSIS_CHART = False
DEFAULT_RETURN_SPAN_BOXES = False


def _env_bool(name: str, default: bool) -> bool:
    raw = os.getenv(name, "").strip().lower()
    if raw in {"1", "true", "yes", "on"}:
        return True
    if raw in {"0", "false", "no", "off"}:
        return False
    return default


#: Extensions we recognise in an image URL's path.  The service's temporary
#: links carry the format in the path; anything unrecognised falls back to
#: ``.png`` (the format the service emits by default).
_IMAGE_SUFFIXES: dict[str, str] = {
    "png": ".png",
    "jpg": ".jpg",
    "jpeg": ".jpg",
    "webp": ".webp",
    "bmp": ".bmp",
    "gif": ".gif",
    "tif": ".tif",
    "tiff": ".tif",
}


def _image_suffix(url: str) -> str:
    """The file extension to store a downloaded image under."""
    path = url.split("?", 1)[0].split("#", 1)[0]
    ext = path.rsplit(".", 1)[-1].lower() if "." in path else ""
    return _IMAGE_SUFFIXES.get(ext, ".png")


class BaiduRawClient:
    """Downloads PaddleOCR-VL result bundles into ``raw_dir``.

    Construct once per parse call (cheap).  Reads ``BAIDU_*`` envs at
    ``__init__`` time so an operator can flip the configuration between
    calls without holding a stale instance.
    """

    def __init__(self, *, overrides: "Mapping[str, Any] | None" = None) -> None:
        self._overrides = overrides or {}
        self.api_key = os.getenv("BAIDU_API_KEY", "").strip()
        self.secret_key = os.getenv("BAIDU_SECRET_KEY", "").strip()
        if not self.api_key or not self.secret_key:
            raise ValueError(
                "BAIDU_API_KEY and BAIDU_SECRET_KEY are required for the baidu "
                "engine (PaddleOCR-VL online API)"
            )
        self.token_endpoint = os.getenv(
            "BAIDU_TOKEN_ENDPOINT", DEFAULT_TOKEN_ENDPOINT
        ).strip() or DEFAULT_TOKEN_ENDPOINT
        self.task_endpoint = os.getenv(
            "BAIDU_TASK_ENDPOINT", DEFAULT_TASK_ENDPOINT
        ).strip() or DEFAULT_TASK_ENDPOINT
        self.query_endpoint = os.getenv(
            "BAIDU_QUERY_ENDPOINT", DEFAULT_QUERY_ENDPOINT
        ).strip() or DEFAULT_QUERY_ENDPOINT
        self.engine_version = os.getenv("BAIDU_ENGINE_VERSION", "").strip()

        self.merge_tables = self._flag("merge_tables", DEFAULT_MERGE_TABLES)
        self.relevel_titles = self._flag("relevel_titles", DEFAULT_RELEVEL_TITLES)
        self.recognize_seal = self._flag("recognize_seal", DEFAULT_RECOGNIZE_SEAL)
        self.analysis_chart = self._flag("analysis_chart", DEFAULT_ANALYSIS_CHART)
        self.return_span_boxes = self._flag(
            "return_span_boxes", DEFAULT_RETURN_SPAN_BOXES
        )

        self.poll_interval = float(
            env_int("BAIDU_POLL_INTERVAL_SECONDS", DEFAULT_POLL_INTERVAL_SECONDS)
        )
        max_polls = env_int("BAIDU_MAX_POLLS", DEFAULT_MAX_POLLS)
        self.max_poll_attempts = max_polls if max_polls > 0 else DEFAULT_MAX_POLLS

        self._access_token: str = ""
        self._token_expires_at: float = 0.0

    def _flag(self, name: str, default: bool) -> bool:
        """Read a functional switch: per-file override first, then env."""
        if name in self._overrides:
            return bool(self._overrides[name])
        return _env_bool(f"BAIDU_{name.upper()}", default)

    # ------------------------------------------------------------------
    # Public API
    # ------------------------------------------------------------------

    async def download_into(
        self,
        raw_dir: Path,
        source_file_path: Path,
        *,
        upload_name: str | None = None,
    ) -> dict[str, Any]:
        """Submit, poll, download and materialize a parse result bundle.

        Returns the manifest describing the stored bundle.
        """
        if httpx is None:
            raise RuntimeError(
                "httpx is required for Baidu PaddleOCR-VL parsing but is not installed"
            )
        raw_dir.mkdir(parents=True, exist_ok=True)

        effective_name = upload_name or source_file_path.name
        timeout = httpx.Timeout(120.0, connect=30.0)
        async with httpx.AsyncClient(timeout=timeout) as client:
            token = await self._ensure_access_token(client)
            task_id = await self._submit(client, source_file_path, effective_name, token)
            result = await self._poll_until_done(client, task_id, token)
            await self._download_artifacts(
                client, result, raw_dir, effective_name
            )

        return {
            "task_id": task_id,
            "file_name": effective_name,
            "options": self.options_signature_payload(),
        }

    def options_signature_payload(self) -> dict[str, Any]:
        """The functional options that shape the produced bundle.

        Recorded in the manifest so a bundle produced with different
        switches is not reused.
        """
        return {
            "merge_tables": self.merge_tables,
            "relevel_titles": self.relevel_titles,
            "recognize_seal": self.recognize_seal,
            "analysis_chart": self.analysis_chart,
            "return_span_boxes": self.return_span_boxes,
        }

    # ------------------------------------------------------------------
    # Auth
    # ------------------------------------------------------------------

    async def _ensure_access_token(self, client: "httpx.AsyncClient") -> str:
        """Return a valid access token, fetching one when needed."""
        now = time.monotonic()
        if self._access_token and now < self._token_expires_at:
            return self._access_token

        resp = await client.post(
            self.token_endpoint,
            data={
                "grant_type": "client_credentials",
                "client_id": self.api_key,
                "client_secret": self.secret_key,
            },
        )
        raise_for_status_with_detail(resp, "Baidu access token request")
        payload = resp.json() if resp.text else {}
        token = str(payload.get("access_token") or "").strip()
        if not token:
            raise RuntimeError(
                f"Baidu access token response missing access_token: {payload!r}"
            )
        expires_in = payload.get("expires_in")
        try:
            ttl = int(expires_in)
        except (TypeError, ValueError):
            ttl = DEFAULT_TOKEN_TTL_SECONDS
        # Refresh with a safety margin so a token never expires mid-batch.
        self._token_expires_at = time.monotonic() + max(60, ttl - 300)
        self._access_token = token
        return token

    # ------------------------------------------------------------------
    # Submit + poll
    # ------------------------------------------------------------------

    def _submit_payload(
        self, source_file_path: Path, file_name: str
    ) -> dict[str, str]:
        """Build the form payload for the submit endpoint."""
        data = source_file_path.read_bytes()
        if len(data) > MAX_FILE_BYTES:
            raise ValueError(
                f"Baidu PaddleOCR-VL accepts files up to "
                f"{MAX_FILE_BYTES // 1024 // 1024}MB; {file_name} is "
                f"{len(data) / 1024 / 1024:.1f}MB"
            )
        payload: dict[str, str] = {
            "file_data": base64.b64encode(data).decode("ascii"),
            "file_name": file_name,
            "merge_tables": "true" if self.merge_tables else "false",
            "relevel_titles": "true" if self.relevel_titles else "false",
            "recognize_seal": "true" if self.recognize_seal else "false",
            "analysis_chart": "true" if self.analysis_chart else "false",
            "return_span_boxes": "true" if self.return_span_boxes else "false",
        }
        return payload

    async def _submit(
        self,
        client: "httpx.AsyncClient",
        source_file_path: Path,
        file_name: str,
        token: str,
    ) -> str:
        resp = await client.post(
            f"{self.task_endpoint}?access_token={token}",
            data=self._submit_payload(source_file_path, file_name),
            headers={"Content-Type": "application/x-www-form-urlencoded"},
        )
        raise_for_status_with_detail(resp, f"Baidu PaddleOCR-VL submit for {file_name!r}")
        payload = resp.json() if resp.text else {}
        error_code = int(payload.get("error_code") or 0)
        if error_code:
            raise RuntimeError(
                f"Baidu PaddleOCR-VL submit failed: error_code={error_code} "
                f"error_msg={payload.get('error_msg')!r} log_id={payload.get('log_id')!r}"
            )
        result = payload.get("result") or {}
        task_id = str(result.get("task_id") or "").strip()
        if not task_id:
            raise RuntimeError(
                f"Baidu PaddleOCR-VL submit response missing task_id: {payload!r}"
            )
        return task_id

    async def _poll_until_done(
        self,
        client: "httpx.AsyncClient",
        task_id: str,
        token: str,
    ) -> dict[str, Any]:
        for _ in range(self.max_poll_attempts):
            resp = await client.post(
                f"{self.query_endpoint}?access_token={token}",
                data={"task_id": task_id},
                headers={"Content-Type": "application/x-www-form-urlencoded"},
            )
            raise_for_status_with_detail(resp, f"Baidu task {task_id} query")
            payload = resp.json() if resp.text else {}
            error_code = int(payload.get("error_code") or 0)
            if error_code:
                raise RuntimeError(
                    f"Baidu task {task_id} query failed: error_code={error_code} "
                    f"error_msg={payload.get('error_msg')!r} "
                    f"log_id={payload.get('log_id')!r}"
                )
            result = payload.get("result") or {}
            if not isinstance(result, dict):
                result = {}
            status = str(result.get("status") or "").strip().lower()
            if status in SUCCESS_STATES:
                return result
            if status in FAILED_STATES:
                raise RuntimeError(
                    f"Baidu task {task_id} failed: "
                    f"{result.get('task_error') or '<no task_error>'}"
                )
            await asyncio.sleep(self.poll_interval)

        raise TimeoutError(
            f"Baidu task {task_id} polling timeout after "
            f"{self.max_poll_attempts} attempts"
        )

    # ------------------------------------------------------------------
    # Artifact download
    # ------------------------------------------------------------------

    async def _download_artifacts(
        self,
        client: "httpx.AsyncClient",
        result: Mapping[str, Any],
        raw_dir: Path,
        file_name: str,
    ) -> None:
        """Download the Markdown + JSON renderings into ``raw_dir``.

        Both are required: the JSON is the IR builder's input and the
        Markdown is the cross-check twin.  A bundle missing either one
        cannot be validated, so a missing URL is an error rather than a
        silently-degraded bundle.

        The images the result references are downloaded as well — the
        service hands out temporary links (``images[].data_url``), and the
        IR builder needs local bytes to put them into the sidecar's
        assets directory.
        """
        md_url = str(result.get("markdown_url") or "").strip()
        json_url = str(result.get("parse_result_url") or "").strip()
        if not md_url:
            raise RuntimeError(
                "Baidu task succeeded but returned no markdown_url; the "
                "Markdown twin is required for the cross-check"
            )
        if not json_url:
            raise RuntimeError(
                "Baidu task succeeded but returned no parse_result_url; the "
                "structured result is required to build the sidecar"
            )

        stem = Path(file_name).stem or "document"
        md_body = await self._download_one(client, md_url, "Baidu markdown result")
        json_body = await self._download_one(
            client, json_url, "Baidu parse result"
        )

        (raw_dir / f"{stem}.md").write_bytes(md_body)
        (raw_dir / f"{stem}.json").write_bytes(json_body)

        await self._download_images(client, json_body, raw_dir)

    async def _download_images(
        self, client: "httpx.AsyncClient", json_body: bytes, raw_dir: Path
    ) -> None:
        """Download every image the parse result references.

        A single failed image is logged and skipped — a missing picture
        must not discard a document whose text and tables parsed fine.
        """
        try:
            payload = json.loads(json_body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            logger.warning("[baidu] parse result is not valid JSON: %s", exc)
            return
        if not isinstance(payload, dict):
            return

        pages = payload.get("pages")
        if not isinstance(pages, list):
            return

        images_dir = raw_dir / "images"
        downloaded = 0
        for page in pages:
            if not isinstance(page, dict):
                continue
            images = page.get("images")
            if not isinstance(images, list):
                continue
            for image in images:
                if not isinstance(image, dict):
                    continue
                url = str(image.get("data_url") or "").strip()
                layout_id = str(image.get("layout_id") or "").strip()
                if not url or not layout_id:
                    continue
                try:
                    body = await self._download_one(
                        client, url, f"Baidu image {layout_id}"
                    )
                except Exception as exc:
                    logger.warning(
                        "[baidu] skipping image %s: download failed: %s",
                        layout_id,
                        exc,
                    )
                    continue
                if not body:
                    continue
                images_dir.mkdir(parents=True, exist_ok=True)
                suffix = _image_suffix(url)
                (images_dir / f"{layout_id}{suffix}").write_bytes(body)
                downloaded += 1
        if downloaded:
            logger.info("[baidu] downloaded %d image(s) into %s", downloaded, images_dir)

    async def _download_one(
        self, client: "httpx.AsyncClient", url: str, operation: str
    ) -> bytes:
        """Fetch one artifact with the shared streaming byte cap."""
        max_bytes = download_max_bytes()
        try:
            async with download_timeout(download_deadline_seconds()):
                resp, body = await stream_capped_get(
                    client, url, max_bytes=max_bytes, operation=operation
                )
        except asyncio.TimeoutError as exc:
            raise RuntimeError(
                f"{operation} exceeded its wall-clock deadline"
            ) from exc
        raise_for_status_with_detail(resp, operation, body=body)
        return body


__all__ = [
    "DEFAULT_MAX_POLLS",
    "DEFAULT_POLL_INTERVAL_SECONDS",
    "DEFAULT_QUERY_ENDPOINT",
    "DEFAULT_TASK_ENDPOINT",
    "DEFAULT_TOKEN_ENDPOINT",
    "FAILED_STATES",
    "MAX_FILE_BYTES",
    "MAX_PDF_PAGES",
    "SUCCESS_STATES",
    "BaiduRawClient",
]
