# 模块定位：4 路召回里的关键词一路，补向量召回对专有名词/编号的短板
"""BM25 关键字召回（第 4 路）。"""

# 实现思路：
# - 在内存维护一份"主题 chunk 池"（大图 + 主题元数据）
# - 每次召回：在池子里跑 BM25，返回 top-K
# - 简化：不做倒排索引重建（数据量小，重启时全量扫一次 LightRAG 即可）
#
# 依赖：rank_bm25（轻量，0 模型下载，pip install rank_bm25）
#
# 业务流程归属：问答流水线的召回阶段（BM25 路）。被 graphs/chat.py 调用：
# build_bm25_index_node 用 build_bm25_index() 建索引、multi_recall_node_async
# 用 bm25_recall() 做 4 路并行召回之一；本路结果与 LightRAG 三路一起进
# 融合去重 → 壳侧 rerank → 拼 prompt。
#
# BM25 算法原理：Okapi BM25 是基于词频（TF）的 probabilistic 检索打分——
# query 中的词在文档里出现越多、该词在语料库越稀有（IDF 高），文档得分越高；
# 带长度归一化参数 b（长文档不会单纯因为长而得高分）。相比向量召回，
# BM25 对专有名词/编号/术语的精确匹配更鲁棒（embedding 会把罕见词"稀释"掉）。
# 出错后果：索引未建时召回直接返回空 chunks（不抛异常），该路缺席。
from __future__ import annotations

# structlog：结构化日志，支持 log.info("事件名", key=value) 这种带字段写法
import structlog
# re：中英文分词的正则
import re
# Any：chunk 结构宽容
from typing import Any

# 模块级 logger：用 structlog 而不是标准库 logging，
# 因为下面的统计日志是 log.info("事件名", 字段=值) 形式，标准库会直接抛 TypeError
log = structlog.get_logger(__name__)


# 简单的中英文分词：按"连续字符段"切 token（英文靠空格天然分好段）
# 正则解释：[\u4e00-\u9fa5] 匹配 CJK 汉字、A-Za-z0-9_ 匹配英文数字下划线，
# + 号把连续的一段整体当成一个 token——所以"人工智能"是一个 token 而不是四个，
# query 与原文必须出现同样的连续字串才算命中（不引 jieba 的近似方案）
_TOKEN_RE = re.compile(r"[\u4e00-\u9fa5A-Za-z0-9_]+")


# 分词器：建索引与查询必须走同一个，否则两侧 token 对不上会静默全 0 分
def _tokenize(text: str) -> list[str]:
    """中英文混合分词：英文整词、连续汉字段整体成词。"""

    # 原理：BM25 需要 token 序列；这里不引入 jieba，靠正则把连续字符段整体当作
    # 一个 token（无词典的近似方案）。全部 lower：英文大小写归一，
    # "Transformer" 和 "transformer" 应匹配同一个 token。
    # 出错后果：text 为 None/空时 findall 返回空列表（安全）；但建索引与查询
    # 必须用同一个分词器，否则两边 token 对不上，BM25 会全 0 分（静默召回失败）。
    #
    # findall 提取所有 token 段并 lower 归一
    return [t.lower() for t in _TOKEN_RE.findall(text or "")]


# 模块级 BM25 索引（懒加载）：BM25Okapi 实例，None=未建
_bm25_index = None
# chunk 池：与索引对齐的原始 chunk 列表（下标即文档 id）
_bm25_chunks: list[dict[str, Any]] = []
# 分词语料：每条 chunk 的 token 列表（BM25Okapi 构造参数 + 对齐下标）
_bm25_tokenized_corpus: list[list[str]] = []


# 建索引：把 LightRAG 大图的 chunks 全量拉进内存，一次性算好词频与 IDF
def build_bm25_index(chunks: list[dict[str, Any]]) -> None:
    """从 chunks 列表构建 BM25 索引。"""

    # 在 4 路召回里的位置：只服务 BM25 这一路，属于"问答前的一次性准备"——
    # 冷启动或索引过期时由 build_bm25_index_node 调用，把 LightRAG 大图的
    # chunks 全量拉进内存，之后每次提问都直接在这个池子里打分，无需再取数。
    #
    # 原理：BM25Okapi 构造时对整个语料做 IDF 统计（词稀有度），这是一个
    # O(N×平均词数) 的一次性成本；之后 get_scores 才是 O(query 词数) 的快查询。
    # 业务含义：把 LightRAG 大图的 chunks 拉进内存建立关键词检索通道。
    # 出错后果：空 chunks 时索引置 None（is_index_ready 判 False，召回降级）；
    # 非法 chunk（无 content）分词为空列表，不影响整体构建。
    #
    # global 声明：重绑定模块级变量
    global _bm25_index, _bm25_chunks, _bm25_tokenized_corpus

    # 局部 import：rank_bm25 是可选依赖，延迟到真正建索引时才需要
    from rank_bm25 import BM25Okapi

    # 拷贝 chunk 池（防调用方后续原地修改污染索引）
    _bm25_chunks = list(chunks)
    # 逐 chunk 分词，得到与 _bm25_chunks 下标对齐的语料
    _bm25_tokenized_corpus = [_tokenize(c.get("content", "")) for c in _bm25_chunks]
    # 有语料才构造索引：BM25Okapi 不接受空列表（会除零/报错）
    if _bm25_tokenized_corpus:
        # 语料非空：构造 BM25Okapi（内部完成词频/IDF 统计）
        _bm25_index = BM25Okapi(_bm25_tokenized_corpus)
    # 空语料分支：明确把索引置 None，后续召回据此降级
    else:
        # 空语料：索引置 None，is_index_ready 返回 False
        _bm25_index = None
    # 构建完成日志：chunk 数量（全量拉取是否成功就看这条）
    log.info("bm25_index_built", n=len(_bm25_chunks))


# 就绪判断：图里用它决定要不要先建索引，未就绪时本路召回直接缺席
def is_index_ready() -> bool:
    """索引就绪判断（graphs/chat.py 的 build_bm25_index_node 冷启动判断用）。"""

    # 4 路召回里的位置：只作 BM25 路的开关判断，False 时该路整体缺席，
    # 其余三路（LightRAG naive/local/mix）照常工作。
    # 出错后果：返回 False 只意味着该路召回缺席，不影响其他路。
    #
    # 索引对象存在且池子非空才算就绪（两者必须同时满足）
    return _bm25_index is not None and len(_bm25_chunks) > 0


# 召回入口：声明成 async 只为和另外三路一起进 asyncio.gather，内部是纯 CPU 计算
async def bm25_recall(
    # question：用户问题原文，会被分词成 query token 去和语料打分
    question: str,
    # top_k：最多返回多少条命中 chunk（默认 10，控制下游候选池与 prompt 体积）
    top_k: int = 10,
    # 返回值：与 LightRAG 路同构的 {entities, relations, chunks, source}
) -> dict[str, Any]:
    """BM25 关键词召回（4 路召回中的第 4 路，专治专有名词/编号精确匹配）。"""

    # 在 4 路召回里的位置：与 lightrag_recall 的 naive/local/mix 三路一起被
    # asyncio.gather 并发调度；本路输出实体的空列表，只贡献 chunks。
    #
    # 原理：async 声明是为了与另外 3 路（LightRAG 异步调用）在 asyncio.gather
    # 里统一并发调度；BM25 本身是纯 CPU 内存计算（毫秒级），无需真异步。
    # 出错后果：索引未就绪返回空结果并 warning（调用方按"该路 0 命中"处理）。
    #
    # 索引未建：BM25 无法打分，返回空结构（source=bm25 供溯源）
    if not is_index_ready():
        # 打 warning 而不是静默：索引缺失会让召回质量明显下降，需要可观测
        log.warning("bm25_index_not_ready")
        # 空结构返回：保持 4 路返回格式一致，下游合并逻辑不用做特判
        return {"entities": [], "relations": [], "chunks": [], "source": "bm25"}

    # 显式 import + assert：让读者知道本函数依赖 rank_bm25；assert 双保险防 None
    # noqa: F401
    from rank_bm25 import BM25Okapi
    # 上面的 import 只是声明依赖；真正用到的索引对象在这里断言非空
    assert _bm25_index is not None

    # 问题分词：与建索引时用同一套分词器（分词不一致 = 打分全错）
    q_tokens = _tokenize(question)
    # get_scores：对全语料打 BM25 分，返回与 _bm25_chunks 对齐的分数数组；
    # 查询词不在任何文档时该项贡献 0 分（IDF 置零），不会报错
    scores = _bm25_index.get_scores(q_tokens)

    # 取 top_k（按分数降序）：enumerate 保留下标以便回查 chunk，-x[1] 降序
    indexed = sorted(enumerate(scores), key=lambda x: -x[1])[:top_k]
    # 结果容器：与 BM25 路标准结构里的 chunks 字段对应
    out_chunks: list[dict[str, Any]] = []
    # 遍历候选（下标 + 分数），按下标回查原始 chunk
    for idx, s in indexed:
        # 分数 <=0 意味着无任何查询词命中（纯噪声），过滤掉
        if s <= 0:
            # 直接跳过：0 分 chunk 塞进 prompt 只会稀释有效信息
            continue
        # 按下标取回原 chunk
        c = _bm25_chunks[idx]
        # 展开原字段并附 BM25 分数（score 与向量路的 score 同名，下游统一消费）
        out_chunks.append({
            # **c：保留 chunk 原有的 chunk_id/content/doc_id/file_path 等字段
            **c,
            # score：本篇的 BM25 得分，转 float 避免 numpy 类型进入 JSON 序列化
            "score": float(s),
        # 单条命中 chunk 组装结束
        })

    # 召回统计日志：命中数 + 最高分（top_score 接近 0 = 关键词全没命中）
    log.info("bm25_recall", n=len(out_chunks), top_score=out_chunks[0]["score"] if out_chunks else 0)
    # 标准返回结构（与 lightrag_recall 一致，4 路可统一合并）
    return {
        # BM25 不抽实体，实体位保持空列表
        "entities": [],
        # BM25 不产关系，关系位保持空列表
        "relations": [],
        # 关键词命中的 chunk 列表（已按分数降序并过滤 0 分）
        "chunks": out_chunks,
        # 来源标记：融合阶段据此区分"向量命中"与"关键词命中"
        "source": "bm25",
    # 标准返回结构结束
    }
