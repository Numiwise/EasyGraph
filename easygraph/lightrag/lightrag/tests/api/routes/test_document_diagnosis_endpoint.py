"""HTTP contract for ``GET /documents/{doc_id}/diagnosis``.

失败诊断包回答的是"这次为什么失败、该怎么做"——与
``/documents/{doc_id}/validation``（"两道闸门发现了什么"）互补。

本文件钉住三件最容易做错的事：

1. **路由不被吃掉** —— ``/{doc_id}/diagnosis`` 必须排在
   ``/documents/track_status/{track_id}`` 之后，否则 ``{doc_id}`` 通配段
   会抢先把两段路径匹配掉（同样的坑 validation 端点已经踩过一次）。
2. **阶段分得开** —— 转换失败 / 保真未过 / 引擎不可达必须落在不同的
   ``stage`` 上，且各自给出**不同**的修复建议（换文件 vs 换引擎）。
3. **没有诊断就说没有** —— ``available`` 为 false 时前端展示空态，
   不能编出一份看起来像回事的结论。
"""

import importlib
import sys
from types import SimpleNamespace

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

# document_routes parses argv at import time; guard it like the sibling tests.
_original_argv = sys.argv[:]
sys.argv = [sys.argv[0]]
_document_routes = importlib.import_module("lightrag.api.routers.document_routes")
sys.argv = _original_argv

create_document_routes = _document_routes.create_document_routes

pytestmark = pytest.mark.offline

_HEADERS = {"X-API-Key": "test-key"}


class _StubDocStatusStorage:
    """只实现 get_by_id 的 doc_status 存储替身。"""

    def __init__(self, doc_status=None):
        self.doc_status = doc_status

    async def get_by_id(self, doc_id):
        return self.doc_status


class _StubRag:
    """LightRAG 替身：只提供端点真正用到的那几个成员。"""

    def __init__(self, doc_status=None):
        self.doc_status = _StubDocStatusStorage(doc_status)

    async def aget_docs_by_track_id(self, track_id):
        """track_status 端点用；空实现即可（本文件只关心路由是否命中）。"""
        return {}


def _doc(**fields):
    """构造一份 FAILED 文档的 doc_status 行（字典形状即可）。"""
    doc = {
        "status": "failed",
        "file_path": "2024春季学期教材.pdf",
        "error_msg": "mdconv 保真校验未通过：转换后仅剩原文 21% 的字符量",
        "created_at": "2026-01-01T00:00:00",
        "updated_at": "2026-01-01T00:03:00",
        "metadata": {"parse_engine": "mdconv", "parse_format": "lightrag"},
    }
    doc.update(fields)
    return doc


def _client_for(doc_status):
    """用给定的 doc_status 行搭一个 TestClient。"""
    app = FastAPI()
    app.include_router(
        create_document_routes(
            _StubRag(doc_status),
            SimpleNamespace(),
            api_key="test-key",
        )
    )
    return TestClient(app)


def test_track_status_is_not_swallowed_by_the_doc_id_route():
    """``/{doc_id}/diagnosis`` 不能抢走 ``/documents/track_status/{id}``。

    FastAPI 按注册顺序匹配路由；``{doc_id}`` 只能吃一段路径，所以
    两段路径（track_status）本就不该被吃——但注册顺序一旦写错
    （diagnosis 排在 track_status 之前），``/documents/track_status/x``
    就会被判成路由不匹配（405）而不是命中 track_status 端点。
    """
    resp = _client_for(None).get(
        "/documents/track_status/does-not-exist", headers=_HEADERS
    )
    # 命中 track_status 端点（查不到文档 → 200 + 空列表），
    # 而不是路由不匹配（405 / 404）
    assert resp.status_code == 200
    assert resp.json()["documents"] == []


def test_diagnosis_returns_stage_and_suggestions():
    """一份保真失败的文档要能读到阶段、原因与可执行的修复建议。"""
    client = _client_for(
        _doc(
            metadata={
                "parse_engine": "mdconv",
                "parse_format": "lightrag",
                "failure_diagnostic": {
                    "stage": "fidelity",
                    "stageLabel": "保真校验",
                    "reason": "ZERO_OUTPUT",
                    "message": "转换后仅剩原文 21% 的字符量，判定为严重缺失",
                    "hint": "转换链路可能不支持该文档结构，建议更换文件或改用其他引擎",
                    "codes": ["ZERO_OUTPUT"],
                    "details": {"metrics": {"coverage_ratio": 0.21}},
                    "engine": "mdconv",
                },
                "validation_reports": {
                    "fidelity": {
                        "ok": False,
                        "verdict": "reject",
                        "metrics": {"coverage_ratio": 0.21},
                        "findings": [],
                    }
                },
            }
        )
    )

    resp = client.get("/documents/doc-abc/diagnosis", headers=_HEADERS)
    assert resp.status_code == 200

    body = resp.json()
    assert body["available"] is True
    assert body["stage"] == "fidelity"
    assert body["stage_label"] == "保真校验"
    assert body["reason"] == "ZERO_OUTPUT"
    assert body["codes"] == ["ZERO_OUTPUT"]
    assert "21%" in body["message"]
    # 基本信息
    assert body["status"] == "failed"
    assert body["file_path"] == "2024春季学期教材.pdf"
    assert body["parse_engine"] == "mdconv"
    assert body["parse_format"] == "lightrag"
    assert body["created_at"] == "2026-01-01T00:00:00"
    assert body["updated_at"] == "2026-01-01T00:03:00"
    # 两份校验报告随诊断一起返回
    assert body["fidelity"]["verdict"] == "reject"
    assert body["admission"] is None
    # 修复建议：说清"该换引擎"
    assert body["suggestions"]
    assert any("引擎" in s or "文件版本" in s for s in body["suggestions"])


def test_conversion_and_fidelity_failures_get_different_suggestions():
    """转换失败与保真未过的行动指引必须不同（换文件 vs 换引擎）。"""
    conversion_client = _client_for(
        _doc(
            metadata={
                "parse_engine": "mdconv",
                "failure_diagnostic": {
                    "stage": "conversion",
                    "stageLabel": "结构化转换",
                    "reason": "UNSUPPORTED_FORMAT",
                    "message": "mdconv 转换失败：不支持的压缩格式",
                    "hint": "请确认文件结构完整，或改用其它解析引擎重试。",
                    "codes": ["UNSUPPORTED_FORMAT"],
                },
            }
        )
    )
    conversion = conversion_client.get(
        "/documents/doc-abc/diagnosis", headers=_HEADERS
    ).json()
    assert conversion["stage"] == "conversion"
    assert conversion["stage_label"] == "结构化转换"

    fidelity_client = _client_for(
        _doc(
            metadata={
                "parse_engine": "mdconv",
                "failure_diagnostic": {
                    "stage": "fidelity",
                    "stageLabel": "保真校验",
                    "reason": "TABLE_DEGRADATION",
                    "message": "表格单元格丢失 55%",
                    "hint": "",
                    "codes": ["TABLE_DEGRADATION"],
                },
            }
        )
    )
    fidelity = fidelity_client.get(
        "/documents/doc-abc/diagnosis", headers=_HEADERS
    ).json()
    assert fidelity["stage"] == "fidelity"
    assert conversion["suggestions"] != fidelity["suggestions"]


def test_admission_failure_suggests_resaving_the_file():
    """准入失败 → 建议用户换一份文件（另存为标准 PDF / Word）。"""
    client = _client_for(
        _doc(
            metadata={
                "parse_engine": "mdconv",
                "failure_diagnostic": {
                    "stage": "admission",
                    "stageLabel": "准入校验",
                    "reason": "EXTENSION_MISMATCH",
                    "message": "文件内容与扩展名 .pdf 不符，无法识别真实格式",
                    "hint": "",
                    "codes": ["EXTENSION_MISMATCH"],
                },
            }
        )
    )

    body = client.get("/documents/doc-abc/diagnosis", headers=_HEADERS).json()
    assert body["stage"] == "admission"
    assert body["suggestions"]
    assert any("另存为" in s for s in body["suggestions"])


def test_engine_unavailable_names_the_missing_config():
    """引擎未配置 → 建议里要点名要补的配置项。"""
    client = _client_for(
        _doc(
            metadata={
                "parse_engine": "baidu",
                "failure_diagnostic": {
                    "stage": "parse",
                    "stageLabel": "引擎解析",
                    "reason": "parse",
                    "message": (
                        "BAIDU_API_KEY and BAIDU_SECRET_KEY are required for "
                        "the baidu engine (PaddleOCR-VL online API)"
                    ),
                    "hint": "",
                    "codes": [],
                },
            }
        )
    )

    body = client.get("/documents/doc-abc/diagnosis", headers=_HEADERS).json()
    assert body["stage"] == "parse"
    assert any("BAIDU_API_KEY" in s for s in body["suggestions"])


def test_no_diagnosis_means_available_is_false():
    """没诊断信息时 available=false，前端据此展示空态。"""
    client = _client_for(_doc())

    body = client.get("/documents/doc-abc/diagnosis", headers=_HEADERS).json()
    assert body["available"] is False
    assert body["stage"] is None
    assert body["suggestions"] == []


def test_unknown_document_is_404():
    resp = _client_for(None).get("/documents/doc-missing/diagnosis", headers=_HEADERS)
    assert resp.status_code == 404


def test_requires_auth():
    resp = _client_for(_doc()).get("/documents/doc-abc/diagnosis")
    assert resp.status_code in (401, 403)
