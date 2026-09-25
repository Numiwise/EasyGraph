#!/usr/bin/env python3
# -*- coding: utf-8 -*-
import urllib.request, urllib.parse, json, os
TOKEN = os.environ['BRIDGE_TOKEN']
tid = 't_1790299622_红楼梦'
url = 'http://127.0.0.1:9630/api/topics/' + urllib.parse.quote(tid)
req = urllib.request.Request(url, headers={'X-Bridge-Token': TOKEN})
d = json.loads(urllib.request.urlopen(req).read().decode('utf-8'))
print(json.dumps(d, ensure_ascii=False, indent=2)[:500])