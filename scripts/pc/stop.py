#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
PC-STOP 关闭脚本（v3.0 P12 PC 单机版出口）
==========================================
职责：
    1) 提示"将关闭所有 LightRAG 容器"
    2) docker compose down（保留 Neo4j/Qdrant/Postgres 数据卷）
    3) 显示"完全清理"命令（用户可选）

用法：
    python scripts/pc/stop.py              # 软关（保留数据卷）
    python scripts/pc/stop.py --purge     # 完全清理（含数据卷）
"""
from __future__ import annotations

import argparse
import platform
import subprocess
import sys
from pathlib import Path


SCRIPT_DIR = Path(__file__).resolve().parent
PROJECT_ROOT = SCRIPT_DIR.parent.parent
COMPOSE_FILE = PROJECT_ROOT / "docker-compose.yml"


def info(msg):
    print(f"[PC-STOP] {msg}")


def warn(msg):
    print(f"[PC-STOP][WARN] {msg}", file=sys.stderr)


def run(cmd, **kwargs):
    info(f"执行: {' '.join(cmd)}")
    return subprocess.call(cmd, cwd=str(PROJECT_ROOT), **kwargs)


def main():
    parser = argparse.ArgumentParser(description="LightRAG PC 单机版停止脚本")
    parser.add_argument("--purge", action="store_true",
                        help="完全清理：删除容器 + 数据卷（数据会丢失！）")
    args = parser.parse_args()

    print("=" * 60)
    print(" LightRAG 教学知识图谱 · PC 停止")
    print("=" * 60)

    if not COMPOSE_FILE.exists():
        warn(f"找不到 {COMPOSE_FILE}（已不在项目目录？）")
        sys.exit(1)

    if args.purge:
        info("⚠ 完全清理模式：所有数据（Neo4j / Qdrant / Postgres / 专题）都将删除！")
        try:
            ans = input("  确认删除所有数据？(yes/no): ").strip().lower()
        except (EOFError, KeyboardInterrupt):
            ans = "no"
        if ans != "yes":
            info("已取消")
            sys.exit(0)
        rc = run(["docker", "compose", "-f", str(COMPOSE_FILE),
                  "down", "--volumes", "--remove-orphans"])
    else:
        info("软停止：保留数据卷（下次 PC-START 数据还在）")
        rc = run(["docker", "compose", "-f", str(COMPOSE_FILE),
                  "down", "--remove-orphans"])

    if rc != 0:
        warn(f"docker compose down 退出码 {rc}")
        sys.exit(rc)

    info("✅ 已停止")
    if not args.purge:
        info("数据已保留。再运行 PC-START 可恢复。")
    else:
        info("所有数据已删除。")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        warn("用户中断")
        sys.exit(130)