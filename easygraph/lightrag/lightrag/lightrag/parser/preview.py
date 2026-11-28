"""F4 —— 解析结果在线预览的**统一转换入口**（只转换、不抽取）。

为什么需要这一层
----------------
抽取链路是「准入校验 → 结构化转换 → 保真校验 → LLM 抽取」。用户如果只能
在抽取跑完之后才看到结果，OCR 错字就已经进了图谱，返工成本是重新抽取一遍
（分钟级 + 额度）。本模块提供**第三种用法**：只做前两步，把转换后的 Markdown
与两份校验报告交给用户看，用户人工订正后再入库。

它与抽取链路的硬边界
--------------------
本模块**只**做转换与校验：

- 不跑 LLM 抽取（不碰实体/关系）；
- 不写图谱（Neo4j / Qdrant 一律不写）；
- 不写 ``doc_status``（不产生任何文档状态记录）；
- 不写 sidecar 目录（不落 ``__parsed__/`` 产物，临时文件用完即删）。

也就是说，它是抽取链路的**只读探针**：同样的转换器、同样的两道闸门，
唯一区别是不往下走。

按后缀路由到哪个转换器
----------------------
复用抽取链路**同一套**路由规则（``LIGHTRAG_PARSER`` + 文件名 hint），
但把"跑引擎"换成"跑转换"：

======================  ==========================================
后缀                     转换方式
======================  ==========================================
``.pptx/.xlsx/.html``   ``mdconv`` 转换器（``convert_to_markdown``）
``.docx``                native DOCX 解析器 → 可读 Markdown
``.md/.txt``             原样（源即产物）
``.pdf``                百度 PaddleOCR-VL 在线解析（需要 API Key）
其它                     legacy 纯文本抽取（兜底）
======================  ==========================================

DOCX 为什么不能走 mdconv 风格转换
---------------------------------
DOCX 没有 mdconv 转换器，而且是**故意没有**的：native DOCX 引擎保留合并
单元格（结构化数据，不是拍平的 HTML 表）、图片字节与 OMML 公式，走一趟
Markdown 往返反而**丢**信息。但预览需要的是"给人看的正文"，不是 sidecar，
所以这里复用 native DOCX 引擎的解析能力（``extract_docx_blocks``），
再把块内容渲染成 Markdown 供人工订正。

引擎"不可用"的语义
------------------
百度要 API Key、docling 要端点。缺了不是"崩溃"，而是"这个部署没有这个
能力"：本模块抛 :class:`PreviewUnavailableError`，API 层转成 **503 + 清晰
中文提示**，并带上 ``canSkip`` 标记告诉前端"用户可以跳过预览直接上传"。
"""

from __future__ import annotations

import os
import shutil
import tempfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from lightrag.constants import (
    PARSER_ENGINE_BAIDU,
    PARSER_ENGINE_DOCLING,
    PARSER_ENGINE_LEGACY,
    PARSER_ENGINE_MDCONV,
    PARSER_ENGINE_NATIVE,
)
from lightrag.parser.validate.fidelity import (
    ProductFacts,
    SourceFacts,
    check_fidelity,
)
from lightrag.parser.validate.gate import check_admissibility
from lightrag.utils import logger

#: 后缀 → mdconv 转换器支持的后缀（与 mdconv.converters.SUPPORTED_SUFFIXES 同源）
_MDCONV_SUFFIXES = frozenset({"pptx", "xlsx", "html", "htm"})

#: 后缀 → 直接把字节当 UTF-8 文本读（源即产物，无需转换）
_PLAIN_TEXT_SUFFIXES = frozenset({"md", "mdx", "txt", "text", "markdown"})


class PreviewUnavailableError(RuntimeError):
    """预览所需的能力在当前部署里不可用（缺凭证 / 缺端点）。

    与"转换失败"区分开：转换失败是**文件**的问题（400），能力不可用是
    **部署**的问题（503）。API 层据此选择状态码。
    """


@dataclass
class PreviewResult:
    """一次预览的全部产物。

    - ``markdown``：转换后的 Markdown（人工订正的对象）；
    - ``admission``：准入校验报告（``AdmissibilityReport.to_dict()``）；
    - ``fidelity``：保真校验报告（``FidelityResult.to_dict()``）；
    - ``metrics``：转换指标（字符量、表格数、标题数、覆盖率等）；
    - ``engine``：实际使用的转换器名（给用户看清楚"是谁转的"）。
    """

    markdown: str = ""
    admission: dict[str, Any] = field(default_factory=dict)
    fidelity: dict[str, Any] = field(default_factory=dict)
    metrics: dict[str, Any] = field(default_factory=dict)
    engine: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "markdown": self.markdown,
            "admission": self.admission,
            "fidelity": self.fidelity,
            "metrics": self.metrics,
            "engine": self.engine,
        }


def _suffix_of(filename: str) -> str:
    return Path(filename).suffix.lower().lstrip(".")


def _resolve_engine(filename: str) -> str:
    """按抽取链路的路由规则解析这台部署会用哪个引擎。

    复用 ``resolve_parser_directives``：文件名 hint 优先、``LIGHTRAG_PARSER``
    规则其次。这样"预览用的引擎"与"入库用的引擎"天然一致——用户看到的
    Markdown 就是真正会进图谱的那份（在没有人工订正的前提下）。

    这里用 ``require_external_endpoint=False``：**保留路由意图**。抽取链路
    用的是 ``True``（没配百度密钥时 PDF 落到 legacy），但预览必须先把
    "意图是 baidu 而配置缺失"这件事变成一条**清晰的提示**，否则用户只会
    看到一个悄悄降级的纯文本预览，不知道自己的 PDF 少了版面信息。
    """
    from lightrag.parser.routing import resolve_parser_directives

    try:
        directives = resolve_parser_directives(
            filename, require_external_endpoint=False
        )
    except Exception as exc:  # 路由配置写错等不该让预览接口崩
        logger.warning("[preview] 解析引擎路由失败，回落 legacy：%s", exc)
        return PARSER_ENGINE_LEGACY
    return directives.engine


def _baidu_configured() -> bool:
    return bool(
        os.getenv("BAIDU_API_KEY", "").strip()
        and os.getenv("BAIDU_SECRET_KEY", "").strip()
    )


def _docling_configured() -> bool:
    return bool(os.getenv("DOCLING_ENDPOINT", "").strip())


# ---------------------------------------------------------------------------
# 各后缀的转换实现
# ---------------------------------------------------------------------------


def _convert_mdconv(data: bytes, suffix: str) -> tuple[str, dict[str, Any]]:
    """mdconv 风格转换（pptx / xlsx / html）。"""
    from lightrag.parser.mdconv.converters import convert_to_markdown

    conversion = convert_to_markdown(data, suffix)
    return conversion.markdown, dict(conversion.metrics or {})


def _convert_docx(data: bytes, filename: str) -> tuple[str, dict[str, Any]]:
    """DOCX → Markdown（走 native DOCX 引擎的解析能力，再渲染成 Markdown）。

    复用 ``extract_docx_blocks``（结构切分：标题 / 表格 / 公式 / 图片），
    但**不**写 sidecar、不抽图片字节 —— 预览只需要"给人看的正文"。
    图片以 ``![图片](图片N)`` 的占位形式出现在 Markdown 里。
    """
    from lightrag.parser.docx.parse_document import extract_docx_blocks

    # 解压预算守卫：与 native 引擎同一道闸门，防止 zip 炸弹。
    from lightrag.parser.docx.zip_budget import enforce_docx_decompression_budget

    enforce_docx_decompression_budget(data, filename)

    tmp_dir = Path(tempfile.mkdtemp(prefix="preview-docx-"))
    try:
        source = tmp_dir / (Path(filename).name or "document.docx")
        source.write_bytes(data)
        warnings: dict[str, Any] = {}
        metadata: dict[str, Any] = {}
        blocks = extract_docx_blocks(
            str(source),
            drawing_context=None,
            parse_warnings=warnings,
            parse_metadata=metadata,
        )
        markdown, metrics = _docx_blocks_to_markdown(blocks, metadata)
        metrics["docx_warnings"] = {k: v for k, v in (warnings or {}).items() if v}
        return markdown, metrics
    finally:
        # 临时目录用完即删：预览不留任何落盘产物
        shutil.rmtree(tmp_dir, ignore_errors=True)


def _docx_blocks_to_markdown(
    blocks: list[dict[str, Any]], metadata: dict[str, Any]
) -> tuple[str, dict[str, Any]]:
    """把 native DOCX 的块列表渲染成 Markdown。

    块的 ``content`` 里已经带着 ``<table>…</table>``（JSON 二维数组）、
    ``<equation>…</equation>``、``<drawing …/>`` 三种占位标记，这里把它们
    翻译成人类可读的 Markdown：表格转 HTML 表、公式转 ``$$…$$``、
    图片转 ``![…](…)``。
    """
    import json
    import re

    table_re = re.compile(r"<table>(.*?)</table>", re.DOTALL)
    equation_re = re.compile(r"<equation>(.*?)</equation>", re.DOTALL)
    drawing_re = re.compile(r"<drawing\s+([^>]*?)/>")

    image_index = 0
    tables = 0
    formulas = 0
    images = 0
    source_chars = 0

    def _table_sub(match: "re.Match[str]") -> str:
        nonlocal tables
        raw = match.group(1)
        rows: list[list[str]] | None = None
        try:
            parsed = json.loads(raw)
            if isinstance(parsed, list):
                rows = [
                    [str(c) for c in r] if isinstance(r, list) else [str(r)]
                    for r in parsed
                ]
        except json.JSONDecodeError:
            rows = None
        if not rows:
            # 表格内容不是二维数组：原样保留，至少不丢信息
            tables += 1
            return f"<table>{raw}</table>"
        tables += 1
        parts = ["<table>", "<tbody>"]
        for row in rows:
            parts.append("<tr>")
            for cell in row:
                parts.append(f"<td>{cell}</td>")
            parts.append("</tr>")
        parts.append("</tbody>")
        parts.append("</table>")
        return "".join(parts)

    def _equation_sub(match: "re.Match[str]") -> str:
        nonlocal formulas
        formulas += 1
        return f"$$ {match.group(1)} $$"

    def _drawing_sub(match: "re.Match[str]") -> str:
        nonlocal image_index, images
        image_index += 1
        images += 1
        attrs = match.group(1)
        name_match = re.search(r'name="([^"]*)"', attrs)
        alt = name_match.group(1) if name_match else f"图片{image_index}"
        return f"![{alt}](图片{image_index})"

    parts: list[str] = []
    for block in blocks:
        content = str(block.get("content") or "")
        if not content.strip():
            continue
        rendered = table_re.sub(_table_sub, content)
        rendered = equation_re.sub(_equation_sub, rendered)
        rendered = drawing_re.sub(_drawing_sub, rendered)
        source_chars += len(content)
        parts.append(rendered)

    markdown = "\n\n".join(p for p in parts if p.strip())
    metrics: dict[str, Any] = {
        "blocks": len(blocks),
        "tables": tables,
        "formulas": formulas,
        "images": images,
        "source_chars": source_chars,
        "markdown_chars": len(markdown),
    }
    title = str(metadata.get("first_heading") or "").strip()
    if title:
        metrics["doc_title"] = title
    return markdown, metrics


def _convert_plain_text(data: bytes) -> tuple[str, dict[str, Any]]:
    """``md`` / ``txt``：源即产物，直接按 UTF-8 读。"""
    text = data.decode("utf-8-sig", errors="replace")
    return text, {"source_chars": len(data), "markdown_chars": len(text)}


def _convert_legacy(data: bytes, suffix: str, filename: str) -> tuple[str, dict[str, Any]]:
    """兜底：legacy 纯文本抽取。"""
    from lightrag.parser.legacy.extractors import extract_text

    text = extract_text(
        data,
        suffix,
        pdf_password=os.getenv("PDF_DECRYPT_PASSWORD") or None,
        file_path=filename,
    )
    return text, {"source_chars": len(data), "markdown_chars": len(text)}


async def _convert_baidu(data: bytes, filename: str) -> tuple[str, dict[str, Any]]:
    """百度 PaddleOCR-VL 在线解析 → Markdown。

    走的是与抽取链路**完全相同**的客户端（提交 → 轮询 → 下载双份产物），
    所以预览到的就是入库后会用的那份 Markdown。产物只落在临时目录，
    用完即删——不写 sidecar，不留缓存。

    未配置密钥时抛 :class:`PreviewUnavailableError`（503 而不是 500）。
    """
    if not _baidu_configured():
        raise PreviewUnavailableError(
            "PDF 预览需要百度 PaddleOCR-VL 在线解析服务：请在 LightRAG 容器补齐 "
            "BAIDU_API_KEY 与 BAIDU_SECRET_KEY 后重试。"
            "（未配置时 PDF 入库会落到纯文本抽取，标题层级、表格结构与公式都会丢失。）"
        )

    from lightrag.parser.external.baidu import BaiduRawClient, select_main_md

    tmp_dir = Path(tempfile.mkdtemp(prefix="preview-baidu-"))
    try:
        source = tmp_dir / (Path(filename).name or "document.pdf")
        source.write_bytes(data)
        raw_dir = tmp_dir / "bundle"
        client = BaiduRawClient()
        await client.download_into(raw_dir, source, upload_name=source.name)
        md_path = select_main_md(raw_dir, source)
        if md_path is None:
            raise RuntimeError("百度解析未返回 Markdown 产物")
        markdown = md_path.read_text(encoding="utf-8")
        return markdown, {
            "source_chars": len(data),
            "markdown_chars": len(markdown),
        }
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


async def _convert_docling(data: bytes, filename: str) -> tuple[str, dict[str, Any]]:
    """docling 本地版面解析 → Markdown（走与抽取链路相同的客户端）。"""
    if not _docling_configured():
        raise PreviewUnavailableError(
            "docling 预览需要本地解析服务：请在 LightRAG 容器补齐 DOCLING_ENDPOINT "
            "并用 `docker compose --profile docling up -d` 启动 docling 容器后重试。"
        )

    from lightrag.parser.external.docling import DoclingRawClient
    from lightrag.parser.external.docling.manifest import select_main_json

    tmp_dir = Path(tempfile.mkdtemp(prefix="preview-docling-"))
    try:
        source = tmp_dir / (Path(filename).name or "document.pdf")
        source.write_bytes(data)
        raw_dir = tmp_dir / "bundle"
        client = DoclingRawClient()
        await client.download_into(raw_dir, source, upload_filename=source.name)
        md_path = raw_dir / f"{source.stem}.md"
        if not md_path.is_file():
            # 没有 Markdown 双胞胎时从 JSON 里取文本（结构信息会少，但有内容）
            main_json = select_main_json(raw_dir, source)
            markdown = _docling_json_to_markdown(main_json)
        else:
            markdown = md_path.read_text(encoding="utf-8")
        return markdown, {
            "source_chars": len(data),
            "markdown_chars": len(markdown),
        }
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


def _docling_json_to_markdown(json_path: Path) -> str:
    """从 docling 的 JSON 结果里粗提文本（Markdown 双胞胎缺失时的兜底）。"""
    import json

    try:
        payload = json.loads(json_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return ""
    texts = payload.get("texts")
    if not isinstance(texts, list):
        return ""
    parts: list[str] = []
    for item in texts:
        if not isinstance(item, dict):
            continue
        text = str(item.get("text") or "").strip()
        if text:
            parts.append(text)
    return "\n\n".join(parts)


# ---------------------------------------------------------------------------
# 保真校验的源侧事实
# ---------------------------------------------------------------------------


def _source_facts_for(
    engine: str, metrics: dict[str, Any], data: bytes, filename: str
) -> SourceFacts:
    """构造保真闸门的源侧事实。

    源侧数字必须来自**源文件本身**（而不是转换器自己的统计），否则差分恒等、
    永远测不出丢失。这里按引擎分别取：

    - ``mdconv``：转换器已经独立测了源文件（``source_*`` 指标），直接用；
    - ``docx``：读 OOXML 包（与 native 引擎同一个探针）；
    - ``baidu`` / ``docling`` / ``legacy``：拿不到独立源侧事实 → 只做文本
      质量检查（源即产物或结构由引擎自己保证）。
    """
    if engine == PARSER_ENGINE_MDCONV:
        return SourceFacts(
            source_chars=metrics.get("source_chars"),
            source_tables=metrics.get("source_tables"),
            source_table_cells=metrics.get("source_table_cells"),
            source_formulas=metrics.get("source_formulas"),
            source_headings=metrics.get("source_headings"),
            comparable={
                # 公式与标题的源侧/产物侧单位不同，不可相减（与 mdconv 引擎一致）
                "formulas": bool(metrics.get("source_formulas_comparable", False)),
                "headings": bool(metrics.get("source_headings_comparable", False)),
                "table_cells": True,
            },
        )
    if engine == PARSER_ENGINE_NATIVE and filename.lower().endswith(".docx"):
        from lightrag.parser.docx.source_facts import collect_docx_source_facts

        tmp_dir = Path(tempfile.mkdtemp(prefix="preview-facts-"))
        try:
            source = tmp_dir / (Path(filename).name or "document.docx")
            source.write_bytes(data)
            raw = collect_docx_source_facts(source)
        finally:
            shutil.rmtree(tmp_dir, ignore_errors=True)
        comparable = raw.get("comparable") or {}
        return SourceFacts(
            source_chars=raw.get("source_chars"),
            source_tables=raw.get("source_tables"),
            source_table_cells=raw.get("source_table_cells"),
            source_formulas=raw.get("source_formulas"),
            source_headings=raw.get("source_headings"),
            comparable=dict(comparable),
        )
    # 源即产物 / 无独立源侧事实：跳过结构差分，只做文本质量检查
    return SourceFacts()


# ---------------------------------------------------------------------------
# 对外入口
# ---------------------------------------------------------------------------


async def build_preview(data: bytes, filename: str) -> PreviewResult:
    """把一份文件转换成 Markdown，并跑完两道校验闸门。

    不跑抽取、不写图谱、不写 ``doc_status``。

    Args:
        data: 文件字节
        filename: 原始文件名（后缀决定转换器；hint 参与引擎路由）

    Raises:
        PreviewUnavailableError: 预览所需的能力在当前部署不可用（缺百度密钥）
        ValueError: 转换本身失败（文件损坏 / 格式不支持）
    """
    suffix = _suffix_of(filename)

    # ---- ① 准入校验（复用抽取链路的同一道闸门）--------------------------
    admission = check_admissibility(data, filename)
    if not admission.ok:
        # 准入被拒：这不是"预览不了"，而是"这份文件不该入库"。
        # 报告照样返回，前端据此展示原因，用户换文件重来。
        return PreviewResult(
            markdown="",
            admission=admission.to_dict(),
            fidelity={"ok": False, "verdict": "reject", "metrics": {}, "findings": []},
            metrics={"engine": "", "suffix": suffix},
            engine="",
        )

    # ---- ② 结构化转换（按引擎路由）------------------------------------
    engine = _resolve_engine(filename)
    try:
        if suffix in _PLAIN_TEXT_SUFFIXES:
            markdown, metrics = _convert_plain_text(data)
            engine = PARSER_ENGINE_NATIVE
        elif suffix in _MDCONV_SUFFIXES:
            markdown, metrics = _convert_mdconv(data, suffix)
            engine = PARSER_ENGINE_MDCONV
        elif suffix == "docx":
            markdown, metrics = _convert_docx(data, filename)
            engine = PARSER_ENGINE_NATIVE
        elif engine == PARSER_ENGINE_BAIDU:
            markdown, metrics = await _convert_baidu(data, filename)
        elif engine == PARSER_ENGINE_DOCLING:
            markdown, metrics = await _convert_docling(data, filename)
        else:
            markdown, metrics = _convert_legacy(data, suffix, filename)
            engine = PARSER_ENGINE_LEGACY
    except PreviewUnavailableError:
        raise
    except Exception as exc:
        # 转换失败 = 文件本身的问题：转成 ValueError，API 层回 400 + 中文原因
        raise ValueError(f"文档转换失败：{exc}") from exc

    if not markdown.strip():
        raise ValueError("未从该文件转换出任何内容（可能是扫描件或纯图片）")

    # ---- ③ 保真校验（复用抽取链路的同一道闸门）--------------------------
    source_facts = _source_facts_for(engine, metrics, data, filename)
    fidelity = check_fidelity(
        markdown,
        source_facts,
        product=ProductFacts(chars=len(markdown)),
    )

    report_metrics = dict(metrics)
    report_metrics.update(fidelity.metrics)
    report_metrics["suffix"] = suffix

    return PreviewResult(
        markdown=markdown,
        admission=admission.to_dict(),
        fidelity=fidelity.to_dict(),
        metrics=report_metrics,
        engine=engine,
    )


__all__ = [
    "PARSER_ENGINE_BAIDU",
    "PARSER_ENGINE_DOCLING",
    "PreviewResult",
    "PreviewUnavailableError",
    "build_preview",
]
