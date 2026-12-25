import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { seedCurrencies } from '../test/currencies'
import { createI18n } from '../i18n'
import { BillsPage } from './BillsPage'

// Synthetic data only.
const bill = (over: Record<string, unknown>) => ({
  scheduleUid: 's-1',
  occurrenceOn: '2030-01-10',
  dueOn: '2030-01-10',
  overdue: false,
  accountUid: 'a-1',
  accountName: 'Canary Cheque',
  currency: 'USD',
  payeeName: 'Canary Power',
  amountCents: -12345,
  amountMethod: 'fixed',
  frequency: 'monthly',
  intervalCount: 1,
  autoEnter: false,
  linesMatch: true,
  version: 4242,
  lines: [],
  ...over,
})

const bills = [
  bill({}),
  bill({ scheduleUid: 's-2', payeeName: 'Canary Rent', overdue: true, amountCents: -90000 }),
  bill({ scheduleUid: 's-3', payeeName: 'Canary Broken', linesMatch: false }),
  bill({
    scheduleUid: 's-4',
    payeeName: 'Canary Reminder',
    accountUid: null,
    accountName: null,
    currency: 'USD',
    amountCents: -7777,
  }),
]

const accounts = {
  groups: [],
  accounts: [
    { uid: 'a-1', name: 'Canary Cheque', kind: 'bank', currency: 'USD', closed: false },
    { uid: 'a-2', name: 'Canary Saver', kind: 'bank', currency: 'USD', closed: false },
    { uid: 'a-3', name: 'Canary Old', kind: 'bank', currency: 'USD', closed: true },
  ],
}

// The forecast's line for the account asked for.
const forecast = {
  accountUid: 'a-1',
  currency: 'USD',
  inTotal: true,
  startBalanceCents: 100000,
  endBalanceCents: 250000,
  omittedTransfers: 2,
  days: [
    { on: '2030-01-01', balanceCents: 100000, items: [] },
    { on: '2030-01-02', balanceCents: 40000, items: [] },
    { on: '2030-01-03', balanceCents: 250000, items: [] },
  ],
  lowPoints: [{ on: '2030-01-02', balanceCents: 40000 }],
}

const forecastResponse = {
  currency: 'USD',
  fromOn: '2030-01-01',
  untilOn: '2030-01-03',
  startBalanceCents: 100000,
  endBalanceCents: 250000,
  omittedTransfers: 2,
  omittedAccounts: 0,
  days: forecast.days.map(({ on, balanceCents }) => ({ on, balanceCents })),
  lowPoints: forecast.lowPoints,
  accounts: [forecast],
}

const get = vi.fn()
const post = vi.fn()
vi.mock('../api/client', () => ({
  api: { GET: (...a: unknown[]) => get(...a), POST: (...a: unknown[]) => post(...a) },
}))
// jsdom has no layout: the chart wrapper is checked through its options below.
vi.mock('./ForecastChart', async (orig) => ({
  ...(await orig<typeof import('./ForecastChart')>()),
  ForecastChart: ({ forecast: f }: { forecast: { days: unknown[] } }) => (
    <div data-testid="chart" data-days={f.days.length} />
  ),
}))

function renderPage(path = '/bills', client = createQueryClient()) {
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter initialEntries={[path]}>
            <BillsPage />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

beforeEach(() => {
  get.mockReset()
  post.mockReset()
  get.mockImplementation((path: string) =>
    Promise.resolve(
      path === '/api/bills'
        ? { data: { bills }, error: undefined }
        : path === '/api/accounts'
          ? { data: accounts, error: undefined }
          : { data: forecastResponse, error: undefined },
    ),
  )
})

describe('bills list', () => {
  it('lists each bill with its amount, marking overdue ones', async () => {
    renderPage()
    const rows = await screen.findAllByTestId('bill')
    expect(rows).toHaveLength(4)
    expect(rows[0]).toHaveTextContent('Canary Power')
    expect(rows[0]).toHaveTextContent('-$123.45')
    expect(rows[1]).toHaveTextContent('Overdue')
    expect(rows[0]).not.toHaveTextContent('Overdue')
    // A reminder with no account is in the book's base currency, which the server sends.
    expect(rows[3]).toHaveTextContent('-$77.77')
  })

  it('names a bill with no payee by its transfer, and says when there is none', async () => {
    const line = (transferAccountName: string | null, amountCents: number) => ({
      transferAccountName,
      amountCents,
    })
    const named = (uid: string, payeeName: string | null, lines: unknown[]) =>
      bill({ scheduleUid: uid, payeeName, lines })
    const list = [
      named('t-1', null, [line('Canary Saver', 0)]),
      named('t-2', null, [line('Canary Source', 100)]),
      named('t-3', null, [line(null, -50), line('Canary Loan', -50)]),
      named('t-4', 'Canary Payee', [line('Canary Card', -100)]),
      named('t-5', null, []),
    ]
    get.mockImplementation((path: string) =>
      Promise.resolve(
        path === '/api/bills'
          ? { data: { bills: list }, error: undefined }
          : path === '/api/accounts'
            ? { data: accounts, error: undefined }
            : { data: forecastResponse, error: undefined },
      ),
    )
    renderPage()
    const rows = await screen.findAllByTestId('bill')
    const names = [
      'Transfer to Canary Saver',
      'Transfer from Canary Source',
      'Transfer to Canary Loan and more',
      'Canary Payee',
      'No payee',
    ]
    names.forEach((name, i) => {
      expect(rows[i]).toHaveTextContent(name)
      for (const action of ['Enter', 'Skip', 'Change this occurrence of', 'Edit']) {
        expect(
          within(rows[i]).getByRole(action === 'Edit' ? 'link' : 'button', {
            name: new RegExp(`^${action} ${name}`),
          }),
        ).toBeInTheDocument()
      }
    })
    expect(rows[3]).toHaveTextContent('Transfer to Canary Card')
    expect(within(rows[0]).getByText('Transfer to Canary Saver')).toHaveStyle({
      fontStyle: 'italic',
    })
  })

  it('enters a bill with the occurrence it shows, then reads the list afresh', async () => {
    post.mockResolvedValue({ data: { scheduleUid: 's-1', active: true }, error: undefined })
    renderPage()
    await userEvent.click(await screen.findByRole('button', { name: /Enter Canary Power/ }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    expect(post).toHaveBeenCalledWith('/api/bills/{uid}/enter', {
      params: { path: { uid: 's-1' } },
      body: { occurrenceOn: '2030-01-10', version: 4242 },
    })
    await waitFor(() =>
      expect(get.mock.calls.filter(([p]) => p === '/api/bills').length).toBeGreaterThan(1),
    )
  })

  it('skips a bill', async () => {
    post.mockResolvedValue({ data: { scheduleUid: 's-2', active: true }, error: undefined })
    renderPage()
    await userEvent.click(await screen.findByRole('button', { name: /Skip Canary Rent/ }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    expect(post.mock.calls[0][0]).toBe('/api/bills/{uid}/skip')
    expect(post.mock.calls[0][1].params.path.uid).toBe('s-2')
    expect(post.mock.calls[0][1].body).toEqual({
      occurrenceOn: '2030-01-10',
      version: bills[1].version,
    })
  })

  it('cannot enter a bill whose lines do not add up or that has no account', async () => {
    renderPage()
    expect(await screen.findByRole('button', { name: /Enter Canary Broken/ })).toHaveAttribute(
      'aria-disabled',
      'true',
    )
    expect(screen.getByRole('button', { name: /Enter Canary Reminder/ })).toHaveAttribute(
      'aria-disabled',
      'true',
    )
    // And each says why.
    expect(screen.getByRole('button', { name: /Enter Canary Broken/ })).toHaveAccessibleDescription(
      'The lines do not add up to the amount',
    )
    expect(
      screen.getByRole('button', { name: /Enter Canary Reminder/ }),
    ).toHaveAccessibleDescription('No account: a reminder only')
    expect(screen.getByRole('button', { name: /Skip Canary Reminder/ })).toHaveAttribute(
      'aria-disabled',
      'false',
    )
  })

  it('shows a refused request by its code, not the server text', async () => {
    post.mockResolvedValue({ data: undefined, error: { code: 'BILL_NOT_DUE', params: {} } })
    renderPage()
    await userEvent.click(await screen.findByRole('button', { name: /Enter Canary Power/ }))
    expect(await screen.findByRole('alert')).toHaveTextContent('no longer the next one')
  })

  it('says a bill has changed since it was shown, and shows and enters it as it is now', async () => {
    let list = bills
    const serve = get.getMockImplementation()!
    get.mockImplementation((path: string) =>
      path === '/api/bills'
        ? Promise.resolve({ data: { bills: list }, error: undefined })
        : serve(path),
    )
    post.mockImplementationOnce(() => {
      list = [bill({ amountCents: -20000, version: 4343 }), ...bills.slice(1)]
      return Promise.resolve({ data: undefined, error: { code: 'BILL_CHANGED', params: {} } })
    })
    renderPage()
    await userEvent.click(await screen.findByRole('button', { name: /Enter Canary Power/ }))
    expect(await screen.findByRole('alert')).toHaveTextContent('changed since it was shown')
    await waitFor(() => expect(screen.getAllByTestId('bill')[0]).toHaveTextContent('-$200.00'))
    // The reason stays on the page with the new amount, and nothing is sent again by itself.
    expect(screen.getByRole('alert')).toBeInTheDocument()
    expect(post).toHaveBeenCalledTimes(1)

    post.mockResolvedValue({ data: { scheduleUid: 's-1', active: true }, error: undefined })
    await userEvent.click(screen.getByRole('button', { name: /Enter Canary Power/ }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2))
    expect(post.mock.calls[1][1].body).toEqual({ occurrenceOn: '2030-01-10', version: 4343 })
    await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument())
  })

  it('says when nothing is scheduled', async () => {
    get.mockImplementation((path: string) =>
      Promise.resolve(
        path === '/api/bills'
          ? { data: { bills: [] }, error: undefined }
          : path === '/api/accounts'
            ? { data: accounts, error: undefined }
            : { data: forecastResponse, error: undefined },
      ),
    )
    renderPage()
    expect(await screen.findByText('No scheduled bills.')).toBeInTheDocument()
  })
})

describe('arriving for the forecast', () => {
  const scrolled: Element[] = []
  beforeEach(() => {
    scrolled.length = 0
    vi.spyOn(Element.prototype, 'scrollIntoView').mockImplementation(function (this: Element) {
      scrolled.push(this)
    })
  })
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('brings the forecast into view once the bills above it are listed', async () => {
    let answer = () => {}
    const held = new Promise((resolve) => {
      answer = () => resolve({ data: { bills }, error: undefined })
    })
    const serve = get.getMockImplementation()!
    get.mockImplementation((path: string) => (path === '/api/bills' ? held : serve(path)))
    renderPage('/bills#forecast')
    const forecast = await screen.findByRole('region', { name: 'Forecast' })
    expect(scrolled).toHaveLength(0)
    answer()
    await screen.findAllByTestId('bill')
    expect(scrolled).toHaveLength(1)
    expect(scrolled[0]).toContainElement(forecast)
  })

  it('waits for cached bills to be refreshed, and scrolls only once', async () => {
    let answer = () => {}
    const held = new Promise((resolve) => {
      answer = () => resolve({ data: { bills }, error: undefined })
    })
    const serve = get.getMockImplementation()!
    get.mockImplementation((path: string) => (path === '/api/bills' ? held : serve(path)))
    const client = createQueryClient()
    client.setQueryData(['bills', null], [bills[0]])
    renderPage('/bills#forecast', client)
    await screen.findByRole('region', { name: 'Forecast' })
    expect(screen.getAllByTestId('bill')).toHaveLength(1)
    expect(scrolled).toHaveLength(0)
    answer()
    await waitFor(() => expect(screen.getAllByTestId('bill')).toHaveLength(4))
    expect(scrolled).toHaveLength(1)
    await client.invalidateQueries({ queryKey: ['bills'] })
    expect(scrolled).toHaveLength(1)
  })

  it('stays at the top when opened from the menu', async () => {
    renderPage()
    await screen.findAllByTestId('bill')
    expect(scrolled).toHaveLength(0)
  })
})
