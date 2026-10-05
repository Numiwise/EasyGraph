@echo off
REM ============================================================
REM V3 重构分支专用关闭脚本
REM ============================================================

chcp 65001 >nul
title LightRAG V3 重构分支 · 关闭服务

echo ============================================================
echo   LightRAG V3 重构分支 · 停止服务
echo ============================================================
echo.

where docker >nul 2>&1
if errorlevel 1 (
    echo [ERROR] 未找到 docker
    pause
    exit /b 1
)

cd /d "%~dp0"

echo [V3-STOP] docker compose -p v3-generalize -f docker-compose.v3-dev.yml down ...
docker compose -p v3-generalize -f docker-compose.v3-dev.yml down

if %errorlevel% 1 (
    echo.
    echo [ERROR] 停止失败
    pause
    exit /b 1
)

echo.
echo ============================================================
echo   V3 重构分支已停止。
echo.
echo   数据已保留（Neo4j/Qdrant/Postgres 与 V2.3 共享）
echo   V2.3 仍在 http://localhost:5006/ 运行
echo ============================================================
pause