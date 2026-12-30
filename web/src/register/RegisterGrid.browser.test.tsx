// The register's rows in a real browser: what can be read of them at a phone's width.
import { MantineProvider } from '@mantine/core'
import { cleanup, render, screen, within } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { page } from 'vitest/browser'
import { theme } from '../app/theme'
import { createI18n } from '../i18n'
import { RegisterGrid } from './RegisterGrid'
import type { RegisterRow } from './useRegister'

// Synthetic data only, with canary strings.
const ROWS = 60
const PAYEE = 'Canary Grocer'

const rows = Array.from({ length: ROWS }, (_, i) => ({
  uid: `t-${i}`,
  postedOn: '2026-12-28',
  kind: 'standard',
  number: String(i),
  payeeName: `${PAYEE} ${i}`,
  amountCents: i % 2 ? 11420178 : -11420178,
  paymentCents: 11420178,
  clearedState: 'cleared',
  voided: false,
  version: 1,
  runningBalanceCents: -11420178,
  splitCount: 1,
  investment: false,
})) as RegisterRow[]

const noop = () => {}

function show(kind: string, ticking: boolean, shown = rows) {
  render(
    <MantineProvider theme={theme}>
      <I18nextProvider i18n={createI18n('en-AU')}>
        {/* The page's own padding, and the height the rest of it leaves. */}
        <div style={{ display: 'flex', height: 400, padding: 'var(--mantine-spacing-md)' }}>
          <RegisterGrid
            rows={shown}
            kind={kind}
            currency="AUD"
            digits={2}
            // Says A$, which is wider than an Australian's $.
            locale="en-US"
            landing="end"
            hasPrevious={false}
            hasNext={false}
            loading={false}
            loadPrevious={noop}
            loadNext={noop}
            tick={ticking ? { isTicked: () => false, toggle: noop } : undefined}
          />
        </div>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const frame = () => new Promise((resolve) => requestAnimationFrame(resolve))

async function settle() {
  for (let i = 0; i < 4; i++) await frame()
}

const lastRow = () => screen.getByText(`${PAYEE} ${ROWS - 1}`).closest<HTMLElement>('[role="row"]')!

beforeEach(() => vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', false))
afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

// Issue 629.
describe.each([
  ['a bank account', 'bank', false],
  ['a loan', 'loan', false],
  ['a bank account being balanced', 'bank', true],
  ['a loan being balanced', 'loan', true],
])('at 360 pixels, the list of %s', (_, kind, ticking) => {
  it('shows all of the date, payee, amounts and balance without scrolling sideways', async () => {
    await page.viewport(360, 740)
    show(kind, ticking)
    await screen.findByText(`${PAYEE} ${ROWS - 1}`)
    await settle()

    const grid = screen.getByRole('grid')
    expect(grid.scrollWidth).toBeLessThanOrEqual(grid.clientWidth)
    const heading = within(grid).getAllByRole('columnheader')
    const cells = within(lastRow()).getAllByRole('gridcell')
    expect(cells).toHaveLength(ticking ? 6 : 5)
    const list = grid.getBoundingClientRect()
    const row = lastRow().getBoundingClientRect()
    for (const cell of [...heading, ...cells]) {
      // Not cut off, nor over the edge of the list or of its column.
      expect(cell.scrollWidth, cell.textContent).toBeLessThanOrEqual(cell.clientWidth)
      expect(cell.getBoundingClientRect().right).toBeLessThanOrEqual(list.right)
      if (!cell.textContent) continue
      const text = document.createRange()
      text.selectNodeContents(cell)
      expect(text.getBoundingClientRect().left, cell.textContent).toBeGreaterThanOrEqual(
        cell.getBoundingClientRect().left - 1,
      )
    }
    // Each cell under its own heading, and none over another.
    cells.forEach((cell, i) => {
      const box = cell.getBoundingClientRect()
      expect(box.left).toBeCloseTo(heading[i]!.getBoundingClientRect().left, 0)
      expect(box.top).toBeGreaterThanOrEqual(row.top)
      expect(box.bottom).toBeLessThanOrEqual(row.bottom)
      cells.slice(i + 1).forEach((other) => {
        const next = other.getBoundingClientRect()
        const apart =
          box.right <= next.left ||
          next.right <= box.left ||
          box.bottom <= next.top + 1 ||
          next.bottom <= box.top + 1
        expect(apart, `${cell.textContent} and ${other.textContent}`).toBe(true)
      })
    })
  })
})

// More than the columns have room for, in all of them, under a payee longer than the row.
it.each([
  ['fits', false, 123456789],
  ['scrolls', true, 123456789012],
])('draws no figure of a loan over another, however wide: %s', async (_, ticking, cents) => {
  await page.viewport(360, 740)
  const payeeName = `${PAYEE} and his very long name, Proprietary Limited`
  const wide = { amountCents: cents, paymentCents: cents, runningBalanceCents: cents }
  show('loan', ticking, [{ ...rows[0]!, uid: 't-wide', payeeName, ...wide }])
  const row = (await screen.findByText(payeeName)).closest<HTMLElement>('[role="row"]')!
  await settle()
  const [payment, principal, balance] = within(row).getAllByRole('gridcell').slice(-3)
  for (const cell of [payment!, principal!, balance!]) {
    expect(cell.scrollWidth, cell.textContent).toBeLessThanOrEqual(cell.clientWidth)
  }
  const [first, second, third] = [payment!, principal!, balance!].map((c) =>
    c.getBoundingClientRect(),
  )
  expect(first!.right).toBeLessThanOrEqual(second!.left)
  expect(second!.right).toBeLessThanOrEqual(third!.left)
  const grid = screen.getByRole('grid')
  expect(grid.scrollWidth > grid.clientWidth).toBe(ticking)
})

it('keeps the newest row in view as the window narrows and widens again', async () => {
  const inView = () => {
    const list = screen.getByRole('grid').getBoundingClientRect()
    const row = lastRow().getBoundingClientRect()
    return row.top >= list.top && row.bottom <= list.bottom + 1
  }
  await page.viewport(1200, 740)
  show('bank', false)
  await screen.findByText(`${PAYEE} ${ROWS - 1}`)
  await settle()
  expect(inView()).toBe(true)
  await page.viewport(360, 740)
  await settle()
  expect(inView()).toBe(true)
  await page.viewport(1200, 740)
  await settle()
  expect(inView()).toBe(true)
})
