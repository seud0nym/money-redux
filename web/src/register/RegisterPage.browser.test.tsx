// The register's heights in a real browser: the list takes what the entry form and everything above
// it leave of the window. RegisterPage.test.tsx and RegisterEntry.test.tsx cover the behaviour.
import { QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { page, userEvent } from 'vitest/browser'
import { createQueryClient } from '../api/queryClient'
import { App } from '../app/App'
import { createI18n } from '../i18n'
import { TEST_CURRENCIES } from '../test/currencies'

// Synthetic data only, with canary strings.
const ACCOUNT = 'a-cheque'
const ROWS = 120

const accounts = [
  { uid: ACCOUNT, name: 'Canary Cheque', currency: 'USD' },
  { uid: 'a-euro', name: 'Canary Euro', currency: 'EUR' },
].map((a) => ({
  ...a,
  kind: 'bank',
  closed: false,
  balanceCents: 0,
  availableCents: 0,
  favourite: false,
}))

/** Row i is dated 2024-01-01 plus i days. */
const day = (i: number) => new Date(Date.UTC(2024, 0, 1 + i)).toISOString().slice(0, 10)
const payee = (i: number) => `Canary Payee ${String(i).padStart(3, '0')}`

const rows = Array.from({ length: ROWS }, (_, i) => ({
  uid: `t-${i}`,
  postedOn: day(i),
  kind: 'standard',
  number: null,
  payeeUid: `p-${i}`,
  payeeName: payee(i),
  memo: null,
  amountCents: -100,
  clearedState: 'uncleared',
  voided: false,
  version: 1,
  runningBalanceCents: -100 * i,
  splitCount: 1,
  categoryUid: null,
  categoryPath: [],
  transfer: null,
  investment: false,
}))

function detail(uid: string) {
  const row = rows.find((r) => r.uid === uid)!
  const split = { uid: 's-1', amountCents: row.amountCents, categoryUid: null, categoryPath: [] }
  return { ...row, accountUid: ACCOUNT, imported: false, splits: [split] }
}

/** Whether the book is a plain one, which shows a notice above every page. */
let plain = false

type Init = { params?: { path?: { uid?: string }; query?: { from?: string; to?: string } } }

function answer(path: string, init: Init = {}): unknown {
  const { from = '', to = '9999' } = init.params?.query ?? {}
  switch (path) {
    case '/api/book/state':
      return { state: 'UNLOCKED', encrypted: !plain, secretsAllowed: true }
    case '/api/settings':
      return { locale: 'en-US', fyStartMonth: 1, fyStartDay: 1, firstDayOfWeek: 1 }
    case '/api/currencies':
      return TEST_CURRENCIES
    case '/api/accounts':
      return { groups: [], accounts }
    case '/api/accounts/{uid}':
      return accounts.find((a) => a.uid === init.params?.path?.uid)
    case '/api/accounts/{uid}/register':
      return {
        accountUid: ACCOUNT,
        currency: 'USD',
        rows: rows.filter((r) => r.postedOn >= from && r.postedOn <= to),
        prevCursor: null,
        nextCursor: null,
      }
    case '/api/transactions/{uid}':
      return detail(init.params!.path!.uid!)
    case '/api/payees':
      return { payees: [] }
    case '/api/categories':
      return { categories: [] }
    default:
      return { status: 'ok' }
  }
}

vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string, init?: Init) => ({ data: answer(path, init) })),
  },
}))

/** Sub-pixel rounding. */
const SLACK = 1

const frame = () => new Promise((resolve) => requestAnimationFrame(resolve))

/** Waits for the page to have laid itself out again. */
async function settle() {
  for (let i = 0; i < 4; i++) await frame()
}

async function resize(width: number, height: number) {
  await page.viewport(width, height)
  await settle()
}

const grid = () => screen.getByRole('grid')
const form = (name = 'New transaction') => screen.getByRole('form', { name })
const field = (label: string) => within(form()).getByLabelText(label, { selector: 'input' })
const root = document.documentElement

async function open(width: number, height: number) {
  await page.viewport(width, height)
  render(
    <I18nextProvider i18n={createI18n('en-US')}>
      <QueryClientProvider client={createQueryClient()}>
        <MemoryRouter initialEntries={[`/accounts/${ACCOUNT}`]}>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    </I18nextProvider>,
  )
  await screen.findByRole('form', { name: 'New transaction' })
  await screen.findByText(payee(ROWS - 1))
  if (plain) await screen.findByText(/not encrypted/)
  await settle()
}

/** The part of the window that the fixed header leaves. */
function view() {
  const top = document.querySelector('header')!.getBoundingClientRect().bottom
  return { top, bottom: root.clientHeight, left: 0, right: root.clientWidth }
}

type Box = Pick<DOMRect, 'top' | 'bottom' | 'left' | 'right'>

function isWithin(inner: Box, outer: Box) {
  return (
    inner.top >= outer.top - SLACK &&
    inner.bottom <= outer.bottom + SLACK &&
    inner.left >= outer.left - SLACK &&
    inner.right <= outer.right + SLACK
  )
}

/** The whole form is in view, only the list scrolls, and it shows a usable number of rows. */
function expectFitted(name?: string) {
  expect(root.scrollHeight).toBeLessThanOrEqual(root.clientHeight)
  expect(isWithin(form(name).getBoundingClientRect(), view())).toBe(true)
  expect(grid().scrollHeight).toBeGreaterThan(grid().clientHeight)
  expectUsable()
}

/** The list shows its heading and at least three whole rows. */
function expectUsable() {
  expect(grid().clientHeight).toBeGreaterThanOrEqual(36 + 3 * 32)
}

/** Whether a row is wholly in the list's view, under its sticky heading. */
function rowInView(i: number) {
  const row = screen.queryByText(payee(i))?.closest('[role="row"]')
  if (!row) return false
  const list = grid().getBoundingClientRect()
  const heading = within(grid()).getAllByRole('row')[0]!.getBoundingClientRect()
  const { top, bottom } = row.getBoundingClientRect()
  const end = list.top + grid().clientTop + grid().clientHeight
  return top >= heading.bottom - SLACK && bottom <= end + SLACK
}

// The window settles by its own measuring, waited for frame by frame, not inside React's act().
beforeEach(() => {
  plain = false
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', false)
  // No server is behind the window: without its WebSocket the app is not hidden for losing one.
  vi.stubGlobal('WebSocket', undefined)
})

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

// A 1366 by 768 screen less the browser's own bars, and a full-HD one.
describe.each([
  [1366, 650],
  [1920, 950],
])('an ordinary window (%i by %i)', (width, height) => {
  it('shows the whole entry form, and scrolls only the list', async () => {
    await open(width, height)
    expectFitted()
    expect(rowInView(ROWS - 1)).toBe(true)
  })

  it('does so under a notice', async () => {
    plain = true
    await open(width, height)
    expectFitted()
  })

  it('does so while editing', async () => {
    await open(width, height)
    await userEvent.dblClick(screen.getByText(payee(ROWS - 2)))
    await screen.findByRole('form', { name: 'Edit transaction' })
    await settle()
    expectFitted('Edit transaction')
    expect(rowInView(ROWS - 2)).toBe(true)
  })
})

it('keeps the list still when a row is selected, so that a double click finds it again', async () => {
  await open(1366, 650)
  const height = grid().clientHeight
  const row = screen.getByText(payee(ROWS - 2))
  const { top } = row.getBoundingClientRect()
  await userEvent.click(row)
  await screen.findByRole('form', { name: 'Selected transaction' })
  await settle()
  expect(grid().clientHeight).toBe(height)
  expect(row.getBoundingClientRect().top).toBe(top)
})

describe("a transaction's menu", () => {
  const edge = 8

  async function menuBox() {
    const menu = await screen.findByRole('menu')
    // It fades in where it stays.
    await waitFor(() => expect(getComputedStyle(menu).opacity).toBe('1'))
    const box = menu.getBoundingClientRect()
    expect(
      isWithin(box, { top: 0, left: 0, bottom: root.clientHeight, right: root.clientWidth }),
    ).toBe(true)
    return box
  }

  it('opens where the row is clicked', async () => {
    await open(1366, 650)
    const row = screen.getByText(payee(ROWS - 3)).closest<HTMLElement>('[role="row"]')!
    const { left, top } = row.getBoundingClientRect()
    await userEvent.click(row, { button: 'right', position: { x: 300, y: 10 } })
    const box = await menuBox()
    expect(Math.abs(box.left - (left + 300))).toBeLessThan(edge)
    // Below the point, or above it where there is no room below.
    const y = top + 10
    expect(Math.min(Math.abs(box.top - y), Math.abs(box.bottom - y))).toBeLessThan(edge)
  })

  it('opens beside the selected row by its keys', async () => {
    await open(1366, 650)
    const row = screen.getByText(payee(ROWS - 1)).closest<HTMLElement>('[role="row"]')!
    await userEvent.click(row)
    await userEvent.keyboard('{Shift>}{F10}{/Shift}')
    const box = await menuBox()
    const { top, bottom } = row.getBoundingClientRect()
    expect(Math.min(Math.abs(box.top - bottom), Math.abs(box.bottom - top))).toBeLessThan(edge)
  })

  it.each([
    [1366, 650],
    [360, 740],
  ])('opens beside its button in the form (%i by %i)', async (width, height) => {
    await open(width, height)
    await userEvent.click(screen.getByText(payee(ROWS - 3)))
    const button = await screen.findByRole('button', { name: 'Options' })
    await userEvent.click(button)
    const box = await menuBox()
    const { top, bottom, left, right } = button.getBoundingClientRect()
    expect(Math.min(Math.abs(box.top - bottom), Math.abs(box.bottom - top))).toBeLessThan(edge)
    expect(box.left).toBeLessThan(right)
    expect(box.right).toBeGreaterThan(left)

    // Pressed again, it closes.
    await userEvent.click(button)
    await waitFor(() => expect(screen.queryByRole('menu')).toBeNull())
  })
})

it('keeps the form in view with the filters on two lines', async () => {
  await open(900, 700)
  const text = screen.getByLabelText('Filter')
  const jump = screen.getByLabelText('Jump to date')
  // Where the line breaks depends on the machine's fonts. A wide first filter breaks it on any.
  text.style.width = '30rem'
  await settle()
  expect(jump.getBoundingClientRect().top).toBeGreaterThan(text.getBoundingClientRect().bottom)
  expectFitted()
})

it('shrinks the list, not the form, when the form grows', async () => {
  await open(1366, 768)
  const before = grid().clientHeight

  await userEvent.keyboard('t')
  await userEvent.type(field('To'), 'euro')
  await userEvent.click(await screen.findByRole('option', { name: 'Canary Euro' }))
  await screen.findByLabelText('Amount in EUR')
  await settle()
  const withTransfer = grid().clientHeight
  expect(withTransfer).toBeLessThan(before)
  expectFitted()
  expect(rowInView(ROWS - 1)).toBe(true)

  // Nothing typed as the amount: refused before it is sent.
  await userEvent.click(within(form()).getByRole('button', { name: 'Save' }))
  await within(form()).findByRole('alert')
  await settle()
  expect(grid().clientHeight).toBeLessThan(withTransfer)
  expectFitted()
  expect(rowInView(ROWS - 1)).toBe(true)
})

describe('the row in view when the list changes height', () => {
  it('stays the newest', async () => {
    await open(1366, 950)
    await resize(1366, 650)
    expect(rowInView(ROWS - 1)).toBe(true)
    await resize(1366, 950)
    expect(rowInView(ROWS - 1)).toBe(true)
  })

  it('stays the date jumped to', async () => {
    await open(1366, 950)
    await userEvent.fill(screen.getByLabelText('Jump to date'), day(40))
    await userEvent.click(screen.getByRole('button', { name: 'Go' }))
    await waitFor(() => expect(rowInView(40)).toBe(true))
    await resize(1366, 650)
    expect(rowInView(40)).toBe(true)
  })

  it('stays the one the keyboard is on, which moves on from there', async () => {
    await open(1366, 950)
    grid().focus()
    await userEvent.keyboard('{Home}')
    await waitFor(() => expect(rowInView(0)).toBe(true))
    // To the last whole row in view, which is the first to be lost.
    let last = 0
    while (rowInView(last + 1)) last++
    await userEvent.keyboard('{ArrowDown}'.repeat(last))
    await settle()
    expect(rowInView(last)).toBe(true)

    await resize(1366, 650)
    expect(rowInView(last)).toBe(true)
    await userEvent.keyboard('{ArrowDown}')
    await settle()
    expect(rowInView(last + 1)).toBe(true)
  })

  it('stays at the end when the user has scrolled there', async () => {
    await open(1366, 950)
    grid().focus()
    await userEvent.keyboard('{Home}')
    await waitFor(() => expect(rowInView(0)).toBe(true))
    grid().scrollTop = grid().scrollHeight
    await waitFor(() => expect(rowInView(ROWS - 1)).toBe(true))
    await resize(1366, 650)
    expect(rowInView(ROWS - 1)).toBe(true)
  })
})

// A short desktop window, a phone, and a phone on its side.
describe.each([
  [1024, 400],
  [390, 660],
  [740, 360],
])('a window too small for both (%i by %i)', (width, height) => {
  it('keeps the list usable, and scrolls the page to all of the form', async () => {
    await open(width, height)
    expectUsable()
    expect(root.scrollHeight).toBeGreaterThan(root.clientHeight)
    // Nothing is cut off, or laid over anything else.
    expect(form().getBoundingClientRect().top).toBeGreaterThan(
      grid().getBoundingClientRect().bottom,
    )
    window.scrollTo(0, root.scrollHeight)
    await settle()
    expect(form().getBoundingClientRect().bottom).toBeLessThanOrEqual(root.clientHeight)
    expect(root.scrollWidth).toBeLessThanOrEqual(root.clientWidth)
  })

  it.each([
    ['payment', 'p', ['Date', 'Number', 'Payee', 'Category', 'Memo', 'Amount']],
    ['transfer', 't', ['Date', 'Number', 'From', 'To', 'Pay to', 'Memo', 'Amount']],
  ])('brings each field of a %s into view as it takes focus', async (_, letter, labels) => {
    await open(width, height)
    await userEvent.keyboard(letter)
    await settle()
    expect(root.scrollWidth).toBeLessThanOrEqual(root.clientWidth)
    for (const label of [...labels, ...labels.toReversed()]) {
      field(label).focus()
      await settle()
      expect(isWithin(field(label).getBoundingClientRect(), view()), label).toBe(true)
    }
  })
})

describe('switching account', () => {
  it('leaves the focus on the heading each time, not in the entry form', async () => {
    await open(1280, 800)
    for (const [from, to] of [
      ['Canary Cheque', 'Canary Euro'],
      ['Canary Euro', 'Canary Cheque'],
    ]) {
      await userEvent.click(await screen.findByRole('button', { name: from }))
      await userEvent.click(await screen.findByRole('option', { name: to }))
      const heading = await screen.findByRole('button', { name: to })
      await screen.findByRole('form', { name: 'New transaction' })
      await settle()
      expect(heading).toHaveFocus()
    }
  })
})
