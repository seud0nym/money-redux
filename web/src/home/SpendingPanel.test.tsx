import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import type { components } from '../api/schema'
import { createI18n } from '../i18n'
import { pseudo } from '../i18n/pseudo'
import { dateFormatter } from '../lib/date'
import { FormatSettingsProvider } from '../settings/FormatSettings'
import { seedCurrencies } from '../test/currencies'
import { SpendingPanel } from './SpendingPanel'

// Synthetic data only.
type Spending = components['schemas']['Spending']

const cat = (name: string, spentCents: number) => ({ uid: `u-${name}`, name, spentCents })
const uncategorised = (spentCents: number) => ({ uid: null, name: null, spentCents })

const spending = (
  categories: NonNullable<Spending['categories']>,
  over: Partial<Spending> = {},
): Spending => ({
  currency: 'USD',
  fromOn: '2030-12-03',
  toOn: '2031-01-01',
  categories,
  omittedAccounts: 0,
  ...over,
})

/** `Canary C01` is the largest (n * 100 cents) down to `Canary C<n>` (100 cents). */
const ranked = (n: number) =>
  Array.from({ length: n }, (_, i) =>
    cat(`Canary C${String(i + 1).padStart(2, '0')}`, (n - i) * 100),
  )

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))

const serve = (body: Spending) =>
  get.mockImplementation(async (path: string) =>
    path === '/api/spending' ? { data: body, error: undefined } : { data: undefined, error: {} },
  )

function renderPanel(lng = 'en-US') {
  const client = createQueryClient()
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n(lng)}>
        <QueryClientProvider client={client}>
          <SpendingPanel />
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const bars = () => screen.findByRole('list', { name: 'Spending by category' })
/** The list's own rows, not those of a list nested in one of them. */
const rows = (list: HTMLElement) =>
  within(list)
    .getAllByRole('listitem')
    .filter((li) => li.parentElement === list)
const names = (items: HTMLElement[]) =>
  items.map((li) => /Canary \w+|Uncategorised|Other \(\d+ categor\w+\)/.exec(li.textContent)?.[0])
const bar = (row: HTMLElement) => within(row).getAllByTestId('bar')[0]
const width = (row: HTMLElement) => {
  expect(bar(row).style.width).toMatch(/%$/)
  return parseFloat(bar(row).style.width)
}
const notShown = (text: string) => {
  const found = screen.queryByText(text)
  if (found) expect(found).not.toBeVisible()
}

beforeEach(() => {
  get.mockReset()
  serve(spending([cat('Canary Fuel', 2500), cat('Canary Food', 7500)]))
})

describe('spending by category panel', () => {
  it('asks for the default period, with no from or to', async () => {
    renderPanel()
    await bars()
    expect(get.mock.calls.length).toBeGreaterThan(0)
    for (const [path, options] of get.mock.calls) {
      expect(path).toBe('/api/spending')
      const query = (options as { params?: { query?: object } } | undefined)?.params?.query
      expect(query ?? {}).toEqual({})
    }
  })

  it.each([
    ['2030-12-03', '2031-01-01'],
    ['2032-01-31', '2032-02-29'],
  ])('shows the period %s to %s and the total spent', async (fromOn, toOn) => {
    serve(spending([cat('Canary Food', 7), cat('Canary Fuel', 123450)], { fromOn, toOn }))
    const { container } = renderPanel()
    await bars()
    const date = dateFormatter('en-US')
    expect(container).toHaveTextContent(`${date(fromOn)} to ${date(toOn)}`)
    expect(container).toHaveTextContent('Total spent: $1,234.57')
  })

  it('shows one row per category, largest first, with name, amount and share', async () => {
    serve(spending([cat('Canary Low', 100), cat('Canary High', 100), cat('Canary Top', 100)]))
    const view = renderPanel()
    for (const row of rows(await bars())) {
      expect(row).toHaveTextContent('$1.00')
      expect(row).toHaveTextContent('33.3%')
    }
    view.unmount()

    serve(spending([cat('Canary Fuel', 2500), cat('Canary Food', 7500)]))
    renderPanel()
    const [food, fuel] = rows(await bars())
    expect(food).toHaveTextContent('Canary Food')
    expect(food).toHaveTextContent('$75.00')
    expect(food).toHaveTextContent('75%')
    expect(fuel).toHaveTextContent('Canary Fuel')
    expect(fuel).toHaveTextContent('$25.00')
    expect(fuel).toHaveTextContent('25%')
  })

  it('scales the bars to the largest row, hidden from a screen reader', async () => {
    renderPanel()
    const [food, fuel] = rows(await bars())
    expect(width(food)).toBeCloseTo(100, 1)
    expect(width(fuel)).toBeCloseTo(33.33, 1)
    for (const b of screen.getAllByTestId('bar')) {
      expect(b).toHaveAttribute('aria-hidden', 'true')
      expect(b).toHaveTextContent('')
    }
  })

  it('draws a category whose spending was not read exactly as the largest, with no shares', async () => {
    serve(spending([cat('Canary Fuel', 2500), cat('Canary Food', Infinity)]))
    renderPanel()
    const [food, fuel] = rows(await bars())
    expect(food).toHaveTextContent('Canary Food>$90,071,992,547,409.91\u2014')
    expect(fuel).toHaveTextContent('Canary Fuel$25.00\u2014')
    expect([width(food), width(fuel)]).toEqual([100, 0])
  })

  it('shows eight categories without an Other row', async () => {
    serve(spending(ranked(8).reverse()))
    renderPanel()
    expect(names(rows(await bars()))).toEqual(ranked(8).map((c) => c.name))
    expect(screen.queryByText(/^Other/)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /other categories/ })).not.toBeInTheDocument()
  })

  it('groups a ninth category as Other, in the singular', async () => {
    serve(spending(ranked(9)))
    renderPanel()
    const shown = rows(await bars())
    expect(names(shown)).toEqual([
      ...ranked(9)
        .slice(0, 8)
        .map((c) => c.name),
      'Other (1 category)',
    ])
    expect(shown[8]).toHaveTextContent('$1.00')
  })

  it('totals the rest in Other, and lists them when expanded', async () => {
    serve(spending(ranked(11).reverse()))
    renderPanel()
    const list = await bars()
    const other = rows(list)[8]
    // 3 + 2 + 1 dollars of 66.
    expect(rows(list)).toHaveLength(9)
    expect(other).toHaveTextContent('Other (3 categories)')
    expect(other).toHaveTextContent('$6.00')
    expect(other).toHaveTextContent('9.1%')
    notShown('Canary C09')

    const show = screen.getByRole('button', { name: 'Show the other categories' })
    expect(show).toHaveAttribute('aria-expanded', 'false')
    await userEvent.click(show)
    const hide = screen.getByRole('button', { name: 'Hide the other categories' })
    expect(hide).toHaveAttribute('aria-expanded', 'true')
    const nested = await within(other).findByRole('list')
    const inside = within(nested).getAllByRole('listitem')
    expect(names(inside)).toEqual(['Canary C09', 'Canary C10', 'Canary C11'])
    expect(inside[0]).toHaveTextContent('$3.00')
    expect(inside[0]).toHaveTextContent('4.5%')

    await userEvent.click(hide)
    expect(screen.getByRole('button', { name: 'Show the other categories' })).toHaveAttribute(
      'aria-expanded',
      'false',
    )
    await waitFor(() => notShown('Canary C09'))
  })

  it('scales to Other when it is the largest row, still placing it last', async () => {
    serve(spending(Array.from({ length: 20 }, (_, i) => cat(`Canary C${i}`, 100))))
    renderPanel()
    const shown = rows(await bars())
    expect(shown[8]).toHaveTextContent('Other (12 categories)')
    expect(width(shown[8])).toBeCloseTo(100, 1)
    expect(width(shown[0])).toBeCloseTo(8.33, 1)
  })

  it.each([
    ['largest', 100000, 0],
    ['smallest', 1, 8],
  ])(
    'gives the %s Uncategorised its own row, outside the eight and Other',
    async (_, cents, at) => {
      serve(spending([...ranked(9), uncategorised(cents)]))
      renderPanel()
      const shown = names(rows(await bars()))
      expect(shown).toHaveLength(10)
      expect(shown[at]).toBe('Uncategorised')
      expect(shown[9]).toBe('Other (1 category)')
    },
  )

  it('lists net refunds without a bar, outside the total and the shares', async () => {
    serve(
      spending([
        cat('Canary Refund', -1234),
        cat('Canary Food', 7500),
        cat('Canary Nil', 0),
        cat('Canary Penny', -1),
        cat('Canary Fuel', 2500),
      ]),
    )
    const { container } = renderPanel()
    const list = await bars()
    expect(names(rows(list))).toEqual(['Canary Food', 'Canary Fuel'])
    expect(rows(list)[0]).toHaveTextContent('75%')
    expect(container).toHaveTextContent('Total spent: $100.00')
    expect(screen.getByRole('heading', { name: 'Net refunds' })).toBeInTheDocument()
    const refunds = screen.getByRole('list', { name: 'Net refunds' })
    const items = within(refunds).getAllByRole('listitem')
    expect(items).toHaveLength(2)
    const big = items.find((li) => li.textContent.includes('Canary Refund'))
    expect(big).toHaveTextContent('$12.34')
    expect(refunds).toHaveTextContent('$0.01')
    expect(refunds).not.toHaveTextContent('-')
    expect(refunds).not.toHaveTextContent('Canary Nil')
    expect(within(refunds).queryByTestId('bar')).not.toBeInTheDocument()
  })

  it('has no Net refunds list when there are none', async () => {
    renderPanel()
    await bars()
    expect(screen.queryByText('Net refunds')).not.toBeInTheDocument()
  })

  it('formats a currency with no minor units', async () => {
    serve(spending([cat('Canary Yen', 7777), cat('Canary Back', -555)], { currency: 'JPY' }))
    const { container } = renderPanel()
    expect(rows(await bars())[0]).toHaveTextContent('¥7,777')
    expect(container).toHaveTextContent('Total spent: ¥7,777')
    expect(screen.getByRole('list', { name: 'Net refunds' })).toHaveTextContent('¥555')
  })

  it.each([
    ['nothing', [], '$0.00'],
    ['only zero', [cat('Canary Nil', 0)], '$0.00'],
    ['only refunds', [cat('Canary Refund', -1234)], '$0.00'],
  ])('says there was no spending when there is %s', async (_, categories, total) => {
    serve(spending(categories))
    const { container } = renderPanel()
    expect(await screen.findByText('No spending in this period.')).toBeInTheDocument()
    expect(container).toHaveTextContent(`Total spent: ${total}`)
    expect(container).toHaveTextContent(dateFormatter('en-US')('2030-12-03'))
    expect(screen.queryByTestId('bar')).not.toBeInTheDocument()
    if (categories.some((c) => c.spentCents < 0)) {
      expect(screen.getByRole('list', { name: 'Net refunds' })).toHaveTextContent('$12.34')
    }
  })

  it.each([
    [1, '1 account in another currency is left out.'],
    [3, '3 accounts in another currency are left out.'],
  ])('says when %i accounts were left out', async (omittedAccounts, message) => {
    serve(spending([cat('Canary Food', 100)], { omittedAccounts }))
    renderPanel()
    expect(await screen.findByText(message)).toBeInTheDocument()
  })

  it('says nothing about left-out accounts when there are none', async () => {
    renderPanel()
    await bars()
    expect(screen.queryByText(/another currency/)).not.toBeInTheDocument()
    expect(screen.queryByText('No spending in this period.')).not.toBeInTheDocument()
  })

  it('writes the counts in the stored formatting locale', async () => {
    const body = spending(ranked(9), { omittedAccounts: 3 })
    get.mockImplementation(async (path: string) => ({
      data: path === '/api/settings' ? { locale: 'ar-EG' } : body,
      error: undefined,
    }))
    const client = createQueryClient()
    seedCurrencies(client)
    render(
      <MantineProvider>
        <I18nextProvider i18n={createI18n('en-US')}>
          <QueryClientProvider client={client}>
            <FormatSettingsProvider>
              <SpendingPanel />
            </FormatSettingsProvider>
          </QueryClientProvider>
        </I18nextProvider>
      </MantineProvider>,
    )
    expect(await screen.findByText('Other (\u0661 category)')).toBeInTheDocument()
    expect(
      screen.getByText('\u0663 accounts in another currency are left out.'),
    ).toBeInTheDocument()
  })

  it('shows a loader while loading', () => {
    get.mockImplementation(() => new Promise(() => {}))
    renderPanel()
    expect(screen.getByLabelText('Loading spending')).toBeInTheDocument()
  })

  it('says when the spending could not be loaded', async () => {
    get.mockResolvedValue({ data: undefined, error: {} })
    renderPanel()
    expect(await screen.findByText('The spending could not be loaded.')).toBeInTheDocument()
  })

  it('shows an empty state, not an error, when the book has no base currency', async () => {
    get.mockResolvedValue({ data: undefined, error: { code: 'NO_BASE_CURRENCY' } })
    renderPanel()
    expect(
      await screen.findByText('Nothing to show yet: this book has no base currency.'),
    ).toBeInTheDocument()
    expect(screen.queryByText('The spending could not be loaded.')).not.toBeInTheDocument()
  })

  it('takes its text from the catalogue', async () => {
    serve(spending([uncategorised(100)]))
    renderPanel('pseudo')
    expect(
      await screen.findByRole('list', { name: pseudo('Spending by category') }),
    ).toHaveTextContent(pseudo('Uncategorised'))
  })
})
