import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { TEST_CURRENCIES, seedCurrencies } from '../test/currencies'
import { createI18n } from '../i18n'
import { AccountsPage } from './AccountsPage'

// Synthetic data only.
const body = {
  groups: [
    { uid: 'g-1', name: 'Everyday', sortOrder: 1 },
    { uid: 'g-2', name: 'Empty group', sortOrder: 2 },
  ],
  accounts: [
    acct('a-1', 'Canary Cheque', 'bank', 'g-1', 'USD', 123456, 100000, false),
    acct('a-2', 'Canary Saver', 'bank', 'g-1', 'USD', 5, 5, false),
    acct('a-3', 'Canary Euro', 'bank', 'g-1', 'EUR', -250, -250, false),
    acct('a-4', 'Canary Old', 'bank', 'g-1', 'USD', 0, 0, true),
    acct('a-5', 'Canary Card', 'credit_card', null, 'USD', -9900, -9900, false),
  ],
}

function acct(
  uid: string,
  name: string,
  kind: string,
  groupUid: string | null,
  currency: string,
  balanceCents: number,
  clearedBalanceCents: number,
  closed: boolean,
) {
  return {
    uid,
    name,
    kind,
    groupUid,
    currency,
    balanceCents,
    clearedBalanceCents,
    closed,
    favourite: false,
  }
}

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))

function renderPage({ seeded = true } = {}) {
  const client = createQueryClient()
  if (seeded) seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <AccountsPage />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

describe('account list', () => {
  beforeEach(() => get.mockResolvedValue({ data: body, error: undefined }))

  it('shows groups with each account, its balances and a total per currency', async () => {
    renderPage()
    const group = await screen.findByRole('region', { name: 'Everyday' })
    expect(within(group).getByRole('link', { name: 'Canary Cheque' })).toBeInTheDocument()
    expect(within(group).getByText('$1,234.56')).toBeInTheDocument()
    expect(within(group).getByText('$1,000.00')).toBeInTheDocument()
    const totals = within(group).getAllByTestId('group-total')
    expect(totals).toHaveLength(2)
    expect(totals[0]).toHaveTextContent('$1,234.61')
    expect(totals[1]).toHaveTextContent('-€2.50')
  })

  it('shows ungrouped accounts under a heading for their kind and hides empty groups', async () => {
    renderPage()
    expect(await screen.findByRole('region', { name: 'Credit cards' })).toBeInTheDocument()
    expect(screen.queryByRole('region', { name: 'Empty group' })).not.toBeInTheDocument()
  })

  it('hides closed accounts until the toggle is on', async () => {
    renderPage()
    await screen.findByRole('link', { name: 'Canary Cheque' })
    expect(screen.queryByRole('link', { name: 'Canary Old' })).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('switch', { name: 'Show closed accounts' }))
    expect(screen.getByRole('link', { name: 'Canary Old' })).toBeInTheDocument()
  })

  it('links each account to its register', async () => {
    renderPage()
    expect(await screen.findByRole('link', { name: 'Canary Cheque' })).toHaveAttribute(
      'href',
      '/accounts/a-1',
    )
  })

  it('links to the new-account and edit screens', async () => {
    renderPage()
    expect(await screen.findByRole('link', { name: 'New account' })).toHaveAttribute(
      'href',
      '/accounts/new',
    )
    expect(screen.getByRole('link', { name: 'Edit Canary Cheque' })).toHaveAttribute(
      'href',
      '/accounts/a-1/edit',
    )
  })

  // Issue 210: no amount is shown before the book's minor units arrive, or when they cannot.
  it('shows no balance until the currencies arrive', async () => {
    let arrive: (v: unknown) => void = () => {}
    get.mockImplementation((path: string) =>
      path === '/api/currencies'
        ? new Promise((resolve) => (arrive = resolve))
        : Promise.resolve({ data: body, error: undefined }),
    )
    renderPage({ seeded: false })
    expect(await screen.findByLabelText('Loading accounts')).toBeInTheDocument()
    expect(screen.queryByText('$1,234.56')).not.toBeInTheDocument()
    arrive({ data: TEST_CURRENCIES, error: undefined })
    expect(await screen.findAllByText('$1,234.56')).not.toHaveLength(0)
  })

  it('reports currencies that fail to load, showing no balance', async () => {
    get.mockImplementation(async (path: string) =>
      path === '/api/currencies'
        ? { data: undefined, error: {} }
        : { data: body, error: undefined },
    )
    renderPage({ seeded: false })
    expect(await screen.findByText('The accounts could not be loaded.')).toBeInTheDocument()
    expect(screen.queryByText('$1,234.56')).not.toBeInTheDocument()
  })

  it('reports a failed load', async () => {
    get.mockResolvedValue({ data: undefined, error: {} })
    renderPage()
    expect(await screen.findByText('The accounts could not be loaded.')).toBeInTheDocument()
  })
})
