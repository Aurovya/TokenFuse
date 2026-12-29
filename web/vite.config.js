import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  server: {
    proxy: {
      '/api': process.env.CONSOLE_URL || 'http://127.0.0.1:8080',
      '/v1': process.env.RELAY_URL || 'http://127.0.0.1:8081'
    }
  }
})
