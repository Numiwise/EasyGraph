#!/usr/bin/env bash
# ============================================================================
# deploy-cloud.sh —— EasyGraph V5 腾讯云部署脚本
# ============================================================================
# 用途：在腾讯云 Ubuntu 服务器上一键拉起 V5 全栈（12 个容器）。
#
# 核心约束：
#   1. 必须叠加 docker-compose.cloud.yml 一起用，否则数据库端口会暴露到公网。
#   2. 中间件逐个启动（串行），不要一次 up 全部 —— 并发创建容器时
#      Docker 分配端口与网络 endpoint 有概率撞车。
#   3. 幂等：重复执行不会破坏已有数据卷，只重建容器。
#
# 用法：
#   cd /opt/easygraph-v5/repo/easygraph
#   bash scripts/deploy-cloud.sh              # 启动/更新
#   bash scripts/deploy-cloud.sh --recreate  # 强制重建容器（保留数据卷）
#   bash scripts/deploy-cloud.sh --status    # 只看状态，不做任何改动
#
# 目录约定：
#   仓库根（含 .env）   /opt/easygraph-v5/repo
#   compose 文件所在    /opt/easygraph-v5/repo/easygraph
#   迁移数据（可选）    /opt/easygraph-v5/migrate
# ============================================================================
set -u

# ---- 参数解析 ----
# RECREATE=1 表示强制重建容器；STATUS_ONLY=1 表示只查状态
RECREATE=0
STATUS_ONLY=0
for ARG in "$@"; do
  case "$ARG" in
    --recreate) RECREATE=1 ;;
    --status)   STATUS_ONLY=1 ;;
    *) echo "未知参数: $ARG"; exit 1 ;;
  esac
done

# ---- 路径与常量 ----
# 脚本所在目录（easygraph/scripts），上一级是 easygraph/，再上一级是仓库根
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EASYGRAPH_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_DIR="$(cd "$EASYGRAPH_DIR/.." && pwd)"

# compose 项目名：用独立名字，避免与 V2.3 的 easygraph 项目混淆
PROJECT="easygraph-v5"
# 叠加的 compose 文件：仓库主配置 + 云端覆盖
COMPOSE_FILES="-f $EASYGRAPH_DIR/docker-compose.yml -f $EASYGRAPH_DIR/docker-compose.cloud.yml"

# ---- 颜色输出 ----
# 用 ANSI 转义序列给关键节点上色，服务器终端里更好找
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
RED='\033[0;31m'
NC='\033[0m'

log()  { echo -e "${GREEN}[$(date +%H:%M:%S)]${NC} $*"; }
warn() { echo -e "${YELLOW}[$(date +%H:%M:%S)] WARN${NC} $*"; }
fail() { echo -e "${RED}[$(date +%H:%M:%S)] FAIL${NC} $*"; }

# ============================================================================
# 0. 只看状态的分支
# ============================================================================
if [ "$STATUS_ONLY" = "1" ]; then
  cd "$EASYGRAPH_DIR"
  echo "=== 容器状态 ==="
  docker compose -p "$PROJECT" $COMPOSE_FILES ps 2>/dev/null
  echo
  echo "=== 端口暴露面（应当只有 frontend 是 0.0.0.0）==="
  docker ps --filter "label=com.docker.compose.project=$PROJECT" \
    --format '{{.Names}} | {{.Ports}}' 2>/dev/null | sort
  echo
  echo "=== 内存 ==="
  free -h | head -2
  exit 0
fi

# ============================================================================
# 1. 前置检查
# ============================================================================
log "前置检查"

command -v docker >/dev/null 2>&1 || { fail "未找到 docker"; exit 1; }

# compose v2 必须支持 !override 标签（v2.24+）
COMPOSE_VER=$(docker compose version --short 2>/dev/null | tr -d 'v')
if [ -n "$COMPOSE_VER" ]; then
  MAJOR=$(echo "$COMPOSE_VER" | cut -d. -f1)
  MINOR=$(echo "$COMPOSE_VER" | cut -d. -f2)
  if [ "$MAJOR" -eq 2 ] && [ "$MINOR" -lt 24 ]; then
    fail "docker compose $COMPOSE_VER 不支持 !override 标签，需要 >= v2.24"
    exit 1
  fi
  log "docker compose 版本 $COMPOSE_VER，支持 !override"
fi

# .env 必须存在（数据库密码、API Key 都在里面）
if [ ! -f "$REPO_DIR/.env" ]; then
  fail "缺少 $REPO_DIR/.env —— 密钥与数据库密码都在这个文件里"
  exit 1
fi
log ".env 就位"

# 覆盖文件必须存在（否则数据库端口会暴露公网）
if [ ! -f "$EASYGRAPH_DIR/docker-compose.cloud.yml" ]; then
  fail "缺少 $EASYGRAPH_DIR/docker-compose.cloud.yml —— 端口加固配置"
  exit 1
fi

cd "$EASYGRAPH_DIR"

# 语法校验：配置写错时早失败，别等到启动一半才炸
if ! docker compose -p "$PROJECT" $COMPOSE_FILES config --quiet >/dev/null 2>&1; then
  fail "compose 配置校验失败，详见下方输出"
  docker compose -p "$PROJECT" $COMPOSE_FILES config --quiet 2>&1 | head -10
  exit 1
fi
log "compose 配置校验通过"

# ============================================================================
# 2. 清理旧容器（保留数据卷）
# ============================================================================
if [ "$RECREATE" = "1" ]; then
  log "强制重建：删除现有容器（数据卷保留）"
  docker ps -a --filter "label=com.docker.compose.project=$PROJECT" -q \
    | xargs -r docker rm -f >/dev/null 2>&1
  # 顺手删掉项目网络，避免残留 endpoint 卡住端口
  docker network rm easygraph-v5-net >/dev/null 2>&1
fi

# ============================================================================
# 3. 逐个启动中间件
# ============================================================================
# 为什么串行而不是一次 up 全部：
#   并发创建容器时，Docker 要同时分配宿主端口与网络 endpoint，
#   多个容器抢同一个网络容易撞车（表现：address already in use，
#   但宿主机 ss/lsof 查不到占用）。
MIDDLEWARE="neo4j qdrant mysql redis s3 elasticsearch rabbitmq postgres"

log "启动中间件（串行，8 个）"
for S in $MIDDLEWARE; do
  printf "  %-16s " "$S"
  OUT=$(docker compose -p "$PROJECT" $COMPOSE_FILES up -d "$S" 2>&1)
  # 判定不能只看 "Started"：
  #   容器已在运行时，compose 输出的是 "Container xxx Running"，
  #   不含 "Started"。所以改成「没有报错 + 容器确实在跑」才算成功。
  if echo "$OUT" | grep -qiE "error|failed to|address already in use"; then
    echo -e "${RED}FAIL${NC}"
    echo "$OUT" | grep -iE 'error|failed' | head -3 | sed 's/^/      /'
    fail "中间件 $S 启动失败，终止"
    exit 1
  fi
  # 容器名不一定是服务名（compose 里有 container_name 覆盖），
  # 用 label 反查最稳
  CN=$(docker ps -a --filter "label=com.docker.compose.project=$PROJECT" \
       --filter "label=com.docker.compose.service=$S" --format '{{.Names}}' 2>/dev/null | head -1)
  STATE=$(docker inspect "$CN" --format '{{.State.Status}}' 2>/dev/null)
  if [ "$STATE" = "running" ]; then
    echo -e "${GREEN}OK${NC}"
  else
    echo -e "${RED}FAIL${NC} (state=$STATE)"
    fail "中间件 $S 启动失败，终止"
    exit 1
  fi
  sleep 2
done

log "等待中间件健康检查"
for i in $(seq 1 30); do
  READY=$(docker ps --filter "label=com.docker.compose.project=$PROJECT" \
          --filter "health=healthy" -q 2>/dev/null | wc -l)
  echo -ne "\r  [$((i*6))s] healthy=$READY/8"
  [ "$READY" -ge 8 ] && break
  sleep 6
done
echo

if [ "$READY" -lt 8 ]; then
  warn "部分中间件未达 healthy（$READY/8），继续启动应用层"
fi

# ============================================================================
# 4. 启动应用层
# ============================================================================
log "启动应用层（lightrag / llm-service / backend / frontend）"
for S in lightrag llm-service backend frontend; do
  printf "  %-16s " "$S"
  OUT=$(docker compose -p "$PROJECT" $COMPOSE_FILES up -d "$S" 2>&1)
  if echo "$OUT" | grep -qiE "error|failed to|address already in use"; then
    echo -e "${RED}FAIL${NC}"
    echo "$OUT" | grep -iE 'error|failed' | head -3 | sed 's/^/      /'
  else
    CN=$(docker ps -a --filter "label=com.docker.compose.project=$PROJECT" \
         --filter "label=com.docker.compose.service=$S" --format '{{.Names}}' 2>/dev/null | head -1)
    STATE=$(docker inspect "$CN" --format '{{.State.Status}}' 2>/dev/null)
    if [ "$STATE" = "running" ]; then
      echo -e "${GREEN}OK${NC}"
    else
      echo -e "${RED}FAIL${NC} (state=$STATE)"
    fi
  fi
  sleep 3
done

# ============================================================================
# 5. 等 backend 就绪并自检
# ============================================================================
log "等待 backend 就绪"
READY=0
for i in $(seq 1 24); do
  CODE=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 \
         "http://127.0.0.1:12800/api/topics" 2>/dev/null)
  echo -ne "\r  [$((i*6))s] /api/topics -> $CODE"
  [ "$CODE" = "200" ] && { READY=1; break; }
  sleep 6
done
echo

if [ "$READY" = "1" ]; then
  log "backend 就绪"
  # 打印主题清单，确认数据在位
  curl -s --max-time 20 "http://127.0.0.1:12800/api/topics" 2>/dev/null \
    | python3 -c "
import json, sys
try:
    d = json.load(sys.stdin)
    print(f'  主题数: {d.get(\"count\")}')
    for t in d.get('topics', []):
        print(f\"    - {t.get('title')}  子主题 {t.get('subTopicCount')}  icon={t.get('icon')}\")
except Exception as e:
    print(f'  (解析响应失败: {e})')
" 2>/dev/null
else
  fail "backend 未在预期时间内就绪，查看日志："
  echo "  docker logs --tail 50 easygraph-backend"
  exit 1
fi

# ============================================================================
# 6. 汇总
# ============================================================================
echo
log "部署完成"
docker compose -p "$PROJECT" $COMPOSE_FILES ps --format "table {{.Name}}\t{{.Status}}\t{{.Ports}}" 2>/dev/null
echo
echo "=== 端口暴露面 ==="
docker ps --filter "label=com.docker.compose.project=$PROJECT" \
  --format '{{.Names}} | {{.Ports}}' 2>/dev/null | sort
echo
echo "=== 资源 ==="
free -h | head -2
df -h / | tail -1
echo
echo "公网入口: http://<服务器IP>:12800"
echo "（数据库端口已收回 127.0.0.1，公网不可达）"
