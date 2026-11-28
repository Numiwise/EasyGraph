"""Shared template for external (download + raw-bundle cache) parser engines.

``ExternalParserBase.parse`` fixes the common MinerU/Docling flow once:

    resolve → raw_dir → force-reparse check → cache-hit skip
    else (mkdir + clear_dir_contents + download_into) → build_ir
    → write_sidecar → persist full_docs (lightrag) → archive source

Subclasses implement three engine-private hooks (``is_bundle_valid`` /
``download_into`` / ``build_ir``) and set ``raw_dir_suffix`` /
``force_reparse_env``.  This is the reshaped #3207 contract — now an
*internal* template rather than the top-level parser interface — with its two
gaps fixed: ``clear_dir_contents`` runs inside the template (cache-miss only),
and the per-engine upload-name divergence is normalised to a single
``upload_name`` hook parameter.
"""

from __future__ import annotations

import time
from abc import abstractmethod
from collections.abc import Mapping
from pathlib import Path
from typing import TYPE_CHECKING, Any

from lightrag.constants import FULL_DOCS_FORMAT_LIGHTRAG
from lightrag.exceptions import PipelineCancelledException
from lightrag.parser.base import BaseParser, ParseContext, ParseResult
from lightrag.parser.exceptions import ParsePipelineCancelled
from lightrag.utils import logger

if TYPE_CHECKING:
    from lightrag.sidecar.ir import IRDoc


class ExternalParserBase(BaseParser):
    """Base for engines that fetch a raw bundle from an external service."""

    raw_dir_suffix: str
    force_reparse_env: str

    # --- engine-private hooks ------------------------------------------------
    @abstractmethod
    def is_bundle_valid(
        self,
        raw_dir: Path,
        source_path: Path,
        *,
        engine_params: Mapping[str, Any] | None = None,
    ) -> bool:
        """Cheap cache-hit check against the raw bundle on disk.

        ``engine_params`` is the per-file engine-parameter override (decoded
        from ``parse_engine``); it MUST participate in the cache signature so an
        overridden document does not spuriously hit a bundle parsed with
        different params.
        """
        ...

    @abstractmethod
    async def download_into(
        self,
        raw_dir: Path,
        source_path: Path,
        *,
        upload_name: str,
        engine_params: Mapping[str, Any] | None = None,
    ) -> None:
        """Fetch the raw bundle into ``raw_dir`` (called on cache miss only).

        ``engine_params`` is the per-file engine-parameter override applied to
        both the request payload and the recorded cache signature.
        """
        ...

    @abstractmethod
    def build_ir(self, raw_dir: Path, document_name: str) -> "IRDoc":
        """Convert the raw bundle to an :class:`IRDoc`."""
        ...

    def validate_ir(self, ir: "IRDoc", *, file_path: str, raw_dir: Path) -> None:
        """Optional post-build validation hook (default no-op).

        Synchronous by contract.  An engine whose validation needs to
        *call* something (e.g. a vision model for a sampling audit)
        overrides :meth:`validate_ir_async` instead.
        """

    async def validate_ir_async(
        self,
        ir: "IRDoc",
        *,
        file_path: str,
        raw_dir: Path,
        ctx: ParseContext,
    ) -> None:
        """Async post-build validation hook.

        The default implementation delegates to the synchronous
        :meth:`validate_ir`.  The parse context is passed so an engine
        can reach the LightRAG instance (and through it a role's LLM
        func).
        """
        self.validate_ir(ir, file_path=file_path, raw_dir=raw_dir)

    # --- template ------------------------------------------------------------
    async def parse(self, ctx: ParseContext) -> ParseResult:
        """Parse one document with this engine, falling back once on failure.

        F9 —— 解析失败自动降级：本次调用只覆盖"引擎拉产物"这一段
        （``download_into``）。当失败原因是**引擎侧可用性**（配额耗尽 /
        限流 / 超时 / 5xx / 连接失败）时，用本地引擎（默认 docling）**重试一次**。

        降级的三条硬约束：

        1. **单次重试**：降级引擎自己也失败 → 原样抛出，不再循环；
        2. **不改变引擎偏好**：路由规则与文件名 hint 一律不动，下次重抽仍先试
           原引擎（``parse_engine`` 字段写回的是**实际跑成功的引擎**，但重新
           上传时路由仍按规则解析成原引擎）；
        3. **文件本身的问题不降级**：保真未过 / 内容损坏 / 格式不支持 / 加密
           换引擎也是同样结果。

        内容校验（``build_ir`` / ``validate_ir``）失败**不降级** —— 那是"文件
        本身有问题"，正是要求排除的那一类。
        """
        from lightrag.parser.external._common import (
            clear_dir_contents,
            env_bool,
            raw_dir_for_parsed_dir,
        )
        from lightrag.parser.routing import decode_parse_engine
        from lightrag.sidecar import write_sidecar

        # Per-file engine params are encoded in the stored ``parse_engine``
        # directive (e.g. ``mineru(page_range=1-3)``); decode them once and
        # thread the SAME dict into both the cache-hit check and the download so
        # an overridden doc can never hit a bundle parsed with different params.
        # A malformed/corrupt directive fails this doc loudly rather than
        # silently parsing with no params.
        _engine, engine_params, decode_errs = decode_parse_engine(
            ctx.content_data.get("parse_engine")
            if isinstance(ctx.content_data, dict)
            else None
        )
        if decode_errs:
            raise ValueError(
                f"{self.engine_name}: invalid parse_engine for doc_id={ctx.doc_id}: "
                + "; ".join(decode_errs)
            )
        engine_params = engine_params or None

        rs = ctx.resolve(self.engine_name)
        source = rs.source_path
        if not source.is_file():
            raise FileNotFoundError(
                f"{self.engine_name} source file not found: {source}"
            )
        raw_dir = raw_dir_for_parsed_dir(rs.parsed_dir, suffix=self.raw_dir_suffix)
        force_reparse = env_bool(self.force_reparse_env, False)

        parse_stage_skipped = False
        if not force_reparse and self.is_bundle_valid(
            raw_dir, source, engine_params=engine_params
        ):
            # Cache hit: stay purely local so a re-parse still works when the
            # external endpoint is temporarily unavailable.
            parse_stage_skipped = True
            logger.info("[%s] raw cache hit doc_id=%s", self.engine_name, ctx.doc_id)
        else:
            if force_reparse and raw_dir.exists():
                logger.info(
                    "[%s] %s set; discarding bundle at %s",
                    self.engine_name,
                    self.force_reparse_env,
                    raw_dir,
                )
            # download_into mkdir's raw_dir; we wipe stale contents first so a
            # previous bundle cannot leak into the new one (cache-miss only).
            raw_dir.mkdir(parents=True, exist_ok=True)
            clear_dir_contents(raw_dir)
            logger.info(
                "[%s] Parsing %s %s (may take a few minutes)",
                self.engine_name,
                ctx.doc_id,
                source.name,
            )
            try:
                await self.download_into(
                    raw_dir,
                    source,
                    upload_name=rs.document_name,
                    engine_params=engine_params,
                )
            except (PipelineCancelledException, ParsePipelineCancelled):
                # 取消 / 关机：不是"引擎不可用"，绝不降级。
                # 降级会在这份文档已经被判取消之后又跑一遍引擎，白烧一轮额度，
                # 还可能把一份半成品写进图谱。
                raise
            except Exception as exc:
                # F9：下载阶段失败 → 判定能不能靠换引擎挽回。
                fallback = await self._fallback_parse(ctx, exc, source, rs)
                if fallback is None:
                    raise
                # 降级引擎接管：raw_dir / parsed_dir / engine 全部换成降级引擎的
                raw_dir = fallback.raw_dir
                rs = fallback.resolved_source
                engine_params = fallback.engine_params
                parse_stage_skipped = fallback.parse_stage_skipped
                # 降级引擎把产物写进它自己的 raw_dir → IR / sidecar 也要按它来
                ir = self._build_fallback_ir(fallback)
                await self._validate_fallback_ir(fallback, ir, ctx)
                parsed_data = write_sidecar(
                    ir,
                    parsed_dir=rs.parsed_dir,
                    doc_id=ctx.doc_id,
                    engine=fallback.engine_name,
                )
                return await self._finalize_parse(
                    ctx,
                    parsed_data,
                    rs,
                    source,
                    fallback.engine_name,
                    engine_params,
                    parse_stage_skipped,
                    fallback.to_metadata(),
                )

        ir = self.build_ir(raw_dir, rs.document_name)
        await self.validate_ir_async(
            ir, file_path=ctx.file_path, raw_dir=raw_dir, ctx=ctx
        )
        parsed_data = write_sidecar(
            ir,
            parsed_dir=rs.parsed_dir,
            doc_id=ctx.doc_id,
            engine=self.engine_name,
        )

        return await self._finalize_parse(
            ctx,
            parsed_data,
            rs,
            source,
            self.engine_name,
            engine_params,
            parse_stage_skipped,
        )

    async def _finalize_parse(
        self,
        ctx: ParseContext,
        parsed_data: dict[str, Any],
        rs: Any,
        source: Path,
        engine_name: str,
        engine_params: dict[str, Any] | None,
        parse_stage_skipped: bool,
        fallback_meta: dict[str, Any] | None = None,
    ) -> ParseResult:
        """把 sidecar 产物写进 ``full_docs`` 并归档源文件（F9 前后共用）。

        ``fallback_meta`` 非空表示这次解析**经过了降级**（F9）：它会作为
        ``parse_warnings`` 一起返回，由流水线写进 ``doc_status.metadata``，
        用户因此能看到"百度解析失败，已自动改用本地 docling 引擎"。
        """
        from lightrag.parser.routing import encode_parse_engine
        from lightrag.utils_pipeline import (
            make_lightrag_doc_content,
            sidecar_uri_for,
        )

        await ctx.rag._persist_parsed_full_docs(
            ctx.doc_id,
            {
                "content": make_lightrag_doc_content(parsed_data["content"]),
                "file_path": ctx.file_path,
                "parse_format": FULL_DOCS_FORMAT_LIGHTRAG,
                "sidecar_location": sidecar_uri_for(rs.parsed_dir),
                # Re-encode the engine + params so the persisted directive keeps
                # the per-file params (the `{**existing, **record}` merge in
                # _persist_parsed_full_docs would otherwise revert it to the
                # bare engine name).
                "parse_engine": encode_parse_engine(engine_name, engine_params),
                "update_time": int(time.time()),
            },
        )
        await ctx.archive_source(str(source))
        # F9：降级事件作为非致命警告返回（流水线会把它写进 doc_status）
        parse_warnings = None
        if fallback_meta:
            parse_warnings = {"parser_fallback": fallback_meta}
        return ParseResult(
            doc_id=ctx.doc_id,
            file_path=ctx.file_path,
            parse_format=FULL_DOCS_FORMAT_LIGHTRAG,
            content=parsed_data["content"],
            blocks_path=parsed_data["blocks_path"],
            parse_engine=engine_name,
            parse_stage_skipped=parse_stage_skipped,
            parse_warnings=parse_warnings,
        )

    # --- F9：失败自动降级 ---------------------------------------------------

    async def _fallback_parse(
        self,
        ctx: ParseContext,
        error: BaseException,
        source: Path,
        rs: Any,
    ) -> _FallbackContext | None:
        """失败后尝试用降级引擎重跑一次。

        返回 ``None`` 表示**不该降级**（调用方原样抛出原异常）；返回
        :class:`_FallbackContext` 表示降级引擎已成功产出 IR，调用方据此继续。

        降级开关：``DOC_PARSER_FALLBACK``（默认开启，值为降级目标引擎名）。
        降级目标不可用（未启动 / 端点未配置 / 不支持该后缀）时，抛出的异常
        带上"已尝试降级但本地引擎不可用"的说明，让用户知道发生过什么。
        """
        from lightrag.parser.fallback import (
            augment_error,
            classify_fallback_error,
            describe_engine_unavailable,
            fallback_notice,
            fallback_target_engine,
        )
        from lightrag.parser.registry import (
            engine_endpoint_configured,
            get_parser,
            suffix_capabilities,
        )
        from lightrag.parser.routing import parser_suffix

        # 1) 降级开关关了？→ 不降级
        target = fallback_target_engine()
        if not target:
            return None
        # 2) 目标就是当前引擎？→ 没有降级可言（换个名字跑自己没意义）
        if target == self.engine_name:
            return None
        # 3) 这次失败能不能靠换引擎挽回？
        category = classify_fallback_error(error)
        if category is None:
            return None
        # 4) 目标引擎存在吗？（注册表里没有这个名字 = 配置写错了）
        if get_parser(target) is None:
            raise augment_error(
                error,
                "已尝试降级但本地引擎不可用："
                f"{target} 引擎未注册",
            )
        # 5) 目标引擎支持这个后缀吗？PDF → docling 支持；其它后缀不一定
        suffix = parser_suffix(source.name)
        if suffix and suffix not in suffix_capabilities(target):
            raise augment_error(
                error,
                "已尝试降级但本地引擎不可用："
                f"{target} 引擎不支持 .{suffix} 格式",
            )
        # 6) 目标引擎的端点配了吗？（docling 默认不启动，DOCLING_ENDPOINT 虽
        #    在 compose 里配了值，但容器没起来时依然连不上）
        if not engine_endpoint_configured(target):
            raise augment_error(
                error,
                "已尝试降级但本地引擎不可用：" + describe_engine_unavailable(target),
            )

        logger.warning(
            "[%s] 解析失败（%s），自动降级到 %s 引擎重试一次：%s",
            self.engine_name,
            category,
            target,
            error,
        )

        # 7) 用降级引擎重跑一次（单次重试，不循环）
        fallback_parser = get_parser(target)
        fallback_rs = ctx.resolve(target)
        from lightrag.parser.external._common import (
            clear_dir_contents,
            raw_dir_for_parsed_dir,
        )

        fallback_raw_dir = raw_dir_for_parsed_dir(
            fallback_rs.parsed_dir, suffix=fallback_parser.raw_dir_suffix
        )
        fallback_raw_dir.mkdir(parents=True, exist_ok=True)
        clear_dir_contents(fallback_raw_dir)
        try:
            await fallback_parser.download_into(
                fallback_raw_dir,
                source,
                upload_name=fallback_rs.document_name,
                engine_params=None,
            )
        except Exception as fallback_exc:
            # 降级引擎也失败：保留**原始**失败为主因（那是用户真正要解决的），
            # 但把降级这件事说清楚。
            raise augment_error(
                error,
                f"已尝试降级到 {target} 引擎但仍然失败：{fallback_exc}",
            ) from fallback_exc

        notice = fallback_notice(
            self.engine_name, target, category, str(error)
        )
        logger.info("[%s] %s", target, notice)

        return _FallbackContext(
            engine_name=target,
            raw_dir=fallback_raw_dir,
            resolved_source=fallback_rs,
            engine_params=None,
            parse_stage_skipped=False,
            notice=notice,
            category=category,
            from_engine=self.engine_name,
        )

    def _build_fallback_ir(self, fallback: _FallbackContext) -> IRDoc:
        """用降级引擎的 ``build_ir`` 构建 IR。"""
        from lightrag.parser.registry import get_parser

        fallback_parser = get_parser(fallback.engine_name)
        return fallback_parser.build_ir(
            fallback.raw_dir, fallback.resolved_source.document_name
        )

    async def _validate_fallback_ir(
        self, fallback: _FallbackContext, ir: IRDoc, ctx: ParseContext
    ) -> None:
        """用降级引擎的校验钩子校验 IR（内容问题照样拒绝入库）。"""
        from lightrag.parser.registry import get_parser

        fallback_parser = get_parser(fallback.engine_name)
        await fallback_parser.validate_ir_async(
            ir,
            file_path=ctx.file_path,
            raw_dir=fallback.raw_dir,
            ctx=ctx,
        )


class _FallbackContext:
    """一次成功降级的现场（引擎名 / raw 目录 / 解析上下文 / 说明）。"""

    __slots__ = (
        "category",
        "engine_name",
        "engine_params",
        "from_engine",
        "notice",
        "parse_stage_skipped",
        "raw_dir",
        "resolved_source",
    )

    def __init__(
        self,
        *,
        engine_name: str,
        raw_dir: Path,
        resolved_source: Any,
        engine_params: dict[str, Any] | None,
        parse_stage_skipped: bool,
        notice: str,
        category: str,
        from_engine: str,
    ) -> None:
        self.engine_name = engine_name
        self.raw_dir = raw_dir
        self.resolved_source = resolved_source
        self.engine_params = engine_params
        self.parse_stage_skipped = parse_stage_skipped
        self.notice = notice
        self.category = category
        self.from_engine = from_engine

    def to_metadata(self) -> dict[str, Any]:
        """转成可写进 ``doc_status.metadata`` 的字段（F9 的可观测点）。"""
        return {
            "from_engine": self.from_engine,
            "to_engine": self.engine_name,
            "category": self.category,
            "notice": self.notice,
        }

