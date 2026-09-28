#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
build_desktop.py —— PyInstaller 打包 PC 桌面版
==================================================================
用法：
    python scripts/build/build_desktop.py            # 默认 onedir（行业主流：启动快）
    python scripts/build/build_desktop.py --onefile # 单文件 exe（启动慢 5s）
    python scripts/build/build_desktop.py --skip-build # 跳过 vite build（前端已构建好）

产出（dist/lightrag-desktop/）：
    lightrag-desktop.exe     主程序
    _internal/                Python 解释器 + 依赖
    README.txt                用户说明

行业实践（参考 Stirling PDF 打包）：
    - 选用 onedir 模式（启动比 onefile 快 3-5 倍；体积差不多）
    - 用 --add-data 把 frontend/dist 打进 _internal
    - 用 --add-data 把 backend/* 打进 _internal
    - 用 --hidden-import 标记动态 import 的包
    - 排除不必要的库（tkinter / matplotlib）减小体积

体积预估：
    - Python 解释器 ~30 MB
    - fastapi + uvicorn + httpx + cryptography + neo4j ~20 MB
    - pywebview（运行时调用系统 Edge WebView2，自身 <1MB）
    - frontend/dist ~3 MB（vendor-vue + vendor-ep + index）
    - 合计 ~60 MB（onedir）/ ~55 MB（onefile）
"""
from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
from pathlib import Path


SCRIPT_DIR = Path(__file__).resolve().parent
PROJECT_ROOT = SCRIPT_DIR.parent.parent
FRONTEND_DIST = PROJECT_ROOT / "frontend" / "dist"
DESKTOP_ENTRY = PROJECT_ROOT / "desktop.py"


def info(msg):
    print(f"[BUILD] {msg}")


def err(msg):
    print(f"[BUILD][ERROR] {msg}", file=sys.stderr)


def run(cmd, cwd=None, check=True):
    info(f"$ {' '.join(cmd)}")
    return subprocess.run(cmd, cwd=cwd or str(PROJECT_ROOT), check=check)


def build_frontend():
    """先构建前端（vite build）。"""
    if not (PROJECT_ROOT / "frontend" / "package.json").exists():
        err("frontend/package.json 不存在")
        sys.exit(1)
    run(["npm", "run", "build"], cwd=str(PROJECT_ROOT / "frontend"))


def build_pyinstaller(onefile: bool = False):
    """调 PyInstaller。"""
    import PyInstaller.__main__ as pyi_main  # noqa: PLC0415

    args = [
        str(DESKTOP_ENTRY),
        "--name=lightrag-desktop",
        "--noconfirm",
        "--clean",
        # 资源（前端 / 后端）
        f"--add-data={FRONTEND_DIST};frontend/dist",
        f"--add-data={PROJECT_ROOT / 'backend'};backend",
        f"--add-data={PROJECT_ROOT / 'requirements.txt'};.",
        # 隐藏导入（PyInstaller 默认扫描不到的动态模块）
        "--hidden-import=uvicorn.logging",
        "--hidden-import=uvicorn.loops",
        "--hidden-import=uvicorn.loops.auto",
        "--hidden-import=uvicorn.protocols",
        "--hidden-import=uvicorn.protocols.http",
        "--hidden-import=uvicorn.protocols.http.auto",
        "--hidden-import=uvicorn.protocols.websockets",
        "--hidden-import=uvicorn.protocols.websockets.auto",
        "--hidden-import=uvicorn.lifespan",
        "--hidden-import=uvicorn.lifespan.on",
        "--hidden-import=fastapi",
        "--hidden-import=cryptography",
        "--hidden-import=cryptography.fernet",
        "--hidden-import=neo4j",
        "--hidden-import=webview",
        "--hidden-import=clr_loader",
        # 排除（减小体积）
        "--exclude-module=tkinter",
        "--exclude-module=matplotlib",
        "--exclude-module=numpy",
        "--exclude-module=pytest",
        "--exclude-module=setuptools",
        "--exclude-module=pip",
        # 控制台：开发时保留看错误；打包后可去掉
        "--console",
        # 平台特定图标（可选）
    ]
    if onefile:
        args.append("--onefile")
    else:
        args.append("--onedir")

    # 平台图标
    ico = PROJECT_ROOT / "frontend" / "public" / "favicon.ico"
    if ico.exists():
        args.append(f"--icon={ico}")

    info(f"PyInstaller 参数：\n  {' '.join(args[:6])}\n  ...")
    pyi_main.run(args)


def copy_readme():
    """把 PC-README.md 拷到 dist 目录方便用户看。"""
    src = PROJECT_ROOT / "PC-README.md"
    if not src.exists():
        return
    for sub in ("lightrag-desktop", "lightrag-desktop.exe"):
        dst = PROJECT_ROOT / "dist" / sub
        if dst.exists():
            shutil.copy(src, dst.parent / "README.md")


def main():
    parser = argparse.ArgumentParser(description="PC 桌面版打包")
    parser.add_argument("--onefile", action="store_true", help="单文件模式")
    parser.add_argument("--skip-build", action="store_true", help="跳过前端构建")
    args = parser.parse_args()

    info(f"项目根: {PROJECT_ROOT}")
    info(f"PyInstaller: onedir（行业主流）" if not args.onefile else "onefile")

    if not args.skip_build:
        if not FRONTEND_DIST.exists():
            info("frontend/dist 不存在，先构建前端")
            build_frontend()
        else:
            info(f"frontend/dist 已存在（{FRONTEND_DIST}）→ 跳过")

    if not DESKTOP_ENTRY.exists():
        err("desktop.py 不存在（请确认在 lightrag-deploy 根目录运行）")
        sys.exit(1)

    build_pyinstaller(onefile=args.onefile)
    copy_readme()
    info("✅ 打包完成 → dist/lightrag-desktop/")


if __name__ == "__main__":
    main()