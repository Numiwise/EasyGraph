# 模块定位：提示词能力的 HTTP 入口，一次请求一次 LLM 调用（或一次纯文本渲染）。
"""提示词端点：描述生成、子主题推荐、实体类型建议、文档归类、摘要、抽取模板渲染。

所有提示词文案都在 app/prompts/ 的文件里，本文件不出现任何提示词正文。
Java 壳只负责传业务数据（标题、描述、候选列表、主题素材），不参与拼提示词。
"""
from __future__ import annotations

import logging
from typing import Any

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field

from app.clients.error_map import classify_llm_error
from app.graphs.prompt_simple import (
    classify_document,
    extraction_skeleton,
    generate_subtopic_description,
    generate_topic_description,
    render_extraction,
    rewrite_question,
    suggest_entity_types,
    suggest_sub_topics,
    summarize_conversation,
)

log = logging.getLogger(__name__)

# main.py 以 prefix="/llm/prompt" 挂载
router = APIRouter()


# ===== 请求模型 =====

class TopicDescriptionRequest(BaseModel):
    """主题描述生成请求。"""
    title: str
    hint: str = ""


class RewriteQuestionRequest(BaseModel):
    """提问润色请求。"""
    # 用户原始提问（口语化、可能含指代）
    question: str


class SubTopicDescriptionRequest(BaseModel):
    """子主题描述生成请求。"""
    topic_title: str
    subtopic_name: str
    hint: str = ""


class SuggestSubTopicsRequest(BaseModel):
    """子主题推荐请求（也用于"补充子主题"）。"""
    title: str
    description: str = ""
    # 由 Java 侧钳制在 3-6
    count: int = 4
    # 已有子主题名：非空时只要求模型产出新增且不重叠的部分
    existing: list[str] = Field(default_factory=list)
    hint: str = ""


class EntityTypesRequest(BaseModel):
    """实体类型建议请求。"""
    title: str
    description: str = ""


class ClassifyDocumentRequest(BaseModel):
    """文档归类请求。"""
    filename: str
    content: str = ""
    # 候选子主题：[{id, name, description}]
    options: list[dict[str, Any]] = Field(default_factory=list)


class SummarizeRequest(BaseModel):
    """会话摘要请求。"""
    # 本次要压缩的增量消息（"- role: content" 逐行）
    history: str
    # 上一版摘要（可空）：Python 侧模板负责"合并旧摘要"的措辞
    previous_summary: str = ""


class ExtractionRenderRequest(BaseModel):
    """抽取提示词渲染请求。"""
    # 用户自定义模板（含 {{占位符}}）；为空用官方骨架
    template: str = ""
    title: str
    description: str = ""
    sub_topics: list[str] = Field(default_factory=list)
    # 实体类型清单正文；为空用内置默认清单
    entity_types: str = ""
    relation_types: str = ""
    extraction_style: str = ""
    language: str = "中文"


# ===== 端点 =====

@router.post("/description")
async def topic_description(req: TopicDescriptionRequest) -> dict[str, str]:
    """按标题生成主题描述。"""
    # 提示词正文在 prompts/topic_description.txt，这里只传标题与可选提示
    desc = await generate_topic_description(req.title, req.hint)
    # 统一包成对象：Java 侧用 Map 取 description 字段
    return {"description": desc}


@router.post("/rewrite-question")
async def rewrite(req: RewriteQuestionRequest) -> dict[str, str]:
    """把口语化提问改写成更适合检索的标准问句。"""
    # 提示词正文在 prompts/question_rewrite.txt，这里只传原问题
    # try/except 映射成合适的 HTTP 状态码：与 routers/chat.py 的范式一致。
    # 不这么做的话，异常会落到全局 exception_handler → HTTP 200 + {"error":"internal_error"}，
    # Java 侧看不到 401/429，只会说"响应缺少 rewritten"，真实原因（Key 失效 / 限流）全丢了。
    try:
        rewritten = await rewrite_question(req.question)
    except Exception as e:
        # 把上游异常翻译成合适的 HTTP 状态码，Java 侧据此给出"Key 失效/限流/上游故障"
        info = classify_llm_error(e)
        status = 401 if info["code"] == "LLM_AUTH_FAILED" else (
            429 if info["code"] == "LLM_QUOTA_EXCEEDED" else 502)
        log.error("rewrite_question_failed error=%s", e)
        raise HTTPException(status_code=status, detail=info["error"])
    # 统一包成对象：Java 侧用 Map 取 rewritten 字段
    return {"rewritten": rewritten}


@router.post("/subtopic-description")
async def subtopic_description(req: SubTopicDescriptionRequest) -> dict[str, str]:
    """按主题 + 子主题名生成子主题描述。"""
    # 父主题名给模型提供语境，子主题名是本次要写的对象
    desc = await generate_subtopic_description(req.topic_title, req.subtopic_name, req.hint)
    # 与主题描述保持同一响应结构，Java 侧可复用解析逻辑
    return {"description": desc}


@router.post("/suggest-subtopics")
async def suggest(req: SuggestSubTopicsRequest) -> dict[str, Any]:
    """推荐子主题（传 existing 时即"补充子主题"）。"""
    # 一次调用同时产出主题徽标与子主题列表；已有名单用于"不要重复"
    topic_icon, subs = await suggest_sub_topics(
        req.title, req.description, req.count, req.existing, req.hint)
    # sub_topics 为空表示模型输出不可解析，Java 侧会提示"AI 未给出建议"
    return {"sub_topics": subs, "topic_icon": topic_icon}


@router.post("/entity-types")
async def entity_types(req: EntityTypesRequest) -> dict[str, str]:
    """建议该主题的实体类型清单（纯文本）。"""
    # 返回纯文本清单（每行 "- 类型名：解释"），不做结构化解析
    return {"guidance": await suggest_entity_types(req.title, req.description)}


@router.post("/classify-document")
async def classify(req: ClassifyDocumentRequest) -> dict[str, str]:
    """在候选子主题里挑一个最匹配文档的 id。"""
    # Python 侧已校验 id 必须属于候选列表，模型编造的 id 会返回空串
    return {"id": await classify_document(req.filename, req.content, req.options)}


@router.post("/summarize")
async def summarize(req: SummarizeRequest) -> dict[str, str]:
    """把"已有摘要 + 新对话增量"压成新摘要。"""
    # 合并旧摘要的措辞、300 字限制都在 prompts/summarize_conversation.txt 里
    return {"summary": await summarize_conversation(req.history, req.previous_summary)}


@router.post("/extraction/skeleton")
def extraction_template() -> dict[str, str]:
    """返回抽取提示词骨架（保留占位符，供 Java 存库/展示）。"""
    # 纯文件读取：不需要调 LLM，所以用同步函数即可
    return {"template": extraction_skeleton()}


@router.post("/extraction/render")
def render_extraction_prompt(req: ExtractionRenderRequest) -> dict[str, str]:
    """把主题素材填进抽取模板，返回 LightRAG 可直接读取的 YAML。"""
    # 填充 + 默认值兜底 + examples 补全都在 prompt_simple.render_extraction 内完成
    yml = render_extraction(
        req.template, req.title, req.description, req.sub_topics,
        req.entity_types, req.relation_types, req.extraction_style, req.language)
    # Java 拿到后只负责写库与写共享卷，不再改内容
    return {"yml": yml}
