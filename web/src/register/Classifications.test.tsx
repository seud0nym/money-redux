import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { Link, MemoryRouter, Route, Routes } from 'react-router-dom'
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

function value(uid: string, path: string[]) {
  return { uid, name: path[path.length - 1], parentUid: null, path, hidden: false }
}

const PROPERTY = {
  uid: 'k-property',
  name: 'Canary Property',
  values: [value('v-house', ['Canary House']), value('v-shed', ['Canary House', 'Canary Shed'])],
}
const PERSON = {
  uid: 'k-person',
  name: 'Canary Person',
  values: [value('v-kim', ['Canary Kim'])],
}
let classifications: Array<typeof PROPERTY> = [PROPERTY, PERSON]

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
      return { data: { classifications } }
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
  classifications = [PROPERTY, PERSON]
})

const field = (form: HTMLElement, name: string) =>
  within(form).getByLabelText(name, { selector: 'input' })

const assigned = (classificationUid: string, valueUid: string, ...valuePath: string[]) => ({
  classificationUid,
  valueUid,
  valuePath,
})

const HOUSE = assigned('k-property', 'v-house', 'Canary House')
const KIM = assigned('k-person', 'v-kim', 'Canary Kim')

/** A transaction with these values of its own, and these on its one line. */
function tagged(own: unknown[] = [], line: unknown[] = []) {
  return detail({
    classifications: own,
    splits: [{ ...detail().splits[0], classifications: line }],
  })
}

type Sent = ReturnType<typeof bodyOf> & {
  classifications?: unknown[]
  splits: Array<{ classifications?: unknown[] }>
}

async function saved(method = 'POST', path = '/api/accounts/{uid}/transactions'): Promise<Sent> {
  await waitFor(() => expect(sent(method, path)).toHaveLength(1))
  return bodyOf(sent(method, path)[0]) as Sent
}

/** Selects the register's row, and waits for the form that shows it. */
async function select(user: ReturnType<typeof userEvent.setup>) {
  await user.click(await screen.findByRole('gridcell', { name: 'Canary Shop' }))
  return entryForm('Selected transaction')
}

async function edit(user: ReturnType<typeof userEvent.setup>) {
  const shown = await select(user)
  await user.click(within(shown).getByRole('button', { name: 'Edit' }))
  return entryForm('Edit transaction')
}

describe('classifications', () => {
  it('has no fields in a book without them', async () => {
    classifications = []
    renderPage()
    const form = await entryForm()
    await waitFor(() => expect(sent('GET', '/api/classifications')).toHaveLength(1))
    expect(within(form).queryByLabelText('Canary Property')).toBeNull()
  })

  it('finds a value by part of its path, and saves it', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await screen.findByLabelText('Canary Property', { selector: 'input' })
    await pick(user, field(form, 'Canary Property'), 'shed', 'Canary House : Canary Shed')
    await user.type(field(form, 'Amount'), '5{Enter}')
    const body = await saved()
    expect(body.classifications).toEqual([{ classificationUid: 'k-property', valueUid: 'v-shed' }])
    expect(body.splits[0]).not.toHaveProperty('classifications')
  })

  it('has them for a transfer', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await screen.findByLabelText('Canary Person', { selector: 'input' })
    await user.click(within(form).getByRole('radio', { name: 'Transfer' }))
    expect(field(form, 'Canary Person')).toBeInTheDocument()
  })

  it('creates a value from the field', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'POST' && c.path === '/api/classifications/{uid}/values'
        ? { data: value('v-new', ['Canary Boat']), status: 201 }
        : undefined
    renderPage()
    const form = await entryForm()
    await screen.findByLabelText('Canary Property', { selector: 'input' })
    await pick(
      user,
      field(form, 'Canary Property'),
      'Canary Boat',
      'Create “Canary Boat” in Canary Property…',
    )
    const dialog = await screen.findByRole('dialog', { name: 'New Canary Property value' })
    await user.click(within(dialog).getByRole('button', { name: 'Create' }))
    await waitFor(() => expect(field(form, 'Canary Property')).toHaveValue('Canary Boat'))
    const [made] = sent('POST', '/api/classifications/{uid}/values')
    expect(made.init).toMatchObject({
      params: { path: { uid: 'k-property' } },
      body: { name: 'Canary Boat' },
    })
  })

  it('shows the values of a selected row, the line’s own in place of the transaction’s', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.path === '/api/transactions/{uid}'
        ? { data: tagged([HOUSE, KIM], [assigned('k-property', 'v-shed', 'Canary Shed')]) }
        : undefined
    renderPage()
    const form = await select(user)
    await waitFor(() => expect(field(form, 'Canary Property')).toHaveValue('Canary Shed'))
    expect(field(form, 'Canary Person')).toHaveValue('Canary Kim')
  })

  it('cannot be changed while a save is pending', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'POST' && c.path === '/api/accounts/{uid}/transactions'
        ? new Promise<Answer>(() => {})
        : undefined
    renderPage()
    const form = await entryForm()
    await screen.findByLabelText('Canary Property', { selector: 'input' })
    await user.type(field(form, 'Amount'), '5')
    await user.type(field(form, 'Canary Property'), '{Enter}')
    await within(form).findByLabelText('Saving')
    const property = field(form, 'Canary Property')
    expect(property).toHaveAttribute('readonly')
    expect(property).toHaveFocus()
    await user.keyboard('shed')
    expect(property).toHaveValue('')
  })

  it('removes a value that is cleared, from the transaction and its only line', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/transactions/{uid}'
        ? { data: tagged([KIM], [HOUSE]) }
        : undefined
    renderPage()
    const form = await edit(user)
    await waitFor(() => expect(field(form, 'Canary Property')).toHaveValue('Canary House'))
    await user.clear(field(form, 'Canary Property'))
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    const body = await saved('PUT', '/api/transactions/{uid}')
    expect(body.classifications).toEqual([{ classificationUid: 'k-person', valueUid: 'v-kim' }])
    expect(body.splits[0].classifications).toEqual([])
  })

  it('fills the values of the payee’s last transaction', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? { data: fillAnswer('this_account', { transaction: tagged([HOUSE], [KIM]) }) }
        : undefined
    renderPage()
    const form = await entryForm()
    await screen.findByLabelText('Canary Property', { selector: 'input' })
    await pick(user, field(form, 'Payee'), 'shop', 'Canary Shop')
    await waitFor(() => expect(field(form, 'Canary Person')).toHaveValue('Canary Kim'))
    expect(field(form, 'Canary Property')).toHaveValue('Canary House')
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    const body = await saved()
    expect(body.classifications).toEqual([{ classificationUid: 'k-property', valueUid: 'v-house' }])
    expect(body.splits[0].classifications).toEqual([
      { classificationUid: 'k-person', valueUid: 'v-kim' },
    ])
  })

  it('keeps a value chosen before the payee, whatever the fill’s line has', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? { data: fillAnswer('this_account', { transaction: tagged([], [HOUSE]) }) }
        : undefined
    renderPage()
    const form = await entryForm()
    await screen.findByLabelText('Canary Property', { selector: 'input' })
    await pick(user, field(form, 'Canary Property'), 'shed', 'Canary House : Canary Shed')
    await pick(user, field(form, 'Payee'), 'shop', 'Canary Shop')
    await waitFor(() => expect(field(form, 'Amount')).toHaveValue('12.34'))
    expect(field(form, 'Canary Property')).toHaveValue('Canary House : Canary Shed')
  })

  it('keeps a value chosen before the payee over those of a filled split’s lines', async () => {
    const user = userEvent.setup()
    const line = detail().splits[0]
    handler = (c) =>
      c.path === '/api/payees/{uid}/last'
        ? {
            data: fillAnswer('this_account', {
              transaction: detail({
                splits: [
                  { ...line, amountCents: -1000, classifications: [HOUSE] },
                  { ...line, uid: 's-2', amountCents: -234, classifications: [HOUSE, KIM] },
                ],
              }),
            }),
          }
        : undefined
    renderPage()
    const form = await entryForm()
    await screen.findByLabelText('Canary Property', { selector: 'input' })
    await pick(user, field(form, 'Canary Property'), 'shed', 'Canary House : Canary Shed')
    await pick(user, field(form, 'Payee'), 'shop', 'Canary Shop')
    await waitFor(() => expect(field(form, 'Amount')).toHaveValue('12.34'))
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    const body = await saved()
    expect(body.classifications).toEqual([{ classificationUid: 'k-property', valueUid: 'v-shed' }])
    expect(body.splits[0].classifications).toEqual([])
    expect(body.splits[1].classifications).toEqual([
      { classificationUid: 'k-person', valueUid: 'v-kim' },
    ])
  })

  it('has fields on each split line', async () => {
    const user = userEvent.setup()
    renderPage()
    const form = await entryForm()
    await screen.findByLabelText('Canary Property', { selector: 'input' })
    await user.type(field(form, 'Amount'), '10')
    await user.click(within(form).getByRole('button', { name: 'Split' }))
    const dialog = await screen.findByRole('dialog', { name: 'Split lines' })
    await user.type(field(dialog, 'Line 1: Amount'), '{Control>}a{/Control}4')
    await user.type(field(dialog, 'Line 2: Amount'), '6')
    await pick(user, field(dialog, 'Line 2: Canary Person'), 'kim', 'Canary Kim')
    await user.click(within(dialog).getByRole('button', { name: 'Done' }))
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    const body = await saved()
    expect(body.splits[0]).not.toHaveProperty('classifications')
    expect(body.splits[1].classifications).toEqual([
      { classificationUid: 'k-person', valueUid: 'v-kim' },
    ])
  })
})
