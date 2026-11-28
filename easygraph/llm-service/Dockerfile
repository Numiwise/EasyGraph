# EasyGraph - LLM Orchestration Service (Python + langgraph)
#
# 多阶段构建：先装依赖，再拷源码。
# 镜像基于 python:3.11-slim-bookworm —— 与 pyproject.toml 的 requires-python 一致。
# 显式锁 bookworm 而不是裸 slim：裸标签已指向 Debian trixie，而
# deb.debian.org 上 trixie 的 Packages 索引在部分 CDN 节点返回 404，
# 会让 apt-get update 直接失败（构建中断）。bookworm 是成熟稳定版，源同步可靠。
# 入站端口 8000（与 application.yml 的 lightrag.llm-service.base-url 对齐）。

# ============== 阶段 1：builder ==============
FROM python:3.11-slim-bookworm AS builder

# 构建阶段的工作目录：依赖安装与清单文件都放在这里，与运行阶段目录隔离
WORKDIR /build

# 换国内 Debian 镜像源：deb.debian.org 在国内网络下经常 Connection failed
# 或只有 ~1KB/s（实测 bookworm/main Packages 拉 7 分钟仍失败）。
# 兼容新旧两种源文件格式：bookworm+ 用 .sources，旧版用 sources.list。
RUN set -e; \
    for f in /etc/apt/sources.list.d/debian.sources /etc/apt/sources.list; do \
        if [ -f "$f" ]; then sed -i 's|deb.debian.org|mirrors.aliyun.com|g' "$f"; fi; \
    done

# 仅装构建期需要的（libpq-dev 等）。运行期不装这些能省 200MB+。
RUN apt-get update && apt-get install -y --no-install-recommends \
        # 编译工具链：部分 Python 依赖需要本地编译 C 扩展
        build-essential \
        # PostgreSQL 开发头文件与库，编译 psycopg 时需要
        libpq-dev \
    # 清空 apt 索引缓存，避免把几十 MB 的列表留在镜像层里
    && rm -rf /var/lib/apt/lists/*

# 拷依赖清单（单独一层缓存：依赖不变就不重装）
COPY pyproject.toml ./

# 用 pip 直接装（不强制 poetry/uv，依赖少）
# -i 指定清华 PyPI 镜像：直连 pypi.org 在国内只有 ~100KB/s，
#   装 langchain/langgraph 这批包要十几分钟且容易超时中断。
RUN pip install --no-cache-dir -i https://pypi.tuna.tsinghua.edu.cn/simple --upgrade pip \
    # 先升级 pip 自身再装依赖；--no-cache-dir 不保留下载缓存，镜像更小
    && pip install --no-cache-dir -i https://pypi.tuna.tsinghua.edu.cn/simple \
        # Web 框架：对外暴露 REST 接口，供 Java 壳与 LightRAG 调用
        fastapi>=0.110.0 \
        # ASGI 服务器（standard 附带 uvloop 等性能组件），容器启动命令用它跑应用
        "uvicorn[standard]>=0.29.0" \
        # 数据校验与序列化库，接口的请求/响应模型都基于它
        pydantic>=2.6.0 \
        # 让 pydantic 从环境变量读取配置，compose 注入的变量由此进入应用
        pydantic-settings>=2.2.0 \
        # 异步 HTTP 客户端，用于调用 LightRAG 与模型厂商的 OpenAI 兼容接口
        httpx>=0.27.0 \
        # LLM 应用框架基础包，提供 Prompt 模板与消息结构
        langchain>=0.1.20 \
        # langchain 的 OpenAI 兼容适配层，项目用它对接统一的模型出口
        langchain-openai>=0.1.7 \
        # 有状态工作流编排库：把过滤、重排、生成串成可控的图结构
        # 注意与 pyproject.toml 保持一致：>=0.2.60 才支持 get_stream_writer / custom 流
        "langgraph>=0.2.60" \
        # BM25 稀疏倒排索引（支持 save/load 持久化，查询只扫命中词）
        "bm25s>=0.2.0" \
        # 中文分词：BM25 对中文必须先分词，否则整句会被当成一个词
        "jieba>=0.42.1" \
        # 结构化日志库，输出可被 Java 壳收集的日志
        structlog>=24.1.0

# ============== 阶段 2：runtime ==============
FROM python:3.11-slim-bookworm

# 运行阶段的工作目录 /app，源码与启动入口都相对于它
WORKDIR /app

# 换国内 Debian 镜像源（理由同 builder 阶段）
RUN set -e; \
    for f in /etc/apt/sources.list.d/debian.sources /etc/apt/sources.list; do \
        if [ -f "$f" ]; then sed -i 's|deb.debian.org|mirrors.aliyun.com|g' "$f"; fi; \
    done

# 运行时只装 libpq5（postgres 客户端运行时依赖）
RUN apt-get update && apt-get install -y --no-install-recommends \
        # libpq5 是 psycopg 连接 PostgreSQL 的动态库依赖，运行期必须有
        libpq5 \
    # 安装完立刻删掉 apt 索引，减小镜像层体积
    && rm -rf /var/lib/apt/lists/*

# 从 builder 阶段拷已装好的包
COPY --from=builder /usr/local/lib/python3.11/site-packages /usr/local/lib/python3.11/site-packages
# 同时拷 bin 目录：uvicorn 等命令行入口的可执行脚本在这里，缺了会导致启动命令找不到
COPY --from=builder /usr/local/bin /usr/local/bin

# 拷源码
COPY app/ /app/app/

# 关键：单 workspace 强制大图（环境变量可被 docker-compose 覆盖）
# ENV 可一次声明多个变量，用反斜杠续行；下面三项都是运行期固定的行为参数
ENV LIGHTRAG_WORKSPACE=all_topics \
    # PYTHONUNBUFFERED=1 让日志立即输出，否则被缓冲后 docker logs 看不到实时内容
    PYTHONUNBUFFERED=1 \
    # PYTHONDONTWRITEBYTECODE=1 不生成 .pyc，保持镜像干净、避免无谓写盘
    PYTHONDONTWRITEBYTECODE=1

# 声明容器监听 8000（仅文档作用，端口发布由 compose 的 ports 决定）
EXPOSE 8000

# 入口：uvicorn 跑 FastAPI
# --host 0.0.0.0 让 docker 网络内其它容器（Java 壳）能访问
# --workers 1：langgraph 工作流是内存态，多 worker 会状态不一致；将来用 gunicorn 多 worker 时
#   需要把工作流单例改为每 worker 各自缓存（langgraph 自身是 immutable 的，安全）
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000", "--workers", "1"]
