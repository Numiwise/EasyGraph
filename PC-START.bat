@echo off
REM ============================================================
REM LightRAG 教学知识图谱 · PC 单机版 · Windows 启动脚本
REM ============================================================
REM 行业实践（参考 Ollama / Pinokio / Open WebUI 桌面版）：
REM   - 双击即启动（无需懂 Docker 命令）
REM   - 自动检测 Docker Desktop，没启动会提示
REM   - 自动等 webviz 就绪 + 自动打开浏览器
REM
REM 前置条件：
REM   1) 安装 Docker Desktop（https://www.docker.com/products/docker-desktop/）
REM   2) 启动 Docker Desktop（等托盘图标变绿）
REM   3) 双击此文件
REM
REM 关闭服务：双击 PC-STOP.bat
REM ============================================================

chcp 65001 >nul
title LightRAG 教学知识图谱 · 启动中...

echo ============================================================
echo   LightRAG 教学知识图谱 · PC 单机版
echo ============================================================
echo.

REM 检查 Python（start.py 是 Python 脚本）
where python >nul 2>&1
if errorlevel 1 (
    echo [ERROR] 未找到 python，请先安装 Python 3.10+ 并加入 PATH
    echo         下载: https://www.python.org/downloads/
    pause
    exit /b 1
)

REM 切换到脚本所在目录（这样 python 找得到 scripts/pc/start.py）
cd /d "%~dp0"

REM 调用启动脚本
python scripts\pc\start.py %*

if errorlevel 1 (
    echo.
    echo [PC-START] 启动过程中遇到问题，请看上面日志
    pause
    exit /b 1
)

echo.
echo 容器已在后台运行。要关闭请双击 PC-STOP.bat
echo 此窗口可关闭，浏览器可继续使用。
pause