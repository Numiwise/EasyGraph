# 模块定位：提示词工具的传输层，一次请求一次 LLM 调用，不涉及图编排。
"""/llm/prompt —— 简单的 prompt 操作（润色、YML 预览、子主题推荐）。"""
# 模块职责：提示词业务的 HTTP 入口，三个端点分别对应"主题编辑器"的三个辅助功能：
#   - POST /llm/prompt/polish            润色主题描述（LLM 改写用户输入的粗糙描述）
#   - POST /llm/prompt/preview           渲染抽取 prompt YML 预览（用户保存前看效果）
#   - POST /llm/prompt/suggest-subtopics 推荐子主题（根据主题名/描述 brainstorm）
# 被谁调用：Java 后端壳（/llm 前缀由 main.py include_router 挂载）。
# 业务归属：提示词流程。三个端点都是"一问一答"式轻量 LLM 调用，不走路图编排，
# 直接调 prompt_simple 的业务函数。
# 出错后果：函数抛异常走 main.py 的 unhandled_exception_handler 兜底 500，
# 异常信息经 JSONResponse 返回给壳层。
# 延迟注解求值
from __future__ import annotations

# 保留（logger 实际走 structlog）
import logging

# 结构化日志
import structlog
# 路由容器
from fastapi import APIRouter

# 提示词业务的三个实现函数（各自内部调 get_chat_model 单例 LLM）
from app.graphs.prompt_simple import (
    # 润色：把口语化描述改写成专业主题描述
    polish_description,
    # 渲染：生成抽取 prompt 的 YML 文本 + 摘要
    render_extraction_yml,
    # 推荐：基于主题名/描述 brainstorm 子主题
    suggest_sub_topics,
    # 上面三个函数就是本文件三个端点的全部业务实现
)
# Pydantic 请求/响应模型：FastAPI 入口自动校验，response_model 声明出口结构
from app.schemas import (
    # 润色入参：标题 + 用户描述
    PolishRequest,
    # 润色出参：改写后的描述
    PolishResponse,
    # 预览入参：标题 + 描述 + 子主题名
    PromptPreviewRequest,
    # 预览出参：YML 全文 + profile 摘要
    PromptPreviewResponse,
    # 推荐入参：标题 + 描述 + 期望条数
    SuggestSubTopicsRequest,
    # 推荐出参：子主题列表 + 主题徽标
    SuggestSubTopicsResponse,
    # 以上六个模型覆盖三个端点的入参与出参，OpenAPI 文档由它们自动生成
)

# structlog bound logger
log = structlog.get_logger()
# main.py 以 prefix="/llm/prompt" 挂载
router = APIRouter()


# 路由：主题编辑器里用户点"润色描述"时由 Java 壳调用，只做一次轻量 LLM 改写
@router.post("/polish", response_model=PolishResponse)
# 端点处理函数：润色提示词，把用户草稿改写成结构化抽取提示词
async def polish(req: PolishRequest) -> PolishResponse:
    """润色主题描述：LLM 把用户的粗糙描述改写成结构化、专业的描述文本。"""
    # 业务归属：提示词流程 - 描述润色。
    # 原理：async def 端点 + await 异步 LLM 调用（polish_description 内部用
    # ChatOpenAI.ainvoke），不阻塞事件循环；response_model 会再校验一次出口结构。
    # 请求契约：{title, user_desc?}；响应 {description}。
    # 出错后果：LLM 调用失败会抛异常 → 兜底 500，壳层提示用户重试。
    # 调业务函数执行润色；user_desc 缺省为空串时函数内部走"仅凭标题润色"分支
    desc = await polish_description(req.title, req.user_desc or "")
    # 包成响应模型返回；response_model 声明已保证字段结构
    return PolishResponse(description=desc)


# 路由：主题编辑器"保存前预览"按钮，壳把当前表单发来换一份 YML 给前端展示
@router.post("/preview", response_model=PromptPreviewResponse)
# 端点处理函数：预览渲染后的提示词，便于前端核对变量替换结果
async def preview(req: PromptPreviewRequest) -> PromptPreviewResponse:
    """渲染抽取 prompt YML 预览：用户在主题编辑器保存前查看将生成的抽取 prompt。"""
    # 业务归属：提示词流程 - YML 预览。
    # 原理：纯字符串模板渲染 + 一次 LLM 调用生成 profile 摘要；await 异步执行。
    # 请求契约：{title, description?, sub_topic_names?}；响应 {yml_text, profile_summary}。
    # 出错后果：LLM 失败抛异常 → 兜底 500；YML 渲染本身是确定性的、不依赖 LLM，
    # 因此同一份入参多次预览的 yml_text 应当一致。
    # 一次调用同时产出 YML 全文与 profile 摘要；缺省字段归一空值避免 None 参与 str 拼接
    yml_text, summary = await render_extraction_yml(req.title, req.description or "", req.sub_topic_names or [])
    # 返回双字段响应：yml_text 给编辑器展示，profile_summary 给前端卡片
    return PromptPreviewResponse(yml_text=yml_text, profile_summary=summary)


# 路由：主题创建向导里"帮我推荐子主题"一步，壳传入标题与描述换候选列表
@router.post("/suggest-subtopics", response_model=SuggestSubTopicsResponse)
# 端点处理函数：按文档内容推荐子主题，供上传表单「帮我选」使用
async def suggest(req: SuggestSubTopicsRequest) -> SuggestSubTopicsResponse:
    """推荐子主题：根据主题名与描述，LLM brainstorm count 个候选子主题。"""
    # 业务归属：提示词流程 - 子主题推荐（主题创建向导的一步）。
    # 原理：count 经 Pydantic 校验（ge=3, le=6），函数内部把数量写进 prompt 约束
    # LLM 输出条数，解析失败由 prompt_simple 的 extract_json + 兜底逻辑处理。
    # 请求契约：{title, description?, count}；响应 {sub_topics, topic_icon}。
    # 出错后果：LLM 失败/输出不可解析时函数返回兜底列表或抛异常 → 500。
    # 调推荐函数：count 已被 Pydantic 限定在 3~6，直接透传；返回 (主题徽标, 子主题列表)
    topic_icon, subs = await suggest_sub_topics(req.title, req.description or "", req.count)
    # SubTopicRef 列表 + 主题徽标包装为响应；前端展示为可勾选的候选子主题
    return SuggestSubTopicsResponse(sub_topics=subs, topic_icon=topic_icon)
