import { playwright } from '@vitest/browser-playwright'
import { defineConfig } from 'vite'
import viteConfig from './vite.config.ts'

// The layout tests (*.browser.test.tsx): in a real browser with the app's CSS, which jsdom cannot lay
// out. Run by `npm run test:layout`, apart from `npm test`, so that the Maven build needs no browser.
export default defineConfig((env) => {
  // Only the unit tests' own settings are left behind.
  const app = { ...viteConfig(env), test: undefined }
  return {
    ...app,
    // No app server: the tests answer for the API themselves.
    server: { ...app.server, proxy: undefined },
    // Named up front: a dependency that Vite first meets during a run reloads the page under the test.
    optimizeDeps: { entries: ['src/**/*.browser.test.tsx'] },
    test: {
      include: ['src/**/*.browser.test.tsx'],
      globals: true,
      css: true,
      browser: {
        enabled: true,
        headless: true,
        provider: playwright(),
        instances: [{ browser: 'chromium' }],
        screenshotFailures: false,
      },
    },
  }
})
