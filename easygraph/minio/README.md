# MinIO 对象存储（本地构建）

`s3` 服务存放用户上传的原始文件（PDF / Word 等），抽取时从这里读。

## 为什么是「自己拉源码 + 本地编译」

上游 MinIO 开源项目已归档，官方镜像也一并从公共仓库撤下：

- `dl.min.io` 下载站返回 `410 Gone`，响应体明写 *"archived and no longer maintained"*；
- `minio/minio`（Docker Hub）、`bitnami/minio` 均已 `denied`；
- `ghcr.io/minio/minio` 仓库不存在。

所以本项目不再依赖任何现成的 MinIO 镜像，改为固定走源码构建路线：`easygraph/minio/Dockerfile` 从 `minio-master/` 里的静态二进制构建出 `easygraph-minio:latest`。

> 该源码是上游 `github.com/minio/minio` 的 **master 分支快照**（commit `7aac2a2c`，2026-02-12），**本项目从未修改过它**，只重命名过路径。因此把它从仓库里移出，改由脚本获取——省下约 36MB / 1300+ 文件的 clone 体积。

## 目录

| 文件 | 说明 |
|---|---|
| `fetch-minio-src.ps1` | 拉取上游源码到 `minio-master/`（不入仓库） |
| `build-linux.ps1` | 用本机 Go 编译 linux/amd64 静态二进制 → `minio-master/minio-linux` |
| `build-windows.cmd` | 用本机 Go 编译 Windows 二进制 → `minio-master/minio.exe`（仅调试用） |
| `Dockerfile` | 把 `minio-master/minio-linux` 打进 alpine → `easygraph-minio:latest` |

## 新机器上的步骤

```powershell
cd easygraph/minio

# 1) 拉源码（约 36MB，浅克隆）
.\fetch-minio-src.ps1

# 2) 编译 linux/amd64 静态二进制（需要 Go 1.24+）
.\build-linux.ps1

# 3) 构建镜像
docker build -t easygraph-minio:latest .
```

国内网络拉 GitHub 慢时，给脚本换镜像：

```powershell
.\fetch-minio-src.ps1 -Repo https://gitclone.com/github.com/minio/minio.git
.\fetch-minio-src.ps1 -Repo https://ghproxy.net/https://github.com/minio/minio.git
```

要固定到某个 release 而不是 master：

```powershell
.\fetch-minio-src.ps1 -Ref RELEASE.2025-10-15T17-29-55Z
```

### 不想装 Go？

`build-linux.ps1` 依赖本机的 `C:\Go\bin\go.exe`。没有 Go 时，用容器里的 Go 编译同样可行（镜像从 Docker Hub 拉）：

```powershell
docker run --rm -v "${PWD}:/src" -w /src golang:1.24-alpine `
  go build -o minio-master/minio-linux -tags=kqueue,dev .
```

## 已有 `easygraph-minio:latest` 镜像时

镜像已经在本机时不需要重复构建。`docker-compose.yml` 里 `s3` 服务用的是：

```yaml
image: easygraph-minio:latest
```

它**没有** `build:` 段，所以 `docker compose up` 不会自动构建——镜像缺失时容器会起不来，报 `pull access denied` 或 `no such image`。此时先执行上面的步骤 1~3。

## 端口与账号

| 项 | 值 |
|---|---|
| S3 API | `19000`（容器内 9000） |
| Web 控制台 | `19001`（容器内 9001） |
| 账号 / 密码 | `S3_ACCESS_KEY` / `S3_SECRET_KEY`，默认 `easygraph` / `LightRAG2026s3` |

backend 侧的 S3 配置（`S3_ENDPOINT` 等）由 compose 注入，指向容器网络内的 `http://s3:9000`。

## 许可

MinIO 为 **AGPL-3.0**。本项目只使用其二进制作为独立进程（容器内 `minio server`），未修改其源码、未与其静态链接，AGPL 的传染性因此不覆盖本项目代码。详见仓库根目录 `THIRD_PARTY_NOTICES.md`。
