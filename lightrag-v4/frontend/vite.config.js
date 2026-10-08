import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// V4 Vite dev server
// 浏览器访问 5173；Vite proxy 把 /api/* 转给后端 11450，跨域由 Vite 吞掉。
export default defineConfig({
  plugins: [vue()],
  server: {
    host: '127.0.0.1',
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:11450',
        changeOrigin: true,
        ws: false,
        // SSE 不要缓冲
        configure: (proxy) => {
          proxy.on('proxyReq', (proxyReq) => {
            proxyReq.setHeader('Connection', 'keep-alive');
          });
        },
      },
    },
  },
})
