import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { seedCurrencies } from '../test/currencies'
import { createI18n } from '../i18n'
import { FORMAT_SETTINGS_KEY, FormatSettingsProvider } from '../settings/FormatSettings'
import { RegisterPage } from './RegisterPage'

// Synthetic data only, with canary strings.
const VIEWPORT = 640
const HEADER_HEIGHT = 36

type Call = { method: string; path: string; init: Record<string, unknown> }
type Answer = { data?: unknown; error?: unknown; status?: number }
type Handler = (call: Call) => Answer | undefined | Promise<Answer | undefined>

const calls: Call[] = []
let handler: Handler = () => undefined

function call(method: string) {
  return async (path: string, init: Record<string, unknown> = {}) => {
    const c = { method, path, init }
    calls.push(c)
    const a = (await handler(c)) ?? defaults(c)
    return {
      data: a.data,
      error: a.error,
      response: { ok: a.error === undefined, status: a.status ?? (a.error ? 400 : 200) },
    }
  }
}

vi.mock('../api/client', () => ({
  api: { GET: call('GET'), POST: call('POST'), PUT: call('PUT'), DELETE: call('DELETE') },
}))

const ACCOUNT = 'a-cheque'
const SAVINGS = 'a-savings'
const EURO = 'a-euro'

const accounts = [
  { uid: ACCOUNT, name: 'Canary Cheque', kind: 'bank', currency: 'USD', closed: false },
  { uid: SAVINGS, name: 'Canary Savings', kind: 'bank', currency: 'USD', closed: false },
  { uid: EURO, name: 'Canary Euro', kind: 'bank', currency: 'EUR', closed: false },
  { uid: 'a-old', name: 'Canary Closed', kind: 'bank', currency: 'USD', closed: true },
].map((a) => ({ ...a, balanceCents: 0, clearedBalanceCents: 0, favourite: false }))

const categories = [
  {
    uid: 'c-groceries',
    name: 'Canary Groceries',
    parentUid: 'c-food',
    depth: 1,
    kind: 'expense',
    path: ['Canary Food', 'Canary Groceries'],
    hidden: false,
  },
  {
    uid: 'c-power',
    name: 'Canary Power',
    parentUid: null,
    depth: 0,
    kind: 'expense',
    path: ['Canary Power'],
    hidden: false,
  },
]

const payees = [{ uid: 'p-shop', name: 'Canary Shop', hidden: false }]

const registerRow = {
  uid: 't-1',
  postedOn: '2024-03-01',
  kind: 'standard',
  number: null,
  payeeUid: 'p-shop',
  payeeName: 'Canary Shop',
  memo: 'Canary memo',
  amountCents: -1234,
  clearedState: 'cleared',
  voided: false,
  version: 111,
  runningBalanceCents: 10000,
  splitCount: 1,
  categoryUid: 'c-power',
  categoryPath: ['Canary Power'],
  transfer: null,
}

function detail(overrides: Record<string, unknown> = {}) {
  return {
    uid: 't-1',
    accountUid: ACCOUNT,
    postedOn: '2024-03-01',
    kind: 'standard',
    number: null,
    payeeUid: 'p-shop',
    payeeName: 'Canary Shop',
    memo: 'Canary memo',
    amountCents: -1234,
    clearedState: 'cleared',
    voided: false,
    imported: false,
    version: 222,
    splits: [
      {
        uid: 's-1',
        amountCents: -1234,
        categoryUid: 'c-power',
        categoryPath: ['Canary Power'],
        memo: null,
        transferAccountUid: null,
        transferTxnUid: null,
        transferAmountCents: null,
        investmentCash: false,
      },
    ],
    ...overrides,
  }
}

/** The answer of GET /api/payees/{uid}/last: where the fill came from, and what to copy. */
function fillAnswer(
  source: 'this_account' | 'other_account' | 'default_category' | 'none' = 'none',
  fill: { transaction?: unknown } = {},
) {
  return { source, transaction: fill.transaction ?? null, category: null }
}

function query(c: Call): Record<string, unknown> {
  return ((c.init.params as { query?: Record<string, unknown> })?.query ?? {}) as Record<
    string,
    unknown
  >
}

function bill(n: number, over: Record<string, unknown> = {}) {
  return {
    scheduleUid: `s-${n}`,
    occurrenceOn: `2024-04-0${n}`,
    dueOn: `2024-04-0${n}`,
    overdue: false,
    accountUid: ACCOUNT,
    accountName: 'Canary Cheque',
    currency: 'USD',
    payeeName: `Canary Payee ${n}`,
    amountCents: -1000 * n,
    amountMethod: 'fixed',
    frequency: 'monthly',
    intervalCount: 1,
    autoEnter: false,
    linesMatch: true,
    version: 7,
    lines: [],
    ...over,
  }
}

let billsNow: ReturnType<typeof bill>[] = []
let recent: string[] = []

/** The kind of the account whose register is open. */
let kind = 'bank'

function accountsNow() {
  return accounts.map((a) => (a.uid === ACCOUNT ? { ...a, kind } : a))
}

function defaults(c: Call): Answer {
  const q = String(query(c).q ?? '').toLowerCase()
  switch (`${c.method} ${c.path}`) {
    case 'GET /api/accounts/{uid}':
      return { data: accountsNow()[0] }
    case 'GET /api/accounts':
      return { data: { groups: [], accounts: accountsNow() } }
    case 'GET /api/accounts/{uid}/register':
      return {
        data: {
          accountUid: ACCOUNT,
          currency: 'USD',
          startBalanceCents: 0,
          totalRows: 1,
          firstIndex: 0,
          rows: [registerRow],
          prevCursor: null,
          nextCursor: null,
        },
      }
    case 'GET /api/payees':
      return {
        data: { payees: payees.filter((p) => p.name.toLowerCase().includes(q)) },
      }
    case 'GET /api/classifications':
      return { data: { classifications: [] } }
    case 'GET /api/categories':
      return {
        data: {
          categories: categories.filter((x) => x.path.join(':').toLowerCase().includes(q)),
        },
      }
    case 'GET /api/payees/{uid}/last':
      return { data: fillAnswer() }
    case 'GET /api/transactions/{uid}':
      return { data: detail() }
    case 'GET /api/bills':
      return { data: { bills: billsNow } }
    case 'GET /api/accounts/{uid}/transfer-targets':
      return { data: { accountUids: recent } }
    case 'POST /api/bills/{uid}/enter':
      return { data: {} }
    case 'POST /api/payees':
      return { data: { uid: 'p-new', name: (c.init.body as { name: string }).name, hidden: false } }
    case 'POST /api/accounts/{uid}/transactions':
      return { data: detail({ uid: 't-new' }), status: 201 }
    case 'PUT /api/transactions/{uid}':
      return { data: detail() }
    case 'DELETE /api/transactions/{uid}':
      return { status: 204 }
  }
  throw new Error(`unexpected ${c.method} ${c.path}`)
}

function sent(method: string, path: string): Call[] {
  return calls.filter((c) => c.method === method && c.path === path)
}

function renderPage(lng = 'en-US') {
  const client = createQueryClient()
  seedCurrencies(client)
  // The user's stored locale, which formats and parses amounts.
  client.setQueryData(FORMAT_SETTINGS_KEY, {
    locale: lng,
    fyStartMonth: 1,
    fyStartDay: 1,
    firstDayOfWeek: 1,
  })
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <FormatSettingsProvider>
            <MemoryRouter initialEntries={[`/accounts/${ACCOUNT}`]}>
              <Routes>
                <Route path="/accounts/:uid" element={<RegisterPage />} />
              </Routes>
            </MemoryRouter>
          </FormatSettingsProvider>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

async function entryForm(name = 'New transaction') {
  return screen.findByRole('form', { name })
}

// jsdom does no layout: the grid needs a height to show rows.
const originals: Record<string, PropertyDescriptor | undefined> = {}
beforeAll(() => {
  for (const prop of ['clientHeight', 'scrollHeight']) {
    originals[prop] = Object.getOwnPropertyDescriptor(HTMLElement.prototype, prop)
  }
  Object.defineProperty(HTMLElement.prototype, 'clientHeight', {
    configurable: true,
    get: () => VIEWPORT,
  })
  Object.defineProperty(HTMLElement.prototype, 'scrollHeight', {
    configurable: true,
    get(this: HTMLElement) {
      const body = this.querySelector<HTMLElement>(':scope > [role="rowgroup"]')
      return body ? HEADER_HEIGHT + parseFloat(body.style.height || '0') : 0
    },
  })
  Element.prototype.scrollTo ??= function () {}
  Element.prototype.scrollIntoView ??= function () {}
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
  billsNow = [
    bill(1),
    bill(2, { amountCents: 2000 }),
    bill(3, { accountUid: SAVINGS }),
    bill(4, { linesMatch: false }),
  ]
  recent = []
  handler = () => undefined
})

type User = ReturnType<typeof userEvent.setup>

async function typedIn(user: User, form: HTMLElement, name: string) {
  await user.click(within(form).getByRole('radio', { name }))
}

async function openCommon(user: User, form: HTMLElement, name: string) {
  await user.click(within(form).getByRole('button', { name }))
  return screen.findByRole('menu')
}

/** The names of the menu's items, in order. */
function items(menu: HTMLElement) {
  return within(menu)
    .getAllByRole('menuitem')
    .map((i) => i.textContent)
}

it('names the button after the type chosen', async () => {
  const user = userEvent.setup()
  renderPage()
  const form = await entryForm()
  expect(within(form).getByRole('button', { name: 'Common payments' })).toBeInTheDocument()
  await typedIn(user, form, 'Deposit')
  expect(within(form).getByRole('button', { name: 'Common deposits' })).toBeInTheDocument()
  await typedIn(user, form, 'Transfer')
  expect(within(form).getByRole('button', { name: 'Common transfers' })).toBeInTheDocument()
  expect(sent('GET', '/api/bills')).toHaveLength(0)
  expect(sent('GET', '/api/accounts/{uid}/transfer-targets')).toHaveLength(0)
})

it('offers a card only Common transfers', async () => {
  const user = userEvent.setup()
  kind = 'credit_card'
  renderPage()
  const form = await entryForm()
  const common = () => within(form).queryByRole('button', { name: /^Common/ })
  expect(common()).not.toBeInTheDocument()
  await typedIn(user, form, 'Credit')
  expect(common()).not.toBeInTheDocument()
  await typedIn(user, form, 'Transfer')
  expect(common()).toHaveAccessibleName('Common transfers')
})

it('lists this account\u2019s bills of the type\u2019s direction', async () => {
  const user = userEvent.setup()
  renderPage()
  const form = await entryForm()
  let menu = await openCommon(user, form, 'Common payments')
  await within(menu).findByRole('menuitem', { name: /Canary Payee 1/ })
  expect(items(menu)).toEqual([
    expect.stringMatching(/4\/1\/24.*Canary Payee 1.*10\.00/),
    expect.stringMatching(/Canary Payee 4/),
  ])
  expect(within(menu).getByRole('menuitem', { name: /Canary Payee 4/ })).toHaveAttribute(
    'data-disabled',
  )
  await user.keyboard('{Escape}')

  await typedIn(user, form, 'Deposit')
  menu = await openCommon(user, form, 'Common deposits')
  expect(items(menu)).toEqual([expect.stringMatching(/Canary Payee 2.*20\.00/)])
})

it('says when there is no bill', async () => {
  const user = userEvent.setup()
  billsNow = []
  renderPage()
  const menu = await openCommon(user, await entryForm(), 'Common payments')
  expect(
    await within(menu).findByText('No scheduled bills of this type for this account.'),
  ).toBeInTheDocument()
})

it('enters the bill chosen only after it is reviewed, keeping what is typed', async () => {
  const user = userEvent.setup()
  renderPage()
  const form = await entryForm()
  await user.type(within(form).getByLabelText('Memo'), 'Canary typed')
  const menu = await openCommon(user, form, 'Common payments')
  await user.click(await within(menu).findByRole('menuitem', { name: /Canary Payee 1/ }))
  const dialog = await screen.findByRole('dialog', { name: 'Enter scheduled bill' })
  expect(within(dialog).getByText('Canary Payee 1')).toBeInTheDocument()
  expect(within(dialog).getByText('Canary Cheque')).toBeInTheDocument()
  expect(sent('POST', '/api/bills/{uid}/enter')).toHaveLength(0)

  await user.click(within(dialog).getByRole('button', { name: 'Enter bill' }))
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  const [posted] = sent('POST', '/api/bills/{uid}/enter')
  expect(posted.init).toMatchObject({
    params: { path: { uid: 's-1' } },
    body: { occurrenceOn: '2024-04-01', version: 7 },
  })
  expect(within(form).getByLabelText('Memo')).toHaveValue('Canary typed')
})

it('shows the bill as it now is when entering it is refused', async () => {
  const user = userEvent.setup()
  handler = (c) => {
    if (c.method !== 'POST') return undefined
    billsNow = [bill(1, { amountCents: -1111, version: 8 })]
    return { error: { code: 'STALE' }, status: 409 }
  }
  renderPage()
  const menu = await openCommon(user, await entryForm(), 'Common payments')
  await user.click(await within(menu).findByRole('menuitem', { name: /Canary Payee 1/ }))
  const dialog = await screen.findByRole('dialog')
  await user.click(within(dialog).getByRole('button', { name: 'Enter bill' }))
  expect(await within(dialog).findByRole('alert')).toBeInTheDocument()
  expect(await within(dialog).findByText(/11\.11/)).toBeInTheDocument()
})

it('is worked by keyboard, and Esc closes only the menu', async () => {
  const user = userEvent.setup()
  renderPage()
  const form = await entryForm()
  await user.type(within(form).getByLabelText('Memo'), 'Canary typed')
  const button = within(form).getByRole('button', { name: 'Common payments' })
  button.focus()
  await user.keyboard('{Enter}')
  await screen.findByRole('menuitem', { name: /Canary Payee 1/ })
  await user.keyboard('{Escape}')
  await waitFor(() => expect(screen.queryByRole('menu')).not.toBeInTheDocument())
  expect(button).toHaveFocus()
  expect(within(form).getByLabelText('Memo')).toHaveValue('Canary typed')

  await user.keyboard('{Enter}')
  await screen.findByRole('menuitem', { name: /Canary Payee 1/ })
  await user.keyboard('{ArrowDown}{Enter}')
  expect(await screen.findByRole('dialog', { name: 'Enter scheduled bill' })).toBeInTheDocument()
  expect(sent('POST', '/api/bills/{uid}/enter')).toHaveLength(0)
})

it('lists the accounts last transferred to first, and fills in To', async () => {
  const user = userEvent.setup()
  recent = ['a-old', EURO]
  renderPage()
  const form = await entryForm()
  await typedIn(user, form, 'Transfer')
  const menu = await openCommon(user, form, 'Common transfers')
  await within(menu).findByText('Other accounts')
  // The closed account and this one are not offered.
  expect(items(menu)).toEqual(['To Canary Euro', 'To Canary Savings'])
  await user.click(within(menu).getByRole('menuitem', { name: 'To Canary Savings' }))
  expect(within(form).getByLabelText('To', { selector: 'input' })).toHaveValue('Canary Savings')
  expect(within(form).getByLabelText('From', { selector: 'input' })).toHaveValue('Canary Cheque')
})

it('is offered only for a new transaction', async () => {
  const user = userEvent.setup()
  renderPage()
  await entryForm()
  await user.click(await screen.findByRole('row', { name: /Canary Shop/ }))
  const shown = await entryForm('Selected transaction')
  expect(within(shown).queryByRole('button', { name: /^Common/ })).not.toBeInTheDocument()
})

it('closes only the review on Esc, keeping what is typed', async () => {
  const user = userEvent.setup()
  renderPage()
  const form = await entryForm()
  await user.type(within(form).getByLabelText('Memo'), 'Canary typed')
  const menu = await openCommon(user, form, 'Common payments')
  await user.click(await within(menu).findByRole('menuitem', { name: /Canary Payee 1/ }))
  await screen.findByRole('dialog')
  await user.keyboard('{Escape}')
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  expect(within(form).getByLabelText('Memo')).toHaveValue('Canary typed')
})

it('keeps the review open until the bill is entered or refused', async () => {
  const user = userEvent.setup()
  let answer: (a: Answer) => void = () => undefined
  handler = (c) =>
    c.method === 'POST' ? new Promise<Answer>((done) => (answer = done)) : undefined
  renderPage()
  const menu = await openCommon(user, await entryForm(), 'Common payments')
  await user.click(await within(menu).findByRole('menuitem', { name: /Canary Payee 1/ }))
  const dialog = await screen.findByRole('dialog')
  await user.click(within(dialog).getByRole('button', { name: 'Enter bill' }))
  expect(within(dialog).getByRole('button', { name: 'Cancel' })).toBeDisabled()
  await user.keyboard('{Escape}')
  await user.click(within(dialog).getByRole('button', { name: 'Close' }))
  expect(screen.getByRole('dialog')).toBeInTheDocument()

  answer({ error: { code: 'STALE' }, status: 409 })
  expect(await within(dialog).findByRole('alert')).toBeInTheDocument()
  expect(within(dialog).getByRole('button', { name: 'Cancel' })).toBeEnabled()
})
