# 模块定位：BM25 关键词召回（llm-service 侧），带持久化倒排索引
"""BM25 关键词检索：bm25s（稀疏倒排索引 + 持久化） + jieba 中文分词。

为什么用 bm25s 而不是 rank_bm25：
  - rank_bm25 每次查询都要遍历整个语料算分（O(N)），也没有"倒排索引"概念；
  - bm25s 会预先构建稀疏倒排矩阵（eager sparse scoring），查询只扫命中的词，
    并支持把索引 + 语料 + 词表保存到磁盘，进程重启后直接加载，不用重建。

索引生命周期：
  1. 首次查询 / 调重建接口时：从 Java `/api/chunks/corpus` 拉块语料 → 分词 → 建索引 → 落盘；
  2. 之后查询直接读内存索引；进程重启从磁盘加载；
  3. 抽取完成 / 手动重建时：重新拉语料并覆盖索引（带并发保护，避免重复重建）。

主题隔离：
  索引是全局的（整个 LightRAG workspace），查询时按主题白名单 md5 过滤命中块，
  这样一次建索引可服务所有主题，不用为每个主题各建一份。
"""
from __future__ import annotations

# asyncio：重建锁（避免同时触发多次重建）
import asyncio
# json：保存块元数据（bm25s 的语料只保存文本也可，这里额外存一份完整元数据兜底）
import json
# logging：重建/加载/失败日志
import logging
# os：目录创建与替换
import os
# re：纯标点过滤
import re
# shutil：原子替换索引目录
import shutil
# time：状态里的时间戳
import time
# Any：chunk 结构是宽松 dict
from typing import Any

# httpx：拉 Java 的块级语料
import httpx
# jieba：中文分词（BM25 的前提）
import jieba
# bm25s：稀疏 BM25 倒排索引（成熟库，支持 save/load）
import bm25s

# 配置：Java 后端地址、索引目录
from app.settings import get_settings

# 模块级 logger
log = logging.getLogger(__name__)

# 单次最多拉多少块：与 Java 端上限保持一致
CORPUS_LIMIT = 20000
# 召回候选数：先多取一些，交给 cross-encoder 重排后再截断
BM25_TOP_N = 40
# 取回候选时多取几倍，便于按主题过滤后仍有足够候选
RETRIEVE_FACTOR = 5
# 候选池上限：白名单很窄时需要多取一些，但不能让单次检索把整个语料都算一遍
MAX_CANDIDATE_POOL = 1000

# 中文停用词（少量，只去掉高频无意义词）
_STOPWORDS = [
    "的", "了", "是", "在", "和", "与", "及", "或", "就", "都", "而", "也",
    "这", "那", "有", "被", "把", "对", "为", "于", "中", "上", "下", "一个",
    "什么", "哪些", "怎么", "如何", "为什么", "请", "可以", "需要",
    "the", "a", "an", "of", "to", "and", "or", "is", "are", "was", "were",
    "in", "on", "for", "with", "what", "which", "how", "why",
]

# 纯标点/空白 token 判定
_PUNCT_RE = re.compile(r"^[\W_]+$", re.UNICODE)

# 重建锁：同一时刻只允许一个重建任务
_REBUILD_LOCK = asyncio.Lock()
# 重建期间又收到请求：标记一下，结束后再补一次，保证最终一致
_PENDING_REBUILD = False

# 内存态：加载好的检索器 + 块元数据
_STATE: dict[str, Any] = {
    "retriever": None,
    "docs": [],
    "loaded_at": 0.0,
}


def _splitter(text: str) -> list[str]:
    """jieba 分词：bm25s 的自定义 splitter，用于中英文混合文本。"""
    src = str(text or "").lower()
    tokens: list[str] = []
    for w in jieba.lcut_for_search(src):
        t = w.strip()
        if not t or _PUNCT_RE.match(t) or t in _STOPWORDS:
            continue
        tokens.append(t)
    return tokens


def _index_dir() -> str:
    """索引目录：放在持久化卷里（compose 的 easygraph_llm_storage → /var/lightrag）。"""
    path = get_settings().bm25_index_dir
    os.makedirs(path, exist_ok=True)
    return path


async def _fetch_corpus(md5s: list[str] | None = None) -> list[dict[str, Any]]:
    """从 Java 拉块语料；失败返回空列表，调用方决定降级方式。"""
    base = get_settings().llm_service_java_backend_url.rstrip("/")
    url = f"{base}/chunks/corpus"
    params: dict[str, Any] = {"limit": CORPUS_LIMIT}
    clean = [str(x).strip() for x in (md5s or []) if str(x).strip()]
    if clean:
        params["md5s"] = ",".join(clean)
    try:
        async with httpx.AsyncClient(timeout=120.0) as client:
            r = await client.get(url, params=params)
            r.raise_for_status()
            data = r.json()
    except Exception as e:
        log.warning("bm25_corpus_fetch_failed error=%s", e)
        return []
    out: list[dict[str, Any]] = []
    for c in data.get("chunks") or []:
        cid = str(c.get("chunkId") or "").strip()
        content = str(c.get("content") or "")
        if not cid or not content:
            continue
        out.append({"chunkId": cid, "content": content, "filePath": str(c.get("filePath") or "")})
    return out


def _load_from_disk() -> bool:
    """从磁盘加载索引；成功返回 True。"""
    path = _index_dir()
    # bm25s 保存时至少会有这些文件；缺一个就视为没有可用索引
    if not os.path.exists(os.path.join(path, "params.index.json")):
        return False
    try:
        # 加载倒排索引（corpus=False：块元数据我们自己用 JSON 存，避免重复）
        retriever = bm25s.BM25.load(path, load_corpus=False)
        # 块元数据
        docs_path = os.path.join(path, "docs.json")
        docs: list[dict[str, Any]] = []
        if os.path.exists(docs_path):
            with open(docs_path, "r", encoding="utf-8") as f:
                docs = json.load(f)
        if not docs:
            return False
        _STATE.update({"retriever": retriever, "docs": docs, "loaded_at": time.time()})
        log.info("bm25_index_loaded docs=%d", len(docs))
        return True
    except Exception as e:
        log.warning("bm25_index_load_failed error=%s", e)
        return False


async def rebuild_index(md5s: list[str] | None = None) -> dict[str, Any]:
    """重建并持久化 BM25 索引（全量）。返回索引统计。"""
    global _PENDING_REBUILD
    # 已有重建在跑：标记 pending 后直接返回，避免多篇文档同时抽取时重复建索引
    if _REBUILD_LOCK.locked():
        _PENDING_REBUILD = True
        return {"ok": True, "accepted": True, "message": "重建进行中，已排入下一次"}
    async with _REBUILD_LOCK:
        docs = await _fetch_corpus(md5s)
        if not docs:
            return {"ok": False, "docs": 0, "error": "没有可用语料"}
        # 只索引有正文的块；分词结果为空时用占位 token，保持 docs 与索引行号一致
        texts = [d["content"] for d in docs]
        corpus_tokens = [_splitter(t) or ["_"] for t in texts]
        retriever = bm25s.BM25()
        retriever.index(corpus_tokens)
        # 先写临时目录，再整体替换，避免进程崩溃留下半个索引
        path = _index_dir()
        tmp = path + ".tmp"
        shutil.rmtree(tmp, ignore_errors=True)
        os.makedirs(tmp, exist_ok=True)
        # 索引词表是字符串 key，bm25s 可以直接序列化
        retriever.save(tmp)
        with open(os.path.join(tmp, "docs.json"), "w", encoding="utf-8") as f:
            json.dump(docs, f, ensure_ascii=False)
        # 替换旧目录：先删旧、再改名（同盘 rename 很快）
        shutil.rmtree(path, ignore_errors=True)
        os.replace(tmp, path)
        # 更新内存态
        _STATE.update({"retriever": retriever, "docs": docs, "loaded_at": time.time()})
        log.info("bm25_index_built docs=%d path=%s", len(docs), path)
        result = {"ok": True, "docs": len(docs), "path": path, "builtAt": int(time.time())}
    # 重建期间又来了新请求：补一次，保证最新数据进索引
    if _PENDING_REBUILD:
        _PENDING_REBUILD = False
        await rebuild_index()
    return result


def _ensure_loaded() -> bool:
    """确保内存里有索引；没有就尝试从磁盘加载。"""
    if _STATE["retriever"] is not None and _STATE["docs"]:
        return True
    return _load_from_disk()


def _md5_of_chunk(chunk_id: str) -> str:
    """从 doc-<md5>-chunk-NNN 里取文档 md5（与 Java/Python 过滤规则一致）。"""
    cid = str(chunk_id or "")
    p = cid.find("-chunk-")
    return cid[4:p] if cid.startswith("doc-") and p > 4 else ""


async def bm25_retrieve(question: str, md5s: list[str], top_n: int = BM25_TOP_N) -> list[dict[str, Any]]:
    """按问题做 BM25 关键词召回，返回与 LightRAG chunk 同形的候选列表。

    主题/子主题隔离：调用方传入的 md5s 已经是收窄后的白名单
    （主题级 = 该主题全部文档；选了子主题时 = 「主题 ∩ 子主题」的文档集合），
    这里按白名单过滤命中块。索引仍是全局一份，不用为每个主题/子主题各建一份。
    """
    # 没构建过索引（新部署 / 卷被清空）：先同步建一次，保证首个 BM25 请求可用
    if not _ensure_loaded():
        await rebuild_index()
        if not _ensure_loaded():
            return []
    retriever = _STATE["retriever"]
    docs: list[dict[str, Any]] = _STATE["docs"]
    # 查询分词：与建索引时同一套 jieba 规则，保证 token 对齐
    q_tokens = [_splitter(question)]
    # 主题/子主题白名单：空集合表示不过滤（未选主题）
    allowed = {str(x).strip() for x in (md5s or []) if str(x).strip()}
    # 多取一些候选，给主题过滤留余量。
    # 白名单越窄（选了子主题时）被裁掉的候选越多，所以按白名单规模放大候选池，
    # 但不超过 MAX_CANDIDATE_POOL，避免单次检索把整个语料都算一遍。
    if allowed:
        # 白名单越小，需要越大的候选池才能捞够 top_n 条
        need = max(top_n * RETRIEVE_FACTOR, top_n * len(allowed))
    else:
        # 未选主题：按常规倍数取
        need = top_n * RETRIEVE_FACTOR
    k = min(len(docs), min(need, MAX_CANDIDATE_POOL))
    try:
        results, scores = retriever.retrieve(q_tokens, k=k)
    except Exception as e:
        log.warning("bm25_retrieve_failed error=%s", e)
        return []
    # 兼容两种返回：直接返回文档对象 / 返回文档下标
    row_docs = results[0] if len(results) else []
    row_scores = scores[0] if len(scores) else []
    out: list[dict[str, Any]] = []
    for item, score in zip(row_docs, row_scores):
        # bm25s 可能返回 corpus 里的对象，也可能返回整数下标
        d = item if isinstance(item, dict) else docs[int(item)]
        chunk_id = str(d.get("chunkId") or "")
        if not chunk_id:
            continue
        # 主题/子主题过滤：不在白名单里的文档直接跳过
        # （白名单已按调用方口径收窄，选了子主题时这里自然只剩该子主题的文档）
        if allowed and _md5_of_chunk(chunk_id) not in allowed:
            continue
        out.append({
            # 字段名与 LightRAG chunk 对齐：过滤/合并/重排/引用都按这套字段读
            "chunk_id": chunk_id,
            "content": str(d.get("content") or ""),
            "file_path": str(d.get("filePath") or ""),
            "recall": "bm25",
            "score": float(score),
        })
        if len(out) >= top_n:
            break
    return out


def index_status() -> dict[str, Any]:
    """索引状态：给重建接口/排障用。"""
    # 先尝试加载磁盘索引，这样重启后 status 也能直接反映"已持久化"
    _ensure_loaded()
    docs = _STATE["docs"] or []
    return {
        "loaded": _STATE["retriever"] is not None,
        "docs": len(docs),
        "loadedAt": int(_STATE["loaded_at"] or 0),
        "path": _index_dir(),
    }
