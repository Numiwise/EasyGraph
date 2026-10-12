# ============================================================
# v4-s3-mock —— 自制 S3 mock 容器（V4 对象存储）
# ============================================================
# 镜像：python:3.11-slim（DaoCloud 镜像白名单里有）
# 数据卷：/data（持久化 S3 文件）
# 端口：9000（S3 API，兼容 path-style endpoint）
# ============================================================

FROM python:3.11-slim

WORKDIR /app

# 把 server.py 拷进来
COPY server.py /app/server.py

# 数据目录
RUN mkdir -p /data/lightrag-v4

EXPOSE 9000

# 默认参数：port=9000，bucket=lightrag-v4，data-dir=/data
CMD ["python", "-u", "/app/server.py", \
     "--port", "9000", \
     "--bucket", "lightrag-v4", \
     "--data-dir", "/data", \
     "--access-key", "lightrag", \
     "--secret-key", "LightRAG2026v4s3"]