#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
lightrag_manager.py —— v3.0 通用化的 LightRAG 实例管理器
==================================================================
背景：
    LightRAG v1.5.6 的服务进程在启动时绑定一个固定的 WORKSPACE 环境变量，
    运行时不能切换 workspace（POST /documents/text 的归属 ws 由启动参数决定）。
    因此 v3.0 的"多专题并存" = 每专题 N+1 个独立 LightRAG 进程（master + N sub）。

约束：
    - api-bridge 容器**没有 docker CLI**（安全隔离）
    - Windows Docker Desktop 用 named pipe，不暴露网络 socket
    - 所以 api-bridge 不能直接启容器，必须由宿主机执行

设计：
    本模块只做"准备工作"：
      1) 生成每个 ws 的 docker run 命令（环境变量 + 端口 + 卷挂载）
      2) 把这些命令合并成一个 build.sh 写到 data/topics/<id>/build.sh
      3) 宿主机教师手动执行 `bash data/topics/<id>/build.sh` 一键启动全部容器
      4) api-bridge 通过 GET /health 轮询检测实例是否就绪
      5) 全部就绪后把 TopicMeta.status 设为 'ready'

后续 P4 演进（如果需求）：
    - 改用宿主机 agent（http://host:8888/run-docker）调用 docker
    - 或挂载 docker socket 进 api-bridge（牺牲安全性）

设计要点（给读者）：
    - 所有命令用纯 Python 生成（不调 shell），避免环境差异
    - build.sh 加执行权限（chmod +x），跨平台兼容
    - 提供 stop容器化函数（删除容器 + 清理网络）
==================================================================
"""
from __future__ import annotations

import asyncio
import json
import os
import shutil
from pathlib import Path
from typing import Iterable

import httpx

# api-bridge 容器内视角
_PROJECT_ROOT = Path(__file__).resolve().parents[2]


# LightRAG 镜像（与 docker-compose.yml 中一致）
LIGHTRAG_IMAGE = "ghcr.1ms.run/hkuds/lightrag:latest"

# LightRAG 实例启动需要等待的依赖（compose 网络中的服务名）
LIGHTRAG_DEPS = ["neo4j", "qdrant", "postgres"]


# ============================================================
# Docker run 命令生成
# ============================================================
def _build_run_command(
    container_name: str,
    port: int,
    workspace: str,
    workspace_dir: Path,
    rag_storage_dir: Path,
    inputs_dir: Path,
    prompts_dir: Path,
    host_data_root: str,
) -> str:
    """生成单条 docker run 命令（人类可读、多行）。

    参数：
        container_name: 容器名（如 lightrag-t_xxx-g01）
        port:           宿主机端口（v3.0 自动分配）
        workspace:      LightRAG 环境变量 WORKSPACE 的值（=Neo4j label + Qdrant collection 前缀）
        workspace_dir:  专题数据根目录（data/topics/<id>/）
        rag_storage_dir:LightRAG 派生数据目录
        inputs_dir:     LightRAG inputs 目录
        prompts_dir:    entity_type/*.yml 所在目录
        host_data_root: 宿主机上的 /app/data 等价的路径（让挂载工作）

    返回：
        str: 一条 docker run 命令（含换行 \\ 续行，方便复制粘贴）
    """
    # 把容器内路径转成宿主机路径（api-bridge 的 bind mount 让两边路径一致）
    host_prefix = "/app"  # 容器内 /app == 宿主机项目根

    # 容器名约定：lightrag-<ws_id 简化版>
    cmd = f"""docker run -d \\
  --name {container_name} \\
  --network lightrag-deploy_default \\
  --restart unless-stopped \\
  -p "127.0.0.1:{port}:9621" \\
  -v "{host_prefix}/data/topics/{workspace_dir.name}/rag_storage/{workspace}:/app/data/rag_storage" \\
  -v "{host_prefix}/data/topics/{workspace_dir.name}/inputs/{workspace}:/app/data/inputs" \\
  -v "{host_prefix}/data/prompts:/app/data/prompts" \\
  -v "{host_prefix}/.env:/app/.env:ro" \\
  -e WORKSPACE="{workspace}" \\
  -e WORKING_DIR="/app/data/rag_storage" \\
  -e INPUT_DIR="/app/data/inputs" \\
  -e PROMPT_DIR="/app/data/prompts" \\
  -e HOST="0.0.0.0" \\
  -e PORT="9621" \\
  -e LLM_BINDING="openai" \\
  -e LLM_BINDING_HOST="${{LLM_BINDING_HOST:-https://api.siliconflow.cn/v1}}" \\
  -e LLM_BINDING_API_KEY="${{LLM_BINDING_API_KEY}}" \\
  -e LLM_MODEL="deepseek-ai/DeepSeek-V3" \\
  -e EMBEDDING_BINDING="openai" \\
  -e EMBEDDING_BINDING_HOST="${{EMBEDDING_BINDING_HOST:-https://api.siliconflow.cn/v1}}" \\
  -e EMBEDDING_BINDING_API_KEY="${{EMBEDDING_BINDING_API_KEY}}" \\
  -e EMBEDDING_MODEL="BAAI/bge-m3" \\
  -e EMBEDDING_DIM="1024" \\
  -e QDRANT_URL="http://qdrant:6333" \\
  -e NEO4J_URI="bolt://neo4j:7687" \\
  -e NEO4J_USERNAME="neo4j" \\
  -e NEO4J_PASSWORD="${{NEO4J_PASSWORD:-lightrag-localdev-neo4j}}" \\
  -e POSTGRES_HOST="postgres" \\
  -e POSTGRES_PORT="5432" \\
  -e POSTGRES_USER="${{POSTGRES_USER:-lightrag}}" \\
  -e POSTGRES_PASSWORD="${{POSTGRES_PASSWORD:-lightrag-localdev-pg}}" \\
  -e POSTGRES_DATABASE="${{POSTGRES_DATABASE:-lightrag}}" \\
  -e LIGHTRAG_KV_STORAGE="PGKVStorage" \\
  -e LIGHTRAG_DOC_STATUS_STORAGE="PGDocStatusStorage" \\
  -e SUMMARY_LANGUAGE="Chinese" \\
  -e ENTITY_EXTRACTION_USE_JSON="true" \\
  -e MAX_EXTRACTION_RECORDS="60" \\
  -e MAX_EXTRACTION_ENTITIES="30" \\
  {LIGHTRAG_IMAGE}"""
    return cmd


def generate_build_script(
    topic_id: str,
    ws_ids: list[str],
    ports: list[int],
    workspace_dirs: dict[str, str],
    prompt_profile: str = 'general_zh',
) -> str:
    """生成完整的 build.sh 脚本（教师一键启动全部 LightRAG 实例）。

    参数：
        prompt_profile: v3.0 P15 — 抽取 Prompt Profile 文件名（不含扩展名）。
                        写入每个 docker run 的 ENTITY_TYPE_PROMPT_FILE 环境变量。
                        例 'general_zh' → 'general_zh.yml'。

    返回：
        str: bash 脚本内容
    """
    lines = [
        "#!/usr/bin/env bash",
        "# ============================================================",
        f"# Auto-generated: 启动专题 {topic_id} 的 N+1 个 LightRAG 实例",
        f"# Generated by backend/services/lightrag_manager.py",
        "# 用途：教师首次启动 / 重启某专题的全部 LightRAG 容器",
        "# 行为：docker run -d 每个实例，启动后自动 join docker network lightrag-deploy_default",
        "# ============================================================",
        "set -euo pipefail",
        "",
        "echo '== LightRAG 实例启动脚本 =='",
        f"echo '专题: {topic_id}'",
        f"echo '实例数: {len(ws_ids)}'",
        f"echo '抽取 Profile: {prompt_profile}.yml'",
        "",
        "# 确保 docker 网络存在（compose 已创建，这里兜底）",
        "docker network inspect lightrag-deploy_default >/dev/null 2>&1 || docker network create lightrag-deploy_default",
        "",
    ]
    for i, (ws_id, port) in enumerate(zip(ws_ids, ports)):
        workspace_dir_name = topic_id
        # 第 0 个是 master，容器名加 -master 后缀方便辨识
        suffix = "-master" if i == 0 else f"-{ws_id.split('_')[-1]}"
        container_name = f"lightrag-{topic_id}{suffix}"
        # 容器内路径对应宿主机路径（api-bridge bind mount 让两边等价）
        ws_short = ws_id.split('_')[-1]  # g00_master / g01 / g02 ...
        host_ws_dir = f"/app/data/topics/{workspace_dir_name}"
        host_rag = f"{host_ws_dir}/rag_storage/{ws_id}"
        host_inputs = f"{host_ws_dir}/inputs/{ws_id}"

        lines.append(f"# ---- 实例 {i + 1}/{len(ws_ids)}: {ws_id} (port {port}) ----")
        lines.append(_build_run_command_inline(
            container_name=container_name,
            port=port,
            workspace=ws_id,
            host_rag=host_rag,
            host_inputs=host_inputs,
            prompt_profile=prompt_profile,
        ))
        lines.append("")

    lines.extend([
        "echo '== 全部 docker run 命令已发出，等待 10s 让 LightRAG 启动 =='",
        "sleep 10",
        "echo '== 启动完成。请在浏览器中打开 webviz 查看。'",
    ])
    return "\n".join(lines)


def _build_run_command_inline(
    container_name: str,
    port: int,
    workspace: str,
    host_rag: str,
    host_inputs: str,
    prompt_profile: str = 'general_zh',
) -> str:
    """单条 docker run 命令（紧凑无换行）。"""
    return (
        f'docker run -d '
        f'--name {container_name} '
        f'--network lightrag-deploy_default '
        f'--restart unless-stopped '
        f'-p "127.0.0.1:{port}:9621" '
        f'-v "{host_rag}:/app/data/rag_storage" '
        f'-v "{host_inputs}:/app/data/inputs" '
        f'-v "/app/data/prompts:/app/data/prompts" '
        f'-v "/app/.env:/app/.env:ro" '
        f'-e WORKSPACE="{workspace}" '
        f'-e WORKING_DIR="/app/data/rag_storage" '
        f'-e INPUT_DIR="/app/data/inputs" '
        f'-e PROMPT_DIR="/app/data/prompts" '
        f'-e HOST="0.0.0.0" '
        f'-e PORT="9621" '
        f'-e LLM_BINDING="openai" '
        f'-e LLM_BINDING_HOST="${{LLM_BINDING_HOST:-https://api.siliconflow.cn/v1}}" '
        f'-e LLM_BINDING_API_KEY="${{LLM_BINDING_API_KEY}}" '
        f'-e LLM_MODEL="deepseek-ai/DeepSeek-V3" '
        f'-e EMBEDDING_BINDING="openai" '
        f'-e EMBEDDING_BINDING_HOST="${{EMBEDDING_BINDING_HOST:-https://api.siliconflow.cn/v1}}" '
        f'-e EMBEDDING_BINDING_API_KEY="${{EMBEDDING_BINDING_API_KEY}}" '
        f'-e EMBEDDING_MODEL="BAAI/bge-m3" '
        f'-e EMBEDDING_DIM="1024" '
        f'-e QDRANT_URL="http://qdrant:6333" '
        f'-e NEO4J_URI="bolt://neo4j:7687" '
        f'-e NEO4J_USERNAME="neo4j" '
        f'-e NEO4J_PASSWORD="${{NEO4J_PASSWORD:-lightrag-localdev-neo4j}}" '
        f'-e POSTGRES_HOST="postgres" '
        f'-e POSTGRES_PORT="5432" '
        f'-e POSTGRES_USER="${{POSTGRES_USER:-lightrag}}" '
        f'-e POSTGRES_PASSWORD="${{POSTGRES_PASSWORD:-lightrag-localdev-pg}}" '
        f'-e POSTGRES_DATABASE="${{POSTGRES_DATABASE:-lightrag}}" '
        f'-e LIGHTRAG_KV_STORAGE="PGKVStorage" '
        f'-e LIGHTRAG_DOC_STATUS_STORAGE="PGDocStatusStorage" '
        f'-e SUMMARY_LANGUAGE="Chinese" '
        f'-e ENTITY_EXTRACTION_USE_JSON="true" '
        f'-e ENTITY_TYPE_PROMPT_FILE="{prompt_profile}.yml" '
        f'-e MAX_EXTRACTION_RECORDS="60" '
        f'-e MAX_EXTRACTION_ENTITIES="30" '
        f'{LIGHTRAG_IMAGE}'
    )


def write_build_script(topic_id: str, ws_ids: list[str], ports: list[int]) -> Path:
    """生成 build.sh 并写到 data/topics/<id>/build.sh。"""
    workspace_dirs = {ws: f"data/topics/{topic_id}" for ws in ws_ids}
    # v3.0 P15：从 config/topics/<id>.json 读 promptProfile（如失败 fallback 到 general_zh）
    try:
        import json as _json
        cfg_path = _PROJECT_ROOT / "config" / "topics" / f"{topic_id}.json"
        cfg_json = _json.loads(cfg_path.read_text(encoding="utf-8"))
        prompt_profile = (cfg_json.get("meta") or {}).get("promptProfile") or "general_zh"
    except Exception:
        prompt_profile = "general_zh"
    script = generate_build_script(topic_id, ws_ids, ports, workspace_dirs, prompt_profile=prompt_profile)
    out_path = _PROJECT_ROOT / "data" / "topics" / topic_id / "build.sh"
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(script, encoding="utf-8")
    # 加可执行权限（Windows 上无意义但不报错）
    try:
        out_path.chmod(0o755)
    except OSError:
        pass
    return out_path


def write_stop_script(topic_id: str, ws_ids: list[str]) -> Path:
    """生成 stop.sh —— 停止并删除某专题的全部 LightRAG 容器。"""
    lines = [
        "#!/usr/bin/env bash",
        f"# Auto-generated: 停止并删除专题 {topic_id} 的全部 LightRAG 实例",
        "set -euo pipefail",
        "",
    ]
    for ws_id in ws_ids:
        suffix = "-master" if "master" in ws_id else f"-{ws_id.split('_')[-1]}"
        container_name = f"lightrag-{topic_id}{suffix}"
        lines.append(f"docker rm -f {container_name} 2>/dev/null || true")
    lines.append("echo '停止完成'")
    out_path = _PROJECT_ROOT / "data" / "topics" / topic_id / "stop.sh"
    out_path.write_text("\n".join(lines), encoding="utf-8")
    try:
        out_path.chmod(0o755)
    except OSError:
        pass
    return out_path


# ============================================================
# 健康检查（轮询 LightRAG /health 端点）
# ============================================================
async def check_lightrag_health(port: int, timeout: float = 2.0) -> dict:
    """轮询 LightRAG HTTP /health 端点，返回 {ready: bool, info: {...}}"""
    url = f"http://127.0.0.1:{port}/health"
    try:
        async with httpx.AsyncClient(timeout=timeout) as client:
            r = await client.get(url)
            if r.status_code == 200:
                data = r.json()
                return {
                    "ready": data.get("status") == "healthy",
                    "info": data,
                }
    except (httpx.RequestError, httpx.TimeoutException):
        pass
    return {"ready": False, "info": None}


async def wait_all_ready(ports: list[int], max_wait: int = 120) -> dict:
    """等待所有 LightRAG 实例健康（轮询 /health）。

    返回：
        dict: {ready: [port1, port2...], not_ready: [...]}
    """
    deadline = asyncio.get_event_loop().time() + max_wait
    ready_set: set[int] = set()
    while True:
        # 并发查询所有端口
        results = await asyncio.gather(*[check_lightrag_health(p) for p in ports])
        for port, r in zip(ports, results):
            if r["ready"]:
                ready_set.add(port)
        if len(ready_set) == len(ports):
            return {"ready": list(ready_set), "not_ready": [], "all_ready": True}
        if asyncio.get_event_loop().time() >= deadline:
            not_ready = [p for p in ports if p not in ready_set]
            return {"ready": list(ready_set), "not_ready": not_ready, "all_ready": False}
        await asyncio.sleep(2)