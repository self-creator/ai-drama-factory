import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

// 后端固定 127.0.0.1:8080；用 IP 不用 localhost —— 某些环境 localhost 会解析到
// IPv6 ::1，而后端 `server.address=127.0.0.1` 只绑 v4，会 ECONNREFUSED。
//
// ⚠️ 代理绕行：Vite 的 http-proxy 会读 HTTP_PROXY/HTTPS_PROXY 环境变量，
// 把发往 127.0.0.1:8080 的请求也塞进本机代理，代理解析不了该主机名 →
// 502 "upstream connect failed: 不知道这样的主机 (os error 11001)"。
// 因此这里显式清空代理变量，保证 /api 直连后端。
delete process.env.HTTP_PROXY
delete process.env.HTTPS_PROXY
delete process.env.http_proxy
delete process.env.https_proxy

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    host: '127.0.0.1',
    port: 5173,
    strictPort: true,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:8080',
        changeOrigin: true,
      },
    },
  },
})
