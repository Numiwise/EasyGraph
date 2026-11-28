#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
calibrate_gate_thresholds.py —— 准入闸门 / 保真闸门的**阈值校准工具**。

为什么需要这个脚本：
    闸门当前的阈值（覆盖率 60%/35%、乱码 5%/20%、结构差分 20%/40%、
    每页字符数 200）取自通用实践，**尚未按本项目的中文学科教辅语料校准**
    （见 docs/PROJECT_GUIDE.md 的「已知未完成」一节）。
    校准方法就是：标注一批样本 → 扫一遍候选阈值 → 用混淆矩阵与 F1 选出
    最优组合 → 写回 .env。

本脚本做四件事：
    1. 读样本清单 JSON（``path`` + 人工标注 ``label`` + 可选 ``markdown_path``）；
    2. 对每个样本跑准入闸门 + 保真闸门，采集**特征向量**；
    3. 输出每样本一行 JSONL（特征 + 标注 + 各阈值下的判定）；
    4. 扫描候选阈值组合，算混淆矩阵与 F1，推荐最优组合。

**源侧事实必须独立估算**：保真闸门要能发现「转换丢了内容」，源侧数字就
不能来自转换器自己的统计（两者同源时差分恒等，永远测不出丢失）。
因此本脚本对 DOCX 直接读 OOXML 包的 ``word/document.xml``，对 PDF 用
``pypdf`` 逐页 ``extract_text()``，**不复用** ``mdconv/converters.py`` 的
转换器产物（那是产物侧，不是源侧）。

用法：
    # 1) 生成一份样本清单模板
    python calibrate_gate_thresholds.py --make-template samples.json

    # 2) 跑校准（产出 JSONL + 推荐文件）
    python calibrate_gate_thresholds.py samples.json \
        --jsonl-out out/features.jsonl \
        --recommended-out out/recommended_thresholds.json

    # 3) 把推荐阈值写成 .env 片段（不碰真正的 .env）
    python calibrate_gate_thresholds.py samples.json --apply .env.calibration.out

标注语义：
    complete   —— 内容完整，可直接入库
    partial    —— 有缺失，但主体可用（仍算「内容可用」）
    garbled    —— 乱码（正类 = 不可用）
    unreadable —— 无法读取（正类 = 不可用）
正类定义为「内容可用」= complete 或 partial。
"""

from __future__ import annotations

import argparse
import json
import logging
import sys
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

# ---------------------------------------------------------------------------
# import 根目录处理
# ---------------------------------------------------------------------------
# `easygraph/lightrag/lightrag/` 是 Python 包根（即 `easygraph/lightrag/lightrag/lightrag/`
# 才是包目录）。本脚本位于 `easygraph/scripts/`，因此包根是本文件的上上级目录。
_SCRIPT_DIR = Path(__file__).resolve().parent
_PACKAGE_ROOT = _SCRIPT_DIR.parent / "lightrag" / "lightrag"
if str(_PACKAGE_ROOT) not in sys.path:
    sys.path.insert(0, str(_PACKAGE_ROOT))

from lightrag.parser.validate.fidelity import (
    SourceFacts,
    check_fidelity,
    count_formulas,
    count_headings,
    count_tables,
)
from lightrag.parser.validate.gate import check_admissibility
from lightrag.parser.validate.textquality import measure_text_quality

LOGGER = logging.getLogger("calibrate_gate_thresholds")

# ---------------------------------------------------------------------------
# 标签语义
# ---------------------------------------------------------------------------

#: 人工标注取值 → 正类（内容可用 = True / False）
LABEL_POSITIVE: dict[str, bool] = {
    "complete": True,
    "partial": True,
    "garbled": False,
    "unreadable": False,
}

#: 合法的标注值
VALID_LABELS = tuple(LABEL_POSITIVE)

# ---------------------------------------------------------------------------
# 候选阈值扫描空间
# ---------------------------------------------------------------------------

#: 覆盖率阈值候选（转换后字符量 / 原文字符量）。低于该值判为「内容缺失」。
COVERAGE_CANDIDATES: tuple[float, ...] = (0.20, 0.30, 0.35, 0.40, 0.50, 0.60, 0.70, 0.80)

#: 乱码率阈值候选（损坏字符 / 可判定字符）。
MOJIBAKE_CANDIDATES: tuple[float, ...] = (0.02, 0.05, 0.10, 0.15, 0.20, 0.30)

#: 每页字符数下限候选（低于该值判为「抽取过稀」）。
CHARS_PER_PAGE_CANDIDATES: tuple[int, ...] = (50, 100, 150, 200, 300, 500)

#: 当前代码里的默认阈值（用于对比「推荐 vs 现状」）
DEFAULT_COVERAGE_WARN = 0.60
DEFAULT_COVERAGE_FAIL = 0.35
DEFAULT_MOJIBAKE_WARN = 0.05
DEFAULT_MOJIBAKE_FAIL = 0.20
DEFAULT_CHARS_PER_PAGE = 200

# ---------------------------------------------------------------------------
# .env 变量名（与 validate 模块读取的变量一一对应）
# ---------------------------------------------------------------------------

ENV_COVERAGE_WARN = "DOC_FIDELITY_COVERAGE_WARN"
ENV_COVERAGE_FAIL = "DOC_FIDELITY_COVERAGE_FAIL"
ENV_STRUCTURE_WARN = "DOC_FIDELITY_STRUCTURE_WARN"
ENV_STRUCTURE_FAIL = "DOC_FIDELITY_STRUCTURE_FAIL"
ENV_MOJIBAKE_WARN = "DOC_MOJIBAKE_WARN"
ENV_MOJIBAKE_FAIL = "DOC_MOJIBAKE_FAIL"
ENV_MIN_CHARS_PER_PAGE = "DOC_GATE_MIN_CHARS_PER_PAGE"


# ---------------------------------------------------------------------------
# 样本清单
# ---------------------------------------------------------------------------


@dataclass
class Sample:
    """一个待校准的样本。"""

    path: Path
    label: str
    markdown_path: Path | None = None
    note: str = ""

    @property
    def is_positive(self) -> bool:
        """正类 = 「内容可用」（complete / partial）。"""
        return LABEL_POSITIVE[self.label]


def load_samples(manifest_path: Path) -> list[Sample]:
    """读样本清单 JSON。

    支持两种形态：
      - 顶层是数组：``[{"path": ..., "label": ...}, ...]``
      - 顶层是对象且带 ``samples`` 键：``{"samples": [...]}``
    """
    raw = json.loads(manifest_path.read_text(encoding="utf-8"))
    if isinstance(raw, dict):
        raw = raw.get("samples") or []
    if not isinstance(raw, list):
        raise ValueError(f"样本清单格式错误（应为数组）：{manifest_path}")

    base = manifest_path.parent
    samples: list[Sample] = []
    for index, item in enumerate(raw):
        if not isinstance(item, dict):
            raise ValueError(f"样本 #{index} 不是对象：{item!r}")
        path_value = item.get("path")
        if not path_value:
            raise ValueError(f"样本 #{index} 缺少 path 字段")
        label = str(item.get("label") or "").strip().lower()
        if label not in LABEL_POSITIVE:
            raise ValueError(
                f"样本 #{index} 的 label={label!r} 非法，"
                f"可选值：{', '.join(VALID_LABELS)}"
            )
        md_value = item.get("markdown_path")
        samples.append(
            Sample(
                path=_resolve(base, path_value),
                label=label,
                markdown_path=_resolve(base, md_value) if md_value else None,
                note=str(item.get("note") or ""),
            )
        )
    return samples


def _resolve(base: Path, value: str | Path) -> Path:
    """相对路径按清单文件所在目录解析，绝对路径原样返回。"""
    path = Path(value)
    return path if path.is_absolute() else (base / path)


# ---------------------------------------------------------------------------
# 源侧事实（独立估算，不复用转换器产物）
# ---------------------------------------------------------------------------

_W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
_M_NS = "http://schemas.openxmlformats.org/officeDocument/2006/math"

#: DOCX ``document.xml`` 的解压上限（防止 zip bomb）。
_MAX_DOCUMENT_XML_BYTES = 64 * 1024 * 1024


@dataclass
class SourceMeasurement:
    """源侧事实 + 源侧特征。"""

    facts: SourceFacts = field(default_factory=SourceFacts)
    page_count: int | None = None
    source_chars: int | None = None
    source_tables: int | None = None
    source_table_cells: int | None = None
    source_formulas: int | None = None
    source_headings: int | None = None
    #: 源侧抽出的原文（文本类 / PDF 有；DOCX 没有统一纯文本，故为空）。
    #: 用于在没有 markdown_path 时仍能测出乱码率。
    text: str = ""
    error: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "page_count": self.page_count,
            "source_chars": self.source_chars,
            "source_tables": self.source_tables,
            "source_table_cells": self.source_table_cells,
            "source_formulas": self.source_formulas,
            "source_headings": self.source_headings,
            "error": self.error,
        }


def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def measure_source(path: Path) -> SourceMeasurement:
    """**独立**测量源文件自身的事实。

    源侧数字必须来自源文件本身（它的文字层 / 它的 XML 树），而不是转换器
    的统计 —— 两者同源时差分恒等，永远测不出丢失。

    支持的格式：
      - ``pdf``  —— ``pypdf`` 逐页 ``extract_text()``
      - ``docx`` —— ``zipfile`` 读 ``word/document.xml``，统计 ``w:t`` 字符、
        表格 cell 数、OMML 公式数、大纲级别标题数
      - ``md`` / ``txt`` —— 直接按 UTF-8 文本统计
    其它格式（如 ``pptx`` / ``xlsx``）本轮不估源侧事实（记为不可判定）。
    """
    suffix = path.suffix.lower().lstrip(".")
    try:
        if suffix == "pdf":
            return _measure_pdf(path)
        if suffix == "docx":
            return _measure_docx(path)
        if suffix in ("md", "mdx", "txt", "csv", "html", "htm"):
            return _measure_text(path)
    except Exception as exc:  # 探针失败不是致命错误：记下来即可
        return SourceMeasurement(error=f"{type(exc).__name__}: {exc}")
    return SourceMeasurement(error=f"暂不支持 .{suffix} 的源侧独立统计")


def _measure_text(path: Path) -> SourceMeasurement:
    """Markdown / 纯文本：源侧就是文本本身。"""
    text = path.read_text(encoding="utf-8-sig", errors="replace")
    tables, cells = count_tables(text)
    return SourceMeasurement(
        facts=SourceFacts(
            page_count=None,
            source_chars=len(text),
            source_tables=tables,
            source_table_cells=cells,
            source_formulas=count_formulas(text),
            source_headings=count_headings(text),
            # Markdown 既是源又是产物，结构差分没有意义 —— 标为不可比。
            comparable={
                "table_cells": False,
                "formulas": False,
                "headings": False,
            },
        ),
        page_count=None,
        source_chars=len(text),
        source_tables=tables,
        source_table_cells=cells,
        source_formulas=count_formulas(text),
        source_headings=count_headings(text),
        text=text,
    )


def _measure_pdf(path: Path) -> SourceMeasurement:
    """PDF：用 pypdf 逐页抽文本，独立统计源侧字符量与页数。"""
    from pypdf import PdfReader

    reader = PdfReader(str(path))
    if reader.is_encrypted:
        try:
            reader.decrypt("")
        except Exception:
            # 解密失败不致命：后续逐页取文本会得到空串，闸门据此判为
            # 「无文本层」，比直接抛异常更贴近实际语义。
            LOGGER.debug("PDF %s 解密失败，按未解密继续测量", path)
    page_count = len(reader.pages)
    total = 0
    text_pages = 0
    parts: list[str] = []
    for page in reader.pages:
        try:
            text = page.extract_text() or ""
        except Exception:
            text = ""
        if text.strip():
            text_pages += 1
            total += len(text)
            parts.append(text)
    return SourceMeasurement(
        facts=SourceFacts(
            page_count=page_count,
            source_chars=total,
            text_pages=frozenset(range(1, page_count + 1)) if text_pages else frozenset(),
        ),
        page_count=page_count,
        source_chars=total,
        text="\n".join(parts),
    )


def _measure_docx(path: Path) -> SourceMeasurement:
    """DOCX：直接读 OOXML 包的 ``word/document.xml``，独立统计源侧事实。"""
    try:
        from lxml import etree
    except ImportError:
        return SourceMeasurement(error="lxml 不可用，无法独立统计 DOCX 源侧事实")

    with zipfile.ZipFile(path) as archive:
        try:
            info = archive.getinfo("word/document.xml")
        except KeyError:
            return SourceMeasurement(error="DOCX 缺少 word/document.xml")
        if info.file_size > _MAX_DOCUMENT_XML_BYTES:
            return SourceMeasurement(error="word/document.xml 过大，跳过源侧统计")
        xml = archive.read("word/document.xml")

    try:
        root = etree.fromstring(xml)
    except etree.XMLSyntaxError as exc:
        return SourceMeasurement(error=f"document.xml 解析失败：{exc}")

    source_chars = 0
    source_tables = 0
    source_table_cells = 0
    source_formulas = 0
    source_headings = 0

    for element in root.iter():
        tag = _local(element.tag)
        if tag == "t":
            source_chars += len(element.text or "")
        elif tag == "tbl":
            source_tables += 1
            for row in element.findall(f"{{{_W_NS}}}tr"):
                # 物理 cell：一个 gridSpan 合并后的 cell 仍是一个 ``w:tc``。
                source_table_cells += len(row.findall(f"{{{_W_NS}}}tc"))
        elif tag in ("oMath", "oMathPara"):
            source_formulas += 1
        elif tag == "p" and _paragraph_is_heading(element):
            source_headings += 1

    return SourceMeasurement(
        facts=SourceFacts(
            page_count=None,
            source_chars=source_chars,
            source_tables=source_tables,
            source_table_cells=source_table_cells,
            source_formulas=source_formulas,
            source_headings=source_headings,
        ),
        page_count=None,
        source_chars=source_chars,
        source_tables=source_tables,
        source_table_cells=source_table_cells,
        source_formulas=source_formulas,
        source_headings=source_headings,
    )


def _paragraph_is_heading(paragraph: Any) -> bool:
    """段落是否带大纲级别（Word 自己的标题模型）。"""
    pPr = paragraph.find(f"{{{_W_NS}}}pPr")
    if pPr is None:
        return False
    outline = pPr.find(f"{{{_W_NS}}}outlineLvl")
    if outline is None:
        return False
    raw = outline.get(f"{{{_W_NS}}}val")
    try:
        level = int(raw)
    except (TypeError, ValueError):
        return False
    return 0 <= level <= 9


# ---------------------------------------------------------------------------
# 特征向量
# ---------------------------------------------------------------------------

#: 空产物比例 = 1 - 正文长度 / 源侧字符量（不可判定时为 None）
def _empty_ratio(product_chars: int | None, source_chars: int | None) -> float | None:
    if product_chars is None or not source_chars:
        return None
    return max(0.0, 1.0 - product_chars / source_chars)


def _chars_per_page(total_chars: int | None, page_count: int | None) -> float | None:
    if total_chars is None or not page_count or page_count <= 0:
        return None
    return total_chars / page_count


@dataclass
class SampleFeatures:
    """一个样本的特征向量 + 闸门判定。"""

    sample: Sample
    features: dict[str, Any] = field(default_factory=dict)
    admission: dict[str, Any] = field(default_factory=dict)
    fidelity: dict[str, Any] = field(default_factory=dict)
    error: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "path": str(self.sample.path),
            "markdown_path": (
                str(self.sample.markdown_path) if self.sample.markdown_path else None
            ),
            "label": self.sample.label,
            "is_positive": self.sample.is_positive,
            "note": self.sample.note,
            "features": self.features,
            "admission": self.admission,
            "fidelity": self.fidelity,
            "error": self.error,
        }


def collect_sample(sample: Sample) -> SampleFeatures:
    """跑两个闸门并采集特征。"""
    result = SampleFeatures(sample=sample)

    if not sample.path.is_file():
        result.error = f"源文件不存在：{sample.path}"
        result.features = {"readable": False}
        return result

    try:
        data = sample.path.read_bytes()
    except OSError as exc:
        result.error = f"源文件读取失败：{exc}"
        result.features = {"readable": False}
        return result

    # ---- 准入闸门（读文件字节）------------------------------------------
    admission = check_admissibility(data, sample.path.name)
    result.admission = admission.to_dict()
    admission_metrics = admission.metrics or {}

    # ---- 源侧事实（独立估算）--------------------------------------------
    source = measure_source(sample.path)

    # ---- 保真闸门（有 markdown_path 才跑）--------------------------------
    markdown_text = ""
    fidelity_payload: dict[str, Any] = {"ran": False}
    if sample.markdown_path is not None:
        try:
            markdown_text = sample.markdown_path.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError) as exc:
            fidelity_payload = {"ran": False, "error": f"Markdown 读取失败：{exc}"}
            markdown_text = ""
        if markdown_text:
            fidelity = check_fidelity(markdown_text, source.facts)
            fidelity_payload = fidelity.to_dict()
            fidelity_payload["ran"] = True
            fidelity_payload["source_facts"] = source.to_dict()
    result.fidelity = fidelity_payload

    # ---- 特征向量 --------------------------------------------------------
    # 没有 markdown_path 时，产品侧退化为「源侧自身」—— 文本类源文件
    # （md/txt）此时源即产物；PDF 则只能用源侧抽出的文字衡量乱码率。
    if markdown_text:
        quality = measure_text_quality(markdown_text)
        product_chars = len(markdown_text)
        measured_text = markdown_text
    else:
        quality = measure_text_quality(source.text)
        product_chars = source.source_chars
        measured_text = source.text

    coverage = None
    if product_chars is not None and source.source_chars:
        coverage = min(product_chars / source.source_chars, 1.0)

    tables, cells = count_tables(markdown_text or source.text)
    formulas = count_formulas(markdown_text or source.text)
    headings = count_headings(markdown_text or source.text)

    page_count = admission_metrics.get("page_count") or source.page_count
    char_count = admission_metrics.get("char_count")
    if char_count is None:
        char_count = source.source_chars

    result.features = {
        "size_bytes": len(data),
        "suffix": sample.path.suffix.lower().lstrip("."),
        "page_count": page_count,
        "char_count": char_count,
        "chars_per_page": _chars_per_page(char_count, page_count),
        "source_chars": source.source_chars,
        "source_page_count": source.page_count,
        "source_tables": source.source_tables,
        "source_table_cells": source.source_table_cells,
        "source_formulas": source.source_formulas,
        "source_headings": source.source_headings,
        "product_chars": product_chars,
        "has_markdown": bool(markdown_text),
        "measured_text_chars": len(measured_text),
        "coverage_ratio": coverage,
        "empty_ratio": _empty_ratio(product_chars, source.source_chars),
        "mojibake_ratio": quality.mojibake_ratio,
        "control_ratio": quality.control_ratio,
        "cjk_ratio": quality.cjk_ratio,
        "replacement_chars": quality.replacement_chars,
        "pua_chars": quality.pua_chars,
        "tables": tables,
        "table_cells": cells,
        "formulas": formulas,
        "headings": headings,
        "admission_verdict": admission.verdict.value,
        "admission_needs_ocr": admission.needs_ocr,
        "fidelity_verdict": fidelity_payload.get("verdict"),
    }
    if source.error:
        result.features["source_error"] = source.error
    return result


# ---------------------------------------------------------------------------
# 阈值判定（可复现：与闸门同规则，但阈值由扫描器控制）
# ---------------------------------------------------------------------------


def judge(
    features: dict[str, Any],
    *,
    coverage_threshold: float,
    mojibake_threshold: float,
    chars_per_page_threshold: int,
) -> bool:
    """按给定阈值判定「内容是否可用」。

    规则与闸门保持一致（覆盖不足 / 乱码超限 / 每页字符过稀 三者任一即不可用），
    另加一条准入否决：源文件本身读不了（准入 REJECT）时直接判不可用。

    返回 ``True`` 表示「内容可用」（正类）。
    """
    if features.get("admission_verdict") == "reject":
        return False

    measured = features.get("measured_text_chars")
    if not measured:
        # 既没有转换产物、源侧也抽不出文字 —— 不可能是「内容可用」。
        return False

    coverage = features.get("coverage_ratio")
    if coverage is not None and coverage < coverage_threshold:
        return False

    mojibake = features.get("mojibake_ratio")
    if mojibake is not None and mojibake >= mojibake_threshold:
        return False

    chars_per_page = features.get("chars_per_page")
    return not (
        chars_per_page is not None and chars_per_page < chars_per_page_threshold
    )


# ---------------------------------------------------------------------------
# 混淆矩阵与 F1
# ---------------------------------------------------------------------------


@dataclass
class Confusion:
    """混淆矩阵（正类 = 内容可用）。"""

    tp: int = 0
    fp: int = 0
    fn: int = 0
    tn: int = 0

    @property
    def precision(self) -> float:
        denom = self.tp + self.fp
        return self.tp / denom if denom else 0.0

    @property
    def recall(self) -> float:
        denom = self.tp + self.fn
        return self.tp / denom if denom else 0.0

    @property
    def f1(self) -> float:
        p, r = self.precision, self.recall
        return 2 * p * r / (p + r) if (p + r) else 0.0

    @property
    def accuracy(self) -> float:
        total = self.tp + self.fp + self.fn + self.tn
        return (self.tp + self.tn) / total if total else 0.0

    def to_dict(self) -> dict[str, Any]:
        return {
            "tp": self.tp,
            "fp": self.fp,
            "fn": self.fn,
            "tn": self.tn,
            "precision": round(self.precision, 4),
            "recall": round(self.recall, 4),
            "f1": round(self.f1, 4),
            "accuracy": round(self.accuracy, 4),
        }


def evaluate(
    rows: list[SampleFeatures],
    *,
    coverage_threshold: float,
    mojibake_threshold: float,
    chars_per_page_threshold: int,
) -> Confusion:
    """在一组阈值下评估混淆矩阵。"""
    matrix = Confusion()
    for row in rows:
        truth = row.sample.is_positive
        predicted = judge(
            row.features,
            coverage_threshold=coverage_threshold,
            mojibake_threshold=mojibake_threshold,
            chars_per_page_threshold=chars_per_page_threshold,
        )
        if truth and predicted:
            matrix.tp += 1
        elif not truth and predicted:
            matrix.fp += 1
        elif truth and not predicted:
            matrix.fn += 1
        else:
            matrix.tn += 1
    return matrix


@dataclass
class ScanResult:
    """一次阈值扫描的产物。"""

    threshold: dict[str, Any]
    confusion: Confusion

    def to_dict(self) -> dict[str, Any]:
        return {
            "thresholds": self.threshold,
            "confusion": self.confusion.to_dict(),
        }


def _derive_coverage_warn(fail_value: float) -> float:
    """覆盖率：warn 必须**高于** fail（覆盖率越低越糟）。

    间隔沿用项目现有约定（fail 0.35 → warn 0.60，即 +0.25）；上限 1.0，
    因为 ``fidelity._env_ratio`` 对越界值会直接回落到默认值，把推荐值
    静默吃掉。
    """
    return round(min(fail_value + 0.25, 1.0), 4)


def _derive_mojibake_warn(fail_value: float) -> float:
    """乱码率：warn 必须**低于** fail（乱码越多越糟）。

    比例沿用项目现有约定（fail 0.20 → warn 0.05，即 fail/4）。
    """
    return round(max(fail_value / 4.0, 0.0), 4)


def scan_thresholds(
    rows: list[SampleFeatures],
    *,
    coverage_candidates: tuple[float, ...],
    mojibake_candidates: tuple[float, ...],
    chars_per_page_candidates: tuple[int, ...],
) -> list[ScanResult]:
    """全量扫描候选阈值组合。"""
    results: list[ScanResult] = []
    for coverage in coverage_candidates:
        for mojibake in mojibake_candidates:
            for cpp in chars_per_page_candidates:
                matrix = evaluate(
                    rows,
                    coverage_threshold=coverage,
                    mojibake_threshold=mojibake,
                    chars_per_page_threshold=cpp,
                )
                results.append(
                    ScanResult(
                        threshold={
                            "coverage_fail": coverage,
                            "coverage_warn": _derive_coverage_warn(coverage),
                            "mojibake_fail": mojibake,
                            "mojibake_warn": _derive_mojibake_warn(mojibake),
                            "min_chars_per_page": cpp,
                        },
                        confusion=matrix,
                    )
                )
    # F1 降序；同分时取更保守（阈值更严）的一组。
    results.sort(
        key=lambda item: (
            -item.confusion.f1,
            -item.threshold["coverage_fail"],
            -item.threshold["min_chars_per_page"],
        )
    )
    return results


# ---------------------------------------------------------------------------
# 输出
# ---------------------------------------------------------------------------


def write_jsonl(rows: list[SampleFeatures], out_path: Path) -> None:
    """每样本一行 JSONL。"""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with out_path.open("w", encoding="utf-8", newline="\n") as fh:
        for row in rows:
            fh.write(json.dumps(row.to_dict(), ensure_ascii=False) + "\n")


def build_recommendation(
    rows: list[SampleFeatures],
    scan: list[ScanResult],
) -> dict[str, Any]:
    """组装推荐结果（含与现状默认值的对比）。"""
    best = scan[0]
    baseline = evaluate(
        rows,
        coverage_threshold=DEFAULT_COVERAGE_FAIL,
        mojibake_threshold=DEFAULT_MOJIBAKE_FAIL,
        chars_per_page_threshold=DEFAULT_CHARS_PER_PAGE,
    )
    per_axis: dict[str, list[dict[str, Any]]] = {
        "coverage_fail": [],
        "mojibake_fail": [],
        "min_chars_per_page": [],
    }
    axis_values = {
        "coverage_fail": COVERAGE_CANDIDATES,
        "mojibake_fail": MOJIBAKE_CANDIDATES,
        "min_chars_per_page": CHARS_PER_PAGE_CANDIDATES,
    }
    for axis, values in axis_values.items():
        for value in values:
            kwargs = {
                "coverage_threshold": DEFAULT_COVERAGE_FAIL,
                "mojibake_threshold": DEFAULT_MOJIBAKE_FAIL,
                "chars_per_page_threshold": DEFAULT_CHARS_PER_PAGE,
            }
            if axis == "coverage_fail":
                kwargs["coverage_threshold"] = value
            elif axis == "mojibake_fail":
                kwargs["mojibake_threshold"] = value
            else:
                kwargs["chars_per_page_threshold"] = value
            matrix = evaluate(rows, **kwargs)
            per_axis[axis].append({"value": value, **matrix.to_dict()})

    label_counts: dict[str, int] = {}
    for row in rows:
        label_counts[row.sample.label] = label_counts.get(row.sample.label, 0) + 1

    return {
        "generated_at": _now_iso(),
        "sample_count": len(rows),
        "label_distribution": label_counts,
        "positive_definition": "complete + partial（内容可用）",
        "recommended": best.threshold,
        "recommended_evaluation": best.confusion.to_dict(),
        "current_defaults": {
            "coverage_fail": DEFAULT_COVERAGE_FAIL,
            "coverage_warn": DEFAULT_COVERAGE_WARN,
            "mojibake_fail": DEFAULT_MOJIBAKE_FAIL,
            "mojibake_warn": DEFAULT_MOJIBAKE_WARN,
            "min_chars_per_page": DEFAULT_CHARS_PER_PAGE,
        },
        "current_defaults_evaluation": baseline.to_dict(),
        "f1_delta_vs_defaults": round(best.confusion.f1 - baseline.f1, 4),
        "per_axis_scan": per_axis,
        "top_combinations": [item.to_dict() for item in scan[:10]],
        "env_fragment": render_env_fragment(best.threshold),
        "notes": [
            "本结果基于人工标注样本，仅对样本分布内的语料成立；",
            "上线前建议用下游答对率增量再验证一次闸门真的有用。",
        ],
    }


def _now_iso() -> str:
    from datetime import datetime, timezone

    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def render_env_fragment(threshold: dict[str, Any]) -> str:
    """把推荐阈值渲染成 .env 片段文本（**不直接写 .env**）。"""
    return "\n".join(
        [
            "# ---- 闸门阈值校准结果（由 calibrate_gate_thresholds.py 生成）----",
            "# 覆盖率阈值：转换后字符量 / 原文字符量 低于该值判为内容缺失",
            f"{ENV_COVERAGE_WARN}={threshold['coverage_warn']}",
            f"{ENV_COVERAGE_FAIL}={threshold['coverage_fail']}",
            f"{ENV_MOJIBAKE_WARN}={threshold['mojibake_warn']}",
            f"{ENV_MOJIBAKE_FAIL}={threshold['mojibake_fail']}",
            f"{ENV_MIN_CHARS_PER_PAGE}={threshold['min_chars_per_page']}",
            "# 结构差分阈值本轮未参与扫描，沿用现有默认值",
            f"{ENV_STRUCTURE_WARN}=0.20",
            f"{ENV_STRUCTURE_FAIL}=0.40",
        ]
    )


def write_recommended(payload: dict[str, Any], out_path: Path) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )


def apply_env_fragment(payload: dict[str, Any], out_path: Path) -> None:
    """把推荐阈值写进一份 .env 片段文件。

    **绝不修改真正的 .env** —— 目标路径由用户显式指定。
    """
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(
        "# 由 calibrate_gate_thresholds.py --apply 生成；请人工审阅后再合入 .env\n"
        + payload["env_fragment"]
        + "\n",
        encoding="utf-8",
    )


# ---------------------------------------------------------------------------
# 模板
# ---------------------------------------------------------------------------


def write_template(out_path: Path, demo_dir: Path | None) -> None:
    """生成一份样本清单模板。"""
    items: list[dict[str, Any]] = []
    if demo_dir is not None and demo_dir.is_dir():
        for md_file in sorted(demo_dir.glob("*.md"))[:3]:
            items.append(
                {
                    "path": str(md_file),
                    "label": "complete",
                    "markdown_path": str(md_file),
                    "note": "示例：把 label 改成人工标注的实际情况",
                }
            )
    if not items:
        items = [
            {
                "path": "./samples/sample.pdf",
                "label": "complete",
                "markdown_path": "./samples/sample.md",
                "note": "label 可选 complete / partial / garbled / unreadable",
            }
        ]
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(
        json.dumps({"samples": items}, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="calibrate_gate_thresholds",
        description=(
            "闸门阈值校准工具：跑一批人工标注样本 → 采集特征 → 扫描候选阈值 → "
            "用混淆矩阵与 F1 推荐最优阈值组合。"
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "示例：\n"
            "  python calibrate_gate_thresholds.py --make-template samples.json\n"
            "  python calibrate_gate_thresholds.py samples.json --apply .env.calibration.out\n"
        ),
    )
    parser.add_argument(
        "manifest",
        nargs="?",
        type=Path,
        help="样本清单 JSON（数组，或含 samples 键的对象）",
    )
    parser.add_argument(
        "--make-template",
        type=Path,
        metavar="PATH",
        help="生成样本清单模板到该路径并退出",
    )
    parser.add_argument(
        "--demo-dir",
        type=Path,
        default=None,
        help="模板里列出的示例目录（默认取仓库内 easygraph/data/demo/university-physics）",
    )
    parser.add_argument(
        "--jsonl-out",
        type=Path,
        default=None,
        metavar="PATH",
        help="特征 JSONL 输出路径（默认与推荐文件同目录的 features.jsonl）",
    )
    parser.add_argument(
        "--recommended-out",
        type=Path,
        default=None,
        metavar="PATH",
        help="推荐阈值 JSON 输出路径（默认与 JSONL 同目录的 recommended_thresholds.json）",
    )
    parser.add_argument(
        "--apply",
        type=Path,
        default=None,
        metavar="PATH",
        help="把推荐阈值写进该 .env 片段文件（不会修改真正的 .env）",
    )
    parser.add_argument(
        "--coverage-values",
        type=str,
        default=None,
        help="覆盖率候选阈值，逗号分隔（默认 0.2,0.3,0.35,0.4,0.5,0.6,0.7,0.8）",
    )
    parser.add_argument(
        "--mojibake-values",
        type=str,
        default=None,
        help="乱码率候选阈值，逗号分隔（默认 0.02,0.05,0.1,0.15,0.2,0.3）",
    )
    parser.add_argument(
        "--chars-per-page-values",
        type=str,
        default=None,
        help="每页字符数候选阈值，逗号分隔（默认 50,100,150,200,300,500）",
    )
    parser.add_argument(
        "--log-level",
        default="INFO",
        help="日志级别（默认 INFO）",
    )
    return parser


def _parse_float_list(raw: str | None, fallback: tuple[float, ...]) -> tuple[float, ...]:
    if not raw:
        return fallback
    values = []
    for token in raw.split(","):
        token = token.strip()
        if not token:
            continue
        try:
            values.append(float(token))
        except ValueError:
            raise SystemExit(f"非法的阈值候选值：{token!r}")
    return tuple(values) or fallback


def _parse_int_list(raw: str | None, fallback: tuple[int, ...]) -> tuple[int, ...]:
    if not raw:
        return fallback
    values = []
    for token in raw.split(","):
        token = token.strip()
        if not token:
            continue
        try:
            values.append(int(token))
        except ValueError:
            raise SystemExit(f"非法的阈值候选值：{token!r}")
    return tuple(values) or fallback


def _default_demo_dir() -> Path:
    return _SCRIPT_DIR.parent / "data" / "demo" / "university-physics"


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    logging.basicConfig(
        level=getattr(logging, str(args.log_level).upper(), logging.INFO),
        format="%(levelname)s %(message)s",
    )

    if args.make_template:
        demo_dir = args.demo_dir or _default_demo_dir()
        write_template(args.make_template, demo_dir)
        LOGGER.info("样本清单模板已写入：%s", args.make_template)
        return 0

    if not args.manifest:
        LOGGER.error("缺少样本清单路径；可用 --make-template 生成一份模板")
        return 2
    if not args.manifest.is_file():
        LOGGER.error("样本清单不存在：%s", args.manifest)
        return 2

    try:
        samples = load_samples(args.manifest)
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        LOGGER.error("样本清单读取失败：%s", exc)
        return 2

    if not samples:
        LOGGER.error("样本清单为空：%s", args.manifest)
        return 2

    LOGGER.info("开始采集特征，共 %d 个样本…", len(samples))
    rows: list[SampleFeatures] = []
    for index, sample in enumerate(samples, start=1):
        row = collect_sample(sample)
        rows.append(row)
        LOGGER.info(
            "[%d/%d] %s（label=%s）→ 准入=%s 保真=%s%s",
            index,
            len(samples),
            sample.path.name,
            sample.label,
            row.features.get("admission_verdict", "-"),
            row.fidelity.get("verdict", "-"),
            f" 错误：{row.error}" if row.error else "",
        )

    jsonl_out = args.jsonl_out
    recommended_out = args.recommended_out
    if jsonl_out is None and recommended_out is None and args.apply is None:
        jsonl_out = args.manifest.parent / "features.jsonl"
        recommended_out = args.manifest.parent / "recommended_thresholds.json"
    elif recommended_out is None:
        recommended_out = (jsonl_out or args.manifest).parent / "recommended_thresholds.json"
    elif jsonl_out is None:
        jsonl_out = recommended_out.parent / "features.jsonl"

    if jsonl_out is not None:
        write_jsonl(rows, jsonl_out)
        LOGGER.info("特征 JSONL 已写入：%s", jsonl_out)

    coverage_values = _parse_float_list(args.coverage_values, COVERAGE_CANDIDATES)
    mojibake_values = _parse_float_list(args.mojibake_values, MOJIBAKE_CANDIDATES)
    cpp_values = _parse_int_list(args.chars_per_page_values, CHARS_PER_PAGE_CANDIDATES)

    scan = scan_thresholds(
        rows,
        coverage_candidates=coverage_values,
        mojibake_candidates=mojibake_values,
        chars_per_page_candidates=cpp_values,
    )
    payload = build_recommendation(rows, scan)

    if recommended_out is not None:
        write_recommended(payload, recommended_out)
        LOGGER.info("推荐阈值已写入：%s", recommended_out)

    if args.apply is not None:
        apply_env_fragment(payload, args.apply)
        LOGGER.info(".env 片段已写入：%s（未修改真正的 .env）", args.apply)

    best = payload["recommended"]
    base = payload["current_defaults_evaluation"]
    LOGGER.info(
        "推荐：coverage_fail=%s mojibake_fail=%s min_chars_per_page=%s → F1=%.4f"
        "（现状默认 F1=%.4f，Δ=%+.4f）",
        best["coverage_fail"],
        best["mojibake_fail"],
        best["min_chars_per_page"],
        payload["recommended_evaluation"]["f1"],
        base["f1"],
        payload["f1_delta_vs_defaults"],
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
