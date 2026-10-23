# 包定位：埋点旁路层，传输与批量策略全部封装在子模块，业务侧只调用 sink。
"""可观测性包：把 LLM 服务的运行埋点统一推送到 Java 后端。"""
# 职责：对外只暴露日志 sink 的四个入口（类本身 / 取单例 / 初始化 / 关闭并刷新），
# 业务代码 from app.observability import get_log_sink 就能埋点，不关心传输细节。
# 设计要点：全局单例 sink + 每 1 秒或攒满 50 条批量推送 + 全链路共享 request_id +
# token 数按文本长度粗估；payload 统一序列化成 JSON 字符串，方便落库检索。
# 为什么走 HTTP 不直连 PG：日志的唯一所有者是 Java 后端，LLM 服务不必引入
# asyncpg/psycopg2；本服务挂掉也不影响 Java 侧的日志存储。
# 出错后果：本文件导入失败会让所有埋点调用方（中间件、各节点）连带启动失败——
# 埋点是旁路能力，但导入期错误是硬失败，不会被静默吞掉。

# 包级出口：把子模块的四个名字提到包这一层，调用方不必关心具体文件路径
from app.observability.log_sink import LogSink, get_log_sink, init_log_sink, shutdown_log_sink

# 白名单：from app.observability import * 只导出这 4 个名字，内部实现细节不外泄
__all__ = ["LogSink", "get_log_sink", "init_log_sink", "shutdown_log_sink"]
