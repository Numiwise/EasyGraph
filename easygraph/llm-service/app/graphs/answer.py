# 模块定位：AI 子管道的图定义，节点只读 state 返增量，进度帧由 writer 往外推
"""llm-service 的问答子管道（langgraph）。"""
# 本文件在整条问答链路里的位置：
#   上游 = Java ChatController（总管道），负责鉴权、会话、LightRAG 召回、主题范围解析、落库、可观测；
#   本文件 = AI 子管道，只做五件事：过滤 → 合并 → 重排 → 拼提示词 → 流式生成；
#   下游 = Java 继续落库/计费，前端按收到的帧渲染进度、引用、打字机效果。
#
# 为什么用 langgraph 而不是手写 if/else：
#   这是标准的工作流编排框架——节点只关心"读 state → 返回增量"，边决定执行顺序。
#   好处一是状态传递由框架 merge，节点之间不用互相 import；
#   好处二是节点内可以用 get_stream_writer() 推自定义事件，天然适配逐帧下发；
#   好处三是以后要加"引用校验 / 多路召回 / 对比主题"，加节点加边即可，路由层不用改。
#
# 帧协议（NDJSON，一行一帧）：
#   stage       {type:"stage", stage, label, note}      节点进度
#   evidence    {type:"evidence", evidence:{entities, relations}}
#   references  {type:"references", references:[...]}
#   delta       {type:"delta", text}                    回答增量
#   error       {type:"error", error}
#   stream_end  {type:"stream_end"}                     流结束标记
#
# 作用域（scope）语义：Java 传 scoped=true 时本管道严格按白名单裁剪，
#   chunk    ：chunk_id 中 doc-<md5>-chunk- 的 md5 必须在 allowed_doc_md5s；
#   实体     ：名字去空白转小写后必须在 allowed_entity_keys；
#   关系     ：两端名字排序后用控制字符 U+0001 连接，必须在 allowed_relation_keys。
#   scoped=false 表示用户没选主题，不裁剪，直接用全量召回结果回答。
from __future__ import annotations

# logging：节点日志
import logging
# Any / TypedDict：state 结构由 Java 侧动态拼装，字段类型只做提示
from typing import Any, TypedDict

# get_stream_writer：节点内推自定义帧的入口（langgraph 运行时上下文里才有）
from langgraph.config import get_stream_writer
# StateGraph：图定义；END：终点标记
from langgraph.graph import END, StateGraph

# langchain 的三类消息：系统提示词 / 模型旧回答 / 用户提问
from langchain_core.messages import AIMessage, HumanMessage, SystemMessage

# 统一 LLM 客户端工厂：模型名、地址、超时都由环境变量决定
# 提示词仓库：回答模板来自 app/prompts/answer_system.txt，本文件不内联提示词
from app import prompt_store as prompts
# 按用户温度取客户端（bind 不影响单例）
from app.graphs.prompt_simple import get_chat_model_for
# 已有的重排实现（RRF + cross-encoder + 阈值），全服务只此一处
from app.retrieval.rerank import rerank_chunks
# BM25 关键词召回：模式名里带 bm25 时启用，与图谱/向量召回合并后统一重排
from app.retrieval.bm25 import bm25_retrieve
# structlog：结构化日志（key=value）
import structlog

# 模块级 logger：日志名就是模块路径，便于按模块过滤
log = structlog.get_logger()

# 关系 key 内部连接符，与 Java TopicBindingService.REL_JOIN 保持一致（两端必须完全相同）
REL_JOIN = "\u0001"


# 子管道状态：Java 拼好输入字段，各节点逐步补上过滤/重排/提示词/答案
class AnswerState(TypedDict, total=False):
    """子管道的 state（TypedDict 让 langgraph 知道字段，运行期仍是 dict）。"""
    # total=False：所有字段都可缺省，节点里统一用 .get(...) 取，缺了就当空值

    # 输入
    # 用户这一轮的问题
    question: str
    # 用户所选主题（Java 只传元数据，不传提示词）：[{id, title, description}]
    topics: list[dict[str, Any]]
    # 多轮历史，元素形如 {"role": "user"/"assistant", "content": "..."}
    history: list[dict[str, Any]]
    # LightRAG 原始召回的文档片段
    chunks: list[dict[str, Any]]
    # LightRAG 召回的实体
    entities: list[dict[str, Any]]
    # LightRAG 召回的关系
    relations: list[dict[str, Any]]
    # 用户是否选了主题（true 才按白名单裁剪）
    scoped: bool
    # 主题允许的文档 md5 列表
    allowed_doc_md5s: list[str]
    # 主题允许的实体名（已归一化）
    allowed_entity_keys: list[str]
    # 主题允许的关系 key（两端排序后用 U+0001 拼接）
    allowed_relation_keys: list[str]
    # 中间结果
    # 过滤节点输出：裁剪后的片段
    filtered_chunks: list[dict[str, Any]]
    # 过滤节点输出：裁剪后的实体
    filtered_entities: list[dict[str, Any]]
    # 过滤节点输出：裁剪后的关系
    filtered_relations: list[dict[str, Any]]
    # 重排节点输出：按相关性排好序的片段
    ranked_chunks: list[dict[str, Any]]
    # 拼提示词节点输出：可直接喂给模型的 system prompt
    prompt: str
    # 生成结果（完整答案）；节点返回的 key 必须在 state 里声明，否则 langgraph 拒绝更新
    answer: str
    # 用户可调：采样温度（None 用服务端默认）
    temperature: float | None
    # 用户可调：最终进入提示词的片段条数（None 用默认 10）
    top_k: int | None
    # 本次检索模式：带 bm25 的模式会额外做关键词召回
    mode: str
    # LightRAG workspace：BM25 拉语料时按主题范围使用
    workspace: str


# 节点 0：BM25 关键词召回（只在 mode 含 bm25 时执行）
async def bm25_recall_node(state: AnswerState) -> dict[str, Any]:
    """按关键词召回补充候选块，与 LightRAG 的召回结果合并。"""
    # 模式名里没有 bm25：直接跳过，不产生任何额外开销
    mode = str(state.get("mode") or "mix")
    if "bm25" not in mode:
        return {}
    # 主题范围：严格模式下只在这些文档里检索
    scoped = bool(state.get("scoped"))
    md5s = [str(x).strip() for x in (state.get("allowed_doc_md5s") or []) if str(x).strip()]
    # 严格模式 + 主题内没有文档：BM25 没有可检索语料，直接返回空
    if scoped and not md5s:
        _emit({"type": "stage", "stage": "bm25", "label": "关键词匹配",
               "note": "主题范围内没有文档"})
        return {}
    # 关键词召回（内部带语料缓存 + jieba 分词 + BM25Okapi 打分）
    hits = await bm25_retrieve(state.get("question") or "", md5s)
    # 进度帧：前端把 bm25 阶段映射到"查找资料"这一步
    _emit({"type": "stage", "stage": "bm25", "label": "关键词匹配",
           "note": f"命中 {len(hits)} 条"})
    if not hits:
        return {}
    # 与 LightRAG 召回合并：BM25 命中放前面，最终顺序由 cross-encoder 重排决定
    merged = hits + list(state.get("chunks") or [])
    return {"chunks": merged}


# 帧推送工具：把一帧交给 langgraph 的 custom stream，路由层据此逐帧下发
def _emit(obj: dict[str, Any]) -> None:
    """把一帧自定义事件推给调用方（langgraph custom stream）。"""
    # 原理：节点里 writer 写出的对象，会被 astream(stream_mode="custom") 逐帧产出，
    # 路由层拿到就立刻转发，不需要等整个节点 return。
    try:
        # 取当前运行上下文的 writer；它只在图执行期间存在
        writer = get_stream_writer()
        # 立刻推一帧出去，前端这时就能看到进度
        writer(obj)
    # 不在 langgraph 运行时上下文里调用会抛异常；吞掉即可（pragma: no cover，仅防御），
    # 节点逻辑不能因为"推不了进度"而失败
    except Exception:
        # 静默忽略：进度帧是锦上添花，不影响回答正确性
        pass


# 文档归属解析：从 chunk_id 里抠出 md5，用来和主题白名单做比对
def _md5_of_chunk(c: dict[str, Any]) -> str:
    """从 chunk_id 解析文档 md5：doc-<md5>-chunk-NNN。"""
    # 兼容两种字段名：LightRAG 原生 chunk_id，或上游改写过的 id
    cid = str(c.get("chunk_id") or c.get("id") or "")
    # 不符合本约定的 id（比如实体行）直接判空，后续 set 判定会把它们裁掉
    if not cid.startswith("doc-"):
        # 返回空串而非 None，调用方可以直接拿去做 in 判定
        return ""
    # 从右往左找最后一个 "-chunk-"，防止正文里也出现同名字样
    p = cid.rfind("-chunk-")
    # 取 doc- 之后的 md5 段；分隔符位置异常也返回空串
    return cid[4:p] if p > 4 else ""


# 名字归一化：必须与 Java 侧写白名单的规则一致，否则同样一个实体会被判成不在主题内
def _norm(name: Any) -> str:
    """实体名归一化：去空白 + 小写（与 Java 侧写入规则一致）。"""
    # name 可能是 None / 数字，统一转字符串再裁剪；两边规则不一致会导致实体被误裁
    return str(name or "").strip().lower()


# 关系 key：两端先归一化再排序拼接，保证无方向的关系在两侧算出同一个串
def _rel_key(a: Any, b: Any) -> str:
    """关系 key：两端归一化后排序，用控制字符连接（方向无关）。"""
    # 先把两端归一化，保证 "A"-"B" 与 "a"-" b " 落到同一个 key
    x, y = _norm(a), _norm(b)
    # 排序后拼接：图里的关系无方向，白名单也只存一份
    return f"{x}{REL_JOIN}{y}" if x <= y else f"{y}{REL_JOIN}{x}"


# 节点 1：按主题白名单裁剪召回的片段/实体/关系，未选主题则原样放行
def filter_node(state: AnswerState) -> dict[str, Any]:
    """节点 1：按所选主题裁剪召回结果。"""
    # langgraph 节点约定：读整个 state，只返回自己改动的字段（增量），
    # 框架负责把它 merge 进下游节点看到的 state，所以这里不需要回写输入字段。
    # 召回片段可能为空（用户问的内容图里根本没有）
    chunks = state.get("chunks") or []
    # 实体同理，字段缺失按空列表处理
    entities = state.get("entities") or []
    # 关系同理
    relations = state.get("relations") or []
    # scoped 由 Java 根据"用户是否选了主题"决定，这里只做布尔归一
    scoped = bool(state.get("scoped"))

    # 没选主题：不做裁剪，全部放行，省一次全量遍历
    if not scoped:
        # 先推进度帧，让前端知道这一步在跑（哪怕瞬间完成）
        _emit({"type": "stage", "stage": "filtering", "label": "主题过滤",
               # note 带上数量，前端进度条能直接显示规模
               "note": f"未选主题，保留 {len(chunks)} 条"})
        # 原样透传给下游 merge 节点
        return {"filtered_chunks": chunks, "filtered_entities": entities,
                # 关系也原样透传，保证证据子图完整
                "filtered_relations": relations}

    # 转 set 加速判定；空 set 表示"该主题没有任何对象" → 严格模式下全部裁掉
    docs = {str(x).strip() for x in (state.get("allowed_doc_md5s") or []) if str(x).strip()}
    # 实体白名单也统一小写去空白，与 _norm 保持一致
    ent_keys = {str(x).strip().lower() for x in (state.get("allowed_entity_keys") or []) if str(x).strip()}
    # 关系 key 是拼好的整串，不能再做归一化，否则会与 Java 写入的值对不上
    rel_keys = {str(x) for x in (state.get("allowed_relation_keys") or []) if str(x)}

    # 片段裁剪：只保留 md5 命中白名单的 chunk，其余视为主题外内容丢弃
    kept_chunks = [c for c in chunks if _md5_of_chunk(c) in docs]
    # 实体裁剪：名字归一化后必须命中白名单
    kept_entities = [
        # 逐个判断，命中则保留
        e for e in entities
        # 实体字段有三套写法（原生 / 上游别名 / id），按优先级取
        if _norm(e.get("entity_name") or e.get("name") or e.get("entity_id")) in ent_keys
        # 列表推导结束
    ]
    # 关系裁剪结果，顺序保持原召回顺序
    kept_relations = []
    # 逐条检查关系两端是否都在白名单
    for r in relations:
        # 源端字段名同样不统一，做兼容
        s = r.get("src_id") or r.get("source")
        # 目标端字段名做兼容
        t = r.get("tgt_id") or r.get("target")
        # 缺任一端的关系无法判定归属，直接丢
        if not s or not t:
            # 跳过脏数据
            continue
        # 两端排序拼 key 后查白名单，命中才保留
        if _rel_key(s, t) in rel_keys:
            # 保留原对象，下游还要用它画子图、拼表格
            kept_relations.append(r)

    # 推一帧带前后数量的进度，前端能直观看到裁剪力度
    _emit({"type": "stage", "stage": "filtering", "label": "主题过滤",
           # 说明里同时给 chunk 和实体的前后条数
           "note": f"chunk {len(chunks)}→{len(kept_chunks)} · 实体 {len(entities)}→{len(kept_entities)}"})
    # 三个过滤结果一起交给下游，关系没有单独计数但同批传出
    return {"filtered_chunks": kept_chunks, "filtered_entities": kept_entities,
            # 关系走 filtered_relations 字段
            "filtered_relations": kept_relations}


# 节点 2：按 chunk_id 去重，同一片段被多路召回时保留先到的那一份
def merge_node(state: AnswerState) -> dict[str, Any]:
    """节点 2：按 chunk_id 去重（同一 chunk 可能被多路/多次召回）。"""
    # dict 保序：Python 3.7+ 插入顺序即遍历顺序，先出现的片段位置固定
    seen: dict[str, dict[str, Any]] = {}
    # 只看上一节点过滤后的结果，原始召回不再参与
    for c in state.get("filtered_chunks") or []:
        # 取唯一键：优先 chunk_id，其次上游改写的 id
        cid = str(c.get("chunk_id") or c.get("id") or "")
        # 没有 id 的脏数据用正文前 80 字兜底，避免整条被当成同一条
        key = cid or ("txt:" + str(c.get("content") or c.get("text") or "")[:80])
        # setdefault：同 key 只保留先到的那条（多路召回重复时取最早一份）
        seen.setdefault(key, c)
    # 转回列表，顺序仍是首次出现顺序
    merged = list(seen.values())
    # 进度帧：数字是去重后的实际条数
    _emit({"type": "stage", "stage": "merging", "label": "去重合并", "note": f"{len(merged)} 条"})
    # 复用 filtered_chunks 字段往下传，state 里不出现两套并列字段
    return {"filtered_chunks": merged}


# 节点 3：调 cross-encoder 重排，并顺带按最终顺序产出引用列表
async def rerank_node(state: AnswerState) -> dict[str, Any]:
    """节点 3：cross-encoder 重排（llm-service 是唯一重排入口）。"""
    # 拿到去重后的候选片段
    chunks = state.get("filtered_chunks") or []
    # 重排要跑模型、耗时最长，先推一帧免得前端以为卡死
    _emit({"type": "stage", "stage": "reranking", "label": "重排",
           # 候选数就是本次重排的输入规模
           "note": f"{len(chunks)} 条候选"})
    # 有候选才调重排：空列表直接给空结果，省一次模型调用；
    # top_k 由用户设置（默认 8~10），夹到 1~20 防止一次塞太多片段
    try:
        top_k = max(1, min(int(state.get("top_k") or 10), 20))
    except (TypeError, ValueError):
        # 脏参数退化成默认值，不能让一次重排因为参数问题整体失败
        top_k = 10
    # 重排入口：llm-service 统一用 cross-encoder
    ranked = await rerank_chunks(state.get("question", ""), chunks, top_k=top_k) if chunks else []
    # 引用：必须与提示词里的 [n] 编号一一对应，所以按 chunk 逐条产出、不做按文件去重。
    # 提示词里片段编号是 "[i+1] 正文"，用户点/悬停 [3] 时前端就取 references[2]。
    refs: list[dict[str, Any]] = []
    # 按重排后的顺序遍历，越靠前说明越相关，引用也越靠前
    for c in ranked:
        # 只有带文件路径的片段才能生成引用（纯文本片段没有来源文件）
        path = str(c.get("file_path") or "")
        # 没有路径就跳过，避免前端出现空引用条目
        if not path:
            # 跳过本条
            continue
        # 追加一条引用；位置即角标编号（1 起）
        refs.append({
            # 引用角标对应的片段 id
            "reference_id": str(c.get("chunk_id") or c.get("id") or ""),
            # 展示给用户的文件路径
            "file_path": path,
            # 原文片段：前端 hover [n] 时要展示"这段话出自哪一段"，
            # 截到 600 字防止 references 帧过大（完整正文仍在 chunk 里）
            "content": [str(c.get("content") or c.get("text") or "")[:600]],
            # 重排后的相关性分，前端可用来排序或标注
            "score": c.get("score"),
        })
    # 有引用才推帧：空引用帧会让前端先闪一下空白列表
    if refs:
        # references 是独立帧类型，前端据此渲染"参考资料"区
        _emit({"type": "references", "references": refs})
    # 排好序的片段交给拼提示词节点
    return {"ranked_chunks": ranked}


# 节点 4：把主题与证据填进提示词模板（模板由本服务的 prompts/answer_system.txt 提供）
def build_prompt_node(state: AnswerState) -> dict[str, Any]:
    """节点 4：渲染回答提示词（主题 + 问题 + 实体 + 关系 + 片段）。"""
    # 实体来自过滤节点（已按主题裁剪）
    entities = state.get("filtered_entities") or []
    # 关系同来源
    relations = state.get("filtered_relations") or []
    # 片段只取重排后的：它们才是回答依据，也是引用角标的来源
    chunks = state.get("ranked_chunks") or []

    # 实体表（最多 50 行，控制 prompt 体积）
    # 先放 markdown 表头两行，没有数据时也靠这个判断是否要写"（无）"
    ent_lines = ["| 实体 | 类型 |", "|---|---|"]
    # 截断到 50 行：实体再多也只是背景知识，token 要优先留给证据片段
    for e in entities[:50]:
        # 每行一条表格记录；字段名有两套写法，做兼容
        ent_lines.append(f"| {e.get('entity_name') or e.get('name','')} | {e.get('entity_type') or e.get('type','')} |")
    # 关系表
    # 同样先放表头两行
    rel_lines = ["| 源 | 目标 | 关系 |", "|---|---|---|"]
    # 关系也截断 50 行，理由同上
    for r in relations[:50]:
        # 一条关系拆成两段源码，拼起来才是完整表格行（太长会被 linter 截断）
        rel_lines.append(
            # 源端 + 目标端
            f"| {r.get('src_id') or r.get('source','')} | {r.get('tgt_id') or r.get('target','')} "
            # 关系类型/描述
            f"| {r.get('relationship') or r.get('type','')} |")
    # 片段块：编号即引用角标（[1][2]...），与 references 帧的顺序一致
    ctx_lines = [f"[{i+1}] {c.get('content') or c.get('text','')}" for i, c in enumerate(chunks)]

    # 主题段：标题 + 描述（描述来自 Java 创建主题时保存的元数据）
    # 未选主题时明确写"全图检索"，避免模型自行假设主题边界
    topics = state.get("topics") or []
    topic_lines = []
    for t in topics:
        # 标题缺省用 id 兜底，至少让模型知道这是哪个主题
        title = str(t.get("title") or t.get("id") or "").strip()
        if not title:
            continue
        # 标题行带 id，便于回答里点名主题时对照
        topic_lines.append(f"### {title}（{t.get('id','')}）")
        desc = str(t.get("description") or "").strip()
        if desc:
            topic_lines.append(desc)
    topics_block = "\n".join(topic_lines) if topic_lines else "（未指定主题，按全图检索）"

    # 统一从提示词文件渲染：Java 不再参与任何提示词拼装
    prompt = prompts.render(
        "answer_system.txt",
        topics=topics_block,
        question=state.get("question") or "",
        # 表头占 2 行，长度 >2 才算真有数据，否则写"（无）"防止模型把表头当证据
        entities="\n".join(ent_lines) if len(ent_lines) > 2 else "（无）",
        relations="\n".join(rel_lines) if len(rel_lines) > 2 else "（无）",
        context="\n".join(ctx_lines) if ctx_lines else "（无）",
    )

    # 证据帧：前端右侧子图与日志页只展示真正进入生成阶段的证据
    _emit({"type": "evidence",
           # 只推过滤后的，不推原始召回，否则子图会冒出一堆主题外节点
           "evidence": {"entities": entities, "relations": relations,
                        # chunk 一并回传：日志页要展示每个回答用了哪些片段、来自哪篇文档
                        "chunks": chunks}})
    # 进度帧：提示词组装阶段
    _emit({"type": "stage", "stage": "building_prompt", "label": "组织提示词",
           # 片段条数即本次回答的引用上限
           "note": f"片段 {len(chunks)} 条"})
    # 结构化日志：线上排查时能还原这次生成到底用了多少证据
    log.info("answer_build_prompt", chunks=len(chunks), entities=len(entities), relations=len(relations))
    # 拼好的完整 system prompt 交给生成节点
    return {"prompt": prompt}


# 节点 5：astream 流式生成，每个 delta 立刻推帧，同时累积完整答案供 Java 落库
async def generate_node(state: AnswerState) -> dict[str, Any]:
    """节点 5：流式生成（每个 delta 立刻推给调用方）。"""
    # 按用户温度取客户端（bind 只影响这次生成，不改全局单例）
    chat = get_chat_model_for(state.get("temperature"))
    # 系统消息就是上一步拼好的"模板 + 证据"；缺失时给空串，避免消息构造报错
    messages: list[Any] = [SystemMessage(content=state.get("prompt") or "")]
    # 历史按原顺序转成 langchain 消息对象
    for m in state.get("history") or []:
        # 历史正文；有些前端会塞空占位消息
        text = str(m.get("content") or "")
        # 空正文没有信息量，部分模型还会因空消息直接报错
        if not text:
            # 跳过这条历史
            continue
        # 会话摘要：Java 只传摘要正文，这里用提示词模板包装成系统消息
        if str(m.get("role")) == "system":
            messages.append(SystemMessage(
                content=prompts.render("memory_summary.txt", summary=text)))
            continue
        # 模型自己的旧回答用 AIMessage，其余角色一律当用户消息
        messages.append(AIMessage(content=text) if str(m.get("role")) == "assistant"
                        # 用户历史提问用 HumanMessage
                        else HumanMessage(content=text))
    # 当前问题放最后：模型按消息顺序理解，问题必须在证据之后才问得准
    messages.append(HumanMessage(content=state.get("question") or ""))

    # 生成阶段的进度帧（这次是全流程最耗时的一步）
    _emit({"type": "stage", "stage": "generating", "label": "生成回答", "note": ""})
    # 累积完整回答，节点结束后写回 state，Java 侧可据此落库/统计
    full: list[str] = []
    # astream：模型边生成边返回，不用等全文生成完才下发
    async for chunk in chat.astream(messages):
        # 有的回调给消息对象，有的直接给字符串，两种都兜住
        text = chunk.content if hasattr(chunk, "content") else str(chunk)
        # 空增量（心跳/工具帧）不往下推，前端会画出空行
        if text:
            # 记进完整回答，保证 state 里的 answer 与前端看到的一致
            full.append(text)
            # delta 帧：前端收到就追加渲染，实现打字机效果
            _emit({"type": "delta", "text": text})
    # 返回拼好的完整回答（帧已逐条发过，这里是给 Java 落库用的）
    return {"answer": "".join(full)}


# 建图：五个节点线性串联，compile 后的图交给路由层用 astream 驱动
def _graph():
    """构建并编译子管道（线性五节点）。"""
    # StateGraph 的泛型参数就是流动的 state 类型；节点返回的增量由框架 merge
    g = StateGraph(AnswerState)
    # 节点 0：BM25 关键词召回（仅 bm25 模式执行；其他模式瞬间跳过）
    g.add_node("bm25_recall", bm25_recall_node)
    # 节点 1：主题过滤
    g.add_node("filter", filter_node)
    # 节点 2：去重合并
    g.add_node("merge", merge_node)
    # 节点 3：cross-encoder 重排
    g.add_node("rerank", rerank_node)
    # 节点 4：拼提示词
    g.add_node("build_prompt", build_prompt_node)
    # 节点 5：流式生成
    g.add_node("generate", generate_node)
    # 入口：先做可选的 BM25 关键词召回，再进过滤节点
    g.set_entry_point("bm25_recall")
    # BM25 与 LightRAG 召回合并后进过滤
    g.add_edge("bm25_recall", "filter")
    # 显式边 = 固定顺序；任一步抛异常整条流中断，由路由层兜成 error 帧
    g.add_edge("filter", "merge")
    # 去重后进重排
    g.add_edge("merge", "rerank")
    # 重排后进拼提示词
    g.add_edge("rerank", "build_prompt")
    # 提示词拼好后进生成
    g.add_edge("build_prompt", "generate")
    # 生成结束即整张图结束，路由层随后补 stream_end 帧
    g.add_edge("generate", END)
    # compile 会校验图结构并固化成可执行对象，开销不大但没必要每次请求都做
    return g.compile()


# 懒加载单例：compile 只做一次
_compiled = None


# 单例入口：进程内只编译一次，之后所有请求复用同一张图
def get_answer_graph():
    """取编译好的子管道（进程级单例）。"""
    # 声明要写模块级变量，否则赋值会变成局部变量并报 UnboundLocalError
    global _compiled
    # 首次调用才编译：避免 import 期做重活，冷启动更快
    if _compiled is None:
        # 编译结果缓存下来，后续请求直接复用同一张图
        _compiled = _graph()
    # 返回可执行图对象，路由层直接 astream
    return _compiled
