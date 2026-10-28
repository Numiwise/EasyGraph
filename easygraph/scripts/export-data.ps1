#requires -Version 5.1
# ============================================================================
# export-data.ps1 —— 从本地（源端）导出 V5 全套数据备份
# ============================================================================
# 用途：把本地开发环境的 V5 数据导出成一份可迁移的备份包，
#        供 scripts/migrate-data.sh 在目标端恢复。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\export-data.ps1 -OutDir ..\..\.migrate
#
# 导出内容：
#   mysql_easygraph.sql   MySQL 业务库（mysqldump 全量）
#   pg_lightrag.sql       PostgreSQL 的 LightRAG 库（pg_dump 单库）
#   qdrant_bk.tar.gz      Qdrant 向量库（storage 目录打包）
#   s3_bk.tar.gz          MinIO 原始文件（data 目录打包）
#   prompts.tar.gz        抽取提示词卷（entity_type/*.yml）
#   neo4j/nodes.csv       Neo4j 节点（由 export_neo4j_csv.py 生成）
#   neo4j/rels.csv        Neo4j 关系
#
# 【坑位提醒】
#   1. MySQL / PG 的 dump 必须用 cmd 的 > 重定向（见下）。
#      PowerShell 的 > 会把输出转成 UTF-16 并加 BOM，
#      目标端 import 时会因编码问题静默导入 0 行。
#   2. Neo4j 的 CSV 必须用 scripts\export_neo4j_csv.py 生成。
#      cypher-shell 直接输出 CSV 时，含换行的字段会破坏引号配对，
#      目标端 LOAD CSV 解析后字段错位（节点对得上但关系建不出来）。
#   3. dump 里带着 flyway_schema_history 表。若源端某条迁移是 failed 状态，
#      目标端 backend 会拒绝启动（Schema contains a failed migration）。
#      migrate-data.sh 导入后会校验，必要时手工把失败行标记为成功。
# ============================================================================

param(
    # 输出目录；默认是仓库根下的 .migrate
    [string]$OutDir = "",
    # Neo4j 密码（本地 .env 里那个）
    [string]$Neo4jPassword = "LightRAG2026neo4j",
    # Neo4j HTTP 地址（本地 compose 把 7474 映射到宿主 17476）
    [string]$Neo4jUri = "http://127.0.0.1:17476",
    # MySQL 业务账号
    [string]$MySqlUser = "easygraph",
    [string]$MySqlPassword = "LightRAG2026mysql"
)

$ErrorActionPreference = "Continue"

# ---- 路径 ----
$ScriptDir  = Split-Path -Parent $MyInvocation.MyCommand.Path
$EasyDir    = Split-Path -Parent $ScriptDir
$RepoDir    = Split-Path -Parent $EasyDir
if ([string]::IsNullOrEmpty($OutDir)) { $OutDir = Join-Path $RepoDir ".migrate" }
$NeoDir     = Join-Path $OutDir "neo4j"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
New-Item -ItemType Directory -Force -Path $NeoDir  | Out-Null

# python 命令是否存在（ES 与 Neo4j 的导出都要用它）
$py = Get-Command python -ErrorAction SilentlyContinue

function Step($msg) { Write-Output ""; Write-Output "########## $msg ##########" }

# ============================================================================
# 1. MySQL
# ============================================================================
Step "1. MySQL 业务库"
# 用 cmd 的重定向：二进制直通，不加 BOM、不转码
cmd /c "docker exec easygraph-mysql mysqldump -u$MySqlUser -p$MySqlPassword --single-transaction --routines --triggers easygraph > `"$OutDir\mysql_easygraph.sql`" 2>nul"
$sz = (Get-Item "$OutDir\mysql_easygraph.sql").Length
if ($sz -gt 1000) { Write-Output ("  OK {0:N1} MB" -f ($sz/1MB)) }
else { Write-Output "  FAIL dump 异常小，请检查" }

# ============================================================================
# 2. PostgreSQL（只导 lightrag 库，不要 dumpall —— 那会带上整个集群）
# ============================================================================
Step "2. PostgreSQL LightRAG 库"
cmd /c "docker exec easygraph-postgres pg_dump -U lightrag -d lightrag --clean --if-exists > `"$OutDir\pg_lightrag.sql`" 2>nul"
$sz = (Get-Item "$OutDir\pg_lightrag.sql").Length
if ($sz -gt 1000) { Write-Output ("  OK {0:N1} MB" -f ($sz/1MB)) }
else { Write-Output "  FAIL dump 异常小" }

# ============================================================================
# 3. Qdrant
# ============================================================================
Step "3. Qdrant 向量库"
docker exec easygraph-qdrant sh -c "tar czf /tmp/qdrant_bk.tar.gz -C /qdrant/storage ." 2>&1 | Out-Null
docker cp easygraph-qdrant:/tmp/qdrant_bk.tar.gz "$OutDir\qdrant_bk.tar.gz" 2>&1 | Out-Null
if (Test-Path "$OutDir\qdrant_bk.tar.gz") { Write-Output ("  OK {0:N1} MB" -f ((Get-Item "$OutDir\qdrant_bk.tar.gz").Length/1MB)) }

# ============================================================================
# 4. MinIO
# ============================================================================
Step "4. MinIO 原始文件"
docker exec easygraph-s3 sh -c "tar czf /tmp/s3_bk.tar.gz -C /data ." 2>&1 | Out-Null
docker cp easygraph-s3:/tmp/s3_bk.tar.gz "$OutDir\s3_bk.tar.gz" 2>&1 | Out-Null
if (Test-Path "$OutDir\s3_bk.tar.gz") { Write-Output ("  OK {0:N1} MB" -f ((Get-Item "$OutDir\s3_bk.tar.gz").Length/1MB)) }

# ============================================================================
# 5. 提示词卷
# ============================================================================
Step "5. 抽取提示词"
docker run --rm -v "easygraph_easygraph_prompts:/src:ro" -v "${OutDir}:/dst" alpine `
    tar czf /dst/prompts.tar.gz -C /src . 2>&1 | Out-Null
if (Test-Path "$OutDir\prompts.tar.gz") { Write-Output ("  OK {0:N1} MB" -f ((Get-Item "$OutDir\prompts.tar.gz").Length/1MB)) }

# ============================================================================
# 6. Elasticsearch 关键词索引
# ============================================================================
Step "6. Elasticsearch 索引（mapping + 全部文档）"
# 为什么单独导出：ES 索引是独立的一份数据，不在任何 SQL/图库里。
#   漏掉它，关键词检索会静默失效（图谱能看，但搜不到文档）。
if (-not $py) {
    Write-Output "  未找到 python，跳过 ES 导出"
} else {
    & python (Join-Path $ScriptDir "export_es_index.py") "http://127.0.0.1:19200" "lightrag-doc-files" (Join-Path $OutDir "es") 2>&1 | ForEach-Object { Write-Output "  $_" }
}

# ============================================================================
# 7. Neo4j CSV
# ============================================================================
Step "7. Neo4j 图数据（走 HTTP API + Python 清洗）"
if (-not $py) {
    Write-Output "  未找到 python，跳过 Neo4j 导出"
} else {
    & python (Join-Path $ScriptDir "export_neo4j_csv.py") $Neo4jUri "neo4j" $Neo4jPassword $NeoDir 2>&1 | ForEach-Object { Write-Output "  $_" }
    # 把导入用的 Cypher 脚本一起拷过去
    Copy-Item (Join-Path $ScriptDir "neo4j\import_nodes.cypher") $NeoDir -Force
    Copy-Item (Join-Path $ScriptDir "neo4j\import_rels.cypher")  $NeoDir -Force
}

# ============================================================================
# 8. 汇总
# ============================================================================
Step "导出汇总"
Get-ChildItem $OutDir -Recurse -File | ForEach-Object {
    Write-Output ("  {0,-30} {1,8:N2} MB" -f $_.Name, ($_.Length/1MB))
}
$total = (Get-ChildItem $OutDir -Recurse -File | Measure-Object Length -Sum).Sum
Write-Output ("  {0,-30} {1,8:N2} MB" -f "合计", ($total/1MB))
Write-Output ""
Write-Output "下一步：把整个目录传到目标端，然后执行"
Write-Output "  bash scripts/migrate-data.sh <该目录>"
