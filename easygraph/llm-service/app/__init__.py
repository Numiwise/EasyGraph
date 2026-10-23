# 包定位：FastAPI + langgraph 组成的 LLM 编排服务，由 Java 后端经 HTTP 调用。
"""EasyGraph LLM 编排服务的包入口：登记服务版本号。"""
# 职责：这是 app 包的门面，uvicorn 加载 "app.main:app" 时会先执行本文件，
# 所以这里只做最轻的事——登记版本号，不做任何会连外部依赖的初始化。
# 被谁调用：routers/health.py（健康检查回包里的 version）、线上排查时的版本对账。
# 原理：Python 导入包时会自动执行 __init__.py；__version__ 只是模块级常量，
# 保持无副作用，避免 import 阶段就把数据库/LLM 客户端牵连进来。
# 出错后果：本文件若有语法错误，整个 app 包导不进来，uvicorn 直接启动失败。

# 服务版本号：发布新镜像时同步修改，Java 壳靠它确认部署的是不是预期版本
__version__ = "0.1.0"
