# ============================================================
# frontend Dockerfile —— 构建 Vue3 静态资源 + nginx 镜像
# ============================================================
# 一句话：多阶段构建
#   builder：node:20-alpine 跑 npm ci + vite build
#   runtime：nginx:alpine 服务静态文件 + 反代 /api 到后端容器
#
# 为什么这么做？
#   - 只对外暴露 nginx 端口（宿主 12800），所有其他端口都在容器内网
#   - SPA 静态文件由 nginx 提供（不再是 vite dev）
#   - nginx 同站把 /api/* 反代到 backend:11450
#
# 容器内监听 10200（不用 80，避免占用默认特权端口）；
# compose 做 12800:10200 映射。
# ============================================================

# ===== 第一阶段：build =====
FROM node:20-alpine AS builder

# 国内镜像加速 + 更稳
ENV NPM_CONFIG_REGISTRY=https://registry.npmmirror.com

# 构建阶段的工作目录设为 /app，npm install 生成的 node_modules 就落在这里
WORKDIR /app

# 先拷贝依赖清单（缓存层：源代码变了不重装 node_modules）
COPY package.json package-lock.json* ./

# 装依赖（vite / vue / element-plus / vue-router 等）
RUN npm install

# 拷贝源码
COPY . .

# 跑 vite build 生成 dist/
#    --outDir dist 默认
#    --base /   让 index.html 引用的资源用相对路径（nginx 直接 serve）
RUN npm run build

# ===== 第二阶段：runtime =====
FROM nginx:alpine

# 拷贝 nginx 配置（覆盖默认）
COPY nginx.conf /etc/nginx/conf.d/default.conf

# 拷贝 build 产物
COPY --from=builder /app/dist /usr/share/nginx/html

# 容器内监听 10200（compose 映射到宿主 12800）
EXPOSE 10200