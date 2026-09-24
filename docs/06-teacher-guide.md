# v3.0 教师使用指南

本文档面向**非程序员的教师**，说明如何使用本系统做自己的教学专题。
（开发者请看 `01-architecture.md`、`02-deploy.md`）

---

## 1. 第一次启动

按 `02-deploy.md` 跑通整套系统后，浏览器打开 `http://localhost:5006`。

第一次进入会看到 v2.0 的 7 个**示例专题**（妃子笑荔枝文化图谱），用作演示。
v3.0 让教师可以创建**任意新专题**，与示例隔离。

---

## 2. 创建一个新专题

点首页的"📚 新建专题"按钮（或直接访问 `/#/init`），进入**三步向导**：

### 步骤 1：基本信息

- **专题名**：例如 "茶文化"、"红楼梦"、"三星堆"。中文、数字、英文都行，建议 8 字以内。
- **维度数**：把这个专题切分成几个方面来组织。例如：
  - 茶文化：**6 维**（茶人、茶马古道、品种、历史典故、岭南文化、现代产业）
  - 红楼梦：**4 维**（人物、情节、诗词、考证）
  - 三星堆：**4 维**（青铜器、玉石器、金器、文化）
- 选 4 / 6 / 8 或自定义（不限上限，但建议 4-8 维资料才够）。

点"下一步：配置维度"。

### 步骤 2：维度配置

为每个维度起个标题（可选，留空则用"维度 N"）。

**关键**：把要喂给这个维度的 .md 文件**多选拖入**。文件会上传到后端，
用 sha256 查重（重复上传会自动跳过），推到 LightRAG 实例抽取实体关系。

> 注意：v3.0 只接受 .md 文件，不接受 .zip / .pdf / .docx。
> 这是为了保证 LightRAG 抽取质量。如果资料是 PDF，请先转 markdown。

文件上传完毕后点"开始构建图谱"。

### 步骤 3：建图完成

后端会生成 `data/topics/<id>/build.sh`（含 N+1 条 docker run 命令）。
**这一步需要教师在宿主机手动执行**：

```bash
bash data/topics/<id>/build.sh
```

执行后，N+1 个 LightRAG 容器会启动，每个占用一个独立端口。
前端每 3 秒轮询 `/api/topics/{id}/build/status`，当所有实例的 `/health` 都返回 healthy 后，
状态自动转为"已就绪"，并自动触发：

- k-core 剪裁（默认 k=2，删除离散节点）
- LLM 反向归纳卡片元数据（自动生成每个维度的 name/badge/color/desc）

进入首页即可看到新专题的卡片。

---

## 3. 追加资料

回到 `/#/init/<id>/dims`，给指定维度上传新的 .md 文件。系统会：

1. 算 sha256，与该专题该维度已上传的对比
2. 重复的自动跳过
3. 新的推到该维度的 LightRAG 实例
4. **仅重启该维度的 LightRAG 实例**（其他维度不受影响）

---

## 4. 删除专题

在专题详情页点"删除专题"。系统会：

1. 标记 Neo4j `TopicMeta.status='deleted'`，记录 deletedAt
2. 把专题目录移到 `data/topics/.trash/<id>/`（30 天保留）
3. 停止该专题的所有 LightRAG 容器

### 回收站（30 天内可恢复）

`http://localhost:5006/#/init/trash` 可以看到所有软删除的专题，点击"恢复"即可。
超过 30 天的专题会被后台任务清理（rmtree）。

---

## 5. 常见问题

### Q: 端口被占用？

`build.sh` 自动避让 v2.0 老实例占用的 9621-9627，新专题从 9628+ 开始。
如果还有冲突，请编辑 `backend/services/topics.py` 的 `V2_LEGACY_PORTS`。

### Q: 想自定义实体类型（如"将军"对"人物"）？

在 `data/prompts/entity_type/<你的专题>.yml` 写 schema，然后在 `docker-compose.yml`
的 lightrag 实例 environment 里设 `ENTITY_TYPE_PROMPT_FILE=<你的专题>.yml`。

### Q: 怎么改 LLM 模型？

编辑 `nginx-webviz.conf` 的 `/llm/` 反代部分（默认 SiliconFlow DeepSeek-V3）。
LLM 反向归纳也用同一模型。

### Q: 文件上传后多久能查？

推 LightRAG 后，**LightRAG 需要几分钟到几十分钟抽取实体关系**（取决于文件大小和 LLM 速度）。
前端会显示实时状态。

---

## 6. 整体架构（教师视角）

```
教师浏览器（http://localhost:5006）
   ↓ 同源 /api/*（由 nginx 反代）
nginx（容器）
   ↓ 注入 X-Bridge-Token
api-bridge（FastAPI，端口 9630）
   ├── 写 Neo4j-display（标签 + 元数据）
   └── 调 LightRAG HTTP API（推 .md 文本）
        ↓
      每个专题 N+1 个 LightRAG 容器（写 Neo4j + Qdrant）
```

数据流向：

- 教师上传 .md → api-bridge → LightRAG → Neo4j（写入库）+ Qdrant
- Neo4j 展示库 = LightRAG 直写的 Neo4j 的**复制 + 剪裁**（k-core）
- LLM 反向归纳 = api-bridge 调 nginx /llm/ 反代写 DimMeta 节点

---

## 7. 何时需要找开发者帮忙？

- 想接入 SSO / 用户登录（v3.0 是单机本地部署，没做认证）
- 想用 GPU 跑本地 embedding（v3.0 用云端 embedding，可改 `EMBEDDING_BINDING`）
- 想跨机器部署（v3.0 是单机部署，端口和 LightRAG 实例都假设在同一台）
- 想要教师隔离（多教师互不干扰）

其他场景（专题管理、文件上传、图谱浏览、问答）教师都可以自己完成。