# 包定位：检索门面，上层只认这两个召回函数，不关心底层是向量还是倒排索引。
"""多模式召回集合：统一暴露 LightRAG 召回与 BM25 召回两个入口。"""
# 职责：把四路召回收敛成两个函数——lightrag_recall 负责图/向量侧（naive/local/mix
# 由 mode 参数切换），bm25_recall 负责关键词侧，上层并发调用后合并。
# 四路策略：pure_rag=纯向量（mode=naive）、graph_local=1 跳图扩展（mode=local）、
# graph_mix=图+向量混合（mode=mix，推荐默认）、bm25=关键词匹配（对 chunk 文本打分）。
# 每路返回统一结构：entities / relations / chunks（含 text）/ source（标识来自哪一路），
# 结构统一是下游 merge_dedup 能把四份结果按同一套逻辑去重的前提。
# 被谁调用：graphs/chat.py 的 multi_recall_node 并发调用四路召回。
# 出错后果：本文件导入失败（子模块缺失/语法错）会让问答工作流编译失败，启动即暴露。

# LightRAG 召回：按 mode 走向量/图检索，返回实体、关系与原文 chunk
from app.retrieval.lightrag_recall import lightrag_recall
# BM25 召回：对 chunk 文本做关键词匹配，补上向量召回的精确词命中短板
from app.retrieval.bm25_recall import bm25_recall

# 白名单：from app.retrieval import * 只导入这两个召回函数
__all__ = ["lightrag_recall", "bm25_recall"]
