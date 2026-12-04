import { fileURLToPath } from 'node:url'
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

const path = (relative: string) => fileURLToPath(new URL(relative, import.meta.url))

// Standalone build, no Vite proxy and no project .env files.
export default defineConfig({
  root: path('./demo'),
  envDir: false,
  plugins: [react()],
  build: {
    outDir: path('./dist/ledger-demo'),
    emptyOutDir: true,
  },
})
