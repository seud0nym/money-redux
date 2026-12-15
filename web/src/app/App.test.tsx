import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n, PSEUDO_LOCALE } from '../i18n'
import { pseudo } from '../i18n/pseudo'
import { App } from './App'

// The book's state the server reports; each test may set another.
const book = vi.hoisted(() => ({ status: { state: 'UNLOCKED', encrypted: true } }))

vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => {
      let data: unknown = { status: 'ok' }
      if (path === '/api/book/state') data = book.status
      else if (path === '/api/currencies')
        data = (await import('../test/currencies')).TEST_CURRENCIES
      else if (path === '/api/accounts') data = { groups: [], accounts: [] }
      else if (path === '/api/accounts/{uid}')
        data = {
          uid: 'a-1',
          name: 'Canary Cheque',
          kind: 'bank',
          currency: 'USD',
          balanceCents: 0,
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
      return { data, error: undefined }
    }),
  },
}))

function renderAt(path: string, lng = 'en') {
  return render(
    <I18nextProvider i18n={createI18n(lng)}>
      <QueryClientProvider client={createQueryClient()}>
        <MemoryRouter initialEntries={[path]}>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    </I18nextProvider>,
  )
}

beforeEach(() => {
  book.status = { state: 'UNLOCKED', encrypted: true }
  sessionStorage.clear()
})

describe('app shell', () => {
  it('shows the logo, the account list and navigates to a route', async () => {
    renderAt('/')
    expect(await screen.findByRole('heading', { name: 'Accounts' })).toBeInTheDocument()
    expect(screen.getByRole('img', { name: 'money-redux' })).toBeInTheDocument()
    await userEvent.click(screen.getByRole('link', { name: 'About' }))
    expect(screen.getByRole('heading', { name: 'About' })).toBeInTheDocument()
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
    expect(await screen.findByRole('heading', { name: pseudo('Accounts') })).toBeInTheDocument()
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

  it('offers Lock now for an encrypted book and no plain-book notice', async () => {
    renderAt('/')
    expect(await screen.findByRole('button', { name: 'Lock now' })).toBeInTheDocument()
    expect(screen.queryByText(/This book is not encrypted/)).not.toBeInTheDocument()
  })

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
    expect(await screen.findByRole('heading', { name: 'Accounts' })).toBeInTheDocument()
    expect(screen.queryByText(/This book is not encrypted/)).not.toBeInTheDocument()
    sessionStorage.clear()
  })
})
