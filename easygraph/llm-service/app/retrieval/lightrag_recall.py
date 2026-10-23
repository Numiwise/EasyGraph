# 模块定位：把 LightRAG 原始召回结果翻译成 4 路通用结构，上层无需感知来源差异
"""LightRAG 召回包装。"""

# 关键：workspace='all_topics' 写死，5 个 mode 都可调。
# LLM 服务和 LightRAG 部署在同一 docker 网络，通过 HTTP 调 lightrag-server。
#
# 业务流程归属：问答流水线的召回阶段（4 路中的 3 路都由它代理——naive/local/mix）。
# 被 graphs/chat.py 的 multi_recall_node_async 并发调用（asyncio.gather 4 路之一），
# 也被 build_bm25_index_node 用于拉全量 chunks 建索引。
#
# 原理：底层是 clients/lightrag.py 的 httpx 异步 HTTP 调用（aquery_data），
# 本层职责是"标准化"——把 LightRAG /query/data 的原始 JSON 字段名
# （entity_name / src_id / relationships…）映射成 4 路统一的结构
# {entities, relations, chunks, source}，让下游合并去重逻辑不用区分来源。
# 出错后果：返回结构非法时给出空结构（source 仍标注该路），调用方按 0 命中处理。
from __future__ import annotations

# asyncio：本函数被同步节点包装调用时需要独立事件循环（见 lightrag_recall 内部）
import asyncio
# structlog：结构化日志，支持 log.info("事件名", key=value) 这种带字段写法
import structlog
# Any：LightRAG 返回结构宽容
from typing import Any

# aquery_data：httpx 异步 POST /query/data 的封装
from app.clients.lightrag import aquery_data
# get_settings：读检索上下文 token 预算（控制召回广度）
from app.settings import get_settings

# 模块级 logger：用 structlog 而不是标准库 logging，
# 因为下面的统计日志是 log.info("事件名", 字段=值) 形式，标准库会直接抛 TypeError
log = structlog.get_logger(__name__)


# 召回入口：一次调用只代理一路，三种 mode 各调一次即凑齐 LightRAG 侧的三路结果
async def lightrag_recall(
    # question：用户原始问题，原样透传给 LightRAG 做检索，不做改写
    question: str,
    # mode：召回策略（naive 纯向量 / local 一跳图扩展 / global 全局关系 / hybrid / mix）
    mode: str = "mix",
    # only_need_context：True 时只要上下文不要 LLM 生成的答案（召回阶段的标准姿势）
    only_need_context: bool = True,
    # top_k：每路最多要多少条候选，值越大召回池越大、下游 rerank 成本越高
    top_k: int = 20,
    # max_total_tokens：LightRAG 内部上下文预算，None 表示用 settings 里的检索预算
    max_total_tokens: int | None = None,
    # 返回值：4 路统一结构 {entities, relations, chunks, references, source}
) -> dict[str, Any]:
    """调 LightRAG /query/data，返回标准化后的召回结果。"""

    # 在 4 路召回里的位置：本函数一次只代理一路（naive/local/mix 三个 mode 各调一次），
    # 与 BM25 路、其余向量路一起被 multi_recall_node_async 用 asyncio.gather 并发拉起；
    # 本函数返回的这一路结果，之后还要进融合去重 → 壳侧 rerank → 拼 prompt。
    #
    # Args:
    #     question: 用户问题
    #     mode: naive / local / global / hybrid / mix（都用得上）
    #     only_need_context: True → 不调 LLM，只返结构化数据
    #     top_k: 限制返回数量（LightRAG 内部按 similarity 排序）
    #     max_total_tokens: LightRAG 侧上下文预算；None 用 settings 的检索预算
    #
    # Returns:
    #     {
    #         "entities":  [...],
    #         "relations": [...],
    #         "chunks":    [...],
    #         "source":    "lightrag_{mode}"
    #     }
    #
    # 出错后果：LightRAG 不可达/超时时 httpx 抛异常（本层不吞），由
    # multi_recall_node 的 gather(return_exceptions=True) 捕获降级为该路空结果；
    # 若这里把异常吞掉返回空，排障时就分不清"没查到"和"没调通"。
    #
    # 注意：这里每次新建并 run 事件循环——被同步节点（build_bm25_index_node）
    # 调用时必须如此；在已有 loop 的协程里调用会导致运行时错误（已知技术债）
    loop = asyncio.new_event_loop()
    # 把新 loop 设为当前线程的默认循环，避免 aquery_data 内部取不到 loop
    asyncio.set_event_loop(loop)
    # try/finally 保证异常路径下也能关掉 loop，否则句柄泄漏
    try:
        # 阻塞执行异步查询：POST /query/data（180s 超时，mix 模式图+向量都算会慢）
        result = loop.run_until_complete(
            # 真正发 HTTP 的协程；run_until_complete 会驱动它跑完再返回结果
            aquery_data(
                # 用户问题原样传下去，LightRAG 内部自己做关键词/向量/FTS 检索
                question=question,
                # 召回策略由调用方决定：3 路并发时每路传不同 mode 拿到互补结果
                mode=mode,
                # True：只要上下文不要 LLM 生成（召回阶段不需要答案）
                only_need_context=only_need_context,
                # 图谱侧 top_k（实体/关系）与 chunk_top_k 同步放大：
                # 内层不再 rerank 后，召回广度就是壳侧 reranker 的候选池大小
                top_k=top_k,
                # chunk 侧取多少条：与图谱侧保持同一量级，避免候选池被单侧卡死
                chunk_top_k=top_k,
                # 内部 token 预算：默认 30k 会把 40 条候选截成十几条，放大才有候选池
                max_total_tokens=(
                    # max_total_tokens 显式传入时优先，未传则回落到配置里的检索预算
                    max_total_tokens or get_settings().retrieval_max_total_tokens
                # 预算表达式结束
                ),
                # 内层 rerank 关闭：壳侧统一用专用 reranker 重排，避免重复付费
                enable_rerank=False,
            # aquery_data 调用参数结束
            )
        # run_until_complete 返回的就是 LightRAG 的原始 JSON
        )
    # 无论上面成功还是抛异常，都必须走这里关 loop
    finally:
        # loop 一定释放，防泄漏
        loop.close()

    # 解析 data 字段：LightRAG 返回 {status, message, data:{...}, metadata}；
    # isinstance 防御：status 失败时 data 可能缺失/类型异常
    data = (result or {}).get("data") if isinstance(result, dict) else None
    # 结构校验：data 必须是 dict 才能继续往下映射字段
    if not isinstance(data, dict):
        # 结构非法 → 该路 0 命中（source 仍标注，排障可区分"没查到"和"没调通"）
        return {"entities": [], "relations": [], "chunks": [], "source": f"lightrag_{mode}"}

    # 原始四类数据（or [] 防 None：LightRAG 空结果时字段可能是 null）
    entities = data.get("entities", []) or []
    # relationships 是 LightRAG 的关系字段名，这里先原样取出，稍后映射成 relations
    relations = data.get("relationships", []) or []
    # chunks 是向量检索命中的文本片段，是本路对答案贡献最大的部分
    chunks_raw = data.get("chunks", []) or []
    # references：LightRAG 的引用元数据，原样透传（Java 端溯源用）
    references = data.get("references", []) or []

    # chunks 标准化（含 chunk_id / doc_id / content / file_path）：
    # LightRAG 字段命名不统一（id/chunk_id、text/content），or 链做兼容映射
    chunks: list[dict[str, Any]] = []
    # 只保留 top_k 条：LightRAG 返回数可能超配额，截断控制下游 prompt 体积
    for c in chunks_raw[:top_k]:
        # 非 dict 元素跳过（防御）
        if not isinstance(c, dict):
            # 跳过这一条，继续处理下一个 chunk（不能让脏数据中断整路召回）
            continue
        # 字段映射 + 默认值：任何字段缺失都不炸，空串兜底
        chunks.append({
            # chunk_id：新版字段叫 id、老版叫 chunk_id，两个都兼容
            "chunk_id": c.get("id") or c.get("chunk_id") or "",
            # doc_id：归属哪篇原始文档，供前端"查看原文"跳转（full_doc_id 是旧名）
            "doc_id": c.get("doc_id") or c.get("full_doc_id") or "",
            # content：chunk 正文，最终会被拼进 prompt 交给 LLM
            "content": c.get("content") or c.get("text") or "",
            # file_path：来源文件路径，展示在答案引用里方便用户核对原文
            "file_path": c.get("file_path") or "",
            # score：LightRAG 内部相似度分，缺省 0.0；壳侧 rerank 会重新打分覆盖它
            "score": c.get("score", 0.0),
        # 单条 chunk 标准化结束
        })

    # entities / relations 标准化：与 bm25 路返回结构对齐，下游可统一合并
    norm_entities: list[dict[str, Any]] = []
    # 逐个实体做字段改名：下游合并逻辑只认 name/type/description/rank 这套字段
    for e in entities:
        # 非 dict 跳过
        if not isinstance(e, dict):
            # 跳过这条实体，避免脏数据让整个标准化环节抛异常
            continue
        # entity_name→name、entity_type→type，rank 是 LightRAG 的图度数权重
        norm_entities.append({
            # name：实体名（旧字段 entity_name），融合时按它做去重键
            "name": e.get("entity_name") or e.get("name", ""),
            # type：实体类型（人名/机构/概念等），rerank 只看描述不依赖它
            "type": e.get("entity_type") or e.get("type", ""),
            # description：实体描述文本，是本路提供给 LLM 的语义信息
            "description": e.get("description", ""),
            # rank：图上的度/重要度，越大说明连接越多，可作为同分时的排序依据
            "rank": e.get("rank", 0),
        # 单个实体标准化结束
        })

    # 关系列表容器：与实体一起构成图谱侧召回结果
    norm_relations: list[dict[str, Any]] = []
    # 逐条关系做字段改名，让 BM25/向量路的输出能与它同构合并
    for r in relations:
        # 非 dict 跳过
        if not isinstance(r, dict):
            # 跳过这条关系，保证其余关系仍能正常返回
            continue
        # src_id/tgt_id/relationship → source/target/type 的字段映射
        norm_relations.append({
            # source：关系起点实体（src_id 是 LightRAG 原生字段名）
            "source": r.get("src_id") or r.get("source", ""),
            # target：关系终点实体（tgt_id 是 LightRAG 原生字段名）
            "target": r.get("tgt_id") or r.get("target", ""),
            # type：关系类型（relationship 字段），如"任职于""属于"
            "type": r.get("relationship") or r.get("type", ""),
            # description：关系描述，融合后一并喂给 LLM 作为证据
            "description": r.get("description", ""),
        # 单条关系标准化结束
        })

    # 召回统计日志：按 mode 区分（哪路命中多少一目了然）
    log.info("lightrag_recall", mode=mode, n_entities=len(norm_entities), n_chunks=len(chunks))
    # 标准结构返回：source 带 mode 后缀，下游合并时可区分来自哪一路
    return {
        # 图谱侧实体列表
        "entities": norm_entities,
        # 图谱侧关系列表
        "relations": norm_relations,
        # 文本片段列表（含 score，供融合时参考）
        "chunks": chunks,
        # LightRAG 原始引用元数据，透传给 Java 端做溯源
        "references": references,
        # 来源标记：lightrag_naive / lightrag_local / lightrag_mix
        "source": f"lightrag_{mode}",
    # 标准返回结构结束
    }
