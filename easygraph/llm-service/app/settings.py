# 模块定位：全服务的配置契约，任何"可调数字"都只能从这里进出。
"""LLM Service 的配置中心：全服务唯一的配置事实来源。"""
# 职责：把 LLM / Embedding / Rerank / LightRAG / PG / Neo4j 等所有可调参数集中成
# 一份强类型配置，业务代码只引用字段名，不散落 os.getenv，改配置不用翻代码。
# 框架原理：基于 pydantic-settings —— 进程启动时从环境变量（.env 兜底）读取，
# 按字段声明类型自动强转（service_port="8000" → int）；类型或取值不合法直接失败。
# 被谁调用：全项目通过 get_settings() 拿单例——main.py 起服务、clients 拼上游地址、
# graphs 定位 prompt 目录、observability 决定日志推给谁。
# Docker 部署时由 docker-compose 的 env_file 注入根 .env 的键值。
# 出错后果：任何一项配错都表现为启动即崩或运行期 401/404（连不上 LightRAG、
# 调不通模型），Java 壳侧看到的是健康检查不通或问答整体失败。

# 打开延迟注解求值：模块内可直接写 Settings 自身类型，不必加引号字符串
from __future__ import annotations

# lru_cache：给 get_settings() 做单例缓存——环境变量进程内不会变，解析一次就够
from functools import lru_cache
# Literal：把 log_level 钉在 4 个合法值上，写错启动期就报错而不是静默失效
from typing import Literal

# AliasChoices：一个字段兼容多个环境变量名，老 .env 键名迁移时不用改调用方
# Field：字段级默认值 / 校验 / 说明文案
from pydantic import AliasChoices, Field
# BaseSettings：pydantic-settings 基类，自动把环境变量映射成实例字段
# SettingsConfigDict：控制"从哪读、怎么匹配"的配置字典
from pydantic_settings import BaseSettings, SettingsConfigDict


# 配置类：一个字段 = 一个环境变量，实例化即完成"读取 + 强转 + 校验"
class Settings(BaseSettings):
    """全服务配置项集合：字段名即环境变量名，大小写不敏感。"""
    # 框架原理：继承 BaseSettings 后，每个类字段都会被当成一个环境变量去匹配；
    # 匹配不到就用这里的默认值，类型不符（如 port 写了字母）在实例化那一刻抛错。
    # 出错后果：字段既无默认值又没配环境变量 → 构造 Settings 抛 ValidationError，
 
    # 容器起不来，Java 壳的健康检查永远等不到 200。

    # 环境变量读取行为的总开关：四个参数分别管文件兜底、编码、大小写、多余键
    model_config = SettingsConfigDict(
        # 本地直接跑 uvicorn 时兜底读当前目录 .env；容器里主要靠注入的环境变量
        env_file=".env",
        # .env 里带中文注释，编码写死 utf-8，避免宿主机默认编码读崩
        env_file_encoding="utf-8",
        # 变量名大小写不敏感：LLM_API_KEY 与 llm_api_key 都能命中
        case_sensitive=False,
        # 根 .env 是多服务共用的，里面有本服务不认识的键（PG/Neo4j 等），忽略不报错
        extra="ignore",
    # 读取行为到此固定：.env 兜底 + 大小写不敏感 + 多余键忽略
    )

    # ===== 服务自身 =====
    # 服务名：写进启动日志与健康检查，多容器部署时用来区分实例
    service_name: str = "easygraph-llm-service"
    # 监听地址 0.0.0.0：容器内必须监听所有网卡，否则 docker 端口映射打不进来
    service_host: str = "0.0.0.0"
    # 监听端口：必须和 docker-compose 的 ports 映射、Java 壳里配的服务地址一致
    service_port: int = 8000
    # 日志级别：Literal 兜住拼写错误，避免写错值后日志静默按默认级别输出
    log_level: Literal["DEBUG", "INFO", "WARNING", "ERROR"] = "INFO"

    # ===== LLM（OpenAI 兼容）=====
    # LLM 接入地址：alias 同时认根 .env 的 LLM_BINDING_HOST，新旧命名都能驱动本服务
    llm_base_url: str = Field(
        # 默认打 SiliconFlow 的 OpenAI 兼容网关：不配任何变量也能先跑通联调
        default="https://api.siliconflow.cn/v1",
        # 按顺序尝试环境变量名：先看 LLM_BASE_URL，没有再退回 LLM_BINDING_HOST
        validation_alias=AliasChoices("LLM_BASE_URL", "LLM_BINDING_HOST"),
        # 说明文案：接口文档里展示这个字段的用途
        description="OpenAI 兼容 base_url",
    # 地址配错 → 所有 LLM 请求打到不存在的网关，问答直接超时
    )
    # API key：默认空串——没配的话所有 LLM 调用都会 401，问答链路整体不可用
    llm_api_key: str = Field(
        # 空串默认值只保证服务能起来，不代表能调通模型
        default="",
        # 兼容根 .env 的 LLM_BINDING_API_KEY
        validation_alias=AliasChoices("LLM_API_KEY", "LLM_BINDING_API_KEY"),
        # 说明文案
        description="LLM API key",
    # key 错或漏配 → 401，问答与抽取全部失败
    )
    # 模型名：对话、实体抽取、拼 prompt 共用同一个模型，减少配置面
    llm_model: str = Field(
        # 默认小参数中文模型：够跑通流程，正式环境按需换更大的
        default="Qwen/Qwen2.5-7B-Instruct",
        # 说明文案
        description="对话/抽取/拼 prompt 通用模型",
    # 模型名写错 → 上游 404/400，所有模型调用失败
    )
    # temperature 取低值：抽取和问答要的是稳定复现，不要发散发挥
    llm_temperature: float = 0.3
    # 单次生成 token 上限：防止长回答拖垮 SSE 超时，同时控制调用费用
    llm_max_tokens: int = 4096
    # 单次 LLM 请求超时（秒）：超时抛 httpx 超时异常，上层按失败降级处理
    llm_request_timeout: int = 60

    # ===== Embedding（OpenAI 兼容，供 /v1/embeddings 代理转发）=====
    # 背景：LightRAG 抽取时要把 chunk 向量化，但它不直连模型厂商，而是打到本服务的
    # /v1/embeddings，由这里换成真正的厂商地址与 key 再转发出去。
    embedding_base_url: str = Field(
        # 默认与 LLM 同一个网关，少配一个变量
        default="https://api.siliconflow.cn/v1",
        # 兼容根 .env 的 EMBEDDING_BINDING_HOST
        validation_alias=AliasChoices("EMBEDDING_BASE_URL", "EMBEDDING_BINDING_HOST"),
        # 说明文案
        description="Embedding 上游 base_url",
    # 地址错 → LightRAG 向量化失败，文档卡在抽取阶段
    )
    # Embedding key：没配则向量化请求 401，文档入库抽取直接失败
    embedding_api_key: str = Field(
        # 空串默认值，与 LLM key 同理
        default="",
        # 兼容根 .env 的 EMBEDDING_BINDING_API_KEY
        validation_alias=AliasChoices("EMBEDDING_API_KEY", "EMBEDDING_BINDING_API_KEY"),
        # 说明文案
        description="Embedding 上游 API key",
    # key 错 → 401，抽取阶段的向量化直接失败
    )
    # Embedding 模型：LightRAG 请求里没显式带 model 时用它兜底
    embedding_model: str = Field(
        # bge-m3 是中文多语向量常用模型，与默认向量维度配套
        default="BAAI/bge-m3",
        # 兼容根 .env 的 EMBEDDING_MODEL
        validation_alias=AliasChoices("EMBEDDING_MODEL"),
        # 说明文案
        description="Embedding 模型名（LightRAG 未显式传 model 时用它兜底）",
    # 模型名错 → 400 或维度不一致，向量写不进库
    )

    # ===== 壳侧统一 reranker（SiliconFlow / Cohere 兼容 rerank 接口）=====
    # 设计取舍：4 路召回合并后只在这里重排一次，替代原先"内层 rerank + 壳侧 LLM 打分"
    # 的双层方案——少一次 LLM 调用，排序口径也只有一套。
    rerank_base_url: str = Field(
        # 默认空串＝未配置重排；
        default="",
        # 兼容根 .env 的 RERANK_BINDING_HOST（与 lightrag 容器共用同一个值）
        validation_alias=AliasChoices("RERANK_BASE_URL", "RERANK_BINDING_HOST"),
        # 注意要填完整 URL（含 /v1/rerank），不是 base 前缀
        description="rerank 接口地址（完整 URL，如 https://api.siliconflow.cn/v1/rerank）",
    # 地址为空或写错 → 重排失效，退化成纯 RRF 排序
    )
    # rerank key：配了地址却没配 key 会 401，重排环节整体失效
    rerank_api_key: str = Field(
        # 空串默认值，与 LLM key 同理
        default="",
        # 兼容根 .env 的 RERANK_BINDING_API_KEY
        validation_alias=AliasChoices("RERANK_API_KEY", "RERANK_BINDING_API_KEY"),
        # 说明文案
        description="rerank 接口鉴权 key",
    # key 错 → 401，重排环节被跳过
    )
    # 重排模型名：cross-encoder 类模型，直接吃 (query, doc) 对打分
    rerank_model: str = Field(
        # Qwen3 reranker 的中文语义匹配表现稳定
        default="Qwen/Qwen3-Reranker-8B",
        # 兼容根 .env 的 RERANK_MODEL
        validation_alias=AliasChoices("RERANK_MODEL"),
        # 说明文案
        description="cross-encoder rerank 模型名",
    # 模型名错 → 400，重排降级
    )
    # 单次 rerank 请求超时（秒）：cross-encoder 只做打分不做生成，30s 足够
    rerank_timeout: int = Field(
        # 30 秒：40 条候选也远用不完，超这么久说明上游已经异常
        default=30,
        # 兼容根 .env 的 RERANK_TIMEOUT
        validation_alias=AliasChoices("RERANK_TIMEOUT"),
        # 说明文案
        description="rerank 请求超时（秒）",
    # 超时给太短 → 正常请求也被判失败，重排白做
    )
    # 送进 reranker 的候选条数：RRF 先取前 N 条，再整批打分
    rerank_candidates: int = Field(
        # 40 条：兼顾召回覆盖与单次请求体大小
        default=40,
        # 兼容根 .env 的 RERANK_CANDIDATES
        validation_alias=AliasChoices("RERANK_CANDIDATES"),
        # 说明文案
        description="送进 reranker 的候选条数",
    # 候选太少 → 好片段没进池，答案质量下降
    )
    # 最终进 prompt 的 chunk 条数：太多会挤掉对话历史、推高 token 成本
    rerank_top_k: int = Field(
        # 10 条：经验值，够回答又不会让 prompt 失控
        default=10,
        # 兼容根 .env 的 RERANK_TOP_K
        validation_alias=AliasChoices("RERANK_TOP_K"),
        # 说明文案
        description="rerank 后进 prompt 的 chunk 条数",
    # 条数太多 → prompt 膨胀、token 成本上升
    )
    # rerank 原始分阈值：低于该值的 chunk 视为不相关直接丢弃（0 = 不过滤）
    rerank_min_score: float = Field(
        # 0.15：挡住明显跑题的片段，又不至于把弱相关内容全砍掉
        default=0.15,
        # 兼容根 .env 的 RERANK_MIN_SCORE
        validation_alias=AliasChoices("RERANK_MIN_SCORE"),
        # 说明文案
        description="rerank 分数阈值，低于该值丢弃",
    # 阈值太高 → 相关片段被误杀，答案缺依据
    )
    # 融合权重：final = w * rerank + (1-w) * rrf，决定"语义分"与"多路命中信号"谁更算数
    rerank_fusion_weight: float = Field(
        # 0.8：以 rerank 分为主，RRF 只做微调（纯 RRF 容易偏向高频实体）
        default=0.8,
        # 兼容根 .env 的 RERANK_FUSION_WEIGHT
        validation_alias=AliasChoices("RERANK_FUSION_WEIGHT"),
        # 说明文案
        description="rerank 分在最终融合分中的权重（其余给 RRF）",
    # 权重偏离 → 排序偏向单一信号，召回多样性变差
    )
    # 送 reranker 的单条文本上限（字符）：典型 chunk 约 1000-1200 字，2000 基本不截断，
    # 同时把 40 条候选的请求体压在接口安全范围内
    rerank_doc_max_chars: int = Field(
        # 2000 字符：覆盖绝大多数 chunk，又不会让请求体过大
        default=2000,
        # 兼容根 .env 的 RERANK_DOC_MAX_CHARS
        validation_alias=AliasChoices("RERANK_DOC_MAX_CHARS"),
        # 说明文案
        description="送 reranker 的单条 chunk 字符上限",
    # 上限太小 → 长 chunk 被截断，细节丢失
    )

    # ===== LightRAG（通过 HTTP 调独立的 lightrag-server 容器）=====
    lightrag_base_url: str = Field(
        # 容器网络内用 docker DNS 的服务名 lightrag 访问；写 localhost 会连到本容器自己
        default="http://lightrag:9621",
        # 说明文案：文档抽取入库和检索查询都走这个地址
        description="独立 lightrag-server 容器地址（抽取/检索都走它）",
    # 地址错 → 抽取与检索全部超时，问答拿不到上下文
    )
    # LightRAG 数据目录（容器内挂载卷），本服务只在排障时参考，不直接读写
    lightrag_working_dir: str = "/var/lightrag/rag_storage"
    # LightRAG 输入目录：上传文件落到这里，再由 lightrag-server 扫描入库
    lightrag_input_dir: str = "/var/lightrag/inputs"
    # 提示词目录：与 Java 壳共享同一个 volume（easygraph_prompts），
    # Java 侧写好的主题 yml 本服务直接读，主题级抽取 prompt 就从这里加载
    lightrag_prompt_dir: str = "/var/lightrag/prompts"
    # workspace 名：所有主题共用同一张图
    lightrag_workspace: str = Field(
        # all_topics：★ 全部主题写进同一个 workspace，主题隔离靠实体上的 label 切片
        default="all_topics",
        # 说明文案：改了等于换一张图，会与 Java 侧写入的数据对不上、查不到内容
        description="★ 所有主题共用一个 workspace（大图），主题由壳打label 切片",
    # workspace 写错 → 检索命中空图，问答答非所问
    )
    # 单次检索的上下文 token 预算：只决定 LightRAG 返回多少 chunk（召回广度），
    # 不影响最终 prompt 大小；预算给小了候选池会被截断，rerank 就没得挑
    retrieval_max_total_tokens: int = Field(
        # 80k：先给足召回广度，最终进 prompt 的条数由 rerank_top_k 再卡
        default=80000,
        # 兼容根 .env 的 RETRIEVAL_MAX_TOTAL_TOKENS
        validation_alias=AliasChoices("RETRIEVAL_MAX_TOTAL_TOKENS"),
        # 说明文案
        description="LightRAG 检索请求的上下文 token 预算（只影响召回广度）",
    # 预算太小 → 候选池被截断，rerank 无米下锅
    )

    # ===== 向量库（LightRAG 用，本服务只在健康检查里探活）=====
    # Qdrant 地址：本服务不直接读写向量，仅用于排障与探活
    qdrant_url: str = "http://qdrant:6333"

    # ===== 可观测性：日志推送目标（Java 后端）=====
    llm_service_java_backend_url: str = Field(
        # 默认走 docker DNS 的 backend 服务名，11450 是 Java 服务的监听端口
        default="http://backend:11450/api",
        # 说明文案：日志实际 POST 到 {前缀}/admin/log/ingest，前缀必须带 /api，
        # 少这一层会 404，Java 端 easygraph_log 表就查不到这条链路
        description="Java 后端地址前缀。日志 POST 到 {前缀}/admin/log，必须带 /api",
    # 前缀错 → 日志 404，链路追踪在 Java 侧断掉
    )

    # ===== PostgreSQL（LightRAG 的 KV / DocStatus；本服务仅探活）=====
    # 以下 PG 参数本服务不直连数据库，仅供排障脚本 / 未来扩展使用
    pg_host: str = "postgres"
    # PG 端口：容器网络内默认端口
    pg_port: int = 5432
    # PG 用户名：与 lightrag 容器初始化时创建的一致
    pg_user: str = "lightrag"
    # PG 密码：与 lightrag 容器初始化参数一致，改了要两侧同步
    pg_password: str = "LightRAG2026pg"
    # 库名：LightRAG 的 KV / 文档状态表都在这个库
    pg_database: str = "lightrag"

    # ===== Redis（缓存）=====
    # 预留：LightRAG 内部用 Redis 做缓存，本服务暂不直接访问
    redis_uri: str = "redis://redis:6379"

    # ===== Neo4j（直接读 entities 标签做主题过滤）=====
    # 预留：未来 topic_filter 节点可直连 Neo4j 精确过滤实体
    neo4j_uri: str = "bolt://neo4j:7687"
    # Neo4j 用户名：与容器初始化参数一致
    neo4j_user: str = "neo4j"
    # Neo4j 密码：与容器初始化参数一致，改了要同步改 lightrag 侧
    neo4j_password: str = "LightRAG2026neo4j"

    # ===== Langgraph 行为 =====
    # 证据子图开关：关闭后 chat 工作流跳过 build_evidence 输出，省 token 和带宽
    enable_evidence_subgraph: bool = True
    # 单次问答最多带几个主题：每个主题一段 answer_prompt，不设上限会让 prompt 无限膨胀
    max_topic_ids_per_chat: int = 5


# 单例工厂：lru_cache(maxsize=1) 保证全进程只构造一次 Settings
@lru_cache(maxsize=1)
# 处理函数：构造并缓存 Settings，第二次调用直接命中缓存，不再读环境变量
def get_settings() -> Settings:
    """取全局唯一的 Settings 实例。"""
    # 原理：第一次调用才真正读环境变量并做类型校验，之后（含并发协程）都直接命中缓存，
    # 所以"配置只解析一次"；代价是改了环境变量必须重启进程才生效。
    # 出错后果：这里抛校验异常会让所有依赖方（路由 / 客户端 / 工作流）级联失败，
    # 服务整体不可用。
    # 真正构造 Settings：读取环境变量 + Pydantic 类型校验，配错在这里立刻抛 ValidationError
    return Settings()
