"""提示词仓库：所有提示词以独立文件放在 app/prompts/，由本模块统一加载与填充。

设计原则（与项目约定一致）：
1. 提示词正文只存在于文件中，Java 壳与 Python 代码里都不再内联提示词文案；
2. 需要外部信息的提示词用 `{{占位符}}` 标记，调用方用 render(name, **变量) 填充；
3. 不需要外部信息的提示词（纯系统提示）直接 load(name)，文件里不出现占位符；
4. 文件随 `COPY app/ /app/app/` 一起进镜像，运行期只读，改文案不用改代码。

占位符故意用双花括号：
- 与 LightRAG 抽取模板里的单花括号 `{tuple_delimiter}` 区分开，避免误替换；
- 让「提示词里的字面量」和「待注入变量」在视觉上一眼可分。
"""
from __future__ import annotations

import logging
from functools import lru_cache
from pathlib import Path
# structlog：结构化日志（key=value）
import structlog

# 模块级 logger：占位符没填完时告警，便于上线后第一时间发现模板写错
log = structlog.get_logger()

# 提示词目录：与本文件同级（app/prompts/），容器里路径固定为 /app/app/prompts
PROMPT_DIR = Path(__file__).resolve().parent / "prompts"


@lru_cache(maxsize=None)
def load(name: str) -> str:
    """读取一份提示词（进程内缓存，文件改完需重启服务）。

    Args:
        name: 相对 app/prompts/ 的文件名，例如 "answer_system.txt"。

    Returns:
        提示词全文（UTF-8 解码，保留原始换行）。
    """
    path = PROMPT_DIR / name
    # 文件缺失属于部署错误：直接抛错，避免用空提示词悄悄跑出低质量结果
    return path.read_text(encoding="utf-8")


def render(name: str, **values: object) -> str:
    """读取并按 `{{key}}` 替换变量。

    未提供的占位符原样保留并打 warning（而不是静默清空），
    这样模型能看出"这里缺东西"，运维也能从日志里定位漏填的变量。
    """
    text = load(name)
    for key, value in values.items():
        text = text.replace("{{" + key + "}}", "" if value is None else str(value))
    # 替换完还有 {{...}} 说明调用方漏传变量：只告警不抛错，保证请求仍可完成
    if "{{" in text:
        log.warning("prompt_placeholder_missing", prompt=name)
    return text
