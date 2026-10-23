# 模块定位：前后端与 Java 壳共同遵守的字段契约，改这里等于改接口协议。
"""Pydantic 数据模型：LLM 服务的请求体与响应体契约。"""
# 职责：定义所有 HTTP 端点的入参/出参结构，让 FastAPI 自动完成请求校验与接口文档；
# 这些类同时是 Java 壳与 LLM 服务之间的字段契约，改名或改类型等于改接口协议。
# 框架原理：Pydantic 模型在构造时逐个字段做类型校验与默认值填充——必填字段缺失直接
# 返回 422；default_factory=list 让每个实例持有独立的空列表，避免多个请求共用同一个
# 可变默认值而互相污染。
# 被谁调用：routers/*（解析请求、声明响应类型）、graphs/*（把工作流结果装进响应模型）。
# 出错后果：字段类型或默认值写错，表现为请求被 422 拒绝、响应序列化失败，
# Java 壳侧拿到空数据或 500。

# 延迟注解求值：模型字段可直接引用本文件后面才定义的类，不必写成字符串
from __future__ import annotations

# typing 工具：Literal 用来把字段取值钉成枚举，Optional 表达"可以没有"
from typing import Literal, Optional

# pydantic 基础件：BaseModel 提供校验与序列化，Field 负责默认值、长度与文档文案
from pydantic import BaseModel, Field


# ===== LLM 服务健康 =====

# 健康检查出参：路由声明 response_model 后，FastAPI 只按这些字段裁剪并序列化
class HealthResponse(BaseModel):
    """健康检查响应：各依赖组件的就绪状态。"""
    # 业务含义：Java 壳用它判断 LLM 服务能否接业务请求；
    # status 是聚合结论，llm_ready / lightrag_ready 用来定位到底哪一环坏了。
    # 被谁调用：routers/health.py 的 GET /llm/health 端点返回。
    # 整体状态：ok=所有依赖就绪，degraded=至少一个依赖故障
    status: Literal["ok", "degraded"]
    # LLM 就绪标志：当前只检查配置是否存在，并未真正探测上游端点
    llm_ready: bool
    # LightRAG 就绪标志：探活 /health 返回 healthy 才为 True
    lightrag_ready: bool
    # 服务版本号：部署后靠它确认镜像版本是否正确更新
    version: str = "0.1.0"


# ===== Extract 工作流 =====

# 抽取入参：FastAPI 拿它校验请求体，缺 doc_id/topic_id/text 会直接 422，进不到图里
class ExtractRequest(BaseModel):
    """文档抽取请求：把一篇文档交给 LLM 服务做实体关系抽取。"""
    # 业务含义：用户上传文档后，Java 后端调用本服务触发 LightRAG 抽取工作流；
    # doc_id 用于幂等（同 id 重复提交是覆盖而不是重复建库），topic_id 决定用哪套
    # 学科风格的抽取 prompt。被 routers/extract.py 的 /llm/extract 系列端点使用。
    # topic_file 表主键：LightRAG 用它做文档幂等入库，重复调用同 id 会覆盖旧数据
    doc_id: str = Field(..., description="topic_file 主键")
    # 主题 id：决定加载哪份主题级抽取 prompt（entity_type/{topic_id}.yml）
    topic_id: str = Field(..., description="主题 id（= topic_file.topic_id）")
    # 文档全文：抽取的唯一数据源，内部会按 chunk 切分后再喂给模型
    text: str = Field(..., description="文档全文")
    # 文件类型：暂时只记录，未来可按类型选不同 chunk 策略
    file_type: str = Field(default="text", description="text/pdf/md")


# 图谱节点模型：抽取节点产出的实体统一长这样，Java 侧据此写 topic_entity 表
class Entity(BaseModel):
    """抽取出的实体：图谱节点。"""
    # 业务含义：LightRAG 从文档里识别出的知识实体（人物、地点、概念等）；
    # source_chunk_ids 支撑证据溯源，能回答"这个实体是从原文哪一段抽出来的"。
    # 被谁调用：ExtractResponse.entities，Java 壳入库到 topic_entity 表。
    # 实体名：图谱节点的主键，同名视为同一实体
    name: str
    # 实体类型：按学科体系分类（历史主题是"人物/朝代"，化学主题是"元素/反应"）
    type: str
    # 实体描述：模型生成的简介，用于前端展示与问答时的上下文
    description: str
    # 来源 chunk id 列表：实体来自哪些原文片段，用于证据溯源
    source_chunk_ids: list[str] = Field(default_factory=list)


# 图谱边模型：source/target 必须能对上实体名，否则前端证据图里这条边无处落脚
class Relation(BaseModel):
    """抽取出的关系：图谱的边。"""
    # 业务含义：描述两个实体之间的语义关联（如"张三出生于北京"）；
    # 关系同样保留 source_chunk_ids，保证每条边都能回溯到原文。
    # 被谁调用：ExtractResponse.relations，Java 壳入库到 topic_relation 表。
    # 源实体名：边的起点，必须能对上某个 Entity.name
    source: str
    # 目标实体名：边的终点，必须能对上某个 Entity.name
    target: str
    # 关系类型：如"出生于""影响""属于"，按学科区分
    type: str
    # 关系描述：模型生成的一句话说明，前端展示用
    description: str = ""
    # 来源 chunk id 列表：这条关系来自哪些原文片段
    source_chunk_ids: list[str] = Field(default_factory=list)


# 抽取出参：同步端点直接返回它，流式端点 result 帧里的载荷也是它的 JSON 形态
class ExtractResponse(BaseModel):
    """文档抽取响应：抽取结果的统一出口。"""
    # 业务含义：抽取工作流的最终输出，Java 壳拿 entities/relations 入库；
    # error 承载软失败信息（如 LightRAG 不可达），允许"部分失败返回空结果"。
    # 被谁调用：routers/extract.py 的 POST /llm/extract 同步端点返回。
    # 原样回传 doc_id：壳层对账用，确认响应对应哪篇文档
    doc_id: str
    # 原样回传 topic_id：壳层据此关联主题
    topic_id: str
    # 打过主题标签的实体列表，可直接入库
    entities: list[Entity] = Field(default_factory=list)
    # 打过主题标签的关系列表，可直接入库
    relations: list[Relation] = Field(default_factory=list)
    # 软失败信息：None=成功；非 None=失败原因（prompt 加载失败 / LightRAG 超时等）
    error: Optional[str] = None


# ===== Chat 工作流 =====

# 问答入参：topic_ids 的 min_length=1 让"没选主题"的请求在入参层就被挡下
class ChatRequest(BaseModel):
    """聊天请求：把用户问题交给 4 路召回问答工作流。"""
    # 业务含义：用户在前端提问，Java 后端转调本服务；topic_ids 限定知识范围，
    # mode 选择检索策略（mix 是推荐值）。被 routers/chat.py 的 /llm/chat/stream 使用。
    # 用户原始问题：4 路召回与最终生成的核心输入
    question: str
    # 主题 id 列表：限定问答的知识范围，min_length=1 保证至少选一个主题
    topic_ids: list[str] = Field(..., min_length=1, max_length=5)
    # 检索模式：naive=纯向量、local=1 跳图扩展、mix=图+向量混合（推荐）
    mode: Literal["naive", "local", "global", "hybrid", "mix"] = "mix"
    # 会话 id：壳侧持久化用，本服务原样透传，只用于日志关联
    conv_id: str = Field(default="", description="会话 id（壳侧持久化用）")
    # 历史消息：预留多轮对话扩展，当前按单轮问答处理
    history: list[dict] = Field(
        # 默认空列表：default_factory 保证每个请求各自持有一个列表
        default_factory=list,
        # 说明文案：给出元素结构示例，调用方照此传
        description='[{"role":"user","text":"..."}, ...]',
    # 历史消息字段声明结束
    )


# 证据图模型：把去重后的实体与关系合成一张子图，供前端可视化"答案从哪来"
class EvidenceGraph(BaseModel):
    """证据子图：问答命中并展示给前端的实体关系集合。"""
    # 业务含义：把去重后的实体/关系打包成 evidence_graph，前端据此渲染证据图，
    # Java 写入 message.evidence_graph——让"答案是怎么来的"可视化。
    # 被谁调用：ChatChunk.evidence，随 SSE 帧发给前端。
    # 去重后的实体：前端渲染为图节点，悬停可看描述
    entities: list[Entity] = Field(default_factory=list)
    # 去重后的关系：前端渲染为图边，连接对应实体
    relations: list[Relation] = Field(default_factory=list)


# 流式帧模型：一帧一条 JSON，type 是前端的渲染分派开关，其余字段按 type 取用
class ChatChunk(BaseModel):
    """SSE 流式返回的单帧：NDJSON 协议里的一条消息。"""
    # 业务含义：问答工作流边生成边推送，每帧一个 ChatChunk；
    # type 区分帧类型（meta/delta/evidence/error/stream_end），前端按类型分别处理。
    # 被谁调用：routers/chat.py 的 NDJSON 生成器，经 StreamingResponse 发给前端。
    # 帧类型：delta=文本片段、meta=元数据、evidence=证据子图、error=错误、stream_end=结束
    type: Literal["delta", "meta", "evidence", "stream_end", "error"]
    # 增量文本：delta 帧的内容，前端按序拼接成完整回答
    text: str = ""
    # 主题 id 列表：meta 帧携带，前端据此渲染 UI 状态
    topic_ids: list[str] = Field(default_factory=list)
    # 检索模式：meta 帧携带，前端展示用
    mode: str = ""
    # 证据子图：evidence 帧携带，前端渲染图谱视图
    evidence: Optional[EvidenceGraph] = None
    # 错误信息：error 帧携带，前端展示错误提示
    error: Optional[str] = None


# ===== Prompt preview =====

# 预览入参：标题+描述+子主题名，足够模型推断该学科的实体/关系类型体系
class PromptPreviewRequest(BaseModel):
    """抽取 prompt 预览请求：保存主题前先看看将要生成的抽取策略。"""
    # 业务含义：用户在主题编辑器里改完信息，想先预览 AI 生成的抽取策略
    # （实体类型/关系类型），确认后再落盘到共享卷。
    # 被谁调用：routers/prompt.py 的 POST /llm/prompt/preview 端点。
    # 主题标题：模型据此推断学科风格（如"高中物理"→ 关注力/速度/加速度）
    title: str
    # 主题描述：补充信息，帮助模型更准确地判断实体类型体系
    description: str = ""
    # 子主题名列表：进一步提示分领域抽取（如"力学""电磁学"）
    sub_topic_names: list[str] = Field(default_factory=list)


# 预览出参：yml_text 给编辑器全文展示，profile_summary 给卡片做一句话摘要
class PromptPreviewResponse(BaseModel):
    """抽取 prompt 预览响应：yml 全文 + 一句话摘要。"""
    # 业务含义：yml_text 给前端编辑器展示（用户确认后由 Java 保存到共享卷），
    # profile_summary 给前端卡片展示，概括这个主题的抽取风格。
    # 被谁调用：routers/prompt.py 的 POST /llm/prompt/preview 端点返回。
    # YML 全文：符合 LightRAG entity_extraction_prompt_profile schema 的完整文本
    yml_text: str
    # 摘要：策略摘要（前 80 字），前端卡片展示用
    profile_summary: str


# ===== Description polish =====

# 润色入参：user_desc 允许为空，此时只凭标题让模型生成描述
class PolishRequest(BaseModel):
    """描述润色请求：用户输入的粗糙主题描述。"""
    # 业务含义：用户建主题时写的描述往往口语化；润色后既给用户看，
    # 也作为后续实体抽取的引导语（描述质量直接影响抽取质量）。
    # 被谁调用：routers/prompt.py 的 POST /llm/prompt/polish 端点。
    # 主题标题：润色时结合标题上下文，保证描述与主题匹配
    title: str
    # 用户原始描述：口语化文本，允许为空（仅凭标题润色）
    user_desc: str = ""


# 润色出参：只回正文，避免把模型中间推理过程暴露给前端
class PolishResponse(BaseModel):
    """描述润色响应：改写后的专业描述。"""
    # 业务含义：润色结果（80-160 字、通俗中文、不引入新事实），
    # 前端直接展示给用户确认，也可留作后续抽取的引导语。
    # 被谁调用：routers/prompt.py 的 POST /llm/prompt/polish 端点返回。
    # 润色后的描述正文
    description: str


# ===== Sub-topics suggest =====

# 拆主题入参：count 用 ge/le 夹在 3-6，避免一次推荐过多候选让用户无从选择
class SuggestSubTopicsRequest(BaseModel):
    """子主题推荐请求：把大主题拆成多个可独立建库的子主题。"""
    # 业务含义："拆主题"是知识图谱冷启动的入口——用户从 0 开始时，AI 先帮搭骨架。
    # 被谁调用：routers/prompt.py 的 POST /llm/prompt/suggest-subtopics 端点。
    # 主题标题：模型据此判断拆分方向（如"高中物理"→"力学""电磁学""光学"）
    title: str
    # 主题描述：补充信息，帮助模型更准确地拆分
    description: str = ""
    # 推荐数量：限定 3-6 个，过多会让前端卡片堆叠、用户选择困难
    count: int = Field(default=4, ge=3, le=6)


# 候选卡片模型：name/description/icon 一一对应前端卡片的标题、副标题与徽标
class SubTopicRef(BaseModel):
    """子主题引用：模型推荐的单个子主题候选。"""
    # 业务含义：每个候选包含名称、描述与徽标；icon 是卡片右上角的那个字，
    # 由模型按子主题内容挑一个最有代表性的汉字。
    # 被谁调用：SuggestSubTopicsResponse.sub_topics，前端渲染成可勾选卡片。
    # 子主题名称：如"力学""电磁学"，前端卡片标题
    name: str
    # 子主题描述：一句话概括（不超过 30 字），前端卡片副标题
    description: str = ""
    # 徽标字：模型挑的 1 个汉字；缺省空串时 Java 侧按名字首字兜底
    icon: str = ""


# 拆主题出参：候选列表 + 主题级徽标，用户在卡片上勾选后由 Java 侧落库成子主题
class SuggestSubTopicsResponse(BaseModel):
    """子主题推荐响应：候选子主题列表 + 主题级徽标。"""
    # 业务含义：返回 count 个子主题候选，前端展示为可勾选卡片；
    # 用户勾选后创建子主题，成为独立的知识库实例。
    # 被谁调用：routers/prompt.py 的 POST /llm/prompt/suggest-subtopics 端点返回。
    # 子主题候选列表：每个元素含 name / description / icon
    sub_topics: list[SubTopicRef]
    # 主题级徽标：模型按主题名挑的 1 个代表字，展示在首页主题卡右上角；
    # 缺省空串时 Java 侧按主题名首字兜底
    topic_icon: str = ""
