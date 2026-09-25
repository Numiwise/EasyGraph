#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
PC-START 启动脚本（v3.0 P12 PC 单机版入口）
==========================================
职责（行业实践参考 Ollama / Pinokio / Open WebUI 的桌面版）：
    1) 检测 Docker Desktop 是否运行（没运行则提示用户启动）
    2) 检测端口 5006 是否被占用（被占用 → 提示已在运行）
    3) docker compose up -d（启动整套 LightRAG）
    4) 等待 webviz 健康（约 30s）
    5) 打开浏览器到 http://localhost:5006/
    6) 提示关闭方式：执行 PC-STOP 或 Ctrl+C

用法：
    python scripts/pc/start.py                # Windows / Linux / macOS 都可
    python scripts/pc/start.py --no-browser   # 不自动打开浏览器
"""
from __future__ import annotations

import argparse
import os
import platform
import socket
import subprocess
import sys
import time
import webbrowser
from pathlib import Path


SCRIPT_DIR = Path(__file__).resolve().parent
PROJECT_ROOT = SCRIPT_DIR.parent.parent  # scripts/pc/ → lightrag-deploy/
COMPOSE_FILE = PROJECT_ROOT / "docker-compose.yml"

WEBVIZ_PORT = 5006
WEBVIZ_HOST = "http://localhost:5006"
HEALTH_CHECK_TIMEOUT = 90  # 等待最久 90 秒


def info(msg):
    print(f"[PC-START] {msg}")


def warn(msg):
    print(f"[PC-START][WARN] {msg}", file=sys.stderr)


def err(msg):
    print(f"[PC-START][ERROR] {msg}", file=sys.stderr)


def is_port_open(host: str, port: int, timeout: float = 0.5) -> bool:
    """检测 TCP 端口是否已开。"""
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def is_docker_running() -> bool:
    """检测 Docker daemon 是否在响应。"""
    try:
        r = subprocess.run(
            ["docker", "info", "--format", "{{.ServerVersion}}"],
            capture_output=True, text=True, timeout=5,
        )
        return r.returncode == 0
    except (subprocess.TimeoutExpired, FileNotFoundError, OSError):
        return False


def get_docker_hints() -> str:
    """根据操作系统给出"启动 Docker Desktop"的提示。"""
    s = platform.system()
    if s == "Windows":
        return ("Windows 上请：开始菜单 → 搜索 Docker Desktop → 右键以管理员身份运行。"
                "等托盘图标变绿（引擎就绪）后再重新执行 PC-START。")
    if s == "Darwin":
        return "macOS 上请：Applications → Docker → 双击启动。等顶栏图标停止动画后重试。"
    return "Linux 上请：sudo systemctl start docker（或 sudo service docker start）"


def run_docker_compose_up() -> int:
    """docker compose up -d（Windows / Linux 通用）。"""
    cmd = ["docker", "compose", "-f", str(COMPOSE_FILE), "up", "-d"]
    info(f"执行: {' '.join(cmd)}")
    return subprocess.call(cmd, cwd=str(PROJECT_ROOT))


def wait_for_webviz(timeout: int = HEALTH_CHECK_TIMEOUT) -> bool:
    """轮询 /health/ 等待 webviz 就绪。"""
    info(f"等待 webviz 就绪（http://127.0.0.1:{WEBVIZ_PORT}，最长 {timeout}s）...")
    deadline = time.time() + timeout
    while time.time() < deadline:
        if is_port_open("127.0.0.1", WEBVIZ_PORT, timeout=0.5):
            info("webviz 已接受连接！")
            return True
        # 简单进度
        elapsed = int(deadline - time.time())
        print(f"\r  还在等待... 剩 {elapsed}s", end="", flush=True)
        time.sleep(2)
    print()  # 换行
    return False


def show_summary():
    """启动完成后给个总结面板。"""
    print()
    print("=" * 60)
    print(" 🎉 LightRAG 教学知识图谱已就绪！")
    print("=" * 60)
    print(f"  Web 入口:    {WEBVIZ_HOST}")
    print(f"  API 网关:    http://localhost:9630")
    print(f"  Neo4j 浏览器: http://localhost:7474 (用户名 neo4j)")
    print(f"  Qdrant:      http://localhost:6333/dashboard")
    print(f"  pgAdmin:     http://localhost:5050")
    print()
    print("  📌 关闭服务：双击 PC-STOP.bat（或 Ctrl+C）")
    print("  📖 用户指南：https://github.com/.../docs/06-teacher-guide.md")
    print("=" * 60)


def main():
    parser = argparse.ArgumentParser(description="LightRAG PC 单机版启动脚本")
    parser.add_argument("--no-browser", action="store_true", help="不自动打开浏览器")
    parser.add_argument("--skip-port-check", action="store_true",
                        help="跳过端口检测（解决冲突场景）")
    args = parser.parse_args()

    print("=" * 60)
    print(" LightRAG 教学知识图谱 · PC 单机版")
    print("=" * 60)
    info(f"项目根: {PROJECT_ROOT}")
    info(f"操作系统: {platform.system()} {platform.release()}")

    # 1) docker compose.yml 是否存在？
    if not COMPOSE_FILE.exists():
        err(f"找不到 {COMPOSE_FILE}")
        err("请在 lightrag-deploy/ 目录下运行此脚本")
        sys.exit(1)

    # 2) 端口已被占用？提示已在运行
    if not args.skip_port_check and is_port_open("127.0.0.1", WEBVIZ_PORT):
        warn(f"端口 {WEBVIZ_PORT} 已被占用 —— 服务似乎已在运行")
        warn(f"直接打开 {WEBVIZ_HOST} 试试。如果不行：先执行 PC-STOP.bat 再重试")
        if not args.no_browser:
            webbrowser.open(WEBVIZ_HOST)
        sys.exit(0)

    # 3) Docker Desktop 是否在跑？
    info("检查 Docker Desktop...")
    if not is_docker_running():
        err("Docker Desktop 未运行")
        err(get_docker_hints())
        sys.exit(2)

    # 4) docker compose up -d
    rc = run_docker_compose_up()
    if rc != 0:
        err(f"docker compose up 失败（rc={rc}）")
        err("请检查 docker-compose.yml 是否有语法错误，或容器是否被占用")
        sys.exit(rc)

    # 5) 等待 webviz
    if not wait_for_webviz():
        err("webviz 启动超时（90s）")
        err("请运行 docker compose logs -f webviz 查看原因")
        sys.exit(3)

    # 6) 总结 + 自动开浏览器
    show_summary()
    if not args.no_browser:
        info("正在打开浏览器...")
        try:
            webbrowser.open(WEBVIZ_HOST)
        except Exception as e:
            warn(f"打开浏览器失败（请手动访问 {WEBVIZ_HOST}）：{e}")

    info("完成 ✅")
    info("PC-START 会话保持打开——按 Ctrl+C 退出此脚本（容器继续在后台运行）")
    info("要关闭容器请执行 PC-STOP.bat")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        warn("用户中断（容器仍在后台运行，要停用请 PC-STOP）")
        sys.exit(130)