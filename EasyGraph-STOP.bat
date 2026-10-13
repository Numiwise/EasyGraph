@echo off
REM ============================================================
REM LightRAG EasyGraph —— 一键停止（prod docker compose 模式）
REM ============================================================
REM 【本次改名说明】V4 → EasyGraph：
REM   - 项目目录：lightrag-v4\ → easygraph\（数据目录路径随之更新）
REM   - Docker 网络：lightrag-v4-net → easygraph-net（prod 同理 easygraph-prod-net）
REM   - 本脚本原名 PC-V4-STOP.bat，配套启动脚本改名为 EasyGraph-START.bat
REM 停掉顺序：
REM   1. docker compose down（保留数据卷）
REM   2. 杀掉所有 v4-lightrag-* 子实例（按容器名过滤，防漏）
REM      注：v4-lightrag- 前缀是后端 DockerOrchestrator 硬编码的动态实例命名，
REM          后端未改名前必须保留此过滤串，否则动态子实例会漏删。
REM
REM 数据保留：
REM   docker-compose.prod.yml 用 named volume（./data/...）；
REM   down 不删 volume，重启数据还在。
REM   真要清空：手动 rm -rf easygraph/data
REM ============================================================

setlocal
cd /d "%~dp0"

echo === [1/3] docker compose down（保留 volume）...
REM 进入改名后的项目目录（原 lightrag-v4 → easygraph）
cd easygraph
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
REM 网络名随项目改名：lightrag-v4-net → easygraph-net（prod 的 PROJECT_NAME 对应 easygraph-prod-net）
docker network rm easygraph-net 2>nul
docker network rm easygraph-prod-net 2>nul

echo.
echo ============================================================
echo  EasyGraph 全栈已停止
echo  数据卷保留：easygraph\data\
echo  想清空数据：手动 rmdir /s /q easygraph\data
echo =========================================================
endlocal
