import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  build: {
    rollupOptions: {
      output: {
        manualChunks: {
          'vue-vendor': ['vue', 'vue-router', 'pinia'],
        },
      },
    },
  },
  server: {
    proxy: {
      '/console-api': {
        target: `http://127.0.0.1:${process.env.CONTROL_PLANE_PORT || '8080'}`,
        changeOrigin: true,
      },
      '/portal-api': {
        target: `http://127.0.0.1:${process.env.CONTROL_PLANE_PORT || '8080'}`,
        changeOrigin: true,
      },
    },
  },
})
