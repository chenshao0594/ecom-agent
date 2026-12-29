import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  server: {
    port: 8780,
    strictPort: true,
    proxy: {
      '/admin-api': 'http://127.0.0.1:18780',
      '/api': 'http://127.0.0.1:18780',
      '/live': { target: 'ws://127.0.0.1:18102', ws: true },
      '/desktop': { target: 'ws://127.0.0.1:18103', ws: true },
    },
  },
})
