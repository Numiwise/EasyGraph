"""Tests for :class:`BaiduRawClient`.

Cover the contract guarantees that protect the sidecar pipeline:

- the access token is fetched once and reused across calls,
- the submit payload carries the file's base64 + the functional switches,
- a terminal ``failed`` task aborts the run (no artifact download),
- a missing ``markdown_url`` / ``parse_result_url`` aborts the run — the
  bundle needs both renderings (the JSON to build the sidecar, the
  Markdown for the cross-check),
- the image links the result references are downloaded into ``images/``.

Uses an in-process fake httpx client mirroring the docling / mineru
client tests.
"""

from __future__ import annotations

import base64
import json
from pathlib import Path
from typing import Any

import pytest

from lightrag.parser.external.baidu import client as client_mod
from lightrag.parser.external.baidu.client import BaiduRawClient


# ---------------------------------------------------------------------------
# Minimal httpx fake
# ---------------------------------------------------------------------------


class _FakeResponse:
    def __init__(
        self,
        *,
        status_code: int = 200,
        text: str = "",
        content: bytes | None = None,
        headers: dict[str, str] | None = None,
    ) -> None:
        self.status_code = status_code
        self.text = text
        self.content = content if content is not None else text.encode("utf-8")
        self.headers = headers or {}

    def json(self) -> Any:
        return json.loads(self.text) if self.text else {}


class _FakeStreamContext:
    def __init__(self, response: "_FakeStreamResponse") -> None:
        self._response = response

    async def __aenter__(self) -> "_FakeStreamResponse":
        return self._response

    async def __aexit__(self, *_: Any) -> None:
        pass


class _FakeStreamResponse:
    def __init__(
        self,
        *,
        status_code: int = 200,
        text: str = "",
        content: bytes = b"",
        headers: dict[str, str] | None = None,
    ) -> None:
        self.status_code = status_code
        self.text = text
        self.content = content
        self.headers = headers or {}

    def json(self) -> Any:
        return json.loads(self.text) if self.text else {}

    async def aiter_bytes(self):
        yield self.content


class _Recorder:
    def __init__(
        self,
        *,
        task_status: str = "success",
        task_id: str = "task-abc",
        markdown_url: str = "https://example.test/md",
        parse_result_url: str = "https://example.test/json",
        markdown_body: bytes = b"# hello",
        parse_result_body: bytes = b'{"pages": []}',
        submit_error_code: int = 0,
        submit_error_msg: str = "",
        token_calls: int = 0,
    ) -> None:
        self.task_status = task_status
        self.task_id = task_id
        self.markdown_url = markdown_url
        self.parse_result_url = parse_result_url
        self.markdown_body = markdown_body
        self.parse_result_body = parse_result_body
        self.submit_error_code = submit_error_code
        self.submit_error_msg = submit_error_msg
        self.token_calls = token_calls

        self.post_calls: list[dict] = []
        self.get_calls: list[str] = []


_CURRENT: dict[str, _Recorder] = {}


class _FakeAsyncClient:
    def __init__(self, *_: Any, **__: Any) -> None:
        pass

    async def __aenter__(self) -> "_FakeAsyncClient":
        return self

    async def __aexit__(self, *_: Any) -> None:
        pass

    async def post(
        self,
        url: str,
        data: Any = None,
        headers: Any = None,
        **_: Any,
    ) -> _FakeResponse:
        recorder = _CURRENT["recorder"]
        recorder.post_calls.append({"url": url, "data": data, "headers": headers})
        # Route on the path — the access token rides in the query string.
        path = url.split("?", 1)[0]
        if path.endswith("/oauth/2.0/token"):
            recorder.token_calls += 1
            return _FakeResponse(
                text=json.dumps({"access_token": "tok-1", "expires_in": 2592000})
            )
        if path.endswith("/task"):
            if recorder.submit_error_code:
                return _FakeResponse(
                    text=json.dumps(
                        {
                            "error_code": recorder.submit_error_code,
                            "error_msg": recorder.submit_error_msg,
                            "log_id": "log-1",
                        }
                    )
                )
            return _FakeResponse(
                text=json.dumps({"error_code": 0, "result": {"task_id": recorder.task_id}})
            )
        if path.endswith("/task/query"):
            result: dict[str, Any] = {"task_id": recorder.task_id}
            if recorder.task_status == "success":
                result["status"] = "success"
                result["markdown_url"] = recorder.markdown_url
                result["parse_result_url"] = recorder.parse_result_url
            elif recorder.task_status == "failed":
                result["status"] = "failed"
                result["task_error"] = "quota exhausted"
            else:
                result["status"] = recorder.task_status
            return _FakeResponse(text=json.dumps({"error_code": 0, "result": result}))
        raise AssertionError(f"unexpected POST {url}")

    def stream(self, method: str, url: str, **_: Any) -> "_FakeStreamContext":
        recorder = _CURRENT["recorder"]
        recorder.get_calls.append(url)
        if url == recorder.markdown_url:
            return _FakeStreamContext(
                _FakeStreamResponse(
                    content=recorder.markdown_body,
                    headers={"content-type": "text/markdown"},
                )
            )
        if url == recorder.parse_result_url:
            return _FakeStreamContext(
                _FakeStreamResponse(
                    content=recorder.parse_result_body,
                    headers={"content-type": "application/json"},
                )
            )
        # Any other URL is an image download.
        return _FakeStreamContext(
            _FakeStreamResponse(
                content=b"\x89PNG\r\n\x1a\n", headers={"content-type": "image/png"}
            )
        )


def _install_fake_httpx(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(
        "lightrag.parser.external.baidu.client.httpx.AsyncClient",
        _FakeAsyncClient,
    )
    monkeypatch.setattr(
        "lightrag.parser.external.baidu.client.httpx.Timeout",
        lambda *a, **kw: None,
    )


@pytest.fixture
def source_pdf(tmp_path: Path) -> Path:
    p = tmp_path / "demo.pdf"
    p.write_bytes(b"%PDF-1.4 fake")
    return p


@pytest.fixture(autouse=True)
def baidu_credentials(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("BAIDU_API_KEY", "ak")
    monkeypatch.setenv("BAIDU_SECRET_KEY", "sk")
    for name in (
        "BAIDU_TASK_ENDPOINT",
        "BAIDU_QUERY_ENDPOINT",
        "BAIDU_TOKEN_ENDPOINT",
        "BAIDU_ENGINE_VERSION",
        "BAIDU_MERGE_TABLES",
        "BAIDU_RELEVEL_TITLES",
        "BAIDU_RECOGNIZE_SEAL",
        "BAIDU_ANALYSIS_CHART",
        "BAIDU_RETURN_SPAN_BOXES",
    ):
        monkeypatch.delenv(name, raising=False)


# ---------------------------------------------------------------------------
# Tests
# ---------------------------------------------------------------------------


async def test_baidu_client_requires_credentials(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv("BAIDU_API_KEY", "")
    monkeypatch.setenv("BAIDU_SECRET_KEY", "")
    with pytest.raises(ValueError, match="BAIDU_API_KEY"):
        BaiduRawClient()


async def test_baidu_client_submits_base64_and_downloads_both_renderings(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    source_pdf: Path,
) -> None:
    recorder = _Recorder()
    _CURRENT["recorder"] = recorder
    _install_fake_httpx(monkeypatch)

    raw_dir = tmp_path / "demo.baidu_raw"
    outcome = await BaiduRawClient().download_into(raw_dir, source_pdf)

    assert outcome["task_id"] == "task-abc"
    assert (raw_dir / "demo.md").read_bytes() == b"# hello"
    assert (raw_dir / "demo.json").read_bytes() == b'{"pages": []}'

    submit = recorder.post_calls[1]
    assert "access_token=tok-1" in submit["url"]
    assert submit["data"]["file_name"] == "demo.pdf"
    assert base64.b64decode(submit["data"]["file_data"]) == b"%PDF-1.4 fake"
    # The functional switches are part of the request, so the cache
    # signature can distinguish two bundles of the same document.
    assert submit["data"]["merge_tables"] == "true"
    assert submit["data"]["relevel_titles"] == "true"


async def test_baidu_client_reuses_the_access_token(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    source_pdf: Path,
) -> None:
    recorder = _Recorder()
    _CURRENT["recorder"] = recorder
    _install_fake_httpx(monkeypatch)

    client = BaiduRawClient()
    await client.download_into(tmp_path / "a.baidu_raw", source_pdf)
    await client.download_into(tmp_path / "b.baidu_raw", source_pdf)

    # One token request for two document parses.
    assert recorder.token_calls == 1


async def test_baidu_client_failed_task_aborts(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    source_pdf: Path,
) -> None:
    recorder = _Recorder(task_status="failed")
    _CURRENT["recorder"] = recorder
    _install_fake_httpx(monkeypatch)

    with pytest.raises(RuntimeError) as excinfo:
        await BaiduRawClient().download_into(
            tmp_path / "demo.baidu_raw", source_pdf
        )
    assert "quota exhausted" in str(excinfo.value)
    assert recorder.get_calls == []


async def test_baidu_client_submit_error_is_reported(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    source_pdf: Path,
) -> None:
    recorder = _Recorder(submit_error_code=282003, submit_error_msg="missing params")
    _CURRENT["recorder"] = recorder
    _install_fake_httpx(monkeypatch)

    with pytest.raises(RuntimeError) as excinfo:
        await BaiduRawClient().download_into(
            tmp_path / "demo.baidu_raw", source_pdf
        )
    message = str(excinfo.value)
    assert "282003" in message
    assert "missing params" in message


async def test_baidu_client_requires_the_markdown_twin(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    source_pdf: Path,
) -> None:
    # A successful task without a Markdown URL cannot be cross-checked, so
    # it must not be cached as a usable bundle.
    recorder = _Recorder(markdown_url="")
    _CURRENT["recorder"] = recorder
    _install_fake_httpx(monkeypatch)

    with pytest.raises(RuntimeError) as excinfo:
        await BaiduRawClient().download_into(
            tmp_path / "demo.baidu_raw", source_pdf
        )
    assert "markdown_url" in str(excinfo.value)


async def test_baidu_client_requires_the_structured_result(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    source_pdf: Path,
) -> None:
    recorder = _Recorder(parse_result_url="")
    _CURRENT["recorder"] = recorder
    _install_fake_httpx(monkeypatch)

    with pytest.raises(RuntimeError) as excinfo:
        await BaiduRawClient().download_into(
            tmp_path / "demo.baidu_raw", source_pdf
        )
    assert "parse_result_url" in str(excinfo.value)


async def test_baidu_client_downloads_referenced_images(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    source_pdf: Path,
) -> None:
    parse_result = json.dumps(
        {
            "pages": [
                {
                    "page_num": 1,
                    "images": [
                        {
                            "layout_id": "im-1",
                            "data_url": "https://example.test/img/im-1.png",
                        }
                    ],
                }
            ]
        }
    ).encode("utf-8")
    recorder = _Recorder(parse_result_body=parse_result)
    _CURRENT["recorder"] = recorder
    _install_fake_httpx(monkeypatch)

    raw_dir = tmp_path / "demo.baidu_raw"
    await BaiduRawClient().download_into(raw_dir, source_pdf)

    assert (raw_dir / "images" / "im-1.png").is_file()


async def test_baidu_client_rejects_oversized_file(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    recorder = _Recorder()
    _CURRENT["recorder"] = recorder
    _install_fake_httpx(monkeypatch)
    monkeypatch.setattr(client_mod, "MAX_FILE_BYTES", 8)

    big = tmp_path / "big.pdf"
    big.write_bytes(b"%PDF-1.4" + b"0" * 64)

    with pytest.raises(ValueError) as excinfo:
        await BaiduRawClient().download_into(tmp_path / "big.baidu_raw", big)
    assert "big.pdf" in str(excinfo.value)


async def test_baidu_client_option_overrides_beat_env(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv("BAIDU_MERGE_TABLES", "true")
    client = BaiduRawClient(overrides={"merge_tables": False})
    assert client.merge_tables is False
    assert client.options_signature_payload()["merge_tables"] is False
