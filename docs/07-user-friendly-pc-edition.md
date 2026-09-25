# v3.0 用户友好 + PC 单机版设计文档

> 本文档记录 v3.0 P12（用户友好 / PC 单机版）的设计决策与实施路径。
> 面向非程序员的教师：能自己用、能自己部署、不用问程序员。

---

## 一、LLM / Embedding 设置页（用户友好）

### 1.1 设计目标

让普通教师能：
1. 不用看代码就能填 LLM provider / model / API key / base URL
2. 填完立刻"测试连通"，看是否成功
3. 通连后 key 自动掩码（输入框显示 `sk-...xxxx`），不可见明文
4. 未通连前可看明文（用于修改"刚才输错了一位"）
5. 加密存储到本地（防磁盘泄漏/源码泄漏）

### 1.2 行业实践对照

| 方案 | 出处 | 优点 | 缺点 |
|---|---|---|---|
| OS Keychain | macOS Keychain / Windows Credential Manager | 系统级加密 | 跨平台不一致；查询 API 复杂 |
| Fernet 对称加密 + 文件 | [DEV: Fernet 本地凭据](https://dev.to/susumun/how-symmetric-encryption-fernet-keeps-local-credentials-safe-on-disk-38bk) | 跨平台一致；库成熟；CSPRNG；HMAC 防篡改 | key 文件需保护 |
| HashiCorp Vault | 企业 KMS | 企业级 | 部署复杂，不适合本项目 |
| **Fernet + 加密文件 + Fernet key 走 env** ← 本项目选这个 | 行业实践 + 我们的约束 | 跨平台、加密、易用 | 用户须保留 FERNET_KEY |

**关键决策（与 dev.to 文章一致）**：
- **Fernet = AES + HMAC + 时间戳 + URL-safe base64**（cryptography.io 标准方案）
- **Fernet key 走环境变量 `FERNET_KEY`**（不入 git、不入 .env）
- **API keys 用 Fernet 加密后存 JSON 文件**（`config/settings.enc`）
- **启动时校验**：`FERNET_KEY` 缺失 → 用安全方式生成 + 提示用户备份

### 1.3 文件存储设计

```
config/
├── settings.enc.json       # 加密的 LLM/Embed 设置（API keys Fernet 密文）
├── settings.salt           # PBKDF2 盐（如果用密码派生 Fernet key）
└── topics/                 # 已存在：每个专题的 config JSON

.env                        # 不放 API key！只放 FERNET_KEY + Neo4j/Qdrant 密码
```

### 1.4 API 设计（SettingsView 后端）

| 方法 | 路径 | 功能 |
|---|---|---|
| GET | /api/settings | 读设置（key 字段返回 `***last4`） |
| PUT | /api/settings | 写设置（key 字段原样加密存储；前端拿到掩码） |
| POST | /api/settings/test/llm | 测试 LLM 连通性（带超时） |
| POST | /api/settings/test/embedding | 测试 Embedding 连通性 |
| POST | /api/settings/reveal-key | 一次性显示明文（需密码二次验证） |

### 1.5 前端 SettingsView 设计

```
+--------------------------------------------------+
| ⚙ 系统设置                          [保存] [取消] |
+--------------------------------------------------+
| 🤖 大语言模型 (LLM)                                |
|   提供商    [OpenAI 兼容 ▼]                         |
|   Base URL  https://api.siliconflow.cn/v1          |
|   模型      deepseek-ai/DeepSeek-V3               |
|   API Key   sk-***********xxxx       [显示] [测试] |
|                                                  |
| 📊 Embedding 模型                                  |
|   提供商    [OpenAI 兼容 ▼]                         |
|   Base URL  https://api.siliconflow.cn/v1          |
|   模型      BAAI/bge-m3                           |
|   API Key   sk-***********yyyy       [显示] [测试] |
|                                                  |
| 🗄 Neo4j / Qdrant 连接                             |
|   [显示给程序员使用，本页隐藏]                       |
+--------------------------------------------------+
```

字段显示规则：
- **未填/未通连**：明文输入框
- **已通连**：掩码 `sk-xxxx...last4` + "显示完整" 按钮（点击后变明文 + 30s 后自动重新掩码）

---

## 二、PC 单机版（桌面版 / 绿色版）

### 2.1 行业方案对比

| 方案 | 安装包 | 启动 | 内存 | 跨平台 | 备注 |
|---|---|---|---|---|---|
| **Electron** | 150-180 MB | 2-3s | 148-250 MB | ✅ | 捆绑 Chromium（重） |
| **Tauri 2.0** | 6-10 MB | 0.5-0.6s | 42-67 MB | ✅ | 用系统 WebView（轻） |
| **Pake** (Rust + WebView) | 5-15 MB | <1s | 30-50 MB | ✅ | 基于 Tauri 一键打包 |
| **PyWebView** | 几 MB | 1s | 80 MB | ✅ | Python 调用系统 WebView |
| **原生 wxWidgets / Qt** | 10-30 MB | 0.5s | 30-80 MB | ✅ | 需写原生 UI（重写） |

参考：
- [Tauri 2.0 + Vue 3 实战](https://wchung.tw/blog/tauri-2-vue-3-destop-application) → 安装包 8 MB，启动 0.5s，内存 60 MB
- [Draglass（Tauri 2 + React + Markdown）](https://erezak.github.io/Draglass/) → 35 MB 内存
- [Tolaria（Tauri 2 + Git + Markdown）](https://www.x-cmd.com/install/tolaria/) → 35 MB 内存，15 MB 安装包

### 2.2 用户的三种部署形态

| 场景 | 用户需求 | 推荐方案 |
|---|---|---|
| **A. 服务器（团队/班级共享）** | 让多个学生/老师访问 | docker-compose（v3.0 已支持） |
| **B. PC 单机（个人使用）** | 个人备课、不想部署 | Docker Desktop 一键启动（脚本化） |
| **C. PC 单机（绿色版/便携）** | U 盘即插即用 | 后续 Tauri 2.0 打包（v3.1+） |

### 2.3 当前 v3.0 已支持的形态

- ✅ **A 服务器**：docker-compose（nginx + webviz + api-bridge + neo4j + qdrant + postgres）
- 🆕 **B PC 单机（脚本化）**：新增 `PC-START.bat` / `PC-STOP.bat`（Windows）+ `.sh`（Linux/Mac）
  - 检测 Docker Desktop 是否运行
  - 自动构建 docker-compose
  - 启动后浏览器自动打开 `http://localhost:5006/`
  - 关闭时优雅停所有容器

### 2.4 PC 单机版启动脚本设计（v3.0 P12 落地）

```
lightrag-deploy/
├── docker-compose.yml         # 服务器/PC 都用同一份
├── PC-START.bat               # Windows 双击启动
├── PC-START.sh                # Linux/Mac 启动
├── PC-STOP.bat                # 关闭
├── PC-STOP.sh                 # 关闭
├── PC-README.md               # 单页图文说明
└── scripts/
    └── pc/
        ├── check_docker.py    # 检测 Docker Desktop
        ├── start_stack.py     # 启动 + 自动开浏览器
        └── stop_stack.py      # 优雅停容器
```

行业实践参考：
- **Ollama / Pinokio / Open WebUI** 的桌面版都是这种模式（Docker + 自动启动浏览器）
- 比 Electron 重，但能让 LightRAG + Neo4j + Qdrant 直接跑在用户的 PC 上

### 2.5 v3.1+ 路线图（不在 P12 范围）

- **Tauri 2.0 真正绿色版**：把整套 docker-compose 换成 Tauri 调本地 Neo4j/Qdrant 二进制
- 安装包 ≤ 30 MB（不含数据库）
- 启动后浏览器窗口自动打开
- 系统托盘 + 关闭隐藏到托盘

**约束**：Tauri 版本需要 Rust 重写 api-bridge 的部分逻辑（python 端代码量巨大，v3.1 重构目标）。**P12 暂不做**，先把 PC 单机脚本化做扎实。

---

## 三、实施清单（本次 P12 落地）

| # | 项 | 文件 | 优先级 |
|---|---|---|---|
| 1 | 后端 settings 服务（Fernet 加密） | `backend/services/settings.py` | high |
| 2 | 后端 settings 端点（CRUD + test） | `backend/api_settings.py` | high |
| 3 | 注册到 main.py | `backend/main.py` | high |
| 4 | .env.example 加 FERNET_KEY 说明 | `.env.example` | high |
| 5 | 前端 SettingsView 页面 | `frontend/src/views/SettingsView.vue` | high |
| 6 | 注册路由 | `frontend/src/router.js` | high |
| 7 | App.vue 加"设置"按钮 | `frontend/src/App.vue` | high |
| 8 | PC 启动脚本 | `PC-START.bat`, `PC-START.sh` | high |
| 9 | PC 关闭脚本 | `PC-STOP.bat`, `PC-STOP.sh` | high |
| 10 | PC 用户说明 | `PC-README.md` | medium |
| 11 | 自动开浏览器 | `scripts/pc/start_stack.py` | high |
| 12 | 端到端测试 | `scripts/test_settings.py` | medium |

---

## 四、安全审计

| 项 | 设计 |
|---|---|
| API Key 在 .env 中 | ❌ 不允许（v3.0 P12 起强制） |
| API Key 在前端代码中 | ❌ 不允许（前端只看到掩码） |
| API Key 在 settings.json 中 | ❌ 不允许（必须 Fernet 加密） |
| API Key 在 settings.enc.json 中 | ✅ Fernet 密文 + 时间戳 + HMAC |
| FERNET_KEY 在 .env 中 | ✅ 可接受（这是"密钥加密密钥"，公认做法） |
| FERNET_KEY 在 settings.enc.json 中 | ❌ 不允许（自己加密自己） |
| FERNET_KEY 在源代码中 | ❌ 严禁 |

加密流：
```
前端输入明文 → PUT /api/settings {apiKey: "sk-xxx..."}
                ↓
            后端读 FERNET_KEY
                ↓
            fernet.encrypt("sk-xxx...") → "ENC:gAAAAA..."
                ↓
            写 settings.enc.json
                ↓
            返回 {apiKey: "ENC:gAAAAA..."}
                ↓
            前端拿到 "ENC:..." 字符串
                ↓
            解析掩码：保留前 4 + 后 4 = "ENC:...last4"
```