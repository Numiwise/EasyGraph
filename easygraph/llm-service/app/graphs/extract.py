# 模块定位：抽取图的定义与节点实现，一条文档从原文进、到打标实体出
"""langgraph extract 工作流（文档抽取）—— 全节点埋点。"""
# 业务流程归属：知识抽取流水线（上传文档 → 抽实体/关系 → 主题打标 → 返回壳层入库）。
#
# 在 langgraph 流程里的位置（这条是"抽取图"，不是问答图）：
#   load_topic_prompt → call_lightrag_extract → tag_with_topic → return_to_java
# 对照问答图：bm25 → multi_recall → topic_filter → merge_dedup → llm_rerank
#            → build_prompt → stream_chat → build_evidence
# 两张图共用同一份 ChatState/ExtractState 传参约定：节点返回 partial dict，merge 回全局状态。
#
# 各节点职责：
#   1) load_topic_prompt_node  读 PROMPT_DIR/entity_type/{topic_id}.yml
#   2) call_lightrag_extract_node  调 lightrag.ainsert 抽实体
#   3) tag_with_topic_node  给每个 entity/relation 写 topic_id
#   4) persist_metadata_node  把 entities/relations 写回 PG 业务表（可选：暂存内存）
#   5) return_to_java_node  把结果打包返给 Java 壳
#
# 每个节点都是纯函数（除了 langgraph 自己的 state 传参）。
#
# 被谁调用：routers/extract.py —— /llm/extract 同步端点走 get_extract_graph()
# 整图执行；/llm/extract/stream 流式端点为逐帧报进度直接调用各节点函数。
# 出错后果：任何节点返回 error 而不抛异常，整图仍能跑到 return_to_java，
# Java 壳拿到结构化错误后决定是否重试（SSE 端点会立刻发 error 帧）。
from __future__ import annotations

# asyncio：在同步节点函数里手动开事件循环跑 async 的 LightRAG 调用
import asyncio
# logging：节点内部失败告警（容器 stdout）
import logging
# os：预留（当前未直接使用，保留以便文件级调试）
import os
# re：拆 LightRAG 的 source_id 字符串（形如 "chunk-001#chunk-002"）
import re
# time：埋点耗时统计
import time
# Path：跨平台拼接 prompt 目录路径（lightrag_prompt_dir 来自 settings）
from pathlib import Path
# Any：LightRAG 返回结构不完全可控，宽容类型
from typing import Any

# yaml：读主题级抽取 prompt 的 yml 文件（Java 壳与 Python 共享的格式）
import yaml
# StateGraph/END：langgraph 图构建 API；END 是终止节点的特殊标记
from langgraph.graph import END, StateGraph

# ExtractState：本工作流的全局状态容器（TypedDict）
from app.graphs.state import ExtractState
# get_log_sink：拿当前请求的日志推送器（request_id 由 main 中间件绑定）
from app.observability import get_log_sink
# get_settings：读 prompt 目录等配置
from app.settings import get_settings

# 模块级 logger：节点内的成功/失败日志都走它（名字 = app.graphs.extract）
log = logging.getLogger(__name__)


# ============== 节点函数 ==============

# 节点 1：读主题级 yml，决定这次抽取按哪套学科风格识别实体与关系
def load_topic_prompt_node(state: ExtractState) -> dict[str, Any]:
    """抽取图第 1 节点：从 PROMPT_DIR/entity_type/{topic_id}.yml 读主题专属 prompt。"""
    # 在 langgraph 流程里的位置：抽取图的第 1 个节点（call_lightrag_extract 的上一跳）
    #
    # 业务含义：不同学科主题的实体类型体系不同（历史主题抽"人物/朝代"，
    # 化学主题抽"元素/反应"），主题级 yml 就是让 LightRAG 按学科风格抽取。
    # 原理：langgraph 节点 = 纯函数(state) → partial dict，返回值 merge 回全局状态。
    # 出错后果：主题 yml 不存在时兜底 _default.yml；两者都没有则 error，
    # routers/extract/stream 会立刻终止 SSE 并报错帧给 Java。
    # 读配置拿共享卷上的 prompt 根目录（Java 写 / Python 读的契约点）
    s = get_settings()
    # 从 state 取当前主题 id（TypedDict 运行时是 dict，用下标取必填字段）
    topic_id = state["topic_id"]
    # 优先路径：{prompt_dir}/entity_type/{topic_id}.yml —— 主题专属 prompt
    primary = Path(s.lightrag_prompt_dir) / "entity_type" / f"{topic_id}.yml"
    # 兜底路径：_default.yml —— 主题没定制时的通用抽取风格
    default = Path(s.lightrag_prompt_dir) / "entity_type" / "_default.yml"

    # 存在性判断：主题专属存在就用它，否则回落默认
    chosen = primary if primary.exists() else default
    # 连默认文件都不存在：抽取没有 prompt 可用，只能报错返回
    if not chosen.exists():
        # warning 而非 exception：让上层（router）决定怎么降级，节点不炸图
        log.warning("no_topic_prompt_file", topic_id=topic_id)
        # topic_prompt_loaded=False 是下游判断"prompt 没就绪"的信号
        return {"topic_prompt_loaded": False, "error": "no_prompt_file"}

    # 读文件整体包 try：yml 可能语法坏/编码错，不能让它炸掉整张图
    try:
        # open + yaml.safe_load：safe_load 禁止反序列化任意 Python 对象（yml 来自
        # Java 侧共享卷，防注入）
        with open(chosen, "r", encoding="utf-8") as f:
            # 空文件会被解析成 None，用 or {} 归一成空 dict，下游不用再判空
            data = yaml.safe_load(f) or {}
        # 成功日志：记下实际用的文件路径，排障时确认"到底用了哪个 prompt"
        log.info("topic_prompt_loaded", topic_id=topic_id, path=str(chosen))
        # 写回 state：topic_prompt 由 LightRAG patch 热加载机制在抽取时读取
        return {"topic_prompt_loaded": True, "topic_prompt": data}
    # yml 语法坏 / 编码错 / 权限不足都会落到这里
    except Exception as e:
        # 返回 error 让 SSE 报 error 帧；不抛异常避免炸掉整个图
        log.warning("topic_prompt_load_failed", topic_id=topic_id, error=str(e))
        # 同样用 topic_prompt_loaded=False 告诉下游"prompt 没就绪"
        return {"topic_prompt_loaded": False, "error": str(e)}


# 节点 2：把原文交给 LightRAG 入库抽取，这是整条抽取链路最慢的一步
def call_lightrag_extract_node(state: ExtractState) -> dict[str, Any]:
    """抽取图第 2 节点：调 LightRAG ainsert 抽实体/关系。"""
    # 在 langgraph 流程里的位置：抽取图的第 2 个节点（prompt 就绪之后、打标之前）
    #
    # 关键：workspace='all_topics'，所有主题共享一张大图。
    # 抽取时 LightRAG 会按 workspace 加载 prompt（patch 实现的热加载）。
    # 业务含义：这是抽取流水线的核心步——原文进入 LightRAG，内部完成
    # chunk 切分 → LLM 抽实体关系 → 写入 Neo4j 图谱 + 向量库。
    # 出错后果：LightRAG 不可达/超时（httpx 抛异常）→ 返回 error，Java 侧可重试；
    # 文档不会入图，后续问答召回不到该文档内容。
    # 局部 import 避免模块加载期的循环依赖（clients.lightrag 也 import settings）
    from app.clients.lightrag import ainsert_document
    # 拿请求级日志 sink（main 中间件已按 request_id 初始化）
    sink = get_log_sink()
    # 抽取开始埋点：Java 端 /admin/logs 按 requestId 能看到"抽取开始了多久"
    sink.event(
        # 事件名与 main.py 里登记的抽取类事件保持一致
        event="lightrag_extract_start",
        # 模块名：后端按 module 字段过滤抽取链路日志
        module="llm.graph.extract",
        # 文案里带文档 id 与正文字符数，便于判断是不是超大文档
        message=f"开始抽 doc={state['doc_id']} text_len={len(state.get('text',''))}",
        # 主题 id：一次抽取只服务一个主题，便于按主题聚合
        topic_id=state.get("topic_id", ""),
        # 文档 id：与 Java 侧 ingest 记录对齐，可追到具体文件
        doc_id=state.get("doc_id", ""))

    # 记开始时间用于算抽取耗时（LightRAG 内部跑 LLM，通常数十秒）
    t0 = time.time()
    # 整个抽取包 try：异常必须转成 error 字段，不能上抛炸图
    try:
        # 本节点是同步函数，但 ainsert_document 是 async：手动建独立事件循环执行
        loop = asyncio.new_event_loop()
        # 把新 loop 设为当前线程的 loop（线程池线程默认没有）
        asyncio.set_event_loop(loop)
        # finally 里必须 close：泄漏 loop 会累积线程资源
        try:
            # ainsert_document：POST /documents/text 到 lightrag-server（600s 超时，
            # 长文档抽取慢），返回含 data{entities, chunks} 的原始 JSON
            result = loop.run_until_complete(ainsert_document(state["doc_id"], state["text"]))
        # 收尾分支：无论上面成功还是抛异常都要走到这里
        finally:
            # 无论成功失败都关闭 loop，防资源泄漏
            loop.close()
        # 抽取耗时（毫秒）：写进埋点，是性能监控的核心指标
        duration = int((time.time() - t0) * 1000)
        # 从原始结果里取 data 段；result 不是 dict 时给 None，下面统一按 0 处理
        data = (result or {}).get("data") if isinstance(result, dict) else None
        # 抽到的实体数（结构异常时按 0，避免埋点本身报错）
        n_entity = len(data.get("entities", [])) if isinstance(data, dict) else 0
        # 切出的 chunk 数（同样做结构防御）
        n_chunk = len(data.get("chunks", [])) if isinstance(data, dict) else 0
        # 抽取完成埋点：实体数/chunk 数/耗时一起上报，前端 chunk-trace 展示用
        sink.event(
            # 与 lightrag_extract_start 成对，便于算端到端耗时
            event="lightrag_extract_done",
            # 模块名
            module="llm.graph.extract",
            # 文案直出两个核心指标，日志面板一眼能看
            message=f"抽取完成: {n_entity} 实体 / {n_chunk} chunks",
            # 主题 id
            topic_id=state.get("topic_id", ""),
            # 文档 id
            doc_id=state.get("doc_id", ""),
            # 抽取耗时（毫秒）
            duration_ms=duration,
            # 结构化指标：后端可直接入库做统计
            payload={"n_entity": n_entity, "n_chunk": n_chunk})
        # 原始结果原样放 state（or {} 防 None），tag_with_topic 节点消费
        return {"raw_extraction": result or {}}
    # LightRAG 不可达 / 超时 / 返回 5xx 等都会落到这里
    except Exception as e:
        # 失败埋点：ERROR 级别 + 堆栈文本，Java 端告警依赖这条
        sink.event(
            # 失败事件名：后端据此触发告警
            event="lightrag_extract_error",
            # ERROR 级别：埋点里区分失败与正常
            level="ERROR",
            # 模块名
            module="llm.graph.extract",
            # 文案固定，原因看 error_stack
            message="LightRAG 抽取失败",
            # 主题 id
            topic_id=state.get("topic_id", ""),
            # 文档 id
            doc_id=state.get("doc_id", ""),
            # 异常文本（堆栈摘要），排障第一现场
            error_stack=str(e))
        # 同时打本地日志（docker logs 可见）
        log.error("lightrag_extract_failed", error=str(e))
        # 返回 error 而非抛出：让工作流继续走到 return_to_java，Java 拿到结构化错误
        return {"raw_extraction": {}, "error": str(e)}


# 节点 3：把 LightRAG 的字段名映射成壳侧契约，并给每条记录打上主题标签
def tag_with_topic_node(state: ExtractState) -> dict[str, Any]:
    """抽取图第 3 节点：给 LightRAG 抽出的每个 entity/relation 打 topic_id 标签。"""
    # 在 langgraph 流程里的位置：抽取图第 3 个节点（抽取结果落库前的最后一道加工）
    #
    # 设计：实体和关系的 source_chunk_ids 关联到 topic_file（已有 schema），
    # 我们用更简单的方式——直接给所有 entity/relation 加 topic_id=当前主题 id。
    # 业务含义：主题打标是壳侧做主题隔离的依据——大图共享，但每个实体知道
    # 自己属于哪个主题，问答时按 topic_ids 过滤（见 chat.py 的 topic_filter_node）。
    # 出错后果：raw_extraction 结构异常时返回空列表（降级），Java 收到空结果可重试。
    # 当前主题 id：所有实体/关系统一打这个标签（本工作流一次只处理一个主题的文档）
    topic_id = state["topic_id"]
    # 取上游 LightRAG 原始结果；or {} 防上游失败时 state 里是 None
    raw = state.get("raw_extraction") or {}

    # LightRAG 返回结构：data 字段含 entities/chunks
    # 类型防御：result 非法时 data=None → 走空返回
    data = raw.get("data") if isinstance(raw, dict) else None
    # data 不是 dict（抽取失败/结构变了）：直接降级成空结果
    if not isinstance(data, dict):
        # 空返回是安全降级：不炸图，Java 拿到空 entities/relations 自己处理
        return {"entities": [], "relations": []}

    # 原始实体列表（or [] 防 None）；LightRAG 字段名是 entity_name/entity_type
    raw_entities = data.get("entities", []) or []
    # 原始关系列表；LightRAG 把关系叫 relationships（不是 relations）
    raw_relations = data.get("relationships", []) or []

    # 给每个 entity/relation 打 topic_id（列表形式——支持多主题）
    entities: list[dict[str, Any]] = []
    # 逐条转成壳侧约定的实体结构
    for e in raw_entities:
        # 跳过非 dict 元素：LightRAG 返回结构不稳定，防御式编程
        if not isinstance(e, dict):
            # 这条实体无法读字段，丢弃
            continue
        # 字段映射：LightRAG 的 entity_name → 我们的 name，兼容两种命名
        ent = {
            # or 链保证至少是空串（空串实体在下面被过滤）
            "name": e.get("entity_name") or e.get("name", ""),
            # 实体类型（人物/朝代/化学元素等），同样兼容两套字段
            "type": e.get("entity_type") or e.get("type", ""),
            # 描述文本：原样透传，Java 侧入库
            "description": e.get("description", ""),
            # 关键：壳做主题过滤的标签；列表形式预留"一个实体属多个主题"
            "topic_ids": [topic_id],
            # source_id 拆成 chunk id 列表：证据溯源用（哪个 chunk 抽出的这个实体）
            "source_chunk_ids": _split_source_id(e.get("source_id", ""))}
        # 没名字的实体无法被图引用，丢弃
        if ent["name"]:
            # 只有有名字的实体才进最终列表
            entities.append(ent)

    # 关系列表：转成壳侧约定的三元组结构
    relations: list[dict[str, Any]] = []
    # 逐条处理原始关系
    for r in raw_relations:
        # 同样的防御：非 dict 直接跳过
        if not isinstance(r, dict):
            # 这条关系无法读字段，丢弃
            continue
        # 关系字段映射：src_id/tgt_id/relationship → source/target/type
        rel = {
            # 源实体名（start node）
            "source": r.get("src_id") or r.get("source", ""),
            # 目标实体名（end node）
            "target": r.get("tgt_id") or r.get("target", ""),
            # 关系类型（如"属于""导致"）
            "type": r.get("relationship") or r.get("type", ""),
            # 关系描述文本
            "description": r.get("description", ""),
            # 关系同样打主题标签：过滤时关系两端实体在主题内才保留
            "topic_ids": [topic_id],
            # 关系来源 chunk：证据溯源用
            "source_chunk_ids": _split_source_id(r.get("source_id", ""))}
        # 缺一端的关系是悬空边，图谱无法渲染，丢弃
        if rel["source"] and rel["target"]:
            # 两端齐全才进最终列表
            relations.append(rel)

    # 标准化结果写回 state：Java 壳直接消费这两个列表入库
    return {"entities": entities, "relations": relations}


# 来源拆分工具：LightRAG 用一个字符串塞多个 chunk id，这里统一还原成列表
def _split_source_id(source_id: str) -> list[str]:
    """tag_with_topic 内部工具：把 LightRAG 的 source_id（形如 'chunk-001#chunk-002'）拆成列表。"""
    # 在 langgraph 流程里的位置：tag_with_topic 节点内部的工具函数
    # 原理：LightRAG 用 #/逗号/空白拼接多个 chunk 来源，一个正则统一拆分；
    # 业务含义：source_chunk_ids 支撑证据溯源（实体来自原文哪些片段）。
    # 出错后果：空串/None 返回空列表，调用方不需要额外判空。
    # 空输入直接返回空列表，避免对 None 调 split
    if not source_id:
        # 没有来源信息：返回空列表
        return []
    # 按 #、逗号、空白任意组合切分，strip 掉首尾空白，过滤空片段
    return [s.strip() for s in re.split(r"[#,\s]+", source_id) if s.strip()]


# 节点 4：出口节点，只挑契约字段回给 Java，中间态（raw_extraction）不出图
def return_to_java_node(state: ExtractState) -> dict[str, Any]:
    """抽取图出口节点：把结果包成 dict 返回（langraph state 即是 dict）。"""
    # 在 langgraph 流程里的位置：抽取图的出口节点（对应问答图的 build_evidence）
    #
    # Java 壳拿到的最终 state：
    #   - entities: list of {name, type, description, topic_ids, source_chunk_ids}
    #   - relations: list of {source, target, type, description, topic_ids, source_chunk_ids}
    #   - error: Optional[str]
    # 业务含义：这是工作流与 Java 壳的输出契约——只透传约定字段，
    # 中间状态（raw_extraction 等）不出图。
    # 出错后果：error 原样透传（None=成功），Java 据此决定是否重试整个抽取。
    # 只挑契约字段返回：.get 带默认值，即使上游节点失败也不抛 KeyError
    return {
        # 打标后的实体列表（可能为空=抽取无产出）
        "entities": state.get("entities", []),
        # 打标后的关系列表
        "relations": state.get("relations", []),
        # 透传错误（load_topic_prompt 或 call_lightrag 失败时非 None）
        "error": state.get("error")}


# ============== 工作流构建 ==============

# 建图：注册四个节点并用线性边串起来，编译后即可 ainvoke
def build_extract_graph():
    """构建 extract 工作流（抽取图的定义处）。"""
    # 在 langgraph 流程里的位置：抽取图的定义处（问答图见 chat.py 的 build_chat_graph）
    #
    # 原理：langgraph StateGraph 把节点函数注册成图，add_edge 定义线性执行顺序，
    # compile() 产出可 ainvoke 的可执行图；本图是 4 节点纯线性流水线（无条件分支）。
    # 出错后果：图结构错误（如边指向未注册节点）在 add_edge/compile 时就抛出。
    # 以 ExtractState 为状态容器建图；compile 后的图会做状态类型校验
    workflow = StateGraph(ExtractState)

    # 注册 4 个节点：名字与论文/埋点里的 stage 名保持一致，方便日志对齐
    workflow.add_node("load_topic_prompt", load_topic_prompt_node)
    # 第 2 个节点：调 LightRAG 抽取（最慢的一步）
    workflow.add_node("call_lightrag", call_lightrag_extract_node)
    # 第 3 个节点：给实体/关系打主题标签
    workflow.add_node("tag_with_topic", tag_with_topic_node)
    # 第 4 个节点：按输出契约打包返回
    workflow.add_node("return_to_java", return_to_java_node)

    # 入口：先加载主题 prompt（prompt 没就绪时后续抽取没有学科风格）
    workflow.set_entry_point("load_topic_prompt")
    # 线性边：加载 prompt → 抽取
    workflow.add_edge("load_topic_prompt", "call_lightrag")
    # 线性边：抽取 → 打标
    workflow.add_edge("call_lightrag", "tag_with_topic")
    # 线性边：打标 → 打包返回
    workflow.add_edge("tag_with_topic", "return_to_java")
    # END 标记图终点，此后 langgraph 把最终 state 返回给 ainvoke 调用方
    workflow.add_edge("return_to_java", END)

    # compile 把图定义编译成可执行对象（校验连通性），调用方直接 ainvoke
    return workflow.compile()


# 单例（langgraph compile 是昂贵的，全进程一份）
# 模块级缓存：None 表示尚未编译
_extract_graph = None


# 单例入口：编译一次全进程复用，避免每个抽取请求都重建图
def get_extract_graph():
    """懒加载单例入口（抽取图全局唯一，routers/extract.py 调用）。"""
    # 全进程只编译一次抽取图，所有抽取请求复用同一个对象
    #
    # 原理：全局变量 + 判空惰性初始化，首次调用才 compile；之后复用同一张图。
    # 出错后果：compile 失败会在第一次请求时抛出（而非启动期），故 health
    # 探活的意义就是提前暴露依赖问题。
    # global 声明：函数内赋值写回模块级变量
    global _extract_graph
    # 判空惰性初始化：进程内只 compile 一次，重复请求零开销
    if _extract_graph is None:
        # 首次调用才真正建图并编译
        _extract_graph = build_extract_graph()
    # 返回已编译的图（router 用 ainvoke 执行）
    return _extract_graph
