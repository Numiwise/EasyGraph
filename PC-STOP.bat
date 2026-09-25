@echo off
REM ============================================================
REM LightRAG 教学知识图谱 · PC 单机版 · Windows 关闭脚本
REM ============================================================

chcp 65001 >nul
title LightRAG · 关闭服务

echo ============================================================
echo   LightRAG · 停止服务
echo ============================================================
echo.

where python >nul 2>&1
if errorlevel 1 (
    echo [ERROR] 未找到 python，请安装 Python 3.10+ 并加入 PATH
    pause
    exit /b 1
)

cd /d "%~dp0"
python scripts\pc\stop.py %*

pause