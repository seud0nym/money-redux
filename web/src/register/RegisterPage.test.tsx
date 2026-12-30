import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { TEST_CURRENCIES, seedCurrencies } from '../test/currencies'
import { createI18n } from '../i18n'
import { dayBefore } from '../lib/date'
import { RegisterPage } from './RegisterPage'

// Synthetic data only.
const REGISTER = '/api/accounts/{uid}/register'
const ROW_HEIGHT = 32
const HEADER_HEIGHT = 36
const VIEWPORT = 640

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))

type Row = ReturnType<typeof row>
type Query = Record<string, unknown>
type Page = ReturnType<typeof page>

function isoDay(i: number): string {
  return new Date(Date.UTC(2024, 0, 1 + i)).toISOString().slice(0, 10)
}

// Row i is dated 2024-01-01 plus i days, so dates ascend and uids are unique.
function row(i: number, overrides: Record<string, unknown> = {}) {
  const n = String(i).padStart(3, '0')
  return {
    uid: `t-${n}`,
    postedOn: isoDay(i),
    kind: 'standard',
    number: null as string | null,
    payeeUid: `p-${n}`,
    payeeName: `Canary Payee ${n}` as string | null,
    memo: null as string | null,
    amountCents: 100,
    clearedState: 'uncleared' as 'uncleared' | 'cleared' | 'reconciled',
    voided: false,
    version: 1700000000000 + i,
    runningBalanceCents: 100000 + i * 100,
    splitCount: 0,
    categoryUid: null as string | null,
    categoryPath: [] as string[],
    transfer: null as { accountUid: string; accountName: string; txnUid: string } | null,
    splitTransfer: null as { accountName: string; amountCents: number } | null,
    paymentCents: null as number | null,
    ...overrides,
  }
}

function rows(from: number, to: number): Row[] {
  const out: Row[] = []
  for (let i = from; i <= to; i++) out.push(row(i))
  return out
}

function page(rs: Row[], extra: { prevCursor?: string | null; nextCursor?: string | null } = {}) {
  return {
    accountUid: 'a-1',
    kind: account.kind,
    currency: 'USD',
    startBalanceCents: 100000,
    totalRows: rs.length,
    firstIndex: 0,
    rows: rs,
    prevCursor: null as string | null,
    nextCursor: null as string | null,
    ...extra,
  }
}

const chequeAccount = {
  uid: 'a-1',
  name: 'Canary Cheque',
  kind: 'bank',
  currency: 'USD',
  balanceCents: 123456,
  availableCents: 120050,
  clearedBalanceCents: 100000,
  reconciledBalanceCents: 100000,
  closed: false,
  favourite: false,
}

let account = chequeAccount

beforeEach(() => {
  account = chequeAccount
})

/** Routes the mocked API; the handler answers register reads with a page, or undefined for an error. */
function mockApi(handler: (query: Query) => Page | undefined) {
  get.mockImplementation(async (path: string, init: { params: { query?: Query } }) => {
    if (path === REGISTER) {
      const data = handler(init.params.query ?? {})
      return data ? { data, error: undefined } : { data: undefined, error: {} }
    }
    if (path === '/api/accounts') return { data: { accounts: [account] }, error: undefined }
    return { data: account, error: undefined }
  })
}

function registerQueries(): Query[] {
  return get.mock.calls
    .filter((c) => c[0] === REGISTER)
    .map((c) => (c[1] as { params: { query: Query } }).params.query)
}

function testClient() {
  const client = createQueryClient()
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return client
}

function renderPage(client = testClient()) {
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter initialEntries={['/accounts/a-1']}>
            <Routes>
              <Route path="/accounts/:uid" element={<RegisterPage />} />
            </Routes>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

function findGrid() {
  return screen.findByRole('grid', { name: 'Register' })
}

function rowOf(text: string): HTMLElement {
  const el = screen.getByText(text).closest('[role="row"]')
  if (!el) throw new Error('no row')
  return el as HTMLElement
}

function cells(r: HTMLElement): string[] {
  return within(r)
    .getAllByRole('gridcell')
    .map((c) => c.textContent ?? '')
}

function scrollTo(grid: HTMLElement, top: number) {
  grid.scrollTop = top
  fireEvent.scroll(grid)
}

function bottomOf(rowsLoaded: number) {
  return rowsLoaded * ROW_HEIGHT + HEADER_HEIGHT - VIEWPORT
}

const originals: Record<string, PropertyDescriptor | undefined> = {}
let originalScrollTo: unknown

// jsdom does no layout. The grid's content height is its header plus the height its row group is
// given; every other element has none. TanStack Virtual clamps scrolling to scrollHeight minus
// clientHeight, as a browser does.
function scrollHeightOf(el: HTMLElement): number {
  const body = el.querySelector<HTMLElement>(':scope > [role="rowgroup"]')
  return body ? HEADER_HEIGHT + parseFloat(body.style.height || '0') : 0
}

beforeAll(() => {
  for (const prop of ['clientHeight', 'clientWidth', 'scrollHeight']) {
    originals[prop] = Object.getOwnPropertyDescriptor(HTMLElement.prototype, prop)
  }
  Object.defineProperty(HTMLElement.prototype, 'clientHeight', {
    configurable: true,
    get: () => VIEWPORT,
  })
  Object.defineProperty(HTMLElement.prototype, 'clientWidth', {
    configurable: true,
    get: () => 1200,
  })
  Object.defineProperty(HTMLElement.prototype, 'scrollHeight', {
    configurable: true,
    get(this: HTMLElement) {
      return scrollHeightOf(this)
    },
  })
  originalScrollTo = Element.prototype.scrollTo
  Element.prototype.scrollTo = function (this: Element, opts?: ScrollToOptions | number) {
    const top = typeof opts === 'object' ? opts.top : undefined
    if (top !== undefined) {
      const el = this as HTMLElement
      el.scrollTop = Math.max(0, Math.min(top, el.scrollHeight - el.clientHeight))
    }
    this.dispatchEvent(new Event('scroll'))
  }
})

afterAll(() => {
  for (const prop of ['clientHeight', 'clientWidth', 'scrollHeight']) {
    const original = originals[prop]
    if (original) Object.defineProperty(HTMLElement.prototype, prop, original)
    else delete (HTMLElement.prototype as unknown as Record<string, unknown>)[prop]
  }
  Element.prototype.scrollTo = originalScrollTo as typeof Element.prototype.scrollTo
})

beforeEach(() => {
  get.mockReset()
})

describe('register heading', () => {
  // Switching accounts moves the focus to the heading, which has to say which account it is.
  it('names the account from the list while the account itself is still being read', async () => {
    mockApi(() => page(rows(1, 3)))
    const answer = get.getMockImplementation()!
    get.mockImplementation(async (path: string, init: unknown) => {
      if (path === '/api/accounts') return { data: { groups: [], accounts: [account] } }
      if (path === '/api/accounts/{uid}') return new Promise(() => {})
      return answer(path, init)
    })
    renderPage()
    expect(
      await screen.findByRole('heading', { level: 1, name: 'Canary Cheque' }),
    ).toBeInTheDocument()
  })
})

// Issue 210: the register needs the book's minor units before it can show or take an amount.
describe('register currencies', () => {
  it('hides the grid while the currencies fail, and Try again reads them afresh', async () => {
    mockApi(() => page(rows(1, 3)))
    const answer = get.getMockImplementation()!
    let fail = true
    get.mockImplementation(async (path: string, init: unknown) => {
      if (path === '/api/currencies') {
        return fail ? { data: undefined, error: {} } : { data: TEST_CURRENCIES, error: undefined }
      }
      return answer(path, init)
    })
    const client = createQueryClient()
    client.setDefaultOptions({ queries: { retry: false } })
    renderPage(client)
    const retry = await screen.findByRole('button', { name: 'Try again' })
    expect(screen.queryByRole('grid', { name: 'Register' })).not.toBeInTheDocument()
    fail = false
    await userEvent.click(retry)
    expect(await findGrid()).toBeInTheDocument()
    expect(get.mock.calls.filter((c) => c[0] === '/api/currencies')).toHaveLength(2)
  })
})

describe('register columns', () => {
  beforeEach(() => mockApi(() => page(rows(1, 10))))

  it('shows the account name as the heading', async () => {
    renderPage()
    expect(
      await screen.findByRole('heading', { level: 1, name: 'Canary Cheque' }),
    ).toBeInTheDocument()
  })

  // Issue 454: a linked cash account is not on the Accounts page, so it is edited from here.
  it('links to the screen that edits the account', async () => {
    renderPage()
    expect(await screen.findByRole('link', { name: 'Edit Canary Cheque' })).toHaveAttribute(
      'href',
      '/accounts/a-1/edit',
    )
  })

  function headings(grid: HTMLElement) {
    return within(grid)
      .getAllByRole('columnheader')
      .map((h) => [h.textContent, h.getAttribute('aria-label')])
  }

  // Issue 629: Money's columns, in its order.
  it.each([
    ['bank', 'Payment', 'Deposit'],
    ['cash', 'Payment', 'Deposit'],
    ['credit_card', 'Charge', 'Credit'],
    ['asset', 'Decrease', 'Increase'],
    ['liability', 'Increase', 'Decrease'],
  ])('has the columns of a %s account in order', async (kind, out, into) => {
    account = { ...chequeAccount, kind }
    renderPage()
    expect(headings(await findGrid())).toEqual([
      ['Num', 'Number'],
      ['Date', 'Date'],
      ['Payee', 'Payee'],
      ['C', 'Cleared'],
      [out, out],
      [into, into],
      ['Balance', 'Balance'],
    ])
  })

  it('has the columns of a loan, without C', async () => {
    account = { ...chequeAccount, kind: 'loan' }
    renderPage()
    expect(headings(await findGrid())).toEqual([
      ['Date', 'Date'],
      ['Pmt Num', 'Payment number'],
      ['Payee', 'Payee'],
      ['Payment', 'Payment'],
      ['Principal', 'Principal'],
      ['Balance', 'Balance'],
    ])
  })

  it('is a focusable grid', async () => {
    renderPage()
    expect(await findGrid()).toHaveAttribute('tabindex', '0')
  })

  it('opens with a newest-rows request: backward, no cursor, limit 200', async () => {
    renderPage()
    await findGrid()
    await waitFor(() => expect(registerQueries().length).toBeGreaterThan(0))
    expect(registerQueries()[0]).toEqual(
      expect.objectContaining({ limit: 200, direction: 'backward' }),
    )
    expect(registerQueries()[0].cursor).toBeUndefined()
  })

  it('formats the date, number, payee, amounts without a sign, and running balance', async () => {
    mockApi(() =>
      page([
        row(64, {
          // 2024-03-05
          number: 'CK-9001',
          payeeName: 'Canary Grocer',
          memo: 'Canary memo',
          categoryPath: ['Canary Food'],
          amountCents: -1234,
          runningBalanceCents: -500000,
        }),
        row(65, { payeeName: 'Canary Employer', amountCents: 700000, runningBalanceCents: 200000 }),
      ]),
    )
    renderPage()
    await findGrid()
    await screen.findByText('Canary Grocer')
    expect(cells(rowOf('Canary Grocer'))).toEqual([
      'CK-9001',
      '3/5/24',
      'Canary Grocer',
      '',
      '$12.34',
      '',
      '-$5,000.00',
    ])
    expect(cells(rowOf('Canary Employer')).slice(4)).toEqual(['', '$7,000.00', '$2,000.00'])
    // Only the balance is negative, so only it is red.
    expect(
      [...rowOf('Canary Grocer').querySelectorAll('[data-negative]')].map((e) => e.textContent),
    ).toEqual(['-$5,000.00'])
  })

  it('shows the whole payment, the principal and what is owed on a loan', async () => {
    account = { ...chequeAccount, kind: 'loan', availableCents: -1325792 }
    mockApi(() =>
      page([
        row(1, {
          payeeName: 'Canary Fee',
          amountCents: -1500,
          runningBalanceCents: -1340758,
        }),
        row(2, {
          payeeName: 'Canary Finance',
          number: '12',
          amountCents: 14966,
          paymentCents: 22452,
          runningBalanceCents: -1325792,
        }),
        row(3, { payeeName: 'Canary Overpaid', runningBalanceCents: 100 }),
      ]),
    )
    renderPage()
    await findGrid()
    await screen.findByText('Canary Finance')
    expect(cells(rowOf('Canary Finance'))).toEqual([
      '1/3/24',
      '12',
      'Canary Finance',
      '$224.52',
      '$149.66',
      '$13,257.92',
    ])
    // What is added to the loan is no payment, and takes nothing off it.
    expect(cells(rowOf('Canary Fee')).slice(3)).toEqual(['', '-$15.00', '$13,407.58'])
    expect(cells(rowOf('Canary Overpaid')).at(-1)).toBe('-$1.00')
    expect(await screen.findByText(/^You owe:/)).toHaveTextContent('You owe: $13,257.92')
  })

  it('shows the ending balance under the list, whatever it is filtered by', async () => {
    renderPage()
    await findGrid()
    expect(await screen.findByText(/^Ending balance:/)).toHaveTextContent(
      'Ending balance: $1,200.50',
    )
  })

  it('shows a transfer in place of a payee, and only then', async () => {
    const transfer = { accountUid: 'a-2', accountName: 'Canary Saver', txnUid: 't-x' }
    const splitTransfer = { accountName: 'Canary Loan', amountCents: -500 }
    const none = { payeeUid: null, payeeName: null }
    mockApi(() =>
      page([
        row(1, { ...none, number: '1', amountCents: -500, transfer }),
        row(2, { ...none, number: '2', amountCents: 500, transfer }),
        row(3, { ...none, number: '3', amountCents: 0, transfer }),
        // Money in, of which some goes on to the loan.
        row(4, { ...none, number: '4', amountCents: 900, splitCount: 3, splitTransfer }),
        row(5, { number: '5', amountCents: -500, transfer }),
        row(6, { ...none, number: '6', categoryPath: ['Canary Food'] }),
        // A buy or a dividend: its cash went out of or into the other account, which is not said.
        row(7, { ...none, number: '7', kind: 'investment', amountCents: 0, transfer }),
      ]),
    )
    renderPage()
    const grid = await findGrid()
    await screen.findByText('Canary Payee 005')
    const [, ...shown] = within(grid).getAllByRole('row')
    expect(shown.map((r) => cells(r)[2])).toEqual([
      'Transfer to Canary Saver',
      'Transfer from Canary Saver',
      'Transfer to Canary Saver',
      'Transfer to Canary Loan and more',
      'Canary Payee 005',
      '',
      'Cash in Canary Saver',
    ])
  })

  it('marks cleared C, reconciled R, voided V and leaves uncleared empty', async () => {
    mockApi(() =>
      page([
        row(1),
        row(2, { clearedState: 'cleared' }),
        row(3, { clearedState: 'reconciled' }),
        row(4, { voided: true }),
      ]),
    )
    renderPage()
    await findGrid()
    await screen.findByText('Canary Payee 001')
    expect(cells(rowOf('Canary Payee 001'))[3]).toBe('')
    expect(cells(rowOf('Canary Payee 002'))[3]).toBe('C')
    expect(cells(rowOf('Canary Payee 003'))[3]).toBe('R')
    expect(cells(rowOf('Canary Payee 004'))[3]).toBe('V')
  })

  it('formats a zero amount and a large balance in the page currency', async () => {
    mockApi(() => page([row(1, { amountCents: 0, runningBalanceCents: 500000 })]))
    renderPage()
    await findGrid()
    await screen.findByText('Canary Payee 001')
    const c = cells(rowOf('Canary Payee 001'))
    expect(c.slice(4)).toEqual(['$0.00', '', '$5,000.00'])
  })

  it('renders only the rows in view when many are loaded', async () => {
    mockApi(() => page(rows(1, 200)))
    renderPage()
    const grid = await findGrid()
    await screen.findByText('Canary Payee 200')
    const dataRows = within(grid)
      .getAllByRole('row')
      .filter((r) => within(r).queryAllByRole('gridcell').length > 0)
    expect(dataRows.length).toBeGreaterThan(0)
    expect(dataRows.length).toBeLessThan(100)
  })
})

describe('register opening position', () => {
  it('lands at the bottom with the newest row active', async () => {
    mockApi(() => page(rows(1, 30)))
    renderPage()
    const grid = await findGrid()
    await screen.findByText('Canary Payee 030')
    const lastRow = rowOf('Canary Payee 030')
    await waitFor(() => expect(lastRow).toHaveAttribute('aria-selected', 'true'))
    expect(lastRow.id).not.toBe('')
    expect(grid).toHaveAttribute('aria-activedescendant', lastRow.id)
  })

  it('marks only one visible row as selected', async () => {
    mockApi(() => page(rows(1, 30)))
    renderPage()
    const grid = await findGrid()
    await screen.findByText('Canary Payee 030')
    const selected = within(grid)
      .getAllByRole('row')
      .filter((r) => r.getAttribute('aria-selected') === 'true')
    expect(selected).toHaveLength(1)
  })
})

describe('register paging', () => {
  it('reads the rows before the first page when scrolled to the top and a prevCursor is set', async () => {
    mockApi((q) => (q.cursor === 'P' ? page(rows(1, 30)) : page(rows(31, 60), { prevCursor: 'P' })))
    renderPage()
    const grid = await findGrid()
    await screen.findByText('Canary Payee 060')
    scrollTo(grid, 0)
    await waitFor(() =>
      expect(registerQueries()).toContainEqual(
        expect.objectContaining({ cursor: 'P', direction: 'backward' }),
      ),
    )
  })

  it('makes no further read when the prevCursor is null', async () => {
    mockApi(() => page(rows(1, 30)))
    renderPage()
    const grid = await findGrid()
    await screen.findByText('Canary Payee 030')
    scrollTo(grid, 0)
    await new Promise((r) => setTimeout(r, 50))
    expect(registerQueries()).toHaveLength(1)
  })

  it('reads the rows after the last page when scrolled to the bottom and a nextCursor is set', async () => {
    const D = '2024-02-10' // row 40
    mockApi((q) => {
      if (q.cursor === 'N') return page(rows(60, 79))
      if (q.from === D) return page(rows(40, 59), { nextCursor: 'N' })
      if (q.to === dayBefore(D)) return page(rows(20, 39))
      return page(rows(1, 30))
    })
    renderPage()
    await findGrid()
    await screen.findByText('Canary Payee 030')
    fireEvent.change(screen.getByLabelText('Jump to date'), { target: { value: D } })
    await userEvent.click(screen.getByRole('button', { name: 'Go' }))
    await waitFor(() =>
      expect(registerQueries()).toContainEqual(expect.objectContaining({ to: dayBefore(D) })),
    )
    // A jump lands in a new grid. The rows read before the date sit above the view, which stays
    // on the date's row.
    const grid = await findGrid()
    await waitFor(() => expect(grid.scrollTop).toBe(20 * ROW_HEIGHT))
    scrollTo(grid, bottomOf(40))
    await waitFor(() =>
      expect(registerQueries()).toContainEqual(
        expect.objectContaining({ cursor: 'N', direction: 'forward' }),
      ),
    )
  })
})

describe('jump to date', () => {
  const D = '2024-02-10' // row 40

  it('reads forward from the date, then the rows before it, and makes the first row on or after it active', async () => {
    mockApi((q) => {
      if (q.from === D) return page(rows(40, 59))
      if (q.to === dayBefore(D)) return page(rows(20, 39))
      return page(rows(1, 30))
    })
    renderPage()
    await findGrid()
    await screen.findByText('Canary Payee 030')
    fireEvent.change(screen.getByLabelText('Jump to date'), { target: { value: D } })
    await userEvent.click(screen.getByRole('button', { name: 'Go' }))

    await waitFor(() =>
      expect(registerQueries()).toContainEqual(
        expect.objectContaining({ from: D, direction: 'forward' }),
      ),
    )
    expect(registerQueries().find((q) => q.from === D)?.cursor).toBeUndefined()
    await waitFor(() =>
      expect(registerQueries()).toContainEqual(
        expect.objectContaining({ to: dayBefore(D), direction: 'backward' }),
      ),
    )
    expect(registerQueries().find((q) => q.to === dayBefore(D))?.cursor).toBeUndefined()

    // A jump lands in a new grid.
    const grid = await findGrid()
    await waitFor(() => {
      const target = document.getElementById(grid.getAttribute('aria-activedescendant') ?? '')
      expect(target).toHaveTextContent('Canary Payee 040')
      expect(target).toHaveAttribute('aria-selected', 'true')
    })
  })

  it('falls back to the newest rows when nothing is on or after the date', async () => {
    mockApi((q) => (q.from === D ? page([]) : page(rows(1, 30))))
    renderPage()
    await findGrid()
    await screen.findByText('Canary Payee 030')
    fireEvent.change(screen.getByLabelText('Jump to date'), { target: { value: D } })
    await userEvent.click(screen.getByRole('button', { name: 'Go' }))
    await waitFor(() => {
      const qs = registerQueries()
      const at = qs.findIndex((q) => q.from === D)
      expect(at).toBeGreaterThan(-1)
      expect(
        qs.slice(at + 1).some((q) => q.direction === 'backward' && !q.cursor && q.from !== D),
      ).toBe(true)
    })
  })
})

describe('date range', () => {
  beforeEach(() => mockApi(() => page(rows(1, 10))))

  it('re-reads from the From date, newest first', async () => {
    renderPage()
    await findGrid()
    fireEvent.change(screen.getByLabelText('From'), { target: { value: '2024-01-01' } })
    await waitFor(() =>
      expect(registerQueries()).toContainEqual(
        expect.objectContaining({ from: '2024-01-01', direction: 'backward' }),
      ),
    )
  })

  it('re-reads up to the To date, newest first', async () => {
    renderPage()
    await findGrid()
    fireEvent.change(screen.getByLabelText('To'), { target: { value: '2024-01-31' } })
    await waitFor(() =>
      expect(registerQueries()).toContainEqual(
        expect.objectContaining({ to: '2024-01-31', direction: 'backward' }),
      ),
    )
  })
})

// The server finds the matches (RegisterFilterTest there); the page sends the text and shows them.
describe('text filter', () => {
  const type = (text: string) => userEvent.type(screen.getByLabelText('Filter'), text)

  it('sends the text once typing pauses, and shows the rows the server answers with', async () => {
    mockApi((q) => (q.q ? page([row(3), row(7)]) : page(rows(1, 30))))
    renderPage()
    await screen.findByText('Canary Payee 030')
    expect(registerQueries()[0].q).toBeUndefined()
    await type('  Canary memo ')
    await waitFor(() => expect(screen.queryByText('Canary Payee 030')).not.toBeInTheDocument())
    expect(screen.getByText('Canary Payee 007')).toBeInTheDocument()
    // The rows are as answered, not checked against the text again.
    expect(screen.getByText('Canary Payee 003')).toBeInTheDocument()
    expect(registerQueries()).toHaveLength(2)
    expect(registerQueries()[1]).toEqual(
      expect.objectContaining({ q: 'Canary memo', direction: 'backward' }),
    )
    await waitFor(() => expect(rowOf('Canary Payee 007')).toHaveAttribute('aria-selected', 'true'))
  })

  it('reads one page for a text that matches nothing, and says so', async () => {
    mockApi((q) => (q.q ? page([]) : page(rows(31, 90), { prevCursor: 'P' })))
    renderPage()
    await screen.findByText('Canary Payee 090')
    await type('absent')
    expect(await screen.findByText('No transactions match the filter.')).toBeInTheDocument()
    await new Promise((r) => setTimeout(r, 50))
    expect(registerQueries()).toHaveLength(2)
  })

  it('keeps the filter and the dates when it reads on', async () => {
    mockApi((q) => {
      if (!q.q) return page(rows(31, 60))
      return q.cursor === 'P' ? page([row(1)]) : page(rows(11, 20), { prevCursor: 'P' })
    })
    renderPage()
    await screen.findByText('Canary Payee 060')
    fireEvent.change(screen.getByLabelText('From'), { target: { value: '2024-01-01' } })
    await type('needle')
    expect(await screen.findByText('Canary Payee 001')).toBeInTheDocument()
    expect(registerQueries()).toContainEqual(
      expect.objectContaining({
        cursor: 'P',
        direction: 'backward',
        q: 'needle',
        from: '2024-01-01',
      }),
    )
  })

  it('keeps the rows on screen while a changed text is read, then lands on the newest match', async () => {
    let answer = () => {}
    mockApi(() => page(rows(1, 60)))
    const newest = get.getMockImplementation()!
    get.mockImplementation(async (path: string, init: { params: { query?: Query } }) => {
      if (path === REGISTER && init.params.query?.q) {
        await new Promise<void>((resolve) => (answer = resolve))
        return { data: page(rows(1, 40)), error: undefined }
      }
      return newest(path, init)
    })
    renderPage()
    const grid = await findGrid()
    await screen.findByText('Canary Payee 060')
    await type('needle')
    await screen.findByLabelText('Loading more rows')
    expect(await findGrid()).toBe(grid)
    expect(screen.getByText('Canary Payee 060')).toBeInTheDocument()
    answer()
    await waitFor(() => expect(screen.queryByText('Canary Payee 060')).not.toBeInTheDocument())
    await waitFor(() => expect(rowOf('Canary Payee 040')).toHaveAttribute('aria-selected', 'true'))
    expect(screen.queryByLabelText('Loading more rows')).not.toBeInTheDocument()
    expect((await findGrid()).scrollTop).toBe(bottomOf(40))
  })

  it('shows every row again when the filter is cleared', async () => {
    mockApi((q) => (q.q ? page([row(3)]) : page(rows(1, 30))))
    renderPage()
    await screen.findByText('Canary Payee 030')
    await type('needle')
    await waitFor(() => expect(screen.queryByText('Canary Payee 030')).not.toBeInTheDocument())
    await userEvent.clear(screen.getByLabelText('Filter'))
    expect(await screen.findByText('Canary Payee 030')).toBeInTheDocument()
    expect(registerQueries().at(-1)?.q).toBeUndefined()
  })

  it('reports a filter that could not be read, and Try again reads it', async () => {
    let fail = true
    mockApi((q) => (q.q ? (fail ? undefined : page([row(3)])) : page(rows(1, 30))))
    renderPage()
    await screen.findByText('Canary Payee 030')
    await type('needle')
    const retry = await screen.findByRole('button', { name: 'Try again' })
    // The rows of the last filter are not left to look like matches.
    expect(screen.queryByText('Canary Payee 030')).not.toBeInTheDocument()
    fail = false
    await userEvent.click(retry)
    expect(await screen.findByText('Canary Payee 003')).toBeInTheDocument()
  })
})

describe('keyboard navigation', () => {
  async function setup() {
    mockApi(() => page(rows(1, 10)))
    renderPage()
    const grid = await findGrid()
    await screen.findByText('Canary Payee 010')
    await waitFor(() => expect(rowOf('Canary Payee 010')).toHaveAttribute('aria-selected', 'true'))
    grid.focus()
    return grid
  }

  function expectActive(grid: HTMLElement, text: string) {
    const r = rowOf(text)
    expect(r).toHaveAttribute('aria-selected', 'true')
    expect(grid).toHaveAttribute('aria-activedescendant', r.id)
  }

  it('moves the active row up and down by one', async () => {
    const grid = await setup()
    fireEvent.keyDown(grid, { key: 'ArrowUp' })
    await waitFor(() => expectActive(grid, 'Canary Payee 009'))
    expect(rowOf('Canary Payee 010')).toHaveAttribute('aria-selected', 'false')
    fireEvent.keyDown(grid, { key: 'ArrowDown' })
    await waitFor(() => expectActive(grid, 'Canary Payee 010'))
  })

  it('stays on the last row when ArrowDown is pressed there', async () => {
    const grid = await setup()
    fireEvent.keyDown(grid, { key: 'ArrowDown' })
    expectActive(grid, 'Canary Payee 010')
  })

  it('goes to the first and last loaded rows with Home and End', async () => {
    const grid = await setup()
    fireEvent.keyDown(grid, { key: 'Home' })
    await waitFor(() => expectActive(grid, 'Canary Payee 001'))
    fireEvent.keyDown(grid, { key: 'End' })
    await waitFor(() => expectActive(grid, 'Canary Payee 010'))
  })

  it('moves up by a screenful with PageUp and clamps at the first row', async () => {
    const grid = await setup()
    fireEvent.keyDown(grid, { key: 'PageUp' })
    await waitFor(() => expectActive(grid, 'Canary Payee 001'))
  })
})

describe('register states', () => {
  it('shows a loader while loading', async () => {
    get.mockImplementation((path: string) =>
      path === REGISTER
        ? new Promise(() => {})
        : Promise.resolve({ data: account, error: undefined }),
    )
    renderPage()
    expect(await screen.findByLabelText('Loading the register')).toBeInTheDocument()
  })

  it('reports a failed load', async () => {
    mockApi(() => undefined)
    renderPage()
    expect(await screen.findByText('The register could not be loaded.')).toBeInTheDocument()
  })

  it('shows a failed refetch with the rows still loaded, and Retry recovers', async () => {
    let fail = false
    mockApi(() => (fail ? undefined : page(rows(1, 30))))
    const client = testClient()
    renderPage(client)
    await screen.findByText('Canary Payee 030')
    expect(screen.queryByText('The register could not be loaded.')).not.toBeInTheDocument()

    fail = true
    await client.refetchQueries({ queryKey: ['register'] })
    expect(await screen.findByText('The register could not be loaded.')).toBeInTheDocument()
    expect(screen.getByText('Canary Payee 030')).toBeInTheDocument()

    fail = false
    await userEvent.click(screen.getByRole('button', { name: 'Try again' }))
    await waitFor(() =>
      expect(screen.queryByText('The register could not be loaded.')).not.toBeInTheDocument(),
    )
    expect(screen.getByText('Canary Payee 030')).toBeInTheDocument()
  })

  it('rereads the loaded pages when a refetch fails after a page read failed', async () => {
    let fail = false
    let failPrev = true
    mockApi((q) => {
      if (q.cursor === 'P') return failPrev ? undefined : page(rows(1, 30))
      return fail ? undefined : page(rows(31, 60), { prevCursor: 'P' })
    })
    const client = testClient()
    renderPage(client)
    const grid = await findGrid()
    await screen.findByText('Canary Payee 060')
    scrollTo(grid, 0)
    await screen.findByRole('button', { name: 'Try again' })

    fail = true
    await client.refetchQueries({ queryKey: ['register'] })
    await screen.findByText('The register could not be loaded.')
    const firstReads = () => registerQueries().filter((q) => !q.cursor).length
    const before = firstReads()

    fail = false
    failPrev = false
    await userEvent.click(screen.getByRole('button', { name: 'Try again' }))
    await waitFor(() => expect(firstReads()).toBe(before + 1))
  })

  it('says so when the account has no transactions', async () => {
    mockApi(() => page([]))
    renderPage()
    expect(await screen.findByText('No transactions.')).toBeInTheDocument()
  })
})

describe('review fixes', () => {
  it('keeps the active row in the page when it scrolls out of view', async () => {
    mockApi(() => page(rows(1, 200)))
    renderPage()
    const grid = await findGrid()
    await waitFor(() => expect(rowOf('Canary Payee 200')).toHaveAttribute('aria-selected', 'true'))
    scrollTo(grid, 0)
    await screen.findByText('Canary Payee 001')
    const target = document.getElementById(grid.getAttribute('aria-activedescendant') ?? '')
    expect(target).toHaveTextContent('Canary Payee 200')
  })

  it('stops reading a way that failed until the user tries again', async () => {
    let fail = true
    mockApi((q) => {
      if (q.cursor === 'P') return fail ? undefined : page(rows(1, 30))
      return page(rows(31, 60), { prevCursor: 'P' })
    })
    renderPage()
    const grid = await findGrid()
    await screen.findByText('Canary Payee 060')
    scrollTo(grid, 0)
    const retry = await screen.findByRole('button', { name: 'Try again' })
    expect(screen.getByText('The register could not be loaded.')).toBeInTheDocument()
    const reads = () => registerQueries().filter((q) => q.cursor === 'P').length
    const failedReads = reads()
    scrollTo(grid, 1)
    scrollTo(grid, 0)
    await new Promise((r) => setTimeout(r, 50))
    expect(reads()).toBe(failedReads)

    fail = false
    await userEvent.click(retry)
    await waitFor(() => expect(reads()).toBe(failedReads + 1))
    await waitFor(() =>
      expect(screen.queryByText('The register could not be loaded.')).not.toBeInTheDocument(),
    )
  })

  it('reads only the newest rows again when the register is opened again', async () => {
    mockApi((q) => (q.cursor === 'P' ? page(rows(1, 30)) : page(rows(31, 90), { prevCursor: 'P' })))
    const client = testClient()
    const first = renderPage(client)
    const grid = await findGrid()
    await screen.findByText('Canary Payee 090')
    scrollTo(grid, 0)
    await waitFor(() =>
      expect(registerQueries()).toContainEqual(expect.objectContaining({ cursor: 'P' })),
    )
    first.unmount()
    // The pages are dropped once nothing shows them (on the next tick).
    await new Promise((r) => setTimeout(r, 10))
    const before = registerQueries().length

    renderPage(client)
    await screen.findByText('Canary Payee 090')
    await new Promise((r) => setTimeout(r, 50))
    const again = registerQueries().slice(before)
    expect(again).toHaveLength(1)
    expect(again[0].direction).toBe('backward')
    expect(again[0].cursor).toBeUndefined()
  })

  it('cancels a read left behind and reads the newest rows afresh when opened again', async () => {
    // The read of the earlier page never answers; it ends only when it is cancelled.
    let abandoned: AbortSignal | undefined
    get.mockImplementation(
      async (path: string, init: { params: { query?: Query }; signal?: AbortSignal }) => {
        if (path !== REGISTER) return { data: account, error: undefined }
        if (init.params.query?.cursor !== 'P') {
          return { data: page(rows(31, 90), { prevCursor: 'P' }), error: undefined }
        }
        abandoned = init.signal
        return new Promise((_, reject) =>
          init.signal?.addEventListener('abort', () => reject(new Error('aborted'))),
        )
      },
    )
    const client = testClient()
    const first = renderPage(client)
    const grid = await findGrid()
    await screen.findByText('Canary Payee 090')
    scrollTo(grid, 0)
    await waitFor(() => expect(abandoned).toBeDefined())
    first.unmount()
    await waitFor(() => expect(abandoned?.aborted).toBe(true))
    await new Promise((r) => setTimeout(r, 10))
    const before = registerQueries().length

    renderPage(client)
    await screen.findByText('Canary Payee 090')
    await waitFor(() => expect(registerQueries().length).toBe(before + 1))
    const again = registerQueries()[before]
    expect(again.direction).toBe('backward')
    expect(again.cursor).toBeUndefined()
  })

  it('lands on the date when the same jump is repeated after the range changes', async () => {
    const D = '2024-02-10' // row 40
    mockApi((q) => {
      if (q.from === D) return page(rows(40, 59))
      if (q.to === dayBefore(D)) return page(rows(20, 39))
      return page(rows(1, 30))
    })
    renderPage()
    await findGrid()
    await screen.findByText('Canary Payee 030')
    const jumpTo = async () => {
      fireEvent.change(screen.getByLabelText('Jump to date'), { target: { value: D } })
      await userEvent.click(screen.getByRole('button', { name: 'Go' }))
    }
    await jumpTo()
    await screen.findByText('Canary Payee 040')
    fireEvent.change(screen.getByLabelText('From'), { target: { value: '2024-01-05' } })
    fireEvent.change(screen.getByLabelText('From'), { target: { value: '' } })
    await screen.findByText('Canary Payee 030')
    await jumpTo()
    await waitFor(() => {
      const grid = screen.getByRole('grid', { name: 'Register' })
      const target = document.getElementById(grid.getAttribute('aria-activedescendant') ?? '')
      expect(target).toHaveTextContent('Canary Payee 040')
    })
  })
})
