# 模块定位：图里流转的数据形状定义，节点之间只通过这里声明的 key 通信
"""langgraph 工作流的状态契约：两个 TypedDict 定义图里流转的数据形状。"""
# 设计：一张图一套状态——ExtractState 走文档抽取链路（加载主题 prompt → 调 LightRAG
# → 主题打标 → 持久化）；ChatState 走问答链路（加载主题 answers → 检索大图 →
# 主题过滤 → 合并去重 → 拼 prompt → 调 GPT → 流式输出）。
# 框架原理：langgraph 的 StateGraph 拿 TypedDict 当全局共享状态，每个节点收到当前
# state、只返回自己改动的那部分 dict，langgraph 负责把返回值 merge 回状态（默认按
# key 覆盖），再把合并后的状态交给下一个节点。
# total=False：所有 key 都可缺省——节点只写自己关心的字段，读别人的字段时用 .get()
# 兜底，上游没写也不会 KeyError。
# 被谁调用：graphs/chat.py 用 ChatState、graphs/extract.py 用 ExtractState；
# router 层 graph.ainvoke(...) 传入的初始 dict，key 名必须和这里一致。
# 出错后果：节点返回了这里没声明的 key，langgraph 会抛 InvalidUpdateError（状态契约
# 之外的字段一律拒绝写入），整条抽取/问答链路直接失败。

# 延迟注解求值：TypedDict 字段可直接引用本文件后定义的容器类型
from __future__ import annotations

# Any：LightRAG 返回结构不完全可控，中间结果用宽容类型
# Optional：error 字段允许为空
# TypedDict：StateGraph 要求的状态容器类型（纯类型标注，运行时就是普通 dict）
from typing import Any, Optional, TypedDict


# 抽取图状态：节点读写字段的集合，total=False 让每个节点只写自己关心的 key
class ExtractState(TypedDict, total=False):
    """文档抽取工作流的状态：一条文档从原文进、到打标实体出。"""
    # 业务含义：这是单条待抽取文档在整个 extract 流程里的"行李箱"——进图时装原文，
    # 中途放主题 prompt 和 LightRAG 原始结果，出图时带出打过标的实体/关系。
    # total=False：各节点只声明自己需要的 key，读取缺省字段用 .get()，不会 KeyError。

    # 输入
    # doc_id：文档主键（= Java 侧 topic_file 主键），LightRAG 入库用它做幂等 id
    doc_id: str
    # topic_id：主题 id，决定加载哪份主题级抽取 prompt、给实体打什么标签
    topic_id: str
    # text：文档全文原文，抽取的唯一数据源
    text: str
    # file_type：原文类型（text/pdf/md），当前不影响抽取逻辑，留作预处理扩展
    file_type: str
    # 备用：若想带子主题名（未来可拆成多个子主题分别抽取）
    sub_topic_names: list[str]

    # 中间状态
    # 主题 yml 是否加载成功；False 时下游节点会跳过主题级 prompt 或走兜底
    topic_prompt_loaded: bool
    # LightRAG 抽到的 entities/relations 原始结构（data 字段含 entities/chunks）
    raw_extraction: dict[str, Any]
    # 主题打标后的实体（带 topic_ids），是 return_to_java 节点的输出
    entities: list[dict[str, Any]]
    # 主题打标后的关系（带 topic_ids）
    relations: list[dict[str, Any]]

    # 输出
    # error：工作流中任意节点的失败信息（None=成功）；Java 壳据此决定是否重试
    error: Optional[str]


# 问答图状态：从召回原始结果到流式答案、证据子图，全靠这些 key 在节点间传递
class ChatState(TypedDict, total=False):
    """聊天工作流的状态：一次问答从问题到流式答案 + 证据子图的全部中间产物。"""
    # 业务含义：装的是 4 路召回的原始结果、过滤/去重后的实体关系、rerank 后的
    # chunks、拼好的 system prompt、以及 GPT 流式吐出的 delta 列表。
    # 这些 key 就是各节点之间唯一的数据通道，少一个下游节点就读不到输入。

    # 输入
    # question：用户原始问题，4 路召回和最终 GPT 都用它
    question: str
    # topic_ids：本次问答涉及的主题 id 列表（壳侧限定范围，通常 1-5 个）
    topic_ids: list[str]
    # naive/local/global/hybrid/mix：LightRAG 检索模式，默认 mix（4 路并行时每路指定）
    mode: str
    # conv_id：会话 id（壳侧持久化用），本服务原样透传
    conv_id: str
    # history：历史消息 [{"role","text"}]，预留多轮对话扩展
    history: list[dict]

    # 中间状态
    # LightRAG /query/data 返回（单路模式直接查询时的原始上下文）
    lightrag_context: dict[str, Any]
    # topic_id → doc_id 集合（壳侧提供，预留接口：按主题限定文档范围）
    topic_doc_map: dict[str, list[str]]
    # 合并去重后的 entities/relations（merge_dedup 节点产出）
    merged_context: dict[str, Any]
    # build_prompt 节点拼好的完整 system prompt（喂给 GPT）
    system_prompt: str

    # 输出（流式）
    # 累计 delta：GPT 流式输出的每个片段按顺序存这里，router 层逐帧发给 Java
    delta_chunks: list[str]
    # 命中子图（entities + relations）：前端渲染证据图的素材
    evidence_graph: dict[str, Any]
    # 工作流级错误信息（None=成功）
    error: Optional[str]
