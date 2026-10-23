/*
 * ============================================================================
 * vite.config.js —— EasyGraph Vite dev server 配置
 * ============================================================================
 *
 * Vite 是 Vue 3 官方推荐的开发服务器 + 构建工具。它干两件事：
 *   1) dev 模式：起一个本地 http 服务器（5173），按需编译 .vue/.js
 *   2) build 模式：把所有 .vue/.js/css 打包到 dist/
 *
 * 本文件只配了最关键的"代理"功能 —— 让前端 5173 上的 /api/* 转发到后端 11450。
 *
 * ----------------------------------------------------------------------------
 * 为什么需要 proxy？
 * ----------------------------------------------------------------------------
 *   浏览器有"同源策略"：5173 和 11450 是不同端口，从 5173 直接 fetch(:11450/api/x)
 *   会被 CORS 拦掉（Access-Control-Allow-Origin 缺失）。
 *   解法：浏览器看到的还是同源 5173，但 Vite 在后台悄悄把请求"代为转发"
 *   到 11450 —— 浏览器视角是同源，不触发 CORS。
 *   等到生产部署到 nginx，再用 nginx 反代 ^/api → backend，原理一模一样。
 *
 * ----------------------------------------------------------------------------
 * 几个关键配置
 * ----------------------------------------------------------------------------
 *   - host: '127.0.0.1'   只允许本机访问（防局域网乱扫端口）
 *   - port: 5173          Vite 默认端口
 *   - proxy['/api']       只要 path 以 /api 开头就走代理
 *   - target              真正的后端地址
 *   - changeOrigin: true  改写请求头里的 Host，让后端以为是直接被访问（部分后端会校验 Host）
 *   - ws: false           不代理 WebSocket（EasyGraph 没用到）
 *   - configure()         给 http-proxy 加 SSE 友好的 Connection: keep-alive
 *                         （关键！SSE 流式响应一旦被中间代理缓冲，前端就看不到增量字符）
 *
 * ============================================================================
 */

// Vite 配置工厂：从 vite 取 defineConfig 帮手
import { defineConfig } from 'vite'
// Vue 3 SFC 编译插件（处理 .vue 文件的 <template>/<script>/<style>）
import vue from '@vitejs/plugin-vue'

// EasyGraph Vite dev server
// 浏览器访问 5173；Vite proxy 把 /api/* 转给后端 11450，跨域由 Vite 吞掉。
export default defineConfig({
  // 注册 Vue 插件（不加这一行 .vue 文件不会被编译）
  plugins: [vue()],
  // server 块：dev 模式配置
  server: {
    // 只监听 127.0.0.1（IPv4 回环），局域网用户访问不到
    host: '127.0.0.1',
    // Vite dev server 端口（5173 是 Vite 默认值）
    port: 5173,
    // proxy：URL 路径前缀 → 目标后端映射
    proxy: {
      // 凡是 /api 开头的请求，都转发到后端 11450
      '/api': {
        // 真正转发到的目标地址
        target: 'http://127.0.0.1:11450',
        // 改写请求头 Host 字段为目标 host，避免后端框架做白名单校验时拒掉
        changeOrigin: true,
        // 不代理 WebSocket；EasyGraph 全栈暂未用到
        ws: false,
        // SSE 不要缓冲（http-proxy 默认会缓冲响应体，
        // 一旦缓冲，前端的 ReadableStream 只能拿到完整大块，失去"打字机式"增量效果）
        configure: (proxy) => {
          // 拦截代理请求，加 Connection: keep-alive 让长连接更稳
          proxy.on('proxyReq', (proxyReq) => {
            // setHeader：在真正发出请求前改写请求头，避免中间层提前关闭长连接
            proxyReq.setHeader('Connection', 'keep-alive');
          // proxyReq 回调结束
          });
        // configure 函数结束：SSE 相关钩子注册完毕
        },
      // '/api' 代理规则结束
      },
    // proxy 映射表结束
    },
  // server 配置结束
  },
// defineConfig 参数对象结束
})