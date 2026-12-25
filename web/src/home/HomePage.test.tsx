import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { pseudo } from '../i18n/pseudo'
import { dateFormatter } from '../lib/date'
import { seedCurrencies } from '../test/currencies'
import { HomePage } from './HomePage'

// Synthetic data only.
const KEY = 'money-redux.home.panels'
const FAV = 'Favourite accounts'
const BILLS = 'Bills and deposits'
const SPEND = 'Spending by category'
const FORECAST = 'Cash flow forecast'
const ALLOC = 'Investment allocation'
const PERF = 'Investment performance'
const NOT_KEPT =
  'This browser would not keep or return your panel choices, so they apply to this visit only or not at all.'

const acct = (uid: string, name: string, balanceCents: number, over: object = {}) => ({
  uid,
  name,
  kind: 'bank',
  groupUid: null,
  currency: 'USD',
  balanceCents,
  availableCents: balanceCents,
  clearedBalanceCents: 0,
  closed: false,
  favourite: true,
  valueOnly: false,
  valueCents: null as number | null,
  availableValueCents: null as number | null,
  linkedCashOf: [] as string[],
  ...over,
})

const accounts = {
  groups: [],
  accounts: [
    acct('a-1', 'Canary Cheque', 123456, { availableCents: 999999 }),
    acct('a-2', 'Canary Overdrawn', -5),
    acct('a-3', 'Canary Zero', 0),
    acct('a-4', 'Canary Yen', -7777, { currency: 'JPY' }),
    acct('a-5', 'Canary Plain', 11111, { favourite: false }),
    acct('a-6', 'Canary Shut', 22222, { closed: true }),
  ],
}

const bill = (n: number, payeeName: string, dueOn: string, over: object = {}) => ({
  scheduleUid: `s-${n}`,
  occurrenceOn: dueOn,
  dueOn,
  overdue: false,
  accountUid: 'a-1',
  accountName: 'Canary Cheque',
  currency: 'USD',
  payeeName,
  amountCents: -1000 - n,
  amountMethod: 'fixed',
  frequency: 'monthly',
  intervalCount: 1,
  autoEnter: false,
  linesMatch: true,
  version: 1,
  lines: [],
  ...over,
})

// Deliberately out of order, across a month end and a year end.
const bills = [
  bill(1, 'Canary Sixth', '2031-03-01'),
  bill(2, 'Canary NewYear', '2031-01-01', { amountCents: 250000 }),
  bill(3, 'Canary LateNewer', '2030-11-30', { overdue: true }),
  bill(4, 'Canary MonthEnd', '2031-01-31', { accountUid: null, amountCents: -424242 }),
  bill(5, 'Canary YearEnd', '2030-12-31', { amountCents: -12345 }),
  bill(6, 'Canary LateOlder', '2030-10-31', { overdue: true }),
  bill(7, 'Canary Seventh', '2031-04-01'),
]

const spending = {
  currency: 'USD',
  fromOn: '2030-12-03',
  toOn: '2031-01-01',
  categories: [{ uid: 'c-1', name: 'Canary Category', spentCents: 9999 }],
  omittedAccounts: 0,
}

const forecast = {
  currency: 'USD',
  fromOn: '2030-12-31',
  untilOn: '2031-03-31',
  startBalanceCents: 123456,
  endBalanceCents: 777777,
  omittedTransfers: 0,
  omittedAccounts: 0,
  days: [],
  lowPoints: [],
  accounts: [],
}

const portfolio = {
  currency: 'USD',
  accounts: 0,
  totalCents: 0,
  securities: [],
  cash: [],
  valueOnly: { accounts: 0, valueCents: 0 },
}

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))
// jsdom has no layout: the chart has its own tests.
vi.mock('../bills/ForecastChart', () => ({ ForecastChart: () => <div data-testid="chart" /> }))
vi.mock('../home/AllocationChart', () => ({ AllocationChart: () => <div data-testid="pie" /> }))

function serve({
  accountList = accounts as unknown,
  billList = bills as unknown[],
  failing = [] as string[],
} = {}) {
  get.mockImplementation(async (path: string) => {
    if (failing.includes(path)) return { data: undefined, error: {} }
    if (path === '/api/accounts') return { data: accountList, error: undefined }
    if (path === '/api/bills') return { data: { bills: billList }, error: undefined }
    if (path === '/api/spending') return { data: spending, error: undefined }
    if (path === '/api/forecast') return { data: forecast, error: undefined }
    if (path === '/api/portfolio') return { data: portfolio, error: undefined }
    return { data: undefined, error: {} }
  })
}

const asked = (path: string) => get.mock.calls.filter((c) => c[0] === path)

function renderPage(lng = 'en-US') {
  const client = createQueryClient()
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n(lng)}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <HomePage />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const panel = (name: string) => screen.getByRole('region', { name })
const stored = () => JSON.parse(localStorage.getItem(KEY) ?? 'null')
const favLoaded = () => screen.findByRole('link', { name: 'Canary Cheque' })
const billsLoaded = () => screen.findByRole('link', { name: 'Canary YearEnd' })

beforeEach(() => {
  localStorage.clear()
  get.mockReset()
  serve()
})
afterEach(() => vi.restoreAllMocks())

describe('home page', () => {
  it('shows its heading and the panels in the narrow-window order', async () => {
    renderPage()
    expect(screen.getByRole('heading', { level: 1, name: 'Home' })).toBeInTheDocument()
    await favLoaded()
    const names = screen.getAllByRole('region').map((r) => r.getAttribute('aria-label'))
    expect(names).toEqual([FAV, BILLS, FORECAST, SPEND, ALLOC, PERF])
    expect(screen.queryByText(NOT_KEPT)).not.toBeInTheDocument()
  })

  it('takes its text from the catalogue', async () => {
    renderPage('pseudo')
    expect(screen.getByRole('heading', { level: 1, name: pseudo('Home') })).toBeInTheDocument()
    await favLoaded()
    for (const text of [FAV, BILLS, FORECAST, SPEND, ALLOC, PERF]) {
      expect(screen.getByRole('region', { name: pseudo(text) })).toBeInTheDocument()
      expect(screen.queryByRole('region', { name: text })).not.toBeInTheDocument()
    }
    expect(screen.queryByText('See more')).not.toBeInTheDocument()
    expect(screen.queryByText('All accounts')).not.toBeInTheDocument()
  })
})

describe('favourite accounts panel', () => {
  it('lists open favourites only, each with its balance and a register link', async () => {
    renderPage()
    await favLoaded()
    const fav = within(panel(FAV))
    for (const [name, uid] of [
      ['Canary Cheque', 'a-1'],
      ['Canary Overdrawn', 'a-2'],
      ['Canary Zero', 'a-3'],
      ['Canary Yen', 'a-4'],
    ]) {
      expect(fav.getByRole('link', { name })).toHaveAttribute('href', `/accounts/${uid}`)
    }
    expect(fav.queryByText('Canary Plain')).not.toBeInTheDocument()
    expect(fav.queryByText('Canary Shut')).not.toBeInTheDocument()
    expect(fav.getByText('$1,234.56')).toBeInTheDocument()
    expect(fav.queryByText('$9,999.99')).not.toBeInTheDocument()
  })

  it("shows a favourite investment account's value, and a dash when it is unknown", async () => {
    const investment = (uid: string, name: string, valueCents: number | null) =>
      acct(uid, name, 31313, {
        kind: 'investment',
        valueCents,
        availableValueCents: valueCents === null ? null : 4444444,
      })
    serve({
      accountList: {
        groups: [],
        accounts: [
          investment('a-7', 'Canary Shares', 9876543),
          investment('a-8', 'Canary Unknown', null),
        ],
      },
    })
    renderPage()
    const row = (name: string) => screen.getByRole('link', { name }).closest('tr')!
    await screen.findByRole('link', { name: 'Canary Shares' })
    expect(row('Canary Shares').cells[1].textContent).toBe('$98,765.43')
    expect(row('Canary Unknown').cells[1].textContent).toBe('\u2014')
    expect(within(panel(FAV)).queryByText('$313.13')).not.toBeInTheDocument()
    expect(within(panel(FAV)).queryByText('$44,444.44')).not.toBeInTheDocument()
  })

  it('still lists a favourite account that is linked cash', async () => {
    serve({
      accountList: {
        groups: [],
        accounts: [
          acct('a-7', 'Canary Shares', 0, {
            kind: 'investment',
            valueCents: 500000,
            favourite: false,
          }),
          acct('a-8', 'Canary Linked Cash', 777700, { linkedCashOf: ['a-7'] }),
        ],
      },
    })
    renderPage()
    expect(await screen.findByRole('link', { name: 'Canary Linked Cash' })).toHaveAttribute(
      'href',
      '/accounts/a-8',
    )
    expect(within(panel(FAV)).getByText('$7,777.00')).toBeInTheDocument()
  })

  it('marks negative balances, and only those, with a minus sign and an attribute', async () => {
    renderPage()
    await favLoaded()
    const fav = within(panel(FAV))
    expect(fav.getByText('-$0.05')).toHaveAttribute('data-negative', 'true')
    expect(fav.getByText('-¥7,777')).toHaveAttribute('data-negative', 'true')
    expect(fav.getByText('$0.00')).not.toHaveAttribute('data-negative', 'true')
    expect(fav.getByText('$1,234.56')).not.toHaveAttribute('data-negative', 'true')
  })

  it('links to all accounts, adding favourites and a new account', async () => {
    renderPage()
    await favLoaded()
    const fav = within(panel(FAV))
    for (const [name, href] of [
      ['All accounts', '/accounts'],
      ['Add favourites', '/accounts'],
      ['New account', '/accounts/new'],
    ]) {
      expect(fav.getByRole('link', { name })).toHaveAttribute('href', href)
    }
  })

  it('says how to add one when there is no favourite', async () => {
    serve({
      accountList: {
        groups: [],
        accounts: [
          acct('a-5', 'Canary Plain', 11111, { favourite: false }),
          acct('a-6', 'Canary Shut', 22222, { closed: true }),
        ],
      },
    })
    renderPage()
    expect(
      await screen.findByText(
        'No favourite accounts. Mark one with the star on the Accounts page.',
      ),
    ).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Add favourites' })).toBeInTheDocument()
  })
})

describe('bills and deposits panel', () => {
  it('shows the next five, overdue first and then by due date', async () => {
    renderPage()
    await billsLoaded()
    const names = within(panel(BILLS))
      .getAllByRole('link', { name: /^Canary / })
      .map((l) => l.textContent)
    expect(names).toEqual([
      'Canary LateOlder',
      'Canary LateNewer',
      'Canary YearEnd',
      'Canary NewYear',
      'Canary MonthEnd',
    ])
  })

  it('asks for the next occurrences, with no until date', async () => {
    renderPage()
    await billsLoaded()
    expect(asked('/api/bills').length).toBeGreaterThan(0)
    for (const [, options] of asked('/api/bills')) {
      expect(
        (options as { params?: { query?: { until?: string } } } | undefined)?.params?.query?.until,
      ).toBeUndefined()
    }
  })

  it('shows date, payee and amount, marks overdue ones and links to the Bills page', async () => {
    renderPage()
    await billsLoaded()
    const list = within(panel(BILLS))
    expect(list.getByText(dateFormatter('en-US')('2030-12-31'))).toBeInTheDocument()
    expect(list.getByText('-$123.45')).toHaveAttribute('data-negative', 'true')
    expect(list.getByText('$2,500.00')).not.toHaveAttribute('data-negative', 'true')
    expect(list.getAllByText('Overdue')).toHaveLength(2)
    expect(list.getByRole('link', { name: 'Canary YearEnd' })).toHaveAttribute('href', '/bills')
    expect(list.getByRole('link', { name: 'See more' })).toHaveAttribute('href', '/bills')
  })

  it('shows no amount for a bill with no account', async () => {
    renderPage()
    await billsLoaded()
    const list = within(panel(BILLS))
    expect(list.getByRole('link', { name: 'Canary MonthEnd' })).toBeInTheDocument()
    expect(panel(BILLS)).not.toHaveTextContent('4,242.42')
  })

  it('says when there are no scheduled bills', async () => {
    serve({ billList: [] })
    renderPage()
    expect(await screen.findByText('No scheduled bills.')).toBeInTheDocument()
  })
})

describe('panels load and fail on their own', () => {
  it('shows the bills when the accounts fail', async () => {
    serve({ failing: ['/api/accounts'] })
    renderPage()
    await billsLoaded()
    expect(
      await within(panel(FAV)).findByText('The accounts could not be loaded.'),
    ).toBeInTheDocument()
    expect(screen.queryByText('The bills could not be loaded.')).not.toBeInTheDocument()
  })

  it('shows the accounts when the bills fail', async () => {
    serve({ failing: ['/api/bills'] })
    renderPage()
    await favLoaded()
    expect(
      await within(panel(BILLS)).findByText('The bills could not be loaded.'),
    ).toBeInTheDocument()
    expect(screen.queryByText('The accounts could not be loaded.')).not.toBeInTheDocument()
  })

  it('shows one panel while the other is still loading', async () => {
    get.mockImplementation((path: string) =>
      path === '/api/accounts'
        ? new Promise(() => {})
        : Promise.resolve({ data: { bills }, error: undefined }),
    )
    renderPage()
    expect(await billsLoaded()).toBeInTheDocument()
  })
})

describe('collapsing and hiding panels', () => {
  it('collapses and expands a panel, remembering it', async () => {
    renderPage()
    await favLoaded()
    const collapse = screen.getByRole('button', { name: `Collapse ${FAV}` })
    expect(collapse).toHaveAttribute('aria-expanded', 'true')
    await userEvent.click(collapse)
    const expand = screen.getByRole('button', { name: `Expand ${FAV}` })
    expect(expand).toHaveAttribute('aria-expanded', 'false')
    await waitFor(() =>
      expect(screen.queryByRole('link', { name: 'Canary Cheque' })).not.toBeInTheDocument(),
    )
    expect(stored()).toEqual({ collapsed: ['favourites'], hidden: [] })
    await userEvent.click(expand)
    expect(await favLoaded()).toBeInTheDocument()
    expect(stored()).toEqual({ collapsed: [], hidden: [] })
  })

  it('does not request a collapsed panel until it is expanded', async () => {
    // The forecast panel reads the accounts too, so it is collapsed as well.
    localStorage.setItem(KEY, JSON.stringify({ collapsed: ['favourites', 'forecast'], hidden: [] }))
    renderPage()
    await billsLoaded()
    expect(panel(FAV)).toBeInTheDocument()
    expect(asked('/api/accounts')).toHaveLength(0)
    await userEvent.click(screen.getByRole('button', { name: `Expand ${FAV}` }))
    expect(await favLoaded()).toBeInTheDocument()
    expect(asked('/api/accounts')).not.toHaveLength(0)
  })

  it('does not request a hidden panel', async () => {
    localStorage.setItem(KEY, JSON.stringify({ collapsed: [], hidden: ['bills'] }))
    renderPage()
    await favLoaded()
    expect(screen.queryByRole('region', { name: BILLS })).not.toBeInTheDocument()
    expect(asked('/api/bills')).toHaveLength(0)
  })

  it.each(['collapsed', 'hidden'])('requests no forecast for a %s forecast panel', async (how) => {
    localStorage.setItem(KEY, JSON.stringify({ collapsed: [], hidden: [], [how]: ['forecast'] }))
    renderPage()
    await favLoaded()
    await billsLoaded()
    expect(asked('/api/forecast')).toHaveLength(0)
  })

  it.each([
    [FAV, 'favourites'],
    [BILLS, 'bills'],
    [FORECAST, 'forecast'],
    [SPEND, 'spending'],
  ])('hides %s from its menu, and Customise brings it back', async (title, id) => {
    renderPage()
    await favLoaded()
    await userEvent.click(screen.getByRole('button', { name: `Options for ${title}` }))
    await userEvent.click(await screen.findByRole('menuitem', { name: 'Hide panel' }))
    expect(screen.queryByRole('region', { name: title })).not.toBeInTheDocument()
    expect(stored()).toEqual({ collapsed: [], hidden: [id] })
    await userEvent.click(screen.getByRole('button', { name: 'Customise' }))
    const toggle = await screen.findByRole('switch', { name: title })
    expect(toggle).not.toBeChecked()
    await userEvent.click(toggle)
    expect(panel(title)).toBeInTheDocument()
    expect(stored()).toEqual({ collapsed: [], hidden: [] })
  })

  it('lists every panel in Customise, and hides one from there', async () => {
    renderPage()
    await favLoaded()
    await userEvent.click(screen.getByRole('button', { name: 'Customise' }))
    expect(await screen.findByRole('switch', { name: FAV })).toBeChecked()
    expect(screen.getByRole('switch', { name: BILLS })).toBeChecked()
    expect(screen.getByRole('switch', { name: FORECAST })).toBeChecked()
    expect(screen.getByRole('switch', { name: SPEND })).toBeChecked()
    await userEvent.click(screen.getByRole('switch', { name: BILLS }))
    expect(screen.queryByRole('region', { name: BILLS })).not.toBeInTheDocument()
    expect(stored()).toEqual({ collapsed: [], hidden: ['bills'] })
  })

  it('shows a panel the stored choice does not mention', async () => {
    localStorage.setItem(
      KEY,
      JSON.stringify({ collapsed: ['canary-gone'], hidden: ['favourites'] }),
    )
    renderPage()
    expect(await billsLoaded()).toBeInTheDocument()
    expect(screen.getByRole('button', { name: `Collapse ${BILLS}` })).toBeInTheDocument()
    expect(screen.queryByText(NOT_KEPT)).not.toBeInTheDocument()
  })

  it('says so when the stored choice cannot be read, showing everything', async () => {
    localStorage.setItem(KEY, 'CANARY not json')
    renderPage()
    expect(screen.getByText(NOT_KEPT)).toBeInTheDocument()
    expect(await favLoaded()).toBeInTheDocument()
    expect(await billsLoaded()).toBeInTheDocument()
  })

  it('says so when a choice cannot be saved, and still applies it', async () => {
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('CANARY full')
    })
    renderPage()
    await favLoaded()
    expect(screen.queryByText(NOT_KEPT)).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: `Collapse ${FAV}` }))
    expect(screen.getByText(NOT_KEPT)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: `Expand ${FAV}` })).toBeInTheDocument()
  })
})
