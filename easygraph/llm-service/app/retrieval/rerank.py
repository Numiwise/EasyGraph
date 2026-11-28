# 模块定位：问答子管道的重排环节，决定最终哪些片段有资格进 prompt
"""cross-encoder 重排 + 阈值过滤（llm-service 是唯一重排入口）。"""
# 模块职责：把 Java 传入的 LightRAG 召回候选按与问题的相关性重新排序，
# 取 top_k 作为最终证据集。
#
# 在 langgraph 流程里的位置：
#   filter → merge → 【rerank】 → build_prompt → generate
# 本模块就是问答子管道里的重排步骤（被 graphs/answer.py 的 rerank_node 调用）。
#
# 为什么是"一次 reranker"而不是两层：
# - LightRAG 内层 rerank 的分数不透出到 /query/data（只返回顺序），壳侧拿不到，
#   再叠一层 LLM 打分只能"各排各的"，钱花两份、效果不到一份；
# - 因此内层 rerank 关闭（Java 的 queryContext 固定 enable_rerank=false），壳侧统一用
#   SiliconFlow 的 cross-encoder rerank 接口打一次分。
#
# 处理流程：
# 1. 候选来自单路（LightRAG 已召回、Java 已按主题裁剪），按 chunk_id 去重
# 2. 送 reranker 打分（0-1）
# 3. 低于 RERANK_MIN_SCORE 的丢弃，按分数取 top_k（用户可调 1~20）
#
# 出错后果：reranker 不可用（未配置 / 超时 / 非 2xx / 返回结构异常）时
# 退化为原顺序，问答不中断——rerank 是增强而非必经环节。
from __future__ import annotations

# json：解析 rerank 接口响应
import json
# logging：记录降级与统计
import logging
# Any：chunk 是各路召回拼接的 dict，结构不完全统一
from typing import Any

# httpx：rerank 接口是普通 HTTP POST，无需 langchain 封装
import httpx

# get_settings：读 rerank 地址 / key / 模型 / 阈值等配置
from app.settings import get_settings

# 模块级 logger，日志名 = "app.retrieval.rerank"
log = logging.getLogger(__name__)

# RRF 平滑常数：中文文献/RAG 实践常用 60，作用是压低头几名之间的分差
RRF_K = 60


# 取主键：聚合与回填必须共用同一套 id，字段名差异在这里一次性抹平
def _chunk_id(c: dict[str, Any]) -> str:
    """llm_rerank 内部工具：取 chunk 的业务主键（兼容 lightrag/BM25 两套字段名）。"""
    # 在 llm_rerank 步骤内部使用：聚合去重和回填 rerank 分数都要靠这个 id 对齐
    # LightRAG 用 chunk_id、BM25 用 id；两者都没有则返回空串，调用方据此丢弃脏数据
    return c.get("chunk_id") or c.get("id") or ""


# RRF 聚合：按 chunk_id 合并同一片段的多次命中，用名次而非分数来融合各路证据
def _rrf_aggregate(chunks: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """llm_rerank 第 1 步：按 chunk_id 聚合各路候选，并计算 RRF 分。

    在 langgraph 流程里的位置：llm_rerank 步骤的第一小步（merge_dedup 之后）。

    原理（RRF，Reciprocal Rank Fusion）：同一条 chunk 被多路召回是相关性信号——
    它分别在 3 条路的第 1、2、5 名，就贡献 1/(60+1) + 1/(60+2) + 1/(60+5)；
    只被一路召回则只加一份。比"分数取最大"更稳：各路 score 的量纲
    （cosine / BM25 / 图谱权重）根本不可比，只有名次是可比的。

    关键前提：候选必须携带"被哪几路命中、各路名次多少"。
    merge_node 去重时会把这些信息折叠进 _hits 字段；
    若 _hits 缺失（直接调用本函数的老路径），退化为单路 _rank/_recall_label，
    此时 RRF 仍是常数——所以调用方必须先过 merge_node。

    出错后果：无 id 的脏数据丢弃（无法与 reranker 返回的 index 对账）。
    """
    # chunk_id -> 聚合结果（dict 保序：首次出现序即 tie-break 顺序）
    agg: dict[str, dict[str, Any]] = {}
    # 逐条遍历候选池（merge_node 已去重，同一 chunk 只会出现一次）
    for c in chunks:
        # 取业务 id；缺失则说明这条无法参与聚合，直接丢弃
        cid = _chunk_id(c)
        # 空 id：没有任何主键，无法去重也无法回填分数，跳过
        if not cid:
            # 直接进入下一条候选
            continue

        # 取命中信息：优先用 merge_node 折叠出的 _hits（可能多路），
        # 缺失时退化为单路 _recall_label + _rank
        hits = c.get("_hits")
        if not isinstance(hits, list) or not hits:
            # 单路兜底：从扁平字段拼一个命中项
            label = str(c.get("_recall_label") or "")
            rank = c.get("_rank")
            hits = [{"label": label, "rank": rank if isinstance(rank, int) else 0}]

        # 先看这条 chunk_id 是否已经聚合过
        cur = agg.get(cid)
        # 第一次遇到这个 chunk_id：新建聚合记录
        if cur is None:
            # 首次命中：整条拷贝，后续在拷贝上累加内部字段，不改动原始 dict
            cur = dict(c)
            # RRF 累加器从 0 开始，后面多路命中会不断往上加
            cur["_rrf"] = 0.0
            # 来源路列表：记录这条 chunk 被哪几路命中过（前端溯源展示用）
            cur["_recall_labels"] = []
            # 放进聚合表，后续同 id 命中都往这条记录上合并
            agg[cid] = cur

        # 逐个命中路累加 RRF 分：名次越靠前（rank 越小）贡献越大
        for h in hits:
            if not isinstance(h, dict):
                continue
            label = str(h.get("label") or "")
            rank = h.get("rank")
            # 类型兜底：名次缺失或不是 int 时按 0 名算（等价于"该路只有它一条"）
            rank = rank if isinstance(rank, int) else 0
            # 多路命中：来源去重后记录（日志/前端可展示"证据来自哪几路"）
            if label and label not in cur["_recall_labels"]:
                # 同一路重复命中不重复记，只追加新出现的路
                cur["_recall_labels"].append(label)
            # 累加 RRF 分
            cur["_rrf"] += 1.0 / (RRF_K + rank + 1)

    # RRF 降序：多路命中且名次靠前的 chunk 排前面，作为送 reranker 的初排顺序
    return sorted(agg.values(), key=lambda x: x["_rrf"], reverse=True)


# 极值归一化：把 RRF 分压到 0-1，才能和 reranker 的分数量纲相加
def _normalize(values: list[float]) -> list[float]:
    """llm_rerank 内部工具：把一组正数归一化到 0-1（除以最大值）。"""
    # 在 langgraph 流程里的位置：llm_rerank 步骤内，RRF 分要压到和 rerank 分（0-1）同量纲
    # 出错后果：全 0 时返回全 0（不除零），融合公式仍可算
    # 取最大值作为分母
    peak = max(values) if values else 0.0
    # 无正值：没有可归一的基准，全部返回 0
    if peak <= 0:
        # 逐条给 0 分，长度与入参保持一致
        return [0.0 for _ in values]
    # 逐个除以峰值：最大值变 1.0，其余按比例落在 0-1
    return [v / peak for v in values]


# 外部打分：query 与每篇文档成对送 cross-encoder，失败一律返回 None 交给上层降级
async def _call_reranker(query: str, documents: list[str]) -> list[float] | None:
    """llm_rerank 内的外部调用：调 cross-encoder rerank 接口，返回与 documents 下标对齐的分数。"""
    # 在 langgraph 流程里的位置：llm_rerank 步骤内唯一的外部网络调用
    # 兼容 Cohere 风格响应：{"results": [{"index": 0, "relevance_score": 0.87}, ...]}
    # （SiliconFlow 的 /v1/rerank 即为此格式）。
    #
    # 出错后果：未配置地址 / 网络失败 / 非 2xx / 结构异常时返回 None，
    # 由调用方降级为纯 RRF 顺序；绝不抛异常打断问答。
    # 读配置（lru_cache 单例，纯内存）
    s = get_settings()
    # 没配地址：明确降级（本地开发不配 reranker 也能跑通整条链路）
    if not s.rerank_base_url:
        # 打一条 warning 说明是"没配置"而不是"调用失败"，便于区分排障方向
        log.warning("rerank_not_configured")
        # 返回 None 作为"不可用"信号，调用方据此走纯 RRF 分支
        return None

    # 请求体：SiliconFlow/Cohere 兼容字段；top_n 给满，保证每条都有分
    payload = {
        # 模型名：走配置里的 rerank 模型（如 bge-reranker 系列）
        "model": s.rerank_model,
        # 用户原始问题：cross-encoder 会把 query 与每条文档成对编码后打分
        "query": query,
        # 待打分文档正文列表：顺序即下标，回填分数时靠 index 对齐
        "documents": documents,
        # top_n 给满：要求接口对每条文档都返回分数，缺分会当 0 处理
        "top_n": len(documents),
        # 不回传原文：省带宽，原文我们本地已有
        "return_documents": False}
    # 鉴权头：key 为空时不带（部分自建网关不需要鉴权）
    headers = {"Authorization": f"Bearer {s.rerank_api_key}"} if s.rerank_api_key else {}

    # 整个网络往返包 try：任何异常都走降级，不让 reranker 抖动拖垮问答
    try:
        # 独立 client：rerank 是查询链路里的一次性短请求，用完即关无需复用连接池
        async with httpx.AsyncClient(timeout=float(s.rerank_timeout)) as client:
            # POST 打分请求；超时由 settings 的 rerank_timeout 控制，卡住也不会拖死整个问答
            resp = await client.post(s.rerank_base_url, json=payload, headers=headers)
            # 非 2xx（401 鉴权失败 / 429 限流 / 500 服务端错）直接抛，统一走降级
            resp.raise_for_status()
            # 解析 JSON 响应体（结构异常会在这里抛出，同样落入下面的 except）
            data = resp.json()
    # 任何异常（超时/连接失败/4xx/5xx/JSON 坏）都收敛到这里，绝不上抛
    except Exception as e:
        # 网络/超时/限流/解析失败统一降级：记录原因后返回 None
        log.warning(f"rerank_request_failed: {e}")
        # 返回 None 让调用方走纯 RRF 顺序，问答继续
        return None

    # 兼容 results / data 两种包法（Cohere 系是 results，部分自建网关包成 data）
    results = data.get("results") if isinstance(data, dict) else None
    # results 为空时再尝试 data 字段，兼容更多服务端实现
    if results is None and isinstance(data, dict):
        # 退一步读 data 字段
        results = data.get("data")
    # 结果既不是列表又为空：说明接口返回了非预期结构，按不可用处理
    if not isinstance(results, list) or not results:
        # 只截前 200 字打日志，避免超长响应体刷屏
        log.warning(f"rerank_empty_result: {json.dumps(data, ensure_ascii=False)[:200]}")
        # 返回 None 降级
        return None

    # 按 index 回填：先铺一排 0 分，接口没返回的位置就保持 0
    scores = [0.0] * len(documents)
    # 逐条处理接口返回的打分结果
    for item in results:
        # 非 dict 条目无法读字段，跳过（防御脏数据）
        if not isinstance(item, dict):
            # 这条结果整体不可用，不影响其他条目继续回填
            continue
        # 该分数对应的文档下标
        idx = item.get("index")
        # 相关性分数（0-1，越大越相关）
        score = item.get("relevance_score")
        # index 越界/非整数、分数非法的条目跳过（单条脏数据不污染整体）
        if not isinstance(idx, int) or not 0 <= idx < len(documents):
            # 下标不合法：这条分数无法对到任何文档，丢弃
            continue
        # 分数可能是字符串，统一转 float；转换失败说明是脏数据
        try:
            # 就地填入对应下标
            scores[idx] = float(score)
        # 值为 None / 非数字字符串时 float() 会抛这两类异常
        except (TypeError, ValueError):
            # 转换失败：保留该位置默认的 0 分，继续处理下一条
            continue
    # 返回与 documents 下标严格对齐的分数列表
    return scores


# 重排入口：给图里的 rerank 节点调用，返回可直接拼进 prompt 的证据列表
async def rerank_chunks(
    # 用户问题：作为 reranker 的 query
    question: str,
    # 4 路召回合并后的候选（每条带 _recall_label / _rank）
    chunks: list[dict[str, Any]],
    # 最终保留条数；None 表示用配置里的 RERANK_TOP_K
    top_k: int | None = None) -> list[dict[str, Any]]:
    """llm_rerank 入口：4 路候选 → RRF 融合 → cross-encoder rerank → 阈值过滤 → top K。"""
    # 在 langgraph 流程里的位置：build_prompt 的前一步（llm_rerank 步骤的入口函数），
    # 由 graphs/chat.py 的 rerank_node 直接 await 调用。
    #
    # Args:
    #   question: 用户问题（reranker 的 query）
    #   chunks: 4 路召回合并后的候选（每条带 _recall_label / _rank）
    #   top_k: 最终保留条数；None 用配置 RERANK_TOP_K
    #
    # Returns: 重排后的 chunk 列表，每条带：
    #   rerank_score   cross-encoder 原始分（降级时为 None）
    #   rrf_score      归一化后的 RRF 分
    #   score          最终融合分（降序）
    #   _recall_labels 命中的召回路（溯源用）
    #
    # 出错后果：本函数自身不抛异常（reranker 失败已内部降级），
    # 最多返回空列表 / 极少证据，build_prompt 仍能拼出可用的 prompt。
    # 读配置（阈值、条数、融合权重都来自 settings）
    s = get_settings()
    # 最终条数：调用方显式传 top_k 优先，否则用配置默认
    final_k = top_k or s.rerank_top_k

    # Step 1: 聚合 + RRF（替代原来的"按 id 去重 + 分数取最高"）
    candidates = _rrf_aggregate(chunks)
    # 一路都没召回到（或全是无 id 的脏数据）：直接返回空，后面 prompt 里没有引用片段
    if not candidates:
        # 空证据集：build_prompt 会拼出"没有引用片段"的 prompt，问答仍可继续
        return []

    # Step 2: 只把 RRF 前 N 条送 reranker：控制单次请求体积与耗时
    candidates = candidates[: s.rerank_candidates]
    # 送打分：全文（仅防御超长 chunk），截断会削弱 reranker 判断依据
    docs = [
        # 取 chunk 正文；上限 rerank_doc_max_chars 字符，防单条超长拖慢打分
        (c.get("content") or "")[: s.rerank_doc_max_chars] for c in candidates]
    # 调 reranker；失败返回 None（不代表异常，只代表"这一层不可用"）
    rerank_scores = await _call_reranker(question, docs)

    # RRF 归一化：与 rerank 分（0-1）对齐后才可加权
    rrf_norm = _normalize([c["_rrf"] for c in candidates])

    # Step 3a: 降级分支——reranker 不可用时按 RRF 顺序截断
    if rerank_scores is None:
        # 记一条 warning：线上看到它说明 rerank 一直没生效，需要查配置/网络
        log.warning(f"rerank_fallback_rrf: n={len(candidates)}")
        # 把归一化后的 RRF 分同时写进三个分数字段，保持下游字段结构一致
        for c, rn in zip(candidates, rrf_norm):
            # 没有 rerank 分：显式写 None，前端/日志可据此判断走了降级
            c["rerank_score"] = None
            # RRF 分保留 4 位小数，避免日志里出现超长浮点
            c["rrf_score"] = round(rn, 4)
            # 降级时最终分就等于 RRF 分（排序依据不变）
            c["score"] = round(rn, 4)
        # 按 RRF 顺序取前 final_k 条作为证据
        return candidates[:final_k]

    # Step 3b: 正常分支——加权融合（rerank 主排序，RRF 保留多路命中信号）
    w = s.rerank_fusion_weight
    # 过阈值的候选收集在这里
    kept: list[dict[str, Any]] = []
    # 三路并行遍历：候选、它的 rerank 分、它的归一化 RRF 分
    for c, rs, rn in zip(candidates, rerank_scores, rrf_norm):
        # 记录 cross-encoder 原始分，便于排障时区分"模型打低分"还是"融合拉低"
        c["rerank_score"] = round(rs, 4)
        # 记录归一化 RRF 分
        c["rrf_score"] = round(rn, 4)
        # 融合分：rerank 占大头（默认 0.8），RRF 补充"多路命中"的共识信号
        c["score"] = round(w * rs + (1.0 - w) * rn, 4)
        # 阈值过滤：reranker 认为不相关的直接丢，不占 prompt 预算
        if rs >= s.rerank_min_score:
            # 通过阈值：进入最终证据集
            kept.append(c)

    # 按融合分降序（rerank 分相同时 RRF 高者在前）
    kept.sort(key=lambda x: x["score"], reverse=True)

    # 证据过少兜底：阈值是"绝对分"，不同 reranker 的分数量纲差别很大
    # （例如 Qwen3-Reranker 对不相关文档常给 1e-4 级，对最相关也只到 0.8），
    # 用户把 Top-K 调到 8 却只拿到 1 条时，模型很容易直接回答"资料不足"。
    # 策略：阈值优先，但至少补到 min(final_k, 3) 条（用融合分次优的候选补齐），
    # 既保留"明显不相关不进 prompt"的收益，又不会让证据段瘦成一条。
    min_keep = min(final_k, 3)
    # 当前保留数不足下限，且确实有候选可补
    if len(kept) < min_keep and candidates:
        # 用对象 id 判重：candidates 与 kept 里的 dict 是同一批对象引用
        picked = {id(c) for c in kept}
        # 按融合分从高到低补齐，已保留的跳过
        for c in sorted(candidates, key=lambda x: x["score"], reverse=True):
            # 补到下限就停
            if len(kept) >= min_keep:
                # 提前结束补齐循环
                break
            # 已在证据集里的跳过，避免重复
            if id(c) in picked:
                # 进入下一个候选
                continue
            # 补进来
            kept.append(c)
            # 记入已选集合
            picked.add(id(c))
        # 补齐后重新排序，保证交给提示词时仍是融合分降序
        kept.sort(key=lambda x: x["score"], reverse=True)

    # 完成日志：候选数 → 聚合数 → 保留数 → 最高分，用于观察召回与阈值是否合理
    log.info(
        # 一次拼完整条日志（相邻字符串会自动拼接），避免多行参数
        f"rerank_done: candidates={len(chunks)} aggregated={len(candidates)} "
        # 后半段：最终保留数与最高 rerank 分（降级时无分，记 None）
        f"kept={len(kept)} top_score={kept[0]['rerank_score'] if kept else None}")
    # 截到 final_k：控制进 prompt 的 token 预算
    return kept[:final_k]
