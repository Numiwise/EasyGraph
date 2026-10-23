$env:GOOS = "linux"
$env:GOARCH = "amd64"
$env:CGO_ENABLED = "0"
Set-Location (Join-Path $PSScriptRoot "minio-master")
$argList = @('-o', 'minio-linux', '-tags=kqueue,dev', '.')
$out = & "C:\Go\bin\go.exe" build @argList 2>&1
$out | Select-Object -Last 30
if ($LASTEXITCODE -eq 0) {
    Write-Host "=== BUILD SUCCESS ==="
    Get-Item minio-linux | Select-Object Name, Length
} else {
    Write-Host "=== BUILD FAILED exit=$LASTEXITCODE ==="
}
