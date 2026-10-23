# 包定位：FastAPI 接入层，只做参数校验、依赖注入与响应组装，不写业务逻辑。
"""Routers package."""
# 职责：包含所有 FastAPI 路由定义（health/extract/chat/prompt）。
# 被谁调用：main.py 通过 app.include_router 注册各路由到 FastAPI 应用。
# 原理：Python 包初始化时执行此文件，main.py 导入各路由模块后注册。
# 出错后果：路由模块加载失败会导致 FastAPI 应用启动失败。
