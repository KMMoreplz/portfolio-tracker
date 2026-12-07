import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { env } from 'node:process'

// По умолчанию прокси обращается к loopback-портам dev Compose.
// В Docker этим занимается nginx (см. nginx.conf.template), прокси прозрачны для кода.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: env.PORTFOLIO_DEV_PROXY_TARGET || 'http://127.0.0.1:18080',
        changeOrigin: false,
      },
      '/market': {
        target: env.MARKET_DEV_PROXY_TARGET || 'http://127.0.0.1:18081',
        changeOrigin: true,
        // /market/quotes/SBER → /api/quotes/SBER: у market-data все маршруты под /api
        rewrite: (path) => path.replace(/^\/market/, '/api'),
      },
    },
  },
})
