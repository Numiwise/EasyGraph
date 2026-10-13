@echo off
REM ============================================================
REM LightRAG V4 —— 一键启动（prod docker compose 模式）
REM ============================================================
REM 启动顺序：
REM   1. 中间件 + 后端 + 前端 全部 docker compose 起
REM   2. 等 healthcheck 通过
REM   3. 浏览器入口：http://localhost:11800
REM
REM 何时用：
REM   - 本地 Windows Docker Desktop：docker compose -f docker-compose.prod.yml
REM   - 腾讯云 Linux：同样命令（先改 .env.prod）
REM
REM 不再使用 gradle bootRun / npm run dev：
REM    P5 后所有代码改动都必须走 bootJar 重 build 才能生效。
REM    开发时如需 hot reload，可以手动 .\gradlew bootRun（不通过 compose）。
REM ============================================================

setlocal
cd /d "%~dp0"

echo === [1/3] 检查 .env.prod 是否存在...
if not exist "lightrag-v4\.env.prod" (
    echo [WARN] lightrag-v4\.env.prod 不存在，复制模板...
    copy /Y "lightrag-v4\.env.prod.example" "lightrag-v4\.env.prod" > nul
    echo [WARN] 已生成 lightrag-v4\.env.prod，请打开填好 LLM_BINDING_API_KEY 等关键变量后重跑！
    pause
    exit /b 1
)

echo === [2/3] 启动 V4 全栈（docker compose -f prod）...
cd lightrag-v4
docker compose -f docker-compose.prod.yml --env-file .env.prod up -d --build
if errorlevel 1 (
    echo [ERR] docker compose 启动失败
    pause
    exit /b 1
)

echo === 等待所有服务 healthy（最多 120 秒）...
set /a elapsed=0
:waitloop
set /a elapsed+=5
if %elapsed% gtr 120 goto waitdone
REM 检查所有服务 status 都是 healthy 或 Up
docker compose -f docker-compose.prod.yml --env-file .env.prod ps --format "table {{.Service}}\t{{.Status}}" | findstr /i "unhealthy\|starting\|restarting" > nul
if errorlevel 1 (
    REM 没有 unhealthy/starting/restarting 行就认为都好了
    goto waitdone
)
echo 等待中... (%elapsed% 秒)
timeout /t 5 /nobreak > nul
goto waitloop

:waitdone
echo.
echo === 当前所有服务状态 ===
docker compose -f docker-compose.prod.yml --env-file .env.prod ps

echo.
echo ============================================================
echo  V4 全栈已启动（docker compose 模式）
echo  浏览器入口：http://localhost:11800
echo  Actuator  ：http://localhost:11450/actuator/health/liveness（容器内）
echo  Prometheus：http://localhost:11450/actuator/prometheus（容器内）
echo  Neo4j Browser（如果开了 EXPOSE_NEO4J_HTTP=true）：http://localhost:7476
echo.
echo  关闭：运行 PC-V4-STOP.bat
echo =========================================================
endlocal