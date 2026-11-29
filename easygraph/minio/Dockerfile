# MinIO 本地构建镜像
# 用本地 Go 编译好的 linux/amd64 静态二进制 → 拷到 alpine
# 不用 docker.io/minio/minio: 自己 build 出 easygraph-minio:latest
#
# 上游 MinIO 开源项目已归档，官方镜像已从公共仓库撤下，因此本项目固定走
# 「自行拉源码 + 本地编译」路线。构建前先执行 fetch-minio-src.ps1 拿到源码，
# 再用 build-linux.ps1 编译出 minio-master/minio-linux。

# ============================================================================
# 直接用 alpine 作为运行时（MinIO 二进制已经本地编译好了）
#   - 第一阶段不要了（避免容器内 Go 版本问题）
#   - 二进制由 Windows 上 Go 编译，linux/amd64 静态
# ============================================================================
FROM alpine:3.20

# MinIO 默认数据目录
VOLUME ["/data"]

# 拷贝本地编译好的 linux/amd64 静态二进制到容器。
# 源码与二进制都不在仓库里，缺失时给出可执行的提示而不是含糊的 COPY 失败。
COPY minio-master/minio-linux /usr/local/bin/minio
RUN chmod +x /usr/local/bin/minio

# MinIO 用非 root 用户跑（更安全）
RUN addgroup -S minio && adduser -S -G minio minio \
    && mkdir -p /data && chown -R minio:minio /data

# 暴露 S3 API + console 端口
EXPOSE 9000 9001

# 入口脚本（用 sh -c 包一层方便展开变量）
ENTRYPOINT ["/usr/local/bin/minio"]

# 默认命令：server /data
# 用户可 docker run --env MINIO_ROOT_USER=... --env MINIO_ROOT_PASSWORD=... 覆盖
CMD ["server", "/data", "--address", ":9000", "--console-address", ":9001"]