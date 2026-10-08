@echo off
REM ============================================================
REM LightRAG V4 - 一键停止
REM ============================================================

setlocal
cd /d "%~dp0"

echo === [1/4] 关闭 Spring Boot 后端...
for /f "tokens=5" %%i in ('netstat -ano ^| findstr ":11450.*LISTENING"') do (
    taskkill /F /PID %%i 2>nul
)

echo === [2/4] 关闭 Vue3 前端 dev server（5173）...
for /f "tokens=5" %%i in ('netstat -ano ^| findstr ":5173.*LISTENING"') do (
    taskkill /F /PID %%i 2>nul
)

echo === [3/4] 删除所有 v4-lightrag-* 容器（动态起的子实例）...
docker ps -q --filter "name=v4-lightrag-" > "%TEMP%\v4lr.txt" 2>nul
for /f %%i in ('type "%TEMP%\v4lr.txt"') do docker rm -f %%i 2>nul
del "%TEMP%\v4lr.txt" 2>nul

echo === [4/4] 关闭 V4 中间件（Neo4j / Qdrant / PG / Redis / Nginx）...
cd lightrag-v4
docker compose -f docker-compose.v4.yml down
echo    （数据卷保留，下次 docker compose up 直接恢复）

echo.
echo === V4 已停止。
endlocal
