import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { FORMAT_SETTINGS_KEY, FormatSettingsProvider } from '../settings/FormatSettings'
import { seedCurrencies, TEST_CURRENCIES } from '../test/currencies'
import { RegisterPage } from '../register/RegisterPage'
import { ReconcilePage } from './ReconcilePage'

// Synthetic data only, with canary strings.
type Call = { method: string; path: string; init: Record<string, unknown> }
type Answer = { data?: unknown; error?: unknown; status?: number }

const calls: Call[] = []

vi.mock('../api/client', () => {
  const call =
    (method: string) =>
    async (path: string, init: Record<string, unknown> = {}) => {
      const c = { method, path, init }
      calls.push(c)
      const a = await answer(c)
      return {
        data: a.data,
        error: a.error,
        response: { ok: a.error === undefined, status: a.status ?? (a.error ? 400 : 200) },
      }
    }
  return {
    api: { GET: call('GET'), POST: call('POST'), PUT: call('PUT'), DELETE: call('DELETE') },
  }
})

const ACCOUNT = 'a-1'

/** The book the fake server holds: one account, its statements and three transactions. */
let kind = 'bank'
let reconciled = 10000
let statements: ReturnType<typeof statement>[] = []
let ticked = new Set<string>()
/** What is offered to pay after a card's statement. */
let offer: { amountCents: number | null; paidCents: number; bill: unknown }
let override: (c: Call) => Answer | Promise<Answer> | undefined = () => undefined
/** What auto-balance finds: the transactions each answer leaves out. */
let auto = { outcome: 'none', complete: true, leftOut: [] as string[][] }

const TXNS: { uid: string; amountCents: number; payeeName: string; postedOn?: string }[] = [
  { uid: 't-1', amountCents: -1000, payeeName: 'Canary Rent' },
  { uid: 't-2', amountCents: -250, payeeName: 'Canary Shop' },
  { uid: 't-3', amountCents: 500, payeeName: 'Canary Pay' },
]

function statement(over: Record<string, unknown> = {}) {
  return {
    uid: 's-1',
    accountUid: ACCOUNT,
    statementOn: '2024-03-31',
    openingBalanceCents: 10000,
    closingBalanceCents: 8750,
    minimumPaymentCents: null as number | null,
    paymentDueOn: null as string | null,
    status: 'open',
    finishedAtMs: null as number | null,
    tickedCount: 0,
    tickedCents: 0,
    differenceCents: 0,
    version: 1,
    ...over,
  }
}

/** An amount as the API client gives it: one past 2^53 - 1 is marked as not read exactly. */
const read = (cents: number) => (Number.isSafeInteger(cents) ? cents : cents * Infinity)

function figures(s: ReturnType<typeof statement>) {
  const sum = TXNS.filter((x) => ticked.has(x.uid)).reduce((n, x) => n + x.amountCents, 0)
  return {
    ...s,
    tickedCount: ticked.size,
    tickedCents: sum,
    differenceCents: read(s.closingBalanceCents - s.openingBalanceCents - sum),
  }
}

function detail(s: ReturnType<typeof statement>) {
  let balance = s.openingBalanceCents
  return {
    statement: figures(s),
    currency: 'USD',
    openingDifferenceCents: s.openingBalanceCents - reconciled,
    fee: null,
    interest: null,
    adjustment: null,
    transactions: TXNS.map((x) => {
      balance += x.amountCents
      return {
        ticked: ticked.has(x.uid),
        transaction: {
          postedOn: '2024-03-10',
          ...x,
          kind: 'standard',
          number: null,
          memo: null,
          clearedState: ticked.has(x.uid) ? 'cleared' : 'uncleared',
          voided: false,
          version: 1,
          runningBalanceCents: balance,
          splitCount: 1,
          categoryPath: ['Canary Food'],
          transfer: null,
        },
      }
    }),
  }
}

async function answer(c: Call): Promise<Answer> {
  const given = await override(c)
  if (given) return given
  const params = c.init.params as { path?: { uid: string } } | undefined
  const body = c.init.body as Record<string, unknown> | undefined
  const key = `${c.method} ${c.path}`
  const account = {
    uid: ACCOUNT,
    name: 'Canary Account',
    kind,
    currency: 'USD',
    closed: false,
    valueOnly: false,
    balanceCents: 0,
    clearedBalanceCents: 0,
    availableCents: 0,
    favourite: false,
    version: 1,
  }
  switch (key) {
    case 'GET /api/accounts':
      return { data: { accounts: [account], groups: [] } }
    case 'GET /api/accounts/{uid}':
      return { data: account }
    case 'GET /api/accounts/{uid}/register':
      return { data: { currency: 'USD', rows: [], prevCursor: null, nextCursor: null } }
    case 'GET /api/classifications':
      return { data: { classifications: [] } }
    case 'GET /api/categories':
      return {
        data: {
          categories: [{ uid: 'c-fees', name: 'Canary Fees', path: ['Canary Fees'] }],
        },
      }
    case 'GET /api/currencies':
      return { data: TEST_CURRENCIES }
    case 'GET /api/payees':
      return { data: { payees: [] } }
    case 'GET /api/accounts/{uid}/statements': {
      const open = statements.find((s) => s.status === 'open')
      return {
        data: {
          accountUid: ACCOUNT,
          currency: 'USD',
          reconciledBalanceCents: reconciled,
          unfinishedUid: open?.uid ?? null,
          statements: statements.map(figures),
        },
      }
    }
    case 'POST /api/accounts/{uid}/statements': {
      const made = statement({ ...body })
      statements = [made, ...statements]
      return { data: detail(made), status: 201 }
    }
  }
  const s = statements.find((x) => x.uid === params?.path?.uid)!
  switch (key) {
    case 'GET /api/statements/{uid}/payment':
      return { data: offer }
    case 'GET /api/statements/{uid}':
      return s ? { data: detail(s) } : { error: { code: 'NOT_FOUND' }, status: 404 }
    case 'PUT /api/statements/{uid}':
      Object.assign(s, body, { version: s.version + 1 })
      return { data: detail(s) }
    case 'POST /api/statements/{uid}/ticks': {
      const { tick, untick } = body as { tick: string[]; untick: string[] }
      tick.forEach((u) => ticked.add(u))
      untick.forEach((u) => ticked.delete(u))
      s.version += 1
      return {
        data: {
          statement: figures(s),
          transactions: [...tick, ...untick].map((u) => ({
            uid: u,
            ticked: ticked.has(u),
            clearedState: ticked.has(u) ? 'cleared' : 'uncleared',
            version: 2,
          })),
        },
      }
    }
    case 'POST /api/statements/{uid}/auto-balance': {
      if (auto.outcome === 'ticked') {
        const listed = TXNS.filter((x) => (x.postedOn ?? '2024-03-10') <= s.statementOn)
        ticked = new Set(listed.map((x) => x.uid).filter((u) => !auto.leftOut[0].includes(u)))
        s.version += 1
      }
      return {
        data: {
          outcome: auto.outcome,
          complete: auto.complete,
          answers: auto.leftOut.map((leftOut) => ({ leftOut })),
          detail: detail(s),
        },
      }
    }
    case 'POST /api/statements/{uid}/finish':
      Object.assign(s, { status: 'done', version: s.version + 1 })
      reconciled = s.closingBalanceCents
      return { data: detail(s) }
    case 'POST /api/statements/{uid}/adjustment':
      s.version += 1
      return { data: detail(s) }
    case 'DELETE /api/statements/{uid}':
      statements = statements.filter((x) => x !== s)
      return { status: 204 }
  }
  return { data: {} }
}

// jsdom does no layout: the grid needs a height to show rows.
const originals: Record<string, PropertyDescriptor | undefined> = {}
beforeAll(() => {
  for (const prop of ['clientHeight', 'scrollHeight']) {
    originals[prop] = Object.getOwnPropertyDescriptor(HTMLElement.prototype, prop)
  }
  Object.defineProperty(HTMLElement.prototype, 'clientHeight', {
    configurable: true,
    get: () => 640,
  })
  Object.defineProperty(HTMLElement.prototype, 'scrollHeight', {
    configurable: true,
    get(this: HTMLElement) {
      const body = this.querySelector<HTMLElement>(':scope > [role="rowgroup"]')
      return body ? 36 + parseFloat(body.style.height || '0') : 0
    },
  })
  Element.prototype.scrollTo ??= function () {}
})
afterAll(() => {
  for (const prop of ['clientHeight', 'scrollHeight']) {
    const original = originals[prop]
    if (original) Object.defineProperty(HTMLElement.prototype, prop, original)
    else delete (HTMLElement.prototype as unknown as Record<string, unknown>)[prop]
  }
})

beforeEach(() => {
  calls.length = 0
  kind = 'bank'
  reconciled = 10000
  statements = []
  ticked = new Set()
  override = () => undefined
  offer = { amountCents: 8750, paidCents: 0, bill: null }
  auto = { outcome: 'none', complete: true, leftOut: [] }
  TXNS.length = 3
})

function show(path = `/accounts/${ACCOUNT}/reconcile`) {
  const client = createQueryClient()
  seedCurrencies(client)
  client.setQueryData(FORMAT_SETTINGS_KEY, { locale: 'en-US' })
  const view = render(
    <I18nextProvider i18n={createI18n('en')}>
      <QueryClientProvider client={client}>
        <MantineProvider>
          <FormatSettingsProvider>
            <MemoryRouter initialEntries={[path]}>
              <Routes>
                <Route path="accounts/:uid" element={<RegisterPage />} />
                <Route path="accounts/:uid/reconcile" element={<ReconcilePage />} />
              </Routes>
            </MemoryRouter>
          </FormatSettingsProvider>
        </MantineProvider>
      </QueryClientProvider>
    </I18nextProvider>,
  )
  return { client, view }
}

const sent = (method: string, path: string) =>
  calls.filter((c) => c.method === method && c.path === path)

const field = (name: string) => screen.getByLabelText(name, { selector: 'input' })

/** The first screen, once read. */
async function details() {
  return screen.findByRole('form', { name: 'Statement details' })
}

/** Starts from an unfinished statement and goes on to its ticks. */
async function toTicks(user: ReturnType<typeof userEvent.setup>) {
  await details()
  await user.click(screen.getByRole('button', { name: 'Continue' }))
  return screen.findByRole('grid', { name: 'Register' })
}

const difference = () => screen.getByRole('status', { name: 'Difference' })
const box = (payee: string) => screen.getByRole('checkbox', { name: new RegExp(payee) })

describe('starting a reconciliation', () => {
  it('uses balance words on the balancing page', async () => {
    show()
    expect(
      await screen.findByRole('heading', { name: 'Balance Canary Account' }),
    ).toBeInTheDocument()
  })

  it('offers balance and edit icons in the register of a balanceable account', async () => {
    show(`/accounts/${ACCOUNT}`)
    expect(await screen.findByRole('link', { name: 'Balance Canary Account' })).toHaveAttribute(
      'href',
      `/accounts/${ACCOUNT}/reconcile`,
    )
    expect(screen.getByRole('link', { name: 'Edit Canary Account' })).toHaveAttribute(
      'href',
      `/accounts/${ACCOUNT}/edit`,
    )
  })

  it('is not offered in an investment account', async () => {
    kind = 'investment'
    show(`/accounts/${ACCOUNT}`)
    await screen.findByRole('link', { name: 'Edit Canary Account' })
    expect(screen.queryByRole('link', { name: 'Balance Canary Account' })).toBeNull()
  })

  it('offers the reconciled balance as the opening balance, and says by how much another differs', async () => {
    const user = userEvent.setup()
    show()
    await details()
    expect(field('Opening balance')).toHaveValue('100.00')
    expect(screen.queryByText(/differs from the reconciled balance/)).toBeNull()
    await user.clear(field('Opening balance'))
    await user.type(field('Opening balance'), '90.00')
    expect(
      screen.getByText(/differs from the reconciled balance of \$100.00 by \$10.00/),
    ).toBeInTheDocument()
  })

  it('sends a card’s balances with the ledger’s sign, and its minimum payment', async () => {
    kind = 'credit_card'
    reconciled = -10000
    const user = userEvent.setup()
    show()
    await details()
    expect(field('Opening balance')).toHaveValue('100.00')
    await user.type(field('Closing balance'), '125.00')
    await user.type(field('Minimum payment'), '30.00')
    await user.type(screen.getByLabelText('Payment due date'), '2024-04-20')
    const [fee, interest] = screen.getAllByLabelText('Amount', { selector: 'input' })
    await user.type(fee, '5.00')
    await user.type(interest, '2.00')
    await user.click(screen.getByRole('button', { name: 'Continue' }))
    await screen.findByRole('grid', { name: 'Register' })
    expect(sent('POST', '/api/accounts/{uid}/statements')[0].init.body).toMatchObject({
      openingBalanceCents: -10000,
      closingBalanceCents: -12500,
      minimumPaymentCents: 3000,
      paymentDueOn: '2024-04-20',
      currencyCode: 'USD',
      fee: { amountCents: -500, categoryUid: null },
      interest: { amountCents: -200, categoryUid: null },
    })
  })

  it('takes a bank’s interest as earned, and has no card fields', async () => {
    const user = userEvent.setup()
    show()
    await details()
    expect(screen.queryByLabelText('Minimum payment')).toBeNull()
    await user.type(field('Closing balance'), '87.50')
    const interest = within(screen.getByRole('group', { name: 'Interest earned' }))
    await user.type(interest.getByLabelText('Amount'), '1.25')
    await user.click(screen.getByRole('button', { name: 'Continue' }))
    await screen.findByRole('grid', { name: 'Register' })
    expect(sent('POST', '/api/accounts/{uid}/statements')[0].init.body).toMatchObject({
      interest: { amountCents: 125 },
      fee: null,
      minimumPaymentCents: null,
    })
  })

  it('names the field that is not an amount, and sends nothing', async () => {
    const user = userEvent.setup()
    show()
    await details()
    await user.click(screen.getByRole('button', { name: 'Continue' }))
    expect(screen.getByText('Closing balance is not a valid amount.')).toBeInTheDocument()
    expect(sent('POST', '/api/accounts/{uid}/statements')).toHaveLength(0)
  })

  it('fills in an unfinished statement and keeps its ticks', async () => {
    statements = [statement()]
    ticked = new Set(['t-1'])
    const user = userEvent.setup()
    show()
    await details()
    expect(field('Closing balance')).toHaveValue('87.50')
    await toTicks(user)
    expect(box('Canary Rent')).toBeChecked()
    expect(box('Canary Shop')).not.toBeChecked()
    expect(sent('PUT', '/api/statements/{uid}')).toHaveLength(1)
  })
})

describe('ticking off', () => {
  beforeEach(() => {
    statements = [statement()]
  })

  it('ticks by a click on C and unticks by another, with the difference in view', async () => {
    const user = userEvent.setup()
    show()
    await toTicks(user)
    expect(difference()).toHaveTextContent('-$12.50')
    await user.click(box('Canary Rent'))
    await waitFor(() => expect(difference()).toHaveTextContent('-$2.50'))
    await user.click(box('Canary Rent'))
    await waitFor(() => expect(difference()).toHaveTextContent('-$12.50'))
    expect(sent('POST', '/api/statements/{uid}/ticks').map((c) => c.init.body)).toEqual([
      { tick: ['t-1'], untick: [] },
      { tick: [], untick: ['t-1'] },
    ])
  })

  // Issue 629: the register's columns, with the box in place of C.
  it.each([
    ['bank', ['Number', 'Date', 'Payee', 'Payment', 'Deposit', 'Balance']],
    ['credit_card', ['Number', 'Date', 'Payee', 'Charge', 'Credit', 'Balance']],
    ['loan', ['Date', 'Payment number', 'Payee', 'Payment', 'Principal', 'Balance']],
  ])('lists a %s account’s transactions as its page does', async (of, names) => {
    kind = of
    const user = userEvent.setup()
    show()
    const grid = await toTicks(user)
    expect(
      within(grid)
        .getAllByRole('columnheader')
        .map((h) => h.getAttribute('aria-label')),
    ).toEqual(['Cleared', ...names])
    expect(within(grid).getAllByRole('checkbox')).toHaveLength(TXNS.length)
  })

  it('names a transfer without a payee, on its box too', async () => {
    override = (c) => {
      if (c.method !== 'GET' || c.path !== '/api/statements/{uid}') return undefined
      const read = detail(statements[0])
      const [first] = read.transactions
      const transfer = { accountUid: 'a-2', accountName: 'Canary Saver', txnUid: 't-x' }
      Object.assign(first.transaction, { payeeName: null, transfer })
      return { data: read }
    }
    const user = userEvent.setup()
    show()
    const grid = await toTicks(user)
    expect(within(grid).getByText('Transfer to Canary Saver')).toBeInTheDocument()
    expect(box('Transfer to Canary Saver')).not.toBeChecked()
  })

  it('ticks the selected row with Space, without opening it', async () => {
    const user = userEvent.setup()
    show()
    const grid = await toTicks(user)
    grid.focus()
    await user.keyboard(' ')
    await waitFor(() => expect(box('Canary Rent')).toBeChecked())
    await user.keyboard('{ArrowDown} ')
    await waitFor(() => expect(box('Canary Shop')).toBeChecked())
    await waitFor(() => expect(difference()).toHaveTextContent('$0.00'))
  })

  it('sends clicks made while a tick is under way together, with the version answered', async () => {
    let release = () => {}
    const held = new Promise<void>((r) => (release = r))
    let first = true
    override = (c) => {
      if (c.path !== '/api/statements/{uid}/ticks' || !first) return undefined
      first = false
      return held.then(() => {
        override = () => undefined
        return answer(c)
      })
    }
    const user = userEvent.setup()
    show()
    await toTicks(user)
    await user.click(box('Canary Rent'))
    await user.click(box('Canary Shop'))
    await user.click(box('Canary Pay'))
    // Shown at once, and the statement cannot be finished until they are saved.
    expect(box('Canary Pay')).toBeChecked()
    expect(screen.getByRole('button', { name: 'Finish' })).toBeDisabled()
    release()
    await waitFor(() => expect(difference()).toHaveTextContent('-$5.00'))
    const posts = sent('POST', '/api/statements/{uid}/ticks')
    expect(posts.at(-1)!.init.body).toEqual({ tick: ['t-2', 't-3'], untick: [] })
    const version = (c: Call) => (c.init.params as { query: { version: number } }).query.version
    expect(version(posts.at(-1)!)).toBe(version(posts.at(-2)!) + 1)
  })

  it('finishes only at zero, then lists the statement', async () => {
    const user = userEvent.setup()
    const { client } = show()
    client.setQueryData(['bills'], [])
    client.setQueryData(['forecast'], { lines: [] })
    await toTicks(user)
    expect(screen.getByRole('button', { name: 'Finish' })).toBeDisabled()
    await user.click(box('Canary Rent'))
    await user.click(box('Canary Shop'))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Finish' })).toBeEnabled())
    expect(screen.queryByRole('button', { name: 'Enter adjustment' })).toBeNull()
    client.setQueryData(['bills'], [])
    client.setQueryData(['forecast'], { lines: [] })
    await user.click(screen.getByRole('button', { name: 'Finish' }))
    expect(await screen.findByText('The statement is finished.')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Undo' })).toBeInTheDocument()
    expect(field('Opening balance')).toHaveValue('87.50')
    await waitFor(() => {
      expect(client.getQueryState(['bills'])?.isInvalidated).toBe(true)
      expect(client.getQueryState(['forecast'])?.isInvalidated).toBe(true)
    })
  })

  it('enters an adjustment in the category picked', async () => {
    const user = userEvent.setup()
    show()
    await toTicks(user)
    await user.click(screen.getByRole('button', { name: 'Enter adjustment' }))
    const dialog = await screen.findByRole('dialog', { name: 'Enter an adjustment' })
    expect(within(dialog).getByText(/of -\$12.50 on 3\/31\/24/)).toBeInTheDocument()
    expect(within(dialog).getByRole('button', { name: 'Enter' })).toBeDisabled()
    await user.type(within(dialog).getByLabelText('Category', { selector: 'input' }), 'Canary')
    await user.click(await screen.findByText('Canary Fees'))
    await user.click(within(dialog).getByRole('button', { name: 'Enter' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(sent('POST', '/api/statements/{uid}/adjustment')[0].init.body).toEqual({
      categoryUid: 'c-fees',
    })
  })

  it('postpones back to the register, leaving the statement', async () => {
    const user = userEvent.setup()
    show()
    await toTicks(user)
    await user.click(screen.getByRole('button', { name: 'Postpone' }))
    expect(await screen.findByRole('link', { name: 'Balance Canary Account' })).toBeInTheDocument()
    expect(sent('DELETE', '/api/statements/{uid}')).toHaveLength(0)
  })

  it('asks before discarding, saying what that does', async () => {
    const user = userEvent.setup()
    show()
    await toTicks(user)
    await user.click(screen.getByRole('button', { name: 'Discard' }))
    const dialog = await screen.findByRole('dialog', {
      name: 'Discard the unfinished statement',
    })
    expect(within(dialog).getByText(/are deleted. Other changes stay./)).toBeInTheDocument()
    expect(sent('DELETE', '/api/statements/{uid}')).toHaveLength(0)
    await user.click(within(dialog).getByRole('button', { name: 'Discard statement' }))
    await details()
    expect(field('Closing balance')).toHaveValue('')
    expect(sent('DELETE', '/api/statements/{uid}')).toHaveLength(1)
  })

  it('opens a row in the register’s entry form', async () => {
    const user = userEvent.setup()
    override = (c) =>
      c.path === '/api/transactions/{uid}'
        ? { error: { code: 'NOT_FOUND' }, status: 404 }
        : undefined
    show()
    const grid = await toTicks(user)
    expect(screen.getByRole('form', { name: 'New transaction' })).toBeInTheDocument()
    grid.focus()
    await user.keyboard('{Enter}')
    await waitFor(() => expect(sent('GET', '/api/transactions/{uid}')).toHaveLength(1))
  })

  it('enters a card’s transactions by type, and shows the row selected or ticked', async () => {
    kind = 'credit_card'
    const user = userEvent.setup()
    show()
    const grid = await toTicks(user)
    const form = await screen.findByRole('form', { name: 'New transaction' })
    expect(within(form).getByRole('radio', { name: 'Charge' })).toBeChecked()
    expect(within(form).getByLabelText('Date')).toHaveValue('2024-03-31')

    await user.click(within(grid).getByText('Canary Pay'))
    const shown = await screen.findByRole('form', { name: 'Selected transaction' })
    expect(within(shown).getByRole('radio', { name: 'Credit' })).toBeChecked()
    await user.click(within(grid).getByRole('checkbox', { name: /Canary Rent/ }))
    expect(within(shown).getByLabelText('Payee')).toHaveValue('Canary Rent')

    // What is typed is not in the way of ticking.
    await user.click(within(shown).getByRole('button', { name: 'New' }))
    const memo = within(await screen.findByRole('form', { name: 'New transaction' }))
    await user.type(memo.getByLabelText('Memo'), 'Canary typed')
    await user.click(within(grid).getByRole('checkbox', { name: /Canary Shop/ }))
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(memo.getByLabelText('Memo')).toHaveValue('Canary typed')
  })

  it('reads the statement again after a tick is refused', async () => {
    override = (c) =>
      c.path === '/api/statements/{uid}/ticks'
        ? { error: { code: 'STALE' }, status: 409 }
        : undefined
    const user = userEvent.setup()
    show()
    await toTicks(user)
    const reads = sent('GET', '/api/statements/{uid}').length
    await user.click(box('Canary Rent'))
    expect(await screen.findByText(/was changed elsewhere/)).toBeInTheDocument()
    expect(box('Canary Rent')).not.toBeChecked()
    expect(sent('GET', '/api/statements/{uid}').length).toBeGreaterThan(reads)
  })
})

describe('a statement whose difference is past what is read exactly', () => {
  const most = Number.MAX_SAFE_INTEGER

  beforeEach(() => {
    statements = [statement({ openingBalanceCents: -2000, closingBalanceCents: most })]
  })

  it('takes ticks, those waiting for an answer too, and can only not be finished', async () => {
    let release = () => {}
    const held = new Promise<void>((r) => (release = r))
    override = (c) => {
      if (c.path !== '/api/statements/{uid}/ticks') return undefined
      override = () => undefined
      return held.then(() => answer(c))
    }
    const user = userEvent.setup()
    show()
    await toTicks(user)
    expect(difference()).toHaveTextContent('>$90,071,992,547,409.91')
    await user.click(box('Canary Rent'))
    await user.click(box('Canary Shop'))
    release()
    await waitFor(() => expect(sent('POST', '/api/statements/{uid}/ticks')).toHaveLength(2))
    const [first, second] = sent('POST', '/api/statements/{uid}/ticks')
    expect(second.init.body).toEqual({ tick: ['t-2'], untick: [] })
    const version = (c: Call) => (c.init.params as { query: { version: number } }).query.version
    expect(version(second)).toBe(version(first) + 1)
    await waitFor(() => expect(box('Canary Shop')).toBeChecked())
    expect(screen.getByRole('button', { name: 'Finish' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Enter adjustment' })).toBeDisabled()
  })

  it('can have its adjustment replaced, as what it becomes is worked out without the old one', async () => {
    statements = [statement({ openingBalanceCents: 0, closingBalanceCents: 200 })]
    TXNS.push({ uid: 't-4', amountCents: -most, payeeName: 'Canary Adjustment' })
    ticked = new Set(['t-4'])
    override = (c) => {
      if (c.method !== 'GET' || c.path !== '/api/statements/{uid}') return undefined
      const adjustment = { transactionUid: 't-4', amountCents: -most, ticked: true }
      return { data: { ...detail(statements[0]), adjustment } }
    }
    const user = userEvent.setup()
    show()
    await toTicks(user)
    expect(difference()).toHaveTextContent('>$90,071,992,547,409.91')
    await user.click(screen.getByRole('button', { name: 'Enter adjustment' }))
    const dialog = await screen.findByRole('dialog', { name: 'Enter an adjustment' })
    expect(
      within(dialog).getByText(/Changes the adjustment entered before to \$2.00/),
    ).toBeInTheDocument()
  })

  it('can have its details put right', async () => {
    const user = userEvent.setup()
    show()
    await details()
    await user.clear(field('Closing balance'))
    await user.type(field('Closing balance'), '87.50')
    await toTicks(user)
    expect(difference()).toHaveTextContent('$107.50')
    expect(screen.getByRole('button', { name: 'Enter adjustment' })).toBeEnabled()
  })

  it('can be discarded', async () => {
    const user = userEvent.setup()
    show()
    await toTicks(user)
    await user.click(screen.getByRole('button', { name: 'Discard' }))
    const dialog = await screen.findByRole('dialog')
    await user.click(within(dialog).getByRole('button', { name: 'Discard statement' }))
    await details()
    expect(field('Closing balance')).toHaveValue('')
    expect(statements).toHaveLength(0)
  })
})

describe('after something changed elsewhere', () => {
  it('reads the statement again when finishing is refused, so that trying again works', async () => {
    statements = [statement({ closingBalanceCents: 10000 })]
    let refuse = true
    override = (c) => {
      if (c.path !== '/api/statements/{uid}/finish' || !refuse) return undefined
      refuse = false
      statements[0].version = 9
      return { error: { code: 'STALE' }, status: 409 }
    }
    const user = userEvent.setup()
    show()
    await toTicks(user)
    await user.click(screen.getByRole('button', { name: 'Finish' }))
    expect(await screen.findByText(/was changed elsewhere/)).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Finish' }))
    expect(await screen.findByText('The statement is finished.')).toBeInTheDocument()
    expect(sent('POST', '/api/statements/{uid}/finish')[1].init.params).toMatchObject({
      query: { version: 9 },
    })
  })

  it('Reload fills the form from a fresh read, at its version', async () => {
    statements = [statement()]
    let refuse = true
    override = (c) => {
      if (c.method !== 'PUT' || !refuse) return undefined
      refuse = false
      Object.assign(statements[0], { version: 9, closingBalanceCents: 1200 })
      return { error: { code: 'STALE' }, status: 409 }
    }
    const user = userEvent.setup()
    show()
    await details()
    await user.click(screen.getByRole('button', { name: 'Continue' }))
    await user.click(await screen.findByRole('button', { name: 'Reload' }))
    await waitFor(() => expect(field('Closing balance')).toHaveValue('12.00'))
    await toTicks(user)
    expect(sent('PUT', '/api/statements/{uid}')[1].init.params).toMatchObject({
      query: { version: 9 },
    })
  })

  it('still sends the ticks waiting when the screen is left', async () => {
    statements = [statement()]
    let release = () => {}
    const held = new Promise<void>((r) => (release = r))
    override = (c) => {
      if (c.path !== '/api/statements/{uid}/ticks') return undefined
      override = () => undefined
      return held.then(() => answer(c))
    }
    const user = userEvent.setup()
    show()
    await toTicks(user)
    await user.click(box('Canary Rent'))
    await user.click(box('Canary Shop'))
    await user.click(screen.getByRole('button', { name: 'Postpone' }))
    await screen.findByRole('link', { name: 'Balance Canary Account' })
    release()
    await waitFor(() => expect(sent('POST', '/api/statements/{uid}/ticks')).toHaveLength(2))
    expect(sent('POST', '/api/statements/{uid}/ticks')[1].init.params).toMatchObject({
      query: { version: 3 },
    })
  })

  it('says what entering the adjustment again changes it to', async () => {
    statements = [statement()]
    ticked = new Set(['t-1'])
    override = (c) => {
      if (c.method !== 'GET' || c.path !== '/api/statements/{uid}') return undefined
      return {
        data: {
          ...detail(statements[0]),
          adjustment: {
            transactionUid: 't-1',
            amountCents: -1000,
            postedOn: '2024-03-31',
            categoryUid: 'c-fees',
            categoryPath: ['Canary Fees'],
            ticked: true,
          },
        },
      }
    }
    const user = userEvent.setup()
    show()
    await toTicks(user)
    await user.click(screen.getByRole('button', { name: 'Enter adjustment' }))
    const dialog = await screen.findByRole('dialog', { name: 'Enter an adjustment' })
    expect(
      within(dialog).getByText(/Changes the adjustment entered before to -\$12.50/),
    ).toBeInTheDocument()
    expect(within(dialog).getByLabelText('Category', { selector: 'input' })).toHaveValue(
      'Canary Fees',
    )
  })
})

describe('finished statements', () => {
  it('offers the reconciled balance as it is after an undo', async () => {
    statements = [statement({ status: 'done', closingBalanceCents: 8750 })]
    reconciled = 8750
    override = (c) => {
      if (c.method === 'DELETE') reconciled = 10000
      return undefined
    }
    const user = userEvent.setup()
    show()
    await details()
    expect(field('Opening balance')).toHaveValue('87.50')
    await user.click(screen.getByRole('button', { name: 'Undo' }))
    await user.click(await screen.findByRole('button', { name: 'Undo statement' }))
    await waitFor(() => expect(field('Opening balance')).toHaveValue('100.00'))
  })

  it('asks before undoing the latest, the only one that can be', async () => {
    statements = [
      statement({ uid: 's-2', status: 'done' }),
      statement({ uid: 's-1', status: 'done', statementOn: '2024-02-29' }),
    ]
    const user = userEvent.setup()
    show()
    await details()
    expect(screen.getAllByRole('button', { name: 'Undo' })).toHaveLength(1)
    await user.click(screen.getByRole('button', { name: 'Undo' }))
    const dialog = await screen.findByRole('dialog', { name: 'Undo the finished statement' })
    expect(within(dialog).getByText(/3\/31\/24/)).toBeInTheDocument()
    await user.click(within(dialog).getByRole('button', { name: 'Undo statement' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(sent('DELETE', '/api/statements/{uid}')[0].init.params).toMatchObject({
      path: { uid: 's-2' },
    })
  })
})

describe('auto-balance', () => {
  const SHOP = '3/10/24 Canary Shop -$2.50'
  const PAY = '3/10/24 Canary Pay $5.00'
  const TWIN = '3/31/24 Canary Twin -$2.50'
  const leftOut = ', left out by auto-balance'

  const button = () => screen.getByRole('button', { name: 'Auto-balance' })
  const named = (name: string) => screen.getByRole('checkbox', { name })
  const row = (payee: string) => box(payee).closest('[role="row"]')
  const ticks = () => sent('POST', '/api/statements/{uid}/ticks')

  beforeEach(() => {
    statements = [statement()]
  })

  async function run() {
    const user = userEvent.setup()
    show()
    await toTicks(user)
    await user.click(button())
    return user
  }

  it('is offered only while there is a difference, and not while a tick is being saved', async () => {
    let release = () => {}
    const held = new Promise<void>((r) => (release = r))
    override = (c) => {
      if (c.path !== '/api/statements/{uid}/ticks') return undefined
      override = () => undefined
      return held.then(() => answer(c))
    }
    ticked = new Set(['t-1'])
    const user = userEvent.setup()
    show()
    await toTicks(user)
    expect(button()).toBeEnabled()
    await user.click(box('Canary Shop'))
    expect(button()).toBeDisabled()
    release()
    await waitFor(() => expect(difference()).toHaveTextContent('$0.00'))
    expect(screen.queryByRole('button', { name: 'Auto-balance' })).toBeNull()
  })

  it('shows the ticks of the one answer and marks what it left out, which can still be ticked', async () => {
    auto = { outcome: 'ticked', complete: true, leftOut: [['t-3']] }
    const user = await run()
    expect(
      await screen.findByText('Left 1 transaction unticked and highlighted in the list.'),
    ).toBeInTheDocument()
    expect(sent('POST', '/api/statements/{uid}/auto-balance')[0].init.params).toMatchObject({
      path: { uid: 's-1' },
      query: { version: 2 },
    })
    expect(box('Canary Rent')).toBeChecked()
    expect(box('Canary Shop')).toBeChecked()
    expect(difference()).toHaveTextContent('$0.00')
    expect(named(`Tick ${PAY}${leftOut}`)).not.toBeChecked()
    expect(row('Canary Pay')).toHaveAttribute('data-left-out')
    expect(row('Canary Rent')).not.toHaveAttribute('data-left-out')
    expect(ticks()).toHaveLength(0)

    await user.click(box('Canary Pay'))
    await waitFor(() => expect(named(`Tick ${PAY}`)).toBeChecked())
    expect(ticks()[0].init.body).toEqual({ tick: ['t-3'], untick: [] })
  })

  it('says when everything up to the statement date was ticked', async () => {
    statements = [statement({ closingBalanceCents: 9250 })]
    auto = { outcome: 'ticked', complete: true, leftOut: [[]] }
    await run()
    expect(
      await screen.findByText('Ticked everything up to the statement date.'),
    ).toBeInTheDocument()
    for (const payee of ['Canary Rent', 'Canary Shop', 'Canary Pay']) {
      expect(box(payee)).toBeChecked()
      expect(row(payee)).not.toHaveAttribute('data-left-out')
    }
  })

  it('offers several answers and ticks only the one picked, up to the statement date', async () => {
    TXNS.push(
      { uid: 't-4', amountCents: -250, payeeName: 'Canary Twin', postedOn: '2024-03-31' },
      { uid: 't-5', amountCents: -999, payeeName: 'Canary Later', postedOn: '2024-04-01' },
    )
    ticked = new Set(['t-2'])
    auto = {
      outcome: 'choose',
      complete: true,
      leftOut: [
        ['t-3', 't-4'],
        ['t-2', 't-3'],
      ],
    }
    const user = await run()
    expect(await screen.findByText('Several answers fit. Pick one to tick it.')).toBeInTheDocument()
    expect(screen.queryByText(/cut short/)).toBeNull()
    const first = screen.getByRole('button', { name: `Leave out ${PAY}; ${TWIN}` })
    const second = screen.getByRole('button', { name: `Leave out ${SHOP}; ${PAY}` })
    expect(first).toHaveAttribute('aria-pressed', 'false')
    expect(second).toHaveAttribute('aria-pressed', 'false')
    expect(ticks()).toHaveLength(0)

    await user.click(second)
    await waitFor(() => expect(difference()).toHaveTextContent('$0.00'))
    expect(ticks()).toHaveLength(1)
    const body = ticks()[0].init.body as { tick: string[]; untick: string[] }
    expect([...body.tick].sort()).toEqual(['t-1', 't-4'])
    expect(body.untick).toEqual(['t-2'])
    expect(second).toHaveAttribute('aria-pressed', 'true')
    expect(first).toHaveAttribute('aria-pressed', 'false')
    expect(named(`Tick ${SHOP}${leftOut}`)).not.toBeChecked()
    expect(named(`Tick ${PAY}${leftOut}`)).not.toBeChecked()
    expect(row('Canary Later')).not.toHaveAttribute('data-left-out')
    expect(box('Canary Later')).not.toBeChecked()
  })

  it('offers a single answer of a search cut short, without ticking it', async () => {
    auto = { outcome: 'choose', complete: false, leftOut: [['t-3']] }
    await run()
    expect(await screen.findByText('One answer was found. Pick it to tick it.')).toBeInTheDocument()
    expect(
      screen.getByText(/The search was cut short, so there may be other answers\./),
    ).toBeInTheDocument()
    expect(screen.getByRole('button', { name: `Leave out ${PAY}` })).toBeInTheDocument()
    expect(box('Canary Rent')).not.toBeChecked()
    expect(ticks()).toHaveLength(0)
  })

  it.each([
    [true, 'Nothing fits, so no tick was changed. Tick by hand.'],
    [
      false,
      'The search was cut short without finding an answer, so no tick was changed. Tick by hand.',
    ],
  ])(
    'says that no tick was changed when nothing is found (complete: %s)',
    async (complete, text) => {
      ticked = new Set(['t-1'])
      auto = { outcome: 'none', complete, leftOut: [] }
      await run()
      expect(await screen.findByText(text)).toBeInTheDocument()
      expect(box('Canary Rent')).toBeChecked()
      expect(box('Canary Shop')).not.toBeChecked()
      expect(ticks()).toHaveLength(0)
    },
  )

  it('drops the answers once the statement’s figures have changed', async () => {
    auto = { outcome: 'choose', complete: true, leftOut: [['t-3'], ['t-2']] }
    const user = await run()
    await screen.findByText('Several answers fit. Pick one to tick it.')
    // Changed in another window: the next write is refused and the statement read again.
    statements[0].closingBalanceCents = 9999
    override = (c) =>
      c.path === '/api/statements/{uid}/ticks'
        ? { error: { code: 'STALE' }, status: 409 }
        : undefined
    await user.click(box('Canary Rent'))
    await waitFor(() =>
      expect(screen.queryByText('Several answers fit. Pick one to tick it.')).toBeNull(),
    )
    expect(screen.queryByRole('button', { name: /^Leave out/ })).toBeNull()
  })

  it('reads the statement again when it is refused as stale', async () => {
    override = (c) =>
      c.path === '/api/statements/{uid}/auto-balance'
        ? { error: { code: 'STALE' }, status: 409 }
        : undefined
    const user = userEvent.setup()
    show()
    await toTicks(user)
    const reads = sent('GET', '/api/statements/{uid}').length
    await user.click(button())
    expect(await screen.findByText(/was changed elsewhere/)).toBeInTheDocument()
    await waitFor(() => expect(sent('GET', '/api/statements/{uid}').length).toBeGreaterThan(reads))
  })
})

describe('paying a card', () => {
  const BILL = {
    scheduleUid: 'sch-1',
    occurrenceOn: '2024-04-20',
    dueOn: '2024-04-20',
    overdue: false,
    accountUid: 'a-2',
    accountName: 'Canary Savings',
    currency: 'USD',
    payeeName: 'Canary Card Co',
    amountCents: -99,
    linesMatch: true,
    version: 7,
    lines: [{ lineNo: 0, amountCents: -99, transferAccountUid: ACCOUNT }],
  }

  /** Finishes a statement of a card. */
  async function finish(user: ReturnType<typeof userEvent.setup>) {
    kind = 'credit_card'
    reconciled = -10000
    override = (c) =>
      c.method === 'GET' && c.path === '/api/accounts'
        ? {
            data: {
              accounts: [
                { uid: ACCOUNT, name: 'Canary Card', kind, currency: 'USD', closed: false },
                {
                  uid: 'a-2',
                  name: 'Canary Savings',
                  kind: 'bank',
                  currency: 'USD',
                  closed: false,
                },
              ],
              groups: [],
            },
          }
        : undefined
    statements = [statement({ openingBalanceCents: -10000, closingBalanceCents: -10750 })]
    ticked = new Set(['t-1', 't-2', 't-3'])
    show()
    await toTicks(user)
    await user.click(screen.getByRole('button', { name: 'Finish' }))
    await screen.findByText('The statement is finished.')
  }

  it('is not offered for an account that is not a card', async () => {
    const user = userEvent.setup()
    statements = [statement()]
    show()
    await toTicks(user)
    await user.click(box('Canary Rent'))
    await user.click(box('Canary Shop'))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Finish' })).toBeEnabled())
    await user.click(screen.getByRole('button', { name: 'Finish' }))
    await screen.findByText('The statement is finished.')
    expect(screen.queryByText('Pay this card?')).toBeNull()
    expect(sent('GET', '/api/statements/{uid}/payment')).toHaveLength(0)
  })

  it('does nothing when paid later', async () => {
    const user = userEvent.setup()
    await finish(user)
    await user.click(await screen.findByRole('button', { name: 'Pay later' }))
    expect(screen.queryByRole('button', { name: 'Pay now' })).toBeNull()
    expect(sent('POST', '/api/bills/{uid}/enter')).toHaveLength(0)
    expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(0)
  })

  it('says when nothing is left to pay', async () => {
    offer.amountCents = 0
    const user = userEvent.setup()
    await finish(user)
    expect(await screen.findByText(/Nothing is left to pay/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Pay now' })).toBeNull()
  })

  it('enters the bill that pays the card with what was reviewed', async () => {
    offer.bill = BILL
    const user = userEvent.setup()
    await finish(user)
    await user.click(await screen.findByRole('button', { name: 'Pay now' }))
    const dialog = await screen.findByRole('dialog', { name: 'Pay this card?' })
    expect(within(dialog).getByText('From: Canary Savings')).toBeInTheDocument()
    const amount = within(dialog).getByLabelText('Amount', { selector: 'input' })
    expect(amount).toHaveValue('87.50')
    expect(sent('POST', '/api/bills/{uid}/enter')).toHaveLength(0)
    await user.clear(amount)
    await user.type(amount, '50')
    await user.click(within(dialog).getByRole('button', { name: 'Record payment' }))
    expect(await screen.findByText('The payment is recorded.')).toBeInTheDocument()
    expect(sent('POST', '/api/bills/{uid}/enter')[0].init.body).toEqual({
      occurrenceOn: '2024-04-20',
      version: 7,
      postedOn: '2024-04-20',
      cardAccountUid: ACCOUNT,
      cardAmountCents: 5000,
    })
  })

  it('opens a filled in transfer when no bill pays the card, the amount left to type', async () => {
    offer.amountCents = null
    const user = userEvent.setup()
    await finish(user)
    await user.click(await screen.findByRole('button', { name: 'Pay now' }))
    const dialog = await screen.findByRole('dialog', { name: 'Pay this card?' })
    const amount = within(dialog).getByLabelText('Amount', { selector: 'input' })
    expect(amount).toHaveValue('')
    const record = within(dialog).getByRole('button', { name: 'Record payment' })
    expect(record).toBeDisabled()
    await user.selectOptions(within(dialog).getByLabelText('From account'), 'a-2')
    await user.click(record)
    expect(within(dialog).getByRole('alert')).toBeInTheDocument()
    await user.type(amount, '12.34')
    await user.click(record)
    expect(await screen.findByText('The payment is recorded.')).toBeInTheDocument()
    const post = sent('POST', '/api/accounts/{uid}/transactions')[0]
    expect(post.init).toMatchObject({
      params: { path: { uid: 'a-2' } },
      body: {
        amountCents: -1234,
        splits: [{ amountCents: -1234, transferAccountUid: ACCOUNT }],
      },
    })
  })

  it('does not enter the next bill when the answer to the first was lost', async () => {
    offer.bill = BILL
    offer.amountCents = null
    const user = userEvent.setup()
    await finish(user)
    const before = override
    override = (c) => {
      if (c.method === 'POST' && c.path === '/api/bills/{uid}/enter') {
        offer = {
          ...offer,
          bill: { ...BILL, occurrenceOn: '2024-05-20', dueOn: '2024-05-20', version: 8 },
        }
        return { error: { code: 'UNKNOWN' } }
      }
      return before(c)
    }
    await user.click(await screen.findByRole('button', { name: 'Pay now' }))
    const dialog = await screen.findByRole('dialog', { name: 'Pay this card?' })
    await user.type(within(dialog).getByLabelText('Amount', { selector: 'input' }), '50')
    const record = within(dialog).getByRole('button', { name: 'Record payment' })
    await user.click(record)
    expect(await within(dialog).findByText(/may already be recorded/)).toBeInTheDocument()
    expect(record).toBeDisabled()
    expect(sent('POST', '/api/bills/{uid}/enter')).toHaveLength(1)
    await user.click(within(dialog).getByRole('button', { name: 'Check again' }))
    await waitFor(() =>
      expect(within(dialog).getByLabelText('Date', { selector: 'input' })).toHaveValue(
        '2024-05-20',
      ),
    )
    expect(within(dialog).getByLabelText('Amount', { selector: 'input' })).toHaveValue('')
  })

  it('takes the offer away once the statement is no longer finished', async () => {
    const user = userEvent.setup()
    await finish(user)
    await screen.findByRole('button', { name: 'Pay now' })
    await user.click(screen.getByRole('button', { name: 'Undo' }))
    const dialog = await screen.findByRole('dialog')
    await user.click(within(dialog).getByRole('button', { name: 'Undo statement' }))
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Pay now' })).toBeNull())
  })

  it('opens nothing when the offer cannot be read again, and says so', async () => {
    const user = userEvent.setup()
    await finish(user)
    const before = override
    await screen.findByRole('button', { name: 'Pay now' })
    override = (c) =>
      c.path === '/api/statements/{uid}/payment' ? { error: { code: 'UNKNOWN' } } : before(c)
    await user.click(screen.getByRole('button', { name: 'Pay now' }))
    // A failed read is tried once more after a second, so the default wait of a second is too short.
    expect(
      await screen.findByText('Something went wrong. Try again.', {}, { timeout: 4000 }),
    ).toBeInTheDocument()
    expect(screen.queryByRole('dialog')).toBeNull()
  })
})
