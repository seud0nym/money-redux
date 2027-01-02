import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { TEST_CURRENCIES, seedCurrencies } from '../test/currencies'
import { createI18n } from '../i18n'
import { AccountsPage } from './AccountsPage'

// Synthetic data only.
const body = {
  groups: [
    { uid: 'g-1', name: 'Everyday', sortOrder: 1 },
    { uid: 'g-2', name: 'Empty group', sortOrder: 2 },
  ],
  accounts: [
    acct('a-1', 'Canary Cheque', 'bank', 'g-1', 'USD', 123456, 100000, false, {
      availableCents: 111111,
    }),
    acct('a-2', 'Canary Saver', 'bank', 'g-1', 'USD', 5, 5, false),
    acct('a-3', 'Canary Euro', 'bank', 'g-1', 'EUR', -250, -250, false),
    acct('a-4', 'Canary Old', 'bank', 'g-1', 'USD', 0, 0, true),
    acct('a-5', 'Canary Card', 'credit_card', null, 'USD', -9900, -9900, false),
  ],
}

function acct(
  uid: string,
  name: string,
  kind: string,
  groupUid: string | null,
  currency: string,
  balanceCents: number,
  clearedBalanceCents: number,
  closed: boolean,
  over: {
    availableCents?: number
    valueOnly?: boolean
    valueCents?: number | null
    availableValueCents?: number | null
    linkedCashOf?: string[]
  } = {},
) {
  return {
    uid,
    name,
    kind,
    groupUid,
    currency,
    balanceCents,
    availableCents: balanceCents,
    clearedBalanceCents,
    closed,
    favourite: false,
    valueOnly: false,
    valueCents: null as number | null,
    availableValueCents: over.valueCents ?? (null as number | null),
    linkedCashOf: [] as string[],
    ...over,
  }
}

const get = vi.fn()
const put = vi.fn()
vi.mock('../api/client', () => ({
  api: { GET: (...args: unknown[]) => get(...args), PUT: (...args: unknown[]) => put(...args) },
}))

function renderPage({ seeded = true } = {}) {
  const client = createQueryClient()
  if (seeded) seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <AccountsPage />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

beforeEach(() => localStorage.clear())
afterEach(() => vi.restoreAllMocks())

describe('account list', () => {
  beforeEach(() => get.mockResolvedValue({ data: body, error: undefined }))

  it('shows groups with each account, its balances and a total per currency', async () => {
    renderPage()
    const group = await screen.findByRole('rowgroup', { name: 'Everyday' })
    expect(within(group).getByRole('link', { name: 'Canary Cheque' })).toBeInTheDocument()
    expect(within(group).getByText('$1,234.56')).toBeInTheDocument()
    expect(within(group).getByText('$1,111.11')).toBeInTheDocument()
    expect(within(group).queryByText('$1,000.00')).not.toBeInTheDocument()
    expect(screen.getByRole('columnheader', { name: 'Balance' })).toBeInTheDocument()
    expect(screen.getByRole('columnheader', { name: 'Available' })).toBeInTheDocument()
    expect(screen.queryByText('Cleared')).not.toBeInTheDocument()
    const totals = within(group).getAllByTestId('group-total')
    expect(totals).toHaveLength(2)
    expect([...totals[0].children].map((c) => c.textContent).slice(1, 3)).toEqual([
      '$1,234.61',
      '$1,111.16',
    ])
    expect([...totals[1].children].map((c) => c.textContent).slice(1, 3)).toEqual([
      '-€2.50',
      '-€2.50',
    ])
  })

  it.each([
    ['Balance', /today/i],
    ['Available', /future|after today|later/i],
  ])('explains the %s heading in a tooltip on keyboard focus', async (name, explanation) => {
    renderPage()
    await screen.findByRole('rowgroup', { name: 'Everyday' })
    const heading = screen.getByRole('columnheader', { name })
    const target = heading.matches('[tabindex]')
      ? heading
      : heading.querySelector<HTMLElement>('[tabindex], button')
    expect(target).not.toBeNull()
    for (let i = 0; i < 50 && document.activeElement !== target; i++) await userEvent.tab()
    expect(target).toHaveFocus()
    // Waited for: the tooltip of a button passed on the way here may still be closing.
    await waitFor(() =>
      expect(screen.getByRole('tooltip', { hidden: true })).toHaveTextContent(explanation),
    )
  })

  it('shows ungrouped accounts under a heading for their kind and hides empty groups', async () => {
    renderPage()
    expect(await screen.findByRole('rowgroup', { name: 'Credit cards' })).toBeInTheDocument()
    expect(screen.queryByRole('rowgroup', { name: 'Empty group' })).not.toBeInTheDocument()
  })

  it('hides closed accounts until the toggle is on', async () => {
    renderPage()
    await screen.findByRole('link', { name: 'Canary Cheque' })
    expect(screen.queryByRole('link', { name: 'Canary Old' })).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('switch', { name: 'Show closed accounts' }))
    const old = screen.getByRole('link', { name: 'Canary Old' })
    expect(old.style.color).toBe('var(--mantine-color-dimmed)')
    expect(screen.getByRole('link', { name: 'Canary Saver' }).style.color).toBe('')
  })

  it('links each account to its register', async () => {
    renderPage()
    expect(await screen.findByRole('link', { name: 'Canary Cheque' })).toHaveAttribute(
      'href',
      '/accounts/a-1',
    )
  })

  it('links to the new-account and edit screens', async () => {
    renderPage()
    expect(await screen.findByRole('link', { name: 'New account' })).toHaveAttribute(
      'href',
      '/accounts/new',
    )
    expect(screen.getByRole('link', { name: 'Edit Canary Cheque' })).toHaveAttribute(
      'href',
      '/accounts/a-1/edit',
    )
  })

  // Issue 210: no amount is shown before the book's minor units arrive, or when they cannot.
  it('shows no balance until the currencies arrive', async () => {
    let arrive: (v: unknown) => void = () => {}
    get.mockImplementation((path: string) =>
      path === '/api/currencies'
        ? new Promise((resolve) => (arrive = resolve))
        : Promise.resolve({ data: body, error: undefined }),
    )
    renderPage({ seeded: false })
    expect(await screen.findByLabelText('Loading accounts')).toBeInTheDocument()
    expect(screen.queryByText('$1,234.56')).not.toBeInTheDocument()
    arrive({ data: TEST_CURRENCIES, error: undefined })
    expect(await screen.findAllByText('$1,234.56')).not.toHaveLength(0)
  })

  it('reports currencies that fail to load, showing no balance', async () => {
    get.mockImplementation(async (path: string) =>
      path === '/api/currencies'
        ? { data: undefined, error: {} }
        : { data: body, error: undefined },
    )
    renderPage({ seeded: false })
    expect(await screen.findByText('The accounts could not be loaded.')).toBeInTheDocument()
    expect(screen.queryByText('$1,234.56')).not.toBeInTheDocument()
  })

  it('reports a failed load', async () => {
    get.mockResolvedValue({ data: undefined, error: {} })
    renderPage()
    expect(await screen.findByText('The accounts could not be loaded.')).toBeInTheDocument()
  })
})

// Issue 454: an investment account is one line with its whole value; its linked cash is not listed.
describe('investment accounts', () => {
  const DASH = '\u2014'
  const ONE_UNKNOWN = 'Without 1 account whose value is unknown'
  const TWO_UNKNOWN = 'Without 2 accounts whose value is unknown'

  const groups = [
    { uid: 'g-1', name: 'Everyday', sortOrder: 1 },
    { uid: 'g-2', name: 'Investing', sortOrder: 2 },
  ]

  function invest(
    uid: string,
    name: string,
    valueCents: number | null,
    { closed = false, valueOnly = false, currency = 'USD', available = valueCents } = {},
  ) {
    return acct(uid, name, 'investment', 'g-2', currency, 100, 200, closed, {
      valueCents,
      availableValueCents: available,
      valueOnly,
    })
  }

  const cashOf = (investments: string[], closed = false) =>
    acct('c-1', 'Canary Linked Cash', 'bank', 'g-1', 'USD', 777700, 666600, closed, {
      linkedCashOf: investments,
      availableCents: 888800,
    })
  const plain = acct('b-1', 'Canary Plain', 'bank', 'g-1', 'USD', 1100, 1100, false)

  function show(accounts: unknown[]) {
    get.mockReset()
    get.mockResolvedValue({ data: { groups, accounts }, error: undefined })
    renderPage()
  }

  const cellsOf = (name: string) =>
    [...screen.getByRole('link', { name }).closest('tr')!.cells].map((c) => c.textContent)
  const region = (name: string) => screen.getByRole('rowgroup', { name })
  const totalsOf = (name: string) => within(region(name)).getAllByTestId('group-total')
  // The Balance and Available figures of a group's first total row.
  const figuresOf = (name: string) =>
    [...totalsOf(name)[0].children].map((c) => c.textContent).slice(1, 3)
  const loaded = (name: string) => screen.findByRole('link', { name })
  const toggleClosed = () =>
    userEvent.click(screen.getByRole('switch', { name: 'Show closed accounts' }))

  it('shows the value under Balance and the available value under Available', async () => {
    show([invest('i-1', 'Canary Shares', 9876543, { available: 9876000 })])
    await loaded('Canary Shares')
    expect(cellsOf('Canary Shares')[1]).toBe('$98,765.43')
    expect(cellsOf('Canary Shares')[2]).toBe('$98,760.00')
    expect(screen.queryByText('$1.00')).not.toBeInTheDocument()
    expect(screen.queryByText('$2.00')).not.toBeInTheDocument()
  })

  it('shows zero and negative values as amounts, not as unknown', async () => {
    show([invest('i-1', 'Canary Zero', 0), invest('i-2', 'Canary Negative', -501)])
    await loaded('Canary Zero')
    expect(cellsOf('Canary Zero')[1]).toBe('$0.00')
    expect(cellsOf('Canary Negative')[1]).toBe('-$5.01')
  })

  it('shows a dash in both columns when the value is unknown', async () => {
    show([invest('i-1', 'Canary Shares', null)])
    await loaded('Canary Shares')
    expect(cellsOf('Canary Shares')[1]).toBe(DASH)
    expect(cellsOf('Canary Shares')[2]).toBe(DASH)
  })

  it("counts an investment account's values, not its balances, in the group totals", async () => {
    show([
      invest('i-1', 'Canary Shares', 500000, { available: 600000 }),
      acct('b-2', 'Canary Other', 'bank', 'g-2', 'USD', 1001, 1000, false, {
        availableCents: 2002,
      }),
    ])
    await loaded('Canary Shares')
    const [total] = totalsOf('Investing')
    expect(total).toHaveTextContent('$5,010.01')
    expect(figuresOf('Investing')).toEqual(['$5,010.01', '$6,020.02'])
    expect(total).not.toHaveTextContent('whose value is unknown')
  })

  it('totals the known values and says one account is left out', async () => {
    show([
      invest('i-1', 'Canary Shares', 500000, { available: 600000 }),
      invest('i-2', 'Canary Unknown', null),
    ])
    await loaded('Canary Shares')
    const [total] = totalsOf('Investing')
    expect(figuresOf('Investing')).toEqual(['$5,000.00', '$6,000.00'])
    expect(total).toHaveTextContent(ONE_UNKNOWN)
  })

  it('lists an account whose value was not read exactly, and the others as they are', async () => {
    show([invest('i-1', 'Canary Shares', Infinity), invest('i-2', 'Canary Small', 500), plain])
    await loaded('Canary Shares')
    const over = '>$90,071,992,547,409.91'
    expect(cellsOf('Canary Shares')[1]).toBe(over)
    expect(cellsOf('Canary Small')[1]).toBe('$5.00')
    expect(figuresOf('Investing')).toEqual([over, over])
    expect(figuresOf('Everyday')).toEqual(['$11.00', '$11.00'])
  })

  it('shows a total as unknown when another amount may bring it below the limit', async () => {
    show([invest('i-1', 'Canary Shares', Infinity), invest('i-2', 'Canary Short', -500)])
    await loaded('Canary Shares')
    expect(figuresOf('Investing')).toEqual([DASH, DASH])
  })

  it('totals cash that values share as unknown when it was not read exactly', async () => {
    const cash = { ...cashOf(['i-1', 'i-2']), balanceCents: Infinity }
    show([invest('i-1', 'Canary Shares', Infinity), invest('i-2', 'Canary Funds', Infinity), cash])
    await loaded('Canary Shares')
    expect(figuresOf('Investing')[0]).toBe(DASH)
  })

  it('says how many accounts are left out when more than one value is unknown', async () => {
    show([
      invest('i-1', 'Canary Shares', 500000),
      invest('i-2', 'Canary Unknown', null),
      invest('i-3', 'Canary Unknown Too', null),
    ])
    await loaded('Canary Shares')
    expect(totalsOf('Investing')[0]).toHaveTextContent('$5,000.00')
    expect(totalsOf('Investing')[0]).toHaveTextContent(TWO_UNKNOWN)
  })

  it('shows a dash as the total of a currency with no known value, for that currency only', async () => {
    show([
      invest('i-1', 'Canary Shares', 500000),
      invest('i-2', 'Canary Euro Unknown', null, { currency: 'EUR' }),
    ])
    await loaded('Canary Shares')
    const [usd, eur] = totalsOf('Investing')
    expect(usd).toHaveTextContent('$5,000.00')
    expect(usd).not.toHaveTextContent('whose value is unknown')
    expect([...eur.children].map((c) => c.textContent).slice(1, 3)).toEqual([DASH, DASH])
    expect(eur).toHaveTextContent(ONE_UNKNOWN)
    expect(eur).not.toHaveTextContent('€2.00')
    expect(eur).not.toHaveTextContent('€0.00')
    expect(eur).not.toHaveTextContent('€1.00')
  })

  it("does not list or count an open investment account's cash, closed accounts shown or not", async () => {
    show([invest('i-1', 'Canary Shares', 500000), cashOf(['i-1']), plain])
    await loaded('Canary Shares')
    for (const toggle of [false, true]) {
      if (toggle) await toggleClosed()
      expect(screen.queryByRole('link', { name: 'Canary Linked Cash' })).not.toBeInTheDocument()
      const [total] = totalsOf('Everyday')
      expect(total.textContent?.match(/\$11\.00/g)).toHaveLength(2)
    }
  })

  it('does not list a closed cash account of an open investment account', async () => {
    show([invest('i-1', 'Canary Shares', 500000), cashOf(['i-1'], true), plain])
    await loaded('Canary Shares')
    await toggleClosed()
    expect(screen.queryByRole('link', { name: 'Canary Linked Cash' })).not.toBeInTheDocument()
  })

  it('lists and counts an open cash account of a closed investment account', async () => {
    show([invest('i-1', 'Canary Shares', 500000, { closed: true }), cashOf(['i-1']), plain])
    await loaded('Canary Plain')
    for (const toggle of [false, true]) {
      if (toggle) await toggleClosed()
      expect(cellsOf('Canary Linked Cash')[1]).toBe('$7,777.00')
      expect(totalsOf('Everyday')[0]).toHaveTextContent('$7,788.00')
    }
  })

  it('does not list cash when it and its investment account are both closed', async () => {
    show([invest('i-1', 'Canary Shares', 500000, { closed: true }), cashOf(['i-1'], true), plain])
    await loaded('Canary Plain')
    await toggleClosed()
    expect(screen.getByRole('link', { name: 'Canary Shares' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Canary Linked Cash' })).not.toBeInTheDocument()
    expect(totalsOf('Everyday')[0]).not.toHaveTextContent('$7,788.00')
  })

  it('lists and counts the cash of a value-only investment account', async () => {
    show([invest('i-1', 'Canary Shares', 500000, { valueOnly: true }), cashOf(['i-1']), plain])
    await loaded('Canary Shares')
    expect(cellsOf('Canary Linked Cash')[1]).toBe('$7,777.00')
    expect(totalsOf('Everyday')[0]).toHaveTextContent('$7,788.00')
  })

  it('hides cash when any one of its investment accounts counts it', async () => {
    show([
      invest('i-1', 'Canary Value Only', 100, { valueOnly: true }),
      invest('i-2', 'Canary Shut Shares', 200, { closed: true }),
      invest('i-3', 'Canary Shares', 500000),
      cashOf(['i-1', 'i-2', 'i-3']),
      plain,
    ])
    await loaded('Canary Shares')
    expect(screen.queryByRole('link', { name: 'Canary Linked Cash' })).not.toBeInTheDocument()
  })

  it('counts cash that two investment accounts share once in the total', async () => {
    show([
      invest('i-1', 'Canary Shares', 877700, { available: 988800 }),
      invest('i-2', 'Canary Funds', 777800, { available: 888900 }),
      invest('i-3', 'Canary Unpriced', null),
      invest('i-4', 'Canary Value Only', 50, { valueOnly: true }),
      cashOf(['i-1', 'i-2', 'i-3', 'i-4']),
    ])
    await loaded('Canary Shares')
    expect(cellsOf('Canary Shares')[1]).toBe('$8,777.00')
    expect(cellsOf('Canary Funds')[1]).toBe('$7,778.00')
    // 1,000.00 and 1.00 of securities, 7,777.00 of cash, and 0.50.
    expect(totalsOf('Investing')[0]).toHaveTextContent(`Total${ONE_UNKNOWN}$8,778.50`)
    expect(figuresOf('Investing')).toEqual(['$8,778.50', '$9,889.50'])
  })

  it('counts cash listed in the group of its closed investment account once', async () => {
    show([
      invest('i-1', 'Canary Shut Shares', 777800, { closed: true, available: 888900 }),
      { ...cashOf(['i-1']), groupUid: 'g-2' },
    ])
    await loaded('Canary Linked Cash')
    expect(figuresOf('Investing')).toEqual(['$7,777.00', '$8,888.00'])
    await toggleClosed()
    expect(cellsOf('Canary Shut Shares')[1]).toBe('$7,778.00')
    expect(figuresOf('Investing')).toEqual(['$7,778.00', '$8,889.00'])
  })

  it('has no heading for a group whose only account is hidden cash', async () => {
    show([invest('i-1', 'Canary Shares', 500000), cashOf(['i-1'])])
    await loaded('Canary Shares')
    expect(screen.queryByRole('rowgroup', { name: 'Everyday' })).not.toBeInTheDocument()
    // The one group, and no other, under the column headings.
    expect(screen.getAllByRole('rowgroup', { name: /./ })).toHaveLength(1)
  })
})

describe('favourite star', () => {
  // Every field a save must send back unchanged.
  const input = {
    name: 'Canary Cheque',
    kind: 'credit_card',
    groupUid: 'g-1',
    institutionUid: 'i-1',
    openedOn: '2020-02-29',
    closedOn: null,
    relatedAccountUid: null,
    favourite: false,
    includeInForecast: false,
    sortOrder: 0,
    accountNumberLast4: '0000',
    creditLimitCents: 99999999,
    minimumPaymentCents: 0,
    paymentDueDay: -1,
    statementDay: 31,
    paymentRule: 'statement_balance',
    annualRateE6: 123456,
    loyaltyProgramUid: 'l-1',
    notes: 'CANARY NOTE',
  }
  const detail = (favourite: boolean) => ({
    ...input,
    favourite,
    uid: 'a-1',
    currency: 'USD',
    institutionName: 'Canary Bank',
    balanceCents: 123456,
    clearedBalanceCents: 100000,
    reconciledBalanceCents: 0,
    closed: false,
    version: 7,
  })
  let favourite = false

  function serve(start: boolean) {
    favourite = start
    get.mockImplementation(async (path: string) =>
      path === '/api/accounts'
        ? {
            data: {
              ...body,
              accounts: body.accounts.map((a) => (a.uid === 'a-1' ? { ...a, favourite } : a)),
            },
            error: undefined,
          }
        : { data: detail(favourite), error: undefined },
    )
    put.mockImplementation(async (_path: string, options: { body: { favourite: boolean } }) => {
      favourite = options.body.favourite
      return { data: detail(favourite), error: undefined }
    })
  }

  beforeEach(() => {
    get.mockReset()
    put.mockReset()
  })

  it('has a star on each account, pressed for a favourite', async () => {
    serve(true)
    renderPage()
    expect(await screen.findByRole('button', { name: 'Favourite Canary Cheque' })).toHaveAttribute(
      'aria-pressed',
      'true',
    )
    for (const name of ['Canary Saver', 'Canary Euro', 'Canary Card']) {
      expect(screen.getByRole('button', { name: `Favourite ${name}` })).toHaveAttribute(
        'aria-pressed',
        'false',
      )
    }
  })

  it.each([false, true])(
    'saves the account as read with only favourite changed (was %s)',
    async (was) => {
      serve(was)
      renderPage()
      const star = await screen.findByRole('button', { name: 'Favourite Canary Cheque' })
      await userEvent.click(star)
      await waitFor(() => expect(star).toHaveAttribute('aria-pressed', String(!was)))
      expect(get).toHaveBeenCalledWith('/api/accounts/{uid}', {
        params: { path: { uid: 'a-1' } },
      })
      expect(put).toHaveBeenCalledTimes(1)
      const [path, options] = put.mock.calls[0]
      expect(path).toBe('/api/accounts/{uid}')
      expect(options.params).toEqual({ path: { uid: 'a-1' }, query: { version: 7 } })
      expect(options.body).toEqual({ ...input, currencyCode: 'USD', favourite: !was })
    },
  )

  it('says so when the account was changed elsewhere, leaving the star as it was', async () => {
    serve(false)
    put.mockResolvedValue({ data: undefined, error: { code: 'STALE', params: {} } })
    renderPage()
    const star = await screen.findByRole('button', { name: 'Favourite Canary Cheque' })
    await userEvent.click(star)
    expect(
      await screen.findByText(
        'Canary Cheque was changed elsewhere while this was being saved, so the favourite was not changed. Try again.',
      ),
    ).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Favourite Canary Cheque' })).toHaveAttribute(
      'aria-pressed',
      'false',
    )
  })
})

// Issue 561: a group collapses to its name and totals.
describe('collapsing groups', () => {
  const KEY = 'money-redux.accounts.collapsed'
  const NOT_KEPT =
    'This browser would not keep or return what you collapsed, so it applies to this visit only or not at all.'
  const DASH = '\u2014'

  const stored = () => JSON.parse(localStorage.getItem(KEY) ?? 'null') as string[] | null
  const store = (ids: string[]) => localStorage.setItem(KEY, JSON.stringify(ids))

  function serve(data: unknown = body) {
    get.mockReset()
    get.mockResolvedValue({ data, error: undefined })
  }
  beforeEach(() => serve())

  const region = (name: string) => screen.getByRole('rowgroup', { name })
  const button = (name: string) => screen.getByRole('button', { name })
  const found = (name: string) => screen.findByRole('button', { name })
  const rows = (name: string) => [...region(name).querySelectorAll('tr')]
  // Balance and Available: the two cells before the actions column, in each total row.
  const figures = (name: string) =>
    within(region(name))
      .getAllByTestId('group-total')
      .map((r) => [...r.children].slice(-3, -1).map((c) => c.textContent))
  const link = (name: string) => screen.queryByRole('link', { name })
  const toggleClosed = () =>
    userEvent.click(screen.getByRole('switch', { name: 'Show closed accounts' }))
  const tabTo = async (target: HTMLElement) => {
    for (let i = 0; i < 80 && document.activeElement !== target; i++) await userEvent.tab()
    expect(target).toHaveFocus()
  }

  it('has an open collapse button beside each group and kind heading', async () => {
    renderPage()
    expect(await found('Collapse Everyday')).toHaveAttribute('aria-expanded', 'true')
    expect(button('Collapse Credit cards')).toHaveAttribute('aria-expanded', 'true')
    expect(region('Everyday')).toContainElement(button('Collapse Everyday'))
    expect(region('Credit cards')).toContainElement(button('Collapse Credit cards'))
  })

  it('collapses a group to one row per currency with the name and the same totals', async () => {
    renderPage()
    await found('Collapse Everyday')
    const open = figures('Everyday')
    await userEvent.click(button('Collapse Everyday'))
    expect(rows('Everyday')).toHaveLength(2)
    expect(within(region('Everyday')).getAllByTestId('group-total')).toEqual(rows('Everyday'))
    expect(rows('Everyday')[0]).toHaveTextContent('Everyday')
    expect(figures('Everyday')).toEqual(open)
    expect(figures('Everyday')).toEqual([
      ['$1,234.61', '$1,111.16'],
      ['-€2.50', '-€2.50'],
    ])
    expect(link('Canary Cheque')).not.toBeInTheDocument()
    expect(link('Canary Euro')).not.toBeInTheDocument()
    expect(
      screen.queryByRole('button', { name: 'Favourite Canary Cheque' }),
    ).not.toBeInTheDocument()
    expect(link('Canary Card')).toBeInTheDocument()
    expect(button('Expand Everyday')).toHaveAttribute('aria-expanded', 'false')
  })

  it('collapses an ungrouped kind section to its name and total', async () => {
    renderPage()
    await userEvent.click(await found('Collapse Credit cards'))
    expect(rows('Credit cards')).toHaveLength(1)
    expect(rows('Credit cards')[0]).toHaveTextContent('Credit cards')
    expect(figures('Credit cards')).toEqual([['-$99.00', '-$99.00']])
    expect(link('Canary Card')).not.toBeInTheDocument()
    expect(link('Canary Cheque')).toBeInTheDocument()
  })

  it('expands a collapsed group back to its accounts and totals', async () => {
    renderPage()
    await userEvent.click(await found('Collapse Everyday'))
    await userEvent.click(button('Expand Everyday'))
    expect(link('Canary Cheque')).toBeInTheDocument()
    // The heading, three open accounts and two currencies.
    expect(rows('Everyday')).toHaveLength(6)
    expect(button('Collapse Everyday')).toHaveAttribute('aria-expanded', 'true')
  })

  it('keeps the unknown-value note, dash, zero and negative totals when collapsed', async () => {
    const valued = (uid: string, currency: string, valueCents: number | null) =>
      acct(uid, `Canary ${uid}`, 'investment', 'g-1', currency, 100, 100, false, { valueCents })
    serve({
      groups: body.groups,
      accounts: [
        valued('v-1', 'USD', 501),
        valued('v-2', 'USD', -501),
        valued('v-3', 'USD', null),
        valued('v-4', 'USD', null),
        valued('v-5', 'EUR', null),
        valued('v-6', 'GBP', -999999999999),
      ],
    })
    renderPage()
    await userEvent.click(await found('Collapse Everyday'))
    expect(rows('Everyday')).toHaveLength(3)
    expect(figures('Everyday')).toEqual([
      ['$0.00', '$0.00'],
      [DASH, DASH],
      ['-£9,999,999,999.99', '-£9,999,999,999.99'],
    ])
    const [usd, eur, gbp] = rows('Everyday')
    expect(usd).toHaveTextContent('Without 2 accounts whose value is unknown')
    expect(eur).toHaveTextContent('Without 1 account whose value is unknown')
    expect(gbp).not.toHaveTextContent('whose value is unknown')
  })

  it('counts shared cash once in a collapsed total, as in the expanded one', async () => {
    const holder = (uid: string, valueCents: number) =>
      acct(uid, `Canary ${uid}`, 'investment', 'g-1', 'USD', 0, 0, false, { valueCents })
    serve({
      groups: body.groups,
      accounts: [
        holder('i-1', 877700),
        holder('i-2', 777800),
        acct('c-1', 'Canary Linked Cash', 'bank', 'g-1', 'USD', 777700, 0, false, {
          linkedCashOf: ['i-1', 'i-2'],
        }),
      ],
    })
    renderPage()
    await found('Collapse Everyday')
    const open = figures('Everyday')
    await userEvent.click(button('Collapse Everyday'))
    expect(figures('Everyday')).toEqual(open)
    expect(figures('Everyday')).toEqual([['$8,778.00', '$8,778.00']])
  })

  it('still adds closed accounts to a collapsed total when they are shown', async () => {
    serve({
      groups: body.groups,
      accounts: [
        acct('a-1', 'Canary Cheque', 'bank', 'g-1', 'USD', 1001, 0, false),
        acct('a-4', 'Canary Old', 'bank', 'g-1', 'USD', 2002, 0, true),
      ],
    })
    renderPage()
    await userEvent.click(await found('Collapse Everyday'))
    expect(figures('Everyday')).toEqual([['$10.01', '$10.01']])
    await toggleClosed()
    expect(figures('Everyday')).toEqual([['$30.03', '$30.03']])
    expect(rows('Everyday')).toHaveLength(1)
    expect(link('Canary Old')).not.toBeInTheDocument()
    await toggleClosed()
    expect(figures('Everyday')).toEqual([['$10.01', '$10.01']])
  })

  it.each(['{Enter}', ' '])('collapses and expands from the keyboard with %j', async (key) => {
    renderPage()
    await tabTo(await found('Collapse Everyday'))
    await userEvent.keyboard(key)
    expect(button('Expand Everyday')).toHaveAttribute('aria-expanded', 'false')
    expect(button('Expand Everyday')).toHaveFocus()
    await userEvent.keyboard(key)
    expect(button('Collapse Everyday')).toHaveAttribute('aria-expanded', 'true')
  })

  it.each([
    ['Collapse Everyday', 'Collapse', []],
    ['Expand Everyday', 'Expand', ['g-1']],
    ['Collapse all', 'Collapse all', []],
    ['Expand all', 'Expand all', ['g-1', 'kind:credit_card']],
  ])('names the %s button in a tooltip on keyboard focus', async (name, words, ids) => {
    store(ids)
    renderPage()
    await tabTo(await found(name))
    // Waited for: the tooltip of a button passed on the way here may still be closing.
    await waitFor(() =>
      expect(screen.getByRole('tooltip', { hidden: true }).textContent).toBe(words),
    )
  })

  it('collapses everything, then expands everything, from one button', async () => {
    renderPage()
    const all = await found('Collapse all')
    expect(all).toHaveAttribute('aria-expanded', 'true')
    await userEvent.click(all)
    expect(button('Expand all')).toHaveAttribute('aria-expanded', 'false')
    expect(button('Expand Everyday')).toBeInTheDocument()
    expect(button('Expand Credit cards')).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: /^Canary/ })).not.toBeInTheDocument()
    expect(stored()).toEqual(expect.arrayContaining(['g-1', 'kind:credit_card']))
    await userEvent.click(button('Expand all'))
    expect(button('Collapse all')).toHaveAttribute('aria-expanded', 'true')
    expect(link('Canary Cheque')).toBeInTheDocument()
    expect(link('Canary Card')).toBeInTheDocument()
    expect(stored()).toEqual([])
  })

  it('offers Collapse all while any group shown is open, and Expand all once none is', async () => {
    renderPage()
    await userEvent.click(await found('Collapse Everyday'))
    expect(button('Collapse all')).toHaveAttribute('aria-expanded', 'true')
    await userEvent.click(button('Collapse Credit cards'))
    expect(button('Expand all')).toHaveAttribute('aria-expanded', 'false')
    await userEvent.click(button('Expand Everyday'))
    expect(button('Collapse all')).toBeInTheDocument()
  })

  it('collapses and expands groups hidden because all their accounts are closed', async () => {
    serve({
      groups: body.groups,
      accounts: [body.accounts[0], acct('a-9', 'Canary Shut', 'bank', 'g-2', 'USD', 4242, 0, true)],
    })
    renderPage()
    await userEvent.click(await found('Collapse all'))
    expect(stored()).toEqual(expect.arrayContaining(['g-1', 'g-2']))
    await toggleClosed()
    expect(button('Expand Empty group')).toBeInTheDocument()
    expect(link('Canary Shut')).not.toBeInTheDocument()
    await toggleClosed()
    await userEvent.click(button('Expand all'))
    await toggleClosed()
    expect(button('Collapse Empty group')).toBeInTheDocument()
    expect(link('Canary Shut')).toBeInTheDocument()
  })

  it('looks only at the groups shown to name the button for everything', async () => {
    serve({
      groups: body.groups,
      accounts: [body.accounts[0], acct('a-9', 'Canary Shut', 'bank', 'g-2', 'USD', 4242, 0, true)],
    })
    store(['g-1'])
    renderPage()
    expect(await found('Expand all')).toBeInTheDocument()
    await toggleClosed()
    expect(button('Collapse all')).toBeInTheDocument()
  })

  it('remembers the choice between visits, by id and never by name', async () => {
    renderPage()
    await userEvent.click(await found('Collapse Everyday'))
    await userEvent.click(button('Collapse Credit cards'))
    expect(stored()?.sort()).toEqual(['g-1', 'kind:credit_card'])
    cleanup()
    renderPage()
    expect(await found('Expand Everyday')).toHaveAttribute('aria-expanded', 'false')
    expect(button('Expand Credit cards')).toBeInTheDocument()
    await userEvent.click(button('Expand Everyday'))
    expect(stored()).toEqual(['kind:credit_card'])
  })

  it('tells apart two groups with the same name', async () => {
    serve({
      groups: [
        { uid: 'g-1', name: 'Canary Twin', sortOrder: 1 },
        { uid: 'g-2', name: 'Canary Twin', sortOrder: 2 },
      ],
      accounts: [body.accounts[0], acct('a-2', 'Canary Saver', 'bank', 'g-2', 'USD', 5, 5, false)],
    })
    store(['g-2'])
    renderPage()
    expect(await screen.findByRole('link', { name: 'Canary Cheque' })).toBeInTheDocument()
    expect(link('Canary Saver')).not.toBeInTheDocument()
  })

  it.each([[[]], [['g-gone', 'kind:canary', 'Everyday']]])(
    'shows everything open for a stored choice of %j',
    async (ids) => {
      store(ids)
      renderPage()
      expect(await found('Collapse Everyday')).toBeInTheDocument()
      expect(button('Collapse Credit cards')).toBeInTheDocument()
      expect(screen.queryByText(NOT_KEPT)).not.toBeInTheDocument()
    },
  )

  it.each(['CANARY not json', '{"g-1":true}', '[1]', 'null'])(
    'shows everything open and says so for the unreadable stored value %s',
    async (raw) => {
      localStorage.setItem(KEY, raw)
      renderPage()
      expect(await found('Collapse Everyday')).toBeInTheDocument()
      expect(link('Canary Card')).toBeInTheDocument()
      expect(screen.getByText(NOT_KEPT)).toBeInTheDocument()
    },
  )

  it('shows everything open and says so when storage cannot be read', async () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('CANARY denied')
    })
    renderPage()
    expect(await found('Collapse Everyday')).toBeInTheDocument()
    expect(screen.getByText(NOT_KEPT)).toBeInTheDocument()
    expect(screen.queryByText(/CANARY denied/)).not.toBeInTheDocument()
  })

  it('still collapses, and says so, when the choice cannot be saved', async () => {
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('CANARY full')
    })
    renderPage()
    await found('Collapse Everyday')
    expect(screen.queryByText(NOT_KEPT)).not.toBeInTheDocument()
    await userEvent.click(button('Collapse Everyday'))
    expect(screen.getByText(NOT_KEPT)).toBeInTheDocument()
    expect(link('Canary Cheque')).not.toBeInTheDocument()
    await userEvent.click(button('Expand Everyday'))
    expect(link('Canary Cheque')).toBeInTheDocument()
  })
})
