# 包定位：工作流层，HTTP 层只负责开流，多步编排全部下沉到图里。
"""langgraph 工作流包：聊天/抽取两条图编排与共享状态都放在这里。"""
# 职责：容纳所有图定义（chat.py、extract.py）与 State 契约（state.py），
# 让"多步编排"和"HTTP 接入"分开——路由只管收参数、开流，图负责真正的流程。
# 被谁调用：routers/chat.py、routers/extract.py 从这里导入图对象并 ainvoke。
# 原理：目录里放 __init__.py 才会被当成包；本文件有意留空，不在导入时编译图——
# 图编译是重活，且会提前触发对 LLM/LightRAG 客户端的依赖。
# 出错后果：若在此处引入重逻辑并抛错，所有 from app.graphs... 的导入都会连带失败，
# 表现为服务启动即崩。
