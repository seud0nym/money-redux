import { QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { App } from '../app/App'
import { createI18n } from '../i18n'
import { today } from '../lib/date'
import { TEST_CURRENCIES } from '../test/currencies'

// Synthetic data only, with canary strings.
type Init = {
  params?: { path?: { uid?: string }; query?: Record<string, unknown> }
  body?: Record<string, unknown>
}

function acct(uid: string, name: string, over: Record<string, unknown> = {}) {
  return {
    uid,
    name,
    kind: 'bank',
    currency: 'USD',
    balanceCents: 0,
    availableCents: 0,
    closed: false,
    favourite: false,
    valueOnly: false,
    valueCents: 0,
    linkedCashOf: [] as string[],
    ...over,
  }
}

const shares = acct('i-1', 'Canary Shares', { kind: 'investment' })
const linked = acct('c-1', 'Canary Cash', { linkedCashOf: ['i-1'] })
const cheque = acct('b-1', 'Canary Cheque')

function security(uid: string, name: string, over: Record<string, unknown> = {}) {
  return {
    uid,
    name,
    symbol: null as string | null,
    kind: 'share',
    currencyCode: 'USD',
    hidden: false,
    closed: false,
    version: 1,
    ...over,
  }
}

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
    quantityE8: 1_000_000_000,
    priceE10: 50_000_000_000 as number | null,
    commissionCents: null,
    totalCents: 5000,
    splitAdjusted: false,
    memo: 'CANARY_MEMO',
    transfer: null,
    cash: { accountUid: 'c-1', accountName: 'Canary Cash', txnUid: 'x-1' },
    version: 3,
    ...over,
  }
}

let accounts = [shares, linked, cheque]
let securities = [security('s-1', 'Canary Trust')]
let txns = [txn('t-1')]
/** What the next writes answer with, instead of doing them. */
let refusals: unknown[] = []

const TXNS = '/api/accounts/{uid}/investment-transactions'
const TXN = '/api/investment-transactions/{uid}'

function answer(path: string, init: Init = {}): unknown {
  const uid = init.params?.path?.uid ?? ''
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
    case '/api/securities':
      return { securities }
    case TXNS:
      return {
        accountUid: uid,
        currency: 'USD',
        totalRows: txns.length,
        firstIndex: 0,
        rows: txns,
        prevCursor: null,
        nextCursor: null,
      }
    case TXN: {
      const { securityCurrency, ...row } = txns.find((r) => r.uid === uid)!
      return { ...row, priceCurrencyCode: securityCurrency, currencyCode: 'USD', imported: false }
    }
    default:
      return { status: 'ok' }
  }
}

const api = vi.hoisted(() => ({ GET: vi.fn(), POST: vi.fn(), PUT: vi.fn(), DELETE: vi.fn() }))
vi.mock('../api/client', () => ({ api }))

const write =
  (result: (path: string, init: Init) => unknown) => async (path: string, init: Init) => {
    const error = refusals.shift()
    return error
      ? { error, response: { ok: false } }
      : { data: result(path, init), response: { ok: true } }
  }

// jsdom does no layout: every element is as high as a window, so the grid shows its rows.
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
  accounts = [shares, linked, cheque]
  securities = [
    security('s-1', 'Canary Trust', { symbol: 'CNRY' }),
    security('s-2', 'Canary Trust Two'),
    security('s-3', 'Another', { symbol: 'TWO' }),
    security('s-4', 'Canary Old', { closed: true }),
    security('s-5', 'Canary Abroad', { currencyCode: 'EUR' }),
  ]
  txns = [txn('t-1')]
  refusals = []
  api.GET.mockReset().mockImplementation(async (path: string, init?: Init) => ({
    data: answer(path, init),
  }))
  api.POST.mockReset().mockImplementation(
    write((path, { body }) => {
      if (path === '/api/securities') return { ...body, uid: 's-new', version: 1 }
      return { uid: 't-new' }
    }),
  )
  api.PUT.mockReset().mockImplementation(write(() => ({ uid: 't-1' })))
  api.DELETE.mockReset().mockImplementation(write(() => undefined))
})

async function open(path = '/accounts/i-1') {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  render(
    <I18nextProvider i18n={createI18n('en-US')}>
      <QueryClientProvider client={client}>
        <MemoryRouter initialEntries={[path]}>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    </I18nextProvider>,
  )
  return screen.findByRole('grid', { name: 'Investment transactions' })
}

const newForm = () => screen.findByRole('form', { name: 'New investment transaction' })
const editForm = () => screen.findByRole('form', { name: 'Edit investment transaction' })
const viewForm = () => screen.findByRole('form', { name: 'Selected transaction' })
/** A field of the form: the list's columns have the same names. */
const field = (label: string) =>
  screen.getByLabelText<HTMLInputElement>(label, { selector: 'input, select' })
const button = (name: string) => screen.getByRole('button', { name })
const choose = (label: string, name: string) => userEvent.selectOptions(field(label), name)

/** The labels of the form's fields, in the order Tab goes through them. */
const labels = (form: HTMLElement) =>
  [...form.querySelectorAll('input, select')].map(
    (el) => form.querySelector(`label[for="${el.id}"]`)?.textContent,
  )

/** Types into the fields named, leaving each by Tab. */
async function fill(values: Record<string, string>) {
  for (const [label, value] of Object.entries(values)) {
    await userEvent.clear(field(label))
    await userEvent.type(field(label), value)
    await userEvent.tab()
  }
}

/** The body of the only call of a write. */
function sent(method: 'POST' | 'PUT') {
  expect(api[method]).toHaveBeenCalledTimes(1)
  const [path, init] = api[method].mock.calls[0] as [string, Init]
  return { path, params: init.params, body: init.body }
}

describe('a new investment transaction', () => {
  it('has the fields of the activity chosen', async () => {
    await open()
    const form = await newForm()
    const always = ['Date', 'Investment', 'Activity']
    expect(labels(form)).toEqual([
      ...always,
      'Transfer from',
      'Memo',
      'Quantity',
      'Price',
      'Commission',
      'Total',
    ])
    const fields = async (name: string) => {
      await choose('Activity', name)
      return labels(form)
    }
    expect(await fields('Dividend')).toEqual([...always, 'Transfer to', 'Memo', 'Total'])
    expect(await fields('Other expense')).toEqual([...always, 'Transfer from', 'Memo', 'Total'])
    expect(await fields('Remove shares')).toEqual([...always, 'Memo', 'Quantity'])
    expect(await fields('Add shares')).toEqual([...always, 'Memo', 'Quantity', 'Price', 'Total'])
    expect(await fields('Reinvest dividend')).toEqual([
      ...always,
      'Memo',
      'Quantity',
      'Price',
      'Commission',
      'Total',
    ])
    expect(await fields('Sell')).toContain('Transfer to')
  })

  it('offers no short sale or transfer of shares, which the server refuses', async () => {
    await open()
    await newForm()
    const names = within(field('Activity'))
      .getAllByRole('option')
      .map((o) => o.textContent)
    expect(names).toHaveLength(17)
    expect(names.slice(0, 3)).toEqual(['Buy', 'Sell', 'Dividend'])
    expect(names.filter((n) => /short|transfer/i.test(n ?? ''))).toEqual([])
  })

  it('is entered from the keyboard alone, its total worked out and its cash in the linked account', async () => {
    await open()
    await newForm()
    await waitFor(() => expect(field('Date')).toHaveFocus())
    expect(field('Date')).toHaveValue(today())
    expect(field('Transfer from')).toHaveDisplayValue('Canary Cash')

    fireEvent.change(field('Date'), { target: { value: '2026-12-28' } })
    await userEvent.tab()
    await userEvent.keyboard('cnry')
    await userEvent.tab()
    expect(field('Investment')).toHaveValue('Canary Trust')
    field('Quantity').focus()
    await userEvent.keyboard('35{Tab}350{Tab}')
    expect(field('Total')).toHaveValue('12250.00')
    expect(screen.getByRole('status')).toHaveTextContent('The total is worked out from the others.')
    // Enter saves with the total brought in step first, though the field has not been left.
    await userEvent.keyboard('12.50{Enter}')

    const { path, params, body } = sent('POST')
    expect([path, params?.path?.uid]).toEqual([TXNS, 'i-1'])
    expect(body).toMatchObject({
      postedOn: '2026-12-28',
      activity: 'buy',
      securityUid: 's-1',
      quantityE8: 3_500_000_000,
      priceE10: 3_500_000_000_000,
      priceCurrencyCode: 'USD',
      commissionCents: 1250,
      totalCents: 1_226_250,
      currencyCode: 'USD',
      cashAccountUid: 'c-1',
    })

    // Then another, on the same date.
    await waitFor(() => expect(field('Quantity')).toHaveValue(''))
    expect(field('Date')).toHaveValue('2026-12-28')
    expect(field('Date')).toHaveFocus()
  })

  it('lets the total worked out be corrected, which changes the price', async () => {
    await open()
    await newForm()
    await fill({ Investment: 'Canary Trust', Quantity: '3', Price: '33.33' })
    expect(field('Total')).toHaveValue('99.99')
    await fill({ Total: '100' })
    expect(field('Price')).toHaveValue('33.3333333333')
    expect(field('Total')).toHaveValue('100')
    await userEvent.click(button('Save'))
    expect(sent('POST').body).toMatchObject({ priceE10: 333_333_333_333, totalCents: 10000 })
  })

  it('has its cash go to another account, or the investment account itself when none is linked', async () => {
    accounts = [shares, cheque]
    await open()
    await newForm()
    await choose('Activity', 'Dividend')
    expect(field('Transfer to')).toHaveDisplayValue('Cash in this account')
    await choose('Transfer to', 'Canary Cheque')
    await fill({ Total: '12.34' })
    await userEvent.click(button('Save'))
    expect(sent('POST').body).toMatchObject({
      activity: 'dividend',
      securityUid: null,
      quantityE8: null,
      totalCents: 1234,
      cashAccountUid: 'b-1',
    })
  })

  it('says what is missing or wrong, and sends nothing', async () => {
    await open()
    await newForm()
    await userEvent.click(button('Save'))
    expect(
      screen.getByText('Investment: choose one from the list, or create it.'),
    ).toBeInTheDocument()
    await fill({ Investment: 'Canary Trust', Quantity: '-5', Price: '2', Total: '10' })
    await userEvent.click(button('Save'))
    expect(screen.getByText(/^Quantity: leave out the minus sign/)).toBeInTheDocument()
    expect(api.POST).not.toHaveBeenCalled()
  })

  it('sends the same uid when a save is tried again', async () => {
    refusals = [{ code: 'INTERNAL_ERROR' }]
    await open()
    await newForm()
    await choose('Activity', 'Interest')
    await fill({ Total: '5' })
    await userEvent.click(button('Save'))
    expect(await screen.findByText('The server could not complete the request.')).toBeVisible()
    await userEvent.click(button('Save'))
    await waitFor(() => expect(field('Activity')).toHaveDisplayValue('Buy'))
    const [first, second] = api.POST.mock.calls.map(([, init]) => (init as Init).body?.uid)
    expect(first).toMatch(/^[0-9a-f-]{36}$/)
    expect(second).toBe(first)
  })

  it('takes no typing while it is being saved, which would be lost', async () => {
    let answer: (result: unknown) => void = () => {}
    const saved = new Promise((resolve) => (answer = resolve))
    await open()
    await newForm()
    await choose('Activity', 'Interest')
    await fill({ Total: '5', Memo: 'Canary memo' })
    api.POST.mockReturnValueOnce(saved)
    await userEvent.type(field('Memo'), '{Enter}')
    await screen.findByLabelText('Saving')
    await userEvent.type(field('Memo'), ' late')
    expect(field('Memo')).toHaveFocus()
    await choose('Activity', 'Dividend')
    await userEvent.type(field('Investment'), 'Canary')
    expect(field('Memo')).toHaveValue('Canary memo')
    expect(field('Activity')).toHaveDisplayValue('Interest')
    expect(field('Investment')).toHaveValue('')
    answer({ error: { code: 'INTERNAL_ERROR' }, response: { ok: false } })
    await screen.findByText('The server could not complete the request.')
    await userEvent.type(field('Memo'), ' late')
    expect(field('Memo')).toHaveValue('Canary memo late')
  })

  it('works nothing out for a security in another currency', async () => {
    await open()
    await newForm()
    await fill({ Investment: 'Canary Abroad', Quantity: '10' })
    await fill({ 'Price (EUR)': '5' })
    expect(field('Total')).toHaveValue('')
    expect(screen.getByRole('status')).toHaveTextContent(/different currencies/)
    await fill({ Total: '60' })
    await userEvent.click(button('Save'))
    expect(sent('POST').body).toMatchObject({ priceCurrencyCode: 'EUR', totalCents: 6000 })
  })

  it('reads the holdings, the ledgers and the balances afresh once saved', async () => {
    await open()
    await newForm()
    await choose('Activity', 'Interest')
    await fill({ Total: '5' })
    const reads = (path: string) => api.GET.mock.calls.filter(([p]) => p === path).length
    const before = [reads(TXNS), reads('/api/accounts')]
    await userEvent.click(button('Save'))
    await waitFor(() =>
      expect([reads(TXNS), reads('/api/accounts')]).toEqual(before.map((n) => n + 1)),
    )
  })
})

describe('finding the investment', () => {
  const options = () => {
    const list = document.getElementById(field('Investment').getAttribute('aria-controls') ?? '')
    return [...(list?.querySelectorAll('[role="option"]') ?? [])]
  }

  it('puts a whole symbol first, and a closed one last with a tag', async () => {
    await open()
    await newForm()
    await userEvent.type(field('Investment'), 'two')
    await waitFor(() =>
      expect(options().map((o) => o.textContent)).toEqual([
        'AnotherTWO',
        'Canary Trust Two',
        'Create “two”',
      ]),
    )
    await userEvent.clear(field('Investment'))
    await userEvent.type(field('Investment'), 'canary o')
    await waitFor(() => expect(options()[0]).toHaveTextContent('Canary Oldclosed'))
  })

  it('makes one that is not there, and chooses it', async () => {
    await open()
    await newForm()
    await userEvent.type(field('Investment'), 'Canary New')
    await userEvent.click(await screen.findByText('Create “Canary New”'))
    const dialog = await screen.findByRole('dialog', { name: 'New security' })
    expect(within(dialog).getByLabelText('Name')).toHaveValue('Canary New')
    expect(within(dialog).getByLabelText('Currency')).toHaveValue('USD')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save security' }))
    await waitFor(() => expect(field('Investment')).toHaveValue('Canary New'))
    expect(field('Investment')).toHaveFocus()
    expect(sent('POST').path).toBe('/api/securities')

    await fill({ Quantity: '1', Price: '2' })
    await userEvent.click(button('Save'))
    await waitFor(() => expect(api.POST).toHaveBeenCalledTimes(2))
    expect((api.POST.mock.calls[1][1] as Init).body).toMatchObject({ securityUid: 's-new' })
  })
})

describe('one that is there', () => {
  it('is shown when selected, edited by Enter and shown again once saved', async () => {
    const grid = await open()
    await userEvent.click(within(grid).getByText('Canary Trust'))
    await viewForm()
    expect(field('Total')).toHaveAttribute('readonly')
    grid.focus()
    await userEvent.keyboard('{Enter}')
    await editForm()
    await waitFor(() => expect(field('Date')).toHaveFocus())

    await fill({ Quantity: '20' })
    expect(field('Total')).toHaveValue('100.00')
    await userEvent.keyboard('{Enter}')
    const { path, params, body } = sent('PUT')
    expect([path, params]).toEqual([
      TXN,
      { path: { uid: 't-1' }, query: { version: 3, confirmReconciled: undefined } },
    ])
    expect(body).toMatchObject({
      uid: null,
      quantityE8: 2_000_000_000,
      totalCents: 10000,
      cashAccountUid: null,
      memo: 'CANARY_MEMO',
    })
    await viewForm()
    expect(grid).toHaveFocus()
  })

  it('is edited by a double click or the Edit button, and Esc leaves it as it was', async () => {
    const grid = await open()
    await userEvent.dblClick(within(grid).getByText('Canary Trust'))
    await editForm()
    await waitFor(() => expect(field('Date')).toHaveFocus())
    await userEvent.keyboard('{Escape}')
    await viewForm()
    await userEvent.click(button('Edit'))
    await editForm()
    await userEvent.click(button('Cancel'))
    await viewForm()
    await userEvent.click(button('New'))
    await newForm()
    expect(api.PUT).not.toHaveBeenCalled()
  })

  it('asks before what is typed is lost', async () => {
    const grid = await open()
    await newForm()
    await fill({ Memo: 'CANARY_TYPED' })
    await userEvent.click(within(grid).getByText('Canary Trust'))
    await userEvent.click(await screen.findByRole('button', { name: 'Keep typing' }))
    expect(field('Memo')).toHaveValue('CANARY_TYPED')
    await userEvent.click(within(grid).getByText('Canary Trust'))
    await userEvent.click(await screen.findByRole('button', { name: 'Discard' }))
    await viewForm()
  })

  it('is deleted by the Delete key at the version shown, after asking', async () => {
    const grid = await open()
    grid.focus()
    await userEvent.keyboard('{Delete}')
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    expect(dialog).toHaveTextContent('The cash it moved is deleted with it.')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Delete' }))
    await waitFor(() =>
      expect(api.DELETE).toHaveBeenCalledWith(TXN, {
        params: { path: { uid: 't-1' }, query: { version: 3, confirmReconciled: undefined } },
      }),
    )
  })

  it('is deleted from the editor, which says why when it is refused', async () => {
    refusals = [{ code: 'HOLDING_TOO_SMALL' }]
    const grid = await open()
    await userEvent.dblClick(within(grid).getByText('Canary Trust'))
    await editForm()
    await userEvent.click(button('Delete'))
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await userEvent.click(within(dialog).getByRole('button', { name: 'Delete' }))
    expect(
      await within(dialog).findByText('This would sell or remove more than is held on that day.'),
    ).toBeInTheDocument()
  })

  it('asks before a save changes a reconciled transaction', async () => {
    refusals = [
      {
        code: 'TXN_RECONCILED',
        params: {
          confirm: '42',
          statementOn: '2026-03-31',
          accountUid: 'c-1',
          withoutStatement: '0',
        },
      },
    ]
    const grid = await open()
    await userEvent.dblClick(within(grid).getByText('Canary Trust'))
    await editForm()
    await fill({ Price: '6' })
    await userEvent.click(button('Save'))
    const dialog = await screen.findByRole('dialog', { name: 'Change a reconciled transaction' })
    expect(dialog).toHaveTextContent('for Canary Cash')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Change anyway' }))
    await waitFor(() => expect(api.PUT).toHaveBeenCalledTimes(2))
    expect((api.PUT.mock.calls[1][1] as Init).params?.query?.confirmReconciled).toBe(42)
  })

  it('is read again when it was changed elsewhere', async () => {
    refusals = [{ code: 'STALE' }]
    const grid = await open()
    await userEvent.dblClick(within(grid).getByText('Canary Trust'))
    await editForm()
    await fill({ Memo: 'CANARY_MINE' })
    await userEvent.click(button('Save'))
    txns = [txn('t-1', { memo: 'CANARY_THEIRS', version: 4 })]
    await userEvent.click(await screen.findByRole('button', { name: 'Reload' }))
    await waitFor(() => expect(field('Memo')).toHaveValue('CANARY_THEIRS'))
    await userEvent.click(button('Save'))
    await waitFor(() => expect(api.PUT).toHaveBeenCalledTimes(2))
    expect((api.PUT.mock.calls[1][1] as Init).params?.query?.version).toBe(4)
  })

  it('is only shown when it is one the server does not change, with the reason', async () => {
    txns = [
      txn('t-1', {
        activity: 'transfer_in',
        priceE10: null,
        totalCents: null,
        cash: null,
        transfer: { accountUid: 'i-2', accountName: 'Canary Other', txnUid: 'x-9' },
      }),
    ]
    const grid = await open()
    await userEvent.dblClick(within(grid).getByText('Canary Trust'))
    const form = await viewForm()
    expect(labels(form)).toEqual([
      'Date',
      'Investment',
      'Activity',
      'Transfer from',
      'Memo',
      'Quantity',
    ])
    expect(field('Transfer from')).toHaveValue('Canary Other')
    expect(form).toHaveTextContent('This activity cannot be entered or changed in the app yet.')
    expect(button('Edit')).toBeDisabled()
    grid.focus()
    await userEvent.keyboard('{Delete}{Enter}')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    await viewForm()
  })
})
