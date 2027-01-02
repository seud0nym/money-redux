import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { hasUnsaved } from '../app/unsaved'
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
    quantityE8: '1250000000', // 12.5
    priceE10: '80000000000', // 8.00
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

beforeEach(() => localStorage.clear())
afterEach(() => vi.restoreAllMocks())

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

  it('marks average-cost holdings and leaves lot-cost holdings unchanged', async () => {
    get.mockResolvedValue({
      data: {
        accounts: [
          account({
            holdings: [
              holding({
                securityUid: 's-average',
                securityName: 'Average Fund',
                costMethod: 'AVERAGE',
              }),
              holding({ securityUid: 's-lots', securityName: 'Lot Fund', costMethod: 'LOTS' }),
            ],
          }),
        ],
      },
      error: undefined,
    })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    const average = within(section).getByText('Average Fund').closest('tr')
    expect(average).not.toBeNull()
    expect(within(average!).getByText('Average')).toBeInTheDocument()
    const averageExplanation = within(average!).getByLabelText(
      'Cost and realised gain use average cost, not tax lots',
    )
    expect(averageExplanation).toHaveAttribute('tabindex', '0')
    const lots = within(section).getByText('Lot Fund').closest('tr')
    expect(lots).not.toBeNull()
    expect(within(lots!).queryByText('Average')).not.toBeInTheDocument()
  })

  it('shows negative holding, cash, total and account values in red', async () => {
    get.mockResolvedValue({
      data: {
        accounts: [
          account({
            cashCents: -500,
            marketValueCents: -10000,
            costBasisCents: -9000,
            unrealisedGainCents: -1000,
            realisedGainCents: -250,
            valueCents: -10500,
            holdings: [
              holding({
                marketValueCents: -10000,
                costBasisCents: -9000,
                unrealisedGainCents: -1000,
                realisedGainCents: -250,
              }),
            ],
          }),
        ],
      },
      error: undefined,
    })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    expect(section.querySelectorAll('[data-negative="true"]')).toHaveLength(11)
    const totals = await screen.findByRole('region', { name: 'All accounts' })
    expect(totals.querySelectorAll('[data-negative="true"]')).toHaveLength(5)
    expect(within(section).getByTestId('account-value')).toHaveTextContent('Value: -$105.00')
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
      body: { asOf: '2026-03-04', priceE10: '81234000000', currencyCode: 'USD' },
    })
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('shows and enters a quantity and a price past 2^53 with every digit', async () => {
    const big = { quantityE8: '9007199254740993', priceE10: '9007199254740993' }
    get.mockResolvedValue({ data: { accounts: [account({ holdings: [holding(big)] })] } })
    post.mockResolvedValue({ data: { securityUid: 's-1' }, error: undefined })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    expect(within(section).getByText('90,071,992.54740993')).toBeInTheDocument()
    expect(within(section).getByText('900,719.9254740993')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: /^Enter price for / }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.type(within(dialog).getByLabelText('Price (USD)'), '900719.9254740995')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save price' }))
    await waitFor(() => expect(post).toHaveBeenCalled())
    expect(post.mock.calls[0][1]).toMatchObject({ body: { priceE10: '9007199254740995' } })
  })

  it('still offers the price of a holding whose value was not read exactly', async () => {
    const over = { marketValueCents: Infinity, unrealisedGainCents: Infinity }
    get.mockResolvedValue({
      data: { accounts: [account({ holdings: [holding(over)], valueCents: Infinity }), valueOnly] },
    })
    post.mockResolvedValue({ data: { securityUid: 's-1' }, error: undefined })
    renderPage()
    const section = await screen.findByRole('rowgroup', { name: 'Canary Brokerage' })
    expect(within(section).getAllByText('>$90,071,992,547,409.91').length).toBeGreaterThan(1)
    await userEvent.click(screen.getByRole('button', { name: /^Enter price for / }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.type(within(dialog).getByLabelText('Price (USD)'), '8')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save price' }))
    await waitFor(() => expect(post).toHaveBeenCalled())
    expect(post.mock.calls[0][1]).toMatchObject({ body: { priceE10: '80000000000' } })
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
    expect(hasUnsaved()).toBe(true)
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
              {
                accountUid: 'c-1',
                name: 'Canary Cash',
                currency: 'USD',
                balanceCents: 7000,
                closed: false,
              },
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

  it('greys a closed linked cash account and says it is closed', async () => {
    get.mockResolvedValue({
      data: {
        accounts: [
          account({
            linkedCash: [
              {
                accountUid: 'c-1',
                name: 'Canary Old Cash',
                currency: 'USD',
                balanceCents: 7000,
                closed: true,
              },
            ],
          }),
        ],
      },
      error: undefined,
    })
    renderPage()
    const link = await screen.findByRole('link', { name: 'Canary Old Cash' })
    expect(link.style.color).toBe('var(--mantine-color-dimmed)')
    expect(link.parentElement).toHaveTextContent('(closed)')
  })

  it('shows a linked account in another currency in that currency, with the value unknown', async () => {
    get.mockResolvedValue({
      data: {
        accounts: [
          account({
            cashCents: 0,
            linkedCash: [
              {
                accountUid: 'c-1',
                name: 'Canary Euros',
                currency: 'EUR',
                balanceCents: 1234,
                closed: false,
              },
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

// Issue 561: an account collapses to its name, value and totals.
describe('collapsing accounts', () => {
  const KEY = 'money-redux.investments.collapsed'
  const NOT_KEPT =
    'This browser would not keep or return what you collapsed, so it applies to this visit only or not at all.'

  const stored = () => JSON.parse(localStorage.getItem(KEY) ?? 'null') as string[] | null
  const store = (ids: string[]) => localStorage.setItem(KEY, JSON.stringify(ids))

  function serve(...accounts: unknown[]) {
    get.mockReset()
    get.mockResolvedValue({ data: { accounts }, error: undefined })
  }
  beforeEach(() => serve(account(), valueOnly, closed))

  const region = (name: string) => screen.getByRole('rowgroup', { name })
  const button = (name: string) => screen.getByRole('button', { name })
  const found = (name: string) => screen.findByRole('button', { name })
  // The rows on screen: a collapsed valuation form stays mounted in a hidden one.
  const rows = (name: string) =>
    [...region(name).querySelectorAll('tr')].filter((row) => row.style.display !== 'none')
  // The text of each cell of a collapsed row, by the column it starts in.
  const columns = (name: string) => {
    const cells: (string | null)[] = []
    let at = 0
    for (const cell of rows(name)[0].cells) {
      cells[at] = cell.textContent
      at += cell.colSpan
    }
    return cells
  }
  const grand = () => screen.getByRole('region', { name: 'All accounts' }).textContent
  const toggleClosed = () =>
    userEvent.click(screen.getByRole('switch', { name: 'Show closed accounts' }))
  const tabTo = async (target: HTMLElement) => {
    for (let i = 0; i < 80 && document.activeElement !== target; i++) await userEvent.tab()
    expect(target).toHaveFocus()
  }

  it('has an open collapse button beside each account', async () => {
    renderPage()
    expect(await found('Collapse Canary Brokerage')).toHaveAttribute('aria-expanded', 'true')
    expect(button('Collapse Canary Pension')).toHaveAttribute('aria-expanded', 'true')
    expect(region('Canary Brokerage')).toContainElement(button('Collapse Canary Brokerage'))
  })

  it('collapses an account to one row of name, value and totals under their columns', async () => {
    serve(
      account({
        linkedCash: [
          {
            accountUid: 'c-1',
            name: 'Canary Cash',
            currency: 'USD',
            balanceCents: 7000,
            closed: false,
          },
        ],
        valueCents: 17500,
      }),
    )
    renderPage()
    await userEvent.click(await found('Collapse Canary Brokerage'))
    const section = region('Canary Brokerage')
    expect(rows('Canary Brokerage')).toHaveLength(1)
    expect(within(section).getByTestId('account-total')).toBe(rows('Canary Brokerage')[0])
    const cells = columns('Canary Brokerage')
    expect(cells[0]).toContain('Canary Brokerage')
    expect(cells[0]).toContain('Value: $175.00')
    expect(cells.slice(3, 7)).toEqual(['$100.00', '$90.00', '$10.00', '$2.50'])
    expect(within(section).getByTestId('account-value')).toHaveTextContent('Value: $175.00')
    expect(within(section).queryByText('Canary Fund')).not.toBeInTheDocument()
    expect(within(section).queryByTestId('account-cash')).not.toBeInTheDocument()
    expect(within(section).queryByTestId('account-sum')).not.toBeInTheDocument()
    expect(
      screen.queryByRole('button', { name: 'Enter price for Canary Fund' }),
    ).not.toBeInTheDocument()
    expect(button('Expand Canary Brokerage')).toHaveAttribute('aria-expanded', 'false')
  })

  it('shows unknown, zero and negative figures in a collapsed row', async () => {
    serve(
      account({
        marketValueCents: null,
        costBasisCents: 0,
        unrealisedGainCents: -501,
        realisedGainCents: -999999999999,
        valueCents: null,
      }),
    )
    renderPage()
    await userEvent.click(await found('Collapse Canary Brokerage'))
    expect(columns('Canary Brokerage').slice(3, 7)).toEqual([
      '—',
      '$0.00',
      '-$5.01',
      '-$9,999,999,999.99',
    ])
    expect(within(region('Canary Brokerage')).getByTestId('account-value')).toHaveTextContent(
      'Value: —',
    )
  })

  it('collapses an account kept by valuation to its name and value', async () => {
    renderPage()
    await userEvent.click(await found('Collapse Canary Pension'))
    const section = region('Canary Pension')
    expect(rows('Canary Pension')).toHaveLength(1)
    expect(within(section).getByTestId('account-total')).toBe(rows('Canary Pension')[0])
    expect(columns('Canary Pension')[0]).toContain('Canary Pension')
    expect(within(section).getByTestId('account-value')).toHaveTextContent('Value: $2,000.00')
    expect(columns('Canary Pension').slice(1).join('')).toBe('')
    expect(within(section).getByLabelText('Value (USD)')).not.toBeVisible()
    expect(
      within(section).queryByRole('button', { name: 'Record valuation' }),
    ).not.toBeInTheDocument()
    expect(within(section).getByText(/Last valued on/)).not.toBeVisible()
  })

  it('expands a collapsed account back to its holdings and cash', async () => {
    renderPage()
    await userEvent.click(await found('Collapse Canary Brokerage'))
    await userEvent.click(button('Expand Canary Brokerage'))
    const section = region('Canary Brokerage')
    expect(within(section).getByText('Canary Fund')).toBeInTheDocument()
    expect(within(section).getByTestId('account-sum')).toHaveTextContent('$105.00')
    expect(button('Collapse Canary Brokerage')).toHaveAttribute('aria-expanded', 'true')
  })

  it.each(['{Enter}', ' '])('collapses and expands from the keyboard with %j', async (key) => {
    renderPage()
    await tabTo(await found('Collapse Canary Brokerage'))
    await userEvent.keyboard(key)
    expect(button('Expand Canary Brokerage')).toHaveAttribute('aria-expanded', 'false')
    expect(button('Expand Canary Brokerage')).toHaveFocus()
    await userEvent.keyboard(key)
    expect(button('Collapse Canary Brokerage')).toHaveAttribute('aria-expanded', 'true')
  })

  it('keeps what was typed in a valuation form over collapsing and expanding', async () => {
    renderPage()
    const typed = () => within(region('Canary Pension')).getByLabelText('Value (USD)')
    await found('Collapse all')
    await userEvent.type(typed(), '12.34')
    await userEvent.click(button('Collapse all'))
    await userEvent.click(button('Expand all'))
    expect(typed()).toHaveValue('12.34')
  })

  it.each([
    ['Collapse Canary Brokerage', 'Collapse', []],
    ['Expand Canary Brokerage', 'Expand', ['a-1']],
    ['Collapse all', 'Collapse all', []],
    ['Expand all', 'Expand all', ['a-1', 'a-2']],
  ])('names the %s button in a tooltip on keyboard focus', async (name, words, ids) => {
    store(ids)
    renderPage()
    await tabTo(await found(name))
    // Waited for: the tooltip of a button passed on the way here may still be closing.
    await waitFor(() =>
      expect(screen.getByRole('tooltip', { hidden: true }).textContent).toBe(words),
    )
  })

  it('collapses and expands everything, changing no grand total', async () => {
    renderPage()
    await found('Collapse all')
    const before = grand()
    await userEvent.click(button('Collapse all'))
    expect(button('Expand all')).toHaveAttribute('aria-expanded', 'false')
    expect(button('Expand Canary Brokerage')).toBeInTheDocument()
    expect(button('Expand Canary Pension')).toBeInTheDocument()
    expect(grand()).toBe(before)
    await userEvent.click(button('Expand all'))
    expect(button('Collapse all')).toHaveAttribute('aria-expanded', 'true')
    expect(screen.getByText('Canary Fund')).toBeInTheDocument()
    expect(grand()).toBe(before)
    expect(stored()).toEqual([])
  })

  it('offers Collapse all while any account shown is open, and Expand all once none is', async () => {
    renderPage()
    await userEvent.click(await found('Collapse Canary Brokerage'))
    expect(button('Collapse all')).toHaveAttribute('aria-expanded', 'true')
    await userEvent.click(button('Collapse Canary Pension'))
    expect(button('Expand all')).toHaveAttribute('aria-expanded', 'false')
  })

  it('collapses and expands closed accounts that are hidden, too', async () => {
    renderPage()
    await userEvent.click(await found('Collapse all'))
    expect(stored()).toEqual(expect.arrayContaining(['a-1', 'a-2', 'a-3']))
    await toggleClosed()
    expect(button('Expand Canary Old')).toBeInTheDocument()
    await toggleClosed()
    expect(screen.queryByRole('rowgroup', { name: 'Canary Old' })).not.toBeInTheDocument()
    await userEvent.click(button('Expand all'))
    await toggleClosed()
    expect(button('Collapse Canary Old')).toBeInTheDocument()
  })

  it('looks only at the accounts shown to name the button for everything', async () => {
    store(['a-1', 'a-2'])
    renderPage()
    expect(await found('Expand all')).toBeInTheDocument()
    await toggleClosed()
    expect(button('Collapse all')).toBeInTheDocument()
  })

  it('remembers the choice between visits, by uid and never by name', async () => {
    renderPage()
    await userEvent.click(await found('Collapse Canary Brokerage'))
    expect(stored()).toEqual(['a-1'])
    cleanup()
    renderPage()
    expect(await found('Expand Canary Brokerage')).toHaveAttribute('aria-expanded', 'false')
    expect(button('Collapse Canary Pension')).toBeInTheDocument()
    await userEvent.click(button('Expand Canary Brokerage'))
    expect(stored()).toEqual([])
  })

  it.each([[[]], [['a-gone', 'Canary Brokerage']]])(
    'shows everything open for a stored choice of %j',
    async (ids) => {
      store(ids)
      renderPage()
      expect(await found('Collapse Canary Brokerage')).toBeInTheDocument()
      expect(button('Collapse Canary Pension')).toBeInTheDocument()
      expect(screen.queryByText(NOT_KEPT)).not.toBeInTheDocument()
    },
  )

  it.each(['CANARY not json', '{"a-1":true}', '[1]', 'null'])(
    'shows everything open and says so for the unreadable stored value %s',
    async (raw) => {
      localStorage.setItem(KEY, raw)
      renderPage()
      expect(await found('Collapse Canary Brokerage')).toBeInTheDocument()
      expect(screen.getByText('Canary Fund')).toBeInTheDocument()
      expect(screen.getByText(NOT_KEPT)).toBeInTheDocument()
    },
  )

  it('shows everything open and says so when storage cannot be read', async () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('CANARY denied')
    })
    renderPage()
    expect(await found('Collapse Canary Brokerage')).toBeInTheDocument()
    expect(screen.getByText(NOT_KEPT)).toBeInTheDocument()
    expect(screen.queryByText(/CANARY denied/)).not.toBeInTheDocument()
  })

  it('still collapses, and says so, when the choice cannot be saved', async () => {
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('CANARY full')
    })
    renderPage()
    await found('Collapse Canary Brokerage')
    expect(screen.queryByText(NOT_KEPT)).not.toBeInTheDocument()
    await userEvent.click(button('Collapse Canary Brokerage'))
    expect(screen.getByText(NOT_KEPT)).toBeInTheDocument()
    expect(screen.queryByText('Canary Fund')).not.toBeInTheDocument()
    await userEvent.click(button('Expand Canary Brokerage'))
    expect(screen.getByText('Canary Fund')).toBeInTheDocument()
  })
})
