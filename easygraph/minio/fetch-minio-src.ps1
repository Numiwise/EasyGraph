<#
.SYNOPSIS
    拉取 MinIO 上游源码到 easygraph/minio/minio-master/（不入仓库，自行获取）。

.DESCRIPTION
    MinIO 开源项目已于 2026 年归档，官方镜像也一并从 Docker Hub / GHCR 撤下，
    因此本项目固定走「自行拉源码 + 本地编译」的路线：compose 用的
    easygraph-minio 镜像由 easygraph/minio/Dockerfile 从这份源码构建。

    该目录约 36MB / 1300+ 文件，且本项目从未修改过它（只重命名过路径），
    所以不入仓库，避免撑大 clone 体积。

    用法：
        .\fetch-minio-src.ps1                 # 拉取默认版本（上游 master）
        .\fetch-minio-src.ps1 -Ref RELEASE.2025-10-15T17-29-55Z

.EXAMPLE
    .\fetch-minio-src.ps1
    .\build-linux.ps1
    docker build -t easygraph-minio:latest .
#>
param(
    # 上游 ref：分支名（master / release）或 tag（RELEASE.2025-10-15T17-29-55Z）
    [string]$Ref = 'master',

    # 上游仓库地址
    [string]$Repo = 'https://github.com/minio/minio.git',

    # 浅克隆的深度；0 表示完整克隆（带全部历史，约 200MB）
    [int]$Depth = 1
)

$ErrorActionPreference = 'Stop'

$target = Join-Path $PSScriptRoot 'minio-master'

# 幂等：目标目录已存在就说明拉过了（浅克隆的 .git 会被本脚本删掉，
# 所以不能只判断 .git，要看源码本身在不在）
if (Test-Path (Join-Path $target 'go.mod')) {
    Write-Host "源码已存在：$target" -ForegroundColor Yellow
    Write-Host "如需重新拉取，请先删除该目录后再执行本脚本。" -ForegroundColor Yellow
    exit 0
}

# 目录存在但不是完整源码（半途中断等）：清掉再来，避免 clone 报
# "destination path already exists and is not an empty directory"
if (Test-Path $target) {
    Write-Host "清理不完整的目录：$target" -ForegroundColor Yellow
    Remove-Item -Recurse -Force $target
}

Write-Host "=== 拉取 MinIO 源码 ===" -ForegroundColor Cyan
Write-Host "  仓库：$Repo"
Write-Host "  ref ：$Ref"
Write-Host "  目标：$target"

$cloneArgs = @('clone')
if ($Depth -gt 0) {
    $cloneArgs += @('--depth', $Depth)
}
$cloneArgs += @('--branch', $Ref, $Repo, $target)

# git 把 "Cloning into ..." 这类进度信息写到 stderr；配合 $ErrorActionPreference='Stop'
# 会被 PowerShell 当成异常中断，必须先把 stderr 合并进 stdout 再调用，
# 否则一次正常的克隆会被判成失败。
$ErrorActionPreference = 'Continue'
& git @cloneArgs 2>&1 | ForEach-Object { Write-Host $_ }
$cloneExit = $LASTEXITCODE
$ErrorActionPreference = 'Stop'

if ($cloneExit -ne 0) {
    Write-Host "=== 拉取失败（exit=$cloneExit）===" -ForegroundColor Red
    Write-Host "国内网络访问 GitHub 缓慢时可改用镜像，例如：" -ForegroundColor Yellow
    Write-Host "  .\fetch-minio-src.ps1 -Repo https://gitclone.com/github.com/minio/minio.git" -ForegroundColor Yellow
    Write-Host "  .\fetch-minio-src.ps1 -Repo https://ghproxy.net/https://github.com/minio/minio.git" -ForegroundColor Yellow
    exit $cloneExit
}

# 浅克隆会带出 .git 目录（约 100MB+），源码本身用不到，去掉以省磁盘
if ($Depth -gt 0) {
    Write-Host "=== 移除 .git（浅克隆的历史用不到）===" -ForegroundColor Cyan
    Remove-Item -Recurse -Force (Join-Path $target '.git')
}

$fileCount = (Get-ChildItem $target -Recurse -File -Force | Measure-Object).Count
$sizeMB = [math]::Round(((Get-ChildItem $target -Recurse -File -Force | Measure-Object Length -Sum).Sum / 1MB), 1)

Write-Host ""
Write-Host "=== 完成：$fileCount 个文件 / $sizeMB MB ===" -ForegroundColor Green
Write-Host ""
Write-Host "下一步：" -ForegroundColor Cyan
Write-Host "  1) 编译 linux/amd64 静态二进制（需本机装 Go 1.24+）：" -ForegroundColor White
Write-Host "     .\build-linux.ps1" -ForegroundColor Gray
Write-Host "  2) 构建镜像（在 easygraph/minio/ 目录下执行）：" -ForegroundColor White
Write-Host "     docker build -t easygraph-minio:latest ." -ForegroundColor Gray
