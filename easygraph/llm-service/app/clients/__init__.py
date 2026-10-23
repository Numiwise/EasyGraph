# 包定位：所有出网调用的唯一出口，业务层不直接触碰 httpx。
"""LLM 客户端包：封装对本服务外部所有 HTTP 依赖的访问。"""
# 职责：存放 LLM（OpenAI 兼容）与 LightRAG 的客户端封装，把"拼 URL、带鉴权、
# 超时、错误归一"收敛在一处，业务层只调函数，不关心 httpx 细节。
# 被谁调用：graphs/answer.py、graphs/prompt_simple.py、routers/chat.py、routers/health.py。
# 原理：包初始化文件保持空实现，真正的客户端模块用 import 按需加载，
# 这样单个客户端出错不会在"导入包"这一层就炸掉。
# 出错后果：具体客户端模块有导入错误时，依赖它的工作流无法编译，启动阶段即暴露。
