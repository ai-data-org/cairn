import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  base: '/console/',
  server: {
    port: 5180,
    // 开发时把 /api/v1 代理到配置管理服务
    proxy: {
      '/api/v1': { target: 'http://127.0.0.1:8080', changeOrigin: true },
      '/bff': { target: 'http://127.0.0.1:18090', changeOrigin: true },
      '/oauth2': { target: 'http://127.0.0.1:18090', changeOrigin: true },
    },
  },
  build: {
    // 产物由 Cairn 配置台（ConsoleController）或其他 Web 服务器托管
    outDir: 'dist',
    emptyOutDir: true,
  },
})
