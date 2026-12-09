/// <reference types="vitest/config" />
import react from '@vitejs/plugin-react'
import { fileURLToPath } from 'node:url'
import { defineConfig } from 'vite'

const brand = fileURLToPath(new URL('../docs/brand', import.meta.url))

export default defineConfig({
  plugins: [react()],
  resolve: { alias: { '@brand': brand } },
  build: {
    // ECharts' core is about 510 kB on its own (it is already imported module by module) and loads only with the
    // bills page, so the default 500 kB limit is raised just past it. Any other chunk that grows past this is new.
    chunkSizeWarningLimit: 600,
    rolldownOptions: {
      output: {
        // Vendor code in a few stable chunks, so the app's own (frequently changing) code does not invalidate them
        // in the browser cache, and no single file is the whole bundle. ECharts and zrender are only reached from
        // the lazily loaded bills page, so their chunk is only fetched when that page is first opened.
        codeSplitting: {
          groups: [
            { name: 'echarts', test: /node_modules[\\/](echarts|zrender)[\\/]/, priority: 40 },
            { name: 'mantine', test: /node_modules[\\/]@mantine[\\/]/, priority: 30 },
            {
              name: 'react',
              test: /node_modules[\\/](react|react-dom|react-router|react-router-dom|scheduler)[\\/]/,
              priority: 20,
            },
            {
              name: 'data',
              test: /node_modules[\\/](@tanstack|openapi-fetch|i18next|react-i18next)[\\/]/,
              priority: 10,
            },
          ],
        },
      },
    },
  },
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
