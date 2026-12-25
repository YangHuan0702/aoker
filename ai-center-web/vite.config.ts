import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '');
  const apiTarget = process.env.PLATFORM_API_PROXY_TARGET || env.PLATFORM_API_PROXY_TARGET || 'http://localhost:8082';
  return {
    plugins: [react()],
    server: {
      proxy: {
        '/api': apiTarget,
        '/v1/apps': apiTarget,
      },
    },
  };
});
