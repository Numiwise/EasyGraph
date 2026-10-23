# 模块定位：三个"一问一答"式 LLM 能力，不铺图，直接 ainvoke 拿完整回复
"""提示词工具集：专题描述润色、主题抽取 yml 渲染、子主题推荐三个轻量 LLM 能力。"""
# 业务流程归属：这是"提示词 / 轻量 LLM 工具"模块，被 routers/prompt.py 的三个端点调用：
# - /llm/prompt/polish            → polish_description（专题描述润色）
# - /llm/prompt/preview           → render_extraction_yml（主题抽取 yml 渲染）
# - /llm/prompt/suggest-subtopics → suggest_sub_topics（子主题推荐）
# 原理：这里刻意不走 langgraph 图编排——单步 LLM 调用就够，直接用 langchain 的
# ainvoke 等完整响应；SystemMessage 定角色与输出契约，HumanMessage 只放用户数据，
# 角色/数据分离是控制模型输出格式的标准手法。
# 出错后果：LLM 返回脏 JSON 时各函数内部降级（返回空列表或兜底文本），不会把异常
# 抛给 router 层；但 LLM 网络异常仍会向上抛，由 router 统一转 500。

# 延迟注解求值：tuple[...]/list[...] 等标注在导入期不必求值
from __future__ import annotations

# json：解析模型返回的子主题建议
import json
# logging：模块级 logger
import logging
# re：从模型回复里抠 ```json 围栏、压缩多余空行
import re
# Any：LLM 返回结构宽容，不做强类型约束
from typing import Any

# HumanMessage/SystemMessage：langchain 的对话消息封装（角色 + 内容）
from langchain_core.messages import HumanMessage, SystemMessage

# get_chat_model：取单例 ChatOpenAI 客户端（模型/温度由 settings 决定）
from app.clients.openai_chat import get_chat_model

# 本模块 logger
log = logging.getLogger(__name__)


# ===== 工具：提取 JSON =====

# JSON 清洗工具：模型很爱套 markdown 围栏，解析前必须先剥壳
def extract_json(text: str) -> str:
    """把 LLM 回复里被 markdown 围栏包住的 JSON 抠出来。"""
    # 原理：模型即使被要求"只返 JSON"，也常套一层 ```json ... ``` 围栏，
    # 直接 json.loads 会失败；先用正则剥掉围栏，再交给调用方解析。
    # 出错后果：没命中围栏就原样返回 strip 后的文本（可能本来就是纯 JSON，
    # 也可能是垃圾），脏数据由调用方的 try/except 兜底。
    # (?:json)? 兼容 ```json 与 ``` 两种围栏；re.DOTALL 让 . 跨行；非贪婪取第一个围栏
    m = re.search(r"```(?:json)?\s*(.*?)\s*```", text, re.DOTALL)
    # 命中就返回围栏内容，否则返回去掉首尾空白的原文
    return m.group(1) if m else text.strip()


# ===== 描述润色 =====

# 润色任务的 system prompt：把角色钉死在"内容编辑"，只改写不发挥
POLISH_SYSTEM = (
    # 角色定位：先让模型知道自己是编辑，输出语气才稳定
    '你是一名知识图谱专题的内容编辑。\n'
    # 讲清输入形态：只有标题 + 一段可能为空的描述，不能指望更多上下文
    '用户会给你专题标题和一段简短描述（可能空）。\n'
    # 唯一任务：润色，并点明润色是为了让后续 AI 抽取更准
    '你的任务：润色这段描述，让它更清晰、专业、便于 AI 后续抽取。\n'
    # 下面是 4 条硬约束，模型不遵守时前端会出现过长、带前缀的脏描述
    '要求：\n'
    # 长度约束：太短信息不足，太长前端卡片放不下
    '1) 80-160 字之间\n'
    # 面向普通用户：禁止把内部术语写进主题描述
    '2) 用通俗中文（避免"LLM / 抽取 / prompt"等术语）\n'
    # 事实约束：只改写不编造，防止凭空给主题加内容
    '3) 保留原意，不引入新事实\n'
    # 格式约束：去掉"描述："这类前缀与多余空行，返回值可直接入库展示
    '4) 不要前缀（如"描述："）、不要前后空行\n'
    # 最后再强调输出形态，减少模型答"好的，以下是润色结果"的概率
    '直接返回润色后的描述正文。'
    # 拼成完整 system prompt，行间已带换行符
)


# 润色入口：router 直接 await，输入是用户草稿，输出可直接入库的描述正文
async def polish_description(title: str, user_desc: str) -> str:
    """润色专题描述：把口语化的短描述改写成可直接展示的专业描述。"""
    # 业务含义：用户建主题时随手写的描述往往口语化；润色后既给用户看，也作为后续
    # 实体抽取的引导语——描述质量直接影响抽出来的实体质量。
    # 原理：ainvoke 一次性拿完整回复（润色文本很短，没必要流式）。
    # 出错后果：LLM 返回空/纯空白时回落到用户原文（or user_desc），保证接口永远有值。
    # 拿单例 LLM 客户端（model / temperature 等由 settings 决定）
    chat = get_chat_model()
    # 用户消息：标题 + 原描述拼装；描述为空就留空串，让模型自行补写
    user = f"专题标题：{title.strip()}\n专题描述：{(user_desc or '').strip()}\n请直接返回润色后的描述正文。"
    # ainvoke 是异步调用：system 定角色、user 给数据，内部就是一次完整的 HTTP 请求
    resp = await chat.ainvoke([
        # 角色与约束：system 放操作规范
        SystemMessage(content=POLISH_SYSTEM),
        # 用户数据：user 只放本次要润色的内容
        HumanMessage(content=user),
    # 两条消息按 [system, user] 顺序组成本次对话
    ])
    # 取回复文本；不是标准 Message 结构时降级用 str()
    out = resp.content if hasattr(resp, "content") else str(resp)
    # 清洗：去首尾空白，并把 3 个以上连续空行压成一个空行
    cleaned = re.sub(r"\n{3,}", "\n\n", (out or "").strip())
    # 空结果回落到用户原文，绝不让接口返回空描述
    return cleaned or user_desc or ""


# ===== 子主题推荐 =====

# 子主题推荐任务的 system prompt：严格 JSON 输出 + 长度约束
# icon 是子主题卡片右上角的徽标：模型按子主题内容挑一个最有代表性的汉字，
# 保证同一个子主题在所有页面显示同一个字（此前是前端写死轮转，两个页面还不一致）。
# topic_icon 是【主题级】徽标（首页主题卡右上角那个字）：按主题名挑一个代表字，
# 与子主题在同一次调用里产出，不额外多花一次 LLM 费用。
# 输出契约为对象：{"topic_icon":"...","sub_topics":[...]}
# （兼容旧数组格式：历史 prompt/缓存可能仍返回纯数组，解析时两种都认）
SUGGEST_SUBS_SYSTEM = (
    # 角色：专题拆解助手，任务是拆分而不是泛泛讨论
    '你是知识图谱专题的拆解助手。\n'
    # 说明要做两件事：拆出 N 个子主题 + 给整个主题挑一个徽标
    '用户给一个主题，输出 N 个互不重叠的子主题建议，并给整个主题挑一个代表徽标。\n'
    # 强调输出必须是 JSON 对象，而不是解释性文字
    '严格按 JSON 对象返回，形如：\n'
    # 给出字段结构样板：topic_icon + sub_topics[ name / description / icon ]
    '{"topic_icon":"...","sub_topics":[{"name":"...","description":"...","icon":"..."}, ...]}\n'
    # 字段长度约束：名字太长前端卡片会被撑坏
    'name 不超过 12 个汉字；description 一句话（不超过 30 字）。\n'
    # 子主题徽标的取字规则 + 正例，避免模型返回序号或"其他"
    'icon 填 1 个汉字：用这个子主题里最有代表性、最核心的那个字（如"力学与运动学"→"力"，\n'
    # 继续给正例，并明确禁止序号与无意义字
    '"电磁学"→"电"，"光学现象"→"光"），不要用序数（1、2、3）或"其他"这类无意义字。\n'
    # 主题级徽标同理：只取一个字 + 正例
    'topic_icon 同样填 1 个汉字：取整个主题最有代表性的字（如"高中物理"→"物"，\n'
    # 补第二个正例与禁止条件
    '"中国古代史"→"史"），不要序数。\n'
    # 收尾再压一次格式，减少前后缀说明文字
    '只返 JSON，不要前缀说明。'
    # 拼成完整 system prompt
)


# 拆主题入口：一次调用同时产出主题徽标与子主题候选，晚点由前端勾选
async def suggest_sub_topics(
    # 三个入参拆行写：标题、描述、期望的子主题数量
    title: str, desc: str, count: int
    # 签名到此结束，返回 (主题徽标, 子主题列表)
) -> tuple[str, list[dict[str, str]]]:
    """按 count 推荐子主题，并给主题本身挑一个徽标字。"""
    # 业务含义："拆主题"功能的核心——大主题拆成 N 个可独立建库的子主题，
    # 是知识图谱冷启动的入口（用户从 0 开始时 AI 先帮搭骨架）。
    # 出错后果：模型输出解析失败 → 返回 ("", [])，前端显示"无建议"而不是报错；
    # 单条建议字段缺失或不是 dict 会被静默跳过。
    # 返回 (topic_icon, sub_topics)；topic_icon 为空串时调用方按主题名首字兜底。
    # 单例 LLM 客户端
    chat = get_chat_model()
    # 用户输入按行拼：标题、描述、期望数量各占一行，模型更不容易漏读
    user = (
        # 标题：决定拆分方向
        f"主题标题：{title.strip()}\n"
        # 描述：补充主题边界，避免拆出跑题的子主题
        f"主题描述：{(desc or '').strip()}\n"
        # 数量要求：count 已由 schemas 层限定在 3-6
        f"请推荐 {count} 个子主题。"
    # 三段拼成完整的用户输入
    )
    # 异步调用 LLM：system 定 JSON 输出契约，user 给主题信息
    resp = await chat.ainvoke([
        # 输出契约：对象格式 + icon / topic_icon 的取字规则
        SystemMessage(content=SUGGEST_SUBS_SYSTEM),
        # 用户数据：主题标题、描述、数量
        HumanMessage(content=user),
    # 两条消息组成一次调用
    ])
    # 取回复文本（非标准结构时降级 str）
    out = resp.content if hasattr(resp, "content") else str(resp)
    # 解析失败必须兜住：模型输出不可信，不能让它把接口打成 500
    try:
        # 先剥掉 markdown 围栏再 json.loads；脏输出在这里抛异常
        data = json.loads(extract_json(out or "{}"))
    # 捕获所有解析异常（JSONDecodeError 等），统一走空结果降级
    except Exception:
        # 返回空结果：功能不可用但不报错，前端显示"无建议"
        return "", []
    # 兼容两种输出格式：
    #   新契约 = 对象 {"topic_icon":"...","sub_topics":[...]}
    #   旧契约 = 纯数组 [{name,...}, ...]（历史 prompt 缓存或模型不守指令时）
    if isinstance(data, dict):
        # 主题徽标：缺失或脏值统一归一为空串，由 Java 侧按主题名首字兜底
        topic_icon = (data.get("topic_icon") or "").strip()
        # 建议列表：新契约把它放在 sub_topics 字段里
        items = data.get("sub_topics") or []
    # 不是对象，就按旧契约当成纯数组处理
    else:
        # 旧数组格式：没有主题徽标，留空让调用方兜底
        topic_icon = ""
        # 整个 data 就是建议数组
        items = data or []
    # 清洗后的建议列表（只保留约定字段）
    cleaned: list[dict[str, str]] = []
    # 遍历 items（上面两个分支都已归一为列表）：
    # 这里不能直接迭代 data——新契约下 data 是 dict，迭代拿到的是键名字符串，
    # isinstance(item, dict) 恒为 False，建议列表会静默变空。
    for item in items if isinstance(items, list) else []:
        # 非 dict 元素跳过（模型可能返回字符串数组）
        if not isinstance(item, dict):
            # 当前元素取不出字段，直接丢弃
            continue
        # name 必须非空：没有名字的子主题没有意义
        name = (item.get("name") or "").strip()
        # 名字为空就跳过这条建议
        if not name:
            # 丢弃无名字的建议
            continue
        # 只取约定字段，模型自由发挥的其他字段一律丢弃（收敛契约）
        cleaned.append({
            # 子主题名（已去空白）
            "name": name,
            # 一句话描述：缺失时给空串，前端按空描述渲染
            "description": (item.get("description") or "").strip(),
            # icon 缺失时留空串：Java 侧会按"名字首字"兜底，不阻断整条建议
            "icon": (item.get("icon") or "").strip(),
        # 单条建议装配完成
        })
    # 返回主题徽标 + 清洗后的建议列表（tuple 是 router 层的拆包契约）
    return topic_icon, cleaned


# ===== YML 渲染（主题级 prompt 模板）=====

# LightRAG entity_extraction profile 的 yml 模板：
# guidance_lines 是 LLM 生成的实体/关系类型建议，缩进 2 空格是 yml 块标量的语法要求。
# 逐行拆成字符串常量再隐式拼接，只为让每一行都能单独写注释；拼出来的文本与
# 整段三引号字符串完全一致，str.format 的占位符（含 {{ }} 转义）也原样保留。
YML_TEMPLATE = (
    # 文件头注释：yml 在共享卷里被人打开时，一眼知道是谁生成的
    '# EasyGraph : auto-generated entity_extraction profile\n'
    # 记录主题名：同一目录下多份 profile 靠它区分归属
    '# Topic: {title_safe}\n'
    # 记录生成方：出问题知道该去查哪个服务
    '# Generated by: easygraph-llm-service\n'
    # YAML 文档起始分隔符，标准解析器靠它确认文档边界
    '---\n'
    # 实体类型指导字段：| 是块标量，把多行 guidance 原样收进一个字符串
    'entity_types_guidance: |\n'
    # LLM 生成的实体/关系类型建议；guidance_lines 自带 2 空格缩进与结尾换行
    '{guidance_lines}'
    # 静态示例区：给抽取模型示范每条记录的书写格式
    'entity_extraction_examples:\n'
    # 示例 1 占位（真实抽取时由 LightRAG 侧替换或忽略）
    '  - "<|example1|>".\n'
    # 示例 2 占位
    '  - "<|example2|>".\n'
    # JSON 示例区：示范结构化输出里每个字段的名字
    'entity_extraction_json_examples:\n'
    # 单条 JSON 示例；{{ }} 是 str.format 的转义写法，最终产物是单层大括号
    '  - \'{{"entity_name": "...", "entity_type": "...", "description": "..."}}\'\n'
    # 模板拼接结束（拼出的文本与原来整段三引号字符串完全一致）
)


# yml 渲染任务的 system prompt：让模型扮演抽取策略顾问
RENDER_SYSTEM = (
    # 角色：抽取策略顾问，输出的是"怎么抽"的建议
    '你是知识图谱抽取策略顾问。\n'
    # 任务：按主题给出实体类型优先级、关系类型偏好与抽取风格
    '根据用户的主题，输出该主题的实体类型优先级、关系类型偏好与抽取风格。\n'
    # 以下是格式与长度要求
    '要求：\n'
    # 实体类型数量上限 + 排序要求：进 yml 后 LightRAG 会按这个优先级提示模型
    '1) 实体类型不超过 8 类，按重要性排序\n'
    # 关系类型数量上限：太多会让抽取变得发散
    '2) 关系类型不超过 6 类\n'
    # 抽取向的一句话风格描述
    '3) 抽取风格一句话（学术/通俗/纪实 等）\n'
    # 面向普通用户 + 长度约束
    '4) 用通俗中文，150-300 字之间\n'
    # 收尾：只要正文，避免产出多余包装文字
    '5) 直接输出正文，不要前缀'
    # 拼成完整 system prompt
)


# 渲染入口：模型给"怎么抽"的建议，这里套模板产出 LightRAG 认得的 yml 全文
async def render_extraction_yml(title: str, desc: str, sub_topics: list[str]) -> tuple[str, str]:
    """渲染符合 LightRAG entity_extraction_prompt_profile schema 的 YML。"""
    # 业务含义："AI 生成主题抽取策略"——用户不用手写 yml；模型按主题信息给出实体
    # 类型/关系类型建议，套进 LightRAG 认识的模板，Java 侧落盘到共享卷的
    # entity_type/{topic_id}.yml，抽取时由 LightRAG 加载。
    # 出错后果：模型返回空文本时使用内置兜底 guidance（通用实体类型集），
    # 保证一定产出一份合法 yml，不至于让主题抽取没有 profile 可用。
    # 返回 (yml 全文, 策略摘要)，摘要供前端卡片展示。
    # 单例 LLM 客户端
    chat = get_chat_model()
    # 子主题拼成顿号分隔串；没有子主题时明确告诉模型"按描述自行推断"
    sub_str = "、".join(sub_topics) if sub_topics else "（按主题描述自动推断）"
    # 用户消息：标题 + 描述 + 子主题清单，一次给全模型的判断依据
    user = f"主题标题：{title.strip()}\n主题描述：{(desc or '').strip()}\n子主题列表：{sub_str}\n请输出该主题的实体类型 / 关系类型 / 抽取风格建议。"
    # 异步调用 LLM 生成抽取策略建议
    resp = await chat.ainvoke([
        # 角色与输出要求：顾问口吻，限定类型数量与字数
        SystemMessage(content=RENDER_SYSTEM),
        # 用户数据：主题信息 + 子主题
        HumanMessage(content=user),
    # 两条消息组成一次调用
    ])
    # 取回复文本并清洗；or "" 兜住 None
    guidance = (resp.content if hasattr(resp, "content") else str(resp) or "").strip()
    # 空回复必须有兜底，否则拼出来的 yml 关键字段会一片空白
    if not guidance:
        # 兜底 guidance：通用实体/关系类型集，模型失联时也能产出合法 yml
        guidance = "实体类型（按重要性排序）：人物、地点、事件、文献、机构、概念。\n关系类型：相关、引用、影响、属于、发生于。\n抽取风格：依据原文事实，不过度推断。"

    # 标题清洗：去掉回车换行——标题要写进 yml 注释行，换行会把 yml 结构切断
    title_safe = (title or "").replace("\r", "").replace("\n", " ")
    # guidance 每行缩进 2 空格：yml 块标量（|）要求块内内容统一缩进
    guidance_lines = "\n".join(f"  {ln.strip()}" for ln in guidance.splitlines())
    # 套模板生成 yml；guidance 为空时给占位行，保证占位符一定被替换
    yml_text = YML_TEMPLATE.format(
        # 主题名：进 yml 头部注释
        title_safe=title_safe,
        # 缩进后的 guidance，补结尾换行让下一个 key 另起一行
        guidance_lines=guidance_lines + "\n" if guidance_lines else "  （默认）\n",
    # 模板占位符替换完成
    )
    # 摘要：超过 80 字就截断加省略号，前端卡片只展示这么多
    summary = guidance[:80] + "..." if len(guidance) > 80 else guidance
    # 返回 yml 全文 + 摘要（tuple 是 router 层的拆包契约）
    return yml_text, summary
