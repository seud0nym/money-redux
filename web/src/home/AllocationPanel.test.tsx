import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import type { components } from '../api/schema'
import { createI18n } from '../i18n'
import { pseudo } from '../i18n/pseudo'
import { dateFormatter, today } from '../lib/date'
import { seedCurrencies } from '../test/currencies'
import { AllocationPanel } from './AllocationPanel'

// Synthetic data only.
type Portfolio = components['schemas']['Portfolio']
type Security = components['schemas']['PortfolioSecurity']
type Cash = components['schemas']['PortfolioCash']

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))
// jsdom has no layout: the chart is replaced by what it was given.
vi.mock('./AllocationChart', () => ({
  AllocationChart: ({ slices }: { slices: { name: string; cents: number; color: string }[] }) => (
    <div
      data-testid="chart"
      data-names={slices.map((s) => s.name).join('|')}
      data-cents={slices.map((s) => s.cents).join(',')}
      data-colors={slices.map((s) => s.color).join('|')}
    />
  ),
}))

const sec = (name: string, cents: number | null, over: Partial<Security> = {}): Security => ({
  securityUid: `u-${name}`,
  securityName: name,
  symbol: null,
  currency: 'USD',
  quantityE8: '100000000',
  marketValueCents: cents,
  costBasisCents: 100,
  averageCostE10: '10000000000',
  gainE6: 0,
  shareE6: 100000,
  leftOut: null,
  ...over,
})

const cash = (balanceCents: number, over: Partial<Cash> = {}): Cash => ({
  currency: 'USD',
  balanceCents,
  shareE6: 100000,
  leftOut: null,
  ...over,
})

const portfolio = (over: Partial<Portfolio> = {}): Portfolio => ({
  currency: 'USD',
  accounts: 1,
  totalCents: 1000000,
  securities: [
    sec('Canary Alpha', 750000, { shareE6: 750000 }),
    sec('Canary Beta', 50000, { shareE6: 50000 }),
  ],
  cash: [cash(200000, { shareE6: 200000 })],
  valueOnly: { accounts: 0, valueCents: 0 },
  ...over,
})

/** `Canary S01` is the largest (n * 100 cents) down to `Canary S<n>` (100 cents); no cash. */
const ranked = (n: number) =>
  portfolio({
    securities: Array.from({ length: n }, (_, i) =>
      sec(`Canary S${String(i + 1).padStart(2, '0')}`, (n - i) * 100),
    ),
    cash: [cash(0)],
  })

const serve = (body: Portfolio) =>
  get.mockImplementation(async (path: string) =>
    path === '/api/portfolio' ? { data: body, error: undefined } : { data: undefined, error: {} },
  )

function renderPanel(lng = 'en-US') {
  const client = createQueryClient()
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n(lng)}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <AllocationPanel />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const legend = () => screen.findByRole('list', { name: 'Allocation' })
/** The list's own rows, not those of a list nested in one of them. */
const rows = (list: HTMLElement) =>
  within(list)
    .getAllByRole('listitem')
    .filter((li) => li.parentElement === list)
const names = (items: HTMLElement[]) =>
  items.map(
    (li) => /Canary S\d\d|Canary [A-Za-z]+|Cash|Other \(\d+ holdings?\)/.exec(li.textContent)?.[0],
  )
const notShown = (text: RegExp) => {
  const found = screen.queryByText(text)
  if (found) expect(found).not.toBeVisible()
}
const chart = () => screen.findByTestId('chart')
const leftOut = () => screen.findByRole('list', { name: 'Left out' })

beforeEach(() => {
  get.mockReset()
  serve(portfolio())
})
afterEach(() => vi.useRealTimers())

describe('investment allocation panel', () => {
  it('draws one slice per security and one for cash, largest first, each its own colour', async () => {
    renderPanel()
    const pie = await chart()
    expect(pie).toHaveAttribute('data-names', 'Canary Alpha|Cash|Canary Beta')
    expect(pie).toHaveAttribute('data-cents', '750000,200000,50000')
    const colors = (pie.getAttribute('data-colors') ?? '').split('|')
    expect(new Set(colors.filter(Boolean)).size).toBe(3)
  })

  it('lists each slice in the legend with its share and value', async () => {
    renderPanel()
    const shown = rows(await legend())
    expect(names(shown)).toEqual(['Canary Alpha', 'Cash', 'Canary Beta'])
    expect(shown[0]).toHaveTextContent('75%')
    expect(shown[0]).toHaveTextContent('$7,500.00')
    expect(shown[1]).toHaveTextContent('20%')
    expect(shown[1]).toHaveTextContent('$2,000.00')
    expect(shown[2]).toHaveTextContent('5%')
    expect(shown[2]).toHaveTextContent('$500.00')
  })

  it('shows a share with at most one decimal, and cents exactly', async () => {
    serve(
      portfolio({
        totalCents: 3,
        securities: [
          sec('Canary Twothirds', 2, { shareE6: 666667 }),
          sec('Canary Third', 1, { shareE6: 333333 }),
        ],
        cash: [],
      }),
    )
    renderPanel()
    const [two, one] = rows(await legend())
    expect(two).toHaveTextContent('66.7%')
    expect(two).toHaveTextContent('$0.02')
    expect(one).toHaveTextContent('33.3%')
    expect(one).toHaveTextContent('$0.01')
  })

  it.each([
    [new Date(2030, 11, 31, 23, 30), '2030-12-31'],
    [new Date(2031, 0, 1, 0, 30), '2031-01-01'],
  ])('shows the local date at %s and the total value', async (now, day) => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(now)
    expect(today()).toBe(day)
    const { container } = renderPanel()
    await legend()
    expect(container).toHaveTextContent(`As at ${dateFormatter('en-US')(day)}`)
    expect(container).toHaveTextContent('Total value: $10,000.00')
  })

  it('says when the total is too large to work out', async () => {
    serve(portfolio({ totalCents: null }))
    renderPanel()
    expect(await screen.findByText('The total value is too large to work out.')).toBeInTheDocument()
    expect(screen.queryByText(/^Total value/)).not.toBeInTheDocument()
  })

  it('shows six slices without an Other slice', async () => {
    serve(ranked(6))
    renderPanel()
    expect(rows(await legend())).toHaveLength(6)
    expect((await chart()).getAttribute('data-cents')).toBe('600,500,400,300,200,100')
    expect(screen.queryByText(/^Other/)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /other holdings/ })).not.toBeInTheDocument()
  })

  it('groups a seventh holding as Other, in the singular', async () => {
    serve(ranked(7))
    renderPanel()
    const shown = rows(await legend())
    expect(shown).toHaveLength(7)
    expect(names(shown)[6]).toBe('Other (1 holding)')
    expect(shown[6]).toHaveTextContent('$1.00')
  })

  it('totals the rest in one Other slice and lists them when expanded', async () => {
    const body = ranked(8)
    body.securities![6].shareE6 = 55556
    serve(body)
    renderPanel()
    const list = await legend()
    const other = rows(list)[6]
    expect(rows(list)).toHaveLength(7)
    expect(other).toHaveTextContent('Other (2 holdings)')
    expect(other).toHaveTextContent('$3.00')
    const pie = await chart()
    expect(pie.getAttribute('data-names')?.split('|')[6]).toBe('Other (2 holdings)')
    expect(pie).toHaveAttribute('data-cents', '800,700,600,500,400,300,300')
    notShown(/Canary S07/)

    const show = screen.getByRole('button', { name: 'Show the other holdings' })
    expect(show).toHaveAttribute('aria-expanded', 'false')
    await userEvent.click(show)
    const nested = await within(other).findByRole('list')
    const inside = within(nested).getAllByRole('listitem')
    expect(names(inside)).toEqual(['Canary S07', 'Canary S08'])
    expect(inside[0]).toHaveTextContent('$2.00')
    expect(inside[0]).toHaveTextContent('5.6%')

    await userEvent.click(screen.getByRole('button', { name: 'Hide the other holdings' }))
    expect(screen.getByRole('button', { name: 'Show the other holdings' })).toHaveAttribute(
      'aria-expanded',
      'false',
    )
    await waitFor(() => notShown(/Canary S07/))
  })

  it("works out Other's share from its sum, not from the rounded shares", async () => {
    const body = ranked(8)
    body.totalCents = 2500000
    body.securities![6] = sec('Canary S07', 624, { shareE6: 250 })
    body.securities![7] = sec('Canary S08', 624, { shareE6: 250 })
    body.securities!.slice(0, 6).forEach((s) => (s.marketValueCents = 1000))
    serve(body)
    renderPanel()
    const other = rows(await legend())[6]
    expect(other).toHaveTextContent('$12.48')
    expect(other).toHaveTextContent('0%')
    expect(other).not.toHaveTextContent('0.1%')
  })

  it('adds up Other to the cent beyond what a float holds', async () => {
    const body = ranked(8)
    body.securities!.forEach((s) => (s.marketValueCents = 4503599627370497))
    body.securities![7].marketValueCents = 4503599627370496
    serve(body)
    renderPanel()
    expect(rows(await legend())[6]).toHaveTextContent('$90,071,992,547,409.93')
  })

  it.each([1, 8])('lists holdings not read exactly, with no chart: %d of 8', async (n) => {
    const body = ranked(8)
    body.securities!.forEach((s, j) => {
      s.marketValueCents = j < n ? Infinity : 100
    })
    serve(body)
    renderPanel()
    const list = rows(await legend())
    expect(list[0]).toHaveTextContent('>$90,071,992,547,409.91')
    expect(list[6]).toHaveTextContent(n === 1 ? '$2.00' : '>$90,071,992,547,409.91')
    expect(screen.queryByTestId('chart')).not.toBeInTheDocument()
  })

  it('leaves a zero cash balance and left-out holdings out of the slices', async () => {
    serve(
      portfolio({
        securities: [
          sec('Canary Alpha', 750000),
          sec('Canary Euro', 999999, { currency: 'EUR', leftOut: 'OTHER_CURRENCY' }),
        ],
        cash: [cash(0), cash(888888, { currency: 'EUR', leftOut: 'OTHER_CURRENCY' })],
      }),
    )
    renderPanel()
    expect(await chart()).toHaveAttribute('data-names', 'Canary Alpha')
    expect(names(rows(await legend()))).toEqual(['Canary Alpha'])
  })

  it('lists what was left out, with why', async () => {
    serve(
      portfolio({
        securities: [
          sec('Canary Alpha', 750000),
          sec('Canary Unpriced', null, { leftOut: 'NO_PRICE' }),
          sec('Canary Euro', 111, { currency: 'EUR', leftOut: 'OTHER_CURRENCY' }),
          sec('Canary Short', -222, { leftOut: 'NEGATIVE' }),
          sec('Canary Huge', null, { leftOut: 'VALUE_UNKNOWN' }),
        ],
        cash: [
          cash(-5, { leftOut: 'NEGATIVE' }),
          cash(333, { currency: 'EUR', leftOut: 'OTHER_CURRENCY' }),
        ],
      }),
    )
    renderPanel()
    const items = within(await leftOut()).getAllByRole('listitem')
    expect(items.map((li) => li.textContent).sort()).toEqual(
      [
        'Canary Unpriced: no price',
        'Canary Euro: another currency',
        'Canary Short: short or negative',
        'Canary Huge: value too large',
        'Cash: short or negative',
        'Cash in EUR: another currency',
      ].sort(),
    )
  })

  it.each([
    [1, 5, '1 account kept by valuation is not included, worth $0.05.'],
    [2, 123456, '2 accounts kept by valuation are not included, worth $1,234.56.'],
    [3, -100, '3 accounts kept by valuation are not included, worth -$1.00.'],
    [1, null, '1 account kept by valuation is not included. Its value is not known in USD.'],
    [
      2,
      null,
      '2 accounts kept by valuation are not included. Their combined value is not known in USD.',
    ],
  ])('says %i valuation accounts worth %s are not included', async (accounts, valueCents, text) => {
    serve(portfolio({ valueOnly: { accounts, valueCents } }))
    renderPanel()
    expect(await screen.findByText(text)).toBeInTheDocument()
  })

  it('says nothing about valuation accounts or left-out holdings when there are none', async () => {
    renderPanel()
    await legend()
    expect(screen.queryByText(/kept by valuation/)).not.toBeInTheDocument()
    expect(screen.queryByRole('list', { name: 'Left out' })).not.toBeInTheDocument()
  })

  it('has nothing to allocate, and no chart, when there are no slices', async () => {
    serve(portfolio({ totalCents: 0, securities: [], cash: [cash(0)] }))
    renderPanel()
    expect(await screen.findByText('Nothing to allocate.')).toBeInTheDocument()
    expect(screen.queryByTestId('chart')).not.toBeInTheDocument()
    expect(screen.queryByText('No open investment accounts.')).not.toBeInTheDocument()
  })

  it('still reports valuation accounts when they are the only ones', async () => {
    serve(
      portfolio({
        accounts: 0,
        totalCents: 0,
        securities: [],
        cash: [],
        valueOnly: { accounts: 1, valueCents: 4242 },
      }),
    )
    renderPanel()
    expect(await screen.findByText('Nothing to allocate.')).toBeInTheDocument()
    expect(
      screen.getByText('1 account kept by valuation is not included, worth $42.42.'),
    ).toBeInTheDocument()
    expect(screen.queryByText('No open investment accounts.')).not.toBeInTheDocument()
  })

  it('says only that there are no investment accounts, with the link', async () => {
    serve(portfolio({ accounts: 0, totalCents: 0, securities: [], cash: [] }))
    renderPanel()
    expect(await screen.findByText('No open investment accounts.')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Investments' })).toHaveAttribute(
      'href',
      '/investments',
    )
    expect(screen.queryByText('Nothing to allocate.')).not.toBeInTheDocument()
    expect(screen.queryByText(/^As at/)).not.toBeInTheDocument()
    expect(screen.queryByText(/^Total value/)).not.toBeInTheDocument()
    expect(screen.queryByTestId('chart')).not.toBeInTheDocument()
  })

  it('links to the Investments page', async () => {
    renderPanel()
    await legend()
    expect(screen.getByRole('link', { name: 'Investments' })).toHaveAttribute(
      'href',
      '/investments',
    )
  })

  it('shows a loader while loading', () => {
    get.mockImplementation(() => new Promise(() => {}))
    renderPanel()
    expect(screen.getByLabelText('Loading investments')).toBeInTheDocument()
  })

  it('says when the investments could not be loaded', async () => {
    get.mockResolvedValue({ data: undefined, error: {} })
    renderPanel()
    expect(await screen.findByText('The investments could not be loaded.')).toBeInTheDocument()
  })

  it('shows an empty state, not an error, when the book has no base currency', async () => {
    get.mockResolvedValue({ data: undefined, error: { code: 'NO_BASE_CURRENCY' } })
    renderPanel()
    expect(
      await screen.findByText('Nothing to show yet: this book has no base currency.'),
    ).toBeInTheDocument()
    expect(screen.queryByText('The investments could not be loaded.')).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Investments' })).toBeInTheDocument()
  })

  it('takes its text from the catalogue', async () => {
    renderPanel('pseudo')
    expect(await screen.findByRole('list', { name: pseudo('Allocation') })).toHaveTextContent(
      pseudo('Cash'),
    )
    expect(screen.getByRole('link', { name: pseudo('Investments') })).toBeInTheDocument()
  })
})
