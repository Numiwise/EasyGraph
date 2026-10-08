@echo off
REM ============================================================
REM LightRAG V4 - 一键启动
REM ============================================================
REM 启动顺序：
REM   1. 中间件（Neo4j / Qdrant / Postgres / Redis / Nginx）
REM   2. Spring Boot 后端（端口 11450）
REM   3. Vue3 前端（端口 5173）
REM ============================================================

setlocal
cd /d "%~dp0"

echo === [1/3] 启动 V4 中间件（docker compose）...
cd lightrag-v4
docker compose -f docker-compose.v4.yml up -d
if errorlevel 1 (
    echo [ERR] docker compose 启动失败
    pause
    exit /b 1
)

echo === 等待中间件就绪（20 秒）...
timeout /t 20 /nobreak > nul
docker ps --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}" | findstr "v4-"

echo.
echo === [2/3] 启动 Spring Boot 后端（端口 11450）...
cd backend

REM 设置环境变量（本地 MiniMax-M3；如需切换 LLM，在 .env 配置）
if not defined LLM_BINDING_HOST set LLM_BINDING_HOST=https://api.minimax.chat/v1
if not defined LLM_BINDING_API_KEY set LLM_BINDING_API_KEY=sk-cp-XkQLoD0sdMegwXoOlPHgJfP2l5w8-fCGr4Na2LhCDtysR-isD7sPlKC5ImJ5zMUla_ACU_oqQqsuxFgJWyrK0RouDwwsLIFRBnxLKR2HtaTvRXS0q8AilLU
if not defined LLM_MODEL set LLM_MODEL=MiniMax-M3

start "V4 Backend" cmd /k "..\gradle-8.10.2\bin\gradle.bat bootRun"

echo === [3/3] 启动 Vue3 前端（端口 5173）...
cd ..\frontend
if not exist node_modules (
    echo === 第一次启动，安装前端依赖（npm install）...
    call npm install --no-audit --no-fund --loglevel=error
)
start "V4 Frontend" cmd /k "npm run dev"

echo.
echo ============================================================
echo  V4 全栈启动中...
echo  浏览器入口：http://localhost:5173/
echo  备用入口：  http://localhost:11800/
echo  后端 API：  http://localhost:11450/
echo.
echo  关闭：Ctrl+C 每个窗口，或运行 PC-V4-STOP.bat
echo ============================================================
endlocal
