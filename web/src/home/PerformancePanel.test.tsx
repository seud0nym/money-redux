import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import type { components } from '../api/schema'
import { createI18n } from '../i18n'
import { pseudo } from '../i18n/pseudo'
import { seedCurrencies } from '../test/currencies'
import { AllocationPanel } from './AllocationPanel'
import { PerformancePanel } from './PerformancePanel'

// Synthetic data only.
type Portfolio = components['schemas']['Portfolio']
type Security = components['schemas']['PortfolioSecurity']

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))
vi.mock('./AllocationChart', () => ({ AllocationChart: () => <div data-testid="chart" /> }))

const sec = (name: string, gainE6: number | null, over: Partial<Security> = {}): Security => ({
  securityUid: `u-${name}`,
  securityName: name,
  symbol: null,
  currency: 'USD',
  quantityE8: '100000000',
  marketValueCents: 100,
  costBasisCents: 100,
  averageCostE10: '12345000000',
  gainE6,
  shareE6: 100000,
  leftOut: null,
  ...over,
})

const portfolio = (securities: Security[], over: Partial<Portfolio> = {}): Portfolio => ({
  currency: 'USD',
  accounts: 1,
  totalCents: 100,
  securities,
  cash: [],
  valueOnly: { accounts: 0, valueCents: 0 },
  ...over,
})

const serve = (body: Portfolio) =>
  get.mockImplementation(async (path: string) =>
    path === '/api/portfolio' ? { data: body, error: undefined } : { data: undefined, error: {} },
  )

function renderPanels({ lng = 'en-US', both = false } = {}) {
  const client = createQueryClient()
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n(lng)}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            {both && <AllocationPanel />}
            <PerformancePanel />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

/** Asserts that `parts` all appear in `element`, in this order. */
function inOrder(element: HTMLElement, parts: string[]) {
  const text = element.textContent.replace(/\s+/g, ' ')
  let from = 0
  for (const part of parts) {
    const at = text.indexOf(part, from)
    expect(at, `"${part}" in order`).toBeGreaterThanOrEqual(0)
    from = at + part.length
  }
}

beforeEach(() => {
  get.mockReset()
  serve(portfolio([sec('Canary Winner', 123000), sec('Canary Loser', -45000)]))
})

describe('investment performance panel', () => {
  it('shows the best and the poorest by gain, not by the order sent', async () => {
    serve(
      portfolio([
        sec('Canary Middle', 1000),
        sec('Canary Loser', -45000, { averageCostE10: '50000000000' }),
        sec('Canary Winner', 123000),
      ]),
    )
    const { container } = renderPanels()
    expect(await screen.findByRole('heading', { name: 'Best' })).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Poorest' })).toBeInTheDocument()
    inOrder(container, [
      'Best',
      'Canary Winner',
      'Up 12.3%',
      'Average cost $1.2345 per unit',
      'Poorest',
      'Canary Loser',
      'Down 4.5%',
      'Average cost $5.00 per unit',
    ])
    expect(container).not.toHaveTextContent('Canary Middle')
  })

  it.each([
    [0, 'No change'],
    [12345000, 'Up 1,234.5%'],
    [-1000000, 'Down 100%'],
  ])('describes a gain of %i as "%s"', async (gain, text) => {
    serve(portfolio([sec('Canary Only', gain)]))
    renderPanels()
    expect(await screen.findByText(text)).toBeInTheDocument()
  })

  it.each([
    ['USD', '123456789012', 'Average cost $12.3457 per unit'],
    ['JPY', '1000000000000', 'Average cost ¥100 per unit'],
    ['JPY', '1234500000000', 'Average cost ¥123.45 per unit'],
    ['EUR', '25000000000', 'Average cost €2.50 per unit'],
    ['IQD', '15000000000', 'Average cost IQD 1.500 per unit'],
    ['IQD', '9007199250000001', 'Average cost IQD 900,719.925 per unit'],
  ])("formats a %s average cost of %s in the security's currency", async (currency, cost, text) => {
    serve(portfolio([sec('Canary Only', 1000, { currency, averageCostE10: cost })]))
    const { container } = renderPanels()
    await screen.findByText('Canary Only')
    expect(container).toHaveTextContent(text)
  })

  it('shows a single ranked security alone, without Best or Poorest', async () => {
    serve(portfolio([sec('Canary Only', -45000), sec('Canary Nocost', null)]))
    renderPanels()
    expect(await screen.findByText('Canary Only')).toBeInTheDocument()
    expect(screen.getAllByText('Canary Only')).toHaveLength(1)
    expect(screen.getByText('Down 4.5%')).toBeInTheDocument()
    expect(screen.queryByText('Best')).not.toBeInTheDocument()
    expect(screen.queryByText('Poorest')).not.toBeInTheDocument()
    expect(screen.queryByText('Canary Nocost')).not.toBeInTheDocument()
  })

  it.each([
    ['there are no securities', []],
    ['none has a gain', [sec('Canary Nocost', null, { costBasisCents: null })]],
  ])('says no security can be ranked when %s', async (_, securities) => {
    serve(portfolio(securities))
    renderPanels()
    expect(await screen.findByText('No security can be ranked.')).toBeInTheDocument()
    expect(screen.queryByText(/^Average cost/)).not.toBeInTheDocument()
  })

  const unknown = (name: string, over: Partial<Security> = {}) =>
    sec(name, null, { costBasisCents: null, averageCostE10: null, ...over })

  it.each([
    [
      '1 held security could not be ranked because its cost is not known.',
      [unknown('Canary One'), unknown('Canary Short', { leftOut: 'NEGATIVE' })],
    ],
    [
      '2 held securities could not be ranked because their cost is not known.',
      [
        unknown('Canary One'),
        unknown('Canary Unpriced', { leftOut: 'NO_PRICE' }),
        unknown('Canary Short', { leftOut: 'NEGATIVE' }),
      ],
    ],
  ])('counts held securities of unknown cost: %s', async (text, securities) => {
    serve(portfolio(securities))
    renderPanels()
    expect(await screen.findByText(text)).toBeInTheDocument()
  })

  it('does not count a short in another currency as of unknown cost', async () => {
    serve(
      portfolio([
        unknown('Canary One'),
        unknown('Canary Short', {
          currency: 'EUR',
          quantityE8: '-100000000',
          leftOut: 'OTHER_CURRENCY',
        }),
      ]),
    )
    renderPanels()
    expect(
      await screen.findByText('1 held security could not be ranked because its cost is not known.'),
    ).toBeInTheDocument()
  })

  it('has no unknown-cost line when every held cost is known, and links to Investments', async () => {
    renderPanels()
    await screen.findByText('Canary Winner')
    expect(screen.queryByText(/cost is not known/)).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Investments' })).toHaveAttribute(
      'href',
      '/investments',
    )
  })

  it('says there are no investment accounts, with the link', async () => {
    serve(portfolio([], { accounts: 0 }))
    renderPanels()
    expect(await screen.findByText('No open investment accounts.')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Investments' })).toHaveAttribute(
      'href',
      '/investments',
    )
    expect(screen.queryByText('No security can be ranked.')).not.toBeInTheDocument()
  })

  it('shows a loader while loading', () => {
    get.mockImplementation(() => new Promise(() => {}))
    renderPanels()
    expect(screen.getByLabelText('Loading investments')).toBeInTheDocument()
  })

  it('says when the investments could not be loaded', async () => {
    get.mockResolvedValue({ data: undefined, error: {} })
    renderPanels()
    expect(await screen.findByText('The investments could not be loaded.')).toBeInTheDocument()
  })

  it('shares one portfolio request with the allocation panel', async () => {
    renderPanels({ both: true })
    await screen.findByRole('list', { name: 'Allocation' })
    await screen.findByRole('heading', { name: 'Best' })
    expect(get.mock.calls.filter(([path]) => path === '/api/portfolio')).toHaveLength(1)
    expect(screen.getAllByRole('link', { name: 'Investments' })).toHaveLength(2)
  })

  it('shows an empty state, not an error, when the book has no base currency', async () => {
    get.mockResolvedValue({ data: undefined, error: { code: 'NO_BASE_CURRENCY' } })
    renderPanels()
    expect(
      await screen.findByText('Nothing to show yet: this book has no base currency.'),
    ).toBeInTheDocument()
    expect(screen.queryByText('The investments could not be loaded.')).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Investments' })).toBeInTheDocument()
  })

  it('takes its text from the catalogue', async () => {
    renderPanels({ lng: 'pseudo' })
    expect(await screen.findByRole('heading', { name: pseudo('Best') })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: pseudo('Investments') })).toBeInTheDocument()
    expect(screen.queryByText('Best')).not.toBeInTheDocument()
  })
})
