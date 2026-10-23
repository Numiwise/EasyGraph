# 模块定位：llm-service 的"一问一答"式 AI 能力集合。
"""轻量 LLM 能力：描述生成、子主题推荐、实体类型建议、文档归类、会话摘要、纯对话。

所有提示词正文都放在 app/prompts/ 的独立文件里（见 app/prompts.py），
本模块只负责"取提示词 → 填占位符 → 调模型 → 解析结果"，不再内联任何提示词文案。

对应端点（routers/prompt.py、routers/chat.py）：
- POST /llm/prompt/description            主题描述生成
- POST /llm/prompt/subtopic-description   子主题描述生成
- POST /llm/prompt/suggest-subtopics      子主题推荐 / 补充子主题
- POST /llm/prompt/entity-types           实体类型清单建议
- POST /llm/prompt/classify-document      文档归到哪个子主题
- POST /llm/prompt/summarize              会话历史摘要
- POST /llm/prompt/extraction/skeleton    抽取提示词骨架
- POST /llm/prompt/extraction/render      抽取提示词渲染
- POST /llm/chat/free                     纯 LLM 对话（不检索）
- POST /llm/chat/free/stream              纯 LLM 对话（流式）
"""
from __future__ import annotations

import json
import logging
import re
from typing import Any

from langchain_core.messages import AIMessage, HumanMessage, SystemMessage

from app.clients.openai_chat import get_chat_model
from app import prompt_store as prompts

log = logging.getLogger(__name__)


# ===== 工具 =====

def extract_json(text: str) -> str:
    """把模型回复里被 markdown 围栏包住的 JSON 抠出来。"""
    # 模型即使被要求"只返 JSON"，也常套一层 ```json ... ``` 围栏
    m = re.search(r"```(?:json)?\s*(.*?)\s*```", text, re.DOTALL)
    return m.group(1) if m else text.strip()


def _text(resp: Any) -> str:
    """取模型回复正文；兼容字符串与消息对象两种返回形态。"""
    return resp.content if hasattr(resp, "content") else str(resp)


def get_chat_model_for(temperature: float | None = None):
    """取 LLM 客户端；用户传了温度就绑定到本次调用。

    为什么用 bind 而不是改全局单例：
      全局 ChatOpenAI 是进程级缓存（连接池复用），改它的 temperature 会污染其它请求；
      Runnable.bind() 只给当前这条调用链附加参数，互不影响。
    """
    # 单例客户端：base_url / api_key / model 都来自 settings
    chat = get_chat_model()
    # 没传温度：直接用 settings 里的默认值（不额外绑定，行为与旧版一致）
    if temperature is None:
        return chat
    # 用户设置可能来自前端字符串：统一转 float 并夹到 0~2（OpenAI 协议常见范围）
    try:
        t = max(0.0, min(float(temperature), 2.0))
    except (TypeError, ValueError):
        # 脏参数不报错：退回默认温度，保证请求能完成
        return chat
    # bind 返回只读包装，不修改单例本身
    return chat.bind(temperature=t)


def _clean_description(text: str) -> str:
    """清洗描述正文：去前缀、去首尾空白、压缩多余空行。"""
    out = (text or "").strip()
    # 模型偶尔会加"描述："这类前缀，前端卡片不需要
    out = re.sub(r"^(描述|简介)[：:]\s*", "", out)
    return re.sub(r"\n{3,}", "\n\n", out).strip()


# ===== 主题 / 子主题描述 =====

async def generate_topic_description(title: str, hint: str = "") -> str:
    """根据标题（可选额外提示）生成一段可直接入库的主题描述。"""
    user = prompts.render(
        "topic_description.txt",
        title=(title or "").strip(),
        hint=(hint or "").strip() or "（无）",
    )
    resp = await get_chat_model().ainvoke([HumanMessage(content=user)])
    return _clean_description(_text(resp))


async def generate_subtopic_description(topic_title: str, subtopic_name: str, hint: str = "") -> str:
    """根据主题与子主题名生成子主题描述。"""
    user = prompts.render(
        "subtopic_description.txt",
        topic=(topic_title or "").strip(),
        subtopic=(subtopic_name or "").strip(),
        hint=(hint or "").strip() or "（无）",
    )
    resp = await get_chat_model().ainvoke([HumanMessage(content=user)])
    return _clean_description(_text(resp))


# ===== 子主题推荐 =====

async def suggest_sub_topics(title: str,
                             description: str = "",
                             count: int = 4,
                             existing: list[str] | None = None,
                             hint: str = "") -> tuple[str, list[dict[str, str]]]:
    """推荐子主题，并给主题本身挑一个徽标字。

    Args:
        existing: 已有子主题名；非空时模型只输出"新增且不重叠"的建议。

    Returns:
        (topic_icon, sub_topics)。解析失败时返回 ("", [])，由调用方决定如何提示。
    """
    # 已有子主题名压成 "- 名字" 列表；空列表给"（暂无）"让模板有内容可渲染
    exist_text = "\n".join(f"- {n}" for n in (existing or []) if str(n).strip()) or "（暂无）"
    # 模板在 prompts/suggest_sub_topics.txt：条数、已有名单、额外提示都通过占位符注入
    user = prompts.render(
        "suggest_sub_topics.txt",
        title=(title or "").strip(),
        description=(description or "").strip() or "（未提供）",
        existing=exist_text,
        hint=(hint or "").strip() or "（无）",
        count=str(count),
    )
    # 单条 user 消息：模板已包含角色、JSON 契约与字段长度约束
    resp = await get_chat_model().ainvoke([HumanMessage(content=user)])
    out = _text(resp) or ""

    # 解析 JSON：先剥 markdown 围栏，再 json.loads；失败返回空建议
    try:
        data = json.loads(extract_json(out or "{}"))
    except Exception:
        # 模型输出不可解析：返回空建议，由 Java 侧转成"AI 未给出建议"
        log.warning("suggest_sub_topics_bad_json raw=%s", out[:200])
        return "", []

    # 新契约是对象；旧契约/模型偶发返回纯数组时也兼容
    if isinstance(data, list):
        # 纯数组：没有主题徽标，只取子主题列表
        items, topic_icon = data, ""
    elif isinstance(data, dict):
        # 标准契约：sub_topics 数组 + topic_icon
        items = data.get("sub_topics") or []
        topic_icon = str(data.get("topic_icon") or "").strip()
    else:
        # 其它类型（数字/字符串）视为解析失败
        return "", []

    # 逐条清洗：只保留有 name 的条目，字段缺失给空串
    subs: list[dict[str, str]] = []
    for it in items:
        # 非对象条目直接跳过（模型偶尔夹带解释文字）
        if not isinstance(it, dict):
            continue
        # 名字是必填项：空白名字无法在前端渲染
        name = str(it.get("name") or "").strip()
        if not name:
            continue
        # 统一成 name / description / icon 三个字段
        subs.append({
            "name": name,
            "description": str(it.get("description") or "").strip(),
            "icon": str(it.get("icon") or "").strip(),
        })
    return topic_icon, subs


# ===== 实体类型建议 =====

async def suggest_entity_types(title: str, description: str = "") -> str:
    """让 LLM 为本主题设计一套实体类型清单（纯文本，每行一个类型）。"""
    # 模板在 prompts/suggest_entity_types.txt，这里只填标题与描述
    user = prompts.render(
        "suggest_entity_types.txt",
        title=(title or "").strip(),
        description=(description or "").strip() or "（未提供）",
    )
    # 单条 user 消息即可：模板已包含角色与输出格式要求
    resp = await get_chat_model().ainvoke([HumanMessage(content=user)])
    # 去掉模型偶尔包上的代码围栏
    out = (_text(resp) or "").strip()
    out = re.sub(r"^```[a-zA-Z]*\n", "", out)
    out = re.sub(r"\n```$", "", out)
    return out.strip()


# ===== 文档归类 =====

async def classify_document(filename: str, content: str,
                            options: list[dict[str, Any]]) -> str:
    """在候选子主题里挑一个最匹配的，返回子主题 id（挑不出返回空串）。

    Args:
        options: [{id, name, description}]，由 Java 侧从数据库取。
    """
    # 把候选列表压成一行一个：id / name / desc，模型按 id 选择
    lines = []
    for o in options or []:
        lines.append(
            f"- id={o.get('id', '')}, name={o.get('name', '')}, "
            f"desc={o.get('description', '')}"
        )
    # 模板在 prompts/classify_document.txt；正文只截前 300 字控制 token
    user = prompts.render(
        "classify_document.txt",
        filename=(filename or "").strip(),
        content=(content or "")[:300],
        options="\n".join(lines) or "（无）",
    )
    # 单条 user 消息：模板要求只返回 id=xxx
    resp = await get_chat_model().ainvoke([HumanMessage(content=user)])
    # 从回复里抠出 id=xxx
    m = re.search(r"id=([\w\-]+)", _text(resp) or "")
    if not m:
        return ""
    # 只接受候选列表里的 id，防止模型编造
    valid = {str(o.get("id")) for o in options or []}
    return m.group(1) if m.group(1) in valid else ""


# ===== 会话摘要 =====

async def summarize_conversation(history_text: str, previous_summary: str = "") -> str:
    """把"已有摘要 + 新对话增量"压成一段新摘要。

    提示词模板在 prompts/summarize_conversation.txt：
      Java 只传原始数据（历史正文 + 上一版摘要），合并措辞与字数限制由模板负责。
    """
    # 模板里 {{history}} 放增量对话，{{previous_summary}} 放上一版摘要
    prompt = prompts.render(
        "summarize_conversation.txt",
        history=history_text or "（无）",
        previous_summary=(previous_summary or "").strip() or "（无）",
    )
    # 单条 user 消息：模板已包含角色与输出要求，不需要再叠加 system
    resp = await get_chat_model().ainvoke([HumanMessage(content=prompt)])
    return (_text(resp) or "").strip()


# ===== 纯 LLM 对话 =====

def build_free_chat_messages(question: str,
                             history: list[dict[str, Any]] | None = None,
                             system: str | None = None) -> list[Any]:
    """组装纯对话消息：system（缺省用提示词文件）+ 历史 + 当前问题。"""
    sys_text = (system or "").strip() or prompts.load("free_chat.txt")
    messages: list[Any] = [SystemMessage(content=sys_text)]
    for m in history or []:
        text = str(m.get("content") or m.get("text") or "")
        if not text:
            continue
        role = str(m.get("role") or "user")
        # 会话摘要：Java 只传摘要正文，这里用提示词模板包装成系统消息
        if role == "system":
            messages.append(SystemMessage(
                content=prompts.render("memory_summary.txt", summary=text)))
            continue
        messages.append(AIMessage(content=text) if role == "assistant" else HumanMessage(content=text))
    messages.append(HumanMessage(content=question or ""))
    return messages


async def free_chat(question: str,
                    history: list[dict[str, Any]] | None = None,
                    system: str | None = None,
                    temperature: float | None = None) -> str:
    """纯 LLM 一次性回答（不检索知识库）。"""
    # 按用户温度取客户端；history 里的 system 消息由模板包装
    resp = await get_chat_model_for(temperature).ainvoke(
        build_free_chat_messages(question, history, system))
    return _text(resp) or ""


# ===== 抽取提示词：骨架 + 渲染 =====

def extraction_skeleton() -> str:
    """返回抽取提示词骨架（保留 {{占位符}}，供 Java 存库/展示）。"""
    return prompts.load("extraction_skeleton.yml")


def _indent(text: str, spaces: int = 2) -> str:
    """给块标量内容加统一缩进（YAML `|` 块里每行必须缩进）。"""
    pad = " " * spaces
    return "\n".join(pad + line if line.strip() else line for line in text.splitlines())


def _ensure_examples(yml: str) -> str:
    """补齐 LightRAG 必需的两个 examples 键，避免它抛 ValueError 导致抽取全失败。"""
    out = yml
    if "entity_extraction_examples:" not in out:
        out += (
            "\nentity_extraction_examples:\n"
            "  - |\n"
            "    entity{tuple_delimiter}<实体名>{tuple_delimiter}<实体类型>{tuple_delimiter}<实体描述>\n"
            "    relation{tuple_delimiter}<源实体>{tuple_delimiter}<目标实体>{tuple_delimiter}"
            "<关系关键词>{tuple_delimiter}<关系描述>\n"
            "    {completion_delimiter}\n"
        )
    if "entity_extraction_json_examples:" not in out:
        out += (
            "\nentity_extraction_json_examples:\n"
            "  - |\n"
            '    {"entities": [{"name": "<实体名>", "type": "<实体类型>", '
            '"description": "<实体描述>"}], '
            '"relationships": [{"source": "<源实体名>", "target": "<目标实体名>", '
            '"keywords": "<关系关键词>", "description": "<关系描述>"}]}\n'
        )
    return out


def _fill_skeleton(template: str, entity_types: str, title: str, description: str,
                   sub_topics: str, relation_types: str, style: str, language: str) -> str:
    """把主题素材填进骨架的占位符。"""
    return (template
            .replace("{{topic_title}}", title)
            .replace("{{topic_description}}", description)
            .replace("{{sub_topics}}", sub_topics)
            .replace("{{entity_types}}", _indent(entity_types))
            .replace("{{relation_types}}", _indent(relation_types))
            .replace("{{extraction_style}}", style)
            .replace("{{language}}", language))


def render_extraction(template: str | None,
                      title: str,
                      description: str = "",
                      sub_topics: list[str] | None = None,
                      entity_types: str = "",
                      relation_types: str = "",
                      extraction_style: str = "",
                      language: str = "中文") -> str:
    """渲染抽取提示词成品（给 LightRAG 读取的 YAML）。

    输入有两种形态：
      (a) 完整 YAML（含 entity_types_guidance）→ 直接填占位符；
      (b) 只有一段实体类型说明 → 当作素材塞进官方骨架；
      (c) 空 → 用官方骨架 + 默认实体类型。
    """
    tpl = (template or "").strip()
    ent = (entity_types or "").strip() or prompts.load("extraction_default_entity_types.txt").strip()
    subs = "、".join([s for s in (sub_topics or []) if str(s).strip()]) \
        or "（本主题暂未拆分子主题，按主题描述整体抽取）"
    rel = (relation_types or "").strip() \
        or "- 关系类型：相关、引用、影响、属于、发生于、位于、参与。"
    style = (extraction_style or "").strip() or "依据原文事实，不过度推断。"
    lang = (language or "").strip() or "中文"

    # (b) 用户只写了实体类型清单：用官方骨架包一层
    if tpl and "entity_types_guidance:" not in tpl:
        tpl = prompts.load("extraction_skeleton.yml")
        ent = (entity_types or template or "").strip() or ent
    # (c) 完全没有模板
    if not tpl:
        tpl = prompts.load("extraction_skeleton.yml")

    out = _fill_skeleton(tpl, ent, title or "", (description or "").strip(),
                         subs, rel, style, lang)
    return _ensure_examples(out)
