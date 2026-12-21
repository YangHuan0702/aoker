import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  base: '__PATH_PREFIX__/',
  plugins: [react()],
  server: {
    proxy: {
      '/__PATH_SEGMENT__/api': { target: process.env.PLATFORM_API_PROXY_TARGET || 'http://localhost:8080', changeOrigin: true },
    },
  },
});
