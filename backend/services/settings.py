#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
settings.py —— v3.0 P12 LLM / Embedding 设置存储（Fernet 加密）
==================================================================
背景（用户需求 #1）：
    v2.0 的 LLM/Embedding 配置写在 .env 文件里：
      - LLM_BINDING_HOST=...
      - LLM_BINDING_API_KEY=sk-xxxxxx
    问题：
      1) 教师不懂 .env 是什么 → 必须问程序员才能改
      2) API key 明文存文件 → 备份/上传时易泄漏
      3) 改完后无法"测试连通" → 出错难定位

    v3.0 解决方案：
      - 提供 SettingsView 页面让教师直接填
      - API key 用 Fernet 对称加密后存 settings.enc.json
      - Fernet 主密钥走环境变量 FERNET_KEY（不入 git）

行业实践（参考 dev.to "Fernet 本地凭据"）：
    - Fernet = AES-128 CBC + HMAC-SHA256 + 时间戳 + URL-safe base64
    - 多副本存储 Fernet 主密钥（防误删）
    - 加密值前缀 ENC: 标识"已加密"（防重复加密）

设计要点：
    - settings.enc.json 在 config/ 目录下，与 topics/ 平级
    - FERNET_KEY 从环境变量读（启动时若缺失 → 生成新 key 并提示）
    - 加密只针对敏感字段（apiKey、apiSecret），其他字段明文存（provider、model）
    - 返回前端的字段做掩码：保留前 4 + 后 4，中间 ***
"""
from __future__ import annotations

import json
import logging
import os
import secrets
import time
from pathlib import Path
from typing import Any

from cryptography.fernet import Fernet, InvalidToken


_LOG = logging.getLogger("lightrag.settings")

# ============================================================
# 文件位置
# ============================================================
# 项目根目录（与 backend/services/ 平级 → ../../）
_PROJECT_ROOT = Path(__file__).resolve().parents[2]
_CONFIG_DIR = _PROJECT_ROOT / "config"
_SETTINGS_FILE = _CONFIG_DIR / "settings.enc.json"

# Fernet 主密钥存储位置（多个候选，按优先级读）
_FERNET_KEY_PATHS = [
    _PROJECT_ROOT / ".env",                  # FERNET_KEY=...（开发）
    Path.home() / ".lightrag" / "fernet.key",  # 用户目录（生产/单机）
    _CONFIG_DIR / ".fernet_key",             # 项目内（最后兜底）
]


# ============================================================
# Fernet key 管理
# ============================================================
def _load_or_create_fernet_key() -> bytes:
    """从候选位置找 FERNET_KEY；都没有就生成新的写到项目内 .fernet_key。

    返回：bytes 类型的 Fernet key（Fernet.generate_key() 输出格式）。

    行业做法（dev.to Fernet 教程）：
        - 启动时尝试主位置 → 备份位置 → 都没有则生成
        - 生成的 key 同时写多个位置（防误删）
    """
    # 1) 优先：环境变量 FERNET_KEY
    env_key = os.environ.get("FERNET_KEY")
    if env_key:
        try:
            Fernet(env_key.encode())  # 验证格式
            return env_key.encode()
        except Exception as e:  # noqa: BLE001
            _LOG.warning("FERNET_KEY 环境变量无效：%s", e)

    # 2) 候选文件位置
    for p in _FERNET_KEY_PATHS:
        try:
            if p.name == ".env" and p.exists():
                # 从 .env 文件读 FERNET_KEY=
                with p.open("r", encoding="utf-8") as f:
                    for line in f:
                        if line.startswith("FERNET_KEY="):
                            v = line.split("=", 1)[1].strip().strip('"').strip("'")
                            try:
                                Fernet(v.encode())  # 验证
                                return v.encode()
                            except Exception:
                                pass
            elif p.exists() and p.is_file():
                v = p.read_text(encoding="utf-8").strip()
                try:
                    Fernet(v.encode())  # 验证
                    return v.encode()
                except Exception:
                    pass
        except OSError:
            continue

    # 3) 都没有 → 生成新 key，写到多个候选位置
    new_key = Fernet.generate_key()
    _CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    primary = _PROJECT_ROOT / ".fernet_key"
    primary.write_text(new_key.decode(), encoding="utf-8")
    try:
        primary.chmod(0o600)  # 仅所有者可读
    except OSError:
        pass
    user_key = Path.home() / ".lightrag" / "fernet.key"
    try:
        user_key.parent.mkdir(parents=True, exist_ok=True)
        user_key.write_text(new_key.decode(), encoding="utf-8")
        try:
            user_key.chmod(0o600)
        except OSError:
            pass
    except OSError:
        pass
    _LOG.warning("FERNET_KEY 缺失；已自动生成新 key 写到：%s 和 %s", primary, user_key)
    _LOG.warning("请妥善备份（误删会导致所有加密的 API key 永久丢失）！")
    return new_key


def _get_fernet() -> Fernet:
    """获取当前 Fernet 实例（自动从环境变量 / 候选文件读 key）。"""
    env_key = os.environ.get("FERNET_KEY")
    if env_key:
        try:
            return Fernet(env_key.encode())
        except Exception:
            pass
    key_bytes = _load_or_create_fernet_key()
    return Fernet(key_bytes)


# ============================================================
# 加密 / 解密辅助
# ============================================================
def encrypt_value(plaintext: str) -> str:
    """加密一个字符串值，返回 'ENC:gAAAAA...'。"""
    if not plaintext:
        return ""
    if plaintext.startswith("ENC:"):
        return plaintext  # 已经加密过，不重复
    f = _get_fernet()
    token = f.encrypt(plaintext.encode("utf-8"))
    return "ENC:" + token.decode("ascii")


def decrypt_value(ciphertext: str) -> str:
    """解密 'ENC:...' 格式；非 ENC 前缀原样返回（兼容旧数据）。"""
    if not ciphertext:
        return ""
    if not ciphertext.startswith("ENC:"):
        return ciphertext
    try:
        f = _get_fernet()
        plain = f.decrypt(ciphertext[4:].encode("ascii"))
        return plain.decode("utf-8")
    except InvalidToken:
        _LOG.warning("API key 解密失败（FERNET_KEY 变了？）。请重新输入。")
        return ""
    except Exception as e:  # noqa: BLE001
        _LOG.warning("解密异常：%s", e)
        return ""


# ============================================================
# 掩码（前端显示用）
# ============================================================
def mask_value(plaintext: str, keep: int = 4) -> str:
    """掩码一个字符串：保留前 keep + 后 keep，中间 *。

    示例：'sk-abc1234567890xyz' → 'sk-a**************xyz'
    """
    if not plaintext:
        return ""
    if len(plaintext) <= keep * 2:
        return "*" * len(plaintext)
    return plaintext[:keep] + "*" * (len(plaintext) - keep * 2) + plaintext[-keep:]


# ============================================================
# URL 解析（兼容旧版 bindingHost 带版本段）
# ============================================================
def _split_host_endpoint(url: str, current_endpoint: str = "") -> tuple[str, str]:
    """把 'https://api.openai.com/v1/chat/completions' 拆成
    ('https://api.openai.com', '/v1/chat/completions')。

    逻辑：
      1) 若 current_endpoint 已是非空，则 bindingHost 当作纯 baseURL（剥掉末尾 '/'）
      2) 否则按 "/" 切分路径：前 3 段（scheme://host）当 baseURL；其余当 endpoint
      3) 自动剥离常见的版本前缀：/v1, /v1/, /v2, /v2/, /v3/, /compatible-mode/v1
    """
    if not url:
        return "", current_endpoint
    url = url.strip()
    # 去末尾 /
    while url.endswith("/"):
        url = url[:-1]
    if current_endpoint:
        # 已有 endpoint，则 bindingHost 就是 baseURL
        return url, current_endpoint
    # 拆 scheme://host/path...
    # 找第一个 "://" 之后的第一个 "/"
    scheme_pos = url.find("://")
    if scheme_pos < 0:
        # 没有 scheme → 当成纯路径
        return "", url
    host_end = url.find("/", scheme_pos + 3)
    if host_end < 0:
        # 没有路径
        return url, ""
    host = url[:host_end]
    path = url[host_end:]
    # 把常见版本前缀识别出来
    parts = path.strip("/").split("/")
    if not parts or not parts[0]:
        return host, ""
    head = parts[0].lower()
    if head in ("v1", "v2", "v3", "v4", "v5"):
        # /v1/... → 第一个版本段划入 endpoint
        return host, "/" + "/".join(parts[:])
    if head == "compatible-mode" and len(parts) > 1 and parts[1].lower() in ("v1", "v2", "v3"):
        return host, "/" + "/".join(parts[:])
    if head == "api" and len(parts) > 1 and parts[1].lower() in ("paas", "v1", "v2"):
        # 智谱 /api/paas/v4/... → 完整路径算 endpoint
        return host, "/" + "/".join(parts[:])
    # 其他（如 /v1beta、/models）算 endpoint
    return host, "/" + "/".join(parts[:])


def mask_cipher(ciphertext: str, keep: int = 4) -> str:
    """对密文做掩码：保留 ENC: 前缀 + 前 keep + 后 keep + 中间 ***。

    用途：已经存入文件的 key，前端只展示掩码（不解密）。
    """
    if not ciphertext:
        return ""
    if not ciphertext.startswith("ENC:"):
        return mask_value(ciphertext, keep)
    body = ciphertext[4:]
    if len(body) <= keep * 2:
        return "ENC:" + "*" * len(body)
    return "ENC:" + body[:keep] + "***" + body[-keep:]


# ============================================================
# settings.enc.json 读写
# ============================================================
# 默认结构（与前端表单字段一一对应）
DEFAULT_SETTINGS = {
    "llm": {
        "provider": "openai",         # openai / anthropic / gemini / ollama / ...
        "protocol": "openai",         # 同 provider；实际发请求时按这个走
        "bindingHost": "https://api.siliconflow.cn",
        "endpoint": "/v1/chat/completions",  # 端点路径；不同供应商不同
        "modelName": "deepseek-ai/DeepSeek-V3",
        "apiKey": "",                 # ENC:...（加密）
    },
    "embedding": {
        "provider": "openai",
        "protocol": "openai",
        "bindingHost": "https://api.siliconflow.cn",
        "endpoint": "/v1/embeddings",
        "modelName": "BAAI/bge-m3",
        "apiKey": "",
        "dim": 1024,
    },
    "meta": {
        "updatedAt": None,
        "llmLastTestAt": None,
        "llmLastTestOk": None,
        "embeddingLastTestAt": None,
        "embeddingLastTestOk": None,
    }
}


def _read_settings_file() -> dict:
    """读 settings.enc.json；不存在返回默认。"""
    if not _SETTINGS_FILE.exists():
        return json.loads(json.dumps(DEFAULT_SETTINGS))  # 深拷贝
    try:
        raw = json.loads(_SETTINGS_FILE.read_text(encoding="utf-8"))
        # 合并默认值（防止新版本加字段）
        for k, v in DEFAULT_SETTINGS.items():
            if k not in raw:
                raw[k] = json.loads(json.dumps(v))
        return raw
    except (OSError, json.JSONDecodeError) as e:
        _LOG.warning("settings.enc.json 解析失败：%s，使用默认值", e)
        return json.loads(json.dumps(DEFAULT_SETTINGS))


def _write_settings_file(data: dict) -> None:
    """写 settings.enc.json（原子写：先 .tmp 再 rename）。"""
    _CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    tmp = _SETTINGS_FILE.with_suffix(".tmp")
    tmp.write_text(
        json.dumps(data, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    try:
        tmp.chmod(0o600)  # 仅所有者可读
    except OSError:
        pass
    tmp.replace(_SETTINGS_FILE)


def get_settings(plain_keys: bool = False) -> dict:
    """读所有设置（用于前端展示）。

    plain_keys=False（默认）：apiKey 返回掩码（不可见明文）。
    plain_keys=True：apiKey 返回明文（仅供后端调用 LLM 用）。
    """
    data = _read_settings_file()
    if plain_keys:
        # 解密返回明文（仅供 api-bridge 内部用）
        for sec in ("llm", "embedding"):
            if data[sec].get("apiKey"):
                data[sec]["apiKey"] = decrypt_value(data[sec]["apiKey"])
    else:
        # 掩码返回（前端展示）
        for sec in ("llm", "embedding"):
            if data[sec].get("apiKey"):
                data[sec]["apiKey"] = mask_cipher(data[sec]["apiKey"])
    return data


def update_settings(patch: dict) -> dict:
    """部分更新设置（前端 PUT 调用）。

    patch 形如：
      {
        "llm": {"provider": "...", "protocol": "...", "bindingHost": "...", "endpoint": "...", "modelName": "...", "apiKey": "..."},
        "embedding": {...}
      }
    若 patch 中某字段为空字符串 → 保留原值（不覆盖）。
    若 patch 中 apiKey 以 'ENC:' 开头 → 视为已是密文，直接存（用于 reveal-key 回写）。
    否则视为明文 → 加密存储。

    兼容性：旧版 bindingHost 可能含 "/v1" 后缀（如 https://api.openai.com/v1），
    本函数会自动剥掉（拆成 baseHost + endpoint）。
    """
    data = _read_settings_file()
    for sec in ("llm", "embedding"):
        if sec not in patch:
            continue
        # 兼容处理：把 bindingHost 中的 /v1 /v2/beta 等版本段剥离到 endpoint
        if "bindingHost" in patch[sec] and patch[sec]["bindingHost"]:
            host, ep = _split_host_endpoint(patch[sec]["bindingHost"], patch[sec].get("endpoint", ""))
            patch[sec]["bindingHost"] = host
            if ep and not patch[sec].get("endpoint"):
                patch[sec]["endpoint"] = ep
        for k, v in patch[sec].items():
            if v is None:
                continue
            if k == "apiKey":
                # 三种情形：
                #   - 空字符串 → 不覆盖（保留旧值；避免"显示完整后又提交"清空 key）
                #   - 已 ENC: 前缀 → 视为密文直接存
                #   - 普通明文 → 加密后存
                if v == "":
                    continue
                if v.startswith("ENC:"):
                    data[sec]["apiKey"] = v
                else:
                    data[sec]["apiKey"] = encrypt_value(v)
            else:
                data[sec][k] = v
    data["meta"]["updatedAt"] = time.time()
    _write_settings_file(data)
    # 返回掩码视图
    return get_settings(plain_keys=False)


def record_test_result(section: str, ok: bool, message: str = "") -> None:
    """记录连通测试结果（meta 字段）。"""
    data = _read_settings_file()
    if section in ("llm", "embedding"):
        data["meta"][f"{section}LastTestAt"] = time.time()
        data["meta"][f"{section}LastTestOk"] = ok
        data["meta"][f"{section}LastTestMessage"] = message[:200]
    data["meta"]["updatedAt"] = time.time()
    _write_settings_file(data)


# ============================================================
# 把明文设置注入到环境变量（供 LightRAG 容器继承）
# ============================================================
def export_to_env() -> dict:
    """把解密后的设置导出到 os.environ（供 api-bridge 调 LLM 用）。

    字段映射：
      LLM_BINDING       = provider   （兼容 V2 字段名）
      LLM_BINDING_HOST  = bindingHost（仅 baseURL，不再带 /v1）
      LLM_BINDING_API_KEY = apiKey
      LLM_MODEL         = modelName
      LLM_PROTOCOL      = protocol   （v3 新增：openai/anthropic/gemini）
      LLM_ENDPOINT      = endpoint   （v3 新增：路径）

      EMBEDDING_BINDING/BINDING_HOST/BINDING_API_KEY/MODEL/DIM 类似。
    """
    data = get_settings(plain_keys=True)
    mapping = {
        'llm': {
            'provider': 'LLM_BINDING',
            'bindingHost': 'LLM_BINDING_HOST',
            'modelName': 'LLM_MODEL',
            'apiKey': 'LLM_BINDING_API_KEY',
            'protocol': 'LLM_PROTOCOL',
            'endpoint': 'LLM_ENDPOINT',
        },
        'embedding': {
            'provider': 'EMBEDDING_BINDING',
            'bindingHost': 'EMBEDDING_BINDING_HOST',
            'modelName': 'EMBEDDING_MODEL',
            'apiKey': 'EMBEDDING_BINDING_API_KEY',
            'dim': 'EMBEDDING_DIM',
            'protocol': 'EMBEDDING_PROTOCOL',
            'endpoint': 'EMBEDDING_ENDPOINT',
        },
    }
    envs = {}
    for sec, fields in mapping.items():
        for k, env_name in fields.items():
            v = data[sec].get(k) or ""
            if v:
                os.environ[env_name] = str(v)
                envs[env_name] = str(v)
    return envs