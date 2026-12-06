/// <reference types="vitest/config" />
import react from '@vitejs/plugin-react'
import { fileURLToPath } from 'node:url'
import { defineConfig } from 'vite'

const brand = fileURLToPath(new URL('../docs/brand', import.meta.url))

export default defineConfig({
  plugins: [react()],
  resolve: { alias: { '@brand': brand } },
  server: {
    fs: { allow: ['.', brand] },
    // The API is served by the app server; run it and point this at its port when using `npm run dev`.
    proxy: { '/api': process.env.MONEYREDUX_DEV_API ?? 'http://127.0.0.1:8080' },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
    css: false,
  },
})
