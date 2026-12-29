// An investment account's views on a phone, in a real browser. InvestmentAccountPage.test.tsx covers
// the behaviour.
import { QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { page } from 'vitest/browser'
import { createQueryClient } from '../api/queryClient'
import { App } from '../app/App'
import { createI18n } from '../i18n'
import { TEST_CURRENCIES } from '../test/currencies'

// Synthetic data only, with canary strings.
const LONG = 'Canary Diversified International Shares Trust'

const account = {
  uid: 'i-1',
  name: 'Canary Shares',
  kind: 'investment',
  currency: 'USD',
  closed: false,
  valueOnly: false,
  balanceCents: 0,
  availableCents: 0,
  valueCents: 203542800,
  favourite: false,
  linkedCashOf: [],
}

const txns = Array.from({ length: 60 }, (_, i) => ({
  uid: `t-${i}`,
  postedOn: '2026-12-28',
  activity: 'reinvest_cap_gain_tapered',
  securityUid: 's-1',
  securityName: LONG,
  securityCurrency: 'USD',
  clearedState: 'reconciled',
  voided: false,
  quantityE8: 123_456_789_012,
  priceE10: 1_234_567_800_000,
  commissionCents: 1250,
  totalCents: 150_000_000,
  splitAdjusted: true,
  memo: null,
  transfer: null,
  cash: null,
  version: 1,
}))

const holding = {
  securityUid: 's-1',
  securityName: LONG,
  symbol: 'CNRY.AX',
  currency: 'USD',
  quantityE8: 123_456_789_012,
  priceE10: 1_234_567_800_000,
  priceOn: '2026-12-28',
  marketValueCents: 150_000_000,
  costBasisCents: 160_000_000,
  costMethod: 'AVERAGE',
  unrealisedGainCents: -10_000_000,
  gainE6: -62_500,
  incomeCents: 12_345_678,
  realisedGainCents: 0,
  lastTransactionOn: '2026-12-28',
  shareE6: 185012,
}

function answer(path: string): unknown {
  switch (path) {
    case '/api/book/state':
      return { state: 'UNLOCKED', encrypted: true, secretsAllowed: true }
    case '/api/settings':
      return { locale: 'en-US', homePanels: [] }
    case '/api/currencies':
      return TEST_CURRENCIES
    case '/api/accounts':
      return { groups: [], accounts: [account] }
    case '/api/accounts/{uid}':
      return account
    case '/api/accounts/{uid}/investment-transactions':
      return { currency: 'USD', rows: txns, prevCursor: null, nextCursor: null }
    case '/api/securities':
      return { securities: [] }
    case '/api/investments':
      return {
        accounts: [
          { ...account, cashCents: 5000, linkedCash: [], holdings: [holding], heldTotal: holding },
        ],
      }
    default:
      return { status: 'ok' }
  }
}

vi.mock('../api/client', () => ({
  api: { GET: vi.fn(async (path: string) => ({ data: answer(path) })) },
}))

async function open(path: string, width: number) {
  await page.viewport(width, 800)
  render(
    <I18nextProvider i18n={createI18n('en-US')}>
      <QueryClientProvider client={createQueryClient()}>
        <MemoryRouter initialEntries={[path]}>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    </I18nextProvider>,
  )
}

const root = document.documentElement
const cut = (el: Element) => el.scrollWidth > el.clientWidth + 1

afterEach(cleanup)

describe('an investment account on a phone', () => {
  it('fits the investment transactions in the window, their figures whole', async () => {
    await open('/accounts/i-1', 375)
    const grid = await screen.findByRole('grid', { name: 'Investment transactions' })
    await waitFor(() => expect(grid.querySelector('[role="gridcell"]')).not.toBeNull())
    expect(cut(root)).toBe(false)
    expect(cut(grid)).toBe(false)
    const row = grid.querySelector('[aria-selected="true"]')!
    const [date, name, total] = row.querySelectorAll('[role="gridcell"]')
    expect(cut(date)).toBe(false)
    expect(cut(total)).toBe(false)
    // The activity is under the investment, within the row.
    const activity = name.lastElementChild!.getBoundingClientRect()
    expect(activity.top).toBeGreaterThanOrEqual(
      name.firstElementChild!.getBoundingClientRect().bottom - 1,
    )
    expect(activity.bottom).toBeLessThanOrEqual(row.getBoundingClientRect().bottom + 1)
  })

  it('scrolls the holdings sideways in place, the names staying in view', async () => {
    await open('/accounts/i-1/holdings', 375)
    const name = await screen.findByText(LONG)
    expect(cut(root)).toBe(false)
    const scroller = [...document.querySelectorAll('div')].find(
      (d) => d.contains(name) && getComputedStyle(d).overflowX === 'auto',
    )!
    expect(cut(scroller)).toBe(true)
    const before = name.getBoundingClientRect().left
    scroller.scrollLeft = scroller.scrollWidth
    await waitFor(() => expect(scroller.scrollLeft).toBeGreaterThan(0))
    expect(Math.abs(name.getBoundingClientRect().left - before)).toBeLessThanOrEqual(1)
  })
})

describe('the form under the investment transactions', () => {
  const form = (name: string) => screen.findByRole('form', { name })

  it.each([1200, 375])('is as high for every activity, in a window %i wide', async (width) => {
    await open('/accounts/i-1', width)
    const entry = await form('New investment transaction')
    const { height } = entry.getBoundingClientRect()
    const activity = entry.querySelector<HTMLSelectElement>('select')!
    const total = () => within(entry).getByLabelText('Total').getBoundingClientRect().left
    const place = total()
    await userEvent.selectOptions(activity, 'interest')
    expect(total()).toBe(place)
    for (const name of ['dividend', 'remove_shares', 'reinvest_interest', 'add_shares']) {
      await userEvent.selectOptions(activity, name)
      expect(entry.getBoundingClientRect().height).toBe(height)
    }
  })

  it('is as high for the transaction selected, so the list stays still', async () => {
    await open('/accounts/i-1', 1200)
    const { height } = (await form('New investment transaction')).getBoundingClientRect()
    const grid = screen.getByRole('grid', { name: 'Investment transactions' })
    await userEvent.click(grid.querySelectorAll('[role="row"]')[3])
    const shown = await form('Selected transaction')
    expect(shown.getBoundingClientRect().height).toBe(height)
    expect(cut(root)).toBe(false)
  })

  it('fits a phone', async () => {
    await open('/accounts/i-1', 375)
    const entry = await form('New investment transaction')
    expect(cut(root)).toBe(false)
    for (const input of entry.querySelectorAll('input, select, button')) {
      const box = input.getBoundingClientRect()
      expect(box.left).toBeGreaterThanOrEqual(0)
      expect(box.right).toBeLessThanOrEqual(375)
    }
  })
})
