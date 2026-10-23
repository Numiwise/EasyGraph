# 包定位：工作流层，HTTP 层只负责开流，多步编排全部下沉到图里。
"""langgraph 工作流包：问答子管道（answer.py）与轻量 AI 能力（prompt_simple.py）。"""
# 职责：容纳图定义与提示词能力实现，让"多步编排"和"HTTP 接入"分开。
# 被谁调用：routers/answer.py、routers/prompt.py、routers/chat.py。
# 原理：本文件有意留空，不在导入时编译图——图编译是重活，
# 且会提前触发对 LLM/LightRAG 客户端的依赖。
