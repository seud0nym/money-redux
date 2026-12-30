import react from '@vitejs/plugin-react'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { defineConfig } from 'vite'
import { configDefaults } from 'vitest/config'

const brand = fileURLToPath(new URL('../docs/brand', import.meta.url))

// The commit Maven recorded for the server's build (git-commit-id), so the About page can tell that a window is
// running an older bundle than the server. '' if there is none, such as a build without a git checkout.
function recordedCommit(): string {
  try {
    const file = new URL('../server/target/classes/git.properties', import.meta.url)
    return /^git\.commit\.id\.full=([0-9a-f]+)\s*$/m.exec(readFileSync(file, 'utf8'))?.[1] ?? ''
  } catch {
    return ''
  }
}

export default defineConfig(({ command }) => ({
  plugins: [react()],
  // Not for the dev server or tests, whose code is always current.
  define: { __WEB_COMMIT__: JSON.stringify(command === 'build' ? recordedCommit() : '') },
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
    // The window's WebSocket goes there too: without it the app is hidden after a few seconds.
    proxy: {
      '/api': { target: process.env.MONEYREDUX_DEV_API ?? 'http://127.0.0.1:8080', ws: true },
    },
  },
  test: {
    environment: 'jsdom',
    // The layout tests need a real browser (vitest.browser.config.ts).
    exclude: [...configDefaults.exclude, '**/*.browser.test.tsx'],
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
    css: false,
    // Measured only with --coverage, as coverage.yml does: which lines of the app the unit tests run.
    coverage: {
      include: ['src/**/*.{ts,tsx}'],
      exclude: ['src/**/*.test.{ts,tsx}', 'src/test/**', 'src/**/*.d.ts'],
      reporter: ['text-summary', 'json-summary'],
    },
  },
}))
