#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""端到端验证 /api/llm/chat/stream 三种协议。"""
import urllib.request, urllib.parse, json, os, time
TOKEN = os.environ['BRIDGE_TOKEN']
BASE = 'http://127.0.0.1:9630'


def post_stream(path, body):
    req = urllib.request.Request(BASE + path,
        data=json.dumps(body, ensure_ascii=False).encode('utf-8'),
        headers={'X-Bridge-Token': TOKEN, 'Content-Type': 'application/json; charset=utf-8'},
        method='POST')
    return urllib.request.urlopen(req, timeout=30)


def put_settings(payload):
    req = urllib.request.Request(BASE + '/api/settings',
        data=json.dumps(payload, ensure_ascii=False).encode('utf-8'),
        headers={'X-Bridge-Token': TOKEN, 'Content-Type': 'application/json; charset=utf-8'},
        method='PUT')
    urllib.request.urlopen(req).read()


# 1) 先配一个 SiliconFlow（OpenAI 兼容）key（用 fake key，仅验证请求格式）
print('=== 1) PUT OpenAI 兼容配置 ===')
put_settings({'llm': {
    'protocol': 'openai',
    'bindingHost': 'https://api.siliconflow.cn',
    'endpoint': '/v1/chat/completions',
    'modelName': 'deepseek-ai/DeepSeek-V3',
    'apiKey': 'sk-fake-test-1234567890',
}})

# 2) 调 /api/llm/chat/stream
print('\n=== 2) POST /api/llm/chat/stream (OpenAI 协议 + fake key) ===')
body = {
    'messages': [
        {'role': 'system', 'content': '你是一个中文助手。'},
        {'role': 'user', 'content': '用一句话介绍北京。'},
    ],
    'temperature': 0.7,
    'max_tokens': 200,
}
try:
    r = post_stream('/api/llm/chat/stream', body)
    print(f'  status={r.status}')
    print(f'  content-type={r.headers.get("content-type")}')
    # 流式读 NDJSON
    chunks_data = []
    for line in r:
        if not line:
            continue
        try:
            obj = json.loads(line.decode('utf-8'))
            chunks_data.append(obj)
        except json.JSONDecodeError:
            continue
    print(f'  收到 {len(chunks_data)} 条 NDJSON')
    full = ''.join(o.get('delta', '') for o in chunks_data if isinstance(o, dict))
    last = chunks_data[-1] if chunks_data else {}
    print(f'  完整内容: {full[:120]!r}')
    print(f'  末尾: {json.dumps(last, ensure_ascii=False)[:200]}')
except urllib.error.HTTPError as e:
    print(f'  HTTP {e.code}')
    print(e.read().decode('utf-8')[:300])

# 3) Anthropic 协议
print('\n=== 3) PUT anthropic 配置 ===')
put_settings({'llm': {
    'protocol': 'anthropic',
    'bindingHost': 'https://api.anthropic.com',
    'endpoint': '/v1/messages',
    'modelName': 'claude-3-5-haiku-20241022',
    'apiKey': 'sk-ant-fake-test-1234',
}})

print('\n=== 4) POST /api/llm/chat/stream (anthropic 协议) ===')
try:
    r = post_stream('/api/llm/chat/stream', body)
    print(f'  status={r.status}')
    chunks_data = []
    for line in r:
        if not line:
            continue
        try:
            obj = json.loads(line.decode('utf-8'))
            chunks_data.append(obj)
        except json.JSONDecodeError:
            continue
    print(f'  收到 {len(chunks_data)} 条 NDJSON')
    last = chunks_data[-1] if chunks_data else {}
    print(f'  末尾: {json.dumps(last, ensure_ascii=False)[:200]}')
except urllib.error.HTTPError as e:
    print(f'  HTTP {e.code}')
    print(e.read().decode('utf-8')[:300])

# 5) Gemini 协议
print('\n=== 5) PUT gemini 配置 ===')
put_settings({'llm': {
    'protocol': 'gemini',
    'bindingHost': 'https://generativelanguage.googleapis.com',
    'endpoint': '/v1beta/models/gemini-2.0-flash-exp:streamGenerateContent',
    'modelName': 'gemini-2.0-flash-exp',
    'apiKey': 'AIza-fake-test',
}})

print('\n=== 6) POST /api/llm/chat/stream (gemini 协议) ===')
try:
    r = post_stream('/api/llm/chat/stream', body)
    print(f'  status={r.status}')
    chunks_data = []
    for line in r:
        if not line:
            continue
        try:
            obj = json.loads(line.decode('utf-8'))
            chunks_data.append(obj)
        except json.JSONDecodeError:
            continue
    print(f'  收到 {len(chunks_data)} 条 NDJSON')
    last = chunks_data[-1] if chunks_data else {}
    print(f'  末尾: {json.dumps(last, ensure_ascii=False)[:200]}')
except urllib.error.HTTPError as e:
    print(f'  HTTP {e.code}')
    print(e.read().decode('utf-8')[:300])

# 7) 未配置 LLM 时应返回明确错误
print('\n=== 7) 清空 LLM 配置 → POST /api/llm/chat/stream 应返回错误 ===')
put_settings({'llm': {
    'protocol': 'openai',
    'bindingHost': 'https://api.siliconflow.cn',
    'endpoint': '/v1/chat/completions',
    'modelName': 'deepseek-ai/DeepSeek-V3',
    'apiKey': '',
}})
try:
    r = post_stream('/api/llm/chat/stream', body)
    print(f'  status={r.status}')
    chunks_data = []
    for line in r:
        if not line:
            continue
        try:
            obj = json.loads(line.decode('utf-8'))
            chunks_data.append(obj)
        except json.JSONDecodeError:
            continue
    print(f'  收到 {chunks_data}')
except urllib.error.HTTPError as e:
    print(f'  HTTP {e.code}')
    print(e.read().decode('utf-8')[:300])

# 8) 清理：恢复默认
print('\n=== 8) 清理：恢复默认（清空 key） ===')
put_settings({'llm': {
    'protocol': 'openai',
    'bindingHost': 'https://api.siliconflow.cn',
    'endpoint': '/v1/chat/completions',
    'modelName': 'deepseek-ai/DeepSeek-V3',
    'apiKey': '',
}})