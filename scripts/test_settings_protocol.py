#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""端到端验证 settings 扩展（endpoint / protocol / 旧版 bindingHost 拆分）。"""
import urllib.request, urllib.parse, json, os
TOKEN = os.environ['BRIDGE_TOKEN']
BASE = 'http://127.0.0.1:9630'


def post(path, body):
    req = urllib.request.Request(BASE + path,
        data=json.dumps(body, ensure_ascii=False).encode('utf-8'),
        headers={'X-Bridge-Token': TOKEN, 'Content-Type': 'application/json; charset=utf-8'},
        method='POST')
    with urllib.request.urlopen(req, timeout=30) as r:
        return r.status, json.loads(r.read().decode('utf-8'))


def put(path, body):
    req = urllib.request.Request(BASE + path,
        data=json.dumps(body, ensure_ascii=False).encode('utf-8'),
        headers={'X-Bridge-Token': TOKEN, 'Content-Type': 'application/json; charset=utf-8'},
        method='PUT')
    with urllib.request.urlopen(req, timeout=30) as r:
        return r.status, json.loads(r.read().decode('utf-8'))


def get(path):
    req = urllib.request.Request(BASE + path, headers={'X-Bridge-Token': TOKEN})
    with urllib.request.urlopen(req, timeout=30) as r:
        return r.status, json.loads(r.read().decode('utf-8'))


# 1) PUT 写入：anthropic 协议（Claude）+ endpoint 独立
print('=== 1) PUT anthropic 设置 ===')
status, r = put('/api/settings', {
    'llm': {
        'protocol': 'anthropic',
        'bindingHost': 'https://api.anthropic.com',
        'endpoint': '/v1/messages',
        'modelName': 'claude-3-5-haiku-20241022',
        'apiKey': 'sk-ant-fake-test-12345',
    },
    'embedding': {
        'protocol': 'openai',
        'bindingHost': 'https://api.openai.com',
        'endpoint': '/v1/embeddings',
        'modelName': 'text-embedding-3-small',
        'dim': 1536,
        'apiKey': 'sk-openai-fake-test-67890',
    },
})
print(f'  status={status}')
print(f'  llm.protocol={r["llm"]["protocol"]}, endpoint={r["llm"]["endpoint"]}')
print(f'  embedding.protocol={r["embedding"]["protocol"]}')
print(f'  llm.apiKey（掩码）: {r["llm"]["apiKey"]}')

# 2) GET 读出确认
print('\n=== 2) GET 读出 ===')
status, r = get('/api/settings')
print(f'  llm.bindingHost={r["llm"]["bindingHost"]}, endpoint={r["llm"]["endpoint"]}, protocol={r["llm"]["protocol"]}')
print(f'  llm.modelName={r["llm"]["modelName"]}')

# 3) 测试旧版 bindingHost 带 /v1 → 应自动拆分
print('\n=== 3) PUT 旧版 bindingHost（自动拆分测试） ===')
status, r = put('/api/settings', {
    'llm': {
        'protocol': 'openai',
        'bindingHost': 'https://api.openai.com/v1',  # 旧版：含 /v1
        'modelName': 'gpt-4o-mini',
        'apiKey': '',
    },
})
print(f'  status={status}')
print(f'  自动拆分后 bindingHost={r["llm"]["bindingHost"]}, endpoint={r["llm"]["endpoint"]}')

# 4) 测试自定义 URL（DeepSeek 等）
print('\n=== 4) PUT DeepSeek 自定义 ===')
status, r = put('/api/settings', {
    'llm': {
        'protocol': 'openai',
        'bindingHost': 'https://api.deepseek.com',
        'endpoint': '/v1/chat/completions',
        'modelName': 'deepseek-chat',
    },
})
print(f'  status={status}, endpoint={r["llm"]["endpoint"]}')

# 5) 测试智谱 /api/paas/v4 → endpoint 应包含完整路径
print('\n=== 5) PUT 智谱 GLM（兼容 /api/paas/v4） ===')
status, r = put('/api/settings', {
    'llm': {
        'protocol': 'openai',
        'bindingHost': 'https://open.bigmodel.cn/api/paas/v4',
        'modelName': 'glm-4-flash',
    },
})
print(f'  status={status}')
print(f'  自动拆分: bindingHost={r["llm"]["bindingHost"]}, endpoint={r["llm"]["endpoint"]}')

# 6) /test/llm 真实调用 anthropic 协议（应走到 x-api-key header）
print('\n=== 6) test/llm anthropic（无效 key 应得 401） ===')
status, r = put('/api/settings', {
    'llm': {
        'protocol': 'anthropic',
        'bindingHost': 'https://api.anthropic.com',
        'endpoint': '/v1/messages',
        'modelName': 'claude-3-5-haiku-20241022',
        'apiKey': 'sk-ant-test-invalid',
    },
})
status, r = post('/api/settings/test/llm', None)
print(f'  test/llm result: ok={r["ok"]}, message={r["message"][:120]}, latency_ms={r["latency_ms"]}')

# 7) test/llm Gemini（无效 key 应得 400 / 403）
print('\n=== 7) test/llm gemini（无效 key 应得 400/403） ===')
status, r = put('/api/settings', {
    'llm': {
        'protocol': 'gemini',
        'bindingHost': 'https://generativelanguage.googleapis.com',
        'modelName': 'gemini-2.0-flash-exp',
        'apiKey': 'AIza-test-invalid',
    },
})
status, r = post('/api/settings/test/llm', None)
print(f'  test/llm result: ok={r["ok"]}, message={r["message"][:120]}, latency_ms={r["latency_ms"]}')

# 8) 清理：恢复默认（清空 key）
print('\n=== 8) 清理：清空所有 key ===')
status, r = put('/api/settings', {
    'llm': {'bindingHost': 'https://api.siliconflow.cn', 'endpoint': '/v1/chat/completions', 'modelName': 'deepseek-ai/DeepSeek-V3'},
    'embedding': {'bindingHost': 'https://api.siliconflow.cn', 'endpoint': '/v1/embeddings', 'modelName': 'BAAI/bge-m3', 'dim': 1024},
})
print(f'  status={status}')