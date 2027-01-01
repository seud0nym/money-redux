import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import indexHtml from '../../index.html?raw'
import { createQueryClient } from '../api/queryClient'
import { applyBookStatus } from '../book/useBook'
import { createI18n, PSEUDO_LOCALE } from '../i18n'
import en from '../i18n/en.json'
import { pseudo } from '../i18n/pseudo'
import { App } from './App'

// The book's state the server reports; each test may set another.
// Unless a test says otherwise, this window may send secrets (standalone, or loopback); a test may
// also hold the state's answer back until it calls `answer`.
const book = vi.hoisted(() => ({
  status: { state: 'UNLOCKED', encrypted: true } as Record<string, unknown>,
  held: undefined as Promise<void> | undefined,
}))

vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => {
      let data: unknown = { status: 'ok' }
      if (path === '/api/book/state') {
        await book.held
        data = { secretsAllowed: true, ...book.status }
      } else if (path === '/api/currencies')
        data = (await import('../test/currencies')).TEST_CURRENCIES
      else if (path === '/api/accounts') data = { groups: [], accounts: [] }
      else if (path === '/api/bills') data = { bills: [] }
      else if (path === '/api/settings') data = { homePanels: [] }
      else if (path === '/api/accounts/{uid}')
        data = {
          uid: 'a-1',
          name: 'Canary Cheque',
          kind: 'bank',
          currency: 'USD',
          balanceCents: 0,
          availableCents: 0,
          clearedBalanceCents: 0,
          reconciledBalanceCents: 0,
          closed: false,
          favourite: false,
        }
      else if (path === '/api/accounts/{uid}/register')
        data = {
          accountUid: 'a-1',
          currency: 'USD',
          startBalanceCents: 0,
          totalRows: 0,
          firstIndex: 0,
          rows: [],
          prevCursor: null,
          nextCursor: null,
        }
      return { data, error: undefined, response: { ok: true } }
    }),
  },
}))

function renderAt(path: string, lng = 'en', client = createQueryClient()) {
  return render(
    <I18nextProvider i18n={createI18n(lng)}>
      <QueryClientProvider client={client}>
        <MemoryRouter initialEntries={[path]}>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    </I18nextProvider>,
  )
}

beforeEach(() => {
  book.status = { state: 'UNLOCKED', encrypted: true }
  book.held = undefined
  sessionStorage.clear()
})

describe('app shell', () => {
  it('shows the logo, the Home page and navigates to a route', async () => {
    renderAt('/')
    expect(await screen.findByRole('heading', { name: 'Home' })).toBeInTheDocument()
    expect(screen.getByRole('img', { name: 'Money Redux' })).toBeInTheDocument()
    await userEvent.click(screen.getByRole('link', { name: 'About' }))
    expect(screen.getByRole('heading', { name: 'About' })).toBeInTheDocument()
  })

  it('titles the window with the app name, from the catalogue', () => {
    document.title = ''
    const { unmount } = renderAt('/')
    expect(document.title).toBe('Money Redux')
    unmount()
    renderAt('/', PSEUDO_LOCALE)
    expect(document.title).toBe(pseudo('Money Redux'))
  })

  it('titles the page with the same name before the app has loaded', () => {
    const page = new DOMParser().parseFromString(indexHtml, 'text/html')
    expect(page.title).toBe(en.app.name)
  })

  it('shows the account list at /accounts, from a menu entry after Home', async () => {
    renderAt('/')
    const menu = within(await screen.findByRole('navigation'))
    const links = menu.getAllByRole('link')
    expect(links.slice(0, 2).map((l) => l.getAttribute('aria-label'))).toEqual(['Home', 'Accounts'])
    expect(links[0]).toHaveAttribute('href', '/')
    expect(links[1]).toHaveAttribute('href', '/accounts')
    await userEvent.click(links[1])
    expect(await screen.findByRole('heading', { name: 'Accounts' })).toBeInTheDocument()
  })

  it('shows the register at an account route', async () => {
    renderAt('/accounts/a-1')
    expect(await screen.findByRole('grid', { name: 'Register' })).toBeInTheDocument()
  })

  it('shows the not-found page for an unknown route', async () => {
    renderAt('/nope')
    expect(await screen.findByRole('heading', { name: 'Page not found' })).toBeInTheDocument()
  })

  it('renders the pseudo-locale from the catalogue', async () => {
    renderAt('/', PSEUDO_LOCALE)
    expect(await screen.findByRole('heading', { name: pseudo('Home') })).toBeInTheDocument()
  })
})

describe('book gate', () => {
  it('shows the setup screen, and no app, when there is no book', async () => {
    book.status = { state: 'NO_BOOK', encrypted: false }
    renderAt('/')
    expect(await screen.findByRole('heading', { name: 'Set up your book' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'About' })).not.toBeInTheDocument()
  })

  it('shows the unlock screen, and no app, while the book is locked', async () => {
    book.status = { state: 'LOCKED', encrypted: true }
    renderAt('/accounts/a-1')
    expect(await screen.findByRole('heading', { name: 'Unlock your book' })).toBeInTheDocument()
    expect(screen.queryByRole('grid', { name: 'Register' })).not.toBeInTheDocument()
  })

  it('shows the damaged-book screen, and no app, when the book cannot be opened', async () => {
    book.status = { state: 'DAMAGED', encrypted: false }
    renderAt('/accounts/a-1')
    expect(
      await screen.findByRole('heading', { name: 'Your book cannot be opened' }),
    ).toBeInTheDocument()
    expect(screen.queryByRole('grid', { name: 'Register' })).not.toBeInTheDocument()
  })

  it('offers no restore of a damaged book until it knows it may send a secret', async () => {
    let answer = () => {}
    book.held = new Promise((resolve) => (answer = resolve))
    book.status = { state: 'DAMAGED', encrypted: false }
    const client = createQueryClient()
    renderAt('/', 'en', client)
    act(() => applyBookStatus(client, { state: 'DAMAGED', encrypted: false }))
    expect(screen.getByLabelText('Opening the book')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Restore from a backup' })).not.toBeInTheDocument()
    act(() => answer())
    expect(await screen.findByRole('button', { name: 'Restore from a backup' })).toBeInTheDocument()
  })

  it('offers Lock now for an encrypted book and no plain-book notice', async () => {
    renderAt('/')
    expect(await screen.findByRole('button', { name: 'Lock now' })).toBeInTheDocument()
    expect(screen.queryByText(/This book is not encrypted/)).not.toBeInTheDocument()
  })

  it('offers no Lock now to a window that could not unlock again', async () => {
    book.status = { state: 'UNLOCKED', encrypted: true, secretsAllowed: false }
    renderAt('/')
    expect(await screen.findByRole('heading', { name: 'Home' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Lock now' })).not.toBeInTheDocument()
  })

  it.each([
    ['LOCKED', true, 'Unlock your book'],
    ['NO_BOOK', false, 'Set up your book'],
  ] as const)(
    'asks for no secret while it does not know whether it may send one (%s)',
    async (state, encrypted, heading) => {
      let answer = () => {}
      book.held = new Promise((resolve) => (answer = resolve))
      book.status = { state, encrypted }
      const client = createQueryClient()
      renderAt('/', 'en', client)
      // The socket's state comes before the state route has answered, and says nothing of secrets.
      act(() => applyBookStatus(client, { state, encrypted }))
      expect(screen.getByLabelText('Opening the book')).toBeInTheDocument()
      expect(screen.queryByLabelText('Password')).not.toBeInTheDocument()
      expect(screen.queryByTestId('secrets-blocked')).not.toBeInTheDocument()
      act(() => answer())
      expect(await screen.findByRole('heading', { name: heading })).toBeInTheDocument()
      expect(screen.getByLabelText('Password')).toBeInTheDocument()
    },
  )

  it('shows the plain-book notice, which hides only for the session', async () => {
    book.status = { state: 'UNLOCKED', encrypted: false }
    const { unmount } = renderAt('/')
    expect(await screen.findByText(/This book is not encrypted/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Encrypt' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Lock now' })).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Hide until the app is next opened' }))
    expect(screen.queryByText(/This book is not encrypted/)).not.toBeInTheDocument()
    unmount()
    // Still hidden in this session; a new session (cleared storage) shows it again.
    renderAt('/')
    expect(await screen.findByRole('heading', { name: 'Home' })).toBeInTheDocument()
    expect(screen.queryByText(/This book is not encrypted/)).not.toBeInTheDocument()
    sessionStorage.clear()
  })
})
