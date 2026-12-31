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
].map((a) => ({
  ...a,
  balanceCents: 0,
  availableCents: 0,
  clearedBalanceCents: 0,
  favourite: false,
}))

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

/** A second row, to select after the first. */
const secondRow = {
  ...registerRow,
  uid: 't-2',
  postedOn: '2024-03-02',
  payeeName: 'Canary Second',
  memo: 'Canary second memo',
}

/** The one split line of `detail()`, with changes, as a transaction of that amount. */
function oneLine(amountCents: number, line: Record<string, unknown> = {}) {
  return { amountCents, splits: [{ ...detail().splits[0], amountCents, ...line }] }
}

/** A single-line transfer between this account and savings, with this amount on this side. */
function transfer(amountCents: number) {
  return oneLine(amountCents, {
    categoryUid: null,
    categoryPath: [],
    transferAccountUid: SAVINGS,
    transferTxnUid: 't-other',
    transferAmountCents: -amountCents,
  })
}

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
          totalRows: 2,
          firstIndex: 0,
          rows: [registerRow, secondRow],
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
      return (c.init.params as { path: { uid: string } }).path.uid === 't-2'
        ? { data: detail({ uid: 't-2', postedOn: '2024-03-02', memo: 'Canary second memo' }) }
        : { data: detail() }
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

function bodyOf(c: Call) {
  return c.init.body as {
    postedOn: string
    payeeUid: string | null
    newPayeeName: string | null
    memo: string | null
    amountCents: number
    clearedState: string
    splits: Array<Record<string, unknown>>
  }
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

/** Types into a picker and picks the option with this name. */
async function pick(
  user: ReturnType<typeof userEvent.setup>,
  field: HTMLElement,
  text: string,
  option: string,
) {
  await user.clear(field)
  await user.type(field, text)
  await user.click(await screen.findByRole('option', { name: option }))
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
  handler = () => undefined
})

type User = ReturnType<typeof userEvent.setup>

const POSTS = '/api/accounts/{uid}/transactions'
const TXN = '/api/transactions/{uid}'
const NEGATIVE = 'Amount: leave out the minus sign. The type says which way the money goes.'

function field(form: HTMLElement, label: string) {
  return within(form).getByLabelText(label, { selector: 'input' })
}

function typeRadio(form: HTMLElement, name: string) {
  const group = within(form).getByRole('radiogroup', { name: 'Type' })
  return within(group).getByRole('radio', { name })
}

function button(form: HTMLElement, name: string) {
  return within(form).getByRole('button', { name })
}

/** Waits for the register's rows, so that the grid can be used. */
async function register() {
  const grid = await screen.findByRole('grid', { name: 'Register' })
  await within(grid).findByText('Canary Second')
  return grid
}

/** Saves what is typed with Enter in the memo, and gives the body sent. */
async function saveNew(user: User, form: HTMLElement) {
  await user.type(field(form, 'Memo'), '{Enter}')
  await waitFor(() => expect(sent('POST', POSTS)).toHaveLength(1))
  return bodyOf(sent('POST', POSTS)[0])
}

/** Answers the payee's last transaction with this one. */
function lastTransaction(overrides: Record<string, unknown>) {
  handler = (c) =>
    c.path === '/api/payees/{uid}/last'
      ? { data: fillAnswer('this_account', { transaction: detail(overrides) }) }
      : undefined
}

async function pickShop(user: User, form: HTMLElement) {
  await pick(user, field(form, 'Payee'), 'shop', 'Canary Shop')
  await waitFor(() => expect(sent('GET', '/api/payees/{uid}/last')).toHaveLength(1))
}

describe('type selector', () => {
  it.each([
    ['bank', ['Payment', 'Deposit', 'Transfer']],
    ['cash', ['Payment', 'Deposit', 'Transfer']],
    ['credit_card', ['Charge', 'Credit', 'Transfer']],
    ['asset', ['Decrease', 'Increase', 'Transfer']],
    ['liability', ['Increase', 'Decrease', 'Transfer']],
  ])('a %s account starts on its first type, with focus there', async (accountKind, names) => {
    kind = accountKind
    renderPage()
    const form = await entryForm()
    const group = within(form).getByRole('radiogroup', { name: 'Type' })
    const radios = within(group).getAllByRole('radio')
    expect(radios).toHaveLength(3)
    names.forEach((name, i) => expect(radios[i]).toBe(typeRadio(form, name)))
    expect(radios[0]).toBeChecked()
    await waitFor(() => expect(radios[0]).toHaveFocus())
  })

  it('letters and arrow keys pick the type, and Tab goes on to the date', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await waitFor(() => expect(typeRadio(form, 'Payment')).toHaveFocus())
    await user.keyboard('d')
    expect(typeRadio(form, 'Deposit')).toBeChecked()
    await user.keyboard('t')
    expect(typeRadio(form, 'Transfer')).toBeChecked()
    await user.keyboard('p')
    expect(typeRadio(form, 'Payment')).toBeChecked()
    expect(typeRadio(form, 'Payment')).toHaveFocus()
    await user.keyboard('{ArrowRight}')
    expect(typeRadio(form, 'Deposit')).toBeChecked()
    await user.tab()
    expect(field(form, 'Date')).toHaveFocus()
  })

  it('on a credit card C goes from Charge to Credit and back', async () => {
    kind = 'credit_card'
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await waitFor(() => expect(typeRadio(form, 'Charge')).toHaveFocus())
    await user.keyboard('c')
    expect(typeRadio(form, 'Credit')).toBeChecked()
    await user.keyboard('c')
    expect(typeRadio(form, 'Charge')).toBeChecked()
  })

  it.each([
    ['bank', 'Payment', -1250],
    ['bank', 'Deposit', 1250],
    ['credit_card', 'Charge', -1250],
    ['credit_card', 'Credit', 1250],
    ['liability', 'Increase', -1250],
    ['liability', 'Decrease', 1250],
  ])('on a %s account a %s of 12.50 is saved as %i cents', async (accountKind, name, cents) => {
    kind = accountKind
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.click(typeRadio(form, name))
    await user.type(field(form, 'Amount'), '12.50')
    const body = await saveNew(user, form)
    expect(body.amountCents).toBe(cents)
    expect(body.splits).toEqual([expect.objectContaining({ amountCents: cents })])
  })

  it('refuses an amount with a minus sign and sends nothing', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.type(field(form, 'Amount'), '-5.00{Enter}')
    expect(await within(form).findByText(NEGATIVE)).toBeInTheDocument()
    expect(calls.filter((c) => c.method !== 'GET')).toHaveLength(0)
  })

  it('a new entry is the first type again after a save, Cancel and Esc', async () => {
    const user = userEvent.setup()
    renderPage()
    const firstTypeAgain = () =>
      waitFor(() => {
        const next = screen.getByRole('form', { name: 'New transaction' })
        expect(typeRadio(next, 'Payment')).toBeChecked()
        expect(typeRadio(next, 'Payment')).toHaveFocus()
        expect(field(next, 'Amount')).toHaveValue('')
      })

    let form = await entryForm()
    await user.click(typeRadio(form, 'Deposit'))
    await user.type(field(form, 'Amount'), '7.00{Enter}')
    await waitFor(() => expect(sent('POST', POSTS)).toHaveLength(1))
    await firstTypeAgain()

    form = await entryForm()
    await user.click(typeRadio(form, 'Deposit'))
    await user.type(field(form, 'Amount'), '7.00')
    await user.click(button(form, 'Cancel'))
    await firstTypeAgain()

    form = await entryForm()
    await user.click(typeRadio(form, 'Transfer'))
    await user.type(field(form, 'Memo'), 'Canary discard{Escape}')
    await firstTypeAgain()
  })

  it('tabs from the type through the fields to Cleared', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await waitFor(() => expect(typeRadio(form, 'Payment')).toHaveFocus())
    for (const label of ['Date', 'Number', 'Payee', 'Category', 'Memo', 'Amount']) {
      await user.tab()
      expect(field(form, label)).toHaveFocus()
    }
    await user.tab()
    expect(within(form).getByRole('checkbox', { name: 'Cleared' })).toHaveFocus()
  })

  it('the category of a payment offers no transfers', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.type(field(form, 'Category'), 'canary')
    expect(await screen.findByRole('option', { name: 'Canary Power' })).toBeInTheDocument()
    expect(screen.queryByRole('option', { name: /Transfer:/ })).toBeNull()
  })
})

describe('transfer', () => {
  async function transferForm(user: User) {
    const form = await entryForm()
    await user.click(typeRadio(form, 'Transfer'))
    return form
  }

  it('tabs through date, number, From, To, Pay to, memo and amount, without Split', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await waitFor(() => expect(typeRadio(form, 'Payment')).toHaveFocus())
    await user.keyboard('t')
    expect(field(form, 'From')).toHaveValue('Canary Cheque')
    expect(field(form, 'To')).toHaveValue('')
    expect(within(form).queryByLabelText('Category')).toBeNull()
    expect(within(form).queryByLabelText('Payee')).toBeNull()
    expect(within(form).queryByRole('button', { name: 'Split' })).toBeNull()
    for (const label of ['Date', 'Number', 'From', 'To', 'Pay to', 'Memo', 'Amount']) {
      await user.tab()
      expect(field(form, label)).toHaveFocus()
    }
  })

  it('from the current account takes money out of it, with the number, payee and memo', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await transferForm(user)
    await user.type(field(form, 'Number'), '101')
    await pick(user, field(form, 'To'), 'savings', 'Canary Savings')
    await user.type(field(form, 'Pay to'), 'Canary Newcomer')
    await user.type(field(form, 'Memo'), 'Canary note')
    await user.type(field(form, 'Amount'), '100')
    const body = await saveNew(user, form)
    expect(body).toMatchObject({
      number: '101',
      newPayeeName: 'Canary Newcomer',
      memo: 'Canary note',
      amountCents: -10000,
    })
    expect(body.splits).toEqual([
      expect.objectContaining({
        amountCents: -10000,
        categoryUid: null,
        transferAccountUid: SAVINGS,
        transferAmountCents: null,
      }),
    ])
  })

  it.each(['picking another account in From', 'picking this account in To'])(
    '%s makes this account the one paid into',
    async (way) => {
      const user = userEvent.setup()
      renderPage()
      const form = await transferForm(user)
      if (way === 'picking another account in From') {
        await pick(user, field(form, 'From'), 'savings', 'Canary Savings')
      } else {
        await pick(user, field(form, 'To'), 'savings', 'Canary Savings')
        await pick(user, field(form, 'To'), 'cheque', 'Canary Cheque')
      }
      expect(field(form, 'From')).toHaveValue('Canary Savings')
      expect(field(form, 'To')).toHaveValue('Canary Cheque')
      await user.type(field(form, 'Amount'), '100')
      const body = await saveNew(user, form)
      expect(body.amountCents).toBe(10000)
      expect(body.splits[0]).toMatchObject({ amountCents: 10000, transferAccountUid: SAVINGS })
    },
  )

  it('does not offer closed accounts', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await transferForm(user)
    await user.type(field(form, 'To'), 'canary')
    expect(await screen.findByRole('option', { name: 'Canary Savings' })).toBeInTheDocument()
    expect(screen.queryByRole('option', { name: 'Canary Closed' })).toBeNull()
  })

  it.each([
    ['To', -10000, 9250],
    ['From', 10000, -9250],
  ])(
    'with the other currency in %s, asks for its amount and signs both sides',
    async (side, cents, otherCents) => {
      const user = userEvent.setup()
      renderPage()
      const form = await transferForm(user)
      await pick(user, field(form, side), 'euro', 'Canary Euro')
      await user.type(field(form, 'Amount'), '100')
      await user.type(field(form, 'Amount in EUR'), '92.50')
      const body = await saveNew(user, form)
      expect(body.splits[0]).toMatchObject({
        amountCents: cents,
        transferAccountUid: EURO,
        transferAmountCents: otherCents,
        transferCurrencyCode: 'EUR',
      })
    },
  )

  it('without another account is refused and nothing is sent', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await transferForm(user)
    await user.type(field(form, 'Amount'), '5{Enter}')
    expect(
      await within(form).findByText('Transfer account: choose an account from the list.'),
    ).toBeInTheDocument()
    expect(calls.filter((c) => c.method !== 'GET')).toHaveLength(0)
  })
})

describe('loan account', () => {
  it.each([
    ['50.00', 5000],
    ['-50.00', -5000],
  ])('has no type, and a principal of %s is saved as %i cents', async (typed, cents) => {
    kind = 'loan'
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    expect(within(form).queryByRole('radiogroup')).toBeNull()
    for (const label of ['Date', 'Payment number', 'Payee', 'Category', 'Memo']) {
      expect(field(form, label)).toBeInTheDocument()
    }
    expect(within(form).queryByLabelText('Number')).toBeNull()
    expect(within(form).queryByLabelText('Amount')).toBeNull()
    expect(button(form, 'Split')).toBeInTheDocument()
    await user.type(field(form, 'Principal'), typed)
    const body = await saveNew(user, form)
    expect(body.amountCents).toBe(cents)
  })

  it('still offers transfers in the category', async () => {
    kind = 'loan'
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.type(field(form, 'Category'), 'savings')
    expect(
      await screen.findByRole('option', { name: 'Transfer: Canary Savings' }),
    ).toBeInTheDocument()
  })
})

describe('split with a type', () => {
  it('takes lines in the type direction, an opposite one and a transfer; a new type flips all', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.type(field(form, 'Amount'), '30.00')
    await user.click(button(form, 'Split'))
    const dialog = await screen.findByRole('dialog', { name: 'Split lines' })
    const line = (n: number, name: string) => field(dialog, `Line ${n}: ${name}`)
    await pick(user, line(1, 'Category'), 'power', 'Canary Power')
    expect(line(1, 'Amount')).toHaveValue('30.00')
    await user.clear(line(1, 'Amount'))
    await user.type(line(1, 'Amount'), '40')
    await pick(user, line(2, 'Category'), 'savings', 'Transfer: Canary Savings')
    await user.type(line(2, 'Amount'), '-10')
    await user.click(within(dialog).getByRole('button', { name: 'Done' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(field(form, 'Amount')).toHaveValue('30.00')

    await user.click(typeRadio(form, 'Deposit'))
    const body = await saveNew(user, form)
    expect(body.amountCents).toBe(3000)
    expect(body.splits).toEqual([
      expect.objectContaining({ amountCents: 4000, categoryUid: 'c-power' }),
      expect.objectContaining({ amountCents: -1000, transferAccountUid: SAVINGS }),
    ])
  })
})

describe('payee fill', () => {
  it('sets the type, category and positive amount while the type is untouched', async () => {
    lastTransaction(oneLine(4200))
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await pickShop(user, form)
    await waitFor(() => expect(typeRadio(form, 'Deposit')).toBeChecked())
    expect(field(form, 'Amount')).toHaveValue('42.00')
    expect(field(form, 'Category')).toHaveValue('Canary Power')
  })

  it('makes the entry a transfer when the last transaction was one', async () => {
    lastTransaction(transfer(-4200))
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await pickShop(user, form)
    await waitFor(() => expect(typeRadio(form, 'Transfer')).toBeChecked())
    expect(field(form, 'From')).toHaveValue('Canary Cheque')
    expect(field(form, 'To')).toHaveValue('Canary Savings')
    expect(field(form, 'Amount')).toHaveValue('42.00')
    expect(field(form, 'Pay to')).toHaveFocus()
  })

  it('does not turn round a transfer whose direction is chosen', async () => {
    lastTransaction(transfer(-4200))
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.click(typeRadio(form, 'Transfer'))
    await pick(user, field(form, 'To'), 'cheque', 'Canary Cheque')
    await pick(user, field(form, 'Pay to'), 'shop', 'Canary Shop')
    await new Promise((r) => setTimeout(r, 50))
    expect(field(form, 'From')).toHaveValue('')
    expect(field(form, 'To')).toHaveValue('Canary Cheque')
    expect(field(form, 'Amount')).toHaveValue('')
  })

  it('goes on to the memo when that takes the category away while it has the focus', async () => {
    let answer: (a: Answer) => void = () => {}
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? new Promise<Answer>((resolve) => (answer = resolve))
        : undefined
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await pickShop(user, form)
    await user.tab()
    expect(field(form, 'Category')).toHaveFocus()
    answer({ data: fillAnswer('this_account', { transaction: detail(transfer(-4200)) }) })
    await waitFor(() => expect(typeRadio(form, 'Transfer')).toBeChecked())
    expect(field(form, 'Memo')).toHaveFocus()
  })

  it.each([
    ['clicking another type', 'Deposit', -4200],
    ['pressing the letter of the type already selected', 'Payment', 4200],
  ])(
    'keeps a type picked by %s: the category is filled, the amount is not',
    async (way, name, lastCents) => {
      lastTransaction(oneLine(lastCents))
      const user = userEvent.setup()
      renderPage()
      const form = await entryForm()
      if (way === 'clicking another type') {
        await user.click(typeRadio(form, name))
      } else {
        await waitFor(() => expect(typeRadio(form, name)).toHaveFocus())
        await user.keyboard('p')
      }
      await pickShop(user, form)
      await waitFor(() => expect(field(form, 'Category')).toHaveValue('Canary Power'))
      expect(typeRadio(form, name)).toBeChecked()
      expect(field(form, 'Amount')).toHaveValue('')
    },
  )

  it('fills everything when the type picked is that of the last transaction', async () => {
    lastTransaction(oneLine(4200))
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.click(typeRadio(form, 'Deposit'))
    await pickShop(user, form)
    await waitFor(() => expect(field(form, 'Amount')).toHaveValue('42.00'))
    expect(field(form, 'Category')).toHaveValue('Canary Power')
  })

  it('fills nothing into a Transfer picked by the user from a payment', async () => {
    lastTransaction(oneLine(-4200))
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.click(typeRadio(form, 'Transfer'))
    await pick(user, field(form, 'Pay to'), 'shop', 'Canary Shop')
    // Nothing to wait for on the screen: give an answer the time to arrive.
    await new Promise((r) => setTimeout(r, 50))
    expect(typeRadio(form, 'Transfer')).toBeChecked()
    expect(field(form, 'Amount')).toHaveValue('')
    expect(field(form, 'To')).toHaveValue('')
  })
})

describe('selected transaction', () => {
  async function select(user: User, payee = 'Canary Shop', memo = 'Canary memo') {
    const grid = await register()
    await user.click(within(grid).getByText(payee))
    const form = await entryForm('Selected transaction')
    await waitFor(() => expect(field(form, 'Memo')).toHaveValue(memo))
    return { grid, form }
  }

  it('a click shows the row read only; New and Edit are off until then', async () => {
    const user = userEvent.setup()
    renderPage()
    const entry = await entryForm()
    expect(button(entry, 'New')).toBeDisabled()
    expect(button(entry, 'Edit')).toBeDisabled()

    const { form } = await select(user)
    expect(typeRadio(form, 'Payment')).toBeChecked()
    expect(field(form, 'Category')).toHaveValue('Canary Power')
    expect(field(form, 'Amount')).toHaveValue('12.34')
    await user.type(field(form, 'Memo'), 'Canary ignored')
    expect(field(form, 'Memo')).toHaveValue('Canary memo')
    expect(within(form).queryByRole('button', { name: 'Save' })).toBeNull()
    expect(button(form, 'New')).toBeEnabled()
    expect(button(form, 'Edit')).toBeEnabled()

    await user.click(button(form, 'New'))
    const next = await entryForm()
    await waitFor(() => expect(typeRadio(next, 'Payment')).toHaveFocus())
    expect(field(next, 'Memo')).toHaveValue('')
  })

  it('arrow keys select the row they move to', async () => {
    const user = userEvent.setup()
    renderPage()
    const grid = await register()
    grid.focus()
    await user.keyboard('{ArrowUp}')
    const form = await entryForm('Selected transaction')
    await waitFor(() => expect(field(form, 'Memo')).toHaveValue('Canary memo'))
    await user.keyboard('{ArrowDown}')
    await waitFor(() =>
      expect(field(screen.getByRole('form', { name: 'Selected transaction' }), 'Memo')).toHaveValue(
        'Canary second memo',
      ),
    )
  })

  it.each(['the Edit button', 'Enter', 'a double click'])('%s makes it editable', async (way) => {
    const user = userEvent.setup()
    renderPage()
    const { grid, form } = await select(user)
    if (way === 'the Edit button') {
      await user.click(button(form, 'Edit'))
    } else if (way === 'Enter') {
      grid.focus()
      await user.keyboard('{Enter}')
    } else {
      await user.dblClick(within(grid).getByText('Canary Shop'))
    }
    const edit = await entryForm('Edit transaction')
    await user.type(field(edit, 'Memo'), ' more')
    expect(field(edit, 'Memo')).toHaveValue('Canary memo more')
  })

  it('changing Payment to Deposit saves the opposite sign without retyping the amount', async () => {
    const user = userEvent.setup()
    renderPage()
    const { grid, form } = await select(user)
    await user.click(button(form, 'Edit'))
    const edit = await entryForm('Edit transaction')
    expect(typeRadio(edit, 'Payment')).toBeChecked()
    await user.click(typeRadio(edit, 'Deposit'))
    expect(field(edit, 'Amount')).toHaveValue('12.34')
    await user.click(button(edit, 'Save'))
    await waitFor(() => expect(sent('PUT', TXN)).toHaveLength(1))
    const body = bodyOf(sent('PUT', TXN)[0])
    expect(body.amountCents).toBe(1234)
    expect(body.splits).toEqual([
      expect.objectContaining({ uid: 's-1', amountCents: 1234, categoryUid: 'c-power' }),
    ])
    await entryForm('Selected transaction')
    await waitFor(() => expect(grid).toHaveFocus())
  })

  it('a cancelled edit returns to the selected transaction with focus on the grid', async () => {
    const user = userEvent.setup()
    renderPage()
    const { grid, form } = await select(user)
    await user.click(button(form, 'Edit'))
    const edit = await entryForm('Edit transaction')
    await user.type(field(edit, 'Memo'), ' dropped{Escape}')
    const back = await entryForm('Selected transaction')
    await waitFor(() => expect(field(back, 'Memo')).toHaveValue('Canary memo'))
    await waitFor(() => expect(grid).toHaveFocus())
    expect(sent('PUT', TXN)).toHaveLength(0)
  })

  it.each([
    [-1234, 'Canary Cheque', 'Canary Savings'],
    [1234, 'Canary Savings', 'Canary Cheque'],
  ])('a transfer of %i cents shows From %s To %s, and is edited so', async (cents, from, to) => {
    const row = {
      ...registerRow,
      amountCents: cents,
      categoryUid: null,
      categoryPath: [],
      transfer: { accountUid: SAVINGS, accountName: 'Canary Savings', txnUid: 't-other' },
    }
    handler = (c) => {
      if (c.path === TXN) return { data: detail(transfer(cents)) }
      if (!c.path.endsWith('/register')) return undefined
      return { data: { accountUid: ACCOUNT, currency: 'USD', rows: [row, secondRow] } }
    }
    const user = userEvent.setup()
    renderPage()
    const { form } = await select(user)
    const expectTransfer = (shown: HTMLElement) => {
      expect(typeRadio(shown, 'Transfer')).toBeChecked()
      expect(field(shown, 'From')).toHaveValue(from)
      expect(field(shown, 'To')).toHaveValue(to)
      expect(field(shown, 'Amount')).toHaveValue('12.34')
      expect(within(shown).queryByRole('button', { name: 'Split' })).toBeNull()
    }
    expectTransfer(form)
    await user.click(button(form, 'Edit'))
    expectTransfer(await entryForm('Edit transaction'))
  })

  it('selecting a row asks before dropping what is typed', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.type(field(form, 'Memo'), 'Canary typed')
    const grid = await register()
    await user.click(within(grid).getByText('Canary Shop'))
    let dialog = await screen.findByRole('dialog')
    expect(dialog).toHaveTextContent('Discard what you have typed?')
    await user.click(within(dialog).getByRole('button', { name: 'Keep typing' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(field(screen.getByRole('form', { name: 'New transaction' }), 'Memo')).toHaveValue(
      'Canary typed',
    )

    await user.click(within(grid).getByText('Canary Shop'))
    dialog = await screen.findByRole('dialog')
    await user.click(within(dialog).getByRole('button', { name: 'Discard' }))
    const selected = await entryForm('Selected transaction')
    await waitFor(() => expect(field(selected, 'Memo')).toHaveValue('Canary memo'))
  })

  it('Keep typing goes back to the field typed in, and Discard after a double click to an edit', async () => {
    const user = userEvent.setup()
    renderPage()
    const memo = field(await entryForm(), 'Memo')
    await user.type(memo, 'Canary typed')
    const grid = await register()
    grid.focus()
    await user.keyboard('{Enter}')
    let dialog = await screen.findByRole('dialog')
    await user.click(within(dialog).getByRole('button', { name: 'Keep typing' }))
    await waitFor(() => expect(memo).toHaveFocus())

    grid.focus()
    await user.keyboard('{Enter}')
    dialog = await screen.findByRole('dialog')
    await user.click(within(dialog).getByRole('button', { name: 'Discard' }))
    expect(await entryForm('Edit transaction')).toBeInTheDocument()
  })

  it('a split shows how many lines it has, and Split edits them', async () => {
    const lines = [-1000, -234].map((amountCents, i) => ({
      ...detail().splits[0],
      uid: `s-${i}`,
      amountCents,
    }))
    handler = (c) => {
      if (c.path === TXN) return { data: detail({ splits: lines }) }
      if (!c.path.endsWith('/register')) return undefined
      const row = { ...registerRow, splitCount: 2, categoryUid: null, categoryPath: [] }
      return { data: { accountUid: ACCOUNT, currency: 'USD', rows: [row, secondRow] } }
    }
    const user = userEvent.setup()
    renderPage()
    const { form } = await select(user)
    expect(field(form, 'Category')).toHaveValue('Split (2 lines)')
    await user.click(button(form, 'Split'))
    const dialog = await screen.findByRole('dialog', { name: 'Split lines' })
    expect(within(dialog).getByLabelText('Line 2: Amount')).toHaveValue('2.34')
  })

  it('a selected row that comes back into the list leaves what is typed alone', async () => {
    let hidden = false
    handler = (c) => {
      if (!c.path.endsWith('/register')) return undefined
      const rows = hidden ? [secondRow] : [registerRow, secondRow]
      return { data: { accountUid: ACCOUNT, currency: 'USD', rows } }
    }
    const user = userEvent.setup()
    renderPage()
    await select(user)
    const filter = screen.getByLabelText('Filter')
    hidden = true
    await user.type(filter, 'second')
    const form = await entryForm()
    await user.type(field(form, 'Memo'), 'Canary typed')

    hidden = false
    await user.clear(filter)
    await waitFor(() =>
      expect(within(screen.getByRole('grid')).getByText('Canary Shop')).toBeInTheDocument(),
    )
    expect(field(await entryForm(), 'Memo')).toHaveValue('Canary typed')
  })

  it('a new entry with only its type changed is dropped without asking', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.click(typeRadio(form, 'Deposit'))
    await select(user)
    expect(screen.queryByRole('dialog')).toBeNull()
  })

  it('an edit with only its type changed asks before another row is selected', async () => {
    const user = userEvent.setup()
    renderPage()
    const { grid, form } = await select(user)
    await user.click(button(form, 'Edit'))
    const edit = await entryForm('Edit transaction')
    await user.click(typeRadio(edit, 'Deposit'))
    await user.click(within(grid).getByText('Canary Second'))
    expect(await screen.findByRole('dialog')).toHaveTextContent('Discard what you have typed?')
    expect(sent('PUT', TXN)).toHaveLength(0)
  })
})
