<#
.SYNOPSIS
    编译 MinIO 的 linux/amd64 静态二进制（→ minio-master/minio-linux）。

.DESCRIPTION
    产出物供 easygraph/minio/Dockerfile 使用，打包成 easygraph-minio:latest。

    前置：先执行 .\fetch-minio-src.ps1 拿到源码；本机需安装 Go 1.24+。

.EXAMPLE
    .\fetch-minio-src.ps1
    .\build-linux.ps1
    docker build -t easygraph-minio:latest .
#>
$ErrorActionPreference = 'Stop'

$srcDir = Join-Path $PSScriptRoot 'minio-master'

if (-not (Test-Path $srcDir)) {
    Write-Host "=== 未找到 MinIO 源码：$srcDir ===" -ForegroundColor Red
    Write-Host "先执行：.\fetch-minio-src.ps1" -ForegroundColor Yellow
    exit 1
}

# 定位 Go：优先 PATH，其次常见的默认安装位置
$go = Get-Command go -ErrorAction SilentlyContinue
if (-not $go) {
    foreach ($candidate in @('C:\Go\bin\go.exe', "$env:ProgramFiles\Go\bin\go.exe", "$env:LOCALAPPDATA\Programs\Go\bin\go.exe")) {
        if (Test-Path $candidate) { $go = $candidate; break }
    }
}
if (-not $go) {
    Write-Host "=== 未找到 Go 工具链 ===" -ForegroundColor Red
    Write-Host "请安装 Go 1.24+（https://go.dev/dl/），或改用容器编译：" -ForegroundColor Yellow
    Write-Host '  docker run --rm -v "${PWD}:/src" -w /src golang:1.24-alpine go build -o minio-master/minio-linux -tags=kqueue,dev .' -ForegroundColor Gray
    exit 1
}

$goCmd = if ($go -is [string]) { $go } else { $go.Source }

$env:GOOS = 'linux'
$env:GOARCH = 'amd64'
$env:CGO_ENABLED = '0'

Write-Host "=== 编译 MinIO (linux/amd64, static) ===" -ForegroundColor Cyan
Write-Host "  go：$goCmd"
Write-Host "  源码：$srcDir"

Push-Location $srcDir
try {
    # go 会把普通日志写 stderr；配合 $ErrorActionPreference='Stop' 会被当成异常，
    # 所以先把 stderr 并进 stdout，退出码单独取。
    $ErrorActionPreference = 'Continue'
    $out = & $goCmd build -o minio-linux -tags=kqueue,dev . 2>&1
    $code = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'
} finally {
    Pop-Location
}

$out | Select-Object -Last 30

if ($code -ne 0) {
    Write-Host "=== BUILD FAILED exit=$code ===" -ForegroundColor Red
    exit $code
}

$bin = Join-Path $srcDir 'minio-linux'
$sizeMB = [math]::Round((Get-Item $bin).Length / 1MB, 1)
Write-Host "=== BUILD SUCCESS ===" -ForegroundColor Green
Write-Host "  产物：$bin ($sizeMB MB)"
Write-Host ""
Write-Host "下一步：docker build -t easygraph-minio:latest .（在 easygraph/minio/ 目录执行）" -ForegroundColor Cyan
