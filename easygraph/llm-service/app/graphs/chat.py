# 模块定位：问答图的 9 个节点与图定义，一条问题从 4 路召回走到流式答案
"""聊天工作流（重写版）—— 4 路召回 + 合并 + rerank + 拼 prompt + 调 GPT。"""
# 流程（langgraph 线性图，节点名即埋点 stage 名）：
#   1) build_bm25_index_node     从 LightRAG 拉全量 chunks → 建 BM25 索引（冷启动 / 定时重建）
#   2) load_topic_answers_node   加载每个 topic 的 answer_prompt
#   3) multi_recall_node         4 路并行召回（pure_rag / graph_local / graph_mix / bm25）
#   4) topic_filter_node         按 topic_ids 过滤 entities/relations
#   5) merge_dedup_node          合并去重（同名实体 / 重复关系）
#   6) rerank_node               RRF 融合 + 专用 cross-encoder reranker 重排 chunks
#   7) build_system_prompt_node  拼 system prompt（完全可控）
#   8) stream_chat_node          调 GPT 流式
#   9) build_evidence_node       收集证据子图
#
# rerank 架构（v2）：LightRAG 内层 rerank 已关闭（内层分数不透出，没必要重复付费），
# 壳侧只做一次 cross-encoder 重排：RRF 融合 4 路名次 → 取前 N 条送 SiliconFlow
# reranker → 融合分排序 + 阈值过滤 → top K 进 prompt。详见 retrieval/rerank.py。
#
# 业务流程归属：问答流水线（RAG）。被 routers/chat.py 的 /llm/chat/stream
# 调用：router 用 get_chat_graph() 拿编译好的图，ainvoke 一次跑完 9 节点，
# 再把 state 里的 delta_chunks 逐帧以 NDJSON 流式发给 Java 壳。
#
# 原理（langgraph 节点机制）：StateGraph(ChatState) 注册节点 + add_edge 定义
# 顺序，每个节点 state→partial dict，返回值 merge 回全局状态。同步节点内部
# 用 asyncio.new_event_loop() 包一层跑 async 逻辑（langgraph 在线程池里执行
# 同步节点，所以可以新建 loop 而不干扰 FastAPI 主循环）。
from __future__ import annotations

# asyncio：并行 4 路召回（asyncio.gather）+ 同步节点内建临时事件循环
import asyncio
# logging：节点失败告警（容器 stdout）
import logging
# Any：LightRAG/LLM 返回结构宽容
from typing import Any

 
# StateGraph/END：langgraph 图构建 API
from langgraph.graph import END, StateGraph

# ChatState：聊天工作流全局状态容器
from app.graphs.state import ChatState
# BM25 三件套：索引就绪判断 / 建索引 / 关键词召回
from app.retrieval.bm25_recall import bm25_recall, build_bm25_index, is_index_ready
# LightRAG 多模式召回包装（naive/local/mix 等）
from app.retrieval.lightrag_recall import lightrag_recall
# RRF 融合 + 专用 cross-encoder reranker（壳侧唯一一次重排）
from app.retrieval.rerank import rerank_chunks

# 模块级 logger：节点内的降级/失败日志都走它（名字 = app.graphs.chat）
log = logging.getLogger(__name__)


# ============== 节点函数 ==============

# 节点 1（入口）：确保 BM25 索引就绪，未就绪才拉全量 chunks 重建一次
def build_bm25_index_node(state: ChatState) -> dict[str, Any]:
    """问答图第 1 节点（entry）：BM25 索引没建好就建一次（从 LightRAG 拉全量 chunks）。"""
    # 在 langgraph 流程里的位置：问答图第 1 个节点（entry），
    # 顺序：build_bm25 → load_answers → multi_recall → topic_filter → merge_dedup
    #       → rerank → build_prompt → stream_chat → build_evidence
    #
    # 简化：每 5 分钟重建一次（轻量任务）。这里只做"必要时建"。
    # 业务含义：BM25 是 4 路召回中唯一的关键词路——向量召回对专有名词/编号
    # 不敏感，BM25 补上精确匹配能力；索引内存态，进程重启即失效需重建。
    # 出错后果：LightRAG 不可达时建索引失败，只返回 failed 状态，
    # 后续 bm25_recall 会拿到空结果但不影响其他 3 路（降级不炸图）。
    # 索引已就绪直接返回：避免每次问答都重建（全量拉 chunks 是重操作）
    if is_index_ready():
        # 已就绪：写回状态供下游判断，热路径零额外开销
        return {"bm25_index_status": "ready"}

    # 建索引可能因 LightRAG 不可达失败，整段包 try 只降级不抛
    try:
        # 本节点是同步函数而 lightrag_recall 是 async：新建独立事件循环执行；
        # langgraph 会把同步节点丢线程池跑，所以这里的 loop 与 FastAPI 主循环互不干扰
        loop = asyncio.new_event_loop()
        # 设为当前线程的 loop（线程池线程默认没有 loop）
        asyncio.set_event_loop(loop)
        # 内层 try/finally 保证无论拉取成败都关闭 loop
        try:
            # 拉全量 chunks：question="*"（BM25 建索引不关心 query 内容）、
            # mode=naive（纯向量通道最快）、only_need_context=True（不调 LLM、
            # 只返回结构化上下文）、top_k=500（一次拉够建索引的量）
            result = loop.run_until_complete(lightrag_recall(
                # BM25 不在意 query，纯拉 chunks
                question="*",
                # 纯向量拿 chunks 最快
                mode="naive",
                # 只要上下文，不让 LightRAG 内部再调 LLM 作答（省钱省时）
                only_need_context=True,
                # 一次拉 500 个 chunk 够 demo 用
                top_k=500))
        # 收尾分支：异常也要释放 loop
        finally:
            # 无论成败都关 loop：泄漏 loop 会累积线程资源直到 OOM
            loop.close()
        # 用拉到的 chunks 建 BM25 索引（内存态，放模块级全局变量）
        build_bm25_index(result.get("chunks", []))
        # built 状态写回 state：排障时可区分"本次是冷启动建索引"还是"索引已就绪"
        return {"bm25_index_status": "built"}
    # 拉取/建索引的任何异常都在这里被吞掉，4 路降级成 3 路
    except Exception as e:
        # 建索引失败只告警不抛：BM25 一路缺席可接受，4 路变 3 路
        log.warning("bm25_build_failed", error=str(e))
        # failed 状态让下游知道这轮没有 BM25 参与
        return {"bm25_index_status": "failed"}


# 节点 2：加载各主题的回答要求，壳侧接口未就绪时以空表占位，下游按"（通用）"处理
def load_topic_answers_node(state: ChatState) -> dict[str, Any]:
    """问答图第 2 节点：加载每个 topic 的 answer_prompt（占位，待 Java 端实现查询接口）。"""
    # 在 langgraph 流程里的位置：问答图第 2 个节点（build_bm25 → 【load_answers】 → multi_recall）
    #
    # 业务含义：answer_prompt 是"该主题回答问题的风格/约束"（比如历史主题
    # 要求引用朝代），拼 prompt 时按主题注入。当前壳侧接口未就绪，返回空。
    # 出错后果：返回空 dict 时 build_prompt 节点会跳过主题段（不炸图）。
    # 占位实现：空 dict → 下游 build_prompt 的 topic_sections 为空 → prompt 用"（通用）"
    return {"answer_prompts": {}}


# 节点 3 的异步实现：gather 并发拉起 4 路召回，单路异常只让该路降级为空
async def multi_recall_node_async(state: ChatState) -> dict[str, Any]:
    """问答图第 3 节点：4 路并行召回。"""
    # 在 langgraph 流程里的位置：问答图第 3 个节点（merge_dedup 之前、topic_filter 之前）
    #
    # 关键：LightRAG 共享大图（workspace=all_topics），所有模式都基于同一张大图。
    # 业务含义：多路召回是 RAG 质量的核心——naive 路保向量语义、local 路保
    # 一跳图扩展、mix 路是图+向量混合（推荐主力）、bm25 路保关键词精确匹配，
    # 互补覆盖减少单路漏检。
    #
    # 原理（asyncio.gather）：4 个召回协程并发调度——每路都是 httpx 异步 IO，
    # 等待期间事件循环切换协程，总耗时≈最慢一路而非四路之和。
    # 出错后果：gather 传 return_exceptions=True，单路失败只丢那一路，
    # 其他路结果照常合并（可用性优先）。
    # 局部 import 避免模块加载顺序问题（observability 依赖较重）
    from app.observability import get_log_sink
    # 拿请求级日志 sink（request_id 由 main 中间件绑定）
    sink = get_log_sink()
    # 取用户问题（多路召回共用同一 query）
    question = state["question"]
    # 主题 id 列表：埋点带 topic 维度，Java 端按主题过滤日志
    topic_ids = state.get("topic_ids", [])
    # 召回开始埋点：记录问题长度 + 主题列表，后续 recall_done 事件与它配对
    sink.event(
        # 事件名：与 multi_recall_done 成对，可算召回阶段耗时
        event="multi_recall_start",
        # 模块名：后端按 module 过滤问答链路日志
        module="llm.graph.chat",
        # 文案带问题长度与主题，便于按规模/主题排查
        message=f"4 路召回开始 q_len={len(question)} topics={topic_ids}",
        # 主题 id 逗号拼接（日志表只有单值列）；无主题时留空
        topic_id=",".join(topic_ids) if topic_ids else "")

    # 局部 import time：算 4 路召回的总耗时
    import time as _t
    # 记开始时间：4 路总耗时（并行）是问答延迟的最大头之一
    t0 = _t.time()
    # 并行 4 路：每路是独立的协程调用，gather 并发调度
    # 内层 rerank 关闭后，召回广度就是壳侧 reranker 的候选池：配额相应放大
    tasks = [
        # naive=纯向量召回（pure RAG）：只按语义相似度取 chunks
        # pure RAG
        lightrag_recall(question, mode="naive", top_k=30),
        # local=关键词先锚定实体再 1 跳图扩展（graph_local）：实体周边子图
        # graph_local
        lightrag_recall(question, mode="local", top_k=30),
        # mix=向量+图谱混合（graph_mix）：LightRAG 推荐默认，覆盖最全
        # graph_mix（推荐）
        lightrag_recall(question, mode="mix", top_k=40),
        # bm25=内存关键词召回：与上面三路互补，精确命中专有名词
        # BM25
        bm25_recall(question, top_k=20)]
    # return_exceptions=True：某路抛异常不会炸掉整体，异常会作为结果返回
    results = await asyncio.gather(*tasks, return_exceptions=True)

    # 收集每路结果：四路各占一个 state key，下游 topic_filter 分别读取
    out: dict[str, Any] = {
        # 第 1 路：pure_rag（纯向量）
        "recall_pure_rag": {},
        # 第 2 路：graph_local（1 跳图扩展）
        "recall_graph_local": {},
        # 第 3 路：graph_mix（向量+图谱混合）
        "recall_graph_mix": {},
        # 第 4 路：bm25（关键词）
        "recall_bm25": {}}
    # 路标签与 tasks 顺序一一对应（zip 对齐）
    labels = ["recall_pure_rag", "recall_graph_local", "recall_graph_mix", "recall_bm25"]
    # 按顺序把每路结果归位
    for label, r in zip(labels, results):
        # isinstance(r, Exception)：gather+return_exceptions 下失败路返回异常对象
        if isinstance(r, Exception):
            # 单路失败记警告：label 指明是哪一路，error 是原始异常文本
            log.warning("recall_failed", label=label, error=str(r))
            # 单路失败降级：填空结构 + error 信息，保证下游 .get("chunks") 不炸
            out[label] = {"error": str(r), "chunks": [], "entities": [], "relations": []}
        # 成功路：结果本身就是标准结构
        else:
            # 成功路：标准结构 {entities, relations, chunks, source} 原样放入
            out[label] = r

    # 埋点：每路召回多少 chunk —— 4 路配额是否生效、哪路空手而归一目了然
    for label in labels:
        # 取该路 chunk 数（失败路为空列表，计数 0）
        chunks = out[label].get("chunks", [])
        # 事件名 recall_done_{label}：与 main.py 文档里的事件类型清单对应
        sink.event(
            # 事件名里带路名，后端可按前缀聚合四路
            event=f"recall_done_{label}",
            # 模块名
            module="llm.graph.chat",
            # 文案直出该路召回到的 chunk 数
            message=f"{label} 召回 {len(chunks)} chunks",
            # 主题 id
            topic_id=",".join(topic_ids) if topic_ids else "",
            # 结构化指标：路名 + chunk 数
            payload={"label": label, "n_chunks": len(chunks)})

    # 合并所有 chunks 给下游 RRF/重排：四路 chunk 混成一个候选池（含重复）
    # 必须带"来自哪一路 + 路内第几名"：RRF 只用名次，不用各路不可比的分数
    all_chunks: list[dict[str, Any]] = []
    # 按路遍历，保留"路名 + 路内名次"这两个 RRF 必需信息
    for label in labels:
        # enumerate 提供路内名次 rank（0 开始，第 1 名 rank=0）
        for rank, c in enumerate(out[label].get("chunks", [])):
            # 下划线前缀：内部透传字段，不进 Java 契约
            c["_recall_label"] = label
            # 记录该 chunk 在本路里的名次，供 RRF 公式使用
            c["_rank"] = rank
            # 追加进候选池（这里允许重复，聚合在 rerank 里做）
            all_chunks.append(c)
    # 下划线前缀：约定为"内部透传字段"，不进 Java 契约
    out["_all_chunks"] = all_chunks

    # 合并所有 entities / relations：图谱信息同样跨路汇总
    all_entities: list[dict[str, Any]] = []
    # 关系单独收集，后面与实体一起交给 merge_dedup 去重
    all_relations: list[dict[str, Any]] = []
    # 逐路把实体/关系摊平到两个大列表
    for label in labels:
        # 实体与关系分别累加（去重在 merge_dedup 节点做）
        all_entities.extend(out[label].get("entities", []))
        # 关系同样累加（同一条关系可能被多路召回）
        all_relations.extend(out[label].get("relations", []))

    # 标记每个 entity 来自哪路（用于溯源）：前端证据图可展示"这个实体是谁召回的"
    for label in labels:
        # 遍历该路的实体，逐条打来源标记
        for e in out[label].get("entities", []):
            # setdefault：已有该 key 不覆盖，防止重复标记
            e.setdefault("source_recall", label)

    # 合并结果写回 state（raw = 未过滤未去重的原始合集）
    out["merged_entities_raw"] = all_entities
    # 关系原始合集同样写回，topic_filter 节点消费
    out["merged_relations_raw"] = all_relations

    # 计算并行召回总耗时（毫秒）并埋点：多路并行是否真的省时间就看这条
    duration = int((_t.time() - t0) * 1000)
    # 完成埋点：带上去重前 chunk 总数与实体/关系数，是判断召回是否空手的关键指标
    sink.event(
        # 事件名：与 multi_recall_start 成对
        event="multi_recall_done",
        # 模块名
        module="llm.graph.chat",
        # 文案里点明"去重前"，避免和 rerank 后的数量混淆
        message=f"4 路召回合并完: {len(all_chunks)} chunks (去重前)",
        # 主题 id
        topic_id=",".join(topic_ids) if topic_ids else "",
        # 4 路并行总耗时（毫秒），正常情况下≈最慢一路
        duration_ms=duration,
        # 结构化指标：chunk / entity / relation 三个维度
        payload={"total_chunks_before_dedup": len(all_chunks), "n_entities": len(all_entities), "n_relations": len(all_relations)})
    # 把四路结果 + 合并结果一起 merge 回全局 state
    return out


# 节点 3：langgraph 里注册的同步壳，内部新建事件循环驱动上面的异步实现
def multi_recall_node(state: ChatState) -> dict[str, Any]:
    """多路召回的同步包装（问答图第 3 节点；langgraph 同步节点内跑 async 逻辑）。"""
    # langgraph 里注册的是这个同步函数，真正的活由上面的 *_async 版本干。
    #
    # 原理：langgraph 会把同步节点函数丢进线程池执行（不阻塞 FastAPI 主事件
    # 循环），所以线程池线程内新建独立 loop 是安全的；出错后果：gather 返回的
    # 异常已在内部处理，只有 loop 本身崩溃才会抛出（极罕见）。
    # 新建线程局部事件循环（线程池线程默认没有 loop）
    loop = asyncio.new_event_loop()
    # 设为当前线程的 loop，run_until_complete 才认它
    asyncio.set_event_loop(loop)
    # 无论成功失败都要关 loop
    try:
        # 阻塞直到 async 版 multi_recall 跑完并返回部分 state
        return loop.run_until_complete(multi_recall_node_async(state))
    # 收尾分支：异常也要释放 loop
    finally:
        # 保证 loop 释放，防线程池线程资源泄漏
        loop.close()


# 节点 4：主题隔离的执行点，顺带剔除两端实体都不存在的悬空关系
def topic_filter_node(state: ChatState) -> dict[str, Any]:
    """问答图第 4 节点：按 topic_ids 过滤 entities/relations（关键：壳做主题隔离）。"""
    # 在 langgraph 流程里的位置：问答图第 4 个节点（multi_recall 之后、merge_dedup 之前）
    #
    # 业务含义：大图共享架构下，问答只应看到所问主题的知识——这一步是
    # "主题隔离"的执行点。当前是简化版（4 路全放行），完整版应读实体的
    # topic_ids 标签做精确过滤。
    # 出错后果：过滤过严会漏知识、过松会串主题；本实现宁松勿漏（保召回率）。
    # set 去重：同一 topic_id 出现多次无意义，set 加速成员判断
    topic_ids = set(state.get("topic_ids", []))

    # 上游 4 路合并的原始实体/关系（未去重未过滤）
    entities_raw = state.get("merged_entities_raw", [])
    # 关系原始合集（可能含悬空边，下面按实体集合过滤）
    relations_raw = state.get("merged_relations_raw", [])

    # 实体：source_recall 的"label"作为话题来源（简化：先用 4 路作伪 topic 标签，
    # 实际版应读 entity.topic_ids 列表）
    filtered_entities: list[dict[str, Any]] = []
    # 逐条过实体（当前实现全放行，保留循环是为了将来插入 topic 判断）
    for e in entities_raw:
        # 取实体来源路标签（multi_recall 节点打的 source_recall）
        src = e.get("source_recall", "")
        # 简化版：所有 4 路召回的实体都视为"大图范围"，不过滤
        # （真正的 topic_ids 过滤需要 LightRAG 抽实体时打 topic_id 标签 → ）
        filtered_entities.append(e)

    # 关系：要求 source/target 至少一端在过滤后实体集合
    # 实体名集合：O(1) 成员判断（列表会退化成 O(n²)）
    entity_names = {e.get("name", "") for e in filtered_entities}
    # 过滤后保留的关系
    filtered_relations: list[dict[str, Any]] = []
    # 逐条判断关系是否还有意义
    for r in relations_raw:
        # 悬空边过滤：两端都不在实体集合里的关系没有图谱意义
        if r.get("source") in entity_names or r.get("target") in entity_names:
            # 至少一端命中，保留这条关系
            filtered_relations.append(r)

    # 过滤结果写回 state：merge_dedup 节点消费这两个 key
    return {
        # 过滤后的实体（当前等于全量）
        "filtered_entities": filtered_entities,
        # 过滤后的关系（已去掉悬空边）
        "filtered_relations": filtered_relations}


# 节点 5：按实体名与关系三元组去重，避免同一证据在 prompt 里重复占用 token
def merge_dedup_node(state: ChatState) -> dict[str, Any]:
    """问答图第 5 节点：合并去重（跨主题同名实体 / 跨路重复关系）。"""
    # 在 langgraph 流程里的位置：问答图第 5 个节点（topic_filter 之后、rerank 之前）
    #
    # 业务含义：4 路召回必然重复（同一实体被 local 和 mix 都命中），不合并
    # 会导致 prompt 里同一实体出现 N 次——既浪费 token 又让 LLM 困惑。
    # 出错后果：name 为空的实体跳过（脏数据防御）；无异常路径（纯内存操作）。
    # 上游过滤后的实体/关系 + 全部 chunks（chunks 透传给 rerank）
    ents = state.get("filtered_entities", [])
    # 过滤后的关系
    rels = state.get("filtered_relations", [])
    # 4 路全部候选 chunk：本节点不去重，原样透传给 rerank 做 RRF 聚合
    all_chunks = state.get("_all_chunks", [])

    # 实体合并（按 name）：同名实体视为同一实体，保留最长描述
    by_name: dict[str, dict[str, Any]] = {}
    # 逐条归一实体
    for e in ents:
        # 实体名作为去重 key
        name = e.get("name", "")
        # 空名实体无法被引用，跳过
        if not name:
            # 没有名字：无法被关系引用，直接丢弃
            continue
        # 第一次出现这个名字
        if name not in by_name:
            # 首次出现：初始化合并后的实体记录
            by_name[name] = {
                # 实体名（去重 key，也是图谱节点 id）
                "name": name,
                # 实体类型（人物/朝代/元素等）
                "type": e.get("type", ""),
                # 描述先取首次出现的版本，后面遇到更长的再替换
                "description": e.get("description", ""),
                # source_recalls：该实体被哪几路召回过（溯源信息）
                "source_recalls": [e.get("source_recall", "")]}
        # 同名实体再次出现：合并信息
        else:
            # 重复出现：合并来源 + 保留更长的描述（信息量更大）
            existing = by_name[name]
            # 来源路去重：同一来源不重复记
            if e.get("source_recall", "") not in existing["source_recalls"]:
                # 新来源路才追加（前端据此展示"local,mix"这种多路命中）
                existing["source_recalls"].append(e.get("source_recall", ""))
            # 描述择优：取较长的那条（启发式，长描述通常更完整）
            if len(e.get("description", "")) > len(existing["description"]):
                # 更长则覆盖，保留信息量更大的描述
                existing["description"] = e["description"]

    # 关系合并（按 src+tgt+type）：三元组相同视为同一条关系
    by_key: dict[tuple, dict[str, Any]] = {}
    # 逐条归一关系
    for r in rels:
        # 三元组 key：(源实体, 目标实体, 关系类型)
        key = (r.get("source", ""), r.get("target", ""), r.get("type", ""))
        # 缺一端的悬空边跳过
        if not key[0] or not key[1]:
            # 悬空边：图谱里画不出这条边，丢弃
            continue
        # 首次出现这个三元组才记
        if key not in by_key:
            # 首次出现才保留（后出现的重复关系直接丢弃，不比较描述）
            by_key[key] = {
                # 源实体名
                "source": key[0],
                # 目标实体名
                "target": key[1],
                # 关系类型
                "type": key[2],
                # 关系描述（保留首次出现的版本）
                "description": r.get("description", "")}

    # 去重后结果写回 state；chunks 原样透传（rerank 节点用）
    return {
        # 按 name 去重后的实体列表
        "merged_entities": list(by_name.values()),
        # 按三元组去重后的关系列表
        "merged_relations": list(by_key.values()),
        # 透传给 rerank
        "_all_chunks": all_chunks}


# 节点 6 的异步实现：先用 RRF 融多路名次，再送 cross-encoder 逐对打分精排
async def rerank_node_async(state: ChatState) -> dict[str, Any]:
    """问答图第 6 节点（llm_rerank）：RRF 融合 + 专用 cross-encoder reranker 重排（壳侧唯一一次重排）。"""
    # 在 langgraph 流程里的位置：问答图第 6 个节点
    # （merge_dedup → 【llm_rerank】 → build_prompt）
    #
    # 业务含义：4 路召回的 chunk 池噪声大，且各路分数量纲不可比（cosine / BM25 /
    # 图谱权重）。这里先用 RRF 按名次融合，再用 cross-encoder 逐对打分，把最相关
    # 的 top K 送进 prompt——决定最终答案质量。
    # 出错后果：rerank_chunks 内部已做降级（reranker 不可用则按 RRF 顺序），
    # 本节点不会因 reranker 抖动炸图。
    from app.observability import get_log_sink
    # 请求级日志 sink
    sink = get_log_sink()
    # 取 4 路合并的全部候选 chunks（带 _recall_label / _rank）
    chunks = state.get("_all_chunks", [])
    # rerank 开始埋点：候选数量是成本指标
    sink.event(
        # 事件名：与 rerank_done 成对
        event="rerank_start",
        # 模块名
        module="llm.graph.chat",
        # 文案带候选数，便于判断这轮 rerank 的规模
        message=f"rerank {len(chunks)} 候选",
        # 结构化指标：候选数量
        payload={"n_candidates": len(chunks)})
    # 局部 import time：算 rerank 耗时
    import time as _t
    # 计时：一次 HTTP rerank + 融合计算
    t0 = _t.time()
    # RRF 融合 → 取前 N 送 reranker → 融合分 + 阈值 → top K
    reranked = await rerank_chunks(state["question"], chunks)
    # 计算耗时（毫秒）
    duration = int((_t.time() - t0) * 1000)
    # rerank 完成埋点：top_score 反映"最强证据有多强"，可预警召回质量
    sink.event(
        # 事件名：与 rerank_start 成对
        event="rerank_done",
        # 模块名
        module="llm.graph.chat",
        # 文案：保留条数 / 候选条数
        message=f"rerank 完成: top {len(reranked)} 从 {len(chunks)} 候选",
        # rerank 阶段耗时（毫秒），含一次外部 HTTP 调用
        duration_ms=duration,
        # 结构化指标：融合分与原始 rerank 分（降级时 rerank 分为 None）
        payload={
            # 最终保留条数
            "n_reranked": len(reranked),
            # 最高融合分：为 0 说明这轮证据很弱
            "top_score": reranked[0].get("score") if reranked else 0,
            # 最高 cross-encoder 原始分：None 说明走了降级分支
            "top_rerank_score": reranked[0].get("rerank_score") if reranked else None})
    # 重排结果写回 state：build_prompt 节点按此拼"引用片段"段
    return {"reranked_chunks": reranked}


# 节点 6：langgraph 里注册的同步壳，转调上面的异步重排实现
def rerank_node(state: ChatState) -> dict[str, Any]:
    """rerank 的同步包装（问答图第 6 节点；线程池内跑 async，原理同 multi_recall_node）。"""
    # 线程池线程内新建独立事件循环
    loop = asyncio.new_event_loop()
    # 设为当前线程的 loop
    asyncio.set_event_loop(loop)
    # 保证 loop 一定被关闭
    try:
        # 阻塞执行 async 版 rerank 节点
        return loop.run_until_complete(rerank_node_async(state))
    # 收尾分支
    finally:
        # 释放 loop，防泄漏
        loop.close()


# 节点 7：把主题要求、实体表、关系表与引用片段按固定模板拼成 system prompt
def build_system_prompt_node(state: ChatState) -> dict[str, Any]:
    """问答图第 7 节点：拼 system prompt（完全可控）。"""
    # 在 langgraph 流程里的位置：问答图第 7 个节点（rerank 之后、stream_chat 之前）
    #
    # 业务含义：这是 RAG 的"组装车间"——把主题级回答要求、实体表、关系表、
    # rerank 后的引用片段按固定模板组装成最终 system prompt，注入 5 条回答
    # 约束（基于检索、显式跨主题、引用编号、不编造、术语一致）抑制幻觉。
    # 出错后果：纯字符串拼装无异常路径；字段缺失时各段为空表/（通用）占位。
    # 主题列表：决定"涉及主题"段有几节
    topic_ids = state.get("topic_ids", [])
    # 主题级回答要求（load_topic_answers 节点产出，当前为空）
    answer_prompts = state.get("answer_prompts", {}) or {}
    # 去重后的实体/关系（merge_dedup 产出）
    entities = state.get("merged_entities", [])
    # 去重后的关系（merge_dedup 产出）
    relations = state.get("merged_relations", [])
    # rerank 排序后的 chunks（rerank_node 产出，已按融合分降序）
    chunks = state.get("reranked_chunks", [])

    # 主题级回答 prompt 段：每个主题一个小节
    topic_sections: list[str] = []
    # 一个主题一节，顺序与前端传的 topic_ids 一致
    for tid in topic_ids:
        # 取该主题的 answer_prompt（当前占位实现为空串）
        ap = answer_prompts.get(tid, "")
        # strip：ap 为空时只剩标题行，避免空洞小节
        topic_sections.append(f"### 主题 {tid}\n{ap}".strip())

    # 实体表：Markdown 表格比 JSON 省 token 且 LLM 阅读友好
    entity_table_lines = ["| 实体名 | 类型 | 召回源 | 描述 |", "|---|---|---|---|"]
    # 截前 50 个实体：太多会撑爆 prompt（token 成本），50 已足够上下文
    for e in entities[:50]:
        # 来源路合并展示（多路命中显示"local,mix"），空则 "?" 占位
        srcs = ",".join(e.get("source_recalls", [])) or "?"
        # 描述截 80 字：表格单元格太长会把表格挤变形
        entity_table_lines.append(f"| {e['name']} | {e.get('type','')} | {srcs} | {e.get('description','')[:80]} |")
    # 拼成完整实体表文本
    entity_table = "\n".join(entity_table_lines)

    # 关系表：同样 Markdown 表格，只列三元组不列描述（省 token）
    rel_table_lines = ["| 源 | 目标 | 类型 |", "|---|---|---|"]
    # 与实体一样截前 50 条，控制 prompt 体积
    for r in relations[:50]:
        # 同样截 50 条关系
        rel_table_lines.append(f"| {r['source']} | {r['target']} | {r.get('type','')} |")
    # 拼成完整关系表文本
    rel_table = "\n".join(rel_table_lines)

    # chunks（按融合分降序）：带编号 [i]，LLM 引用时可直接引用编号
    # 条数已由 rerank 收敛（RERANK_TOP_K），这里放 chunk 全文——截断会让 LLM
    # 丢掉后半段的关键事实，是回答质量下降的常见原因
    chunk_lines = [f"[{i+1}] {c.get('content', '')}" for i, c in enumerate(chunks)]
    # 全部 top K 片段拼接（token 预算由 RERANK_TOP_K 控制）
    chunk_block = "\n".join(chunk_lines)

    # 最终 system prompt 模板：所有检索产物 + 回答约束一次成型；
    # chr(10) 是换行符（f-string 里不能直接写反斜杠换行进表达式）
    prompt = f"""你是 EasyGraph 学科助手，根据用户提问和 4 路检索融合结果给出准确回答。

## 涉及主题
{chr(10).join(topic_sections) if topic_sections else "（通用）"}

## 用户提问
{state.get("question", "")}

## 检索到的实体（4 路召回 + 跨路去重后）
{entity_table}

## 检索到的关系
{rel_table}

## 引用片段（reranker 重排后 top {len(chunks)}，按相关度降序）
{chunk_block}

## 回答要求
1. 严格基于上述主题知识 + 4 路检索融合结果回答\n2. 跨主题关联时显式说明（"在 X 主题中...，在 Y 主题中..."）\n3. 答案须引用具体实体名/关系名/片段编号\n4. 不要编造图中没有的实体或关系\n5. 使用与主题一致的术语风格
"""
    # 完整 prompt 写回 state：stream_chat 节点消费
    return {"system_prompt": prompt}


# 节点 8 的异步实现：astream 逐段消费，累积成保序的 delta 列表
async def stream_chat_node_async(state: ChatState) -> dict[str, Any]:
    """问答图第 8 节点：调 GPT 流式生成。"""
    # 在 langgraph 流程里的位置：问答图第 8 个节点（build_prompt 之后、build_evidence 之前）
    #
    # 业务含义：问答流水线的"出口"——拿 build_prompt 拼好的 system prompt +
    # 用户问题调 LLM，流式消费每个 delta。
    # 原理（astream）：langchain 的 astream 返回异步迭代器，每收到一小段生成
    # 就立即处理，事件循环不被单次长生成阻塞；delta 累积在列表里保序。
    # 出错后果：LLM 网络/超时异常被捕获 → 返回 error + 空 delta，router 层
    # 会发 error 帧给 Java；不捕获会炸掉整个 SSE 流。
    from app.clients.openai_chat import get_chat_model

    # 延迟导入：日志 sink 只在真正需要落盘时加载，避免模块级循环依赖
    from app.observability import get_log_sink
    # 请求级日志 sink
    sink = get_log_sink()
    # 单例 ChatOpenAI 客户端（streaming=True 已配置）
    chat = get_chat_model()
    # 拼 prompt 节点产出的完整 system prompt
    system = state.get("system_prompt", "")
    # 用户原始问题
    question = state.get("question", "")

    # 记 LLM 调用前：模型名 + prompt 预览（前 200 字）+ 入参 token 估算
    sink.llm_call(
        # 事件名：与 llm_chat_done 成对，可算单次 LLM 耗时
        event="llm_chat_call",
        # system prompt 全文（sink 内部会截断预览）
        system=system,
        # 用户问题
        user=question,
        # hasattr 防御：mock 客户端可能没有 model_name 属性
        model=chat.model_name if hasattr(chat, "model_name") else "chat")

    # 累积所有 delta 片段（保序），最后 join 成完整回答
    full_text_parts: list[str] = []
    # 局部 import time：算 LLM 生成耗时
    import time as _t
    # 计时：LLM 生成耗时是问答延迟的主要组成
    t0 = _t.time()
    # 流式消费包 try：LLM 抖动不能让整个 SSE 流崩掉
    try:
        # astream 异步迭代：每收到一段生成文本就 append，全程不阻塞事件循环
        async for chunk in chat.astream(f"{system}\n\n用户问题：{question}"):
            # chunk.content 是该 delta 的文本；非 Message 结构时降级 str()
            content = chunk.content if hasattr(chunk, "content") else str(chunk)
            # 空片段跳过（有的 provider 会发空 delta）
            if content:
                # 非空才累积，避免回答里出现无意义空串
                full_text_parts.append(content)
    # LLM 连接失败 / 超时 / 鉴权失败都会落到这里
    except Exception as e:
        # 失败埋点：ERROR 级 + 堆栈，Java 端能看到"流中断在哪"
        sink.event(
            # 事件名：LLM 调用失败
            event="llm_chat_error",
            # ERROR 级别：触发后端告警
            level="ERROR",
            # 模块名
            module="llm.graph.chat",
            # 文案说明是流式调用失败
            message="LLM chat 流失败",
            # 异常文本：排障第一现场
            error_stack=str(e))
        # 本地日志 + 返回空 delta：router 层据此发 error 帧而非裸断流
        log.error("gpt_stream_failed", error=str(e))
        # 空 delta + error 让 router 能发结构化错误帧
        return {"delta_chunks": [], "error": str(e)}

    # 完整回答文本（length 用于日志/token 估算）
    full_text = "".join(full_text_parts)
    # 生成耗时（毫秒）
    duration = int((_t.time() - t0) * 1000)
    # 记 LLM 响应（带 token 估算）：出参 token 数用于成本核算
    sink.llm_response(text=full_text, model=chat.model_name if hasattr(chat, "model_name") else "chat")
    # chat 完成埋点：字符数 + 耗时
    sink.event(
        # 事件名：与 llm_chat_call 成对
        event="llm_chat_done",
        # 模块名
        module="llm.graph.chat",
        # 文案：回答字符数 + 生成耗时
        message=f"chat 完成: {len(full_text)} chars, {duration}ms",
        # 生成耗时（毫秒）
        duration_ms=duration,
        # 结构化指标：回答长度
        payload={"response_len": len(full_text)})
    # delta 列表写回 state：router 层逐帧 yield 给 Java（保序还原流式效果）
    return {"delta_chunks": full_text_parts}


# 节点 8：langgraph 里注册的同步壳，转调上面的异步流式实现
def stream_chat_node(state: ChatState) -> dict[str, Any]:
    """stream_chat 的同步包装（问答图第 8 节点；线程池内跑 async，原理同 multi_recall_node）。"""
    # 线程池线程内新建独立事件循环
    loop = asyncio.new_event_loop()
    # 设为当前线程的 loop
    asyncio.set_event_loop(loop)
    # 保证 loop 一定被关闭
    try:
        # 阻塞执行 async 版流式生成（内部完成全部 delta 消费后返回）
        return loop.run_until_complete(stream_chat_node_async(state))
    # 收尾分支
    finally:
        # 释放 loop
        loop.close()


# 节点 9（终点）：把去重后的实体关系打包成证据子图，供前端可视化答案来源
def build_evidence_node(state: ChatState) -> dict[str, Any]:
    """问答图第 9 节点（终点）：收集证据子图——问答的"可解释性出口"。"""
    # 在 langgraph 流程里的位置：问答图第 9 个节点（终点，stream_chat 之后）
    #
    # 业务含义：把去重后的实体/关系打包成 evidence_graph，前端渲染证据图、
    # Java 写 message.evidence_graph 字段——让"答案是怎么来的"可视化。
    # 出错后果：字段缺失时给空列表，evidence 帧会被 router 层跳过。
    # 打包去重后的实体/关系为证据子图（与 prompt 里展示的一致）
    return {
        # 证据子图容器
        "evidence_graph": {
            # merge_dedup 产出的去重实体（带 source_recalls 溯源）
            "entities": state.get("merged_entities", []),
            # 去重后的关系三元组
            "relations": state.get("merged_relations", [])}}


# ============== 工作流 ==============

# 建图：注册 9 个节点并按流水线顺序连边，编译后交给 router 用 ainvoke 执行
def build_chat_graph():
    """构建 9 节点聊天工作流（问答图的定义处）。"""
    # 问答图的定义处：节点名 → 函数，边决定执行顺序
    #
    # 原理：langgraph StateGraph 注册节点 + 线性边，compile 后可 ainvoke；
    # 每个节点的返回值按 key merge 进 ChatState 传递给下一节点。
    # 出错后果：节点名/边定义错误在 compile 期抛出，属于启动期问题。
    # 以 ChatState 为状态容器建图
    workflow = StateGraph(ChatState)

    # 注册 9 个节点（名字即埋点 stage 名，与论文叙述一一对应）
    workflow.add_node("build_bm25", build_bm25_index_node)
    # 第 2 节点：加载主题级 answer_prompt（当前占位）
    workflow.add_node("load_answers", load_topic_answers_node)
    # 第 3 节点：4 路并行召回
    workflow.add_node("multi_recall", multi_recall_node)
    # 第 4 节点：按主题过滤实体/关系
    workflow.add_node("topic_filter", topic_filter_node)
    # 第 5 节点：实体/关系去重
    workflow.add_node("merge_dedup", merge_dedup_node)
    # 第 6 节点：RRF + cross-encoder 重排
    workflow.add_node("rerank", rerank_node)
    # 第 7 节点：拼 system prompt
    workflow.add_node("build_prompt", build_system_prompt_node)
    # 第 8 节点：调 LLM 流式生成
    workflow.add_node("stream_chat", stream_chat_node)
    # 第 9 节点：打包证据子图
    workflow.add_node("build_evidence", build_evidence_node)

    # 入口：先确保 BM25 索引就绪（冷启动建一次，热路径零开销）
    workflow.set_entry_point("build_bm25")
    # 线性流水线：索引 → 主题答案
    workflow.add_edge("build_bm25", "load_answers")
    # 主题答案 → 4 路召回
    workflow.add_edge("load_answers", "multi_recall")
    # 4 路召回 → 主题过滤
    workflow.add_edge("multi_recall", "topic_filter")
    # 主题过滤 → 合并去重
    workflow.add_edge("topic_filter", "merge_dedup")
    # 合并去重 → 重排
    workflow.add_edge("merge_dedup", "rerank")
    # 重排 → 拼 prompt
    workflow.add_edge("rerank", "build_prompt")
    # 拼 prompt → 流式生成
    workflow.add_edge("build_prompt", "stream_chat")
    # 流式生成 → 证据子图
    workflow.add_edge("stream_chat", "build_evidence")
    # 图终点：ainvoke 返回最终 ChatState
    workflow.add_edge("build_evidence", END)

    # compile 校验图结构并产出可执行对象
    return workflow.compile()


# 模块级图缓存：None=未编译
_chat_graph = None


# 单例入口：编译一次全进程复用；图本身无状态，状态在每次 ainvoke 传入的 ChatState 里
def get_chat_graph():
    """懒加载单例图（routers/chat.py 每次请求调用）。"""
    # 原理：compile 只发生一次，之后所有请求复用同一张编译好的图（图本身
    # 无状态，状态在 ainvoke 传入的 ChatState 里，并发安全）。
    # 出错后果：首次调用若 compile 失败会抛给该请求，后续调用重试初始化。
    # 写回模块级变量需要 global 声明
    global _chat_graph
    # 惰性初始化：进程内只 compile 一次
    if _chat_graph is None:
        # 首次请求时才真正建图（health 探活可提前暴露依赖问题）
        _chat_graph = build_chat_graph()
    # 返回编译好的图给 router 执行 ainvoke
    return _chat_graph
