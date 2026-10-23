@echo off
setlocal
cd /d "%~dp0minio-master"
echo === Building MinIO with Go 1.23.4 ===
echo Current dir: %CD%
"C:\Go\bin\go.exe" build -o minio.exe -tags=kqueue,dev .
echo === Exit code: %ERRORLEVEL% ===
if exist minio.exe echo === Binary: %CD%\minio.exe ===
