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

vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => {
      let data: unknown = { status: 'ok' }
      if (path === '/api/currencies') data = (await import('../test/currencies')).TEST_CURRENCIES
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

describe('app shell', () => {
  it('shows the logo, the account list and navigates to a route', async () => {
    renderAt('/')
    expect(screen.getByRole('img', { name: 'money-redux' })).toBeInTheDocument()
    expect(await screen.findByRole('heading', { name: 'Accounts' })).toBeInTheDocument()
    await userEvent.click(screen.getByRole('link', { name: 'About' }))
    expect(screen.getByRole('heading', { name: 'About' })).toBeInTheDocument()
  })

  it('shows the register at an account route', async () => {
    renderAt('/accounts/a-1')
    expect(await screen.findByRole('grid', { name: 'Register' })).toBeInTheDocument()
  })

  it('shows the not-found page for an unknown route', () => {
    renderAt('/nope')
    expect(screen.getByRole('heading', { name: 'Page not found' })).toBeInTheDocument()
  })

  it('renders the pseudo-locale from the catalogue', async () => {
    renderAt('/', PSEUDO_LOCALE)
    expect(await screen.findByRole('heading', { name: pseudo('Accounts') })).toBeInTheDocument()
  })
})
