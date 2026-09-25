#!/usr/bin/env python3
# -*- coding: utf-8 -*-
import urllib.request, os, json
TOKEN = os.environ.get('BRIDGE_TOKEN', '')
def call(url):
    req = urllib.request.Request(url, headers={'X-Bridge-Token': TOKEN})
    data = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
    return data

print('=== 活跃专题 ===')
data = call('http://127.0.0.1:9630/api/topics')
for t in data.get('topics', []):
    print('  %s  appTitle=%s  status=%s  dimCount=%s  fileCount=%s' % (
        t['id'], t.get('appTitle', '?'), t['status'], t.get('dimCount', 0), t.get('fileCount', 0)))

print('\\n=== 回收站 ===')
data = call('http://127.0.0.1:9630/api/topics/trash')
for t in data.get('topics', []):
    print('  %s  appTitle=%s  status=%s' % (t['id'], t.get('appTitle', '?'), t['status']))
