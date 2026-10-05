@echo off
REM ============================================================
REM V3 重构分支专用启动脚本 — 端口 +10000 偏移（前端 10086）
REM ------------------------------------------------------------
REM 与 PC-START.bat 的区别：
REM   - 用 docker-compose.v3-dev.yml（项目名 v3-generalize）
REM   - 前端入口：http://localhost:10086/
REM   - 数据卷全部 external，复用 V2.3 的 easygraph_* 与 lightrag-deploy_*
REM   - 不启动固定 lightrag 实例（V3 按专题动态生成实例）
REM   - V2.3 主服务（5006/9630/9621 等）保持原样运行，互不干扰
REM
REM 关闭服务：双击 PC-V3-STOP.bat
REM ============================================================

chcp 65001 >nul
title LightRAG V3 重构分支 · 启动中...

echo ============================================================
echo   LightRAG V3 重构分支 (v3-generalize)
echo ============================================================
echo.
echo  - 前端入口: http://localhost:10086/
echo  - API 网关: http://localhost:10630/
echo  - Neo4j    : bolt://localhost:17688 (展示)
echo  - Qdrant   : http://localhost:16333/dashboard
echo  - Postgres : localhost:15432  (pgAdmin: localhost:15050)
echo.
echo  - V2.3 仍然在 http://localhost:5006/ 运行
echo.

REM 检查 docker
where docker >nul 2>&1
if errorlevel 1 (
    echo [ERROR] 未找到 docker，请先安装 Docker Desktop
    pause
    exit /b 1
)

REM 切换到脚本所在目录
cd /d "%~dp0"

REM 检测 10086 端口是否被占用
netstat -an | findstr /R "LISTENING.*:10086 " >nul 2>&1
if not errorlevel 1 (
    echo [INFO] 10086 端口已占用 — V3 似乎已在运行
    echo        直接打开 http://localhost:10086/ 试试；不行再跑 PC-V3-STOP.bat
    pause
    exit /b 0
)

REM 启动
echo [V3-START] docker compose -p v3-generalize -f docker-compose.v3-dev.yml up -d ...
docker compose -p v3-generalize -f docker-compose.v3-dev.yml up -d
if errorlevel 1 (
    echo.
    echo [ERROR] 启动失败，请看上面 docker compose 输出
    pause
    exit /b 1
)

echo.
echo [V3-START] 等待 webviz 就绪（http://localhost:10086）...
set /a count=0
:wait_loop
set /a count+=1
netstat -an | findstr /R "LISTENING.*:10086 " >nul 2>&1
if not errorlevel 1 goto ready
if %count% geq 60 (
    echo [V3-START][WARN] 等待超时（60s），请看 docker compose logs
    goto ready
)
timeout /t 2 /nobreak >nul
goto wait_loop

:ready
echo.
echo ============================================================
echo   V3 重构分支已就绪！
echo ============================================================
echo   前端入口: http://localhost:10086/
echo   V2.3 仍在: http://localhost:5006/  （互不干扰）
echo.
echo   关闭 V3：双击 PC-V3-STOP.bat
echo ============================================================
echo.
start http://localhost:10086/
pause