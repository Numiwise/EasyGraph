@echo off
REM ============================================================
REM LightRAG V4 —— 一键停止（prod docker compose 模式）
REM ============================================================
REM 停掉顺序：
REM   1. docker compose down（保留数据卷）
REM   2. 杀掉所有 v4-lightrag-* 子实例（按容器名过滤，防漏）
REM
REM 数据保留：
REM   docker-compose.prod.yml 用 named volume（./data/...）；
REM   down 不删 volume，重启数据还在。
REM   真要清空：手动 rm -rf lightrag-v4/data
REM ============================================================

setlocal
cd /d "%~dp0"

echo === [1/3] docker compose down（保留 volume）...
cd lightrag-v4
docker compose -f docker-compose.prod.yml --env-file .env.prod down
if errorlevel 1 (
    echo [WARN] docker compose down 失败，继续清理子实例
)

echo === [2/3] 清理动态 LightRAG 子实例（v4-lightrag-*）...
REM docker ps -q --filter name=v4-lightrag- 拿所有匹配容器 ID
REM for /f 逐行处理
for /f "tokens=*" %%i in ('docker ps -q --filter name=v4-lightrag- 2^>nul') do (
    if not "%%i"=="" (
        echo 删除容器 %%i
        docker rm -f %%i
    )
)

echo === [3/3] 清理 Docker network...
docker network rm lightrag-v4-net 2>nul
docker network rm lightrag-v4-prod-net 2>nul

echo.
echo ============================================================
echo  V4 全栈已停止
echo  数据卷保留：lightrag-v4\data\
echo  想清空数据：手动 rmdir /s /q lightrag-v4\data
echo =========================================================
endlocal