﻿#requires -Version 5.1
# ============================================================================
# build-university-physics-demo.ps1
#   One-shot builder for "university physics" demo topic.
#
#   子主题不再走 LLM auto 拆分，而是按大学物理领域显式建 8 个：
#     牛顿力学 / 热学 / 电磁学 / 振动与波 / 波动光学 / 量子力学 / 相对论 / 原子与原子核
#   8 份 demo 文档按文件名一一绑定到对应子主题（quantum.md 独立归「量子力学」）。
#   注意：本文件必须保存为 UTF-8 with BOM（PS 5.1 无 BOM 会按 GBK 解析中文）。
# ============================================================================

# 错误处理偏好设为 Stop：任何未捕获的错误都会立刻终止脚本，避免留下建了一半的 demo 数据
$ErrorActionPreference = "Stop"

# ---- Constants ----
# $MyInvocation.MyCommand.Path 是当前脚本的完整路径，Split-Path -Parent 取它所在的目录（easygraph\scripts）
$ScriptDir    = Split-Path -Parent $MyInvocation.MyCommand.Path
# 再上一层得到 easygraph 目录，作为后面拼 data\demo 路径的根
$RootDir      = Split-Path -Parent $ScriptDir
# 继续上一层得到仓库根目录 lightrag-deploy，用来定位 scripts\clean-mysql.sql
$ProjectRoot  = Split-Path -Parent $RootDir
# Join-Path 用系统分隔符拼接路径，得到 demo 文档目录
$DemoDataDir  = Join-Path $RootDir "data\demo\university-physics"
# 后端服务基地址，所有 HTTP 请求都拼在它后面
$BackendUrl   = "http://localhost:12800"

# Chinese strings via [char] cast (PS 5.1 has no `u{XXXX} escape)
# -join 把数组元素连成一个字符串；[char]0x5927 把 Unicode 码点转成单个字符，绕开 PS 5.1 脚本编码的坑，拼出「大学物理」
$TopicTitle  = -join @([char]0x5927,[char]0x5b66,[char]0x7269,[char]0x7406)   # 大学物理

# 8 个领域子主题（中文名用 [char] 拼接，规避 PS5.1 编码坑）
# @( ... ) 是数组字面量；每个元素是 @{ 键 = 值 } 形式的 hashtable，用 Name 存子主题名、File 存对应文档名
$SubNames = @(
    # 第 1 项：牛顿力学 -> mechanics.md
    @{ Name = -join @([char]0x725b,[char]0x987f,[char]0x529b,[char]0x5b66);                                    File = "mechanics.md" },              # 牛顿力学
    # 第 2 项：热学 -> thermodynamics.md
    @{ Name = -join @([char]0x70ed,[char]0x5b66);                                                              File = "thermodynamics.md" },         # 热学
    # 第 3 项：电磁学 -> electromagnetism.md
    @{ Name = -join @([char]0x7535,[char]0x78c1,[char]0x5b66);                                                 File = "electromagnetism.md" },       # 电磁学
    # 第 4 项：振动与波 -> oscillations-and-waves.md
    @{ Name = -join @([char]0x632f,[char]0x52a8,[char]0x4e0e,[char]0x6ce2);                                    File = "oscillations-and-waves.md" }, # 振动与波
    # 第 5 项：波动光学 -> wave-optics.md
    @{ Name = -join @([char]0x6ce2,[char]0x52a8,[char]0x5149,[char]0x5b66);                                    File = "wave-optics.md" },            # 波动光学
    # 第 6 项：量子力学 -> quantum.md
    @{ Name = -join @([char]0x91cf,[char]0x5b50,[char]0x529b,[char]0x5b66);                                    File = "quantum.md" },                # 量子力学
    # 第 7 项：相对论 -> relativity.md
    @{ Name = -join @([char]0x76f8,[char]0x5bf9,[char]0x8bba);                                                 File = "relativity.md" },             # 相对论
    # 第 8 项：原子与原子核 -> atomic-and-nuclear.md（最后一项不写逗号）
    @{ Name = -join @([char]0x539f,[char]0x5b50,[char]0x4e0e,[char]0x539f,[char]0x5b50,[char]0x6838);          File = "atomic-and-nuclear.md" }      # 原子与原子核
# 数组字面量结束的右括号
)

# Script-wide vars
# $script: 前缀表示脚本作用域变量：在函数内部赋值后，其他函数也能读到，用来在步骤之间传递 topicId
$script:topicId = $null

# ============================================================================
# 定义函数 Clear-MySqlOldTopic：清空 MySQL 里的历史 demo 数据
function Clear-MySqlOldTopic {
    # 打印步骤标题，方便在长日志里定位
    Write-Host "[Step 1] Clear MySQL legacy t_demo_lychee ..." -ForegroundColor Cyan
    # 调外部命令 docker cp 把清洗 SQL 拷进容器；2>&1 合并错误流，| Out-Null 丢弃输出避免刷屏
    docker cp "$ProjectRoot\scripts\clean-mysql.sql" easygraph-mysql:/tmp/clean-mysql.sql 2>&1 | Out-Null
    # $LASTEXITCODE 保存上一条外部命令（docker）的退出码，-ne 0 即非零表示失败，throw 抛出异常
    if ($LASTEXITCODE -ne 0) { throw "docker cp failed" }
    # 先把当前错误处理偏好存起来，稍后要临时改掉再还原
    $oldPref = $ErrorActionPreference
    # 临时改成 Continue：docker exec 往 stderr 写内容时不会被当作致命错误中断脚本
    $ErrorActionPreference = "Continue"
    # 在 mysql 容器内执行客户端导入 SQL；< 是容器内 shell 的输入重定向
    docker exec easygraph-mysql sh -c "mysql -ueasygraph -pLightRAG2026mysql easygraph < /tmp/clean-mysql.sql 2>&1" | Out-Null
    # 立刻把退出码存进普通变量，防止后续语句把它覆盖
    $LAST = $LASTEXITCODE
    # 还原原来的错误处理偏好
    $ErrorActionPreference = $oldPref
    # 判断导入是否成功，失败就抛异常终止整个流程
    if ($LAST -ne 0) { throw "mysql cleanup failed" }
    # 输出清理结果，DarkGray 表示次要信息
    Write-Host "    -> cleared (topics=0, subs=0, files=0)" -ForegroundColor DarkGray
# 函数体结束
}

# ============================================================================
# 定义函数 New-UniversityPhysicsTopic：调用后端 API 新建「大学物理」主题
function New-UniversityPhysicsTopic {
    # 打印空行，让步骤之间视觉分隔
    Write-Host ""
    # 打印步骤标题；双引号里的 $TopicTitle 会被替换成实际主题名
    Write-Host "[Step 2] Create topic '$TopicTitle' (user_defined, no auto subs) ..." -ForegroundColor Cyan
    # 用 hashtable 组装请求体，三组键值分别表示标题、描述、子主题策略
    $body = @{
        # 主题标题
        title              = $TopicTitle
        # 主题描述：字符串用 + 拼接；策略 user_defined 表示子主题由本脚本自己建，不让 LLM 自动拆分
        description        = $TopicTitle + " knowledge graph demo (mechanics / thermodynamics / electromagnetism / oscillations & waves / wave optics / quantum / relativity / atomic & nuclear)"
        # 子主题策略：user_defined（用户自定义）
        sub_topic_strategy = "user_defined"
    # 哈希表闭合后用管道交给 ConvertTo-Json 序列化成 JSON，-Depth 4 允许 4 层嵌套
    } | ConvertTo-Json -Depth 4

    # 发 POST 请到 /api/topics 创建主题（原反引号续行已合并为一行，参数与顺序不变）
    $resp = Invoke-WebRequest -Uri "$BackendUrl/api/topics" -Method POST -ContentType "application/json; charset=utf-8" -Body $body -UseBasicParsing -TimeoutSec 120

    # 响应内容是 JSON 文本，用管道交给 ConvertFrom-Json 解析成对象
    $json = $resp.Content | ConvertFrom-Json
    # -not 取反：ok 为假说明业务失败
    if (-not $json.ok) {
        # $() 子表达式先把错误字段算出来，再插值进异常文本
        throw "Create topic failed: $($json.error)"
    # if 块结束
    }
    # 从响应里取出新主题 id，存进脚本作用域变量供后续步骤使用
    $script:topicId = $json.topic.id
    # 打印拿到的 topic_id
    Write-Host "    topic_id=$($script:topicId)" -ForegroundColor Green
    # return 把整个响应对象返回给调用方
    return $json
# 函数体结束
}

# ============================================================================
# 定义函数 New-DomainSubTopics：按 $SubNames 逐个创建 8 个子主题，返回「文件名 -> 子主题 id」映射
function New-DomainSubTopics {
    # 打印空行
    Write-Host ""
    # 打印步骤标题
    Write-Host "[Step 3] Create 8 domain sub_topics ..." -ForegroundColor Cyan
    # 空 hashtable 当字典用：键是文档文件名，值是子主题 id
    $map = @{}   # filename -> subTopicId
    # foreach 逐个遍历数组，$s 是当前元素（一个 hashtable）
    foreach ($s in $SubNames) {
        # 只取 name 字段构造请求体；ConvertTo-Json -Compress 输出不带换行的紧凑 JSON
        $body = @{ name = $s.Name } | ConvertTo-Json -Compress
        # POST 到 /api/topics/{topicId}/sub_topics 新建子主题（原反引号续行已合并为一行）
        $resp = Invoke-WebRequest -Uri "$BackendUrl/api/topics/$($script:topicId)/sub_topics" -Method POST -ContentType "application/json; charset=utf-8" -Body $body -UseBasicParsing -TimeoutSec 30
        # 把响应文本解析成对象
        $j = $resp.Content | ConvertFrom-Json
        # 创建失败就抛异常，异常信息里带上子主题名和后端错误码/信息
        if (-not $j.ok) { throw "Create sub_topic '$($s.Name)' failed: $($j.error)" }
        # 记录「文档文件名 -> 新建子主题 id」，后面上传文档时按文件名查 id
        $map[$s.File] = $j.sub_topic.id
        # 打印每个子主题的创建结果
        Write-Host "    + $($s.Name)  (id=$($j.sub_topic.id))" -ForegroundColor Green
    # foreach 循环体结束
    }
    # 把映射表返回给调用方
    return $map
# 函数体结束
}

# ============================================================================
# 定义函数 Upload-SampleDocuments：把 8 份 demo 文档分别上传到绑定的子主题
function Upload-SampleDocuments {
    # param 声明形参：hashtable 类型的「文件名 -> 子主题 id」映射
    param([hashtable]$FileToSub)
    # 打印空行
    Write-Host ""
    # 打印步骤标题
    Write-Host "[Step 4] Upload 8 sample documents (each tied to its domain sub_topic) ..." -ForegroundColor Cyan
    # 空数组收集每份文档上传后返回的 trackId（后端异步抽取任务 id）
    $trackIds = @()
    # 遍历 8 个子主题定义，$s.File 就是文档文件名
    foreach ($s in $SubNames) {
        # Join-Path 拼出文档在本机的完整路径
        $path = Join-Path $DemoDataDir $s.File
        # Test-Path 判断文件是否存在，-not 取反：不存在就提示并跳过
        if (-not (Test-Path $path)) {
            # 打印缺失的文件路径
            Write-Host "    missing file: $path" -ForegroundColor Red
            # continue 结束本轮循环，直接进入下一个文件
            continue
        # if 块结束
        }
        # 从映射表里取出该文件对应的子主题 id
        $subId = $FileToSub[$s.File]
        # [string]::IsNullOrEmpty 判断是否为空字符串或 $null
        if ([string]::IsNullOrEmpty($subId)) {
            # 没有绑定子主题就提示跳过，避免文档落到错误分类
            Write-Host "    no sub_topic mapped for $($s.File); skip" -ForegroundColor Yellow
            # 跳过本次循环
            continue
        # if 块结束
        }
        # 调同文件的 Do-Upload 函数真正上传，返回该文件的 trackId 数组
        $ids = Do-Upload $path $subId
        # += 把结果追加进总数组
        $trackIds += $ids
    # foreach 循环体结束
    }
    # 返回全部 trackId
    return $trackIds
# 函数体结束
}

# 定义函数 Do-Upload：手工拼 multipart/form-data 请求体，把单个文件 POST 给后端
function Do-Upload {
    # 形参：本地文件路径 + 目标子主题 id
    param([string]$Path, [string]$SubTopicId)
    # [IO.File]::ReadAllBytes 以二进制读入整个文件，避免文本编码转换污染内容
    $fileBytes = [IO.File]::ReadAllBytes($Path)
    # Split-Path -Leaf 只取路径最后一段，即文件名
    $fileName  = Split-Path $Path -Leaf
    # 生成随机 GUID 作为 multipart 的分隔符 boundary，保证与正文不冲突
    $boundary  = [System.Guid]::NewGuid().ToString()
    # 反引号转义：`r 回车、`n 换行，合起来是 CRLF
    $LF = "`r`n"
    # @( ... ) 构造 multipart 头部的若干文本行
    $bodyLines = @(
        # 第一行：分隔符 --boundary
        "--$boundary",
        # 声明表单字段名 files 和文件名；`" 是双引号字符串里的双引号转义
        "Content-Disposition: form-data; name=`"files`"; filename=`"$fileName`"",
        # 声明这段内容的 MIME 类型
        "Content-Type: text/markdown",
        # 一个空行，分隔 header 与 body
        ""
    # 头部行数组结束
    )
    # -join 用 CRLF 连接头部各行再补一个换行，然后 UTF-8 编码成字节数组
    $bodyBytes  = [System.Text.Encoding]::UTF8.GetBytes(($bodyLines -join $LF) + $LF)
    # 收尾分隔符 --boundary-- 表示 multipart 结束
    $trailer    = [System.Text.Encoding]::UTF8.GetBytes($LF + "--$boundary--$LF")
    # New-Object 创建内存流，用来把三段字节拼成一个完整请求体
    $payload    = New-Object 'System.IO.MemoryStream'
    # 写入头部字节：参数依次是缓冲区、起始偏移、长度
    $payload.Write($bodyBytes, 0, $bodyBytes.Length)
    # 写入文件原始字节
    $payload.Write($fileBytes, 0, $fileBytes.Length)
    # 写入收尾分隔符
    $payload.Write($trailer, 0, $trailer.Length)
    # 把流位置拨回 0，Invoke-WebRequest 从头发送
    $payload.Position = 0
    # try/catch：网络或解析异常时不中断整个脚本，只在 catch 里打印
    try {
        # POST 到上传接口（原反引号续行已合并为一行）；查询串带主题与子主题 id
        $resp = Invoke-WebRequest -Uri "$BackendUrl/api/upload?topicId=$($script:topicId)&subTopicId=$SubTopicId" -Method POST -ContentType "multipart/form-data; boundary=$boundary" -Body $payload -UseBasicParsing -TimeoutSec 120
        # 解析响应 JSON
        $json = $resp.Content | ConvertFrom-Json
        # ok 为真说明后端已受理
        if ($json.ok) {
            # 打印文件名与第一个 trackId（[0] 取数组首元素）
            Write-Host "    uploaded: $fileName (trackId=$($json.trackIds[0]))" -ForegroundColor Green
            # 返回 trackId 数组给调用方
            return $json.trackIds
        # 失败分支开始
        } else {
            # 打印后端返回的错误信息
            Write-Host "    upload failed: $($json.error)" -ForegroundColor Yellow
            # 返回空数组，调用方 += 时不会报错
            return @()
        # else 块结束
        }
    # catch 捕获异常；$_ 是当前错误记录对象
    } catch {
        # 打印异常详情，包含文件名便于定位
        Write-Host "    upload exception $fileName : $_" -ForegroundColor Red
        # 返回空数组
        return @()
    # catch 块结束
    }
# 函数体结束
}

# ============================================================================
# 定义函数 Wait-Ingest：轮询每个文档的抽取进度，直到全部终态或超时
function Wait-Ingest {
    # 形参：trackId 数组
    param([array]$TrackIds)
    # 打印空行
    Write-Host ""
    # 打印步骤标题；$($TrackIds.Count) 取数组长度
    Write-Host "[Step 5] Wait for LightRAG extraction of $($TrackIds.Count) docs ..." -ForegroundColor Cyan
    # 截止时间 = 当前时间 + 30 分钟（Get-Date 返回 DateTime，AddMinutes 返回新对象）
    $deadline = (Get-Date).AddMinutes(30)
    # 空 hashtable 记录已结束的 trackId（键存在即为 true）
    $finished = @{}
    # while：当前时间 -lt（小于）截止时间就继续轮询
    while ((Get-Date) -lt $deadline) {
        # 先假设本轮全部完成，发现未完成的再改成 false
        $allDone = $true
        # 逐个检查 trackId
        foreach ($tid in $TrackIds) {
            # 已完成的直接跳过本轮
            if ($finished[$tid]) { continue }
            # 单次查询可能抛异常，用 try/catch 兜住
            try {
                # GET 抽取进度接口（原反引号续行已合并为一行）
                $r = Invoke-WebRequest -Uri "$BackendUrl/api/ingest/$tid" -Method GET -UseBasicParsing -TimeoutSec 30
                # 解析响应
                $j = $r.Content | ConvertFrom-Json
                # 打印阶段、百分比、备注
                Write-Host "    [$tid] $($j.stage) ($($j.progress)%) $($j.note)" -ForegroundColor DarkGray
                # -or 表示“或”：done 与 failed 都算终态
                if ($j.stage -eq "done" -or $j.stage -eq "failed") {
                    # 记录该任务已结束
                    $finished[$tid] = $true
                # 尚未终态的分支
                } else {
                    # 本轮不算全部完成
                    $allDone = $false
                # else 块结束
                }
            # 查询失败时按未完成处理，下一轮重试
            } catch {
                # 标记本轮未完成
                $allDone = $false
            # catch 块结束
            }
        # foreach 结束
        }
        # 全部终态就跳出 while
        if ($allDone) { break }
        # 每轮睡眠 10 秒，降低后端压力
        Start-Sleep -Seconds 10
    # while 结束
    }
    # 完成数少于总数说明有任务在截止前没跑完
    if ($finished.Count -lt $TrackIds.Count) {
        # 打印未完成数量提醒
        Write-Host "    WARN: $($TrackIds.Count - $finished.Count) track(s) not finished before deadline" -ForegroundColor Yellow
    # if 块结束
    }
# 函数体结束
}

# ============================================================================
# 定义函数 Verify-State：核对文件列表与每个子主题的图数据统计
function Verify-State {
    # 打印空行
    Write-Host ""
    # 打印步骤标题
    Write-Host "[Step 6] Verify final state ..." -ForegroundColor Cyan
    # try 包住整段查询，失败只提示不中断
    try {
        # GET 该主题的文件列表（原反引号续行已合并为一行）
        $r = Invoke-WebRequest -Uri "$BackendUrl/api/files/$($script:topicId)" -Method GET -UseBasicParsing -TimeoutSec 30
        # 先解析 JSON 再取 files 数组
        $files = ($r.Content | ConvertFrom-Json).files
        # 打印文件总数
        Write-Host "    files count=$($files.Count)" -ForegroundColor Green
        # 逐个文件输出明细
        foreach ($f in $files) {
            # 依次打印文件名、状态、所属子主题名
            Write-Host "      - $($f.filename)  status=$($f.status)  sub=$($f.subTopicName)" -ForegroundColor DarkGray
        # foreach 结束
        }
    # 列表查询异常时只打黄色警告
    } catch { Write-Host "    list files failed: $_" -ForegroundColor Yellow }

    # 每个子主题的图数据（实体/关系/块）
    # 遍历 8 个子主题，逐个查统计
    foreach ($s in $SubNames) {
        # 每个子主题单独 try，一个失败不影响其他
        try {
            # 从脚本作用域的映射表里取该文档对应的子主题 id
            $subId = $script:fileToSub[$s.File]
            # GET insights 接口（原反引号续行已合并为一行），查询串带 subTopicId
            $r = Invoke-WebRequest -Uri "$BackendUrl/api/topics/$($script:topicId)/insights?subTopicId=$subId" -Method GET -UseBasicParsing -TimeoutSec 30
            # 解析响应
            $j = $r.Content | ConvertFrom-Json
            # 打印文档数、实体数、关系数、分块数
            Write-Host "    [$($s.Name)] docs=$($j.stats.docs) entities=$($j.stats.entities) relations=$($j.stats.relations) chunks=$($j.stats.chunks)" -ForegroundColor Green
        # 单个子主题查询失败只警告，继续下一个
        } catch { Write-Host "    [$($s.Name)] insights failed: $_" -ForegroundColor Yellow }
    # foreach 结束
    }
# 函数体结束
}

# ============================================================================
# 主干流程：依次调用上面的函数，任一步抛异常都会被外层 catch 接住
try {
    # Step 1：清空 MySQL 历史 demo 数据
    Clear-MySqlOldTopic
    # Step 2：创建主题；| Out-Null 丢弃返回值，这里只用函数内部写入的 $script:topicId
    New-UniversityPhysicsTopic | Out-Null

    # Step 3：创建 8 个子主题，拿到「文件名 -> 子主题 id」映射
    $fileToSub = New-DomainSubTopics
    # 存到脚本作用域，供 Verify-State 函数里读取
    $script:fileToSub = $fileToSub

    # Step 4：上传 8 份 demo 文档，收集 trackId
    $trackIds = Upload-SampleDocuments -FileToSub $fileToSub

    # 只有确实上传成功（数量 > 0）才需要等待抽取
    if ($trackIds.Count -gt 0) {
        # Step 5：轮询等待抽取完成
        Wait-Ingest -TrackIds $trackIds
    # if 块结束
    }
    # Step 6：最终状态校验
    Verify-State

    # 打印空行
    Write-Host ""
    # 打印分隔线（Cyan 青色）
    Write-Host "==============================================" -ForegroundColor Cyan
    # 成功横幅
    Write-Host " University physics demo topic built!" -ForegroundColor Green
    # 主题详情页地址，?/# 后面的路径由前端路由处理
    Write-Host " Topic view  : http://localhost:12800/#/topic/$($script:topicId)" -ForegroundColor Green
    # 图谱页地址
    Write-Host " Graph view : http://localhost:12800/#/graph?topicId=$($script:topicId)" -ForegroundColor Green
    # 问答页地址
    Write-Host " Question   : http://localhost:12800/#/query/chat?topicId=$($script:topicId)" -ForegroundColor Green
    # 收尾分隔线
    Write-Host "==============================================" -ForegroundColor Cyan
# 捕获主干流程抛出的任何异常
} catch {
    # 打印空行
    Write-Host ""
    # 打印异常消息；$_.Exception.Message 是错误摘要
    Write-Host "[FAIL] $($_.Exception.Message)" -ForegroundColor Red
    # 打印脚本调用栈，方便定位是哪一行出错
    Write-Host $_.ScriptStackTrace -ForegroundColor DarkRed
    # exit 1 结束脚本并返回失败码，让调用方/CI 能感知失败
    exit 1
# catch 块结束
}
