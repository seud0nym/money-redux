import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { Link, MemoryRouter, Route, Routes } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { seedCurrencies } from '../test/currencies'
import { createI18n } from '../i18n'
import { FORMAT_SETTINGS_KEY, FormatSettingsProvider } from '../settings/FormatSettings'
import en from '../i18n/en.json'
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
  fill: { transaction?: unknown; category?: { uid: string; path: string[] } } = {},
) {
  return { source, transaction: fill.transaction ?? null, category: fill.category ?? null }
}

const GROCERIES = { uid: 'c-groceries', path: ['Canary Food', 'Canary Groceries'] }

function query(c: Call): Record<string, unknown> {
  return ((c.init.params as { query?: Record<string, unknown> })?.query ?? {}) as Record<
    string,
    unknown
  >
}

function defaults(c: Call): Answer {
  const q = String(query(c).q ?? '').toLowerCase()
  switch (`${c.method} ${c.path}`) {
    case 'GET /api/accounts/{uid}':
      return { data: accounts[0] }
    case 'GET /api/accounts':
      return { data: { groups: [], accounts } }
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
                <Route
                  path="/accounts/:uid"
                  element={
                    <>
                      <RegisterPage />
                      <Link to={`/accounts/${SAVINGS}`} aria-label={TO_SAVINGS} />
                    </>
                  }
                />
              </Routes>
            </MemoryRouter>
          </FormatSettingsProvider>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const TO_SAVINGS = 'Open Canary Savings'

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
  handler = () => undefined
})

describe('new entry', () => {
  it('tabs through date, number, payee, category, memo and amount, and Enter saves', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    const date = within(form).getByLabelText('Date', { selector: 'input' })
    fireEvent.change(date, { target: { value: '2024-05-06' } })
    date.focus()
    await user.tab()
    expect(within(form).getByLabelText('Number', { selector: 'input' })).toHaveFocus()
    await user.keyboard('101')
    await user.tab()
    expect(within(form).getByLabelText('Payee', { selector: 'input' })).toHaveFocus()
    await user.keyboard('Canary Newcomer')
    await user.tab()
    const category = within(form).getByLabelText('Category', { selector: 'input' })
    expect(category).toHaveFocus()
    await user.keyboard('gro')
    await user.click(await screen.findByRole('option', { name: 'Canary Food : Canary Groceries' }))
    await user.click(within(form).getByLabelText('Memo', { selector: 'input' }))
    await user.keyboard('Canary note')
    await user.tab()
    expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveFocus()
    await user.keyboard('12.50{Enter}')

    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    expect(sent('POST', '/api/payees')).toHaveLength(0)
    const body = bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0])
    expect(body).toMatchObject({
      postedOn: '2024-05-06',
      number: '101',
      payeeUid: null,
      newPayeeName: 'Canary Newcomer',
      memo: 'Canary note',
      amountCents: -1250,
      currencyCode: 'USD',
      clearedState: 'uncleared',
    })
    expect(body.splits).toEqual([
      {
        uid: null,
        amountCents: -1250,
        categoryUid: 'c-groceries',
        memo: null,
        transferAccountUid: null,
        transferAmountCents: null,
        transferCurrencyCode: null,
      },
    ])
    // A fresh row for the next entry, on the same date.
    await waitFor(() =>
      expect(
        within(screen.getByRole('form', { name: 'New transaction' })).getByLabelText('Amount', {
          selector: 'input',
        }),
      ).toHaveValue(''),
    )
    expect(
      within(screen.getByRole('form', { name: 'New transaction' })).getByLabelText('Date', {
        selector: 'input',
      }),
    ).toHaveValue('2024-05-06')
  })

  it('Esc cancels: the row is cleared and nothing is sent', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.type(within(form).getByLabelText('Memo', { selector: 'input' }), 'Canary discard')
    await user.keyboard('{Escape}')
    await waitFor(() =>
      expect(
        within(screen.getByRole('form', { name: 'New transaction' })).getByLabelText('Memo', {
          selector: 'input',
        }),
      ).toHaveValue(''),
    )
    expect(calls.filter((c) => c.method !== 'GET')).toHaveLength(0)
  })

  it('picking a payee fills in the category and amount of its last transaction here', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? {
            data: fillAnswer('this_account', {
              transaction: detail({
                amountCents: -4200,
                splits: [{ ...detail().splits[0], amountCents: -4200 }],
              }),
            }),
          }
        : undefined
    renderPage()
    const form = await entryForm()
    await pick(
      user,
      within(form).getByLabelText('Payee', { selector: 'input' }),
      'shop',
      'Canary Shop',
    )

    await waitFor(() =>
      expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('42.00'),
    )
    expect(within(form).getByLabelText('Category', { selector: 'input' })).toHaveValue(
      'Canary Power',
    )
    const last = sent('GET', '/api/payees/{uid}/last')[0]
    expect(last.init.params).toMatchObject({ path: { uid: 'p-shop' }, query: { account: ACCOUNT } })

    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    const body = bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0])
    expect(body.payeeUid).toBe('p-shop')
    expect(body.splits[0]).toMatchObject({ uid: null, amountCents: -4200, categoryUid: 'c-power' })
    expect(sent('POST', '/api/payees')).toHaveLength(0)
  })

  it('does not overwrite an amount already typed', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? { data: fillAnswer('this_account', { transaction: detail() }) }
        : undefined
    renderPage()
    const form = await entryForm()
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '1.00')
    await pick(
      user,
      within(form).getByLabelText('Payee', { selector: 'input' }),
      'shop',
      'Canary Shop',
    )
    await waitFor(() =>
      expect(within(form).getByLabelText('Payee', { selector: 'input' })).toHaveValue(
        'Canary Shop',
      ),
    )
    expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('1.00')
    expect(within(form).getByLabelText('Category', { selector: 'input' })).toHaveValue('')
  })

  it('fills category and amount from a transaction in another account', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? {
            data: fillAnswer('other_account', {
              transaction: detail({
                accountUid: SAVINGS,
                amountCents: -4205,
                splits: [{ ...detail().splits[0], amountCents: -4205 }],
              }),
            }),
          }
        : undefined
    renderPage()
    const form = await entryForm()
    await pick(
      user,
      within(form).getByLabelText('Payee', { selector: 'input' }),
      'shop',
      'Canary Shop',
    )

    await waitFor(() =>
      expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('42.05'),
    )
    expect(within(form).getByLabelText('Category', { selector: 'input' })).toHaveValue(
      'Canary Power',
    )
  })

  it('a category-only answer fills the category, and the typed amount is saved with it', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? { data: fillAnswer('default_category', { category: GROCERIES }) }
        : undefined
    renderPage()
    const form = await entryForm()
    await pick(
      user,
      within(form).getByLabelText('Payee', { selector: 'input' }),
      'shop',
      'Canary Shop',
    )

    await waitFor(() =>
      expect(within(form).getByLabelText('Category', { selector: 'input' })).toHaveValue(
        'Canary Food : Canary Groceries',
      ),
    )
    expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('')
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '12.34')
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    const body = bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0])
    expect(body.payeeUid).toBe('p-shop')
    expect(body.amountCents).toBe(-1234)
    expect(body.splits).toHaveLength(1)
    expect(body.splits[0]).toMatchObject({
      uid: null,
      amountCents: -1234,
      categoryUid: 'c-groceries',
      transferAccountUid: null,
    })
  })

  it('a none answer leaves category and amount empty', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await pick(
      user,
      within(form).getByLabelText('Payee', { selector: 'input' }),
      'shop',
      'Canary Shop',
    )
    await waitFor(() => expect(sent('GET', '/api/payees/{uid}/last')).toHaveLength(1))
    await new Promise((r) => setTimeout(r, 50))
    expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('')
    expect(within(form).getByLabelText('Category', { selector: 'input' })).toHaveValue('')
  })

  it('a category-only fill does not overwrite a category picked while it was on its way', async () => {
    const user = userEvent.setup()
    let answer: (a: Answer) => void = () => {}
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? new Promise<Answer>((resolve) => {
            answer = resolve
          })
        : undefined
    renderPage()
    const form = await entryForm()
    await pick(
      user,
      within(form).getByLabelText('Payee', { selector: 'input' }),
      'shop',
      'Canary Shop',
    )
    await waitFor(() => expect(sent('GET', '/api/payees/{uid}/last')).toHaveLength(1))
    const category = within(form).getByLabelText('Category', { selector: 'input' })
    await pick(user, category, 'power', 'Canary Power')
    answer({ data: fillAnswer('default_category', { category: GROCERIES }) })
    await new Promise((r) => setTimeout(r, 50))
    expect(category).toHaveValue('Canary Power')
    expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('')
  })

  it('a category-only fill does not overwrite an amount already typed', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? { data: fillAnswer('default_category', { category: GROCERIES }) }
        : undefined
    renderPage()
    const form = await entryForm()
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '1.00')
    await pick(
      user,
      within(form).getByLabelText('Payee', { selector: 'input' }),
      'shop',
      'Canary Shop',
    )
    await new Promise((r) => setTimeout(r, 50))
    expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('1.00')
  })

  it('a category-only fill that arrives after the payee was changed is dropped', async () => {
    const user = userEvent.setup()
    let answer: (a: Answer) => void = () => {}
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? new Promise<Answer>((resolve) => {
            answer = resolve
          })
        : undefined
    renderPage()
    const form = await entryForm()
    const payee = within(form).getByLabelText('Payee', { selector: 'input' })
    await pick(user, payee, 'shop', 'Canary Shop')
    await waitFor(() => expect(sent('GET', '/api/payees/{uid}/last')).toHaveLength(1))
    await user.clear(payee)
    await user.type(payee, 'Canary Other')
    answer({ data: fillAnswer('default_category', { category: GROCERIES }) })
    await new Promise((r) => setTimeout(r, 50))
    expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('')
    expect(within(form).getByLabelText('Category', { selector: 'input' })).toHaveValue('')
  })

  it('a transfer goes to another account; closed accounts are not offered', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.click(within(form).getByRole('radio', { name: 'Transfer' }))
    await user.type(within(form).getByLabelText('To', { selector: 'input' }), 'canary')
    expect(await screen.findByRole('option', { name: 'Canary Savings' })).toBeInTheDocument()
    expect(screen.queryByRole('option', { name: 'Canary Closed' })).toBeNull()
    await user.click(screen.getByRole('option', { name: 'Canary Savings' }))
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '100{Enter}')

    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    expect(bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0]).splits[0]).toMatchObject({
      amountCents: -10000,
      categoryUid: null,
      transferAccountUid: SAVINGS,
      transferAmountCents: null,
      transferCurrencyCode: null,
    })
  })

  it('a transfer to another currency asks for the amount on its side', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.click(within(form).getByRole('radio', { name: 'Transfer' }))
    await pick(
      user,
      within(form).getByLabelText('To', { selector: 'input' }),
      'euro',
      'Canary Euro',
    )
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '100')
    await user.type(
      within(form).getByLabelText('Amount in EUR', { selector: 'input' }),
      '92.50{Enter}',
    )

    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    expect(bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0]).splits[0]).toMatchObject({
      transferAccountUid: EURO,
      transferAmountCents: 9250,
      transferCurrencyCode: 'EUR',
    })
  })

  it('an amount refused in a currency its account has left is typed again in the new one', async () => {
    const user = userEvent.setup()
    let currency = 'EUR'
    handler = (c) => {
      if (c.method === 'GET' && c.path === '/api/accounts') {
        const now = accounts.map((a) => (a.uid === EURO ? { ...a, currency } : a))
        return { data: { groups: [], accounts: now } }
      }
      if (c.method === 'POST' && bodyOf(c).splits[0].transferCurrencyCode === 'EUR') {
        currency = 'GBP'
        return {
          error: {
            code: 'ACCOUNT_CURRENCY_CHANGED',
            params: { field: 'splits[0].transferCurrencyCode', currency },
          },
        }
      }
      return undefined
    }
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.click(within(form).getByRole('radio', { name: 'Transfer' }))
    await pick(
      user,
      within(form).getByLabelText('To', { selector: 'input' }),
      'euro',
      'Canary Euro',
    )
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '100')
    await user.type(
      within(form).getByLabelText('Amount in EUR', { selector: 'input' }),
      '92.50{Enter}',
    )
    expect(await within(form).findByText(/currency has changed/)).toBeInTheDocument()

    // Asked for in the new currency once it is cleared.
    await user.clear(within(form).getByLabelText('Amount in EUR', { selector: 'input' }))
    await user.type(await within(form).findByLabelText('Amount in GBP'), '80{Enter}')

    const posts = () => sent('POST', '/api/accounts/{uid}/transactions')
    await waitFor(() => expect(posts()).toHaveLength(2))
    expect(bodyOf(posts()[1]).splits[0]).toMatchObject({
      transferAmountCents: 8000,
      transferCurrencyCode: 'GBP',
    })
  })
})

describe('review fixes', () => {
  it('a payee fill that arrives after the payee was changed is dropped', async () => {
    const user = userEvent.setup()
    let answer: (a: Answer) => void = () => {}
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? new Promise<Answer>((resolve) => {
            answer = resolve
          })
        : undefined
    renderPage()
    const form = await entryForm()
    const payee = within(form).getByLabelText('Payee', { selector: 'input' })
    await pick(user, payee, 'shop', 'Canary Shop')
    await waitFor(() => expect(sent('GET', '/api/payees/{uid}/last')).toHaveLength(1))
    await user.clear(payee)
    await user.type(payee, 'Canary Other')
    answer({ data: fillAnswer('this_account', { transaction: detail() }) })
    await new Promise((r) => setTimeout(r, 50))
    expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('')
    expect(within(form).getByLabelText('Category', { selector: 'input' })).toHaveValue('')
  })

  it('a save retried after a refusal names the new payee again and creates none itself', async () => {
    const user = userEvent.setup()
    let refuse = true
    handler = (c) => {
      if (c.method === 'POST' && c.path === '/api/accounts/{uid}/transactions' && refuse) {
        refuse = false
        return {
          error: { code: 'TRANSFER_AMOUNT', params: { field: 'splits[0].transferAmountCents' } },
        }
      }
      return undefined
    }
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.type(within(form).getByLabelText('Payee', { selector: 'input' }), 'Canary Newcomer')
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '5{Enter}')
    expect(await within(form).findByText(/Other amount/)).toBeInTheDocument()
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(2))
    expect(sent('POST', '/api/payees')).toHaveLength(0)
    for (const c of sent('POST', '/api/accounts/{uid}/transactions')) {
      expect(bodyOf(c)).toMatchObject({ payeeUid: null, newPayeeName: 'Canary Newcomer' })
    }
  })

  it('a payee corrected after a refusal is sent as typed', async () => {
    const user = userEvent.setup()
    let refuse = true
    handler = (c) => {
      if (c.method === 'POST' && c.path === '/api/accounts/{uid}/transactions' && refuse) {
        refuse = false
        return { error: { code: 'TRANSFER_AMOUNT', params: {} } }
      }
      return undefined
    }
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    const payee = within(form).getByLabelText('Payee', { selector: 'input' })
    await user.type(payee, 'Canary Typo')
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '5{Enter}')
    expect(await within(form).findByText(/other account's currency/)).toBeInTheDocument()
    await user.clear(payee)
    await user.type(payee, 'Canary Fixed')
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(2))
    expect(bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[1]).newPayeeName).toBe(
      'Canary Fixed',
    )
    expect(sent('POST', '/api/payees')).toHaveLength(0)
  })

  it('an edit waits for the account list, so a transfer keeps its other amount', async () => {
    const user = userEvent.setup()
    let release: () => void = () => {}
    const accountsLoaded = new Promise<void>((resolve) => {
      release = resolve
    })
    handler = async (c) => {
      if (c.method === 'GET' && c.path === '/api/accounts') {
        await accountsLoaded
        return undefined
      }
      if (c.path === '/api/transactions/{uid}') {
        return {
          data: detail({
            splits: [
              {
                ...detail().splits[0],
                categoryUid: null,
                categoryPath: [],
                transferAccountUid: EURO,
                transferTxnUid: 't-euro',
                transferAmountCents: 1100,
              },
            ],
          }),
        }
      }
      return undefined
    }
    renderPage()
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    grid.focus()
    await user.keyboard('{Enter}')
    expect(screen.queryByRole('form', { name: 'Edit transaction' })).toBeNull()
    release()
    const form = await entryForm('Edit transaction')
    await waitFor(() =>
      expect(within(form).getByLabelText('To', { selector: 'input' })).toHaveValue('Canary Euro'),
    )
    expect(within(form).getByLabelText('Amount in EUR', { selector: 'input' })).toHaveValue('11.00')
  })
})

describe('second review fixes', () => {
  async function editFirstRow(user: ReturnType<typeof userEvent.setup>) {
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    grid.focus()
    await user.keyboard('{Enter}')
    const form = await entryForm('Edit transaction')
    await waitFor(() =>
      expect(within(form).getByLabelText('Memo', { selector: 'input' })).toHaveValue('Canary memo'),
    )
    return { grid, form }
  }

  it('moving to another account drops the edit open in this one', async () => {
    const user = userEvent.setup()
    renderPage()
    await editFirstRow(user)
    await user.click(screen.getByRole('link', { name: TO_SAVINGS }))
    expect(await entryForm()).toBeInTheDocument()
    expect(screen.queryByRole('form', { name: 'Edit transaction' })).toBeNull()
  })

  it('clearing the category and leaving it leaves the line uncategorised', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    const category = within(form).getByLabelText('Category', { selector: 'input' })
    await pick(user, category, 'power', 'Canary Power')
    await user.clear(category)
    await user.tab()
    expect(category).toHaveValue('')
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '1{Enter}')
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    expect(bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0]).splits[0].categoryUid).toBe(
      null,
    )
  })

  it('when the accounts cannot be read, says so instead of offering entry', async () => {
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/accounts'
        ? { error: { code: 'INTERNAL_ERROR' } }
        : undefined
    renderPage()
    expect(
      await screen.findByText(
        'The accounts could not be loaded, so transactions cannot be entered yet.',
      ),
    ).toBeInTheDocument()
    expect(screen.queryByRole('form', { name: 'New transaction' })).toBeNull()
  })

  it('a failing account refresh after a save keeps the next entry being typed', async () => {
    const user = userEvent.setup()
    let accountReads = 0
    handler = (c) => {
      if (c.method === 'GET' && c.path === '/api/accounts') {
        accountReads += 1
        return accountReads > 1 ? { error: { code: 'INTERNAL_ERROR' } } : undefined
      }
      return undefined
    }
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '1{Enter}')
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    const next = await entryForm()
    await user.type(within(next).getByLabelText('Memo', { selector: 'input' }), 'Canary next')
    await waitFor(() => expect(accountReads).toBeGreaterThan(1))
    await new Promise((r) => setTimeout(r, 50))
    expect(
      within(screen.getByRole('form', { name: 'New transaction' })).getByLabelText('Memo', {
        selector: 'input',
      }),
    ).toHaveValue('Canary next')
  })

  it('focus goes back to the grid when an edit ends', async () => {
    const user = userEvent.setup()
    renderPage()
    const { grid } = await editFirstRow(user)
    await user.keyboard('{Escape}')
    expect(await entryForm('Selected transaction')).toBeInTheDocument()
    await new Promise((r) => setTimeout(r, 20))
    expect(grid).toHaveFocus()
  })

  it("an edit shows the payee name the transaction read has, not the register row's", async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.path === '/api/transactions/{uid}'
        ? { data: detail({ payeeUid: 'p-other', payeeName: 'Canary Other' }) }
        : undefined
    renderPage()
    const { form } = await editFirstRow(user)
    expect(within(form).getByLabelText('Payee', { selector: 'input' })).toHaveValue('Canary Other')
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('PUT', '/api/transactions/{uid}')).toHaveLength(1))
    expect(bodyOf(sent('PUT', '/api/transactions/{uid}')[0]).payeeUid).toBe('p-other')
  })
})

describe('amounts and errors', () => {
  it('reads amounts in the user locale', async () => {
    const user = userEvent.setup()
    renderPage('de-DE')
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '1.234,56{Enter}')
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    expect(bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0]).amountCents).toBe(-123456)
  })

  it('refuses an amount that is not one in the locale, naming the field, and sends nothing', async () => {
    const user = userEvent.setup()
    renderPage('de-DE')
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '12.50{Enter}')
    expect(await within(form).findByText('Amount is not a valid amount.')).toBeInTheDocument()
    expect(calls.filter((c) => c.method !== 'GET')).toHaveLength(0)
  })

  it('a category typed but not picked is refused', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.type(within(form).getByLabelText('Category', { selector: 'input' }), 'zzz-canary')
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '1{Enter}')
    expect(
      await within(form).findByText('Category: choose a category or transfer from the list.'),
    ).toBeInTheDocument()
    expect(calls.filter((c) => c.method !== 'GET')).toHaveLength(0)
  })

  it('shows a server error from its code and parameters, never a raw message', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'POST' && c.path === '/api/accounts/{uid}/transactions'
        ? { error: { code: 'TRANSFER_AMOUNT', params: { field: 'splits[0].transferAmountCents' } } }
        : undefined
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '5{Enter}')
    expect(
      await within(form).findByText(
        "Line 1: Other amount: the amount in the other account's currency is missing or does not match.",
      ),
    ).toBeInTheDocument()
  })
})

describe('split editor', () => {
  it('splits the amount into lines that must add up, then saves them in order', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '30.00')
    await user.click(within(form).getByRole('button', { name: 'Split' }))

    const dialog = await screen.findByRole('dialog', { name: 'Split lines' })
    await pick(
      user,
      within(dialog).getByLabelText('Line 1: Category', { selector: 'input' }),
      'gro',
      'Canary Food : Canary Groceries',
    )
    await user.clear(within(dialog).getByLabelText('Line 1: Amount', { selector: 'input' }))
    await user.type(within(dialog).getByLabelText('Line 1: Amount', { selector: 'input' }), '20')
    expect(within(dialog).getByText('Left to assign: $10.00')).toBeInTheDocument()
    await user.click(within(dialog).getByRole('button', { name: 'Done' }))
    expect(
      await within(dialog).findByText('The split lines do not add up to the amount.'),
    ).toBeInTheDocument()

    await pick(
      user,
      within(dialog).getByLabelText('Line 2: Category', { selector: 'input' }),
      'power',
      'Canary Power',
    )
    await user.type(
      within(dialog).getByLabelText('Line 2: Memo', { selector: 'input' }),
      'Canary line memo',
    )
    await user.type(within(dialog).getByLabelText('Line 2: Amount', { selector: 'input' }), '10')
    expect(within(dialog).getByText('Left to assign: $0.00')).toBeInTheDocument()
    await user.click(within(dialog).getByRole('button', { name: 'Done' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())

    expect(within(form).getByLabelText('Category', { selector: 'input' })).toHaveValue(
      'Split (2 lines)',
    )
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    const body = bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0])
    expect(body.amountCents).toBe(-3000)
    expect(body.splits).toEqual([
      expect.objectContaining({ amountCents: -2000, categoryUid: 'c-groceries', memo: null }),
      expect.objectContaining({
        amountCents: -1000,
        categoryUid: 'c-power',
        memo: 'Canary line memo',
      }),
    ])
  })
})

describe('editing and deleting rows', () => {
  async function selectedRow() {
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    return grid
  }

  it('Enter on a row edits it; saving replaces it, keeping its line', async () => {
    const user = userEvent.setup()
    renderPage()
    const grid = await selectedRow()
    grid.focus()
    await user.keyboard('{Enter}')

    const form = await entryForm('Edit transaction')
    await waitFor(() =>
      expect(within(form).getByLabelText('Memo', { selector: 'input' })).toHaveValue('Canary memo'),
    )
    expect(within(form).getByLabelText('Date', { selector: 'input' })).toHaveValue('2024-03-01')
    expect(within(form).getByLabelText('Payee', { selector: 'input' })).toHaveValue('Canary Shop')
    expect(within(form).getByLabelText('Category', { selector: 'input' })).toHaveValue(
      'Canary Power',
    )
    expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('12.34')

    await user.clear(within(form).getByLabelText('Amount', { selector: 'input' }))
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '15{Enter}')
    await waitFor(() => expect(sent('PUT', '/api/transactions/{uid}')).toHaveLength(1))
    const put = sent('PUT', '/api/transactions/{uid}')[0]
    expect(put.init.params).toEqual({ path: { uid: 't-1' }, query: { version: 222 } })
    expect(bodyOf(put)).toMatchObject({
      payeeUid: 'p-shop',
      amountCents: -1500,
      clearedState: 'cleared',
      splits: [expect.objectContaining({ uid: 's-1', amountCents: -1500, categoryUid: 'c-power' })],
    })
    expect(await entryForm('Selected transaction')).toBeInTheDocument()
    expect(sent('POST', '/api/payees')).toHaveLength(0)
  })

  it('Esc ends an edit without saving', async () => {
    const user = userEvent.setup()
    renderPage()
    const grid = await selectedRow()
    fireEvent.doubleClick(within(grid).getByText('Canary Shop'))
    const form = await entryForm('Edit transaction')
    await waitFor(() =>
      expect(within(form).getByLabelText('Memo', { selector: 'input' })).toHaveValue('Canary memo'),
    )
    await user.keyboard('{Escape}')
    expect(await entryForm('Selected transaction')).toBeInTheDocument()
    expect(calls.filter((c) => c.method !== 'GET')).toHaveLength(0)
  })

  it('Delete on a row asks, then deletes it', async () => {
    const user = userEvent.setup()
    renderPage()
    const grid = await selectedRow()
    grid.focus()
    await user.keyboard('{Delete}')
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))
    await waitFor(() => expect(sent('DELETE', '/api/transactions/{uid}')).toHaveLength(1))
    expect(sent('DELETE', '/api/transactions/{uid}')[0].init.params).toEqual({
      path: { uid: 't-1' },
      query: { version: 111 },
    })
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  })

  it('a refused delete shows why and keeps the row', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'DELETE'
        ? { error: { code: 'TRANSFER_IN_SPLIT', params: {} }, status: 409 }
        : undefined
    renderPage()
    const grid = await selectedRow()
    grid.focus()
    await user.keyboard('{Delete}')
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))
    expect(
      await within(dialog).findByText(
        'The other side of this transfer is one line of a split: edit it from that transaction.',
      ),
    ).toBeInTheDocument()
  })
})

describe('cleared state', () => {
  const box = (form: HTMLElement, name = 'Cleared') => within(form).getByRole('checkbox', { name })

  async function openRow(user: ReturnType<typeof userEvent.setup>) {
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    grid.focus()
    await user.keyboard('{Enter}')
    const form = await entryForm('Edit transaction')
    await waitFor(() =>
      expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('12.34'),
    )
    return form
  }

  it('marks a new entry cleared from the keyboard', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    const amount = within(form).getByLabelText('Amount', { selector: 'input' })
    await user.type(amount, '5')
    expect(box(form)).not.toBeChecked()
    await user.tab()
    expect(box(form)).toHaveFocus()
    await user.keyboard(' ')
    expect(box(form)).toBeChecked()
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    expect(bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0]).clearedState).toBe('cleared')
  })

  it('unticks a cleared transaction being edited', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await openRow(user)
    expect(box(form)).toBeChecked()
    await user.click(box(form))
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('PUT', '/api/transactions/{uid}')).toHaveLength(1))
    expect(bodyOf(sent('PUT', '/api/transactions/{uid}')[0]).clearedState).toBe('uncleared')
  })

  it('shows a reconciled transaction as reconciled and does not let it be changed', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/transactions/{uid}'
        ? { data: detail({ clearedState: 'reconciled' }) }
        : undefined
    renderPage()
    const form = await openRow(user)
    expect(box(form, 'Reconciled')).toBeChecked()
    expect(box(form, 'Reconciled')).toBeDisabled()
  })
})

describe('changing a reconciled transaction', () => {
  const TITLE = 'Change a reconciled transaction'

  /** The server's question, until the count is confirmed. */
  function asks(params: Record<string, string>): Handler {
    return (c) => {
      if (c.method === 'GET' && c.path === '/api/transactions/{uid}')
        return { data: detail({ clearedState: 'reconciled' }) }
      if (c.method !== 'PUT' && c.method !== 'DELETE') return undefined
      return String(query(c).confirmReconciled) === params.confirm
        ? undefined
        : { error: { code: 'TXN_RECONCILED', params }, status: 409 }
    }
  }

  const ONE = {
    confirm: '7001',
    count: '1',
    statementOn: '2024-03-31',
    accountUid: ACCOUNT,
    withoutStatement: '0',
  }

  async function changeAmount(user: ReturnType<typeof userEvent.setup>) {
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    grid.focus()
    await user.keyboard('{Enter}')
    const form = await entryForm('Edit transaction')
    const amount = within(form).getByLabelText('Amount', { selector: 'input' })
    await waitFor(() => expect(amount).toHaveValue('12.34'))
    await user.clear(amount)
    await user.type(amount, '20.00{Enter}')
    return form
  }

  it('a save the server asks about names the statement, then is sent again confirmed', async () => {
    const user = userEvent.setup()
    handler = asks(ONE)
    renderPage()
    await changeAmount(user)

    const dialog = await screen.findByRole('dialog', { name: TITLE })
    expect(
      within(dialog).getByText(
        'This changes a transaction reconciled on the statement of 3/31/24 for Canary Cheque.',
      ),
    ).toBeInTheDocument()
    expect(within(dialog).getByText(/^That statement will be unfinished again/)).toBeInTheDocument()
    expect(within(dialog).queryByText(/on no statement/)).toBeNull()
    await user.click(within(dialog).getByRole('button', { name: 'Change anyway' }))

    await waitFor(() => expect(sent('PUT', '/api/transactions/{uid}')).toHaveLength(2))
    const [first, second] = sent('PUT', '/api/transactions/{uid}')
    expect(query(first).confirmReconciled).toBeUndefined()
    expect(query(second)).toEqual({ version: 222, confirmReconciled: 7001 })
    expect(second.init.body).toEqual(first.init.body)
    expect(bodyOf(second).clearedState).toBe('reconciled')
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(await entryForm('Selected transaction')).toBeInTheDocument()
  })

  it('Cancel changes nothing and keeps what was typed', async () => {
    const user = userEvent.setup()
    handler = asks(ONE)
    renderPage()
    const form = await changeAmount(user)

    const dialog = await screen.findByRole('dialog', { name: TITLE })
    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }))

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(sent('PUT', '/api/transactions/{uid}')).toHaveLength(1)
    expect(within(form).getByLabelText('Amount', { selector: 'input' })).toHaveValue('20.00')
  })

  it('both sides of a transfer list each statement', async () => {
    const user = userEvent.setup()
    handler = asks({
      confirm: '9007199254740991',
      count: '2',
      statementOn: '2024-03-31,2024-04-15',
      accountUid: `${ACCOUNT},${SAVINGS}`,
      withoutStatement: '0',
    })
    renderPage()
    await changeAmount(user)

    const dialog = await screen.findByRole('dialog', { name: TITLE })
    expect(
      within(dialog)
        .getAllByRole('listitem')
        .map((i) => i.textContent),
    ).toEqual(['3/31/24, Canary Cheque', '4/15/24, Canary Savings'])
    await user.click(within(dialog).getByRole('button', { name: 'Change anyway' }))
    await waitFor(() => expect(sent('PUT', '/api/transactions/{uid}')).toHaveLength(2))
    expect(query(sent('PUT', '/api/transactions/{uid}')[1]).confirmReconciled).toBe(
      9007199254740991,
    )
  })

  it('one reconciled in Money, on no statement, asks too', async () => {
    const user = userEvent.setup()
    handler = asks({ confirm: '7003', count: '1', withoutStatement: '1' })
    renderPage()
    await changeAmount(user)

    const dialog = await screen.findByRole('dialog', { name: TITLE })
    expect(within(dialog).getByText(/on no statement in this app/)).toBeInTheDocument()
    expect(within(dialog).queryByText(/unfinished/)).toBeNull()
  })

  it('a confirmed save refused for another reason says why in the form', async () => {
    const user = userEvent.setup()
    const ask = asks(ONE)
    handler = (c) =>
      c.method === 'PUT' && query(c).confirmReconciled
        ? { error: { code: 'TRANSFER_IN_SPLIT', params: {} }, status: 409 }
        : ask(c)
    renderPage()
    const form = await changeAmount(user)
    const dialog = await screen.findByRole('dialog', { name: TITLE })
    await user.click(within(dialog).getByRole('button', { name: 'Change anyway' }))

    expect(
      await within(form).findByText(/^The other side of this transfer is one line of a split/),
    ).toBeInTheDocument()
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  })

  it('a question that cannot be read is an error, and nothing in it is shown', async () => {
    const user = userEvent.setup()
    handler = asks({ ...ONE, statementOn: 'CANARY_DATE' })
    renderPage()
    const form = await changeAmount(user)

    expect(
      await within(form).findByText(
        'This would change a reconciled transaction, so nothing was saved.',
      ),
    ).toBeInTheDocument()
    expect(screen.queryByText(/CANARY_DATE/)).toBeNull()
    expect(screen.queryByRole('dialog')).toBeNull()
  })

  it('deleting asks a second time, away from the Delete button, then deletes', async () => {
    const user = userEvent.setup()
    handler = asks(ONE)
    renderPage()
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    grid.focus()
    await user.keyboard('{Delete}')
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))

    const confirm = await within(dialog).findByRole('button', { name: 'Delete anyway' })
    expect(within(dialog).getByText(/statement of 3\/31\/24 for Canary Cheque/)).toBeInTheDocument()
    expect(within(dialog).getByRole('button', { name: 'Cancel' })).toHaveFocus()
    await user.click(confirm)

    await waitFor(() => expect(sent('DELETE', '/api/transactions/{uid}')).toHaveLength(2))
    expect(query(sent('DELETE', '/api/transactions/{uid}')[1])).toEqual({
      version: 111,
      confirmReconciled: 7001,
    })
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  })

  it('a question that has changed is asked again, with the focus on Cancel each time', async () => {
    const user = userEvent.setup()
    const then = { ...ONE, confirm: '7002', statementOn: '2024-04-30' }
    handler = (c) => (query(c).confirmReconciled ? asks(then)(c) : asks(ONE)(c))
    renderPage()
    await changeAmount(user)
    let dialog = await screen.findByRole('dialog', { name: TITLE })
    await user.click(within(dialog).getByRole('button', { name: 'Change anyway' }))
    await within(dialog).findByText(/statement of 4\/30\/24/)
    expect(within(dialog).getByRole('button', { name: 'Cancel' })).toHaveFocus()
    await user.keyboard('{Enter}')
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())

    const grid = screen.getByRole('grid', { name: 'Register' })
    grid.focus()
    await user.keyboard('{Delete}')
    dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))
    await user.click(await within(dialog).findByRole('button', { name: 'Delete anyway' }))
    await within(dialog).findByText(/statement of 4\/30\/24/)
    expect(within(dialog).getByRole('button', { name: 'Cancel' })).toHaveFocus()
    await user.click(within(dialog).getByRole('button', { name: 'Delete anyway' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(query(sent('DELETE', '/api/transactions/{uid}')[2]).confirmReconciled).toBe(7002)
  })

  it('a deletion cancelled at the question starts again from the first', async () => {
    const user = userEvent.setup()
    handler = asks(ONE)
    renderPage()
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    grid.focus()
    await user.keyboard('{Delete}')
    let dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))
    await within(dialog).findByRole('button', { name: 'Delete anyway' })
    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())

    grid.focus()
    await user.keyboard('{Delete}')
    dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })

    expect(within(dialog).getByRole('button', { name: 'Delete' })).toBeInTheDocument()
    expect(within(dialog).queryByText(/unfinished/)).toBeNull()
    expect(sent('DELETE', '/api/transactions/{uid}')).toHaveLength(1)
  })
})

describe('concurrency: the version of a transaction', () => {
  const STALE_TEXT =
    'This transaction was changed elsewhere after it was opened. Reload it to see the change.'
  const staleError = { error: { code: 'STALE', params: {} }, status: 409 }

  async function openEditor(user: ReturnType<typeof userEvent.setup>) {
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    grid.focus()
    await user.keyboard('{Enter}')
    const form = await entryForm('Edit transaction')
    await waitFor(() =>
      expect(within(form).getByLabelText('Memo', { selector: 'input' })).toHaveValue('Canary memo'),
    )
    return { grid, form }
  }

  it('saving an edit sends the version of the transaction the editor read', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/transactions/{uid}'
        ? { data: detail({ version: 4242 }) }
        : undefined
    renderPage()
    const { form } = await openEditor(user)
    await user.type(within(form).getByLabelText('Memo', { selector: 'input' }), ' more{Enter}')

    await waitFor(() => expect(sent('PUT', '/api/transactions/{uid}')).toHaveLength(1))
    expect(sent('PUT', '/api/transactions/{uid}')[0].init.params).toEqual({
      path: { uid: 't-1' },
      query: { version: 4242 },
    })
  })

  it('a new transaction is posted without a version', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    await user.type(within(form).getByLabelText('Amount', { selector: 'input' }), '5{Enter}')

    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    const params = sent('POST', '/api/accounts/{uid}/transactions')[0].init.params as {
      query?: Record<string, unknown>
    }
    expect(params.query?.version).toBeUndefined()
  })

  it('deleting from the grid sends the version of the register row', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/transactions/{uid}'
        ? { data: detail({ version: 9999 }) }
        : undefined
    renderPage()
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    grid.focus()
    await user.keyboard('{Delete}')
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))

    await waitFor(() => expect(sent('DELETE', '/api/transactions/{uid}')).toHaveLength(1))
    expect(sent('DELETE', '/api/transactions/{uid}')[0].init.params).toEqual({
      path: { uid: 't-1' },
      query: { version: 111 },
    })
  })

  it('deleting from the open editor sends the version the editor read', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/transactions/{uid}'
        ? { data: detail({ version: 4242 }) }
        : undefined
    renderPage()
    const { form } = await openEditor(user)
    await user.click(within(form).getByRole('button', { name: 'Delete' }))
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))

    await waitFor(() => expect(sent('DELETE', '/api/transactions/{uid}')).toHaveLength(1))
    expect(sent('DELETE', '/api/transactions/{uid}')[0].init.params).toEqual({
      path: { uid: 't-1' },
      query: { version: 4242 },
    })
  })

  it('a stale save shows the text and Reload, which re-reads the transaction and discards typed changes', async () => {
    const user = userEvent.setup()
    let version = 4242
    let memo = 'Canary memo'
    handler = (c) => {
      if (c.method === 'GET' && c.path === '/api/transactions/{uid}')
        return { data: detail({ version, memo }) }
      if (c.method === 'PUT') return staleError
      return undefined
    }
    renderPage()
    const { form } = await openEditor(user)
    await user.type(within(form).getByLabelText('Memo', { selector: 'input' }), ' typed{Enter}')

    expect(await within(form).findByText(STALE_TEXT)).toBeInTheDocument()
    const reload = within(form).getByRole('button', { name: 'Reload' })
    const readsBefore = sent('GET', '/api/transactions/{uid}').length
    version = 4300
    memo = 'Canary memo changed elsewhere'
    await user.click(reload)

    await waitFor(() =>
      expect(sent('GET', '/api/transactions/{uid}').length).toBeGreaterThan(readsBefore),
    )
    // The editor starts afresh from the transaction read again, so it is looked up again.
    const fresh = await entryForm('Edit transaction')
    await waitFor(() =>
      expect(within(fresh).getByLabelText('Memo', { selector: 'input' })).toHaveValue(
        'Canary memo changed elsewhere',
      ),
    )
    expect(screen.queryByText(STALE_TEXT)).toBeNull()
    expect(screen.queryByRole('button', { name: 'Reload' })).toBeNull()
  })

  it('a save after Reload sends the new version', async () => {
    const user = userEvent.setup()
    let version = 4242
    let putCount = 0
    handler = (c) => {
      if (c.method === 'GET' && c.path === '/api/transactions/{uid}')
        return { data: detail({ version }) }
      if (c.method === 'PUT' && putCount++ === 0) return staleError
      return undefined
    }
    renderPage()
    const { form } = await openEditor(user)
    await user.type(within(form).getByLabelText('Memo', { selector: 'input' }), ' x{Enter}')
    await within(form).findByText(STALE_TEXT)
    version = 4300
    await user.click(within(form).getByRole('button', { name: 'Reload' }))
    await waitFor(() => expect(screen.queryByText(STALE_TEXT)).toBeNull())
    const fresh = await entryForm('Edit transaction')
    await user.type(within(fresh).getByLabelText('Memo', { selector: 'input' }), ' y{Enter}')

    await waitFor(() => expect(sent('PUT', '/api/transactions/{uid}')).toHaveLength(2))
    const puts = sent('PUT', '/api/transactions/{uid}')
    expect(puts[0].init.params).toEqual({ path: { uid: 't-1' }, query: { version: 4242 } })
    expect(puts[1].init.params).toEqual({ path: { uid: 't-1' }, query: { version: 4300 } })
  })

  it('Reload shows the name of a payee changed elsewhere, and the next save sends its uid', async () => {
    const user = userEvent.setup()
    let changed = false
    let putCount = 0
    handler = (c) => {
      if (c.method === 'GET' && c.path === '/api/transactions/{uid}')
        return {
          data: changed
            ? detail({ payeeUid: 'p-other', payeeName: 'Canary Other', version: 4300 })
            : detail({ version: 4242 }),
        }
      if (c.method === 'PUT' && putCount++ === 0) return staleError
      return undefined
    }
    renderPage()
    const { form } = await openEditor(user)
    expect(within(form).getByLabelText('Payee', { selector: 'input' })).toHaveValue('Canary Shop')
    await user.type(within(form).getByLabelText('Memo', { selector: 'input' }), ' x{Enter}')
    await within(form).findByText(STALE_TEXT)
    changed = true
    await user.click(within(form).getByRole('button', { name: 'Reload' }))
    await waitFor(() => expect(screen.queryByText(STALE_TEXT)).toBeNull())
    const fresh = await entryForm('Edit transaction')
    expect(within(fresh).getByLabelText('Payee', { selector: 'input' })).toHaveValue('Canary Other')
    await user.type(within(fresh).getByLabelText('Memo', { selector: 'input' }), ' y{Enter}')
    await waitFor(() => expect(sent('PUT', '/api/transactions/{uid}')).toHaveLength(2))
    const puts = sent('PUT', '/api/transactions/{uid}')
    expect(bodyOf(puts[1]).payeeUid).toBe('p-other')
    expect(bodyOf(puts[1]).newPayeeName).toBeNull()
  })

  it('a stale delete shows the text and Reload, which closes the dialog and re-reads the register', async () => {
    const user = userEvent.setup()
    handler = (c) => (c.method === 'DELETE' ? staleError : undefined)
    renderPage()
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    grid.focus()
    await user.keyboard('{Delete}')
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))

    expect(await within(dialog).findByText(STALE_TEXT)).toBeInTheDocument()
    const registerReads = sent('GET', '/api/accounts/{uid}/register').length
    await user.click(within(dialog).getByRole('button', { name: 'Reload' }))

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    await waitFor(() =>
      expect(sent('GET', '/api/accounts/{uid}/register').length).toBeGreaterThan(registerReads),
    )
  })

  it('a stale delete from the open editor re-reads the transaction on Reload too', async () => {
    const user = userEvent.setup()
    let version = 4242
    let memo = 'Canary memo'
    let deletes = 0
    handler = (c) => {
      if (c.method === 'GET' && c.path === '/api/transactions/{uid}')
        return { data: detail({ version, memo }) }
      if (c.method === 'DELETE' && deletes++ === 0) return staleError
      return undefined
    }
    renderPage()
    const { form } = await openEditor(user)
    await user.click(within(form).getByRole('button', { name: 'Delete' }))
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))
    await within(dialog).findByText(STALE_TEXT)
    version = 4300
    memo = 'Canary memo changed elsewhere'
    await user.click(within(dialog).getByRole('button', { name: 'Reload' }))

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    // The editor shows the transaction as read again, never the cached read.
    const fresh = await entryForm('Edit transaction')
    await waitFor(() =>
      expect(within(fresh).getByLabelText('Memo', { selector: 'input' })).toHaveValue(
        'Canary memo changed elsewhere',
      ),
    )
    await user.click(within(fresh).getByRole('button', { name: 'Delete' }))
    const again = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(again).getByRole('button', { name: 'Delete' }))

    await waitFor(() => expect(sent('DELETE', '/api/transactions/{uid}')).toHaveLength(2))
    expect(sent('DELETE', '/api/transactions/{uid}')[1].init.params).toEqual({
      path: { uid: 't-1' },
      query: { version: 4300 },
    })
  })

  it('a delete that finishes late does not close a different editor or lose its typing', async () => {
    const user = userEvent.setup()
    let release: () => void = () => {}
    const held = new Promise<void>((resolve) => (release = resolve))
    const other = { ...registerRow, uid: 't-2', payeeName: 'Canary Other', memo: 'Other memo' }
    handler = async (c) => {
      if (c.method === 'DELETE') {
        await held
        return { status: 204 }
      }
      if (c.method === 'GET' && c.path === '/api/accounts/{uid}/register') {
        return {
          data: {
            accountUid: ACCOUNT,
            currency: 'USD',
            startBalanceCents: 0,
            totalRows: 2,
            firstIndex: 0,
            rows: [registerRow, other],
            prevCursor: null,
            nextCursor: null,
          },
        }
      }
      if (c.method === 'GET' && c.path === '/api/transactions/{uid}') {
        const uid = (c.init.params as { path: { uid: string } }).path.uid
        return { data: detail(uid === 't-2' ? { uid, memo: 'Other memo' } : {}) }
      }
      return undefined
    }
    renderPage()
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    // Edit the first row, then ask from the grid to delete it, and dismiss the dialog while the
    // delete is still running.
    fireEvent.doubleClick(within(grid).getByText('Canary Shop'))
    await entryForm('Edit transaction')
    grid.focus()
    await user.keyboard('{Delete}')
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))
    await waitFor(() => expect(sent('DELETE', '/api/transactions/{uid}')).toHaveLength(1))
    await user.keyboard('{Escape}')
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())

    // Open another row and type into it, then let the delete finish.
    fireEvent.doubleClick(within(grid).getByText('Canary Other'))
    const form = await entryForm('Edit transaction')
    const memo = within(form).getByLabelText('Memo', { selector: 'input' })
    await waitFor(() => expect(memo).toHaveValue('Other memo'))
    await user.type(memo, ' typed')
    const reads = sent('GET', '/api/accounts/{uid}/register').length
    release()
    // A finished delete re-reads the register.
    await waitFor(() =>
      expect(sent('GET', '/api/accounts/{uid}/register').length).toBeGreaterThan(reads),
    )

    expect(
      within(await entryForm('Edit transaction')).getByLabelText('Memo', { selector: 'input' }),
    ).toHaveValue('Other memo typed')
  })

  it('a stale delete from the grid leaves the open editor and its typing alone', async () => {
    const user = userEvent.setup()
    handler = (c) => (c.method === 'DELETE' ? staleError : undefined)
    renderPage()
    const { grid, form } = await openEditor(user)
    const memo = within(form).getByLabelText('Memo', { selector: 'input' })
    await user.type(memo, ' typed')
    grid.focus()
    await user.keyboard('{Delete}')
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))
    await within(dialog).findByText(STALE_TEXT)
    await user.click(within(dialog).getByRole('button', { name: 'Reload' }))

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(
      within(await entryForm('Edit transaction')).getByLabelText('Memo', { selector: 'input' }),
    ).toHaveValue('Canary memo typed')
  })
})

describe('idempotent create: the entry carries a client uid', () => {
  const UUID7 = /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/
  const POST = '/api/accounts/{uid}/transactions'

  function uidOf(c: Call): unknown {
    return (c.init.body as { uid?: unknown }).uid
  }

  async function fillAndSave(
    user: ReturnType<typeof userEvent.setup>,
    amount: string,
    save = '{Enter}',
  ) {
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    const field = within(form).getByLabelText('Amount', { selector: 'input' })
    await user.clear(field)
    await user.type(field, `${amount}${save}`)
  }

  it('every POST carries a uid of UUIDv7 shape', async () => {
    const user = userEvent.setup()
    renderPage()
    await fillAndSave(user, '5')
    await waitFor(() => expect(sent('POST', POST)).toHaveLength(1))
    expect(String(uidOf(sent('POST', POST)[0]))).toMatch(UUID7)
  })

  it('submitting again after a refused save sends the same uid', async () => {
    const user = userEvent.setup()
    let refuse = true
    handler = (c) => {
      if (c.method === 'POST' && refuse) {
        refuse = false
        return { error: { code: 'TRANSFER_AMOUNT', params: {} } }
      }
      return undefined
    }
    renderPage()
    await fillAndSave(user, '5')
    await waitFor(() => expect(sent('POST', POST)).toHaveLength(1))
    const form = await entryForm()
    await within(form).findByText(/other account's currency/)
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('POST', POST)).toHaveLength(2))
    const [first, second] = sent('POST', POST)
    expect(String(uidOf(first))).toMatch(UUID7)
    expect(uidOf(second)).toBe(uidOf(first))
  })

  it('submitting again after a network failure sends the same uid', async () => {
    const user = userEvent.setup()
    let fail = true
    handler = (c) => {
      if (c.method === 'POST' && fail) {
        fail = false
        throw new TypeError('network down')
      }
      return undefined
    }
    renderPage()
    await fillAndSave(user, '5')
    await waitFor(() => expect(sent('POST', POST)).toHaveLength(1))
    const form = await entryForm()
    await waitFor(() => expect(within(form).getByRole('button', { name: 'Save' })).toBeEnabled())
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('POST', POST)).toHaveLength(2))
    const [first, second] = sent('POST', POST)
    expect(String(uidOf(first))).toMatch(UUID7)
    expect(uidOf(second)).toBe(uidOf(first))
  })

  it('the next new entry after a successful save sends a different uid', async () => {
    const user = userEvent.setup()
    renderPage()
    await fillAndSave(user, '5')
    await waitFor(() => expect(sent('POST', POST)).toHaveLength(1))
    await waitFor(() =>
      expect(
        within(screen.getByRole('form', { name: 'New transaction' })).getByLabelText('Amount', {
          selector: 'input',
        }),
      ).toHaveValue(''),
    )
    await fillAndSave(user, '6')
    await waitFor(() => expect(sent('POST', POST)).toHaveLength(2))
    const [first, second] = sent('POST', POST)
    expect(String(uidOf(second))).toMatch(UUID7)
    expect(uidOf(second)).not.toBe(uidOf(first))
  })

  it('an edit (PUT) sends no uid', async () => {
    const user = userEvent.setup()
    renderPage()
    const grid = await screen.findByRole('grid', { name: 'Register' })
    await within(grid).findByText('Canary Shop')
    grid.focus()
    await user.keyboard('{Enter}')
    const form = await entryForm('Edit transaction')
    await waitFor(() =>
      expect(within(form).getByLabelText('Memo', { selector: 'input' })).toHaveValue('Canary memo'),
    )
    const amount = within(form).getByLabelText('Amount', { selector: 'input' })
    await user.clear(amount)
    await user.type(amount, '15{Enter}')
    await waitFor(() => expect(sent('PUT', '/api/transactions/{uid}')).toHaveLength(1))
    const uid = uidOf(sent('PUT', '/api/transactions/{uid}')[0])
    expect(uid === null || uid === undefined).toBe(true)
    expect(sent('POST', POST)).toHaveLength(0)
  })

  it('a UID_IN_USE refusal shows the catalogue text and reads the register again', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'POST' && c.path === POST
        ? { error: { code: 'UID_IN_USE', params: {} }, status: 409 }
        : undefined
    renderPage()
    await waitFor(() => expect(sent('GET', '/api/accounts/{uid}/register')).toHaveLength(1))
    const reads = () => sent('GET', '/api/accounts/{uid}/register').length
    const before = reads()
    await fillAndSave(user, '5')
    const text = en.errors.UID_IN_USE
    expect(text, 'errors.UID_IN_USE is in the catalogue').toBeTruthy()
    const form = await entryForm()
    expect(await within(form).findByText(text)).toBeInTheDocument()
    await waitFor(() => expect(reads()).toBeGreaterThan(before))
  })
})

describe('creating a category from the picker', () => {
  const NEW = 'Canary Sweets'
  const createOption = (text: string) => `Create category “${text}”…`

  function item(uid: string, path: string[], kind: string) {
    return {
      uid,
      name: path[path.length - 1],
      parentUid: null,
      depth: path.length - 1,
      kind,
      path,
      hidden: false,
    }
  }

  // What the dialog's "Parent category" list reads; the picker's own search keeps its defaults.
  const parents = [
    item('c-food', ['Canary Food'], 'expense'),
    item('c-groceries', ['Canary Food', 'Canary Groceries'], 'expense'),
    item('c-deep', ['Canary Food', 'Canary Groceries', 'Canary Deep'], 'expense'),
    item('c-wages', ['Canary Wages'], 'income'),
  ]

  /** Lists parents by kind, and answers a create with the category as the server would. */
  const serve: Handler = (c) => {
    if (c.method === 'GET' && c.path === '/api/categories' && query(c).kind) {
      return { data: { categories: parents.filter((p) => p.kind === query(c).kind) } }
    }
    if (c.method === 'POST' && c.path === '/api/categories') {
      const body = c.init.body as { name: string; parentUid?: string; kind: string }
      const parent = parents.find((p) => p.uid === body.parentUid)
      return {
        data: item('c-new', [...(parent?.path ?? []), body.name], body.kind),
        status: 201,
      }
    }
    return undefined
  }

  beforeEach(() => {
    handler = serve
  })

  async function openCreate(
    user: ReturnType<typeof userEvent.setup>,
    field: HTMLElement,
    text: string,
  ) {
    await user.type(field, text)
    await user.click(await screen.findByRole('option', { name: createOption(text) }))
    return screen.findByRole('dialog', { name: 'New category' })
  }

  async function datedForm() {
    const form = await entryForm()
    fireEvent.change(within(form).getByLabelText('Date', { selector: 'input' }), {
      target: { value: '2024-05-06' },
    })
    return form
  }

  const field = (scope: HTMLElement, label: string) =>
    within(scope).getByLabelText(label, { selector: 'input' })

  const newCategoryDialog = () => screen.queryByRole('dialog', { name: 'New category' })

  it('creates an expense category under a parent, picks it and saves it', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await datedForm()
    const category = field(form, 'Category')
    const dialog = await openCreate(user, category, `Canary Food:${NEW}`)

    expect(within(dialog).getByRole('textbox', { name: 'Name' })).toHaveValue(NEW)
    expect(within(dialog).getByLabelText('Kind')).toHaveValue('expense')
    await user.click(field(dialog, 'Parent category'))
    const parent = await screen.findByRole('option', { name: 'Canary Food' })
    expect(
      screen.getByRole('option', { name: 'Canary Food : Canary Groceries' }),
    ).toBeInTheDocument()
    // No fourth level, and no parent of the other kind.
    expect(screen.queryByRole('option', { name: /Canary Deep/ })).toBeNull()
    expect(screen.queryByRole('option', { name: 'Canary Wages' })).toBeNull()
    expect(sent('GET', '/api/categories').map(query)).toContainEqual(
      expect.objectContaining({ kind: 'expense', limit: 200 }),
    )
    await user.click(parent)
    await user.click(within(dialog).getByRole('button', { name: 'Create' }))

    await waitFor(() => expect(newCategoryDialog()).toBeNull())
    expect(sent('POST', '/api/categories')).toHaveLength(1)
    expect(sent('POST', '/api/categories')[0].init.body).toEqual({
      name: NEW,
      parentUid: 'c-food',
      kind: 'expense',
    })
    expect(category).toHaveValue(`Canary Food : ${NEW}`)
    await user.type(field(form, 'Amount'), '7777.77{Enter}')
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    expect(bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0]).splits[0]).toMatchObject({
      categoryUid: 'c-new',
      amountCents: -777777,
    })
  })

  it('a deposit makes a new top-level category income', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await datedForm()
    await user.click(within(form).getByRole('radio', { name: 'Deposit' }))
    await user.type(field(form, 'Amount'), '7777.77')
    const dialog = await openCreate(user, field(form, 'Category'), NEW)
    expect(within(dialog).getByLabelText('Kind')).toHaveValue('income')
    await user.click(within(dialog).getByRole('button', { name: 'Create' }))

    await waitFor(() => expect(newCategoryDialog()).toBeNull())
    expect(sent('POST', '/api/categories')[0].init.body).toEqual({ name: NEW, kind: 'income' })
    expect(field(form, 'Category')).toHaveValue(NEW)
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    expect(bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0]).splits[0]).toMatchObject({
      categoryUid: 'c-new',
      amountCents: 777777,
    })
  })

  it('offers creation only when nothing matches, and tabbing away opens nothing', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    const category = field(form, 'Category')
    await user.type(category, 'gro')
    await screen.findByRole('option', { name: 'Canary Food : Canary Groceries' })
    await waitFor(() =>
      expect(sent('GET', '/api/categories').map((c) => query(c).q)).toContain('gro'),
    )
    await new Promise((r) => setTimeout(r, 50))
    expect(screen.queryByRole('option', { name: /^Create category/ })).toBeNull()

    await user.clear(category)
    await user.type(category, NEW)
    expect(await screen.findByRole('option', { name: createOption(NEW) })).toBeInTheDocument()
    await user.tab()
    await new Promise((r) => setTimeout(r, 50))
    expect(newCategoryDialog()).toBeNull()
    expect(sent('POST', '/api/categories')).toHaveLength(0)
  })

  it('a duplicate name is shown in the dialog, which stays open', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'POST' && c.path === '/api/categories'
        ? { error: { code: 'CONFLICT', params: { field: 'name' } }, status: 409 }
        : serve(c)
    renderPage()
    const form = await entryForm()
    const dialog = await openCreate(user, field(form, 'Category'), NEW)
    await user.click(within(dialog).getByRole('button', { name: 'Create' }))

    expect(
      await within(dialog).findByText('Name would duplicate one that exists.'),
    ).toBeInTheDocument()
    expect(newCategoryDialog()).toBeInTheDocument()
    expect(within(dialog).getByRole('textbox', { name: 'Name' })).toHaveValue(NEW)
  })

  it('Cancel and Escape close only the dialog, keeping what the row has', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await user.type(field(form, 'Memo'), 'Canary keep')
    await user.type(field(form, 'Amount'), '7777.77')

    let dialog = await openCreate(user, field(form, 'Category'), NEW)
    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    await waitFor(() => expect(newCategoryDialog()).toBeNull())

    await user.clear(field(form, 'Category'))
    dialog = await openCreate(user, field(form, 'Category'), NEW)
    await user.click(within(dialog).getByRole('textbox', { name: 'Name' }))
    await user.keyboard('{Escape}')
    await waitFor(() => expect(newCategoryDialog()).toBeNull())

    expect(field(form, 'Memo')).toHaveValue('Canary keep')
    expect(field(form, 'Amount')).toHaveValue('7777.77')
    expect(sent('POST', '/api/categories')).toHaveLength(0)
  })

  async function openSplit(
    user: ReturnType<typeof userEvent.setup>,
    amount: string,
    type = 'Payment',
  ) {
    const form = await datedForm()
    await user.click(within(form).getByRole('radio', { name: type }))
    await user.type(field(form, 'Amount'), amount)
    await user.click(within(form).getByRole('button', { name: 'Split' }))
    const split = await screen.findByRole('dialog', { name: 'Split lines' })
    return { form, split }
  }

  it('creates a category for a split line, taking the kind from the type', async () => {
    const user = userEvent.setup()
    renderPage()
    const { form, split } = await openSplit(user, '30.00', 'Deposit')
    await pick(user, field(split, 'Line 1: Category'), 'power', 'Canary Power')
    await user.clear(field(split, 'Line 1: Amount'))
    await user.type(field(split, 'Line 1: Amount'), '20')

    const dialog = await openCreate(user, field(split, 'Line 2: Category'), NEW)
    expect(within(dialog).getByLabelText('Kind')).toHaveValue('income')
    await user.click(within(dialog).getByRole('button', { name: 'Create' }))
    await waitFor(() => expect(newCategoryDialog()).toBeNull())
    expect(field(split, 'Line 2: Category')).toHaveValue(NEW)

    await user.type(field(split, 'Line 2: Amount'), '10')
    await user.click(within(split).getByRole('button', { name: 'Done' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1))
    expect(bodyOf(sent('POST', '/api/accounts/{uid}/transactions')[0]).splits).toEqual([
      expect.objectContaining({ amountCents: 2000, categoryUid: 'c-power' }),
      expect.objectContaining({ amountCents: 1000, categoryUid: 'c-new' }),
    ])
  })

  it('Escape in the dialog leaves the split editor open with its lines', async () => {
    const user = userEvent.setup()
    renderPage()
    const { split } = await openSplit(user, '30.00')
    await user.type(field(split, 'Line 2: Memo'), 'Canary line memo')
    const dialog = await openCreate(user, field(split, 'Line 2: Category'), NEW)
    await user.click(within(dialog).getByRole('textbox', { name: 'Name' }))
    await user.keyboard('{Escape}')

    await waitFor(() => expect(newCategoryDialog()).toBeNull())
    await new Promise((r) => setTimeout(r, 50))
    const still = screen.getByRole('dialog', { name: 'Split lines' })
    expect(field(still, 'Line 2: Memo')).toHaveValue('Canary line memo')
    expect(sent('POST', '/api/categories')).toHaveLength(0)
  })
})

describe('while a save is pending', () => {
  /** Holds back the save's answer until `refuse` is called. */
  function heldSave() {
    let answer: (a: Answer) => void = () => {}
    handler = (c) => {
      if (c.method === 'POST' && c.path === '/api/accounts/{uid}/transactions') {
        return new Promise<Answer>((resolve) => {
          answer = resolve
        })
      }
      return undefined
    }
    return { refuse: () => answer({ error: { code: 'TRANSFER_AMOUNT', params: {} } }) }
  }

  const input = (form: HTMLElement, label: string) =>
    within(form).getByLabelText(label, { selector: 'input' })

  async function pending(form: HTMLElement) {
    await within(form).findByLabelText('Saving')
  }

  it('no field or the type can be changed, and the field in use keeps the focus', async () => {
    const user = userEvent.setup()
    const save = heldSave()
    renderPage()
    const form = await entryForm()
    await user.type(input(form, 'Payee'), 'Canary New')
    await user.type(input(form, 'Memo'), 'Canary memo')
    await user.type(input(form, 'Amount'), '5')
    await user.type(input(form, 'Memo'), '{Enter}')
    await pending(form)

    const labels = ['Date', 'Number', 'Payee', 'Category', 'Memo', 'Amount']
    for (const label of labels) expect(input(form, label)).toHaveAttribute('readonly')
    expect(input(form, 'Memo')).toHaveFocus()
    await user.keyboard(' typed late')
    expect(input(form, 'Memo')).toHaveValue('Canary memo')
    await user.click(input(form, 'Category'))
    expect(screen.queryByRole('option')).not.toBeInTheDocument()

    await user.click(within(form).getByRole('radio', { name: 'Deposit' }))
    expect(within(form).getByRole('radio', { name: 'Payment' })).toBeChecked()
    await user.click(within(form).getByRole('checkbox', { name: 'Cleared' }))
    expect(within(form).getByRole('checkbox', { name: 'Cleared' })).not.toBeChecked()
    expect(within(form).getByRole('button', { name: 'Split' })).toBeDisabled()
    expect(within(form).getByRole('button', { name: 'Common payments' })).toBeDisabled()

    await user.click(input(form, 'Memo'))
    save.refuse()
    await within(form).findByText(/other account's currency/)
    expect(input(form, 'Memo')).toHaveFocus()
    for (const label of labels) expect(input(form, label)).not.toHaveAttribute('readonly')
    await user.keyboard(' again')
    expect(input(form, 'Memo')).toHaveValue('Canary memo again')
    expect(within(form).getByRole('button', { name: 'Split' })).toBeEnabled()
    await user.click(within(form).getByRole('radio', { name: 'Deposit' }))
    expect(within(form).getByRole('radio', { name: 'Deposit' })).toBeChecked()
    expect(sent('POST', '/api/accounts/{uid}/transactions')).toHaveLength(1)
  })

  it('the accounts of a transfer and its other amount cannot be changed', async () => {
    const user = userEvent.setup()
    const save = heldSave()
    renderPage()
    const form = await entryForm()
    await user.click(within(form).getByRole('radio', { name: 'Transfer' }))
    await pick(user, input(form, 'To'), 'Euro', 'Canary Euro')
    await user.type(input(form, 'Amount'), '5')
    await user.type(input(form, 'Amount in EUR'), '4{Enter}')
    await pending(form)

    for (const label of ['From', 'To', 'Pay to', 'Amount in EUR']) {
      expect(input(form, label)).toHaveAttribute('readonly')
    }
    save.refuse()
    await within(form).findByText(/other account's currency/)
    expect(input(form, 'To')).not.toHaveAttribute('readonly')
  })
})
