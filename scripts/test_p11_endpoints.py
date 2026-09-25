#!/usr/bin/env python3
# -*- coding: utf-8 -*-
import urllib.request, urllib.parse, json, os
TOKEN = os.environ['BRIDGE_TOKEN']
base = 'http://127.0.0.1:9630'

req = urllib.request.Request(f'{base}/api/topics', headers={'X-Bridge-Token': TOKEN})
data = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
tid = data['topics'][0]['id']
print(f'使用专题 {tid}')
# 先 GET 详情拿真实 wsId
req2 = urllib.request.Request(f'{base}/api/topics/{urllib.parse.quote(tid)}', headers={'X-Bridge-Token': TOKEN})
topic = json.loads(urllib.request.urlopen(req2).read().decode('utf-8'))
ws = topic['wsIds'][0]
print(f'  ws={ws}')

# 1) 列该专题的文件
req = urllib.request.Request(f'{base}/api/topics/{urllib.parse.quote(tid)}/files', headers={'X-Bridge-Token': TOKEN})
files = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('files count:', len(files.get('files', [])))

# 2) 列 reuse-candidates
req = urllib.request.Request(f'{base}/api/topics/{urllib.parse.quote(tid)}/files/reuse-candidates', headers={'X-Bridge-Token': TOKEN})
rc = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('reuse-candidates count:', len(rc.get('candidates', [])))

# 3) 创建 ChatRecord
body = json.dumps({'wsId': ws, 'title': '测试对话', 'messages': [{'role':'user','text':'hi','ts':1234}], 'entities': []}, ensure_ascii=False).encode('utf-8')
req = urllib.request.Request(f'{base}/api/topics/{urllib.parse.quote(tid)}/chats', data=body, headers={'X-Bridge-Token': TOKEN, 'Content-Type': 'application/json; charset=utf-8'}, method='POST')
chat = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('chat created:', chat['id'], 'msg count:', chat['messageCount'])
cid = chat['id']

# 4) 列 chats
req = urllib.request.Request(f'{base}/api/topics/{urllib.parse.quote(tid)}/chats', headers={'X-Bridge-Token': TOKEN})
chats = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('chat list len:', len(chats['chats']))

# 5) PATCH 追加消息
patch = json.dumps({'messages': [{'role':'user','text':'hi','ts':1},{'role':'assistant','text':'hello','ts':2}], 'entities':['nodeA']}, ensure_ascii=False).encode('utf-8')
req = urllib.request.Request(f'{base}/api/topics/{urllib.parse.quote(tid)}/chats/{cid}', data=patch, headers={'X-Bridge-Token': TOKEN, 'Content-Type': 'application/json; charset=utf-8'}, method='PATCH')
patched = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('patched messageCount:', patched['messageCount'])

# 6) GET 单个
req = urllib.request.Request(f'{base}/api/topics/{urllib.parse.quote(tid)}/chats/{cid}', headers={'X-Bridge-Token': TOKEN})
single = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('single chat messages len:', len(single['messages']))
print('single chat entities:', single['entities'])

# 7) DELETE
req = urllib.request.Request(f'{base}/api/topics/{urllib.parse.quote(tid)}/chats/{cid}', headers={'X-Bridge-Token': TOKEN}, method='DELETE')
result = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print('delete result:', result)

# 8) 缓存验证
import time
url = f'{base}/api/types?ws={urllib.parse.quote(ws)}'
req = urllib.request.Request(url, headers={'X-Bridge-Token': TOKEN})
t1 = time.time()
_ = urllib.request.urlopen(req).read()
t2 = time.time()
req = urllib.request.Request(url, headers={'X-Bridge-Token': TOKEN})
_ = urllib.request.urlopen(req).read()
t3 = time.time()
print(f'types 首次 {(t2-t1)*1000:.1f}ms / 二次 {(t3-t2)*1000:.1f}ms (命中缓存应更短)')