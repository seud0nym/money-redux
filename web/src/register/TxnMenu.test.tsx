import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { useEffect } from 'react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { FORMAT_SETTINGS_KEY, FormatSettingsProvider } from '../settings/FormatSettings'
import { seedCurrencies } from '../test/currencies'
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
const BROKER = 'a-broker'
const EURO = 'a-euro'

const accounts = [
  { uid: ACCOUNT, name: 'Canary Cheque', kind: 'bank', currency: 'USD', closed: false },
  { uid: SAVINGS, name: 'Canary Savings', kind: 'bank', currency: 'USD', closed: false },
  { uid: BROKER, name: 'Canary Broker', kind: 'investment', currency: 'USD', closed: false },
  { uid: EURO, name: 'Canary Euro', kind: 'bank', currency: 'EUR', closed: false },
].map((a) => ({
  ...a,
  balanceCents: 0,
  availableCents: 0,
  clearedBalanceCents: 0,
  favourite: false,
}))

interface Row {
  uid: string
  postedOn: string
  payeeName: string
  memo: string
  amountCents: number
  clearedState: string
  voided: boolean
  version: number
  investment: boolean
  transfer: { accountUid: string; accountName: string; txnUid: string } | null
}

function row(uid: string, payeeName: string, version: number, over: Partial<Row> = {}) {
  return {
    uid,
    postedOn: '2024-03-01',
    kind: 'standard',
    number: null,
    payeeUid: `p-${uid}`,
    payeeName,
    memo: `${payeeName} memo`,
    amountCents: -1234,
    clearedState: 'uncleared',
    voided: false,
    version,
    runningBalanceCents: 10000,
    splitCount: 1,
    categoryUid: 'c-power',
    categoryPath: ['Canary Power'],
    transfer: null,
    investment: false,
    ...over,
  }
}

// In register order: the keyboard reaches a row by its index.
const ROWS = [
  row('t-open', 'Canary Uncleared', 101),
  row('t-cleared', 'Canary Ticked', 102, { clearedState: 'cleared' }),
  row('t-rec', 'Canary Balanced', 103, { clearedState: 'reconciled' }),
  row('t-void', 'Canary Voided', 104, { clearedState: 'cleared', voided: true }),
  row('t-recvoid', 'Canary Balanced Void', 105, { clearedState: 'reconciled', voided: true }),
  row('t-xfer', 'Canary Mover', 106, {
    transfer: { accountUid: SAVINGS, accountName: 'Canary Savings', txnUid: 't-other-side' },
  }),
  row('t-inv', 'Canary Dividend', 107, {
    investment: true,
    amountCents: 4200,
    transfer: { accountUid: BROKER, accountName: 'Canary Broker', txnUid: 't-activity' },
  }),
]

const SAVINGS_ROWS = [
  row('t-same-day', 'Canary Same Day', 201, { postedOn: '2024-02-10' }),
  row('t-other-side', 'Canary Other Side', 202, { postedOn: '2024-02-10', amountCents: 1234 }),
  row('t-later', 'Canary Later', 203, { postedOn: '2024-12-31' }),
]

/** One category line of a transaction, as GET /api/transactions/{uid} gives it. */
function splitOf(uid: string, amountCents: number, over: Record<string, unknown> = {}) {
  return {
    uid,
    amountCents,
    categoryUid: 'c-power',
    categoryPath: ['Canary Power'],
    memo: 'Canary line',
    transferAccountUid: null,
    transferTxnUid: null,
    transferAmountCents: null,
    investmentCash: false,
    ...over,
  }
}

function detail(uid: string, overrides: Record<string, unknown> = {}) {
  const side = SAVINGS_ROWS.find((r) => r.uid === uid)
  const r = side ?? ROWS.find((x) => x.uid === uid)!
  return {
    uid,
    accountUid: side ? SAVINGS : ACCOUNT,
    postedOn: r.postedOn,
    kind: 'standard',
    number: '101',
    payeeUid: r.payeeUid,
    payeeName: r.payeeName,
    memo: r.memo,
    amountCents: r.amountCents,
    clearedState: r.clearedState,
    voided: r.voided,
    imported: false,
    // Not the row's, so that a write shows which it sent.
    version: r.version + 800,
    splits: [splitOf(`s-${uid}`, r.amountCents)],
    ...overrides,
  }
}

function query(c: Call): Record<string, unknown> {
  return ((c.init.params as { query?: Record<string, unknown> })?.query ?? {}) as Record<
    string,
    unknown
  >
}

function pathUid(c: Call): string {
  return (c.init.params as { path: { uid: string } }).path.uid
}

function page(accountUid: string, rows: unknown[]) {
  return {
    accountUid,
    currency: 'USD',
    startBalanceCents: 0,
    totalRows: rows.length,
    firstIndex: 0,
    rows,
    prevCursor: null,
    nextCursor: null,
  }
}

function defaults(c: Call): Answer {
  switch (`${c.method} ${c.path}`) {
    case 'GET /api/accounts/{uid}':
      return { data: accounts.find((a) => a.uid === pathUid(c)) }
    case 'GET /api/accounts':
      return { data: { groups: [], accounts } }
    case 'GET /api/accounts/{uid}/register':
      if (pathUid(c) !== SAVINGS) return { data: page(ACCOUNT, ROWS) }
      // The rows before a jump: none. The newest rows: without the one jumped to.
      if (query(c).to) return { data: page(SAVINGS, []) }
      return {
        data: page(SAVINGS, query(c).from ? SAVINGS_ROWS : [SAVINGS_ROWS[2]]),
      }
    case 'GET /api/payees':
      return { data: { payees: [] } }
    case 'GET /api/classifications':
      return { data: { classifications: [] } }
    case 'GET /api/categories':
      return { data: { categories: [] } }
    case 'GET /api/transactions/{uid}':
      return { data: detail(pathUid(c)) }
    case 'PUT /api/transactions/{uid}':
      return { data: detail(pathUid(c)) }
    case 'POST /api/transactions/{uid}/move':
      return { data: detail(pathUid(c)) }
    case 'POST /api/accounts/{uid}/transactions':
      return { data: detail('t-open') }
    case 'DELETE /api/transactions/{uid}':
      return { status: 204 }
  }
  throw new Error(`unexpected ${c.method} ${c.path}`)
}

function sent(method: string, path: string): Call[] {
  return calls.filter((c) => c.method === method && c.path === path)
}

const puts = () => sent('PUT', '/api/transactions/{uid}')
const registerReads = () => sent('GET', '/api/accounts/{uid}/register')
const writes = () => calls.filter((c) => c.method !== 'GET')

/** Every address the page has been at. */
const visited: string[] = []

function Visits() {
  const { pathname, search } = useLocation()
  useEffect(() => {
    visited.push(pathname + search)
  }, [pathname, search])
  return null
}

let lastClient: ReturnType<typeof createQueryClient>

/** Stands in for the new bill form: says how it was come to. */
function BillForm() {
  const { search, state } = useLocation()
  return <p data-testid="bill" data-came={[search, (state as { back: string }).back].join(' ')} />
}

const theBill = async () => (await screen.findByTestId('bill')).dataset.came
const billOf = (uid: string) => `?from=${uid} /accounts/${ACCOUNT}?txn=${uid}`
const recurBox = () => screen.getByRole('checkbox', { name: 'Make recurring' })

function renderPage(at = `/accounts/${ACCOUNT}`) {
  const client = createQueryClient()
  lastClient = client
  seedCurrencies(client)
  client.setQueryData(FORMAT_SETTINGS_KEY, {
    locale: 'en-US',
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
            <MemoryRouter initialEntries={[at]}>
              <Visits />
              <Routes>
                <Route path="/accounts/:uid" element={<RegisterPage />} />
                <Route path="/bills/new" element={<BillForm />} />
              </Routes>
            </MemoryRouter>
          </FormatSettingsProvider>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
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
  visited.length = 0
  handler = () => undefined
})

afterEach(() => {
  vi.useRealTimers()
})

type How = 'mouse' | 'keyboard'
const BOTH: How[] = ['mouse', 'keyboard']
type User = ReturnType<typeof userEvent.setup>

const MENU = { name: 'Transaction options' }
const NOT_FOUND =
  'That transaction could not be found in this account. The newest transactions are shown instead.'
const DISCARD = 'Discard what you have typed?'

async function theGrid() {
  const grid = await screen.findByRole('grid', { name: 'Register' })
  await waitFor(() => expect(within(grid).getAllByRole('row').length).toBeGreaterThan(1))
  return grid
}

/** The register row with this payee, once it is shown and the entry form is there too. */
async function rowFor(payee: string) {
  const grid = await theGrid()
  const cell = await within(grid).findByText(payee)
  await screen.findByRole('form', { name: /transaction$/ })
  return cell.closest<HTMLElement>('[role="row"]')!
}

const theMenu = () => screen.findByRole('menu', MENU)
const noMenu = () => waitFor(() => expect(screen.queryByRole('menu')).toBeNull())
const settle = () => act(() => new Promise<void>((r) => setTimeout(r, 50)))

const item = (menu: HTMLElement, name: string) => within(menu).getByRole('menuitem', { name })
const radio = (menu: HTMLElement, name: string) => within(menu).getByRole('menuitemradio', { name })

function isDisabled(el: HTMLElement) {
  return el.matches(':disabled') || el.getAttribute('aria-disabled') === 'true'
}

/** Moves to a row by the keys, from the top. */
async function moveTo(user: User, payee: string) {
  await rowFor(payee)
  const grid = await theGrid()
  grid.focus()
  const all = [...ROWS, ...SAVINGS_ROWS]
  const index = all.findIndex((r) => r.payeeName === payee)
  await user.keyboard('{Home}' + '{ArrowDown}'.repeat(index))
}

async function openMenu(how: How, user: User, payee: string) {
  if (how === 'mouse') {
    fireEvent.contextMenu(await rowFor(payee))
  } else {
    await moveTo(user, payee)
    await user.keyboard('{Shift>}{F10}{/Shift}')
  }
  return theMenu()
}

async function choose(how: How, user: User, target: HTMLElement) {
  if (how === 'mouse') {
    await user.click(target)
    return
  }
  for (let i = 0; i < 12 && document.activeElement !== target; i++) {
    await user.keyboard('{ArrowDown}')
  }
  expect(target).toHaveFocus()
  await user.keyboard('{Enter}')
}

function memoOf(form: HTMLElement) {
  return within(form).getByLabelText('Memo', { selector: 'input' })
}

async function expectShown(payee: string) {
  const form = await screen.findByRole('form', { name: 'Selected transaction' })
  await waitFor(() => expect(memoOf(form)).toHaveValue(`${payee} memo`))
  return form
}

async function typeInNewEntry(user: User) {
  const form = await screen.findByRole('form', { name: 'New transaction' })
  await user.type(memoOf(form), 'Canary typed')
  return form
}

describe('opening the menu', () => {
  it('right click opens it at the row and stops the browser menu', async () => {
    renderPage()
    const notPrevented = fireEvent.contextMenu(await rowFor('Canary Ticked'))
    expect(notPrevented).toBe(false)
    expect(await theMenu()).toBeInTheDocument()
  })

  it('right click selects the row and shows it in the form', async () => {
    renderPage()
    const target = await rowFor('Canary Ticked')
    fireEvent.contextMenu(target)
    await theMenu()
    expect(await rowFor('Canary Ticked')).toHaveAttribute('aria-selected', 'true')
    await expectShown('Canary Ticked')
  })

  it('right click with something typed in a new entry keeps it and asks nothing', async () => {
    const user = userEvent.setup()
    renderPage()
    await rowFor('Canary Ticked')
    const form = await typeInNewEntry(user)
    fireEvent.contextMenu(await rowFor('Canary Ticked'))
    await theMenu()
    expect(await rowFor('Canary Ticked')).toHaveAttribute('aria-selected', 'true')
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(memoOf(form)).toHaveValue('Canary typed')
  })

  it('right click on the header row does not open it', async () => {
    renderPage()
    await rowFor('Canary Ticked')
    fireEvent.contextMenu(screen.getByRole('columnheader', { name: 'Payee' }))
    await settle()
    expect(screen.queryByRole('menu')).toBeNull()
  })

  it.each([
    ['the menu key', '{ContextMenu}'],
    ['Shift+F10', '{Shift>}{F10}{/Shift}'],
  ])('%s opens it for the selected row', async (_, keys) => {
    const user = userEvent.setup()
    renderPage()
    await moveTo(user, 'Canary Mover')
    await user.keyboard(keys)
    const menu = await theMenu()
    expect(item(menu, 'Go to account: Canary Savings')).toBeInTheDocument()
  })

  it('the Options button in the selected transaction form opens it for that row', async () => {
    const user = userEvent.setup()
    renderPage()
    await user.click(await rowFor('Canary Mover'))
    const form = await expectShown('Canary Mover')
    await user.click(within(form).getByRole('button', { name: 'Options' }))
    const menu = await theMenu()
    expect(item(menu, 'Go to account: Canary Savings')).toBeInTheDocument()
  })

  it('the Options button opens it from the keyboard, and Escape returns focus to it', async () => {
    const user = userEvent.setup()
    renderPage()
    await user.click(await rowFor('Canary Ticked'))
    const form = await expectShown('Canary Ticked')
    const options = within(form).getByRole('button', { name: 'Options' })
    options.focus()
    await user.keyboard('{Enter}')
    await theMenu()
    await user.keyboard('{Escape}')
    await noMenu()
    await waitFor(() => expect(options).toHaveFocus())
  })

  it('the Options button is disabled in the new and edit forms', async () => {
    const user = userEvent.setup()
    renderPage()
    await rowFor('Canary Ticked')
    const fresh = screen.getByRole('form', { name: 'New transaction' })
    expect(isDisabled(within(fresh).getByRole('button', { name: 'Options' }))).toBe(true)
    await moveTo(user, 'Canary Ticked')
    await user.keyboard('{Enter}')
    const edit = await screen.findByRole('form', { name: 'Edit transaction' })
    expect(isDisabled(within(edit).getByRole('button', { name: 'Options' }))).toBe(true)
  })

  it.each(BOTH)('Escape closes it and gives focus back to the grid (%s)', async (how) => {
    const user = userEvent.setup()
    renderPage()
    await openMenu(how, user, 'Canary Ticked')
    await user.keyboard('{Escape}')
    await noMenu()
    const grid = await theGrid()
    await waitFor(() => expect(grid).toHaveFocus())
    expect(writes()).toHaveLength(0)
  })
})

describe('opening the menu by touch', () => {
  const START = { clientX: 100, clientY: 100 }

  async function touch() {
    renderPage()
    const target = await rowFor('Canary Ticked')
    vi.useFakeTimers()
    fireEvent.touchStart(target, { touches: [START] })
    return target
  }

  const wait = (ms: number) => act(() => void vi.advanceTimersByTime(ms))

  it('a touch held for 500 ms opens it, and not before', async () => {
    await touch()
    wait(499)
    expect(screen.queryByRole('menu')).toBeNull()
    wait(1)
    vi.useRealTimers()
    expect(await theMenu()).toBeInTheDocument()
    expect(await rowFor('Canary Ticked')).toHaveAttribute('aria-selected', 'true')
  })

  it('a finger that moves a little still opens it', async () => {
    const target = await touch()
    fireEvent.touchMove(target, { touches: [{ clientX: 105, clientY: 103 }] })
    wait(500)
    vi.useRealTimers()
    expect(await theMenu()).toBeInTheDocument()
  })

  it.each([
    ['across', { clientX: 111, clientY: 100 }],
    ['down', { clientX: 100, clientY: 111 }],
    ['up', { clientX: 100, clientY: 89 }],
  ])('a finger that moves more than 10px %s does not open it', async (_, to) => {
    const target = await touch()
    fireEvent.touchMove(target, { touches: [to] })
    wait(1000)
    vi.useRealTimers()
    await settle()
    expect(screen.queryByRole('menu')).toBeNull()
  })

  it('a finger lifted early does not open it', async () => {
    const target = await touch()
    wait(400)
    fireEvent.touchEnd(target, { touches: [], changedTouches: [START] })
    wait(1000)
    vi.useRealTimers()
    await settle()
    expect(screen.queryByRole('menu')).toBeNull()
  })
})

describe('the items offered', () => {
  const present: [string, string][] = [
    ['Canary Uncleared', 'Unreconciled'],
    ['Canary Ticked', 'Cleared'],
    ['Canary Balanced', 'Reconciled'],
    ['Canary Voided', 'Void'],
    ['Canary Balanced Void', 'Void'],
  ]

  it.each(present)('%s has %s marked as its present state', async (payee, state) => {
    const user = userEvent.setup()
    renderPage()
    const menu = await openMenu('mouse', user, payee)
    const group = within(menu).getByRole('group', { name: 'Mark as' })
    const names = ['Unreconciled', 'Cleared', 'Void']
    if (state === 'Reconciled') names.push('Reconciled')
    expect(within(group).getAllByRole('menuitemradio')).toHaveLength(names.length)
    for (const name of names) {
      expect(within(group).getByRole('menuitemradio', { name })).toHaveAttribute(
        'aria-checked',
        String(name === state),
      )
    }
  })

  it('a transaction that is not a transfer has no Go to account', async () => {
    const user = userEvent.setup()
    renderPage()
    const menu = await openMenu('mouse', user, 'Canary Ticked')
    expect(within(menu).queryByRole('menuitem', { name: /^Go to account/ })).toBeNull()
    for (const name of ['Edit', 'Delete', 'Find a transaction']) {
      expect(isDisabled(item(menu, name))).toBe(false)
    }
    expect(within(menu).queryByText('Investment activity cannot be changed here.')).toBeNull()
  })

  it("an investment's cash cannot be edited, deleted or marked, and the menu says why", async () => {
    const user = userEvent.setup()
    renderPage()
    const menu = await openMenu('mouse', user, 'Canary Dividend')
    expect(
      within(menu).getByText('Investment activity cannot be changed here.'),
    ).toBeInTheDocument()
    expect(isDisabled(item(menu, 'Edit'))).toBe(true)
    expect(isDisabled(item(menu, 'Delete'))).toBe(true)
    for (const name of ['Unreconciled', 'Cleared', 'Void']) {
      expect(isDisabled(radio(menu, name))).toBe(true)
    }
    expect(isDisabled(item(menu, 'Go to account: Canary Broker'))).toBe(false)
    fireEvent.click(radio(menu, 'Void'))
    fireEvent.click(item(menu, 'Delete'))
    await settle()
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(writes()).toHaveLength(0)
  })

  it.each(BOTH)("goes to the account of an investment's cash (%s)", async (how) => {
    const user = userEvent.setup()
    renderPage()
    const menu = await openMenu(how, user, 'Canary Dividend')
    await choose(how, user, item(menu, 'Go to account: Canary Broker'))
    await waitFor(() => expect(visited).toContain(`/accounts/${BROKER}?txn=t-activity`))
  })
})

describe('Edit and Delete', () => {
  it.each(BOTH)('Edit opens the row in the edit form (%s)', async (how) => {
    const user = userEvent.setup()
    renderPage()
    const menu = await openMenu(how, user, 'Canary Ticked')
    await choose(how, user, item(menu, 'Edit'))
    const form = await screen.findByRole('form', { name: 'Edit transaction' })
    await waitFor(() => expect(memoOf(form)).toHaveValue('Canary Ticked memo'))
    expect(screen.queryByRole('menu')).toBeNull()
  })

  it.each(BOTH)('Delete asks, then deletes at the version of the row (%s)', async (how) => {
    const user = userEvent.setup()
    renderPage()
    const menu = await openMenu(how, user, 'Canary Ticked')
    await choose(how, user, item(menu, 'Delete'))
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    expect(writes()).toHaveLength(0)
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))
    await waitFor(() => expect(sent('DELETE', '/api/transactions/{uid}')).toHaveLength(1))
    expect(sent('DELETE', '/api/transactions/{uid}')[0].init.params).toEqual({
      path: { uid: 't-cleared' },
      query: { version: 102 },
    })
  })
})

describe('Find a transaction', () => {
  const filter = () => screen.getByRole('textbox', { name: 'Filter' })

  it.each(BOTH)('the menu item puts the focus in the filter (%s)', async (how) => {
    const user = userEvent.setup()
    renderPage()
    const menu = await openMenu(how, user, 'Canary Ticked')
    await choose(how, user, item(menu, 'Find a transaction'))
    await noMenu()
    await settle()
    expect(filter()).toHaveFocus()
  })

  it('Ctrl+F goes to the filter, and a second one is left to the browser', async () => {
    renderPage()
    await rowFor('Canary Ticked')
    const grid = await theGrid()
    grid.focus()
    expect(fireEvent.keyDown(grid, { key: 'f', code: 'KeyF', ctrlKey: true })).toBe(false)
    expect(filter()).toHaveFocus()
    expect(fireEvent.keyDown(filter(), { key: 'f', code: 'KeyF', ctrlKey: true })).toBe(true)
  })

  it('Ctrl+F in the menu closes it and goes to the filter', async () => {
    const user = userEvent.setup()
    renderPage()
    await openMenu('mouse', user, 'Canary Ticked')
    await waitFor(() => expect(document.activeElement?.closest('[role="menu"]')).not.toBeNull())
    await user.keyboard('{Control>}f{/Control}')
    await noMenu()
    expect(filter()).toHaveFocus()
  })

  it('Ctrl+F works from outside the register', async () => {
    const user = userEvent.setup()
    renderPage()
    await rowFor('Canary Ticked')
    await user.keyboard('{Control>}f{/Control}')
    expect(filter()).toHaveFocus()
  })

  it('Ctrl+F while a dialog is open is left to the browser', async () => {
    const user = userEvent.setup()
    renderPage()
    await moveTo(user, 'Canary Ticked')
    await user.keyboard('{Delete}')
    const dialog = await screen.findByRole('dialog', { name: 'Delete transaction' })
    const cancel = within(dialog).getByRole('button', { name: 'Cancel' })
    expect(fireEvent.keyDown(cancel, { key: 'f', code: 'KeyF', ctrlKey: true })).toBe(true)
    expect(screen.getByRole('textbox', { name: 'Filter', hidden: true })).not.toHaveFocus()
  })
})

describe('Mark as', () => {
  async function mark(how: How, user: User, payee: string, state: string) {
    const menu = await openMenu(how, user, payee)
    await choose(how, user, radio(menu, state))
  }

  const changes: [string, string, string, number, string, boolean][] = [
    ['Canary Ticked', 'Unreconciled', 't-cleared', 102, 'uncleared', false],
    ['Canary Uncleared', 'Cleared', 't-open', 101, 'cleared', false],
    ['Canary Uncleared', 'Void', 't-open', 101, 'uncleared', true],
    ['Canary Ticked', 'Void', 't-cleared', 102, 'cleared', true],
    ['Canary Voided', 'Unreconciled', 't-void', 104, 'uncleared', false],
    ['Canary Voided', 'Cleared', 't-void', 104, 'cleared', false],
    ['Canary Balanced', 'Void', 't-rec', 103, 'reconciled', true],
    ['Canary Balanced', 'Cleared', 't-rec', 103, 'cleared', false],
  ]

  describe.each(BOTH)('by %s', (how) => {
    it.each(changes)('%s marked %s', async (payee, state, uid, version, clearedState, voided) => {
      const user = userEvent.setup()
      renderPage()
      await mark(how, user, payee, state)
      await waitFor(() => expect(puts()).toHaveLength(1))
      expect(puts()[0].init.params).toEqual({ path: { uid }, query: { version } })
      expect(puts()[0].init.body).toMatchObject({ clearedState, voided })
    })
  })

  it.each([
    ['Canary Uncleared', 'Unreconciled'],
    ['Canary Ticked', 'Cleared'],
    ['Canary Balanced', 'Reconciled'],
    ['Canary Voided', 'Void'],
  ])('choosing the present state of %s (%s) sends nothing', async (payee, state) => {
    const user = userEvent.setup()
    renderPage()
    await mark('mouse', user, payee, state)
    await settle()
    expect(writes()).toHaveLength(0)
    expect(screen.queryByRole('dialog')).toBeNull()
  })

  it('reads the transaction and sends everything of it back', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/transactions/{uid}'
        ? {
            data: detail('t-cleared', {
              postedOn: '2024-12-31',
              amountCents: -3000,
              classifications: [{ classificationUid: 'k-1', itemUid: 'i-1' }],
              splits: [
                splitOf('s-1', -1001, { memo: 'Canary first' }),
                splitOf('s-2', -1999, {
                  categoryUid: null,
                  categoryPath: [],
                  memo: null,
                  transferAccountUid: EURO,
                  transferTxnUid: 't-euro',
                  transferAmountCents: 1837,
                }),
                splitOf('s-3', 0, { categoryUid: null, categoryPath: [], memo: null }),
              ],
            }),
          }
        : undefined
    renderPage()
    await mark('mouse', user, 'Canary Ticked', 'Unreconciled')
    await waitFor(() => expect(puts()).toHaveLength(1))
    expect(sent('GET', '/api/transactions/{uid}').map(pathUid)).toContain('t-cleared')

    const body = puts()[0].init.body as Record<string, unknown> & {
      splits: Record<string, unknown>[]
    }
    expect(body).toMatchObject({
      postedOn: '2024-12-31',
      number: '101',
      payeeUid: 'p-t-cleared',
      memo: 'Canary Ticked memo',
      amountCents: -3000,
      currencyCode: 'USD',
      clearedState: 'uncleared',
      voided: false,
    })
    expect(body.newPayeeName ?? null).toBeNull()
    expect(body).not.toHaveProperty('classifications')
    const plain = {
      transferAccountUid: null,
      transferAmountCents: null,
      transferCurrencyCode: null,
    }
    expect(body.splits).toEqual([
      { uid: 's-1', amountCents: -1001, categoryUid: 'c-power', memo: 'Canary first', ...plain },
      {
        uid: 's-2',
        amountCents: -1999,
        categoryUid: null,
        memo: null,
        transferAccountUid: EURO,
        transferAmountCents: 1837,
        transferCurrencyCode: 'EUR',
      },
      { uid: 's-3', amountCents: 0, categoryUid: null, memo: null, ...plain },
    ])
    for (const s of body.splits) expect(s).not.toHaveProperty('classifications')
  })

  it('a transfer in the same currency is sent without another amount', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/transactions/{uid}'
        ? {
            data: detail('t-xfer', {
              splits: [
                splitOf('s-x', -1234, {
                  categoryUid: null,
                  categoryPath: [],
                  transferAccountUid: SAVINGS,
                  transferTxnUid: 't-other-side',
                }),
              ],
            }),
          }
        : undefined
    renderPage()
    await mark('mouse', user, 'Canary Mover', 'Cleared')
    await waitFor(() => expect(puts()).toHaveLength(1))
    expect((puts()[0].init.body as { splits: unknown[] }).splits).toEqual([
      {
        uid: 's-x',
        amountCents: -1234,
        categoryUid: null,
        memo: 'Canary line',
        transferAccountUid: SAVINGS,
        transferAmountCents: null,
        transferCurrencyCode: null,
      },
    ])
  })

  it('an amount too large to be read exactly is refused, and nothing is sent', async () => {
    const user = userEvent.setup()
    const tooLarge = Number.MAX_SAFE_INTEGER + 1
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/transactions/{uid}'
        ? {
            data: detail('t-open', {
              amountCents: tooLarge,
              splits: [splitOf('s-1', tooLarge)],
            }),
          }
        : undefined
    renderPage()
    await mark('mouse', user, 'Canary Uncleared', 'Cleared')
    const dialog = await screen.findByRole('dialog', { name: 'The transaction was not changed' })
    expect(within(dialog).getByText('Amount is not a valid amount.')).toBeInTheDocument()
    expect(writes()).toHaveLength(0)
  })

  it('nothing can be marked until the account is read', async () => {
    let finish = () => {}
    const read = new Promise<void>((resolve) => {
      finish = resolve
    })
    handler = async (c) => {
      if (c.path === '/api/accounts/{uid}') await read
      return undefined
    }
    renderPage()
    const cell = await within(await theGrid()).findByText('Canary Uncleared')
    fireEvent.contextMenu(cell)
    const menu = await theMenu()
    expect(isDisabled(radio(menu, 'Cleared'))).toBe(true)
    finish()
    await waitFor(() => expect(isDisabled(radio(menu, 'Cleared'))).toBe(false))
  })

  it('another transaction cannot be marked until the first is done', async () => {
    const user = userEvent.setup()
    let finish = () => {}
    const saved = new Promise<void>((resolve) => {
      finish = resolve
    })
    handler = async (c) => {
      if (c.method === 'PUT') await saved
      return undefined
    }
    renderPage()
    await mark('mouse', user, 'Canary Uncleared', 'Cleared')
    await waitFor(() => expect(puts()).toHaveLength(1))
    const menu = await openMenu('mouse', user, 'Canary Ticked')
    for (const name of ['Unreconciled', 'Cleared', 'Void']) {
      expect(isDisabled(radio(menu, name))).toBe(true)
    }
    expect(isDisabled(item(menu, 'Edit'))).toBe(false)
    finish()
    await waitFor(() => expect(isDisabled(radio(menu, 'Void'))).toBe(false))
    await user.click(radio(menu, 'Void'))
    await waitFor(() => expect(puts()).toHaveLength(2))
  })

  const TITLE = 'Change a reconciled transaction'
  const asks: Handler = (c) =>
    c.method === 'PUT' && String(query(c).confirmReconciled) !== '123'
      ? {
          error: {
            code: 'TXN_RECONCILED',
            params: {
              confirm: '123',
              statementOn: '2024-03-31',
              accountUid: ACCOUNT,
              withoutStatement: '0',
            },
          },
          status: 409,
        }
      : undefined

  it.each(BOTH)('leaving Reconciled asks, and Change anyway sends again (%s)', async (how) => {
    const user = userEvent.setup()
    handler = asks
    renderPage()
    await mark(how, user, 'Canary Balanced', 'Unreconciled')
    const dialog = await screen.findByRole('dialog', { name: TITLE })
    expect(within(dialog).getByText(/statement of 3\/31\/24 for Canary Cheque/)).toBeInTheDocument()
    await user.click(within(dialog).getByRole('button', { name: 'Change anyway' }))
    await waitFor(() => expect(puts()).toHaveLength(2))
    expect(query(puts()[0])).toEqual({ version: 103 })
    expect(query(puts()[1])).toEqual({ version: 103, confirmReconciled: 123 })
    expect(puts()[1].init.body).toEqual(puts()[0].init.body)
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  })

  it('Cancel at the reconciled question sends nothing more', async () => {
    const user = userEvent.setup()
    handler = asks
    renderPage()
    await mark('mouse', user, 'Canary Balanced', 'Void')
    const dialog = await screen.findByRole('dialog', { name: TITLE })
    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    await settle()
    expect(puts()).toHaveLength(1)
  })

  const NOT_CHANGED = 'The transaction was not changed'

  it('a stale refusal says so, and Reload reads the register again', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'PUT' ? { error: { code: 'STALE', params: {} }, status: 409 } : undefined
    renderPage()
    await mark('mouse', user, 'Canary Ticked', 'Void')
    const dialog = await screen.findByRole('dialog', { name: NOT_CHANGED })
    expect(
      within(dialog).getByText(
        'This transaction was changed elsewhere after it was opened. Reload it to see the change.',
      ),
    ).toBeInTheDocument()
    const before = registerReads().length
    await user.click(within(dialog).getByRole('button', { name: 'Reload' }))
    await waitFor(() => expect(registerReads().length).toBeGreaterThan(before))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(puts()).toHaveLength(1)
  })

  it('another refusal shows why, without Reload', async () => {
    const user = userEvent.setup()
    handler = (c) =>
      c.method === 'PUT'
        ? { error: { code: 'TRANSFER_IN_SPLIT', params: {} }, status: 409 }
        : undefined
    renderPage()
    await mark('mouse', user, 'Canary Ticked', 'Void')
    const dialog = await screen.findByRole('dialog', { name: NOT_CHANGED })
    expect(
      within(dialog).getByText(/^The other side of this transfer is one line of a split/),
    ).toBeInTheDocument()
    expect(within(dialog).queryByRole('button', { name: 'Reload' })).toBeNull()
  })
})

describe('Go to account', () => {
  const TO = 'Go to account: Canary Savings'
  const ADDRESS = `/accounts/${SAVINGS}?txn=t-other-side`

  /** The other register, read from the other side's date, with it selected. */
  async function expectAtOtherSide() {
    await expectShown('Canary Other Side')
    expect(await rowFor('Canary Other Side')).toHaveAttribute('aria-selected', 'true')
    expect(await rowFor('Canary Same Day')).toHaveAttribute('aria-selected', 'false')
    const grid = await theGrid()
    await waitFor(() => expect(grid).toHaveFocus())
    expect(sent('GET', '/api/transactions/{uid}').map(pathUid)).toContain('t-other-side')
    expect(
      registerReads().some(
        (c) =>
          pathUid(c) === SAVINGS &&
          query(c).from === '2024-02-10' &&
          query(c).direction === 'forward',
      ),
    ).toBe(true)
    expect(screen.queryByText(NOT_FOUND)).toBeNull()
  }

  it.each(BOTH)('opens the other account at the other side (%s)', async (how) => {
    const user = userEvent.setup()
    renderPage()
    const menu = await openMenu(how, user, 'Canary Mover')
    await choose(how, user, item(menu, TO))
    await waitFor(() => expect(visited).toContain(ADDRESS))
    await expectAtOtherSide()
  })

  it('an address naming a transaction opens at it', async () => {
    renderPage(ADDRESS)
    await expectAtOtherSide()
  })

  it('an editor opened there has the transaction as it is by then', async () => {
    const user = userEvent.setup()
    let memo = 'Canary before'
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/transactions/{uid}'
        ? { data: detail('t-other-side', { memo }) }
        : undefined
    renderPage(ADDRESS)
    await expectAtOtherSide()
    memo = 'Canary after'
    await user.keyboard('{Enter}')
    const form = await screen.findByRole('form', { name: 'Edit transaction' })
    expect(memoOf(form)).toHaveValue('Canary after')
  })

  it('asks before leaving something typed, and Keep typing stays', async () => {
    const user = userEvent.setup()
    renderPage()
    await rowFor('Canary Mover')
    const form = await typeInNewEntry(user)
    const menu = await openMenu('mouse', user, 'Canary Mover')
    await user.click(item(menu, TO))
    const dialog = await screen.findByRole('dialog', { name: DISCARD })
    // By its text: the dialog's close button has the same name.
    await user.click(within(dialog).getByText('Keep typing'))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(memoOf(form)).toHaveValue('Canary typed')
    expect(visited).not.toContain(ADDRESS)
  })

  it('Discard goes to the other side', async () => {
    const user = userEvent.setup()
    renderPage()
    await rowFor('Canary Mover')
    await typeInNewEntry(user)
    const menu = await openMenu('mouse', user, 'Canary Mover')
    await user.click(item(menu, TO))
    const dialog = await screen.findByRole('dialog', { name: DISCARD })
    await user.click(within(dialog).getByRole('button', { name: 'Discard' }))
    await waitFor(() => expect(visited).toContain(ADDRESS))
    await expectAtOtherSide()
  })

  it('reads on through more rows of the date than a page holds', async () => {
    handler = (c) => {
      if (c.path !== '/api/accounts/{uid}/register' || pathUid(c) !== SAVINGS) return undefined
      if (query(c).to) return undefined
      const more = query(c).cursor === 'c-more'
      const rows = more ? SAVINGS_ROWS.slice(1) : SAVINGS_ROWS.slice(0, 1)
      return { data: { ...page(SAVINGS, rows), nextCursor: more ? null : 'c-more' } }
    }
    renderPage(ADDRESS)
    await expectAtOtherSide()
  })

  it('is shown in the form too when reading on failed and is tried again', async () => {
    const user = userEvent.setup()
    let fails = true
    handler = (c) => {
      if (c.path !== '/api/accounts/{uid}/register' || pathUid(c) !== SAVINGS) return undefined
      if (query(c).to) return undefined
      const more = query(c).cursor === 'c-more'
      if (more && fails) return { error: { code: 'INTERNAL', params: {} }, status: 500 }
      const rows = more ? SAVINGS_ROWS.slice(1) : SAVINGS_ROWS.slice(0, 1)
      return { data: { ...page(SAVINGS, rows), nextCursor: more ? null : 'c-more' } }
    }
    renderPage(ADDRESS)
    const retry = await screen.findByRole('button', { name: 'Try again' })
    expect(screen.queryByRole('grid')).toBeNull()
    fails = false
    await user.click(retry)
    await expectShown('Canary Other Side')
    expect(await rowFor('Canary Other Side')).toHaveAttribute('aria-selected', 'true')
  })

  it('shows the newest rows and says so when it is gone by the time the register is read', async () => {
    handler = (c) =>
      c.path === '/api/accounts/{uid}/register' && query(c).from
        ? { data: page(SAVINGS, [SAVINGS_ROWS[0], SAVINGS_ROWS[2]]) }
        : undefined
    renderPage(ADDRESS)
    expect(await screen.findByText(NOT_FOUND)).toBeInTheDocument()
    await rowFor('Canary Later')
    await waitFor(() => expect(screen.queryByText('Canary Same Day')).toBeNull())
    expect(await theGrid()).not.toHaveFocus()
  })

  it('deleting it there does not say that it could not be found', async () => {
    const user = userEvent.setup()
    let deleted = false
    handler = (c) => {
      if (c.method === 'DELETE') deleted = true
      return deleted && c.path === '/api/accounts/{uid}/register' && query(c).from
        ? { data: page(SAVINGS, [SAVINGS_ROWS[0], SAVINGS_ROWS[2]]) }
        : undefined
    }
    renderPage(ADDRESS)
    await expectAtOtherSide()
    await user.keyboard('{Delete}')
    const dialog = await screen.findByRole('dialog')
    await user.click(within(dialog).getByRole('button', { name: 'Delete' }))
    await waitFor(() => expect(screen.queryByText('Canary Other Side')).toBeNull())
    await settle()
    expect(screen.queryByText(NOT_FOUND)).toBeNull()
    expect(await rowFor('Canary Same Day')).toBeInTheDocument()
  })

  it('keeps what is typed in a new entry while the register is read', async () => {
    const user = userEvent.setup()
    let finish = () => {}
    const read = new Promise<void>((resolve) => {
      finish = resolve
    })
    handler = async (c) => {
      if (c.path === '/api/accounts/{uid}/register') await read
      return undefined
    }
    renderPage(ADDRESS)
    const form = await typeInNewEntry(user)
    finish()
    await rowFor('Canary Other Side')
    await settle()
    expect(form).toBeInTheDocument()
    expect(memoOf(form)).toHaveValue('Canary typed')
    expect(screen.queryByRole('dialog')).toBeNull()
  })

  it('offers to try again when the transaction cannot be read for now', async () => {
    const user = userEvent.setup()
    let fails = true
    handler = (c) =>
      fails && c.path === '/api/transactions/{uid}'
        ? { error: { code: 'INTERNAL', params: {} }, status: 500 }
        : undefined
    renderPage(ADDRESS)
    const retry = await screen.findByRole('button', { name: 'Try again' })
    expect(screen.queryByText(NOT_FOUND)).toBeNull()
    expect(registerReads()).toHaveLength(0)
    fails = false
    await user.click(retry)
    await expectAtOtherSide()
  })

  it.each([
    ['is no longer there', { error: { code: 'NOT_FOUND', params: {} }, status: 404 }],
    ['is in another account', { data: detail('t-cleared') }],
  ])('shows the newest rows and says so when the transaction %s', async (_, answer) => {
    handler = (c) =>
      c.method === 'GET' && c.path === '/api/transactions/{uid}' ? answer : undefined
    renderPage(ADDRESS)
    expect(await screen.findByText(NOT_FOUND)).toBeInTheDocument()
    await rowFor('Canary Later')
    expect(registerReads().filter((c) => query(c).from)).toHaveLength(0)
  })
})

describe('cut and paste, and copy, to another account', () => {
  const MOVE = 'Cut and paste to account…'
  const COPY = 'Copy to account…'
  const moves = () => sent('POST', '/api/transactions/{uid}/move')
  const copies = () => sent('POST', '/api/accounts/{uid}/transactions')

  async function ask(user: User, payee: string, name: string) {
    const menu = await openMenu('mouse', user, payee)
    await user.click(item(menu, name))
    return screen.findByRole('dialog')
  }

  async function pick(user: User, dialog: HTMLElement, name: string) {
    const select = within(dialog).getByRole('combobox', { name: 'Account' })
    await waitFor(() => expect(select).toBeEnabled())
    await user.click(select)
    await user.click(await screen.findByRole('option', { name }))
  }

  const offered = async (user: User, dialog: HTMLElement) => {
    const select = within(dialog).getByRole('combobox', { name: 'Account' })
    await waitFor(() => expect(select).toBeEnabled())
    await user.click(select)
    return (await screen.findAllByRole('option')).map((o) => o.textContent)
  }

  it('offers only open accounts of the currency that take moves', async () => {
    const extra = [
      { uid: 'a-closed', name: 'Canary Closed', closed: true },
      { uid: 'a-house', name: 'Canary House', valueOnly: true },
      { uid: 'a-card', name: 'Canary Card', kind: 'credit_card' },
    ].map((a) => ({ ...accounts[0], ...a }))
    handler = (c) =>
      c.path === '/api/accounts'
        ? { data: { groups: [], accounts: [...accounts, ...extra] } }
        : undefined
    const user = userEvent.setup()
    renderPage()
    const dialog = await ask(user, 'Canary Uncleared', COPY)
    expect(await offered(user, dialog)).toEqual(['Canary Savings', 'Canary Card'])
  })

  it('does not offer the account at the other side of a transfer', async () => {
    handler = (c) =>
      c.path === '/api/transactions/{uid}'
        ? {
            data: detail('t-xfer', {
              splits: [splitOf('s', -1234, { transferAccountUid: SAVINGS })],
            }),
          }
        : undefined
    const user = userEvent.setup()
    renderPage()
    const dialog = await ask(user, 'Canary Mover', MOVE)
    expect(await within(dialog).findByText(/no other open account/)).toBeInTheDocument()
    expect(within(dialog).getByRole('button', { name: 'Move' })).toBeDisabled()
  })

  it('moves at the version of the row and reads the registers again', async () => {
    const user = userEvent.setup()
    renderPage()
    const dialog = await ask(user, 'Canary Uncleared', MOVE)
    await pick(user, dialog, 'Canary Savings')
    const reads = registerReads().length
    await user.click(within(dialog).getByRole('button', { name: 'Move' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(moves()).toHaveLength(1)
    expect(moves()[0].init.body).toEqual({ accountUid: SAVINGS })
    expect(query(moves()[0])).toEqual({ version: 101, confirmReconciled: undefined })
    await waitFor(() => expect(registerReads().length).toBeGreaterThan(reads))
  })

  it('asks before moving a reconciled transaction', async () => {
    handler = (c) =>
      c.path === '/api/transactions/{uid}/move' && query(c).confirmReconciled === undefined
        ? {
            status: 409,
            error: {
              code: 'TXN_RECONCILED',
              params: { confirm: '77', count: '1', withoutStatement: '1' },
            },
          }
        : undefined
    const user = userEvent.setup()
    renderPage()
    const dialog = await ask(user, 'Canary Balanced', MOVE)
    await pick(user, dialog, 'Canary Savings')
    await user.click(within(dialog).getByRole('button', { name: 'Move' }))
    await user.click(await within(dialog).findByRole('button', { name: /change/i }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(moves().map((c) => query(c).confirmReconciled)).toEqual([undefined, 77])
  })

  it('copies as a new uncleared transaction with the same details', async () => {
    handler = (c) =>
      c.path === '/api/transactions/{uid}'
        ? {
            data: detail('t-rec', {
              classifications: [{ classificationUid: 'k', valueUid: 'v', valuePath: ['Canary'] }],
            }),
          }
        : undefined
    const user = userEvent.setup()
    renderPage()
    const dialog = await ask(user, 'Canary Balanced', COPY)
    await pick(user, dialog, 'Canary Savings')
    await user.click(within(dialog).getByRole('button', { name: 'Copy' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(copies()).toHaveLength(1)
    expect(copies()[0].init.params).toEqual({ path: { uid: SAVINGS }, query: { copy: true } })
    expect(copies()[0].init.body).toMatchObject({
      uid: expect.stringMatching(/^[0-9a-f-]{36}$/),
      postedOn: '2024-03-01',
      number: '101',
      payeeUid: 'p-t-rec',
      memo: 'Canary Balanced memo',
      amountCents: -1234,
      clearedState: 'uncleared',
      voided: false,
      classifications: [{ classificationUid: 'k', valueUid: 'v' }],
      splits: [{ uid: null, amountCents: -1234, categoryUid: 'c-power', memo: 'Canary line' }],
    })
  })

  it('sends a copy again with the same uid after a failure', async () => {
    handler = (c) =>
      c.method === 'POST' && copies().length === 1 ? { error: { code: 'INTERNAL' } } : undefined
    const user = userEvent.setup()
    renderPage()
    const dialog = await ask(user, 'Canary Uncleared', COPY)
    await pick(user, dialog, 'Canary Savings')
    const send = within(dialog).getByRole('button', { name: 'Copy' })
    await user.click(send)
    await within(dialog).findByRole('alert')
    await user.click(send)
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    const uids = copies().map((c) => (c.init.body as { uid: string }).uid)
    expect(uids).toEqual([uids[0], uids[0]])
  })

  it('offers to reload after a move of a stale row', async () => {
    handler = (c) =>
      c.path === '/api/transactions/{uid}/move'
        ? { status: 409, error: { code: 'STALE' } }
        : undefined
    const user = userEvent.setup()
    renderPage()
    const dialog = await ask(user, 'Canary Uncleared', MOVE)
    await pick(user, dialog, 'Canary Savings')
    await user.click(within(dialog).getByRole('button', { name: 'Move' }))
    await user.click(await within(dialog).findByRole('button', { name: 'Reload' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  })

  it('does not copy from an earlier read when reading afresh fails', async () => {
    let failing = false
    handler = (c) =>
      failing && c.path === '/api/transactions/{uid}' ? { error: { code: 'NOT_FOUND' } } : undefined
    const user = userEvent.setup()
    renderPage()
    fireEvent.doubleClick(await rowFor('Canary Uncleared'))
    await screen.findByRole('form', { name: 'Edit transaction' })
    await waitFor(() => expect(sent('GET', '/api/transactions/{uid}')).toHaveLength(1))
    await screen.findByDisplayValue('101')
    failing = true
    const dialog = await ask(user, 'Canary Uncleared', COPY)
    await within(dialog).findByRole('alert')
    expect(within(dialog).getByRole('combobox', { name: 'Account' })).toBeDisabled()
    expect(within(dialog).getByRole('button', { name: 'Copy' })).toBeDisabled()
  })

  it('forgets an account chosen that can no longer take the transaction', async () => {
    let closed = false
    handler = (c) =>
      closed && c.path === '/api/accounts'
        ? {
            data: {
              groups: [],
              accounts: accounts.map((a) => (a.uid === SAVINGS ? { ...a, closed: true } : a)),
            },
          }
        : undefined
    const user = userEvent.setup()
    renderPage()
    const dialog = await ask(user, 'Canary Uncleared', COPY)
    await pick(user, dialog, 'Canary Savings')
    closed = true
    await act(() => lastClient.invalidateQueries({ queryKey: ['accounts'] }))
    await within(dialog).findByText(/no other open account/)
    expect(within(dialog).getByRole('button', { name: 'Copy' })).toBeDisabled()
  })

  it('reads the accounts again when the server refuses the copy', async () => {
    handler = (c) =>
      c.method === 'POST' ? { status: 409, error: { code: 'TXN_COPY_CLOSED' } } : undefined
    const user = userEvent.setup()
    renderPage()
    const dialog = await ask(user, 'Canary Uncleared', COPY)
    await pick(user, dialog, 'Canary Savings')
    const reads = sent('GET', '/api/accounts').length
    await user.click(within(dialog).getByRole('button', { name: 'Copy' }))
    await within(dialog).findByText(/cannot be copied there/)
    await waitFor(() => expect(sent('GET', '/api/accounts').length).toBeGreaterThan(reads))
  })

  it('offers a reload for a transaction that has left the account', async () => {
    handler = (c) =>
      c.path === '/api/transactions/{uid}'
        ? { data: detail('t-open', { accountUid: SAVINGS }) }
        : undefined
    const user = userEvent.setup()
    renderPage()
    const dialog = await ask(user, 'Canary Uncleared', COPY)
    await within(dialog).findByRole('button', { name: 'Reload' })
    expect(within(dialog).getByRole('combobox', { name: 'Account' })).toBeDisabled()
  })

  it('offers neither for investment activity', async () => {
    const user = userEvent.setup()
    renderPage()
    const menu = await openMenu('mouse', user, 'Canary Dividend')
    expect(isDisabled(item(menu, MOVE))).toBe(true)
    expect(isDisabled(item(menu, COPY))).toBe(true)
  })
})

describe('Make recurring', () => {
  test('the menu opens the new bill form from the row', async () => {
    const user = userEvent.setup()
    renderPage()
    fireEvent.contextMenu(await rowFor('Canary Uncleared'))
    const menu = await theMenu()
    await user.click(within(menu).getByRole('menuitem', { name: 'Make recurring' }))
    expect(await theBill()).toBe(billOf('t-open'))
    expect(writes()).toEqual([])
  })

  test('Ctrl+E on the selected row opens it too', async () => {
    const user = userEvent.setup()
    renderPage()
    await user.click(await rowFor('Canary Uncleared'))
    fireEvent.keyDown(await theGrid(), { key: 'e', code: 'KeyE', ctrlKey: true })
    expect(await theBill()).toBe(billOf('t-open'))
    expect(writes()).toEqual([])
  })

  test('not from an investment transaction', async () => {
    const user = userEvent.setup()
    renderPage()
    const dividend = await rowFor('Canary Dividend')
    await user.click(dividend)
    fireEvent.keyDown(await theGrid(), { key: 'e', code: 'KeyE', ctrlKey: true })
    await settle()
    expect(screen.queryByTestId('bill')).toBeNull()
    fireEvent.contextMenu(dividend)
    const item = within(await theMenu()).getByRole('menuitem', { name: 'Make recurring' })
    expect(item).toHaveAttribute('data-disabled')
  })

  test('the box of an edit with nothing changed saves nothing', async () => {
    const user = userEvent.setup()
    renderPage()
    await user.dblClick(await rowFor('Canary Uncleared'))
    await screen.findByRole('form', { name: 'Edit transaction' })
    await user.click(recurBox())
    await user.click(screen.getByRole('button', { name: 'Save' }))
    expect(await theBill()).toBe(billOf('t-open'))
    expect(writes()).toEqual([])
  })

  test('the box of a new transaction opens the bill once it is saved', async () => {
    const user = userEvent.setup()
    renderPage()
    await rowFor('Canary Uncleared')
    const form = await screen.findByRole('form', { name: 'New transaction' })
    await user.type(within(form).getByRole('textbox', { name: 'Memo' }), 'Canary rent')
    await user.type(within(form).getByRole('textbox', { name: 'Amount' }), '12.00')
    await user.click(recurBox())
    await user.click(within(form).getByRole('button', { name: 'Save' }))
    // The stubbed save answers with this transaction.
    expect(await theBill()).toBe(billOf('t-open'))
    expect(writes()).toHaveLength(1)
  })
})
