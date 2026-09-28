#!/usr/bin/env python3
"""直接调 settings.update_settings 看哪里出错。"""
import os, sys, json
sys.path.insert(0, '/app')
from backend.services import settings

# 1. 看现状
data = settings._read_settings_file()
print('BEFORE:', json.dumps(data['llm'], ensure_ascii=False))

# 2. 模拟一次 PUT
patch = {
    'llm': {
        'protocol': 'openai',
        'bindingHost': 'https://a.com',
        'endpoint': '/v1/chat/completions',
        'modelName': 'x',
        'apiKey': '',
    }
}
print('PATCH:', patch)
r = settings.update_settings(patch)
print('RETURN.llm:', json.dumps(r['llm'], ensure_ascii=False))

# 3. 看磁盘
data2 = settings._read_settings_file()
print('AFTER:', json.dumps(data2['llm'], ensure_ascii=False))