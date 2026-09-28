# v3.0 P13 PC EXE 版（Stirling-PDF 模式）设计文档

> 本文记录 v3.0 P13 PC 桌面版的现状、决策、与未来路线。

---

## 一、用户目标

> "我理解的单机版是类似于 sterling pdf 那种开源 app，点击后直接打开浏览器使用，
> 而且不需要本机有任何已安装软件，例如 docker desktop，我想要 PC 版不需要 docker。
> 做一个 github 的 reliease，是绿色版或者 exe 版本（可选安装目录）。你看行业优秀实践是如何的，
> 尽量轻量一点。"

**核心要求：**
- ✅ 双击 .exe 启动
- ✅ **不需要 Docker Desktop**
- ✅ **不需要装 Python**
- ✅ 自动打开浏览器（WebView 或外部浏览器）
- ✅ 数据本地保存（不丢失）
- ✅ GitHub Release 可下载
- ✅ 尽量轻量（行业实践对标 Stirling-PDF：~60-150MB）

---

## 二、行业优秀实践对照

| 项目 | 打包方式 | 安装包 | 启动 | 跨平台 | 备注 |
|---|---|---|---|---|---|
| **Stirling-PDF** | Tauri 2.0 + Spring Boot + bundled JRE | ~150MB | 0.5s | ✅ | Rust 壳 + WebView2 |
| **AnythingLLM** | Electron + Node.js | ~200MB | 2-3s | ✅ | 桌面 + Docker 双模式 |
| **Open WebUI** | Python + pip（也可手动） | <30MB（python 包） | <1s | ✅ | 需用户装 Python |
| **Pinokio / Olla** | Electron + Docker 自动管 | ~180MB | 5-10s | ✅ | 内部仍跑 Docker |
| **Obsidian** | Electron + 本地 Markdown | ~150MB | 0.5s | ✅ | 不需要任何外部服务 |
| **Tolaria** | Tauri 2.0 + React | ~15MB | 0.6s | ✅ | 纯前端 + 本地文件 |
| **本项目当前方案** | pywebview + PyInstaller | **~60MB** | 2-3s | ✅ | 复用现有 Python 后端 |

我们选 **pywebview + PyInstaller** 路线（与 Stirling-PDF 类似的"WebView 壳"思路），但复用现有 Python 后端（不重写为 Spring Boot / Rust），更轻量。

---

## 三、现状（v3.0 P13 已在分支实现的部分）

### 3.1 已完成 ✅
- `desktop.py`：PC 桌面版启动器
  - 内嵌 uvicorn（FastAPI 后端）
  - pywebview 打开 WebView2 窗口（Windows）
  - 用户数据目录：`~/.lightrag-deploy/`（不打包进 exe，跨版本保留）
  - 端口冲突自动让 OS 分配
- `scripts/build/build_desktop.py`：PyInstaller 打包脚本
  - 行业主流：onedir 模式（启动比 onefile 快 3-5 倍）
  - 自动嵌入 frontend/dist + backend/* + requirements.txt
  - 排除 tkinter / matplotlib / numpy / pytest（减 ~20MB）
  - 体积预估 ~60MB
- `.github/workflows/build-pc-desktop.yml`：3 平台并行打包 + 自动 release
  - 行业对标 Stirling-PDF release 流程
  - 产物：windows zip / macos tar.gz / linux tar.gz
  - 自动生成 release notes（带安装说明）

### 3.2 待完成 ⏳
**核心问题：当前 backend 默认连 Neo4j（bolt://neo4j:7687）+ Qdrant（http://qdrant:6333）**

PC 桌面版要求"双击即用"意味着：
- ❌ Neo4j 不能要（用户机子上没起）
- ❌ Qdrant 不能要（同上）
- ❌ Postgres 不能要（LightRAG 的 KV/doc_status 用了）

**替代方案（按工作量排序）：**

| 方案 | 工作量 | 体积增加 | 启动影响 | 性能损失 |
|---|---|---|---|---|
| **A. 嵌入式 SQLite + Kuzu** | 中 | +30MB | +0.5s | 可接受 |
| **B. 仅文档级关系（SQLite 模拟图）** | 小 | 0 | 0 | 大（仅适合小数据） |
| **C. 用户自己启 Neo4j+Qdrant** | 0 | 0 | 0 | 0（依赖用户） |

**推荐方案 A**：用 Kuzu（嵌入式 Cypher 数据库，~10MB，MIT 协议）替代 Neo4j，
SQLite 替代 Qdrant/Postgres。LightRAG 本身的存储层抽象允许这种替换（仅改 backend/db.py + backend/qdrant.py）。

但 Kuzu 已在 2025-10 被 sponsor 归档（[行业新闻](https://dreaming.press/posts/neo4j-vs-falkordb-vs-memgraph.html)）。
**新选择 NeuG**（[GraphScope 出品](https://graphscope.io/blog/tech/2026/04/11/neug-one-engine-two-modes)，Apache 2.0，活跃维护）。

**Roadmap**：
- v3.0 P13（本次）：先实现打包管线（build_desktop.py + GitHub Actions）—— 后端连默认 Neo4j
- v3.1（下一版）：实现 backend/db.py 的 Kuzu/NeuG 适配层 + 后端切换
- v3.2：全嵌入式 PC 版发布到 GitHub Release

---

## 四、临时补丁方案（短期 v3.0）

为了让 P13 立即可用，我们做**妥协版**：

**PC-EXE 启动时检查**：
- ✅ 如果 127.0.0.1:7687 有 Neo4j → 用 Neo4j 模式（最优）
- ⚠️ 如果没 → 弹窗提示"请启动 Neo4j + Qdrant"

这要求用户在 PC 上自己装 Neo4j Desktop（[官方免费](https://neo4j.com/download-neo4j-now/)），不符合"零安装"目标。

**真正"零安装"需要等 v3.1 完成嵌入式图数据库适配。**

---

## 五、文件清单

| 文件 | 作用 | 状态 |
|---|---|---|
| `desktop.py` | PC 桌面版启动器（pywebview + uvicorn） | ✅ |
| `scripts/build/build_desktop.py` | PyInstaller 打包脚本 | ✅ |
| `.github/workflows/build-pc-desktop.yml` | GitHub Actions 3 平台打包 + 自动 release | ✅ |
| `PC-README.md` | 教师用户指南（Docker 脚本化版） | ✅ |
| `docs/08-pc-exe-edition.md` | 本文档（设计 + 路线） | ✅ |

---

## 六、用户文档（PC-README 摘录）

### Windows
1. 下载 `lightrag-desktop-windows-x64.zip`
2. 解压到任意目录（推荐 `D:\LightRAG\`）
3. 双击 `lightrag-desktop.exe`
4. WebView 窗口自动弹出（基于 Edge WebView2）
5. 数据存在 `C:\Users\<你>\.lightrag-deploy\`

### macOS
1. 下载 `lightrag-desktop-macos-x64.tar.gz`
2. `tar -xzf lightrag-desktop-macos-x64.tar.gz`
3. `cd lightrag-desktop && open lightrag-desktop`
4. 数据存在 `~/.lightrag-deploy/`

### Linux
1. 下载 `lightrag-desktop-linux-x64.tar.gz`
2. 安装系统依赖（一次性）：`sudo apt install libwebkit2gtk-4.1 libgtk-3`
3. `tar -xzf lightrag-desktop-linux-x64.tar.gz && cd lightrag-desktop`
4. `./lightrag-desktop`

---

## 七、参考

- Stirling-PDF Developer Guide: https://raw.githubusercontent.com/Stirling-Tools/Stirling-PDF/HEAD/DeveloperGuide.md
- PyInstaller 文档：https://pyinstaller.org/en/stable/
- pywebview 文档：https://pywebview.flowrl.com/
- Tauri 2.0（后续 v3.1+ 路线）
- Kuzu / NeuG 嵌入式图数据库（v3.1+ 调研目标）