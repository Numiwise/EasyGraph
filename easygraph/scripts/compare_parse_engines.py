#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
compare_parse_engines.py —— 双格式入库的**对照实验**脚本。

要回答的问题：同一份文档，分别交给不同解析引擎（默认 ``baidu`` /
``docling``），**哪个引擎保留的信息更多**？对照只做「解析与转换层」——
不做 LLM 抽取（那一步受模型与额度影响，会把对照的变量污染掉）。

对照怎么跑：
    1. 把源文档复制到临时工作目录，命名为 ``<stem>.[<engine>].<suffix>``，
       走项目真实的**文件名提示语法**（``LIGHTRAG_PARSER`` 的
       ``x.[baidu].pdf`` 形式），并用 ``resolve_parser_directives`` 验证
       路由确实落到目标引擎；
    2. 调用该引擎的解析器（``download_into`` 拉原始包 → ``build_ir``
       构造 IR），拿到该引擎自己产出的结构化结果；
    3. 从 IR 侧量**产品事实**（字符数 / 表格数 / 表格单元格数 / 公式数 /
       标题数 / 页数），同时把引擎自带的 Markdown 孪生渲染也量一遍做旁证。

**不可达 / 未配置不会让脚本失败**：某个引擎缺凭证（如 ``BAIDU_API_KEY``
缺失）或服务不可达时，记为 ``skipped`` 并写明原因，其余引擎照常跑。

用法：
    python compare_parse_engines.py 某文档.pdf --out report.json
    python compare_parse_engines.py 某文档.pdf --engines baidu docling --out report.json
    python compare_parse_engines.py 某文档.pdf --engines baidu --out report.json --keep-workdir
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import shutil
import sys
import tempfile
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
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

from lightrag.parser.registry import (
    engine_endpoint_configured,
    engine_endpoint_requirement,
    get_parser,
    suffix_capabilities,
)

LOGGER = logging.getLogger("compare_parse_engines")

#: 默认对照的引擎。
DEFAULT_ENGINES: tuple[str, ...] = ("baidu", "docling")

#: 参与「谁保留更多信息」结论的核心指标（越大越好）。
_CORE_METRICS: tuple[str, ...] = (
    "chars",
    "tables",
    "table_cells",
    "formulas",
    "headings",
)


# ---------------------------------------------------------------------------
# 结果容器
# ---------------------------------------------------------------------------


@dataclass
class EngineResult:
    """一个引擎的对照结果。"""

    engine: str
    status: str = "ok"  # ok / skipped
    reason_kind: str = ""
    reason: str = ""
    duration_seconds: float = 0.0
    metrics: dict[str, Any] = field(default_factory=dict)
    markdown_twin: dict[str, Any] = field(default_factory=dict)
    work_dir: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "engine": self.engine,
            "status": self.status,
            "reason_kind": self.reason_kind,
            "reason": self.reason,
            "duration_seconds": round(self.duration_seconds, 2),
            "metrics": self.metrics,
            "markdown_twin": self.markdown_twin,
            "work_dir": self.work_dir,
        }


# ---------------------------------------------------------------------------
# 源侧参考（独立测量，用于判断引擎是否把内容抽薄了）
# ---------------------------------------------------------------------------


def measure_source_reference(path: Path) -> dict[str, Any]:
    """独立测量源文件自身的规模（页数 / 文本量）。

    这只是**参照系**：引擎产物的绝对字符数本身没有意义，只有相对源侧的
    留存比例才有意义。PDF 用 ``pypdf`` 逐页抽文本；其它格式只记文件大小。
    """
    reference: dict[str, Any] = {
        "suffix": path.suffix.lower().lstrip("."),
        "size_bytes": path.stat().st_size if path.is_file() else None,
        "page_count": None,
        "source_chars": None,
    }
    if reference["suffix"] != "pdf":
        return reference
    try:
        from pypdf import PdfReader

        reader = PdfReader(str(path))
        if reader.is_encrypted:
            try:
                reader.decrypt("")
            except Exception:
                return reference
        total = 0
        for page in reader.pages:
            try:
                total += len(page.extract_text() or "")
            except Exception:
                continue
        reference["page_count"] = len(reader.pages)
        reference["source_chars"] = total
    except Exception as exc:
        reference["error"] = f"{type(exc).__name__}: {exc}"
    return reference


# ---------------------------------------------------------------------------
# IR → 指标
# ---------------------------------------------------------------------------


def _page_anchors(ir: Any) -> set[int]:
    """从 IR 的位置信息里收集页码锚点。

    Baidu 的 ``page_num`` 与 Docling 的 ``prov.page_no`` 都是 1 起的页码，
    且都以 ``position.anchor`` 的形式落盘；因此这里取所有「看起来像页码」
    的锚点去重即可。
    """
    pages: set[int] = set()
    for block in getattr(ir, "blocks", []) or []:
        for position in getattr(block, "positions", []) or []:
            anchor = getattr(position, "anchor", None)
            if anchor is None:
                continue
            try:
                pages.add(int(anchor))
            except (TypeError, ValueError):
                continue
    return pages


def measure_ir(ir: Any) -> dict[str, Any]:
    """从 IR 测量产品侧事实。

    复用项目自己的 :func:`product_facts_from_ir` —— 它是保真闸门里
    「产物侧」的唯一口径，本脚本必须用同一口径，对照结论才有意义。
    """
    from lightrag.parser.validate.gate_runner import product_facts_from_ir

    facts = product_facts_from_ir(ir)
    blocks = list(getattr(ir, "blocks", []) or [])
    return {
        "chars": facts.chars,
        "tables": facts.tables,
        "table_cells": facts.table_cells,
        "formulas": facts.formulas,
        "headings": facts.headings,
        "pages": len(_page_anchors(ir)) or None,
        "blocks": len(blocks),
        "drawings": sum(len(getattr(b, "drawings", []) or []) for b in blocks),
    }


def measure_markdown_twin(markdown: str | None) -> dict[str, Any]:
    """量一下引擎自带的 Markdown 孪生渲染（旁证，非权威）。"""
    if not markdown:
        return {"available": False}
    from lightrag.parser.validate.fidelity import (
        count_formulas,
        count_headings,
        count_tables,
    )

    tables, cells = count_tables(markdown)
    return {
        "available": True,
        "chars": len(markdown),
        "tables": tables,
        "table_cells": cells,
        "formulas": count_formulas(markdown),
        "headings": count_headings(markdown),
    }


# ---------------------------------------------------------------------------
# 单引擎执行
# ---------------------------------------------------------------------------


def _canonical_name(source: Path) -> str:
    """去掉文件名提示后的规范名（``x.[baidu].pdf`` → ``x.pdf``）。"""
    from lightrag.parser.routing import canonicalize_parser_hinted_basename

    return canonicalize_parser_hinted_basename(source.name)


async def run_engine(
    engine: str,
    source: Path,
    work_root: Path,
    *,
    timeout_seconds: float,
) -> EngineResult:
    """跑一个引擎，产出它的对照结果（失败不抛，落到 ``skipped``）。"""
    result = EngineResult(engine=engine)
    started = time.monotonic()

    suffix = source.suffix.lower().lstrip(".")
    supported = suffix_capabilities(engine)
    if not supported:
        result.status = "skipped"
        result.reason_kind = "unknown_engine"
        result.reason = f"引擎 {engine!r} 未注册"
        return result
    if suffix not in supported:
        result.status = "skipped"
        result.reason_kind = "unsupported_suffix"
        result.reason = (
            f"引擎 {engine!r} 不支持 .{suffix or '<无扩展名>'} 文件"
            f"（支持：{', '.join(sorted(supported))}）"
        )
        return result

    # 端点凭证检查：缺凭证时明确记 skipped，而不是让网络调用抛一堆栈。
    requirement = engine_endpoint_requirement(engine)
    if requirement and not engine_endpoint_configured(engine):
        result.status = "skipped"
        result.reason_kind = "not_configured"
        result.reason = f"引擎 {engine!r} 未配置 {requirement}，已跳过"
        return result

    # 文件名提示语法：x.[engine].ext —— 走项目真实的路由解析验证一遍。
    canonical = _canonical_name(source)
    hinted_name = f"{Path(canonical).stem}.[{engine}].{suffix}"
    engine_dir = work_root / engine
    engine_dir.mkdir(parents=True, exist_ok=True)
    hinted_path = engine_dir / hinted_name
    shutil.copy2(source, hinted_path)
    result.work_dir = str(engine_dir)

    try:
        from lightrag.parser.routing import resolve_parser_directives

        directives = resolve_parser_directives(
            hinted_path, require_external_endpoint=False
        )
        if directives.engine != engine:
            result.status = "skipped"
            result.reason_kind = "routing_mismatch"
            result.reason = (
                f"文件名提示 {hinted_name!r} 解析到引擎 {directives.engine!r}，"
                f"与期望的 {engine!r} 不符"
            )
            return result
    except Exception as exc:
        result.status = "skipped"
        result.reason_kind = "routing_error"
        result.reason = f"文件名提示 {hinted_name!r} 解析失败：{exc}"
        return result

    # 取解析器实现（惰性 import 引擎包）。
    try:
        parser = get_parser(engine)
    except Exception as exc:
        result.status = "skipped"
        result.reason_kind = "engine_import_failed"
        result.reason = f"引擎 {engine!r} 的实现导入失败：{exc}"
        return result
    if parser is None:
        result.status = "skipped"
        result.reason_kind = "unknown_engine"
        result.reason = f"引擎 {engine!r} 未注册"
        return result

    # 外部引擎走「下载原始包 → 建 IR」这条路；本地引擎（native / legacy /
    # mdconv）产出的是 sidecar，不在本脚本的对照口径内，明确跳过而不是
    # 拿两套口径的数字硬比。
    if not hasattr(parser, "download_into") or not hasattr(parser, "build_ir"):
        result.status = "skipped"
        result.reason_kind = "not_external_engine"
        result.reason = (
            f"引擎 {engine!r} 是本地引擎（无 download_into / build_ir），"
            "不在本脚本的对照口径内，已跳过"
        )
        return result

    raw_dir = engine_dir / f"{canonical}{getattr(parser, 'raw_dir_suffix', '.raw')}"
    raw_dir.mkdir(parents=True, exist_ok=True)

    try:
        await asyncio.wait_for(
            parser.download_into(raw_dir, hinted_path, upload_name=canonical),
            timeout=timeout_seconds,
        )
    except TimeoutError:
        result.status = "skipped"
        result.reason_kind = "timeout"
        result.reason = f"引擎 {engine!r} 超时（>{timeout_seconds:.0f} 秒），已跳过"
        result.duration_seconds = time.monotonic() - started
        return result
    except Exception as exc:
        result.status = "skipped"
        result.reason_kind = "unreachable"
        result.reason = f"引擎 {engine!r} 不可达或解析失败：{type(exc).__name__}: {exc}"
        result.duration_seconds = time.monotonic() - started
        return result

    try:
        ir = parser.build_ir(raw_dir, canonical)
    except Exception as exc:
        result.status = "skipped"
        result.reason_kind = "ir_build_failed"
        result.reason = f"引擎 {engine!r} 的结果构建失败：{type(exc).__name__}: {exc}"
        result.duration_seconds = time.monotonic() - started
        return result

    result.metrics = measure_ir(ir)
    result.markdown_twin = measure_markdown_twin(_read_markdown_twin(raw_dir, canonical))
    result.duration_seconds = time.monotonic() - started
    result.status = "ok"
    return result


def _read_markdown_twin(raw_dir: Path, canonical: str) -> str | None:
    """读引擎自带的 Markdown 孪生渲染（两个引擎的命名规则一致）。"""
    candidates = [raw_dir / f"{Path(canonical).stem}.md"]
    candidates.extend(sorted(p for p in raw_dir.glob("*.md") if p.is_file()))
    for candidate in candidates:
        try:
            if candidate.is_file():
                return candidate.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError):
            continue
    return None


# ---------------------------------------------------------------------------
# 对比与结论
# ---------------------------------------------------------------------------


def _diff_rate(a: float | None, b: float | None) -> float | None:
    """两个值的差异率（相对较大值）。"""
    if a is None or b is None:
        return None
    larger = max(abs(a), abs(b))
    if larger == 0:
        return 0.0
    return abs(a - b) / larger


def compare_engines(
    results: dict[str, EngineResult],
    source_reference: dict[str, Any],
) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    """两两差异 + 「谁保留更多信息」的结论。"""
    ok = [name for name, item in results.items() if item.status == "ok"]
    diffs: list[dict[str, Any]] = []

    for index, left_name in enumerate(ok):
        for right_name in ok[index + 1 :]:
            left = results[left_name].metrics
            right = results[right_name].metrics
            metric_diffs: dict[str, Any] = {}
            for metric in (*_CORE_METRICS, "pages", "blocks"):
                left_value = left.get(metric)
                right_value = right.get(metric)
                metric_diffs[metric] = {
                    left_name: left_value,
                    right_name: right_value,
                    "delta": (
                        left_value - right_value
                        if isinstance(left_value, (int, float))
                        and isinstance(right_value, (int, float))
                        else None
                    ),
                    "diff_rate": _diff_rate(left_value, right_value),
                    "more": (
                        left_name
                        if isinstance(left_value, (int, float))
                        and isinstance(right_value, (int, float))
                        and left_value > right_value
                        else (
                            right_name
                            if isinstance(left_value, (int, float))
                            and isinstance(right_value, (int, float))
                            and right_value > left_value
                            else None
                        )
                    ),
                }
            diffs.append(
                {
                    "left": left_name,
                    "right": right_name,
                    "metrics": metric_diffs,
                    "body_length_diff_rate": metric_diffs["chars"]["diff_rate"],
                }
            )

    conclusion = _build_conclusion(results, ok, source_reference)
    return diffs, conclusion


def _build_conclusion(
    results: dict[str, EngineResult],
    ok: list[str],
    source_reference: dict[str, Any],
) -> dict[str, Any]:
    """给出「哪个引擎保留更多信息」的结论。

    判据是**逐指标归一化打分**而不是单一指标：字符多的引擎未必保住了
    表格与公式。每个指标按参与引擎中的最大值归一化，再取平均 —— 某个
    引擎在某个指标上独占第一时，它的优势才不会被另一个引擎的长文本淹没。
    """
    if not ok:
        return {
            "status": "no_comparison",
            "winner": None,
            "reason": "没有任何引擎成功产出结果，无法比较",
        }
    if len(ok) == 1:
        only = ok[0]
        return {
            "status": "single_engine",
            "winner": only,
            "reason": f"只有引擎 {only!r} 成功产出结果，无可对照项",
            "scores": {only: 1.0},
        }

    scores: dict[str, float] = {name: 0.0 for name in ok}
    for metric in _CORE_METRICS:
        values = {
            name: results[name].metrics.get(metric)
            for name in ok
            if isinstance(results[name].metrics.get(metric), (int, float))
        }
        if not values:
            continue
        best = max(values.values())
        if best <= 0:
            continue
        for name, value in values.items():
            scores[name] += value / best

    # 源侧留存比例：与源文本量比，才能回答「抽薄了多少」。
    source_chars = source_reference.get("source_chars")
    retention: dict[str, float | None] = {}
    for name in ok:
        chars = results[name].metrics.get("chars")
        if source_chars and isinstance(chars, int):
            retention[name] = min(chars / source_chars, 1.0)
        else:
            retention[name] = None

    total_metrics = len(_CORE_METRICS)
    final = {
        name: round(
            scores[name] / total_metrics
            + (0.2 * retention[name] if retention.get(name) is not None else 0.0),
            4,
        )
        for name in ok
    }
    winner = max(final, key=lambda name: final[name])

    reasons: list[str] = []
    for metric in _CORE_METRICS:
        values = {
            name: results[name].metrics.get(metric)
            for name in ok
            if isinstance(results[name].metrics.get(metric), (int, float))
        }
        if not values:
            continue
        best_name = max(values, key=lambda name: values[name])
        if sum(1 for value in values.values() if value == values[best_name]) == 1:
            reasons.append(
                f"{metric} 领先（{best_name}: {values[best_name]}，"
                f"其余 {', '.join(f'{k}={v}' for k, v in values.items() if k != best_name)}）"
            )
    if retention.get(winner) is not None:
        reasons.append(f"相对源侧文本量留存 {retention[winner]:.1%}")

    return {
        "status": "compared",
        "winner": winner,
        "reason": "；".join(reasons) if reasons else "各引擎核心指标持平",
        "scores": final,
        "retention_vs_source": {
            name: (round(value, 4) if value is not None else None)
            for name, value in retention.items()
        },
        "scoring_note": (
            "得分 = 核心指标归一化均值（chars/tables/table_cells/formulas/headings）"
            " + 0.2 × 相对源侧文本量的留存比例"
        ),
    }


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="compare_parse_engines",
        description=(
            "双格式入库对照实验：同一份文档分别交给多个解析引擎，比较它们在"
            "解析与转换层保留的信息量（字符数 / 表格 / 单元格 / 公式 / 标题 / 页数）。"
            "不跑 LLM 抽取。未配置或不可达的引擎记为 skipped，不影响其余引擎。"
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "示例：\n"
            "  python compare_parse_engines.py 某文档.pdf --out report.json\n"
            "  python compare_parse_engines.py 某文档.pdf --engines baidu docling --out report.json\n"
        ),
    )
    parser.add_argument("document", type=Path, help="待对照的源文档")
    parser.add_argument(
        "--engines",
        nargs="+",
        default=list(DEFAULT_ENGINES),
        help=f"参与对照的引擎名（默认 {' '.join(DEFAULT_ENGINES)}）",
    )
    parser.add_argument(
        "--out",
        type=Path,
        default=Path("compare_engines_report.json"),
        help="JSON 报告输出路径（默认 compare_engines_report.json）",
    )
    parser.add_argument(
        "--timeout",
        type=float,
        default=600.0,
        help="单个引擎的调用超时秒数（默认 600）",
    )
    parser.add_argument(
        "--work-dir",
        type=Path,
        default=None,
        help="工作目录（默认用临时目录；指定后会保留下来便于排查）",
    )
    parser.add_argument(
        "--keep-work-dir",
        action="store_true",
        help="保留临时工作目录（用于排查引擎产物）",
    )
    parser.add_argument(
        "--log-level",
        default="INFO",
        help="日志级别（默认 INFO）",
    )
    return parser


async def _run_all(
    engines: list[str],
    source: Path,
    work_root: Path,
    timeout_seconds: float,
) -> dict[str, EngineResult]:
    """逐个跑引擎（串行：外部引擎都是网络调用，串行更好读日志）。"""
    results: dict[str, EngineResult] = {}
    for engine in engines:
        LOGGER.info("开始对照引擎 %s …", engine)
        outcome = await run_engine(
            engine, source, work_root, timeout_seconds=timeout_seconds
        )
        results[engine] = outcome
        if outcome.status == "ok":
            LOGGER.info(
                "引擎 %s 完成：字符 %s / 表格 %s / 单元格 %s / 公式 %s / 标题 %s / 页 %s（%.1fs）",
                engine,
                outcome.metrics.get("chars"),
                outcome.metrics.get("tables"),
                outcome.metrics.get("table_cells"),
                outcome.metrics.get("formulas"),
                outcome.metrics.get("headings"),
                outcome.metrics.get("pages"),
                outcome.duration_seconds,
            )
        else:
            LOGGER.warning("引擎 %s 已跳过（%s）：%s", engine, outcome.reason_kind, outcome.reason)
    return results


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    logging.basicConfig(
        level=getattr(logging, str(args.log_level).upper(), logging.INFO),
        format="%(levelname)s %(message)s",
    )

    source = args.document
    if not source.is_file():
        LOGGER.error("源文档不存在：%s", source)
        return 2

    source_reference = measure_source_reference(source)
    LOGGER.info(
        "源文档：%s（%s 字节%s）",
        source,
        source_reference.get("size_bytes"),
        f"，{source_reference['page_count']} 页" if source_reference.get("page_count") else "",
    )

    temp_dir: tempfile.TemporaryDirectory | None = None
    if args.work_dir is not None:
        work_root = args.work_dir
        work_root.mkdir(parents=True, exist_ok=True)
    else:
        temp_dir = tempfile.TemporaryDirectory(prefix="compare_parse_engines_")
        work_root = Path(temp_dir.name)

    try:
        results = asyncio.run(
            _run_all(
                list(args.engines),
                source,
                work_root,
                timeout_seconds=args.timeout,
            )
        )
    finally:
        if temp_dir is not None and not args.keep_work_dir:
            temp_dir.cleanup()
        elif temp_dir is not None:
            LOGGER.info("工作目录已保留：%s", work_root)

    diffs, conclusion = compare_engines(results, source_reference)

    report = {
        "generated_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "source": {
            "path": str(source.resolve()),
            "name": source.name,
            **source_reference,
        },
        "engines_requested": list(args.engines),
        "engines": {name: item.to_dict() for name, item in results.items()},
        "pairwise_diffs": diffs,
        "conclusion": conclusion,
        "notes": [
            "对照只覆盖解析与转换层；抽取质量受模型影响，未纳入本报告。",
            "引擎产物口径与保真闸门一致（product_facts_from_ir）。",
        ],
    }

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    LOGGER.info("对照报告已写入：%s", args.out)

    if conclusion.get("status") == "no_comparison":
        LOGGER.warning(
            "没有任何引擎成功产出结果（可能是凭证缺失或服务不可达），"
            "报告已记录各引擎的跳过原因"
        )
        return 0
    LOGGER.info(
        "结论：%s 保留的信息更多（%s）",
        conclusion.get("winner"),
        conclusion.get("reason"),
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
