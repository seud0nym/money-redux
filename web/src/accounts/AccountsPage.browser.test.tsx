// The list of accounts in a real browser: the columns must line up between groups, which jsdom, with
// no layout, cannot show. Synthetic data only.
import { MantineProvider } from '@mantine/core'
import '@mantine/core/styles.css'
import { QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { page } from 'vitest/browser'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { seedCurrencies } from '../test/currencies'
import { AccountsPage } from './AccountsPage'

const LONG = 'Canary account with a very long name that goes on and on and on'
const UNBROKEN = 'Canary'.repeat(30)

function account(uid: string, name: string, groupUid: string, cents: number, closed = false) {
  return {
    uid,
    name,
    kind: 'bank',
    groupUid,
    currency: 'USD',
    balanceCents: cents,
    availableCents: cents,
    closed,
    favourite: false,
  }
}

/** Accounts of the usual kind: short words and everyday amounts. */
const ORDINARY = [
  account('b-1', 'Canary cash', 'g-1', 1_234),
  account('b-2', 'Canary everyday savings', 'g-2', -123_456),
]

const EXTREME = [
  account('a-1', 'C', 'g-1', 1),
  account('a-2', LONG, 'g-2', -987_654_321_012),
  account('a-3', UNBROKEN, 'g-2', 12_345),
  account('a-4', 'Canary shut', 'g-1', -999_999_999_999, true),
]

let accounts = EXTREME

vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async () => ({
      data: {
        groups: [
          { uid: 'g-1', name: 'Canary short', sort: 1 },
          { uid: 'g-2', name: 'Canary long', sort: 2 },
        ],
        accounts,
      },
      error: undefined,
    })),
  },
}))

/** Sub-pixel rounding. */
const SLACK = 0.5

/** The right edges of the Balance, Available and edit cells' contents, for every row that has them. */
function rightEdges() {
  return [...document.querySelectorAll('tbody tr')]
    .filter((row) => row.children.length === 4)
    .map((row) =>
      [...row.children].slice(1, 3).map((cell) => Math.round(cell.getBoundingClientRect().right)),
    )
}

/** Cells whose content does not fit in them. */
const overflowing = () =>
  [...document.querySelectorAll<HTMLElement>('th, td')]
    .filter((cell) => cell.scrollWidth > cell.clientWidth + SLACK)
    .map((cell) => cell.textContent)

beforeEach(() => localStorage.clear())
afterEach(cleanup)

function renderPage() {
  const client = createQueryClient()
  seedCurrencies(client)
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <AccountsPage />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

describe('accounts list layout', () => {
  it.each([1200, 375])('lines up the columns between groups at %i px', async (width) => {
    await page.viewport(width, 800)
    accounts = EXTREME
    const screen = renderPage()
    await screen.findByRole('link', { name: LONG })
    const check = () => {
      const edges = rightEdges()
      expect(edges.length).toBeGreaterThanOrEqual(4)
      for (const row of edges) expect(row).toEqual(edges[0])
      const icons = [...document.querySelectorAll('tbody a[aria-label^="Edit"]')].map((icon) =>
        Math.round(icon.getBoundingClientRect().right),
      )
      expect(new Set(icons).size).toBe(1)
      expect(overflowing()).toEqual([])
    }
    check()
    // A closed account, with the largest amount, moves every group's columns alike.
    screen.getByRole('switch', { name: 'Show closed accounts' }).click()
    await screen.findByRole('link', { name: 'Canary shut' })
    check()
    if (width > 1000)
      expect(document.documentElement.scrollWidth).toBeLessThanOrEqual(
        document.documentElement.clientWidth,
      )
  })

  it.each([1200, 375])('lines up the columns with a group collapsed at %i px', async (width) => {
    await page.viewport(width, 800)
    accounts = EXTREME
    localStorage.setItem('money-redux.accounts.collapsed', JSON.stringify(['g-2']))
    const screen = renderPage()
    await screen.findByRole('button', { name: 'Expand Canary long' })
    const edges = rightEdges()
    // The open group's account and total, and the collapsed group's total.
    expect(edges).toHaveLength(3)
    for (const row of edges) expect(row).toEqual(edges[0])
    expect(overflowing()).toEqual([])
  })

  it('is no wider than a phone screen', async () => {
    await page.viewport(375, 800)
    accounts = ORDINARY
    const screen = renderPage()
    await screen.findByRole('link', { name: 'Canary cash' })
    expect(document.documentElement.scrollWidth).toBeLessThanOrEqual(
      document.documentElement.clientWidth,
    )
  })
})
