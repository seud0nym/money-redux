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
import { forecastOption } from './ForecastChart'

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
    currency: null,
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

function renderPage() {
  const client = createQueryClient()
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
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
  })

  it('enters a bill with the occurrence it shows, then reads the list afresh', async () => {
    post.mockResolvedValue({ data: { scheduleUid: 's-1', active: true }, error: undefined })
    renderPage()
    await userEvent.click(await screen.findByRole('button', { name: /Enter Canary Power/ }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    expect(post).toHaveBeenCalledWith('/api/bills/{uid}/enter', {
      params: { path: { uid: 's-1' } },
      body: { occurrenceOn: '2030-01-10' },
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
  })

  it('cannot enter a bill whose lines do not add up or that has no account', async () => {
    renderPage()
    expect(await screen.findByRole('button', { name: /Enter Canary Broken/ })).toBeDisabled()
    expect(screen.getByRole('button', { name: /Enter Canary Reminder/ })).toBeDisabled()
    expect(screen.getByRole('button', { name: /Skip Canary Reminder/ })).toBeEnabled()
  })

  it('shows a refused request by its code, not the server text', async () => {
    post.mockResolvedValue({ data: undefined, error: { code: 'BILL_NOT_DUE', params: {} } })
    renderPage()
    await userEvent.click(await screen.findByRole('button', { name: /Enter Canary Power/ }))
    expect(await screen.findByRole('alert')).toHaveTextContent('no longer the next one')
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

describe('forecast', () => {
  it('forecasts the first open account over 90 days and summarises it', async () => {
    renderPage()
    expect(await screen.findByTestId('chart')).toHaveAttribute('data-days', '3')
    expect(screen.getByTestId('forecast-summary')).toHaveTextContent(
      'Canary Cheque: $1,000.00 today, $2,500.00 at the end.',
    )
    expect(screen.getByText(/2 transfers from schedules/)).toBeInTheDocument()
    const call = get.mock.calls.find(([p]) => p === '/api/forecast')
    expect(call?.[1].params.query.account).toEqual(['a-1'])
    expect(call?.[1].params.query.until).toMatch(/^\d{4}-\d{2}-\d{2}$/)
  })

  it('offers open accounts only and forecasts the one chosen', async () => {
    renderPage()
    await screen.findByTestId('chart')
    const section = screen.getByRole('region', { name: 'Forecast' })
    const input = within(section)
      .getAllByLabelText('Account')
      .find((el) => el.tagName === 'INPUT')!
    await userEvent.click(input)
    const saver = await screen.findByRole('option', { name: 'Canary Saver' })
    expect(screen.queryByRole('option', { name: 'Canary Old' })).not.toBeInTheDocument()
    await userEvent.click(saver)
    await waitFor(() =>
      expect(
        get.mock.calls.some(
          ([p, o]) => p === '/api/forecast' && o.params.query.account?.[0] === 'a-2',
        ),
      ).toBe(true),
    )
  })
})

describe('low points', () => {
  it('lists the low points as text, for those who cannot hover the chart', async () => {
    renderPage()
    const list = await screen.findByRole('list', { name: 'Low points' })
    const items = within(list).getAllByRole('listitem')
    expect(items).toHaveLength(1)
    expect(items[0]).toHaveTextContent('1/2/30: $400.00')
  })
})

describe('forecast chart options', () => {
  const option = forecastOption(forecast, 'Balance', 'Low point', 2, 'en-US', false)

  it('plots the balance by day and marks the low point', () => {
    const series = option.series[0]
    expect(series.data).toEqual([100000, 40000, 250000])
    expect(option.xAxis.data).toEqual(['2030-01-01', '2030-01-02', '2030-01-03'])
    expect(series.markPoint.data).toEqual([
      { name: '2030-01-02', coord: ['2030-01-02', 40000], value: 40000 },
    ])
  })

  it('keeps value-axis ticks to whole cents and localises the pointer date', () => {
    expect(option.yAxis.minInterval).toBe(1)
    expect(option.yAxis.axisLabel.formatter(0)).toBe('$0.00')
    expect(option.xAxis.axisPointer.label.formatter({ value: '2030-01-02' })).toBe('1/2/30')
  })

  it('formats the axis and tooltip as money from integer cents', () => {
    expect(option.yAxis.axisLabel.formatter(123456)).toBe('$1,234.56')
    expect(option.tooltip.valueFormatter(-50)).toBe('-$0.50')
  })
})
