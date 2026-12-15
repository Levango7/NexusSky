import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// 后端地址可被环境变量覆盖（默认 8080）：
//  - E2E（Playwright）用 AF_BACKEND_ORIGIN，因为本机 8080 常被常驻容器占用；
//  - preview 也挂同一份 proxy——E2E 跑的是真实构建产物，需要能打真后端，
//    否则请求会落到 preview 自己的静态目录上变成 404（假绿的最短路径）。
const backend = process.env.AF_BACKEND_ORIGIN || 'http://localhost:8080'
const wsTarget = backend.replace(/^http/, 'ws')

const proxy = {
  '/api': { target: backend, changeOrigin: true },
  '/ws': { target: wsTarget, ws: true },
}

export default defineConfig({
  plugins: [react()],
  build: {
    rollupOptions: {
      output: {
        // 首包 1.8MB 主要来自 MapLibre/React；拆开让业务面板按需加载，
        // 同时保留稳定的 vendor 缓存（商业现场弱网/平板首屏更可控）。
        manualChunks: {
          react: ['react', 'react-dom'],
          maplibre: ['maplibre-gl'],
        },
      },
    },
  },
  server: {
    port: 5173,
    proxy,
  },
  preview: {
    port: 4173,
    proxy,
  },
})