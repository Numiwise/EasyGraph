@echo off
setlocal
cd /d e:\Trae_coding\lightRAG_agent\lightrag-deploy\lightrag-v4\v4-minio\minio-master
echo === Building MinIO with Go 1.23.4 ===
echo Current dir: %CD%
"C:\Go\bin\go.exe" build -o minio.exe -tags=kqueue,dev .
echo === Exit code: %ERRORLEVEL% ===
if exist minio.exe echo === Binary: %CD%\minio.exe ===