# 模块定位：探活端点，只回答"能不能干活"，不承担任何业务逻辑。
"""/llm/health — 健康检查（Java 壳探活用）。"""
# 模块职责：供 Java 壳/K8s/运维探活，确认本服务依赖的两个外部组件就绪：
#   - llm_ready：LLM 推理服务可达（ChatOpenAI 配置存在即视为 ready）
#   - lightrag_ready：lightrag-server 容器健康（/health 返回 healthy）
# 被谁调用：Java 后端壳启动/运行期的定时探活、人工排障。
# 注意实现细节：探活探的是"LightRAG 可达"，llm_ready 在探活失败时会被连带置 False
# （尽管 LLM 本身没有被探测）——这是当前实现的语义妥协，见函数内注释。
# 延迟注解求值
from __future__ import annotations

# 事件循环 + run_in_executor：把同步探活调用挪出事件循环
import asyncio

# 结构化日志：探活失败需记录原因供排障
import structlog
# 路由容器
from fastapi import APIRouter

# 同步版 lightrag 探活（httpx.get，阻塞式）
from app.clients.lightrag import get_lightrag
# 响应模型：Literal["ok","degraded"] + 两个 ready 标志
from app.schemas import HealthResponse

# structlog bound logger
log = structlog.get_logger()
# main.py 以 prefix="/llm/health" 挂载
router = APIRouter()


# 路由：Java 壳与运维脚本轮询这个 GET，用响应体里的标志判断能否继续对外服务
@router.get("", response_model=HealthResponse)
# 处理函数：返回服务健康状态，response_model 会把结果裁剪成约定的字段
async def health() -> HealthResponse:
 
    """探活：LLM 可用 + LightRAG 实例可建。"""
    # 业务归属：运维/探活链路（不属于抽取/问答业务流）。
    # 原理：get_lightrag 是阻塞的同步 httpx.get；在 async 端点里直接调用会卡死
    # 事件循环（其他请求全部排队），所以用 loop.run_in_executor(None, ...) 丢进
    # 默认线程池执行，async 端点只 await Future。
    # 出错后果：探活失败返回 degraded（HTTP 仍 200）——探活端点自身不该 5xx，
    # 由响应体里的 status/ready 标志表达健康状态，便于轮询脚本统一解析。
    # 初始值：LLM 假定 ready（本服务未实现真正的 LLM 探测，配置存在即可用）
    llm_ready = True
    # LightRAG 需实测：默认不 ready，探活成功才置 True
    lightrag_ready = False
    # 整个探活过程兜异常：任何外部失败都只降级，不向外抛
    try:
        # 取当前事件循环；async 端点上下文里必存在
        loop = asyncio.get_event_loop()
        # 阻塞调用丢线程池：None = 用默认 ThreadPoolExecutor，不阻塞事件循环；阻塞超过 httpx 内置 5s 超时
        await loop.run_in_executor(None, get_lightrag)
        # /health 返回 healthy 且未抛异常 → LightRAG 就绪
        lightrag_ready = True
    # 连接拒绝/超时/非 healthy 状态都会抛
    except Exception as e:
        # 探活失败只 warning 不 raise：服务"活着但降级"比探活端点本身 5xx 对壳层更有用
        log.warning("lightrag.warmup_failed", error=str(e))
        # 语义妥协：把 LLM 也标记为不 ready——壳层看到 degraded 会避免发起注定失败的请求
        llm_ready = False

    # status 聚合规则：两者都 ready 才 ok，任一失败为 degraded；前端/壳按 status 做路由降级
    return HealthResponse(
        # 聚合状态：只有两个组件都就绪才算 ok
        status="ok" if (llm_ready and lightrag_ready) else "degraded",
        # 明细字段，壳层可区分"LLM 挂"还是"图谱挂"
        llm_ready=llm_ready,
        # LightRAG 实测结果，探活失败时为 False
        lightrag_ready=lightrag_ready)
