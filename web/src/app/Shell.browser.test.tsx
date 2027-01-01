// The header in a real browser: what `useMenuFits` decides from the hidden copy of the menu must
// hold for the header that is really laid out. Shell.test.tsx covers the menu's behaviour.
import { QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { page } from 'vitest/browser'
import { createQueryClient } from '../api/queryClient'
import { PSEUDO_LOCALE, createI18n } from '../i18n'
import { App } from './App'

vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => {
      let data: unknown = { status: 'ok' }
      // Encrypted and signed in, so that Lock now and Sign out are in the header too: the most it holds.
      if (path === '/api/book/state')
        data = { state: 'UNLOCKED', encrypted: true, secretsAllowed: true, signedIn: true }
      else if (path === '/api/accounts') data = { groups: [], accounts: [] }
      else if (path === '/api/bills') data = { bills: [] }
      return { data, error: undefined, response: { ok: true } }
    }),
  },
}))

/** Window widths that are surely too narrow and surely wide enough for the full menu. */
const NARROWEST = 360
const WIDEST = 2000

/** Every entry of the full menu. */
const ENTRY_COUNT = 9

/** Sub-pixel rounding. */
const SLACK = 0.5

const frame = () => new Promise((resolve) => requestAnimationFrame(resolve))

const header = () => document.querySelector<HTMLElement>('header')!
const fullMenu = () => header().querySelector('nav')

/** Resizes the window, and waits for the header to have measured itself again. */
async function resize(width: number) {
  await page.viewport(width, 700)
  for (let i = 0; i < 4; i++) await frame()
}

/** What the header shows: menu entries or the menu button, the logo, the server's state, buttons. */
function headerItems() {
  return [...header().querySelectorAll<HTMLElement>('a, button, img, .mantine-Badge-root')].filter(
    // Not the hidden copy that is measured.
    (element) => !element.closest('[aria-hidden="true"]'),
  )
}

/** What is wrong with the header as laid out: nothing, if every item is whole and on its own. */
function faults() {
  const found: string[] = []
  const box = header().getBoundingClientRect()
  const right = Math.min(box.right, document.documentElement.clientWidth)
  const items = headerItems().map((element) => ({
    element,
    rect: element.getBoundingClientRect(),
    name: element.getAttribute('aria-label') ?? element.getAttribute('alt') ?? element.textContent,
  }))
  for (const { element, rect, name } of items) {
    if (rect.width === 0 || rect.height === 0) found.push(`${name}: not shown`)
    if (
      rect.left < box.left - SLACK ||
      rect.right > right + SLACK ||
      rect.top < box.top - SLACK ||
      rect.bottom > box.bottom + SLACK
    )
      found.push(`${name}: outside the header`)
    // Text that no longer fits its own box ends in an ellipsis.
    for (const part of [element, ...element.querySelectorAll<HTMLElement>('.mantine-Badge-label')])
      if (part.scrollWidth > part.clientWidth && part.clientWidth > 0)
        found.push(`${name}: its content is cut off`)
    if (element instanceof HTMLImageElement) {
      const whole = (rect.height * element.naturalWidth) / element.naturalHeight
      if (rect.width < whole - 1) found.push(`${name}: squeezed`)
    }
  }
  items.sort((a, b) => a.rect.left - b.rect.left)
  for (let i = 1; i < items.length; i++)
    if (items[i]!.rect.left < items[i - 1]!.rect.right - SLACK)
      found.push(`${items[i - 1]!.name} and ${items[i]!.name}: overlap`)
  return found
}

/** The narrowest window that shows the full menu. */
async function collapseWidth() {
  let narrow = NARROWEST
  let full = WIDEST
  await resize(narrow)
  expect(fullMenu()).toBeNull()
  await resize(full)
  expect(fullMenu()).not.toBeNull()
  while (full - narrow > 1) {
    const middle = Math.floor((narrow + full) / 2)
    await resize(middle)
    if (fullMenu()) full = middle
    else narrow = middle
  }
  return full
}

// The window settles by its own measuring, waited for frame by frame, not inside React's act().
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', false)
  // No server is behind the window: without its WebSocket the app is not hidden for losing one.
  vi.stubGlobal('WebSocket', undefined)
})

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

describe.each(['en', PSEUDO_LOCALE])('header layout (%s)', (language) => {
  it('cuts nothing off on either side of the collapse width', async () => {
    render(
      <I18nextProvider i18n={createI18n(language)}>
        <QueryClientProvider client={createQueryClient()}>
          {/* A page that asks the server for nothing: only the header is under test. */}
          <MemoryRouter initialEntries={['/nowhere']}>
            <App />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>,
    )
    // The server's state and Lock now arrive with their queries, and the logo loads: each changes
    // what fits.
    const server = createI18n(language).t('health.ok')
    await vi.waitFor(async () => {
      await resize(WIDEST)
      expect(header().textContent).toContain(server)
      expect(headerItems().filter((e) => e.matches('button'))).toHaveLength(4)
      expect(header().querySelector('img')!.naturalWidth).toBeGreaterThan(0)
    })

    const width = await collapseWidth()

    await resize(width)
    expect(fullMenu()!.querySelectorAll('a')).toHaveLength(ENTRY_COUNT)
    // The entries, the logo, the server's state, the book's menu, Lock now, Sign out and the theme button.
    expect(headerItems()).toHaveLength(ENTRY_COUNT + 6)
    expect(faults()).toEqual([])

    await resize(width - 1)
    expect(fullMenu()).toBeNull()
    // The menu button, the logo, the book's menu, Lock now, Sign out and the theme button.
    expect(headerItems()).toHaveLength(6)
    expect(faults()).toEqual([])

    await resize(NARROWEST)
    expect(faults()).toEqual([])
  })
})
