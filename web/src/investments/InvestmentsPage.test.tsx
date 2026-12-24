import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { seedCurrencies } from '../test/currencies'
import { createI18n } from '../i18n'
import { InvestmentsPage } from './InvestmentsPage'

// Synthetic data only.
function holding(over: Record<string, unknown> = {}) {
  return {
    securityUid: 's-1',
    securityName: 'Canary Fund',
    symbol: 'CNRY',
    currency: 'USD',
    quantityE8: 1_250_000_000, // 12.5
    priceE10: 80_000_000_000, // 8.00
    priceOn: '2026-01-02',
    marketValueCents: 10000,
    costBasisCents: 9000,
    costMethod: 'LOTS',
    unrealisedGainCents: 1000,
    realisedGainCents: 250,
    ...over,
  }
}

function account(over: Record<string, unknown> = {}) {
  return {
    uid: 'a-1',
    name: 'Canary Brokerage',
    currency: 'USD',
    closed: false,
    valueOnly: false,
    cashCents: 500,
    valuedOn: null,
    linkedCash: [],
    holdings: [holding()],
    marketValueCents: 10000,
    costBasisCents: 9000,
    unrealisedGainCents: 1000,
    realisedGainCents: 250,
    valueCents: 10500,
    ...over,
  }
}

const valueOnly = account({
  uid: 'a-2',
  name: 'Canary Pension',
  valueOnly: true,
  holdings: [],
  cashCents: 200000,
  valuedOn: '2026-02-03',
  marketValueCents: null,
  costBasisCents: null,
  unrealisedGainCents: null,
  realisedGainCents: null,
  valueCents: 200000,
})
const closed = account({ uid: 'a-3', name: 'Canary Old', closed: true, valueCents: 0 })

const get = vi.fn()
const post = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    POST: (...args: unknown[]) => post(...args),
  },
}))

function renderPage() {
  const client = createQueryClient()
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <InvestmentsPage />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  return client
}

describe('investments page', () => {
  beforeEach(() => {
    get.mockReset()
    post.mockReset()
    get.mockResolvedValue({
      data: { accounts: [account(), valueOnly, closed] },
      error: undefined,
    })
  })

  it('shows each holding with its quantity, price, value, cost and gains, and the account totals', async () => {
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    expect(within(section).getByText('Canary Fund')).toBeInTheDocument()
    expect(within(section).getByText('12.5')).toBeInTheDocument()
    expect(within(section).getByText('8.00')).toBeInTheDocument()
    const total = within(section).getByTestId('account-total')
    expect(total).toHaveTextContent('$100.00')
    expect(total).toHaveTextContent('$90.00')
    expect(total).toHaveTextContent('$10.00')
    expect(total).toHaveTextContent('$2.50')
    expect(within(section).getByTestId('account-value')).toHaveTextContent('$105.00')
  })

  it('totals the value across accounts and hides closed accounts until asked', async () => {
    renderPage()
    const totals = await screen.findByRole('region', { name: 'All accounts' })
    expect(within(totals).getByTestId('grand-value')).toHaveTextContent('$2,105.00')
    // Market value excludes cash and the value-only account.
    expect(within(totals).getByTestId('grand-market')).toHaveTextContent('$100.00')
    expect(screen.queryByRole('rowgroup', { name: 'Canary Old' })).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('switch', { name: 'Show closed accounts' }))
    expect(screen.getByRole('rowgroup', { name: 'Canary Old' })).toBeInTheDocument()
  })

  it('shows a dash for a figure the server could not work out, and an unknown total', async () => {
    get.mockResolvedValue({
      data: {
        accounts: [
          account({
            unrealisedGainCents: null,
            holdings: [holding({ priceE10: null, marketValueCents: null })],
          }),
        ],
      },
      error: undefined,
    })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    expect(within(section).getByTestId('account-total')).toHaveTextContent('—')
    expect(screen.getByTestId('grand-unrealised')).toHaveTextContent('—')
    expect(screen.getByTestId('grand-unrealised')).toHaveTextContent('USD')
  })

  it('enters a price as exact scaled units for the holding’s security', async () => {
    post.mockResolvedValue({ data: { securityUid: 's-1' }, error: undefined })
    renderPage()
    await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    await userEvent.click(screen.getByRole('button', { name: /^Enter price for / }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.clear(within(dialog).getByLabelText('Date'))
    await userEvent.type(within(dialog).getByLabelText('Date'), '2026-03-04')
    await userEvent.type(within(dialog).getByLabelText('Price (USD)'), '8.1234')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save price' }))
    await waitFor(() => expect(post).toHaveBeenCalled())
    expect(post).toHaveBeenCalledWith('/api/securities/{uid}/prices', {
      params: { path: { uid: 's-1' } },
      body: { asOf: '2026-03-04', priceE10: 81_234_000_000, currencyCode: 'USD' },
    })
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('says so and reads the page again when the currency changed since the form opened', async () => {
    post.mockResolvedValue({
      data: undefined,
      error: { code: 'SECURITY_CURRENCY_CHANGED', params: { field: 'currencyCode' } },
    })
    renderPage()
    await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    await userEvent.click(screen.getByRole('button', { name: /^Enter price for / }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.type(within(dialog).getByLabelText('Price (USD)'), '8')
    const reads = get.mock.calls.length
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save price' }))
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('currency has changed')
    await waitFor(() => expect(get.mock.calls.length).toBeGreaterThan(reads))
  })

  it('keeps the currency the form opened with when the page reads another one', async () => {
    post.mockResolvedValue({ data: { securityUid: 's-1' }, error: undefined })
    const client = renderPage()
    await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    await userEvent.click(screen.getByRole('button', { name: /^Enter price for / }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.type(within(dialog).getByLabelText('Price (USD)'), '8')
    get.mockResolvedValue({
      data: { accounts: [account({ holdings: [holding({ currency: 'EUR' })] })] },
      error: undefined,
    })
    await act(() => client.invalidateQueries({ queryKey: ['investments'] }))
    await waitFor(() => expect(screen.queryByText('Canary Pension')).not.toBeInTheDocument())
    expect(within(dialog).getByLabelText('Price (USD)')).toHaveValue('8')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save price' }))
    await waitFor(() => expect(post).toHaveBeenCalled())
    expect(post.mock.calls[0]?.[1]).toMatchObject({ body: { currencyCode: 'USD' } })
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    await userEvent.click(screen.getByRole('button', { name: /^Enter price for / }))
    expect(await screen.findByLabelText('Price (EUR)')).toBeInTheDocument()
  })

  it('refuses a price that is not a number, without calling the server', async () => {
    renderPage()
    await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    await userEvent.click(screen.getByRole('button', { name: /^Enter price for / }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.type(within(dialog).getByLabelText('Price (USD)'), 'abc')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save price' }))
    expect(within(dialog).getByText('Enter a price.')).toBeInTheDocument()
    expect(post).not.toHaveBeenCalled()
  })

  it('records a valuation for a value-only account, in minor units', async () => {
    post.mockResolvedValue({ data: { txnUid: 't-1' }, error: undefined })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Pension' })
    expect(within(section).getByText(/Last valued on/)).toBeInTheDocument()
    expect(within(section).queryByRole('table')).not.toBeInTheDocument()
    await userEvent.clear(within(section).getByLabelText('Date'))
    await userEvent.type(within(section).getByLabelText('Date'), '2026-03-04')
    await userEvent.type(within(section).getByLabelText('Value (USD)'), '2,500.50')
    await userEvent.click(within(section).getByRole('button', { name: 'Record valuation' }))
    await waitFor(() =>
      expect(post).toHaveBeenCalledWith('/api/accounts/{uid}/valuations', {
        params: { path: { uid: 'a-2' } },
        body: {
          uid: expect.stringMatching(/^[0-9a-f-]{36}$/),
          postedOn: '2026-03-04',
          valueCents: 250050,
          currencyCode: 'USD',
        },
      }),
    )
  })

  it('keeps the currency a value was typed in when the page reads another one', async () => {
    post.mockResolvedValue({
      data: undefined,
      error: { code: 'ACCOUNT_CURRENCY_CHANGED', params: { field: 'currencyCode' } },
    })
    const client = renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Pension' })
    await userEvent.type(within(section).getByLabelText('Value (USD)'), '10')
    get.mockResolvedValue({
      data: {
        accounts: [account({ ...valueOnly, uid: 'a-2', name: 'Canary Pension', currency: 'EUR' })],
      },
      error: undefined,
    })
    await act(() => client.invalidateQueries({ queryKey: ['investments'] }))
    await waitFor(() =>
      expect(screen.queryByRole('rowgroup', { name: 'Canary Brokerage' })).not.toBeInTheDocument(),
    )
    await userEvent.click(within(section).getByRole('button', { name: 'Record valuation' }))
    expect(await within(section).findByRole('alert')).toHaveTextContent('currency has changed')
    expect(post.mock.calls[0]?.[1]).toMatchObject({ body: { currencyCode: 'USD' } })
    // Clearing the value takes the account's currency as it is now.
    await userEvent.clear(within(section).getByLabelText('Value (USD)'))
    expect(within(section).getByLabelText('Value (EUR)')).toBeInTheDocument()
  })

  it('sends the same uid when a failed valuation is submitted again, and a new one after it is recorded', async () => {
    post.mockResolvedValueOnce({ data: undefined, error: { code: 'INTERNAL_ERROR', params: {} } })
    post.mockResolvedValue({ data: { txnUid: 't-1' }, error: undefined })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Pension' })
    const button = within(section).getByRole('button', { name: 'Record valuation' })
    const value = within(section).getByLabelText('Value (USD)')
    await userEvent.type(value, '10')
    await userEvent.click(button)
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    await userEvent.click(button)
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(value).toHaveValue(''))
    await userEvent.type(value, '10')
    await userEvent.click(button)
    await waitFor(() => expect(post).toHaveBeenCalledTimes(3))
    const uids = post.mock.calls.map((c) => c[1].body.uid)
    expect(uids[1]).toBe(uids[0])
    expect(uids[2]).not.toBe(uids[0])
  })

  it('shows each cash balance below the holdings, adding up to the account’s value', async () => {
    get.mockResolvedValue({
      data: {
        accounts: [
          account({
            linkedCash: [
              { accountUid: 'c-1', name: 'Canary Cash', currency: 'USD', balanceCents: 7000 },
            ],
            valueCents: 17500,
          }),
        ],
      },
      error: undefined,
    })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    const lines = within(section).getAllByTestId('account-cash')
    expect(lines).toHaveLength(2)
    expect(lines[0]).toHaveTextContent('Canary Cash$70.00')
    expect(within(section).getByRole('link', { name: 'Canary Cash' })).toHaveAttribute(
      'href',
      '/accounts/c-1',
    )
    expect(lines[1]).toHaveTextContent('Cash in this account$5.00')
    // $100.00 of holdings, plus $75.00 of cash.
    expect(within(section).getByTestId('account-sum')).toHaveTextContent('Value$175.00')
    expect(screen.getByTestId('grand-market')).toHaveTextContent('$100.00')
    expect(screen.getByTestId('grand-cash')).toHaveTextContent('$75.00')
    expect(screen.getByTestId('grand-value')).toHaveTextContent('$175.00')
  })

  it('totals cash apart from the accounts kept by valuation', async () => {
    renderPage()
    const totals = await screen.findByRole('region', { name: 'All accounts' })
    // $100.00 of holdings + $5.00 of cash + $2,000.00 kept by valuation = $2,105.00.
    expect(within(totals).getByTestId('grand-cash')).toHaveTextContent('$5.00')
    expect(within(totals).getByTestId('grand-valued')).toHaveTextContent('$2,000.00')
  })

  it('shows a linked account in another currency in that currency, with the value unknown', async () => {
    get.mockResolvedValue({
      data: {
        accounts: [
          account({
            cashCents: 0,
            linkedCash: [
              { accountUid: 'c-1', name: 'Canary Euros', currency: 'EUR', balanceCents: 1234 },
            ],
            valueCents: null,
          }),
        ],
      },
      error: undefined,
    })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    expect(within(section).getByTestId('account-cash')).toHaveTextContent('€12.34')
    expect(within(section).getByTestId('account-sum')).toHaveTextContent('—')
    expect(within(section).getByTestId('account-value')).toHaveTextContent('—')
    expect(screen.getAllByTestId('grand-cash').map((row) => row.textContent)).toEqual([
      'CashUSD$0.00',
      'CashEUR€12.34',
    ])
  })

  it('shows the cash of an account with no holdings', async () => {
    get.mockResolvedValue({
      data: {
        accounts: [account({ holdings: [], marketValueCents: 0, valueCents: 500 })],
      },
      error: undefined,
    })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    expect(within(section).getByTestId('account-cash')).toHaveTextContent('$5.00')
    expect(within(section).getByTestId('account-sum')).toHaveTextContent('$5.00')
  })

  it('adds no cash lines to an account with no cash', async () => {
    get.mockResolvedValue({
      data: { accounts: [account({ cashCents: 0, valueCents: 10000 })] },
      error: undefined,
    })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    expect(within(section).queryByTestId('account-cash')).not.toBeInTheDocument()
    expect(within(section).queryByTestId('account-sum')).not.toBeInTheDocument()
  })

  // Issue 210: Intl reports 0 digits for AFN; the book (ISO 4217) has 2, the scale of valueCents.
  it("shows and records an AFN valuation at the book's minor units, not Intl's", async () => {
    get.mockResolvedValue({
      data: {
        accounts: [account({ ...valueOnly, uid: 'a-4', name: 'Canary Afghani', currency: 'AFN' })],
      },
      error: undefined,
    })
    post.mockResolvedValue({ data: { txnUid: 't-1' }, error: undefined })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Afghani' })
    expect(within(section).getByTestId('account-value')).toHaveTextContent(/2,000\.00/)
    await userEvent.type(within(section).getByLabelText('Value (AFN)'), '12.50')
    await userEvent.click(within(section).getByRole('button', { name: 'Record valuation' }))
    await waitFor(() =>
      expect(post).toHaveBeenCalledWith('/api/accounts/{uid}/valuations', {
        params: { path: { uid: 'a-4' } },
        body: {
          uid: expect.stringMatching(/^[0-9a-f-]{36}$/),
          postedOn: expect.any(String),
          valueCents: 1250,
          currencyCode: 'AFN',
        },
      }),
    )
  })

  it('shows the server’s error code as text, never its message', async () => {
    post.mockResolvedValue({
      data: undefined,
      error: { code: 'NOT_VALUE_ONLY', params: {} },
    })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Pension' })
    await userEvent.type(within(section).getByLabelText('Value (USD)'), '10')
    await userEvent.click(within(section).getByRole('button', { name: 'Record valuation' }))
    expect(await within(section).findByRole('alert')).toHaveTextContent(
      'Only a value-only account is kept by valuations.',
    )
  })

  it('says so when the page cannot be loaded', async () => {
    get.mockResolvedValue({ data: undefined, error: { code: 'INTERNAL_ERROR', params: {} } })
    renderPage()
    expect(await screen.findByText('The investments could not be loaded.')).toBeInTheDocument()
  })
})
