import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { pseudo } from '../i18n/pseudo'
import { dateFormatter } from '../lib/date'
import { seedCurrencies } from '../test/currencies'
import { ForecastPanel } from './ForecastPanel'

// Synthetic data only.
const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))

// The chart's module can be held back, to show the panel does not wait for it.
const chartModule = vi.hoisted(() => {
  let release = () => {}
  const gate = new Promise<void>((resolve) => (release = resolve))
  return { gate, release: () => release(), held: false, loaded: false }
})
vi.mock('../bills/ForecastChart', async () => {
  chartModule.loaded = true
  if (chartModule.held) await chartModule.gate
  return {
    ForecastChart: ({
      forecast,
      names,
      digits,
    }: {
      forecast: { accounts?: { accountUid?: string }[]; days?: unknown[] }
      names: ReadonlyMap<string, string>
      digits: (currency: string) => number
    }) => (
      <div
        data-testid="chart"
        data-days={(forecast.days ?? []).length}
        data-lines={(forecast.accounts ?? []).map((a) => names.get(a.accountUid ?? '')).join('|')}
        data-digits={digits('USD')}
      />
    ),
  }
})
// Read before any render: importing the panel must not have imported the chart.
const chartLoadedOnImport = chartModule.loaded

const account = (uid: string, name: string, over: object = {}) => ({
  uid,
  name,
  kind: 'bank',
  currency: 'USD',
  closed: false,
  ...over,
})

const accounts = {
  groups: [],
  accounts: [
    account('a-1', 'Canary Cheque'),
    account('a-2', 'Canary Saver'),
    account('a-3', 'Canary Old', { closed: true }),
    account('a-4', 'Canary Euro', { currency: 'EUR' }),
  ],
}

const line = (accountUid: string, over: object = {}) => ({
  accountUid,
  currency: 'USD',
  inTotal: true,
  startBalanceCents: 100,
  endBalanceCents: 200,
  omittedTransfers: 0,
  paymentMissing: false,
  days: [],
  lowPoints: [],
  ...over,
})

const forecast = (over: object = {}) => ({
  currency: 'USD',
  fromOn: '2030-12-31',
  untilOn: '2031-03-31',
  startBalanceCents: 123456,
  endBalanceCents: 777777,
  omittedTransfers: 0,
  omittedAccounts: 0,
  days: [
    { on: '2030-12-31', balanceCents: 123456 },
    { on: '2031-03-31', balanceCents: 777777 },
  ],
  lowPoints: [],
  accounts: [line('a-1'), line('a-2')],
  ...over,
})

function serve({
  body = forecast() as object,
  accountList = accounts as object,
  picked = [] as string[],
  failing = [] as string[],
} = {}) {
  get.mockImplementation(async (path: string) => {
    if (failing.includes(path)) return { data: undefined, error: {} }
    if (path === '/api/accounts') return { data: accountList, error: undefined }
    if (path === '/api/forecast') return { data: body, error: undefined }
    if (path === '/api/settings') return { data: { forecastAccountUids: picked }, error: undefined }
    return { data: undefined, error: {} }
  })
}

const forecastCalls = () => get.mock.calls.filter(([path]) => path === '/api/forecast')
const query = () =>
  (forecastCalls()[0][1] as { params: { query: { account: string[]; until: string } } }).params
    .query

function renderPanel({ lng = 'en-US', withCurrencies = true } = {}) {
  const client = createQueryClient()
  if (withCurrencies) seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n(lng)}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <ForecastPanel />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const summary = 'Total: $1,234.56 today, $7,777.77 at the end.'

/** The summary's paragraph: its amounts are elements of their own, so no one text node holds it. */
const paragraph = (text: string | RegExp) => (_: string, el: Element | null) =>
  el?.tagName === 'P' &&
  (typeof text === 'string' ? el.textContent === text : text.test(el.textContent ?? ''))

beforeEach(() => {
  localStorage.clear()
  get.mockReset()
  serve()
})
afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('loading the chart', () => {
  // Keep this first: the chart's module is imported only once in this file.
  it('shows the rest of the panel without waiting for the chart to load', async () => {
    expect(chartLoadedOnImport).toBe(false)
    chartModule.held = true
    renderPanel()
    expect(await screen.findByText(paragraph(summary))).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Full forecast' })).toBeInTheDocument()
    expect(screen.queryByTestId('chart')).not.toBeInTheDocument()
    chartModule.release()
    expect(await screen.findByTestId('chart')).toBeInTheDocument()
  })
})

describe('forecast panel', () => {
  it('draws the chart with the total and each account named', async () => {
    renderPanel()
    const chart = await screen.findByTestId('chart')
    expect(chart).toHaveAttribute('data-days', '2')
    expect(chart).toHaveAttribute('data-lines', 'Canary Cheque|Canary Saver')
    expect(chart).toHaveAttribute('data-digits', '2')
  })

  it.each([
    [new Date(2030, 10, 15, 12), '2031-02-13'],
    [new Date(2030, 11, 31, 23, 30), '2031-03-31'],
    [new Date(2031, 11, 1, 0, 30), '2032-02-29'],
  ])('asks for the 90 days after %s', async (now, until) => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(now)
    renderPanel()
    await screen.findByTestId('chart')
    expect(query().until).toBe(until)
  })

  it('shows the dates the response covers', async () => {
    serve({ body: forecast({ fromOn: '2032-02-29', untilOn: '2032-05-29' }) })
    renderPanel()
    const date = dateFormatter('en-US')
    expect(
      await screen.findByText(`${date('2032-02-29')} to ${date('2032-05-29')}`),
    ).toBeInTheDocument()
  })

  it.each([
    ['USD', -5, 0, 'Total: -$0.05 today, $0.00 at the end.'],
    ['USD', 1, -123456, 'Total: $0.01 today, -$1,234.56 at the end.'],
    ['JPY', -7777, 123456, 'Total: -¥7,777 today, ¥123,456 at the end.'],
  ])('shows the %s start and end balances %i and %i', async (currency, start, end, text) => {
    serve({
      body: forecast({ currency, startBalanceCents: start, endBalanceCents: end }),
    })
    renderPanel()
    expect(await screen.findByText(paragraph(text))).toBeInTheDocument()
  })

  it('links to the full forecast and has no picker of its own', async () => {
    const { container } = renderPanel()
    await screen.findByTestId('chart')
    expect(screen.getByRole('link', { name: 'Full forecast' })).toHaveAttribute(
      'href',
      '/bills#forecast',
    )
    expect(screen.queryByRole('textbox')).not.toBeInTheDocument()
    expect(screen.queryByRole('combobox')).not.toBeInTheDocument()
    expect(container.querySelector('input')).toBeNull()
  })
})

describe('accounts picked on the Bills page', () => {
  it('asks for the default set when nothing has been picked', async () => {
    renderPanel()
    await screen.findByTestId('chart')
    expect(query().account).toEqual([])
  })

  it('asks for the picked accounts, dropping closed and unknown ones', async () => {
    serve({ picked: ['a-2', 'a-3', 'a-gone', 'a-4'] })
    renderPanel()
    await screen.findByTestId('chart')
    for (const [, options] of forecastCalls()) {
      expect(options).toMatchObject({ params: { query: { account: ['a-2', 'a-4'] } } })
    }
  })

  it('says to pick an account, and asks for no forecast, when every picked one has just closed', async () => {
    serve({ picked: ['a-3'] })
    renderPanel()
    expect(
      await screen.findByText('Pick at least one account to see its forecast.'),
    ).toBeInTheDocument()
    expect(forecastCalls()).toHaveLength(0)
    expect(screen.queryByTestId('chart')).not.toBeInTheDocument()
    expect(screen.queryByText(paragraph(/^Total:/))).not.toBeInTheDocument()
  })

  it('says when the picked accounts could not be read, and uses the default set', async () => {
    serve({ failing: ['/api/settings'] })
    renderPanel()
    expect(
      await screen.findByText(/^Your choice of accounts could not be loaded/),
    ).toBeInTheDocument()
    await screen.findByTestId('chart')
    expect(query().account).toEqual([])
  })
})

describe('notices', () => {
  it('names each account left out of the total', async () => {
    serve({
      body: forecast({
        omittedAccounts: 1,
        accounts: [line('a-1'), line('a-4', { currency: 'EUR', inTotal: false })],
      }),
    })
    renderPanel()
    const list = await screen.findByRole('list', { name: 'Accounts left out of the total' })
    expect(within(list).getAllByRole('listitem')).toHaveLength(1)
    expect(list).toHaveTextContent(
      'Canary Euro is in EUR, not USD, so it is left out of the total.',
    )
  })

  it('names each card that is paid in full but has no bill paying it', async () => {
    serve({
      body: forecast({
        accounts: [line('a-1', { paymentMissing: true }), line('a-2')],
      }),
    })
    renderPanel()
    expect(
      await screen.findByText(/^Canary Cheque is set to pay its statement balance, but no bill/),
    ).toBeInTheDocument()
    expect(screen.queryByText(/^Canary Saver is set to pay/)).not.toBeInTheDocument()
  })

  it('warns of transfers left out of an account', async () => {
    serve({ body: forecast({ accounts: [line('a-1', { omittedTransfers: 3 })] }) })
    renderPanel()
    expect(await screen.findByText(/^Canary Cheque: 3 transfers from/)).toBeInTheDocument()
  })

  it('shows no notices when nothing is left out or missing', async () => {
    renderPanel()
    await screen.findByTestId('chart')
    expect(screen.queryByText(/left out/)).not.toBeInTheDocument()
    expect(screen.queryByText(/is set to pay/)).not.toBeInTheDocument()
    expect(
      screen.queryByRole('list', { name: 'Accounts left out of the total' }),
    ).not.toBeInTheDocument()
  })
})

describe('loading and failure', () => {
  it('shows a loader while the forecast loads', async () => {
    get.mockImplementation((path: string) =>
      path === '/api/forecast'
        ? new Promise(() => {})
        : Promise.resolve({ data: path === '/api/accounts' ? accounts : {}, error: undefined }),
    )
    renderPanel()
    await waitFor(() => expect(forecastCalls()).toHaveLength(1))
    expect(screen.getByLabelText('Loading')).toBeInTheDocument()
    expect(screen.queryByTestId('chart')).not.toBeInTheDocument()
  })

  it('shows no amounts until the currencies are known', async () => {
    get.mockImplementation((path: string) =>
      path === '/api/currencies'
        ? new Promise(() => {})
        : Promise.resolve({
            data: path === '/api/accounts' ? accounts : forecast(),
            error: undefined,
          }),
    )
    renderPanel({ withCurrencies: false })
    await waitFor(() => expect(forecastCalls()).toHaveLength(1))
    expect(screen.getByLabelText('Loading')).toBeInTheDocument()
    expect(screen.queryByText(paragraph(/^Total:/))).not.toBeInTheDocument()
    expect(screen.queryByTestId('chart')).not.toBeInTheDocument()
  })

  it.each([
    ['/api/forecast', 'The forecast could not be loaded.'],
    ['/api/accounts', 'The accounts could not be loaded.'],
  ])('says so when %s fails', async (path, message) => {
    serve({ failing: [path] })
    renderPanel()
    expect(await screen.findByText(message)).toBeInTheDocument()
    expect(screen.queryByTestId('chart')).not.toBeInTheDocument()
  })

  it('says when there are no accounts', async () => {
    serve({
      accountList: { groups: [], accounts: [] },
      body: forecast({ accounts: [], days: [] }),
    })
    renderPanel()
    const { accounts: text } = (await import('../i18n/en.json')).default
    expect(await screen.findByText(text.empty)).toBeInTheDocument()
  })

  it('takes its text from the catalogue', async () => {
    renderPanel({ lng: 'pseudo' })
    expect(await screen.findByRole('link', { name: pseudo('Full forecast') })).toBeInTheDocument()
    expect(screen.queryByText('Full forecast')).not.toBeInTheDocument()
  })
})

describe('a book with no base currency', () => {
  const noBase = (accountList: object) =>
    get.mockImplementation(async (path: string) =>
      path === '/api/accounts'
        ? { data: accountList, error: undefined }
        : { data: undefined, error: { code: 'NO_BASE_CURRENCY' } },
    )
  const failed = 'The forecast could not be loaded.'
  const message = 'Nothing to show yet: this book has no base currency.'

  it('says only that there are no accounts when it has none', async () => {
    noBase({ groups: [], accounts: [] })
    renderPanel()
    await waitFor(() => expect(forecastCalls()).toHaveLength(1))
    expect(await screen.findByText('No accounts to show.')).toBeInTheDocument()
    expect(screen.queryByText(failed)).not.toBeInTheDocument()
    expect(screen.queryByText(message)).not.toBeInTheDocument()
  })

  it('shows an empty state, not an error, when it has accounts', async () => {
    noBase(accounts)
    renderPanel()
    expect(await screen.findByText(message)).toBeInTheDocument()
    expect(screen.queryByText(failed)).not.toBeInTheDocument()
  })
})
