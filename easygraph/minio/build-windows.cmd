@echo off
REM ============================================================================
REM 编译 MinIO 的 Windows 二进制（→ minio-master/minio.exe）。
REM 仅供本机调试用；容器镜像用的是 build-linux.ps1 产出的 minio-linux。
REM 前置：先执行 fetch-minio-src.ps1 拿到源码；本机需安装 Go 1.24+。
REM ============================================================================
setlocal
cd /d "%~dp0minio-master"

where go >nul 2>nul
if errorlevel 1 (
    if exist "C:\Go\bin\go.exe" (
        set "GOEXE=C:\Go\bin\go.exe"
    ) else (
        echo === 未找到 Go 工具链，请安装 Go 1.24+ ===
        exit /b 1
    )
) else (
    set "GOEXE=go"
)

echo === Building MinIO (windows/amd64) ===
echo Current dir: %CD%
%GOEXE% build -o minio.exe -tags=kqueue,dev .
echo === Exit code: %ERRORLEVEL% ===
if exist minio.exe echo === Binary: %CD%\minio.exe ===
endlocal
