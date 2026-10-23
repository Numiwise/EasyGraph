# 模块定位：BM25 索引管理接口（重建 / 状态查询）
"""BM25 持久化索引的运维接口。

端点：
  POST /llm/bm25/reindex          全量重建索引（抽取完成 / 部署后手动回填）
  GET  /llm/bm25/status           查看索引是否已加载、块数、落盘路径

索引是全库一份，主题隔离在查询时按白名单过滤，因此不需要"按主题重建"。
谁调它：
  - Java 抽取完成后的异步通知
  - 运维/回填：部署后手动调用一次，把存量文档灌进索引
"""
from __future__ import annotations

# APIRouter：注册路由
from fastapi import APIRouter

# BM25 索引重建与状态
from app.retrieval.bm25 import index_status, rebuild_index

# main.py 以 prefix="/llm/bm25" 挂载
router = APIRouter()


@router.post("/reindex")
async def reindex():
    """全量重建 BM25 索引（索引本身就是全库的，主题在查询时过滤）。"""
    return await rebuild_index()


@router.get("/status")
def status():
    """查看索引状态（排障用）。"""
    return index_status()
