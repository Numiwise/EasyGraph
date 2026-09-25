#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""端到端流程测试：创建 → 上传 → 启动构建 → 验证 build.sh"""
import urllib.request, urllib.parse, os, json, subprocess

TOKEN = os.environ.get('BRIDGE_TOKEN', '')
BASE = 'http://127.0.0.1:9630'


def post(path, body=None, multipart_body=None, multipart_type=None):
    headers = {'X-Bridge-Token': TOKEN}
    data = None
    if multipart_body is not None:
        data = multipart_body
        headers['Content-Type'] = multipart_type
    elif body is not None:
        data = json.dumps(body, ensure_ascii=False).encode('utf-8')
        headers['Content-Type'] = 'application/json; charset=utf-8'
    req = urllib.request.Request(BASE + path, data=data,
                                 headers=headers, method='POST')
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, json.loads(r.read().decode('utf-8'))
    except urllib.error.HTTPError as e:
        return e.code, {'__error__': True, 'body': e.read().decode('utf-8', errors='replace')}


def get(path):
    req = urllib.request.Request(BASE + path,
                                 headers={'X-Bridge-Token': TOKEN}, method='GET')
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, json.loads(r.read().decode('utf-8'))
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode('utf-8', errors='replace')


def make_multipart(files, boundary):
    body = b''
    for f in files:
        body += ('--' + boundary + '\r\n').encode('utf-8')
        body += ('Content-Disposition: form-data; name="files"; filename="' +
                 f['name'] + '"\r\n').encode('utf-8')
        body += b'Content-Type: text/markdown\r\n\r\n'
        body += f['content']
        body += b'\r\n'
    body += ('--' + boundary + '--\r\n').encode('utf-8')
    return body


print('=== 1) 创建专题 ===')
status, r = post('/api/topics', {'appTitle': 'tea-test', 'dimCount': 3})
print(f'  status={status}, topic_id={r.get("id")}, wsIds={r.get("wsIds")}')
topic_id = r['id']

print('\n=== 2) 上传文件到第 1 维 (g01) ===')
boundary = '----WebKitFormBoundaryXYZ'
md1 = ('# 茶人\n\n'
       '陆羽著《茶经》，是中国第一部茶学专著。\n'
       '苏轼"从来佳茗似佳人"，道尽茶趣。\n').encode('utf-8')
mp_body = make_multipart([{'name': 'tea-people.md', 'content': md1}], boundary)
status, r = post(f'/api/topics/{urllib.parse.quote(topic_id)}/dims/1/files',
                 multipart_body=mp_body,
                 multipart_type='multipart/form-data; boundary=' + boundary)
print(f'  status={status}, body={json.dumps(r, ensure_ascii=False, indent=2)[:600]}')

print('\n=== 3) 上传文件到第 2 维 (g02) ===')
md2 = ('# 茶器\n\n'
       '紫砂壶：宜兴紫砂，自明代起盛名。\n'
       '盖碗：清代以来流行，三才碗配托盘。\n').encode('utf-8')
mp_body2 = make_multipart([{'name': 'tea-ware.md', 'content': md2}], boundary)
status, r = post(f'/api/topics/{urllib.parse.quote(topic_id)}/dims/2/files',
                 multipart_body=mp_body2,
                 multipart_type='multipart/form-data; boundary=' + boundary)
print(f'  status={status}, body={json.dumps(r, ensure_ascii=False, indent=2)[:600]}')

print('\n=== 4) 调 POST /api/topics/{id}/storage/link-master ===')
status, r = post(f'/api/topics/{urllib.parse.quote(topic_id)}/storage/link-master')
print(f'  status={status}, body={json.dumps(r, ensure_ascii=False)[:300]}')

print('\n=== 5) 调 POST /api/topics/{id}/build ===')
status, r = post(f'/api/topics/{urllib.parse.quote(topic_id)}/build')
print(f'  status={status}, body={json.dumps(r, ensure_ascii=False, indent=2)[:1200]}')
script_path = r.get('scriptPath', '')

print('\n=== 6) 验证目录结构 ===')
result = subprocess.run(['ls', '-la', f'/app/data/topics/{topic_id}'],
                        capture_output=True, text=True)
print(f'  data/topics/<id>/:\n{result.stdout or result.stderr}')

print('\n=== 7) 验证 build.sh 内容前 12 行 ===')
if script_path and os.path.exists(script_path):
    with open(script_path, 'r', encoding='utf-8') as fp:
        lines = fp.readlines()[:14]
    print('  ' + ''.join('  ' + l for l in lines))
else:
    print(f'  build.sh not found at {script_path}')

print('\n=== 8) 查 GET /api/topics/{id} 详情 ===')
status, r = get(f'/api/topics/{urllib.parse.quote(topic_id)}')
print(f'  status={status}')
print(f'  appTitle={r.get("appTitle")}, status={r.get("status")}, fileCount={r.get("fileCount")}, ports={r.get("wsPorts")}')

print('\n=== 9) 查 GET /api/topics/{id}/build/status ===')
status, r = get(f'/api/topics/{urllib.parse.quote(topic_id)}/build/status')
print(f'  status={status}, body={json.dumps(r, ensure_ascii=False, indent=2)[:600]}')

print('\n=== 10) 清理（软删除） ===')
req = urllib.request.Request(BASE + f'/api/topics/{urllib.parse.quote(topic_id)}',
                             headers={'X-Bridge-Token': TOKEN}, method='DELETE')
try:
    with urllib.request.urlopen(req, timeout=10) as resp:
        print(f'  delete status={resp.status}')
except urllib.error.HTTPError as e:
    print(f'  delete error: {e.code} {e.read().decode("utf-8", errors="replace")[:200]}')
