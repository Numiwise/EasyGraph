# 上线自检清单 —— 部署后逐条打勾

> **目的**：部署完成后，按本清单逐条验证。每条 1~2 条命令 + 预期结果。
> 用时约 **10 分钟**。

---

## 1. 服务健康（3 条必过）

```powershell
# 1.1 LightRAG
curl http://localhost:19621/health
# 预期：{"status":"ok", ...}

# 1.2 LLM 服务
curl http://localhost:18000/llm/health
# 预期：{"status":"ok","llm_ready":true,"lightrag_ready":true,...}

# 1.3 全部容器
docker ps --format "table {{.Names}}\t{{.Status}}" | Select-String "easygraph-"
# 预期：11 个容器全 Up/healthy
```

## 2. 单 LightRAG + 一张大图（2 条）

```powershell
# 2.1 Neo4j 里只有一个 workspace 数据库
docker exec easygraph-neo4j cypher-shell -u neo4j -p LightRAG2026neo4j "SHOW DATABASES"
# 预期：只有 neo4j + system + 一张 "all_topics"（不是 7 个 时代 workspace）

# 2.2 LLM 服务发现能建 LightRAG 实例
docker logs easygraph-llm-service 2>&1 | Select-String "lightrag"
# 预期：启动时打印 ready=True（无 stack trace）
```

## 3. Java 壳"主题-存储"映射（3 条）

```powershell
# 3.1 创建大学物理主题
$body = @{title="大学物理";description="测试"} | ConvertTo-Json
Invoke-RestMethod -Method POST -Uri "http://localhost:12800/api/topics" -Body $body -ContentType "application/json"
# 预期：返 ok=true，topic.id 是新 UUID

# 3.2 确认业务表都在（Flyway V1~V10）
docker exec easygraph-mysql mysql -ueasygraph -pLightRAG2026mysql easygraph -e "SHOW TABLES"
# 预期：topic / sub_topic / topic_file / ingest_track / conversation / message / pipeline_run / service_log / qa_trace

# 3.3 查主题统计
$tid = "把上一步的 topic id 填这"
Invoke-RestMethod -Uri "http://localhost:12800/api/topics/$tid/stats"
# 预期：返 topicId + stats 对象（fileCount / entityCount 等）
```

## 4. 抽取管线 + 图检索（端到端最关键）

```powershell
# 4.1 上传 3 篇 demo 文档（通过 UI 更直观）
#    或 curl：multipart/form-data 到 /api/docs/upload?topicId=$tid
#    响应里的 runId 用来查进度

# 4.2 看管线进度
Invoke-RestMethod -Uri "http://localhost:12800/api/pipeline/$runId"
# 预期：status 从 queued → running → done，stage 依次为
#       uploading → cleaning_old → reading → activating_prompt → extracting → tagging → indexing → done
#       /api/pipeline/queue 的 queueSizes.extract 应逐步归零

# 4.3 提问（流式）
$body = @{question="牛顿第二定律"; mode="mix"} | ConvertTo-Json
Invoke-RestMethod -Method POST -Uri "http://localhost:12800/api/chat/stream?topicId=$tid" -Body $body
# 预期：NDJSON 流式返回 AI 答案 + 右侧 evidence 子图
```

## 5. 抽取提示词热加载（不重启容器）

```powershell
# 5.1 记下当前启动时间
docker inspect --format='{{.State.StartedAt}}' easygraph-lightrag

# 5.2 在主题里改提示词（UI 或直接改 topic.prompt_template），再上传新文档触发抽取
#     抽取前壳会把模板 + 素材填成 {PROMPT_DIR}/entity_type/all_topics.yml

# 5.3 确认 lightrag 容器没重启
docker inspect --format='{{.State.StartedAt}}' easygraph-lightrag
# 预期：与 5.1 一致（容器没动）

# 5.4 确认激活文件已更新
docker exec easygraph-lightrag cat /var/lightrag/prompts/entity_type/all_topics.yml
# 预期：内容是当前主题填充后的提示词
```

## 6. 多主题隔离（label 切片）

```powershell
# 6.1 创建第二个主题
$body = @{title="大学化学"} | ConvertTo-Json
$tid2 = (Invoke-RestMethod -Method POST -Uri "http://localhost:12800/api/topics" -Body $body -ContentType "application/json").topic.id

# 6.2 上传几篇化学文档

# 6.3 分别查两个主题的子图
Invoke-RestMethod -Uri "http://localhost:12800/api/topics/$tid/graph/subgraph"
Invoke-RestMethod -Uri "http://localhost:12800/api/topics/$tid2/graph/subgraph"
# 预期：两个子图节点集合不重叠（靠 Neo4j label topic_<id> 切片）
```

## 7. 证据子图右侧渲染

```powershell
# 7.1 进 /query/chat 问一个问题
# 7.2 看右侧 SVG 子图
# 预期：节点（彩色圆） + 连线（带类型标签） + 实体名 + 类型
# 7.3 答案应引用具体 chunk，chunk 可在 /api/chunks/{chunkId}/detail 查原文
```

## 8. 管线进度可视化

```powershell
# 8.1 上传一篇较大文档（demo 中最长的 quantum.md）
# 8.2 前端 PipelineSteps.vue 应实时跳：
#     uploading(10) → cleaning_old(15) → reading(30) → activating_prompt(40)
#     → extracting(80) → tagging(90) → indexing(95) → done(100)
# 8.3 看后端 worker 日志
docker logs easygraph-backend --tail=30 | Select-String "PipelineWorker"
# 预期：看到任务取出、阶段推进、ack 的记录
```

## 9. .env 校验（防止 key 错配）

```powershell
# 9.1 .env 与仓库根 .env.example 的 key 对齐（模板只有一份，在项目根）
$envKeys = (Get-Content "..\.env" | Where-Object { $_ -match "^[A-Z0-9_]+=" }) | ForEach-Object { ($_ -split "=", 2)[0] }
$exKeys  = (Get-Content "..\.env.example" | Where-Object { $_ -match "^[A-Z0-9_]+=" }) | ForEach-Object { ($_ -split "=", 2)[0] }
$missing = $envKeys | Where-Object { $_ -notin $exKeys }
$extras  = $exKeys  | Where-Object { $_ -notin $envKeys }
Write-Host "  missing in template: $($missing -join ', ')"
Write-Host "  extra in template:   $($extras -join ', ')"
# 预期：
#   missing in template 必须为空 —— 否则 .env 用了模板里没记录的新变量，别人复制模板会漏配
#   extra in template 允许非空 —— 模板额外列了 compose 有默认值的项（MYSQL_* / S3_* / RABBITMQ_* 等）

# 9.2 真实 key 校验（敏感操作，小心泄露）
docker exec easygraph-llm-service env | Select-String "LLM_API_KEY"
# 预期：能看到你 .env 里的真 key（不是 "sk-placeholder"）
```

## 10. 故障速查

| 现象 | 排查命令 |
|---|---|
| 后端 502 找不到 llm-service | `docker logs easygraph-backend` 看启动顺序；`docker inspect easygraph-llm-service` 看是否在同一网络 |
| LLM 服务一直 unhealthy | `docker logs easygraph-llm-service`：多半是 `pip install` 失败（PyPI 不通） |
| 抽取一直停在排队 | `curl http://localhost:12800/api/pipeline/queue` 看 `queueSizes.extract`；`docker logs easygraph-backend \| Select-String PipelineWorker` 看 worker 是否在消费 |
| `processingSizes` 长期 > 0 | worker 卡在某阶段；看 `pipeline_run.stages_json` 最后一条 stage |
| 抽取进度不推进 | `docker logs easygraph-lightrag --tail=50`：抽取向来是 1-2 分钟起步；再确认 LLM key 有效 |
| Neo4j Browser 看不到图 | 浏览器连 `bolt://localhost:17689`，账号见 `.env` |
| 提问后右侧子图空 | 确认问答 mode 不是 `pure-llm` / `bypass`；这两个模式不做图检索 |
