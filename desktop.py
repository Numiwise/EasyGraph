#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
desktop.py —— v3.0 P13 PC 桌面版启动器（不依赖 Docker / 不依赖 Python）
==================================================================
行业实践（参考 Stirling PDF / Open WebUI / AnythingLLM）：
    - **打包后的 .exe** 双击即用（PyInstaller 把 Python 解释器 + 依赖塞进单文件）
    - **内嵌 pywebview**（基于系统 WebView2 / WebKit / GTK）打开本地服务
    - **不依赖 Docker**、**不要求用户装 Python**
    - 用户退出 WebView 窗口 → 后端进程自动退出
    - 数据存在用户目录（`~/.lightrag-deploy/`）便于升级 / 备份

技术选型：
    - 后端：保持 FastAPI / uvicorn（已有 api-bridge 逻辑，仅去掉 docker）
    - 前端：vite build 产物直接打进 exe 的 _MEIPASS 目录
    - 内嵌浏览器：pywebview（Windows=Edge WebView2 / macOS=WKWebView / Linux=GTK WebKit）
    - 打包：PyInstaller --onefile（单文件 exe）或 --onedir（更快启动，行业主流选择 onedir）

行业对比：
    - Stirling PDF：Tauri 2.0 + Java JRE（~150MB 安装包，Rust 重写后端）→ 工作量大
    - AnythingLLM：Electron（~200MB 安装包，Node.js）→ 重
    - 我们的方案：pywebview + PyInstaller（~80MB，Python 自带）→ 轻量 + 0 重写

启动流程：
    1) 启动 uvicorn（127.0.0.1:9630，仅本机）+ 静态文件服务（127.0.0.1:5006）
    2) 等端口就绪
    3) 打开 pywebview 窗口指向 http://127.0.0.1:5006/
    4) 用户关闭窗口 → 优雅退出后端进程

注意：
    - 打包后的 exe 中本文件是入口；`--add-data` 把 frontend/dist + backend 都加进去
    - 调试模式（python desktop.py）仍走 dev server（vite dev）— 不在此实现
"""
from __future__ import annotations

import argparse
import os
import socket
import sys
import threading
import time
import webbrowser
from pathlib import Path

# ============================================================
# 路径处理（兼容开发模式 + PyInstaller --onefile 模式）
# ============================================================
# PyInstaller --onefile 模式下：
#   - sys._MEIPASS 是解压的临时目录（包含所有 --add-data 文件）
#   - sys.executable 是 .exe 真实路径
# 开发模式下：
#   - 直接用 __file__ 计算项目根
def _is_frozen() -> bool:
    return getattr(sys, "frozen", False)


def _bundle_dir() -> Path:
    """前端静态文件目录（pywebview 直接从这个目录 serve 5006）。"""
    if _is_frozen():
        # PyInstaller 解压到 _MEIPASS
        return Path(sys._MEIPASS) / "frontend" / "dist"
    return Path(__file__).resolve().parents[1] / "frontend" / "dist"


def _backend_dir() -> Path:
    """后端代码根（含 backend/ 目录）。"""
    if _is_frozen():
        return Path(sys._MEIPASS)
    return Path(__file__).resolve().parents[1]


def _user_data_dir() -> Path:
    """用户数据目录（数据库 / 设置 / 专题）— 不进 exe 包内，跨版本保留。"""
    p = Path.home() / ".lightrag-deploy"
    p.mkdir(parents=True, exist_ok=True)
    return p


# ============================================================
# 端口选择（避免冲突）
# ============================================================
def _pick_free_port(prefer: int) -> int:
    """尽量返回 prefer；若被占用则让 OS 分配。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        s.bind(("127.0.0.1", prefer))
    except OSError:
        s.close()
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.bind(("127.0.0.1", 0))  # OS 选
        prefer = s.getsockname()[1]
    s.close()
    return prefer


API_PORT = _pick_free_port(9630)
WEB_PORT = _pick_free_port(5006)
API_BASE = f"http://127.0.0.1:{API_PORT}"
WEB_BASE = f"http://127.0.0.1:{WEB_PORT}"

# 把数据目录、端口透传给后端（通过 os.environ）
os.environ["LIGHT_RAG_DATA_DIR"] = str(_user_data_dir())
os.environ["BRIDGE_TOKEN"] = os.environ.get("BRIDGE_TOKEN", "desktop-bridge-token-" + hex(int(time.time()))[2:14])
os.environ["NEO4J_URI"] = os.environ.get("NEO4J_URI", "bolt://127.0.0.1:7687")   # 用户自己跑 Neo4j
os.environ["QDRANT_URL"] = os.environ.get("QDRANT_URL", "http://127.0.0.1:6333")


# ============================================================
# 后端启动（FastAPI / uvicorn 在子线程跑）
# ============================================================
def start_backend():
    """启动 api-bridge（FastAPI）+ 静态文件服务（uvicorn 同一进程）。"""
    import uvicorn
    sys.path.insert(0, str(_backend_dir()))

    from backend.main import app

    # 静态文件：把 /workspace 映射到 frontend/dist
    from fastapi.staticfiles import StaticFiles

    bundle = _bundle_dir()
    if bundle.exists():
        app.mount("/", StaticFiles(directory=str(bundle), html=True), name="web")
    else:
        print(f"[WARN] frontend/dist 不存在: {bundle}（运行 vite build 生成）")

    config = uvicorn.Config(
        app,
        host="127.0.0.1",
        port=API_PORT,
        log_level="info",
        log_config=None,
    )
    server = uvicorn.Server(config)
    server.run()


def wait_for_port(host: str, port: int, timeout: float = 15.0) -> bool:
    """轮询端口直到服务就绪。"""
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with socket.create_connection((host, port), timeout=0.5):
                return True
        except OSError:
            time.sleep(0.3)
    return False


# ============================================================
# 主入口
# ============================================================
def main():
    global API_PORT, WEB_PORT, API_BASE, WEB_BASE
    parser = argparse.ArgumentParser(description="LightRAG 教学知识图谱 PC 桌面版")
    parser.add_argument("--no-gui", action="store_true",
                        help="不打开 WebView 窗口（命令行模式）")
    parser.add_argument("--port-api", type=int, default=API_PORT,
                        help=f"API 网关端口（默认 {API_PORT}）")
    parser.add_argument("--data-dir", type=str, default=None,
                        help="用户数据目录（默认 ~/.lightrag-deploy）")
    args = parser.parse_args()

    # 覆盖全局端口
    API_PORT = args.port_api
    WEB_PORT = API_PORT + 100  # web 用 api+100 端口
    WEB_BASE = f"http://127.0.0.1:{WEB_PORT}"
    os.environ["LIGHT_RAG_API_PORT"] = str(API_PORT)
    os.environ["LIGHT_RAG_WEB_PORT"] = str(WEB_PORT)
    if args.data_dir:
        d = Path(args.data_dir).expanduser()
        d.mkdir(parents=True, exist_ok=True)
        os.environ["LIGHT_RAG_DATA_DIR"] = str(d)

    print("=" * 60)
    print(" LightRAG 教学知识图谱 · PC 桌面版（Stirling-PDF 模式）")
    print("=" * 60)
    print(f"  数据目录:   {os.environ['LIGHT_RAG_DATA_DIR']}")
    print(f"  API 网关:    {API_BASE}")
    print(f"  Web 入口:    {WEB_BASE}")
    print()

    # 后端线程
    t = threading.Thread(target=start_backend, daemon=True, name="api-backend")
    t.start()
    print(f"  ⏳ 等待后端启动...")
    if not wait_for_port("127.0.0.1", API_PORT, timeout=20):
        print("  [ERROR] 后端启动超时（20s），请检查日志")
        return 1
    print(f"  ✓ 后端已就绪")

    # 打开 WebView
    if args.no_gui:
        print(f"  📌 命令行模式：浏览器请手动访问 {WEB_BASE}")
        print("     Ctrl+C 退出")
        try:
            while t.is_alive():
                time.sleep(1)
        except KeyboardInterrupt:
            print("\n  ⏹ 用户中断，退出...")
        return 0

    try:
        import webview
    except ImportError:
        print("  [ERROR] 未安装 pywebview（pip install pywebview）")
        # 退化：开浏览器
        webbrowser.open(WEB_BASE)
        try:
            while t.is_alive():
                time.sleep(1)
        except KeyboardInterrupt:
            pass
        return 0

    print(f"  🪟 打开 WebView 窗口...")
    webview.create_window(
        title="LightRAG 教学知识图谱",
        url=WEB_BASE,
        width=1400,
        height=900,
        resizable=True,
        confirm_close=True,   # 用户关窗时提示"确定关闭？"
    )
    webview.start()

    # webview.start() 是阻塞的，调用返回 = 用户关闭了窗口
    print("\n  👋 用户关闭 WebView，进程即将结束...")
    return 0


if __name__ == "__main__":
    sys.exit(main())