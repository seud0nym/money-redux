import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { seedCurrencies, TEST_MINOR_UNITS } from '../test/currencies'
import { AccountsForecast } from './AccountsForecast'
import { forecastOption } from './ForecastChart'

// Synthetic data only.
const accounts = {
  groups: [],
  accounts: [
    { uid: 'a-1', name: 'Canary Cheque', kind: 'bank', currency: 'USD', closed: false },
    { uid: 'a-2', name: 'Canary Saver', kind: 'bank', currency: 'USD', closed: false },
    { uid: 'a-3', name: 'Canary Old', kind: 'bank', currency: 'USD', closed: true },
    { uid: 'a-4', name: 'Canary Euro', kind: 'bank', currency: 'EUR', closed: false },
  ],
}

const line = (uid: string, currency: string, inTotal: boolean, balances: number[]) => {
  const days = balances.map((balanceCents, i) => ({
    on: `2030-01-0${i + 1}`,
    balanceCents,
    items: [],
  }))
  return {
    accountUid: uid,
    currency,
    inTotal,
    startBalanceCents: balances[0],
    endBalanceCents: balances[balances.length - 1],
    omittedTransfers: 0,
    paymentMissing: false,
    days,
    lowPoints: [{ on: '2030-01-02', balanceCents: balances[1] }],
  }
}

const forecastSet = {
  currency: 'USD',
  fromOn: '2030-01-01',
  untilOn: '2030-01-03',
  startBalanceCents: 150000,
  endBalanceCents: 300000,
  omittedTransfers: 0,
  omittedAccounts: 1,
  days: [
    { on: '2030-01-01', balanceCents: 150000 },
    { on: '2030-01-02', balanceCents: 60000 },
    { on: '2030-01-03', balanceCents: 300000 },
  ],
  lowPoints: [{ on: '2030-01-02', balanceCents: 60000 }],
  accounts: [
    line('a-1', 'USD', true, [100000, 40000, 250000]),
    line('a-2', 'USD', true, [50000, 20000, 50000]),
    { ...line('a-4', 'EUR', false, [7000, 7000, 7000]), omittedTransfers: 3 },
  ],
}

const get = vi.fn()
const put = vi.fn()
vi.mock('../api/client', () => ({
  api: { GET: (...a: unknown[]) => get(...a), PUT: (...a: unknown[]) => put(...a) },
}))

// The settings as the server keeps them: a save is what the next read answers.
let kept: string[] = []
const settings = () => ({
  locale: 'en-US',
  fyStartMonth: 1,
  fyStartDay: 1,
  firstDayOfWeek: 7,
  forecastAccountUids: kept,
})
/** Answers each path with its synthetic data, unless `over` has another answer for it. */
const serve = (over: Record<string, () => Promise<unknown>> = {}) =>
  get.mockImplementation((path: string) => {
    if (over[path]) return over[path]()
    const data =
      path === '/api/accounts' ? accounts : path === '/api/settings' ? settings() : forecastSet
    return Promise.resolve({ data, error: undefined })
  })
const never = () => new Promise(() => {})
const answer = (data: unknown) => () => Promise.resolve({ data, error: undefined })
const refuse = () => Promise.resolve({ data: undefined, error: { code: 'INTERNAL', params: {} } })
// jsdom has no layout: the chart is checked through its options below.
vi.mock('./ForecastChart', async (orig) => ({
  ...(await orig<typeof import('./ForecastChart')>()),
  ForecastChart: ({ forecast: f }: { forecast: { accounts?: unknown[] } }) => (
    <div data-testid="chart" data-lines={(f.accounts ?? []).length} />
  ),
}))

function renderForecast(withCurrencies = true, client = createQueryClient()) {
  if (withCurrencies) seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <AccountsForecast />
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const accountsInput = () =>
  within(screen.getByRole('region', { name: 'Forecast' }))
    .getAllByLabelText('Accounts')
    .find((el) => el.tagName === 'INPUT')!
const toggleSaver = async () => {
  await userEvent.click(accountsInput())
  await userEvent.click(await screen.findByRole('option', { name: 'Canary Saver' }))
}
const pills = () =>
  Array.from(
    screen.getByRole('region', { name: 'Forecast' }).querySelectorAll('.mantine-Pill-root'),
  ).map((el) => el.textContent)

const forecastCalls = () => get.mock.calls.filter(([p]) => p === '/api/forecast')

beforeEach(() => {
  kept = []
  get.mockReset()
  serve()
  put.mockReset()
  put.mockImplementation((_: string, { body }: { body: { forecastAccountUids: string[] } }) => {
    kept = body.forecastAccountUids
    return Promise.resolve({ data: settings(), error: undefined })
  })
})

describe('currency metadata', () => {
  it('shows no amounts until the currencies are known', async () => {
    serve({ '/api/currencies': never })
    renderForecast(false)
    await waitFor(() => expect(forecastCalls().length).toBeGreaterThan(0))
    expect(screen.queryByTestId('forecast-summary')).not.toBeInTheDocument()
    expect(screen.getByLabelText('Loading')).toBeInTheDocument()
  })
})

describe('changing the choice', () => {
  it('shows a loader over the previous forecast while the next one loads', async () => {
    kept = ['a-1']
    renderForecast()
    await screen.findByTestId('chart')
    serve({ '/api/forecast': never })
    await toggleSaver()
    expect(await screen.findByLabelText('Loading')).toBeInTheDocument()
    expect(screen.getByTestId('chart')).toBeInTheDocument()
  })

  it('shows no forecast once every account is cleared', async () => {
    kept = ['a-1']
    renderForecast()
    await screen.findByTestId('chart')
    const section = screen.getByRole('region', { name: 'Forecast' })
    await userEvent.click(section.querySelector('.mantine-Pill-remove')!)
    expect(
      await screen.findByText('Pick at least one account to see its forecast.'),
    ).toBeInTheDocument()
    expect(screen.queryByTestId('chart')).not.toBeInTheDocument()
    expect(screen.queryByTestId('forecast-summary')).not.toBeInTheDocument()
  })
})

describe('account picker', () => {
  it('starts from the default set the server chooses and shows its accounts as picked', async () => {
    renderForecast()
    await screen.findByTestId('chart')
    expect(forecastCalls()[0][1].params.query.account).toEqual([])
    expect(pills()).toEqual(['Canary Cheque', 'Canary Saver', 'Canary Euro'])
  })

  it('offers open accounts only, forecasts the choice and saves it, nothing else', async () => {
    renderForecast()
    await screen.findByTestId('chart')
    await userEvent.click(accountsInput())
    expect(screen.queryByRole('option', { name: 'Canary Old' })).not.toBeInTheDocument()
    await userEvent.click(await screen.findByRole('option', { name: 'Canary Saver' }))
    await waitFor(() =>
      expect(
        forecastCalls().some(([, o]) => {
          const q = o.params.query.account as string[]
          return q.includes('a-1') && q.includes('a-4') && !q.includes('a-2')
        }),
      ).toBe(true),
    )
    expect(put.mock.calls).toEqual([
      ['/api/settings', { body: { forecastAccountUids: ['a-1', 'a-4'] } }],
    ])
  })

  it('offers an open account the default set leaves out, and forecasts it once picked', async () => {
    const without = { ...forecastSet, accounts: [forecastSet.accounts[0]] }
    serve({ '/api/forecast': answer(without) })
    renderForecast()
    await screen.findByTestId('chart')
    await toggleSaver()
    await waitFor(() =>
      expect(forecastCalls().at(-1)![1].params.query.account).toEqual(['a-1', 'a-2']),
    )
  })

  it('uses the saved choice, dropping accounts that have closed or gone', async () => {
    kept = ['a-2', 'a-3', 'a-gone']
    renderForecast()
    await screen.findByTestId('chart')
    expect(forecastCalls()[0][1].params.query.account).toEqual(['a-2'])
  })
})

describe('omitted accounts and low points', () => {
  it('warns of transfers left out of an account outside the total', async () => {
    renderForecast()
    expect(await screen.findByText(/Canary Euro: 3 transfers from schedules/)).toBeInTheDocument()
  })

  it('says which card is set to pay its statement balance but has no bill that pays it', async () => {
    const [first, ...rest] = forecastSet.accounts
    serve({
      '/api/forecast': answer({
        ...forecastSet,
        accounts: [{ ...first, paymentMissing: true }, ...rest],
      }),
    })
    renderForecast()
    expect(
      await screen.findByText(/^Canary Cheque is set to pay its statement balance/),
    ).toBeInTheDocument()
    expect(screen.queryByText(/^Canary Saver is set to pay/)).not.toBeInTheDocument()
  })

  it('lists an account left out of the total, with the reason', async () => {
    renderForecast()
    const list = await screen.findByRole('list', { name: 'Accounts left out of the total' })
    expect(within(list).getAllByRole('listitem')).toHaveLength(1)
    expect(list).toHaveTextContent(
      'Canary Euro is in EUR, not USD, so it is left out of the total.',
    )
  })

  it('summarises the total and lists its low points, then each account on request', async () => {
    renderForecast()
    expect(await screen.findByTestId('forecast-summary')).toHaveTextContent(
      'Total: $1,500.00 today, $3,000.00 at the end.',
    )
    const total = screen.getByRole('list', { name: 'Low points' })
    expect(total).toHaveTextContent('1/2/30: $600.00')
    const toggle = screen.getByRole('button', { name: 'Show low points by account' })
    await userEvent.click(toggle)
    expect(screen.getByRole('button', { name: 'Hide low points by account' })).toBeInTheDocument()
    const cheque = screen.getByRole('list', { name: 'Low points of Canary Cheque', hidden: true })
    expect(cheque).toHaveTextContent('1/2/30: $400.00')
    // The euro account's low point is in its own currency.
    const euro = screen.getByRole('list', { name: 'Low points of Canary Euro', hidden: true })
    expect(euro).toHaveTextContent('1/2/30: €70.00')
  })
})

describe('keeping the choice on the server', () => {
  it('waits for the saved choice before asking for a forecast or offering the picker', async () => {
    serve({ '/api/settings': never })
    renderForecast()
    await waitFor(() => expect(get.mock.calls.some(([p]) => p === '/api/accounts')).toBe(true))
    expect(screen.getByLabelText('Loading')).toBeInTheDocument()
    expect(accountsInput()).toBeDisabled()
    expect(forecastCalls()).toHaveLength(0)
  })

  it('starts from the choice saved elsewhere since the last visit', async () => {
    const client = createQueryClient()
    kept = ['a-1']
    const { unmount } = renderForecast(true, client)
    await screen.findByTestId('chart')
    unmount()
    kept = ['a-2']
    renderForecast(true, client)
    await waitFor(() => expect(pills()).toEqual(['Canary Saver']))
  })

  it('starts the next visit from the choice just saved, before it is read again', async () => {
    const client = createQueryClient()
    const { unmount } = renderForecast(true, client)
    await screen.findByTestId('chart')
    await toggleSaver()
    await waitFor(() => expect(kept).toEqual(['a-1', 'a-4']))
    unmount()
    serve({ '/api/settings': never })
    renderForecast(true, client)
    await waitFor(() => expect(pills()).toEqual(['Canary Cheque', 'Canary Euro']))
  })

  it('saves clearing every account as the default set, for the next visit', async () => {
    const client = createQueryClient()
    kept = ['a-1']
    const { unmount } = renderForecast(true, client)
    await screen.findByTestId('chart')
    const section = screen.getByRole('region', { name: 'Forecast' })
    await userEvent.click(section.querySelector('.mantine-Pill-remove')!)
    await screen.findByText('Pick at least one account to see its forecast.')
    await waitFor(() => expect(kept).toEqual([]))
    unmount()
    renderForecast(true, client)
    await waitFor(() => expect(forecastCalls().at(-1)![1].params.query.account).toEqual([]))
  })

  it('saves quick picks one after the other, so the last one is kept', async () => {
    const release: (() => void)[] = []
    put.mockImplementation(
      (_: string, { body }: { body: { forecastAccountUids: string[] } }) =>
        new Promise((resolve) =>
          release.push(() => {
            kept = body.forecastAccountUids
            resolve({ data: settings(), error: undefined })
          }),
        ),
    )
    renderForecast()
    await screen.findByTestId('chart')
    await toggleSaver()
    await userEvent.click(await screen.findByRole('option', { name: 'Canary Euro' }))
    // The picker shows both picks although the first is still being saved.
    expect(pills()).toEqual(['Canary Cheque'])
    expect(put).toHaveBeenCalledTimes(1)
    release[0]()
    await waitFor(() => expect(put).toHaveBeenCalledTimes(2))
    release[1]()
    await waitFor(() => expect(kept).toEqual(['a-1']))
    expect(pills()).toEqual(['Canary Cheque'])
  })

  it('says when the saved choice could not be read, and uses the default set', async () => {
    serve({ '/api/settings': refuse })
    renderForecast()
    expect(await screen.findByText(/^Your choice of accounts could not be loaded/)).toBeVisible()
    await screen.findByTestId('chart')
    expect(forecastCalls()[0][1].params.query.account).toEqual([])
  })

  it('says when the choice could not be read again, and uses the one read last', async () => {
    const client = createQueryClient()
    kept = ['a-1']
    const { unmount } = renderForecast(true, client)
    await screen.findByTestId('chart')
    unmount()
    serve({ '/api/settings': refuse })
    renderForecast(true, client)
    expect(
      await screen.findByText(/^Your choice of accounts could not be loaded again/),
    ).toBeVisible()
    expect(pills()).toEqual(['Canary Cheque'])
  })

  it('says to pick an account when every saved one has closed, not the default set', async () => {
    kept = ['a-3']
    renderForecast()
    await screen.findByText('Pick at least one account to see its forecast.')
    expect(forecastCalls()).toHaveLength(0)
  })

  it('ignores a save that finishes after the book it was made in was closed', async () => {
    let release = () => {}
    const slow = answer({ ...settings(), forecastAccountUids: ['a-1', 'a-4'] })
    put.mockImplementation(() => new Promise((resolve) => (release = () => resolve(slow()))))
    const client = createQueryClient()
    const { unmount } = renderForecast(true, client)
    await screen.findByTestId('chart')
    await toggleSaver()
    unmount()
    // As closing the book does (useBook), before another book is opened.
    client.removeQueries()
    client.getMutationCache().clear()
    seedCurrencies(client)
    kept = ['a-2']
    renderForecast(true, client)
    await waitFor(() => expect(pills()).toEqual(['Canary Saver']))
    release()
    await new Promise((r) => setTimeout(r, 50))
    expect(pills()).toEqual(['Canary Saver'])
  })

  it('says when the choice could not be saved, and still forecasts it', async () => {
    put.mockImplementation(refuse)
    renderForecast()
    await screen.findByTestId('chart')
    await toggleSaver()
    expect(await screen.findByText(/^Your choice of accounts could not be saved/)).toBeVisible()
    expect(pills()).toEqual(['Canary Cheque', 'Canary Euro'])
    await waitFor(() =>
      expect(forecastCalls().at(-1)![1].params.query.account).toEqual(['a-1', 'a-4']),
    )
  })
})

describe('forecast chart options', () => {
  const names = new Map([
    ['a-1', 'Canary Cheque'],
    ['a-2', 'Canary Saver'],
    ['a-4', 'Canary Euro'],
  ])
  const option = forecastOption(forecastSet, {
    names,
    totalName: 'Total',
    lowName: 'Low point',
    digits: TEST_MINOR_UNITS,
    locale: 'en-US',
    dark: false,
  })
  // The option is plain data: read it loosely.
  const series = option.series as {
    name: string
    data: number[]
    markPoint?: { data: unknown[] }
  }[]

  it('plots the total and one line per account, named for the account', () => {
    expect(series.map((s) => s.name)).toEqual([
      'total',
      'account:a-1',
      'account:a-2',
      'account:a-4',
    ])
    const label = option.legend.formatter
    expect(series.map((s) => label(s.name))).toEqual([
      'Total',
      'Canary Cheque',
      'Canary Saver',
      'Canary Euro',
    ])
    expect(series[0].data).toEqual([150000, 60000, 300000])
    expect(series[1].data).toEqual([100000, 40000, 250000])
    expect(option.xAxis.data).toEqual(['2030-01-01', '2030-01-02', '2030-01-03'])
  })

  it('marks the total’s low point and starts a line outside the total hidden', () => {
    expect(series[0].markPoint?.data).toEqual([
      { name: '2030-01-02', coord: ['2030-01-02', 60000], value: 60000 },
    ])
    expect(option.legend.selected).toEqual({ 'account:a-4': false })
  })

  it('keeps an account named Total apart from the total line', () => {
    const o = forecastOption(forecastSet, {
      names: new Map([['a-4', 'Total']]),
      totalName: 'Total',
      lowName: 'Low point',
      digits: TEST_MINOR_UNITS,
      locale: 'en-US',
      dark: false,
    })
    const keys = (o.series as { name: string }[]).map((s) => s.name)
    expect(new Set(keys).size).toBe(keys.length)
    expect(o.legend.selected).toEqual({ 'account:a-4': false })
  })

  it('formats money from integer cents in each line’s own currency', () => {
    expect(option.yAxis.minInterval).toBe(1)
    expect(option.yAxis.axisLabel.formatter(123456)).toBe('$1,234.56')
    const tip = option.tooltip.formatter([
      { axisValue: '2030-01-02', seriesName: 'total', value: 60000 },
      { axisValue: '2030-01-02', seriesName: 'account:a-4', value: 7000 },
    ])
    expect(tip).toBe('1/2/30<br/>Total: $600.00<br/>Canary Euro: €70.00')
  })

  it('has a gap where a balance was not read exactly, and no low point there', () => {
    const o = forecastOption(
      {
        ...forecastSet,
        days: [
          { on: '2030-01-01', balanceCents: 5 },
          { on: '2030-01-02', balanceCents: -Infinity },
          { on: '2030-01-03', balanceCents: 7 },
        ],
      },
      {
        names,
        totalName: 'Total',
        lowName: 'Low point',
        digits: TEST_MINOR_UNITS,
        locale: 'en-US',
        dark: false,
      },
    )
    const [total] = o.series as unknown as { data: unknown[]; markPoint: { data: unknown[] } }[]
    expect(total.data).toEqual([5, null, 7])
    expect(total.markPoint.data).toEqual([])
    const row = { axisValue: '2030-01-02', seriesName: 'total', value: null }
    expect(o.tooltip.formatter([row])).toBe('1/2/30<br/>Total: \u2014')
  })

  type Line = {
    name: string
    z?: number
    areaStyle?: { color: string; opacity: number }
    lineStyle: { color?: string; type?: string | number[] }
    markPoint?: { data: unknown[] }
  }
  const build = (set: typeof forecastSet, dark: boolean) =>
    forecastOption(set, {
      names,
      totalName: 'Total',
      lowName: 'Low point',
      digits: TEST_MINOR_UNITS,
      locale: 'en-US',
      dark,
    })
  const linesOf = (o: ReturnType<typeof build>) => o.series as unknown as Line[]

  it.each([false, true])('draws the total as an area behind the accounts (dark: %s)', (dark) => {
    const [total, ...rest] = linesOf(build(forecastSet, dark))
    expect(total.name).toBe('total')
    expect(total.areaStyle?.opacity).toBeLessThan(0.5)
    for (const a of rest) {
      expect(a.areaStyle).toBeUndefined()
      expect(a.z).toBeGreaterThan(total.z!)
    }
  })

  it.each([false, true])('sets faint grid lines and a stronger zero line (dark: %s)', (dark) => {
    const o = build(forecastSet, dark)
    const grid = o.yAxis.splitLine.lineStyle.color
    const zero = o.xAxis.axisLine.lineStyle.color
    expect(o.xAxis.axisLine.onZero).toBe(true)
    expect(zero).not.toBe(grid)
    expect(linesOf(o).map((s) => s.lineStyle.color)).not.toContain(grid)
  })

  it('shows one account once, with the low points on its line', () => {
    const one = {
      ...forecastSet,
      accounts: [forecastSet.accounts[0], forecastSet.accounts[2]],
    }
    const o = build(one, false)
    const lines = linesOf(o)
    expect(lines.map((s) => s.name)).toEqual(['account:a-1', 'account:a-4'])
    expect(lines[0].areaStyle).toBeUndefined()
    expect(lines[0].markPoint?.data).toHaveLength(1)
    expect(lines[1].markPoint).toBeUndefined()
    expect(o.legend.selected).toEqual({ 'account:a-4': false })
  })

  it.each([false, true])('gives each of many accounts its own look (dark: %s)', (dark) => {
    const many = {
      ...forecastSet,
      accounts: Array.from({ length: 12 }, (_, i) => line(`m-${i}`, 'USD', true, [1, 2, 3])),
    }
    const looks = linesOf(build(many, dark))
      .slice(1)
      .map((s) => JSON.stringify([s.lineStyle.color, s.lineStyle.type]))
    expect(new Set(looks).size).toBe(12)
  })
})
