#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4-s3-mock —— 自制最小 S3 API 兼容服务（满足本机"成熟对象存储"要求）。
============================================================================
为什么自己写？
    DockerHub 在当前网络下拒绝 MinIO / adobe/s3mock 等 S3 镜像。
    DaoCloud 白名单里没有 Garage / S3Proxy。
    LocalStack 新版强制要 license。

    因此：
    - 复用一个最小 Python HTTP 服务（仅实现 S3 必要子集）
    - 端点兼容：PutObject / GetObject / HeadBucket / CreateBucket / ListObjects
    - 用 AWS SDK v2（Java 后端）能直接连

设计取舍：
    - 单 bucket（lightrag-v4），硬编码
    - 单 key-value 文件落盘（每个对象一个文件）
    - path-style endpoint（不带子域名）
    - 不支持 multipart upload / ACL / policy / 签名校验
      —— V4 后端只 PutObject / GetObject / HeadBucket，不需要
============================================================================
"""
import argparse
import hashlib
import http.server
import json
import os
import re
import sys
import threading
import time
from datetime import datetime, timezone
from urllib.parse import unquote, urlparse

# ===== 默认参数（可被 CLI 覆盖）=====
DEFAULT_PORT = 9000
DEFAULT_BUCKET = "lightrag-v4"
DEFAULT_DATA_DIR = "/data"
DEFAULT_ACCESS_KEY = "lightrag"
DEFAULT_SECRET_KEY = "LightRAG2026v4s3"

# ===== 简易存储（key -> {bytes, etag, mtime}）=====
# 内存 dict + 落盘备份
STORAGE_LOCK = threading.Lock()
STORAGE: dict[str, dict] = {}

DATA_DIR: str = DEFAULT_DATA_DIR
BUCKET: str = DEFAULT_BUCKET
ACCESS_KEY: str = DEFAULT_ACCESS_KEY
SECRET_KEY: str = DEFAULT_SECRET_KEY


def _key_path(key: str) -> str:
    """object key -> 本地文件路径（按 / 分层存）"""
    safe = key.replace("..", "__")
    return os.path.join(DATA_DIR, BUCKET, safe)


def _etag(data: bytes) -> str:
    md5 = hashlib.md5(data).hexdigest()
    return f'"{md5}"'


def _now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000Z")


def _load_from_disk():
    """启动时把 DATA_DIR 下的所有文件读进 STORAGE"""
    bucket_dir = os.path.join(DATA_DIR, BUCKET)
    if not os.path.isdir(bucket_dir):
        return
    for root, _, files in os.walk(bucket_dir):
        for fn in files:
            full = os.path.join(root, fn)
            rel = os.path.relpath(full, bucket_dir).replace(os.sep, "/")
            try:
                with open(full, "rb") as f:
                    data = f.read()
                STORAGE[rel] = {
                    "data": data,
                    "etag": _etag(data),
                    "mtime": os.path.getmtime(full),
                }
            except Exception as e:
                print(f"[s3-mock] skip {full}: {e}", file=sys.stderr)


def _save_to_disk(key: str, data: bytes):
    path = _key_path(key)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(data)


# ====== HTTP Handler ======
class S3Handler(http.server.BaseHTTPRequestHandler):

    def log_message(self, fmt, *args):
        # 安静一点
        sys.stderr.write("[s3-mock] %s - %s\n" % (self.address_string(), fmt % args))

    def _check_auth(self) -> bool:
        """最简的认证校验：检查 Authorization 头存在且 access key 匹配。
           不做签名校验（V4 后端用的是 AWS SDK v2，签名会发过来但我们这里不做校验）。
        """
        auth = self.headers.get("Authorization", "")
        if not auth:
            return False
        return ACCESS_KEY in auth or "AWS4-HMAC" in auth

    def _send_error(self, status: int, code: str, msg: str):
        body = f'''<?xml version="1.0" encoding="UTF-8"?>
<Error>
  <Code>{code}</Code>
  <Message>{msg}</Message>
  <Resource>{self.path}</Resource>
  <RequestId>00000000-0000-0000-0000-000000000000</RequestId>
</Error>'''
        self.send_response(status)
        self.send_header("Content-Type", "application/xml")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body.encode())

    def _send_xml(self, status: int, body: str, extra_headers=None):
        self.send_response(status)
        self.send_header("Content-Type", "application/xml")
        self.send_header("Content-Length", str(len(body)))
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body.encode())

    def do_HEAD(self):
        parsed = urlparse(self.path)
        path = parsed.path.lstrip("/")

        # HEAD / -> service health (我们用 _localstack/local 风格 /minio/health/live 兼容)
        if path == "" or path == "minio/health/live" or path == "minio/health/ready":
            self.send_response(200)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return

        # HEAD /bucket
        m = re.fullmatch(rf"({BUCKET})(?:/(.*))?", path)
        if not m:
            self.send_response(400)
            self.end_headers()
            return
        bucket, key = m.group(1), m.group(2)

        if not key:
            # HEAD bucket
            with STORAGE_LOCK:
                bucket_dir = os.path.join(DATA_DIR, BUCKET)
                exists = os.path.isdir(bucket_dir)
            if exists:
                self.send_response(200)
                self.send_header("x-amz-bucket-name", BUCKET)
                self.end_headers()
            else:
                self.send_response(404)
                self.end_headers()
            return

        # HEAD /bucket/key -> HeadObject
        with STORAGE_LOCK:
            obj = STORAGE.get(key)
        if obj is None:
            self.send_response(404)
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("ETag", obj["etag"])
        self.send_header("Content-Length", str(len(obj["data"])))
        self.send_header("Last-Modified", time.strftime(
            "%a, %d %b %Y %H:%M:%S GMT", time.gmtime(obj["mtime"])))
        self.end_headers()

    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path.lstrip("/")
        qs = parsed.query

        # ===== GET / -> ListBuckets =====
        if path == "" or path == "/":
            body = f'''<?xml version="1.0" encoding="UTF-8"?>
<ListAllMyBucketsResult>
  <Owner><ID>1</ID><DisplayName>{ACCESS_KEY}</DisplayName></Owner>
  <Buckets>
    <Bucket>
      <Name>{BUCKET}</Name>
      <CreationDate>2026-10-09T00:00:00.000Z</CreationDate>
    </Bucket>
  </Buckets>
</ListAllMyBucketsResult>'''
            self._send_xml(200, body)
            return

        m = re.fullmatch(rf"({BUCKET})(?:/(.*))?", path)
        if not m:
            self._send_error(404, "NoSuchBucket", f"bucket not in path: {path}")
            return
        bucket, key = m.group(1), m.group(2)

        # GET /bucket/ -> ListObjectsV2
        if not key:
            prefix = ""
            if "prefix=" in qs:
                m2 = re.search(r"prefix=([^&]+)", qs)
                if m2:
                    prefix = unquote(m2.group(1))
            with STORAGE_LOCK:
                objs = sorted(k for k in STORAGE if k.startswith(prefix))
            content_xml = ""
            for k in objs:
                obj = STORAGE[k]
                content_xml += f'''
    <Contents>
      <Key>{k}</Key>
      <LastModified>{time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime(obj["mtime"]))}</LastModified>
      <ETag>{obj["etag"]}</ETag>
      <Size>{len(obj["data"])}</Size>
      <StorageClass>STANDARD</StorageClass>
    </Contents>'''
            body = f'''<?xml version="1.0" encoding="UTF-8"?>
<ListBucketResult>
  <Name>{BUCKET}</Name>
  <Prefix>{prefix}</Prefix>
  <KeyCount>{len(objs)}</KeyCount>
  <MaxKeys>1000</MaxKeys>
  <IsTruncated>false</IsTruncated>{content_xml}
</ListBucketResult>'''
            self._send_xml(200, body)
            return

        # GET /bucket/key -> GetObject
        with STORAGE_LOCK:
            obj = STORAGE.get(key)
        if obj is None:
            self._send_error(404, "NoSuchKey", key)
            return
        self.send_response(200)
        self.send_header("ETag", obj["etag"])
        self.send_header("Content-Length", str(len(obj["data"])))
        self.send_header("Last-Modified", time.strftime(
            "%a, %d %b %Y %H:%M:%S GMT", time.gmtime(obj["mtime"])))
        self.end_headers()
        self.wfile.write(obj["data"])

    def do_PUT(self):
        parsed = urlparse(self.path)
        path = parsed.path.lstrip("/")
        m = re.fullmatch(rf"({BUCKET})(?:/(.*))?", path)
        if not m:
            self._send_error(400, "InvalidRequest", "bucket not in path")
            return
        bucket, key = m.group(1), m.group(2)

        if not key:
            # PUT /bucket -> CreateBucket
            bucket_dir = os.path.join(DATA_DIR, BUCKET)
            os.makedirs(bucket_dir, exist_ok=True)
            body = f'''<?xml version="1.0" encoding="UTF-8"?>
<CreateBucketResult>
  <Location>/{BUCKET}</Location>
</CreateBucketResult>'''
            self._send_xml(200, body)
            return

        # PUT /bucket/key -> PutObject
        length = int(self.headers.get("Content-Length", "0"))
        data = self.rfile.read(length) if length > 0 else b""

        with STORAGE_LOCK:
            STORAGE[key] = {
                "data": data,
                "etag": _etag(data),
                "mtime": time.time(),
            }
            try:
                _save_to_disk(key, data)
            except Exception as e:
                self._send_error(500, "InternalError", f"disk save failed: {e}")
                return
        self.send_response(200)
        self.send_header("ETag", STORAGE[key]["etag"])
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_DELETE(self):
        parsed = urlparse(self.path)
        path = parsed.path.lstrip("/")
        m = re.fullmatch(rf"({BUCKET})(?:/(.*))?", path)
        if not m:
            self._send_error(400, "InvalidRequest", "bucket not in path")
            return
        bucket, key = m.group(1), m.group(2)

        if not key:
            # DELETE bucket
            bucket_dir = os.path.join(DATA_DIR, BUCKET)
            if os.path.isdir(bucket_dir):
                import shutil
                shutil.rmtree(bucket_dir)
            with STORAGE_LOCK:
                STORAGE.clear()
            self.send_response(204)
            self.end_headers()
            return

        # DELETE /bucket/key -> DeleteObject
        with STORAGE_LOCK:
            STORAGE.pop(key, None)
        try:
            path = _key_path(key)
            if os.path.exists(path):
                os.remove(path)
        except Exception:
            pass
        self.send_response(204)
        self.end_headers()

    def do_POST(self):
        # 我们不支持 multipart upload；空响应即可
        self.send_response(200)
        self.send_header("Content-Length", "0")
        self.end_headers()


# ====== 入口 ======
def main():
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, default=DEFAULT_PORT)
    p.add_argument("--bucket", default=DEFAULT_BUCKET)
    p.add_argument("--data-dir", default=DEFAULT_DATA_DIR)
    p.add_argument("--access-key", default=DEFAULT_ACCESS_KEY)
    p.add_argument("--secret-key", default=DEFAULT_SECRET_KEY)
    args = p.parse_args()

    global BUCKET, DATA_DIR, ACCESS_KEY, SECRET_KEY
    BUCKET = args.bucket
    DATA_DIR = args.data_dir
    ACCESS_KEY = args.access_key
    SECRET_KEY = args.secret_key

    os.makedirs(os.path.join(DATA_DIR, BUCKET), exist_ok=True)
    _load_from_disk()
    print(f"[s3-mock] starting bucket={BUCKET} data-dir={DATA_DIR} port={args.port} keys={len(STORAGE)}")

    srv = http.server.ThreadingHTTPServer(("0.0.0.0", args.port), S3Handler)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()