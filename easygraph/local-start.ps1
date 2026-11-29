# ============================================================================
# EasyGraph 部署脚本（一键：构建镜像 + 起栈 + 自检）
# ============================================================================
# 用法（PowerShell）：
#   cd E:\Trae_coding\lightRAG_agent\lightrag-deploy\easygraph
#   .\local-start.ps1
# ============================================================================

# 错误处理偏好设为 Stop：任何未捕获的错误都会终止脚本，防止带着半成品状态继续往后跑
$ErrorActionPreference = "Stop"
# 关掉进度条：下载/构建时刷屏的进度条会拖慢控制台输出，这里设为静默
$ProgressPreference = "SilentlyContinue"

# 打印第 1 步（共 5 步）的标题，Cyan 为青色
Write-Host "==[1/5] 前置检查==" -ForegroundColor Cyan

# Get-Command 用来查找命令是否存在；-ErrorAction SilentlyContinue 表示查不到时不要报错，-not 取反即“找不到 docker”
if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    # 分号 ; 可以把两条语句写在一行：先打印红字提示，再以退出码 1 结束脚本
    Write-Host "❌ docker 不在 PATH" -ForegroundColor Red; exit 1
# if 块结束
}
# Test-Path 判断文件/目录是否存在；这里检查上级目录里的 .env 是否就位
if (-not (Test-Path "..\.env")) {
    # 找不到 .env 就提示并退出
    Write-Host "❌ 找不到 ..\.env" -ForegroundColor Red; exit 1
# if 块结束
}
# 检查当前目录下是否有 docker-compose.yml：没有说明没在 easygraph/ 目录执行
if (-not (Test-Path ".\docker-compose.yml")) {
    # 提示目录不对并退出
    Write-Host "❌ 当前目录不对。需在 easygraph/ 下。" -ForegroundColor Red; exit 1
# if 块结束
}

# 端口占用检测（外部服务抢了我们的宿主端口就会起不来）
# @( ... ) 是数组字面量，这里列出 compose 要映射到宿主机的全部端口
# 与 docker-compose.yml 的 ports 一一对应：frontend / lightrag / neo4j(HTTP,Bolt) /
# qdrant(HTTP,gRPC) / mysql / redis / s3(API,控制台) / elasticsearch / llm-service /
# postgres / rabbitmq(AMQP,管理 UI)
$requiredPorts = @(12800, 19621, 18000, 17476, 17689, 16335, 16336, 33308, 6391, 19000, 19001, 19200, 5433, 5673, 15673)
# 用管道把端口数组交给 Where-Object 过滤，只留下“真的被占用”的端口；$_ 是当前端口
$conflicts = $requiredPorts | Where-Object {
    # Test-NetConnection 尝试 TCP 连接本机端口，返回结果对象；警告和错误都静默，避免刷屏
    $r = (Test-NetConnection -ComputerName localhost -Port $_ -WarningAction SilentlyContinue -ErrorAction SilentlyContinue)
    # -and 表示并且：$r 存在且 TcpTestSucceeded 为真，说明该端口已被占用
    $r -and $r.TcpTestSucceeded
# Where-Object 脚本块结束，得到占用端口列表
}
# Count -gt 0 表示至少有一个端口冲突
if ($conflicts.Count -gt 0) {
    # $($conflicts -join ', ') 先用 -join 把数组拼成逗号分隔的字符串，再插值进提示语
    Write-Host "⚠ 以下宿主端口已被占用: $($conflicts -join ', ')" -ForegroundColor Yellow
    # 给出两种处理建议
    Write-Host "  请先停掉占用进程，或改 docker-compose.yml 的 ports 映射" -ForegroundColor Yellow
# if 块结束
}

# 前置检查全部通过
Write-Host "✓ 前置就绪" -ForegroundColor Green


# 打印空行做视觉分隔
Write-Host ""
# 第 2 步标题：接下来要依次构建 5 个镜像
Write-Host "==[2/5] 构建 5 个镜像（首次 30-60 分钟）==" -ForegroundColor Cyan

# LightRAG
# 空行分隔
Write-Host ""
# 子步骤 [2.1/5]：LightRAG 镜像
Write-Host "[2.1/5] easygraph-lightrag:latest" -ForegroundColor Yellow
# 进入 lightrag 源码目录，作为 docker build 的构建上下文
Set-Location ".\lightrag\lightrag"
# 调用外部命令 docker build；2>&1 合并错误流，管道交给 Select-Object -Last 3 只显示最后 3 行
docker build -t easygraph-lightrag:latest -f Dockerfile . 2>&1 | Select-Object -Last 3
# $LASTEXITCODE 是上一条外部命令的退出码，-ne 0 即失败；失败就提示并退出
if ($LASTEXITCODE -ne 0) { Write-Host "❌ LightRAG 失败" -ForegroundColor Red; exit 1 }
# ..\.. 回到 easygraph 目录，保证后续相对路径正确
Set-Location "..\.."
# LightRAG 镜像构建成功
Write-Host "✓ easygraph-lightrag:latest" -ForegroundColor Green

# LLM
# 空行分隔
Write-Host ""
# 子步骤 [2.2/5]：LLM 服务镜像
Write-Host "[2.2/5] easygraph-llm-service:latest" -ForegroundColor Yellow
# 进入 llm-service 目录
Set-Location ".\llm-service"
# 构建 llm-service 镜像，只显示最后 3 行输出
docker build -t easygraph-llm-service:latest -f Dockerfile . 2>&1 | Select-Object -Last 3
# 检查 docker 退出码，失败即退出
if ($LASTEXITCODE -ne 0) { Write-Host "❌ LLM 失败" -ForegroundColor Red; exit 1 }
# 回到 easygraph 目录
Set-Location ".."
# LLM 镜像构建成功
Write-Host "✓ easygraph-llm-service:latest" -ForegroundColor Green

# 后端
# 空行分隔
Write-Host ""
# 子步骤 [2.3/5]：Spring Boot 后端镜像
Write-Host "[2.3/5] easygraph-backend:latest" -ForegroundColor Yellow
# 进入后端工程目录
Set-Location ".\backend"
# 调用 vendored Gradle 打包可执行 jar；本仓库没有 gradlew 包装脚本，
# 必须走 gradle-8.10.2\bin\gradle.bat。2>&1 | Select-Object -Last 3 只保留最后 3 行
.\gradle-8.10.2\bin\gradle.bat bootJar --no-daemon 2>&1 | Select-Object -Last 3
# 用 Dockerfile.fast 构建后端镜像：它直接 COPY 刚才打好的 jar，
# 不再在容器里跑一遍 Gradle（Dockerfile 是多阶段版，留给全新机器/CI 用）
docker build -f Dockerfile.fast -t easygraph-backend:latest . 2>&1 | Select-Object -Last 3
# 检查上一条 docker 命令的退出码（$LASTEXITCODE 只看最近一条外部命令）
if ($LASTEXITCODE -ne 0) { Write-Host "❌ 后端失败" -ForegroundColor Red; exit 1 }
# 回到 easygraph 目录
Set-Location ".."
# 后端镜像构建成功
Write-Host "✓ easygraph-backend:latest" -ForegroundColor Green

# 前端
# 空行分隔
Write-Host ""
# 子步骤 [2.4/5]：前端（Vue/React SPA）镜像
Write-Host "[2.4/5] easygraph-frontend:latest" -ForegroundColor Yellow
# 进入前端工程目录
Set-Location ".\frontend"
# npm install 安装依赖，只显示最后 3 行日志
npm install 2>&1 | Select-Object -Last 3
# npm run build 产出静态资源（dist），同样只显示最后 3 行
npm run build 2>&1 | Select-Object -Last 3
# 用前端目录的 Dockerfile 构建镜像
docker build -t easygraph-frontend:latest . 2>&1 | Select-Object -Last 3
# 构建失败则以退出码 1 结束
if ($LASTEXITCODE -ne 0) { Write-Host "❌ 前端失败" -ForegroundColor Red; exit 1 }
# 回到 easygraph 目录
Set-Location ".."
# 前端镜像构建成功
Write-Host "✓ easygraph-frontend:latest" -ForegroundColor Green

# MinIO
# 空行分隔
Write-Host ""
# 子步骤 [2.5/5]：MinIO 对象存储镜像
# MinIO 源码不在仓库里（上游已归档、官方镜像已撤下），所以这里先检查本地有没有；
# 没有就现场拉源码 + 编译 + 构建镜像，让"一键启动"在全新机器上也能跑通。
Write-Host "[2.5/5] easygraph-minio:latest" -ForegroundColor Yellow
Set-Location ".\minio"
# 已有源码就直接用；没有则执行 fetch-minio-src.ps1 拉取上游（幂等：脚本会检测已存在）
if (-not (Test-Path ".\minio-master\go.mod")) {
    Write-Host "  MinIO 源码缺失，拉取上游…" -ForegroundColor Cyan
    & ".\fetch-minio-src.ps1" 2>&1 | Select-Object -Last 3
    if (-not (Test-Path ".\minio-master\go.mod")) {
        Write-Host "❌ MinIO 源码拉取失败，见 easygraph\minio\README.md" -ForegroundColor Red
        Set-Location ".."
        exit 1
    }
}
# 已有编译好的二进制就跳过编译，否则用本机 Go 编译
if (-not (Test-Path ".\minio-master\minio-linux")) {
    Write-Host "  编译 MinIO linux/amd64 静态二进制…" -ForegroundColor Cyan
    & ".\build-linux.ps1" 2>&1 | Select-Object -Last 5
    if (-not (Test-Path ".\minio-master\minio-linux")) {
        Write-Host "❌ MinIO 编译失败（需 Go 1.24+），见 easygraph\minio\README.md" -ForegroundColor Red
        Set-Location ".."
        exit 1
    }
}
docker build -t easygraph-minio:latest . 2>&1 | Select-Object -Last 3
if ($LASTEXITCODE -ne 0) { Write-Host "❌ MinIO 镜像失败" -ForegroundColor Red; Set-Location ".."; exit 1 }
Set-Location ".."
Write-Host "✓ easygraph-minio:latest" -ForegroundColor Green


# 空行分隔
Write-Host ""
# 第 3 步标题：启动整套容器
Write-Host "==[3/5] 启动全栈 ==" -ForegroundColor Cyan

# docker compose 外部命令：-p 指定项目名前缀（容器名会带 easygraph-），-f 指定编排文件，up -d 后台启动全部服务；只显示最后 10 行
docker compose -p easygraph -f docker-compose.yml up -d 2>&1 | Select-Object -Last 10


# 空行分隔
Write-Host ""
# 第 4 步标题：等待容器进入健康状态
Write-Host "==[4/5] 等待所有 healthy（90s）==" -ForegroundColor Cyan

# 计算超时时间点：当前时间加 90 秒；Get-Date 返回 DateTime 对象，AddSeconds 返回新对象
$deadline = (Get-Date).AddSeconds(90)
# 健康标记，先假设没等到
$healthy = $false
# while 循环：当前时间 -lt（小于）截止时间就继续轮询
while ((Get-Date) -lt $deadline) {
    # 执行 docker ps 过滤出名字含 easygraph- 的容器，--format 只输出“名称 + 状态”；-split "`n" 按换行拆成数组
    $states = (docker ps --filter "name=easygraph-" --format "{{.Names}} {{.Status}}") -split "`n"
    # Where-Object 找出状态里含 Up 的容器，.Count 得到正在运行的数量（-match 做正则匹配）
    $running = ($states | Where-Object { $_ -match "Up" }).Count
    # 数组元素个数即匹配到的容器总数
    $total = $states.Count
    # 打印本轮进度
    Write-Host "  healthy progress: $running / $total ..."
    # 12 = compose 里的全部服务数（含 rabbitmq）；少起一个就会告警
    # -ge 表示“大于等于”：运行数和总数都不少于 12 才认为全部就绪，break 跳出循环
    if ($running -ge 12 -and $total -ge 12) { $healthy = $true; break }
    # 每轮等待 5 秒再查，避免空转刷屏
    Start-Sleep -Seconds 5
# while 循环结束
}
# -not 取反：到点还没就绪就提示去看容器日志
if (-not $healthy) { Write-Host "⚠ 部分未 healthy，docker logs 排查" -ForegroundColor Yellow }


# 空行分隔
Write-Host ""
# 第 5 步标题：结束并输出访问入口
Write-Host "==[5/5] 启动完成==" -ForegroundColor Green
# 空行
Write-Host ""
# 分组标题：浏览器可访问的界面
Write-Host "服务入口：" -ForegroundColor Cyan
# SPA 前端地址
Write-Host "  SPA 浏览器   : http://localhost:12800/" -ForegroundColor White
# Neo4j 图数据库的浏览器控制台
Write-Host "  Neo4j Browser: http://localhost:17476/" -ForegroundColor White
# MinIO 对象存储控制台
Write-Host "  MinIO Console: http://localhost:19001/" -ForegroundColor White
# Qdrant 向量库的可视化面板
Write-Host "  Qdrant       : http://localhost:16335/dashboard" -ForegroundColor White
# 空行
Write-Host ""
# 分组标题：可直接用 curl 探测的健康/接口端点
Write-Host "关键端点：" -ForegroundColor Cyan
# LightRAG 健康检查；# 之后只是提示文本（写在字符串里，不是代码注释）
Write-Host "  curl http://localhost:19621/health             # LightRAG（宿主 19621→容器 9621）" -ForegroundColor White
# LLM 服务健康检查端点
Write-Host "  curl http://localhost:18000/llm                # LLM 服务（健康路由是 GET /llm）" -ForegroundColor White
# 后端日志统计接口
Write-Host "  curl http://localhost:12800/api/admin/log/stats   # 日志统计" -ForegroundColor White
# 空行
Write-Host ""
# 分组标题：前端管理面板路由
Write-Host "管理面板 URL：" -ForegroundColor Cyan
# 日志列表与检索页面
Write-Host "  http://localhost:12800/#/admin/logs        # 日志列表 + 检索" -ForegroundColor White
# 统计仪表盘页面
Write-Host "  http://localhost:12800/#/admin/stats       # 统计仪表盘" -ForegroundColor White
# 抽取/回答管线进度页面
Write-Host "  http://localhost:12800/#/admin/pipeline    # 抽取 / 回答管线进度" -ForegroundColor White
# 按 requestId 追溯链路页面
Write-Host "  http://localhost:12800/#/admin/chunk-trace # 沿 requestId 追溯" -ForegroundColor White
# 双栏问答页面（带证据子图）
Write-Host "  http://localhost:12800/#/query/chat          # 双栏问答 + 证据子图" -ForegroundColor White
# 空行
Write-Host ""
# 最后一行提示：如何实时跟踪容器日志（-f 表示 follow）
Write-Host "看实时日志：docker compose -p easygraph -f docker-compose.yml logs -f" -ForegroundColor Cyan
