// Turning from one book to another in a real browser, over a real address: nothing of the first may be
// left in the window. Also whether the menu and the list fit a phone. Synthetic data only.
import { QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen, within } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { BrowserRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { page, userEvent } from 'vitest/browser'
import { createQueryClient } from '../api/queryClient'
import { turnToBook } from '../api/whichBook'
import { App } from '../app/App'
import { createI18n } from '../i18n'

const server = vi.hoisted(() => {
  const names: Record<string, string> = {
    a: 'CANARY_ALPHA_' + 'long'.repeat(20),
    b: 'CANARY_BETA',
  }
  const fake = {
    /** Each request as `METHOD path`, with the book it names. */
    requests: [] as [string, string | null][],
  }
  const bodyOf = (path: string, id: string) => {
    if (path === '/api/books') {
      const books = Object.keys(names).map((b) => ({ id: b, name: names[b], state: 'OPEN' }))
      return { books, current: 'a', oneAtATime: false, codeNeeded: false }
    }
    if (path === '/api/book/state')
      return { id, state: 'UNLOCKED', encrypted: true, secretsAllowed: true, signedIn: true }
    if (path === '/api/accounts') {
      const account = { uid: `account-of-${id}`, name: `CANARY_ACCOUNT_OF_${id}`, kind: 'bank' }
      const money = { currency: 'USD', balanceCents: 1_234, availableCents: 1_234 }
      return {
        groups: [{ uid: 'g', name: `CANARY_GROUP_OF_${id}`, sort: 1 }],
        accounts: [{ ...account, ...money, groupUid: 'g', closed: false, favourite: false }],
      }
    }
    if (path === '/api/currencies')
      return { currencies: [{ code: 'USD', minorUnits: 2, name: 'CANARY_DOLLAR' }] }
    return undefined
  }
  // The browser's own storage is shared with the tests that run at the same time.
  for (const storage of ['localStorage', 'sessionStorage']) {
    const kept = new Map<string, string>()
    Object.defineProperty(globalThis, storage, {
      value: {
        getItem: (key: string) => kept.get(key) ?? null,
        setItem: (key: string, value: string) => void kept.set(key, value),
        removeItem: (key: string) => void kept.delete(key),
      },
    })
  }
  globalThis.fetch = (async (input: Request) => {
    const { pathname } = new URL(input.url)
    const id = input.headers.get('X-MoneyRedux-Book')
    fake.requests.push([`${input.method} ${pathname}`, id])
    const body = bodyOf(pathname, id ?? 'a')
    return new Response(JSON.stringify(body ?? { code: 'NOT_FOUND', params: {} }), {
      status: body ? 200 : 404,
      headers: { 'Content-Type': 'application/json' },
    })
  }) as typeof fetch
  return fake
})

const start = window.location.href

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', false)
  // No server is behind the window: without its WebSocket the app is not hidden for losing one.
  vi.stubGlobal('WebSocket', undefined)
})

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  window.history.replaceState(null, '', start)
})

const long = { timeout: 5_000 }
const button = (name: string | RegExp) => screen.findByRole('button', { name }, long)

/** Whether nothing on the page is wider than the window. */
const fits = () => document.documentElement.scrollWidth <= window.innerWidth

it('turns to another book on a phone, by keyboard, and keeps nothing of the first', async () => {
  await page.viewport(360, 700)
  turnToBook('a')
  window.history.replaceState(null, '', '/accounts/new')
  render(
    <I18nextProvider i18n={createI18n('en')}>
      <QueryClientProvider client={createQueryClient()}>
        <BrowserRouter>
          <App />
        </BrowserRouter>
      </QueryClientProvider>
    </I18nextProvider>,
  )
  const name = await screen.findByLabelText('Name', {}, long)
  await userEvent.type(name, 'CANARY_TYPED_IN_a')

  const openChoice = async () => {
    const menu = await button(/^Book: CANARY_ALPHA/)
    menu.focus()
    await userEvent.keyboard('{Enter}')
    await screen.findByRole('menuitem', { name: /Another book/ }, long)
    expect(fits()).toBe(true)
    await userEvent.keyboard('{ArrowDown}')
    await vi.waitFor(() => expect(document.activeElement?.textContent).toMatch(/^Another book/))
    await userEvent.keyboard('{Enter}')
    return await button('Open CANARY_BETA')
  }
  let open = await openChoice()
  const list = screen.getByRole('dialog', { name: 'Your books' })
  for (const b of within(list).getAllByRole('button')) {
    const box = b.getBoundingClientRect()
    expect(box.right).toBeLessThanOrEqual(window.innerWidth)
    expect(b.scrollWidth).toBeLessThanOrEqual(b.clientWidth + 1)
  }

  // Not without asking, and nothing is lost by saying no.
  open.focus()
  await userEvent.keyboard('{Enter}')
  await screen.findByText('Discard what you have typed?', {}, long)
  await vi.waitFor(() => expect(document.activeElement?.textContent).toBe('Keep typing'))
  await userEvent.keyboard('{Enter}')
  await vi.waitFor(() => expect(screen.queryByRole('dialog')).toBeNull(), long)
  expect(screen.getByLabelText<HTMLInputElement>('Name').value).toBe('CANARY_TYPED_IN_a')

  open = await openChoice()
  open.focus()
  await userEvent.keyboard('{Enter}')
  await userEvent.click(await screen.findByText('Discard', {}, long))

  await button('Book: CANARY_BETA')
  expect(window.location.pathname).toBe('/')
  const turned = server.requests.findIndex(([, id]) => id === 'b')
  expect(turned).toBeGreaterThan(0)
  await userEvent.click(await button('Open menu'))
  await userEvent.click(await screen.findByRole('link', { name: 'Accounts' }, long))
  await screen.findByText('CANARY_ACCOUNT_OF_b', {}, long)

  await vi.waitFor(() => expect(screen.queryByRole('dialog')).toBeNull(), long)
  const left = document.documentElement.outerHTML
  for (const trace of ['CANARY_ALPHA', 'CANARY_TYPED', 'OF_a', 'account-of-a'])
    expect(left).not.toContain(trace)
  expect(server.requests.slice(turned).filter(([, id]) => id !== 'b')).toEqual([])
  expect(sessionStorage.getItem('moneyredux.book')).toBe('b')
}, 30_000)
