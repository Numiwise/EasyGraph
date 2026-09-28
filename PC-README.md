# LightRAG 教学知识图谱 · PC 版（两种形态）

> 让非程序员的教师在 Windows / macOS / Linux PC 上"双击即用"，免去服务器部署。

---

## ⭐ 形态 1：PC-EXE 绿色版（推荐，**不依赖 Docker / 不依赖 Python**）

> 行业对标 Stirling-PDF：双击 .exe 自动用系统 WebView 打开界面，~60MB。
> GitHub Release 下载：`lightrag-desktop-windows-x64.zip` / `macos-x64.tar.gz` / `linux-x64.tar.gz`

| 系统 | 下载 | 启动 | 数据位置 |
|---|---|---|---|
| Windows 10/11 | `lightrag-desktop-windows-x64.zip` | 双击 `lightrag-desktop.exe` | `C:\Users\<你>\.lightrag-deploy\` |
| macOS 11+ | `lightrag-desktop-macos-x64.tar.gz` | 双击 `lightrag-desktop` | `~/.lightrag-deploy/` |
| Linux x64 | `lightrag-desktop-linux-x64.tar.gz` | `./lightrag-desktop` | `~/.lightrag-deploy/` |

**前置条件（PC-EXE 版）：**
- Windows 10 1909+ / Windows 11（自带 Edge WebView2 Runtime）
- macOS 11+（自带 WebKit）
- Linux：`sudo apt install libwebkit2gtk-4.1 libgtk-3`

**目前状态（v3.0 P13）：**
- ✅ 打包管线就绪（PyInstaller + pywebview，体积 ~60MB）
- ✅ GitHub Actions 3 平台打包就绪
- ⚠️ **需要 Neo4j + Qdrant**（v3.0 后端依赖）

详细：[docs/08-pc-exe-edition.md](docs/08-pc-exe-edition.md) — 现状 + 路线图。

---

## ⭐ 形态 2：PC 单机版（Docker Desktop + 启动脚本）

> 兼容性最好，但要求用户装 Docker Desktop。适合已经有 Docker 的教师。

## 一、PC 单机版 vs 服务器版

| | 服务器版（Docker Compose） | PC 单机版 |
|---|---|---|
| 部署位置 | 云服务器 / 局域网服务器 | 教师自己的 PC |
| 谁来部署 | 程序员 / IT 管理员 | 教师自己 |
| 适合场景 | 团队 / 班级共享访问 | 个人备课 / 本机使用 |
| 数据位置 | 服务器磁盘 | 教师笔记本磁盘 |
| 启动方式 | `docker compose up -d`（终端命令） | **双击 PC-START.bat** |
| 关闭方式 | `docker compose down` | **双击 PC-STOP.bat** |

我们的方案：**PC 单机版 = 服务器版 + 一键启动脚本**（不重新打包），
数据库（Neo4j / Qdrant / Postgres）和 LightRAG 容器都跑在 PC 上的 Docker Desktop 里。

---

## 二、前置条件（一次性）

### 1) 安装 Docker Desktop

| 操作系统 | 下载地址 |
|---|---|
| Windows | https://www.docker.com/products/docker-desktop/ |
| macOS (Intel) | 同上（选 macOS Apple Silicon / Intel 按需） |
| Linux (Ubuntu) | `sudo apt install docker.io docker-compose-plugin` |

> Windows 上安装后会提示"启用 WSL 2 后端"，跟着提示走就行。

### 2) 安装 Python 3.10+

仅 PC-START.bat 内部调用 `python scripts/pc/start.py` 用。
- Windows: https://www.python.org/downloads/ （**勾选 Add Python to PATH**）
- macOS: `brew install python3`
- Linux: `sudo apt install python3`

### 3) 启动 Docker Desktop

- Windows: 开始菜单 → 搜索 Docker Desktop → 双击启动
  - **等托盘图标变绿**（绿 = 引擎就绪）
- macOS: Applications → Docker → 双击启动
- Linux: `sudo systemctl start docker`

---

## 三、首次使用

### 第 1 步：双击 `PC-START.bat`

它会做：
1. 检查 Docker Desktop 是否在运行
2. 检查 5006 端口是否被占用（被占用 → 提示已在运行）
3. `docker compose up -d` 启动整套 LightRAG
4. 等待 webviz 健康（最长 90s）
5. **自动打开浏览器**到 `http://localhost:5006/`

### 第 2 步：填写 LLM 设置（首次）

浏览器打开后，点击右上角 **⚙ 设置**：

1. 选择你的 LLM 服务（如 SiliconFlow / OpenAI / DeepSeek / 智谱）
2. 填入 `Base URL` + `模型名` + `API Key`
3. 点击 **测试连通**（实际发请求到 LLM 服务）
4. 显示 ✓ 后点击 **保存配置**

> API Key 填入后立刻用 Fernet 加密存储到 `config/settings.enc.json`。
> 通连后默认显示为掩码（`ENC:****xxxx`），需要明文时点"显示完整"按钮（30s 后自动重新掩码）。

### 第 3 步：创建你的第一个专题

回到首页（点击"首页"）→ 点击 **📚 新建专题**：

1. 填专题名（如"茶文化"）
2. 选维度数（4 / 6 / 8 / 自定义）
4. 为每个维度上传 `.md` 资料
5. 启动构建 → 在宿主机执行 `data/topics/<id>/build.sh`
6. 等容器起来 → 回到首页就能用图谱 + 问答

### 第 4 步：日常使用

- **开始**：双击 `PC-START.bat`
- **结束**：双击 `PC-STOP.bat`
- 数据保留：所有 Neo4j/Qdrant/Postgres 数据都在 Docker volumes 里，下次启动还在

---

## 四、文件说明

```
lightrag-deploy/
├── PC-START.bat         ← 👉 教师双击这个启动
├── PC-START.sh          ← macOS/Linux 启动
├── PC-STOP.bat          ← 双击关闭
├── PC-STOP.sh           ← macOS/Linux 关闭
├── PC-README.md         ← 你正在读的文档
├── docker-compose.yml   ← 启动清单
└── scripts/pc/
    ├── start.py         ← Python 启动逻辑（被 .bat 调用）
    └── stop.py          ← Python 停止逻辑（被 .bat 调用）
```

---

## 五、故障排查

| 现象 | 原因 | 处理 |
|---|---|---|
| 双击 PC-START.bat 闪退 | Python 未安装或未加入 PATH | 重装 Python 时勾选"Add Python to PATH" |
| "Docker Desktop 未运行" | Docker 没启动 / 托盘没变绿 | 启动 Docker Desktop 等 30s 再试 |
| "端口 5006 已被占用" | 服务已在运行 | 直接访问 http://localhost:5006/ |
| 浏览器打开是空白页 | webviz 还在启动 | 刷新浏览器（最多 90s） |
| 浏览器打不开 / 提示连接被拒 | 容器没起来 | `docker compose ps` 看状态；`docker compose logs -f webviz` 看日志 |
| LLM 测试连通失败 | API key 错 / 网络不通 | 检查 key + base URL；测试 `curl https://.../models` 看通不通 |
| 关闭后数据丢了 | 用了 `--purge` | 不要轻易用 `--purge`；普通 stop 保留数据 |
| 想彻底重置 | 数据混乱想重来 | `docker compose down -v`（v = 删除 volumes，会清数据） |

### 命令行版（程序员友好）

不用 .bat 也行，直接：
```bash
cd lightrag-deploy
python3 scripts/pc/start.py            # 启动
python3 scripts/pc/start.py --no-browser  # 不开浏览器
python3 scripts/pc/stop.py             # 软停
python3 scripts/pc/stop.py --purge      # 完全清理
```

---

## 六、设计决策

### 为什么用 Docker Desktop 而不是 Tauri / Electron 打包？

| 方案 | 安装包大小 | 启动速度 | 内存占用 | 维护成本 |
|---|---|---|---|---|
| 当前方案（Docker Desktop + 脚本） | Docker Desktop 1GB（一次性下载） | 30-60s | 3-5 GB | 低（只写脚本） |
| Tauri 2.0 + Rust | ~8 MB（不含数据库） | 0.5s | 60 MB | **极高**（要 Rust 重写 api-bridge） |
| Electron + JS | ~150 MB | 2-3s | 250 MB | **高**（要重写后端） |

我们选 Docker Desktop 路线：
- ✅ **教师用熟悉的工具**：浏览器
- ✅ **数据库现成 100% 复用**：Neo4j / Qdrant / Postgres 已经在 docker 里
- ✅ **不需要重写后端**：v2.0 → v3.0 的 1823 行新代码全部继续工作
- ⚠️ 启动慢一些（30-60s）：教师接受这个延迟
- ⚠️ 需要装 Docker Desktop：一次性投入

**后续**：v3.1+ 可考虑用 Tauri 2.0 做真正的绿色版（不依赖 Docker），但那需要把 Neo4j/Qdrant 换成嵌入式数据库（SQLite + LanceDB），工作量巨大。**P12 优先解决"教师能用"，Tauri 留作远期**。

---

## 七、数据备份

数据存在 Docker volumes 里：
```bash
docker volume ls                              # 列出所有 volume
docker run --rm -v lightrag-deploy_neo4j-data:/data -v $(pwd):/backup alpine \
    tar czf /backup/neo4j-$(date +%Y%m%d).tar.gz /data
```

或者直接备份整个 `data/` 目录（包含专题 .md + 生成的 build.sh）：

```bash
# Windows
xcopy data D:\backups\lightrag-data\ /E /I

# Linux/Mac
rsync -av data/ ~/backups/lightrag-data/
```

> API Key 在 `config/settings.enc.json`，主密钥在 `~/.lightrag/fernet.key`（或 `.fernet_key`）。
> 备份时**两个都要备份**，丢了任何一个 = 加密的 API Key 永久丢失。