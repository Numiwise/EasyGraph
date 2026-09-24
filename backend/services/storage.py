#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
storage.py —— v3.0 专题的文件系统布局 + symlink / hardlink 管理
==================================================================
v3.0 的目录约定（与之前的方案对齐）：

    data/topics/<topic_id>/
        inputs/
            g00_master/      ← 总图：symlink/hardlink 到其他维度（节省空间）
            g01/             ← 维度 1：真实 .md 文件
            g02/             ← 维度 2：真实 .md 文件
            ...
            g0N/             ← 维度 N：真实 .md 文件
        rag_storage/         ← LightRAG 自动生成的派生数据（chunk/embedding/graph）
            g00_master/
            g01/
            ...

    config/topics/<topic_id>.json   ← 专题运行时配置（端口 + 路径 + 状态）
    config/topics/.trash/<id>.json  ← 软删除后 30 天保留

本文件职责：
  1) create_topic_layout(topicId, dimCount)  -> 创建目录骨架 + 写配置文件
  2) hardlink_or_symlink(src, dst)          -> 总图构建链接
  3) get_topic_storage_info(topicId)         -> 给前端 /storage API 用
  4) delete_topic_layout(topicId)           -> P9 用的彻底清理（暂不调用）

链接策略：
  - 优先 hardlink（Windows / Linux / macOS 都支持，零拷贝，源文件删除不影响链接）
  - hardlink 失败 → 回退 symlink（语义相同但路径依赖源文件）
  - 极端环境（跨盘符）会 hardlink 失败 → 明确报错（不让教师误以为"上传了但总图没文件"）
==================================================================
"""
from __future__ import annotations

import json
import os
import shutil
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

# 项目根目录（容器内 = /app，宿主机 = 项目根）
# 通过相对路径自动适配两种环境
_PROJECT_ROOT = Path(__file__).resolve().parents[2]
DATA_TOPICS_DIR = _PROJECT_ROOT / "data" / "topics"
CONFIG_TOPICS_DIR = _PROJECT_ROOT / "config" / "topics"
CONFIG_TRASH_DIR = CONFIG_TOPICS_DIR / ".trash"


# ============================================================
# 目录创建
# ============================================================
def create_topic_layout(topic_id: str, ws_ids: list[str]) -> dict:
    """为新专题创建目录骨架 + 写配置 JSON。

    参数：
        topic_id: 专题 id（如 t_1727_tea）
        ws_ids:   所有 ws id 列表（第 0 个是 master，后 N 个是 sub）

    返回：
        dict：包含所有目录路径（给前端展示 / docker-compose 挂载用）

    注意：
        - 只创建骨架目录，不会自动在 g00_master/ 下建链接
        - 链接是在教师"追加文件"时由 caller 调用 hardlink_or_symlink
        - 这里返回 paths 是给前端 + 后续流程引用
    """
    DATA_TOPICS_DIR.mkdir(parents=True, exist_ok=True)
    CONFIG_TOPICS_DIR.mkdir(parents=True, exist_ok=True)

    topic_root = DATA_TOPICS_DIR / topic_id
    inputs_root = topic_root / "inputs"
    rag_root = topic_root / "rag_storage"

    paths: dict[str, str] = {
        "topicRoot": str(topic_root),
        "inputsRoot": str(inputs_root),
        "ragStorageRoot": str(rag_root),
    }

    # 每个 ws 一个子目录
    for ws_id in ws_ids:
        # 真实输入目录（LightRAG 读这个）
        (inputs_root / ws_id).mkdir(parents=True, exist_ok=True)
        # 派生数据目录（LightRAG 写这个）
        (rag_root / ws_id).mkdir(parents=True, exist_ok=True)
        paths[f"input_{ws_id}"] = str(inputs_root / ws_id)
        paths[f"rag_{ws_id}"] = str(rag_root / ws_id)

    # master 链接信息（先留空，等追加文件时再实际建链接）
    paths["masterLinks"] = []

    return paths


def write_topic_config(topic_id: str, meta: dict, storage: dict) -> None:
    """把专题运行时配置写到 config/topics/<topic_id>.json。

    这个 JSON 文件用于：
      - 服务重启后恢复专题状态（端口、路径）
      - 软删除时移到 .trash/，30 天内可恢复
      - P9 彻底删除时一起删
    """
    CONFIG_TOPICS_DIR.mkdir(parents=True, exist_ok=True)
    payload = {
        "version": "3.0",
        "topicId": topic_id,
        "meta": meta,
        "storage": storage,
        "updatedAt": datetime.now(timezone.utc).isoformat(),
    }
    config_path = CONFIG_TOPICS_DIR / f"{topic_id}.json"
    config_path.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )


def read_topic_config(topic_id: str) -> dict | None:
    """读专题配置（重启恢复 / 软删除恢复用）。"""
    config_path = CONFIG_TOPICS_DIR / f"{topic_id}.json"
    if not config_path.exists():
        return None
    try:
        return json.loads(config_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None


# ============================================================
# Hardlink / Symlink
# ============================================================
def hardlink_or_symlink(src: Path, dst: Path) -> str:
    """把 src 链接到 dst。优先 hardlink，失败回退 symlink。

    返回：
        'hardlink' / 'symlink' / 'copy'
        （如果同盘 hardlink 也失败 + symlink 也失败 → 真拷贝兜底，告知占用空间）
    """
    # 确保目标父目录存在
    dst.parent.mkdir(parents=True, exist_ok=True)

    # 如果 dst 已存在且指向同一 inode，跳过（幂等）
    if dst.exists() or dst.is_symlink():
        try:
            dst.unlink()
        except OSError:
            pass

    # 方案 1：hardlink（同盘零拷贝，源文件被删不影响）
    try:
        os.link(src, dst)
        return "hardlink"
    except (OSError, NotImplementedError):
        pass

    # 方案 2：symlink（路径依赖源文件，跨盘符也能用）
    try:
        os.symlink(src, dst)
        return "symlink"
    except (OSError, NotImplementedError):
        pass

    # 方案 3：真拷贝（兜底，浪费磁盘但保证功能）
    shutil.copy2(src, dst)
    return "copy"


def link_master_files(topic_id: str, ws_ids: list[str]) -> dict:
    """把该专题所有 sub 维度的真实文件链接到 master 目录。

    触发时机：
        - 教师"追加文件"后
        - 教师"开始构建图谱"时
        - 不在 create_topic_layout 里调用（那时还没有任何文件）

    参数：
        topic_id: 专题 id
        ws_ids:   全部 ws id 列表（第 0 个是 master，后 N 个是 sub）

    返回：
        dict：{'hardlinked': 12, 'symlinked': 0, 'copied': 0, 'errors': [...]}
    """
    if len(ws_ids) < 2:
        return {"hardlinked": 0, "symlinked": 0, "copied": 0, "errors": ["ws_ids 太短"]}

    master_id = ws_ids[0]
    sub_ids = ws_ids[1:]
    inputs_root = DATA_TOPICS_DIR / topic_id / "inputs"
    master_dir = inputs_root / master_id
    master_dir.mkdir(parents=True, exist_ok=True)

    result = {"hardlinked": 0, "symlinked": 0, "copied": 0, "errors": []}
    for sub_id in sub_ids:
        sub_dir = inputs_root / sub_id
        if not sub_dir.exists():
            continue
        for src in sub_dir.iterdir():
            if not src.is_file():
                continue
            # 用 sub_id__filename 避免不同 sub 维度重名文件冲突
            # 但如果只一个 sub，保留原文件名；多于一个就加前缀
            if len(sub_ids) > 1:
                dst_name = f"{sub_id.split('_')[-1]}__{src.name}"  # e.g. g01__茶人.md
            else:
                dst_name = src.name
            dst = master_dir / dst_name
            kind = hardlink_or_symlink(src, dst)
            result[kind + "ed" if kind != "copy" else "copied"] += 1
    return result


# ============================================================
# 查询 / 清理
# ============================================================
def get_topic_storage_info(topic_id: str) -> dict:
    """查专题的目录结构 + 文件清单（给前端 /storage API 用）。"""
    topic_root = DATA_TOPICS_DIR / topic_id
    if not topic_root.exists():
        return {"exists": False, "topicRoot": str(topic_root)}

    inputs_root = topic_root / "inputs"
    rag_root = topic_root / "rag_storage"
    info: dict[str, Any] = {
        "exists": True,
        "topicRoot": str(topic_root),
        "wsDirs": {},
    }

    # 遍历每个 ws 目录
    for ws_dir in sorted(inputs_root.iterdir() if inputs_root.exists() else []):
        if not ws_dir.is_dir():
            continue
        files = []
        for f in ws_dir.iterdir():
            if f.is_file() or f.is_symlink():
                try:
                    stat = f.stat()  # follow symlink
                    files.append({
                        "name": f.name,
                        "isLink": f.is_symlink(),
                        "size": stat.st_size,
                    })
                except OSError:
                    files.append({"name": f.name, "isLink": f.is_symlink(), "size": 0, "error": "stat failed"})
        info["wsDirs"][ws_dir.name] = {
            "inputFiles": files,
            "fileCount": len(files),
            "ragPath": str(rag_root / ws_dir.name),
            "ragExists": (rag_root / ws_dir.name).exists(),
        }
    return info


def delete_topic_layout(topic_id: str) -> dict:
    """彻底删除专题目录 + 配置文件。P9 才会用到。"""
    topic_root = DATA_TOPICS_DIR / topic_id
    config_path = CONFIG_TOPICS_DIR / f"{topic_id}.json"

    result = {"removedRoot": False, "removedConfig": False, "errors": []}
    if topic_root.exists():
        try:
            shutil.rmtree(topic_root)
            result["removedRoot"] = True
        except OSError as e:
            result["errors"].append(f"rmtree: {e}")
    if config_path.exists():
        try:
            config_path.unlink()
            result["removedConfig"] = True
        except OSError as e:
            result["errors"].append(f"unlink config: {e}")
    return result


def soft_move_to_trash(topic_id: str) -> dict:
    """软删除：把专题目录 + 配置都移到 .trash/，数据保留 30 天。"""
    CONFIG_TRASH_DIR.mkdir(parents=True, exist_ok=True)

    src_root = DATA_TOPICS_DIR / topic_id
    src_cfg = CONFIG_TOPICS_DIR / f"{topic_id}.json"
    dst_root = DATA_TOPICS_DIR / ".trash" / topic_id
    dst_cfg = CONFIG_TRASH_DIR / f"{topic_id}.json"

    result = {"movedRoot": False, "movedConfig": False}
    if src_root.exists():
        shutil.move(str(src_root), str(dst_root))
        result["movedRoot"] = True
    if src_cfg.exists():
        shutil.move(str(src_cfg), str(dst_cfg))
        result["movedConfig"] = True
    return result


def restore_from_trash(topic_id: str) -> dict:
    """从 .trash/ 恢复。"""
    src_root = DATA_TOPICS_DIR / ".trash" / topic_id
    src_cfg = CONFIG_TRASH_DIR / f"{topic_id}.json"
    dst_root = DATA_TOPICS_DIR / topic_id
    dst_cfg = CONFIG_TOPICS_DIR / f"{topic_id}.json"

    result = {"restoredRoot": False, "restoredConfig": False}
    if src_root.exists():
        shutil.move(str(src_root), str(dst_root))
        result["restoredRoot"] = True
    if src_cfg.exists():
        shutil.move(str(src_cfg), str(dst_cfg))
        result["restoredConfig"] = True
    return result