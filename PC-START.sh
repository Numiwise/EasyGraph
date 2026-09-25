#!/usr/bin/env bash
# ============================================================
# LightRAG 教学知识图谱 · PC 单机版 · Linux/macOS 启动脚本
# ============================================================
set -e

cd "$(dirname "$0")"

if ! command -v python3 >/dev/null 2>&1; then
    echo "[ERROR] 未找到 python3，请先安装 Python 3.10+"
    echo "        macOS: brew install python3"
    echo "        Linux: sudo apt install python3   (或 yum/dnf install python3)"
    exit 1
fi

python3 scripts/pc/start.py "$@"