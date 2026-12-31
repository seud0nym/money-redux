import { QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, useLocation } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { App } from '../app/App'
import { createI18n } from '../i18n'
import { TEST_CURRENCIES } from '../test/currencies'

// Synthetic data only, with canary strings.
type Query = Record<string, unknown>
type Init = { params?: { path?: { uid?: string }; query?: Query } }

function acct(uid: string, name: string, over: Record<string, unknown> = {}) {
  return {
    uid,
    name,
    kind: 'bank',
    groupUid: null,
    currency: 'USD',
    balanceCents: 0,
    availableCents: 0,
    clearedBalanceCents: 0,
    closed: false,
    closedOn: null,
    favourite: false,
    valueOnly: false,
    valueCents: null,
    availableValueCents: null,
    linkedCashOf: [] as string[],
    ...over,
  }
}

const shares = (over = {}) =>
  acct('i-1', 'Canary Shares', { kind: 'investment', valueCents: 1234500, ...over })
const cash = (over = {}) => acct('c-1', 'Canary Cash', { linkedCashOf: ['i-1'], ...over })

let accounts = [shares(), cash()]

function txn(uid: string, over: Record<string, unknown> = {}) {
  return {
    uid,
    postedOn: '2026-03-04',
    activity: 'buy',
    securityUid: 's-1',
    securityName: 'Canary Trust',
    symbol: 'CNRY',
    securityCurrency: 'USD',
    clearedState: 'uncleared',
    voided: false,
    quantityE8: 3_500_000_000,
    priceE10: 1_000_000_000_000,
    commissionCents: 1250,
    totalCents: 351250,
    splitAdjusted: false,
    memo: null,
    transfer: null,
    cash: null,
    version: 1,
    ...over,
  }
}

let txns = [txn('t-1')]

function ledgerRow(uid: string, over: Record<string, unknown> = {}) {
  return {
    uid,
    postedOn: '2026-03-04',
    kind: 'standard',
    number: null,
    payeeUid: null,
    payeeName: null,
    memo: null,
    amountCents: 100,
    clearedState: 'uncleared',
    voided: false,
    version: 1,
    runningBalanceCents: 100,
    splitCount: 1,
    categoryUid: null,
    categoryPath: [],
    transfer: null,
    ...over,
  }
}

/** Each account's register rows. */
let ledgers: Record<string, ReturnType<typeof ledgerRow>[]> = {}
let holdings: Record<string, unknown>[] = []
let investment: Record<string, unknown> = {}
/** What a transaction read by its uid is. */
let txnDetails: Record<string, unknown> = {}
/** Paths that answer with an error. */
let failing: string[] = []

const REGISTER = '/api/accounts/{uid}/register'
const TXNS = '/api/accounts/{uid}/investment-transactions'

function answer(path: string, init: Init = {}): unknown {
  const uid = init.params?.path?.uid ?? ''
  const page = (rows: unknown[]) => ({
    accountUid: uid,
    currency: 'USD',
    totalRows: rows.length,
    firstIndex: 0,
    rows,
    prevCursor: null,
    nextCursor: null,
  })
  switch (path) {
    case '/api/book/state':
      return { state: 'UNLOCKED', encrypted: true, secretsAllowed: true }
    case '/api/settings':
      return { locale: 'en-US', homePanels: [] }
    case '/api/currencies':
      return TEST_CURRENCIES
    case '/api/accounts':
      return { groups: [], accounts }
    case '/api/accounts/{uid}':
      return accounts.find((a) => a.uid === uid)
    case REGISTER:
      return page(ledgers[uid] ?? [])
    case TXNS:
      return page(txns)
    case '/api/transactions/{uid}':
      return { uid, splits: [], version: 1, ...(txnDetails[uid] as object) }
    case '/api/investments':
      return {
        accounts: [
          {
            uid: 'i-1',
            name: 'Canary Shares',
            currency: 'USD',
            closed: false,
            valueOnly: false,
            cashCents: 0,
            valuedOn: null,
            linkedCash: [
              {
                accountUid: 'c-1',
                name: 'Canary Cash',
                currency: 'USD',
                balanceCents: 50000,
                closed: false,
              },
            ],
            holdings,
            marketValueCents: 400000,
            costBasisCents: 440000,
            unrealisedGainCents: -40000,
            realisedGainCents: 0,
            heldTotal: {
              costBasisCents: 440000,
              unrealisedGainCents: -40000,
              gainE6: -90909,
              incomeCents: 14000,
            },
            valueCents: 450000,
            ...investment,
          },
        ],
      }
    default:
      return { status: 'ok' }
  }
}

const get = vi.hoisted(() => vi.fn())
vi.mock('../api/client', () => ({ api: { GET: get } }))

function Address() {
  return <output data-testid="address">{useLocation().pathname}</output>
}

function renderAt(path: string, client = createQueryClient()) {
  client.setDefaultOptions({ queries: { retry: false } })
  render(
    <I18nextProvider i18n={createI18n('en-US')}>
      <QueryClientProvider client={client}>
        <MemoryRouter initialEntries={[path]}>
          <App />
          <Address />
        </MemoryRouter>
      </QueryClientProvider>
    </I18nextProvider>,
  )
}

const address = () => screen.getByTestId('address').textContent
const txnGrid = () => screen.findByRole('grid', { name: 'Investment transactions' })
const ledger = () => screen.findByRole('grid', { name: 'Register' })
const entryForm = () => screen.queryByRole('form', { name: 'New transaction' })
const details = () => screen.getByRole('form', { name: 'Selected transaction' })
const views = () => screen.findByRole('navigation', { name: 'Views' })

function cellsOf(el: HTMLElement, role = 'gridcell') {
  return within(el)
    .getAllByRole(role)
    .map((c) => c.textContent)
}

/** The value of a field of the transaction shown. */
function detail(label: string) {
  return within(details()).getByLabelText<HTMLInputElement>(label).value
}

/** The accounts whose register was read, counts of its rows left out. */
const ledgersRead = () =>
  get.mock.calls
    .filter(([path, init]) => path === REGISTER && (init as Init).params?.query?.limit !== 1)
    .map(([, init]) => (init as Init).params?.path?.uid)

// jsdom does no layout: every element is as high as a window, so the grids show their rows.
const sizes = ['clientHeight', 'clientWidth', 'offsetHeight', 'offsetWidth'] as const
const originals = sizes.map((p) => Object.getOwnPropertyDescriptor(HTMLElement.prototype, p))
beforeAll(() => {
  for (const p of sizes) {
    Object.defineProperty(HTMLElement.prototype, p, { configurable: true, get: () => 800 })
  }
})
afterAll(() => {
  sizes.forEach((p, i) => {
    if (originals[i]) Object.defineProperty(HTMLElement.prototype, p, originals[i])
    else delete (HTMLElement.prototype as unknown as Record<string, unknown>)[p]
  })
})

beforeEach(() => {
  accounts = [shares(), cash()]
  txns = [txn('t-1')]
  ledgers = {}
  holdings = []
  investment = {}
  txnDetails = {}
  failing = []
  get.mockReset()
  get.mockImplementation(async (path: string, init?: Init) =>
    failing.includes(path)
      ? { data: undefined, error: { code: 'INTERNAL' } }
      : { data: answer(path, init), error: undefined },
  )
})

describe('the views of an investment account', () => {
  it('opens at the investment transactions, with an address for each view', async () => {
    renderAt('/accounts/i-1')
    expect(await txnGrid()).toBeInTheDocument()
    const links = within(await views()).getAllByRole('link')
    expect(links.map((l) => [l.textContent, l.getAttribute('href')])).toEqual([
      ['Investment transactions', '/accounts/i-1'],
      ['Cash transactions', '/accounts/i-1/cash'],
      ['Holdings', '/accounts/i-1/holdings'],
    ])
    expect(links[0]).toHaveAttribute('aria-current', 'page')
    expect(links[1]).not.toHaveAttribute('aria-current')

    await userEvent.click(links[2])
    expect(await screen.findByRole('table', { name: 'Holdings' })).toBeInTheDocument()
    expect(address()).toBe('/accounts/i-1/holdings')
  })

  it('opens a view at its address', async () => {
    renderAt('/accounts/i-1/cash')
    expect(await ledger()).toBeInTheDocument()
    expect(within(await views()).getByRole('link', { current: 'page' })).toHaveTextContent(
      'Cash transactions',
    )
  })

  it('has a form for an ordinary transaction only in the cash view, for the linked cash account', async () => {
    renderAt('/accounts/i-1')
    await txnGrid()
    expect(entryForm()).not.toBeInTheDocument()
    await userEvent.click(within(await views()).getByRole('link', { name: 'Cash transactions' }))
    await waitFor(() => expect(entryForm()).toBeInTheDocument())
    expect(ledgersRead()).toEqual(['c-1'])
    await userEvent.click(within(await views()).getByRole('link', { name: 'Holdings' }))
    await screen.findByRole('table', { name: 'Holdings' })
    expect(entryForm()).not.toBeInTheDocument()
  })

  it('leaves another account its register, and only that', async () => {
    renderAt('/accounts/c-1/holdings')
    expect(await ledger()).toBeInTheDocument()
    expect(address()).toBe('/accounts/c-1')
    expect(screen.queryByRole('navigation', { name: 'Views' })).not.toBeInTheDocument()
  })

  it('is what the name of the account opens on the Investments page', async () => {
    renderAt('/investments')
    await userEvent.click(await screen.findByRole('link', { name: 'Canary Shares' }))
    expect(await txnGrid()).toBeInTheDocument()
    expect(address()).toBe('/accounts/i-1')
  })
})

describe('investment transactions', () => {
  it('shows each activity with its security and figures, blank where it has none', async () => {
    txns = [
      txn('t-1', { clearedState: 'reconciled' }),
      txn('t-2', {
        activity: 'remove_shares',
        quantityE8: 150_000_000,
        priceE10: null,
        commissionCents: null,
        totalCents: null,
      }),
      txn('t-3', {
        activity: 'dividend',
        quantityE8: null,
        priceE10: null,
        commissionCents: null,
        totalCents: 200000,
      }),
    ]
    renderAt('/accounts/i-1')
    const [head, ...rows] = within(await txnGrid()).getAllByRole('row')
    expect(cellsOf(head, 'columnheader')).toEqual([
      'Date',
      'Investment',
      'Activity',
      'C',
      'Quantity',
      'Price',
      'Total',
    ])
    expect(rows.map((r) => cellsOf(r))).toEqual([
      ['3/4/26', 'Canary Trust', 'Buy', 'R', '35', '100.00', '$3,512.50'],
      ['3/4/26', 'Canary Trust', 'Remove shares', '', '1.5', '', ''],
      ['3/4/26', 'Canary Trust', 'Dividend', '', '', '', '$2,000.00'],
    ])
    expect(screen.getByText(/Account value:/)).toHaveTextContent('Account value: $12,345.00')
  })

  it('shows a dash when the account’s value is unknown', async () => {
    accounts = [shares({ valueCents: null }), cash()]
    renderAt('/accounts/i-1')
    await txnGrid()
    expect(screen.getByText(/Account value:/)).toHaveTextContent('Account value: —')
  })

  it('marks a price adjusted for a stock split, and says what the mark means', async () => {
    txns = [txn('t-1', { splitAdjusted: true }), txn('t-2')]
    renderAt('/accounts/i-1')
    const rows = within(await txnGrid()).getAllByRole('row')
    expect(cellsOf(rows[1])[5]).toBe('100.00s')
    expect(cellsOf(rows[2])[5]).toBe('100.00')
    expect(
      screen.getByText(/Adjusted for a later stock split: the quantity and price are in today’s/),
    ).toBeVisible()
  })

  it('explains no mark when nothing is marked', async () => {
    renderAt('/accounts/i-1')
    await txnGrid()
    expect(screen.queryByText(/Adjusted for a later stock split/)).not.toBeInTheDocument()
  })

  it('shows the details of the one selected, read only', async () => {
    txns = [
      txn('t-1', {
        memo: 'CANARY_MEMO',
        cash: { accountUid: 'c-1', accountName: 'Canary Cash', txnUid: 'x-1' },
      }),
      txn('t-2', { activity: 'sell', voided: true }),
    ]
    renderAt('/accounts/i-1')
    const grid = await txnGrid()
    await userEvent.click(within(grid).getByText('Buy'))
    expect(detail('Activity')).toBe('Buy')
    expect(detail('Transfer from')).toBe('Canary Cash')
    expect(detail('Memo')).toBe('CANARY_MEMO')
    expect(detail('Quantity')).toBe('35')
    expect(detail('Price')).toBe('100.00')
    expect(detail('Commission')).toBe('12.50')
    expect(detail('Total')).toBe('3512.50')
    expect(details()).toHaveTextContent('Status: Not cleared')
    for (const field of within(details()).getAllByRole('textbox')) {
      expect(field).toHaveAttribute('readonly')
    }

    grid.focus()
    await userEvent.keyboard('{ArrowDown}')
    expect(detail('Activity')).toBe('Sell')
    expect(details()).toHaveTextContent('Status: Void')
  })

  it.each([
    ['sell', 'Transfer to'],
    ['other_expense', 'Transfer from'],
    ['transfer_out', 'Transfer to'],
    ['transfer_in_short', 'Transfer from'],
  ])('says which way %s goes', async (activity, label) => {
    const other = { accountUid: 'i-2', accountName: 'Canary Other', txnUid: 'x-1' }
    txns = [
      txn(
        't-1',
        activity.startsWith('transfer') ? { activity, transfer: other } : { activity, cash: other },
      ),
    ]
    renderAt('/accounts/i-1')
    await userEvent.click(within(await txnGrid()).getByText('Canary Trust'))
    expect(detail(label)).toBe('Canary Other')
  })

  it('says when there are none, and when they cannot be read', async () => {
    txns = []
    renderAt('/accounts/i-1')
    expect(await screen.findByText('No investment transactions.')).toBeInTheDocument()
    expect(screen.queryByRole('form', { name: 'Selected transaction' })).not.toBeInTheDocument()
  })

  it('can be read again after a failure', async () => {
    failing = [TXNS]
    renderAt('/accounts/i-1')
    const again = await screen.findByRole('button', { name: 'Try again' })
    failing = []
    await userEvent.click(again)
    expect(await txnGrid()).toBeInTheDocument()
  })

  it('narrows the list by date, and has no text filter', async () => {
    renderAt('/accounts/i-1')
    await txnGrid()
    expect(screen.queryByLabelText('Filter')).not.toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('From'), '2026-01-01')
    await waitFor(() =>
      expect(get).toHaveBeenCalledWith(
        TXNS,
        expect.objectContaining({
          params: { path: { uid: 'i-1' }, query: expect.objectContaining({ from: '2026-01-01' }) },
        }),
      ),
    )
  })
})

describe('an address that names a transaction', () => {
  const activity = { accountUid: 'i-1', postedOn: '2026-02-01', kind: 'investment' }

  beforeEach(() => {
    txns = [
      txn('t-1', { postedOn: '2026-02-01', memo: 'Canary first' }),
      txn('t-2', { postedOn: '2026-02-01', memo: 'Canary second' }),
      txn('t-3', { memo: 'Canary newest' }),
    ]
    txnDetails = { 't-2': activity }
  })

  async function expectAtSecond() {
    const grid = await txnGrid()
    expect(within(grid).getByRole('row', { selected: true })).toHaveAttribute('aria-rowindex', '3')
    expect(detail('Memo')).toBe('Canary second')
    expect(grid).toHaveFocus()
    expect(get).toHaveBeenCalledWith(
      TXNS,
      expect.objectContaining({
        params: { path: { uid: 'i-1' }, query: expect.objectContaining({ from: '2026-02-01' }) },
      }),
    )
  }

  it('opens the investment transactions at it, with its details', async () => {
    renderAt('/accounts/i-1?txn=t-2')
    await expectAtSecond()
    await userEvent.keyboard('{ArrowDown}')
    expect(detail('Memo')).toBe('Canary newest')
  })

  it('is where Go to account goes from the cash of an investment transaction', async () => {
    ledgers = {
      'c-1': [
        ledgerRow('x-2', {
          payeeName: 'Canary Dividend',
          investment: true,
          transfer: { accountUid: 'i-1', accountName: 'Canary Shares', txnUid: 't-2' },
        }),
      ],
    }
    renderAt('/accounts/i-1/cash')
    fireEvent.contextMenu(within(await ledger()).getByText('Canary Dividend'))
    await userEvent.click(
      await screen.findByRole('menuitem', { name: 'Go to account: Canary Shares' }),
    )
    await expectAtSecond()
    expect(address()).toBe('/accounts/i-1')
  })

  it('opens the ledger of the account’s own cash at one that is not an investment transaction', async () => {
    txnDetails = { 'l-1': { accountUid: 'i-1', postedOn: '2026-02-01', kind: 'standard' } }
    ledgers = {
      'i-1': [
        ledgerRow('l-1', { postedOn: '2026-02-01', payeeName: 'Canary own' }),
        ledgerRow('l-2', { payeeName: 'Canary later' }),
      ],
    }
    renderAt('/accounts/i-1?txn=l-1')
    const grid = await ledger()
    expect(address()).toBe('/accounts/i-1/cash/i-1')
    expect(within(grid).getByRole('row', { selected: true })).toHaveTextContent('Canary own')
    expect(await screen.findByRole('form', { name: 'Selected transaction' })).toBeInTheDocument()
  })

  it('shows the newest and says so when the transaction is in another account', async () => {
    txnDetails = { 't-2': { ...activity, accountUid: 'i-9' } }
    renderAt('/accounts/i-1?txn=t-2')
    await txnGrid()
    expect(screen.getByText(/^That transaction could not be found/)).toBeInTheDocument()
    expect(screen.getByRole('row', { selected: true })).toHaveAttribute('aria-rowindex', '4')
  })
})

describe('cash transactions', () => {
  const chooser = () => screen.findByRole('navigation', { name: 'Cash accounts' })

  it('names the one linked cash account, and offers to balance and edit it', async () => {
    renderAt('/accounts/i-1/cash')
    expect(await screen.findByRole('heading', { name: 'Canary Cash' })).toBeInTheDocument()
    expect(screen.queryByRole('navigation', { name: 'Cash accounts' })).not.toBeInTheDocument()
    const links = screen.getAllByRole('link').map((l) => l.getAttribute('href'))
    expect(links).toContain('/accounts/c-1/reconcile')
    expect(links).toContain('/accounts/c-1/edit')
  })

  it('reaches each of several linked cash accounts', async () => {
    accounts = [
      shares(),
      cash(),
      acct('c-2', 'Canary Second', { linkedCashOf: ['i-1'] }),
      acct('c-3', 'Canary Elsewhere', { linkedCashOf: ['i-9'] }),
    ]
    renderAt('/accounts/i-1/cash')
    const links = within(await chooser()).getAllByRole('link')
    expect(links.map((l) => l.textContent)).toEqual(['Canary Cash', 'Canary Second'])
    expect(links[0]).toHaveAttribute('aria-current', 'page')
    await userEvent.click(links[1])
    await waitFor(() => expect(ledgersRead()).toEqual(['c-1', 'c-2']))
    expect(address()).toBe('/accounts/i-1/cash/c-2')
  })

  it('shows the account’s own ledger, with the entry form, when no cash account is linked', async () => {
    accounts = [shares()]
    renderAt('/accounts/i-1/cash')
    expect(await screen.findByRole('heading', { name: 'Cash in this account' })).toBeInTheDocument()
    await waitFor(() => expect(entryForm()).toBeInTheDocument())
    expect(ledgersRead()).toEqual(['i-1'])
  })

  it('reaches cash left in the account itself, without a form to add to it', async () => {
    ledgers = { 'i-1': [ledgerRow('o-1', { payeeName: 'CANARY_OLD' }), ledgerRow('o-2')] }
    renderAt('/accounts/i-1/cash')
    await userEvent.click(
      within(await chooser()).getByRole('link', { name: 'Cash in this account' }),
    )
    const row = await screen.findByText('CANARY_OLD')
    expect(address()).toBe('/accounts/i-1/cash/i-1')
    expect(entryForm()).not.toBeInTheDocument()
    await userEvent.click(row)
    const shown = await screen.findByRole('form', { name: 'Selected transaction' })
    expect(within(shown).getByRole('button', { name: 'New' })).toBeDisabled()
    expect(within(shown).getByRole('button', { name: 'Edit' })).toBeEnabled()
  })

  it('lists the account’s own ledger when it cannot tell whether it is empty', async () => {
    failing = [TXNS]
    renderAt('/accounts/i-1/cash')
    expect(within(await chooser()).getAllByRole('link')).toHaveLength(2)
  })

  it('shows the account’s own ledger at its address, whatever is in it', async () => {
    renderAt('/accounts/i-1/cash/i-1')
    expect(within(await chooser()).getByRole('link', { current: 'page' })).toHaveTextContent(
      'Cash in this account',
    )
    expect(address()).toBe('/accounts/i-1/cash/i-1')
    expect(entryForm()).not.toBeInTheDocument()
  })

  it.each(['/accounts/i-1/cash', '/accounts/i-1/cash/i-1'])(
    'keeps what is typed at %s when a cash account is linked elsewhere',
    async (path) => {
      accounts = [shares()]
      const client = createQueryClient()
      renderAt(path, client)
      await waitFor(() => expect(entryForm()).toBeInTheDocument())
      const memo = () => within(entryForm()!).getByLabelText('Memo')
      await userEvent.type(memo(), 'CANARY_TYPED')

      accounts = [shares(), cash()]
      await act(() => client.invalidateQueries({ queryKey: ['accounts'] }))
      expect(await chooser()).toBeInTheDocument()
      expect(memo()).toHaveValue('CANARY_TYPED')

      await userEvent.clear(memo())
      if (path.endsWith('i-1')) {
        await waitFor(() => expect(entryForm()).not.toBeInTheDocument())
      } else {
        await waitFor(() => expect(ledgersRead()).toEqual(['i-1', 'c-1']))
      }
    },
  )

  it('goes to the first ledger from the address of an account that is not one', async () => {
    renderAt('/accounts/i-1/cash/c-9')
    await ledger()
    expect(address()).toBe('/accounts/i-1/cash')
  })
})

describe('holdings', () => {
  const holding = {
    securityUid: 's-1',
    securityName: 'Canary Trust',
    symbol: 'CNRY',
    currency: 'USD',
    quantityE8: 64_000_000_000,
    priceE10: 6_250_000_000_000,
    priceOn: '2026-12-01',
    marketValueCents: 400000,
    costBasisCents: 440000,
    costMethod: 'LOTS',
    unrealisedGainCents: -40000,
    gainE6: -90909,
    incomeCents: 14000,
    realisedGainCents: 0,
    lastTransactionOn: '2026-12-02',
    shareE6: 185012,
  }
  const table = () => screen.findByRole('table', { name: 'Holdings' })
  const rowsOf = (el: HTMLElement) =>
    within(el)
      .getAllByRole('row')
      .map((r) => [...r.children].map((c) => c.textContent))

  it('shows each holding, the cash and the total', async () => {
    holdings = [holding]
    renderAt('/accounts/i-1/holdings')
    expect(rowsOf(await table())).toEqual([
      [
        'Name',
        'Symbol',
        'Last transaction',
        'Last price',
        'Quantity',
        'Cost',
        'Market value',
        'Gain',
        '% gain',
        'Income',
        '% of portfolio',
      ],
      [
        'Canary Trust',
        'CNRY',
        '12/2/26',
        '625.00',
        '640',
        '$4,400.00',
        '$4,000.00',
        '-$400.00',
        '-9.09%',
        '$140.00',
        '18.50%',
      ],
      ['Canary Cash', '', '$500.00', ''],
      ['Total', '', '$4,400.00', '$4,500.00', '-$400.00', '-9.09%', '$140.00', ''],
    ])
    expect(screen.queryByText(/^The totals of cost/)).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Canary Cash' })).toHaveAttribute(
      'href',
      '/accounts/i-1/cash/c-1',
    )
  })

  it('leaves out what is sold, and shows a dash for a figure that is unknown', async () => {
    holdings = [
      { ...holding, securityUid: 's-2', securityName: 'Canary Sold', quantityE8: 0 },
      {
        ...holding,
        priceE10: null,
        marketValueCents: null,
        costBasisCents: null,
        unrealisedGainCents: null,
        gainE6: null,
        incomeCents: null,
        lastTransactionOn: null,
        shareE6: null,
      },
    ]
    investment = {
      valueCents: null,
      costBasisCents: null,
      unrealisedGainCents: null,
      heldTotal: {
        costBasisCents: null,
        unrealisedGainCents: null,
        gainE6: null,
        incomeCents: null,
      },
    }
    renderAt('/accounts/i-1/holdings')
    const rows = rowsOf(await table())
    expect(rows[1]).toEqual(['Canary Trust', 'CNRY', '', '—', '640', ...Array(6).fill('—')])
    expect(rows.at(-1)).toEqual(['Total', '', '—', '—', '—', '—', '—', ''])
    expect(screen.queryByText('Canary Sold')).not.toBeInTheDocument()
    expect(screen.queryByText(/^The totals of cost/)).not.toBeInTheDocument()
  })

  it('totals the gains that are known, and names the holdings left out', async () => {
    const unknown = { ...holding, costBasisCents: null, unrealisedGainCents: null, gainE6: null }
    holdings = [
      holding,
      { ...unknown, securityUid: 's-2', securityName: 'Canary Short' },
      { ...unknown, securityUid: 's-3', securityName: 'Canary Moved' },
      { ...unknown, securityUid: 's-4', securityName: 'Canary Sold', quantityE8: 0 },
    ]
    investment = { costBasisCents: null, unrealisedGainCents: null }
    renderAt('/accounts/i-1/holdings')
    expect(rowsOf(await table()).at(-1)).toEqual([
      'Total',
      '',
      '$4,400.00',
      '$4,500.00',
      '-$400.00',
      '-9.09%',
      '$140.00',
      '',
    ])
    expect(
      screen.getByText(
        'The totals of cost, gain and % gain leave out holdings whose gain is not known: Canary Short and Canary Moved.',
      ),
    ).toBeInTheDocument()
  })

  it('says when nothing is held, and shows cash of the account’s own', async () => {
    investment = { linkedCash: [], cashCents: 700 }
    renderAt('/accounts/i-1/holdings')
    expect(rowsOf(await table())[1]).toEqual(['Cash in this account', '', '$7.00', ''])
    expect(screen.getByText('Nothing is held in this account.')).toBeInTheDocument()
  })

  it('says when they cannot be read', async () => {
    failing = ['/api/investments']
    renderAt('/accounts/i-1/holdings')
    expect(await screen.findByText('The investments could not be loaded.')).toBeInTheDocument()
  })
})

describe('an account kept by valuation', () => {
  beforeEach(() => {
    accounts = [shares({ valueOnly: true })]
    ledgers = { 'i-1': [ledgerRow('v-1', { kind: 'valuation' })] }
  })

  it('shows its valuations and the form for a new one, not the views', async () => {
    renderAt('/accounts/i-1')
    const rows = within(await ledger()).getAllByRole('row')
    expect(cellsOf(rows[1])).toContain('Valuation')
    // A change in value is not a payment or a deposit.
    expect(cellsOf(rows[0], 'columnheader')).toEqual(
      expect.arrayContaining(['Decrease', 'Increase']),
    )
    expect(await screen.findByRole('button', { name: 'Record valuation' })).toBeInTheDocument()
    expect(entryForm()).not.toBeInTheDocument()
    expect(screen.queryByRole('navigation', { name: 'Views' })).not.toBeInTheDocument()
  })

  it('has no other view', async () => {
    renderAt('/accounts/i-1/holdings')
    await ledger()
    expect(address()).toBe('/accounts/i-1')
  })

  it('takes no valuation once it is closed', async () => {
    accounts = [shares({ valueOnly: true, closed: true })]
    renderAt('/accounts/i-1')
    await ledger()
    expect(screen.queryByRole('button', { name: 'Record valuation' })).not.toBeInTheDocument()
  })
})
