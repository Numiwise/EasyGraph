#!/usr/bin/env python3
# -*- coding: utf-8 -*-
import urllib.request, json, os
TOKEN = os.environ['BRIDGE_TOKEN']
base = 'http://127.0.0.1:9630'

# 1) PUT 写入明文 API key（前端用法）
body = json.dumps({
    'llm': {
        'provider': 'openai',
        'bindingHost': 'https://api.siliconflow.cn/v1',
        'modelName': 'deepseek-ai/DeepSeek-V3',
        'apiKey': 'sk-1234567890abcdefghij',
    },
    'embedding': {
        'apiKey': 'sk-embedding-9876543210fedcba',
    },
}, ensure_ascii=False).encode('utf-8')
req = urllib.request.Request(f'{base}/api/settings', data=body,
    headers={'X-Bridge-Token': TOKEN, 'Content-Type': 'application/json; charset=utf-8'},
    method='PUT')
r = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('PUT 后 GET:')
print(json.dumps(r, ensure_ascii=False, indent=2))

# 2) GET 验证掩码
req = urllib.request.Request(f'{base}/api/settings', headers={'X-Bridge-Token': TOKEN})
r = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('\n二次 GET（应仍是掩码）:')
print(f"  llm.apiKey: {r['llm']['apiKey']}")
print(f"  embedding.apiKey: {r['embedding']['apiKey']}")

# 3) /status
req = urllib.request.Request(f'{base}/api/settings/status', headers={'X-Bridge-Token': TOKEN})
status = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('\n/status:')
print(json.dumps(status, ensure_ascii=False, indent=2))

# 4) reveal-key 解密
body = json.dumps({'section': 'llm', 'reason': 'frontend 显示完整按钮测试'})
req = urllib.request.Request(f'{base}/api/settings/reveal-key', data=body.encode('utf-8'),
    headers={'X-Bridge-Token': TOKEN, 'Content-Type': 'application/json; charset=utf-8'},
    method='POST')
r = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('\nreveal-key llm:')
print(f"  masked: {r.get('masked')}")
print(f"  plainKey 前 6: {r.get('plainKey','')[:6]}...后 4: {r.get('plainKey','')[-4:]}")

# 5) /test/llm（发请求到硅基流动看连通）
req = urllib.request.Request(f'{base}/api/settings/test/llm',
    headers={'X-Bridge-Token': TOKEN}, method='POST')
r = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('\ntest/llm:')
print(json.dumps(r, ensure_ascii=False, indent=2))

# 6) /test/embedding
req = urllib.request.Request(f'{base}/api/settings/test/embedding',
    headers={'X-Bridge-Token': TOKEN}, method='POST')
r = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('\ntest/embedding:')
print(json.dumps(r, ensure_ascii=False, indent=2))

# 7) 验证 settings.enc.json 真在容器内被加密
import subprocess
result = subprocess.run(['cat', '/app/config/settings.enc.json'], capture_output=True, text=True)
print('\nsettings.enc.json 原文（容器内）:')
print(result.stdout[:500])