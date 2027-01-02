// The list of investment accounts in a real browser: the columns must line up between accounts, which
// jsdom, with no layout, cannot show. Synthetic data only.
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
import { InvestmentsPage } from './InvestmentsPage'

const LONG = 'Canary fund with a very long name that goes on and on and on and on'

function account(uid: string, name: string, securityName: string, cents: number) {
  return {
    uid,
    name,
    currency: 'USD',
    closed: false,
    valueOnly: false,
    cashCents: cents,
    valuedOn: null,
    linkedCash: [],
    holdings: [
      {
        securityUid: `s-${uid}`,
        securityName,
        symbol: 'CNRY',
        currency: 'USD',
        quantityE8: `${cents * 1_000_000}`,
        priceE10: '80000000000',
        priceOn: '2026-01-02',
        marketValueCents: cents,
        costBasisCents: cents,
        unrealisedGainCents: -cents,
        realisedGainCents: cents,
      },
    ],
    marketValueCents: cents,
    costBasisCents: cents,
    unrealisedGainCents: -cents,
    realisedGainCents: cents,
    valueCents: cents,
  }
}

vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => ({
      data:
        path === '/api/investments'
          ? {
              accounts: [
                account('a-1', 'Canary one', 'C', 100),
                account('a-2', 'Canary two'.repeat(10), LONG, 98_765_432_101),
                {
                  ...account('a-3', 'Canary valued', 'C', 200),
                  valueOnly: true,
                  holdings: [],
                },
              ],
            }
          : { securities: [] },
      error: undefined,
    })),
  },
}))

/** Sub-pixel rounding. */
const SLACK = 0.5

/**
 * How wide this data made the page on a 375 px screen when each account had its own table, measured in
 * Chromium with the widest fonts it is run with. The holdings never fitted a phone.
 */
const PHONE_WIDTH_BEFORE = 897

/** The list's table: the one with column headings and the accounts' names. */
const list = () =>
  [...document.querySelectorAll('table')].find((t) => t.querySelector('tbody[aria-label]'))!

/** Each column's right edge, as every row that has all the columns lays it out. */
const rightEdges = () =>
  [...list().querySelectorAll('tr')]
    .filter((row) => row.children.length === 8)
    .map((row) => [...row.children].map((c) => Math.round(c.getBoundingClientRect().right)))

/** The right edges of the four totals' columns, for every row with a cell of its own in each. */
const totalEdges = () =>
  [...list().querySelectorAll('tr')].flatMap((row) => {
    const edges = new Map<number, number>()
    let at = 0
    for (const cell of row.cells) {
      edges.set(at, Math.round(cell.getBoundingClientRect().right))
      at += cell.colSpan
    }
    const totals = [3, 4, 5, 6].map((column) => edges.get(column))
    return totals.includes(undefined) ? [] : [totals]
  })

const overflowing = () =>
  [...list().querySelectorAll<HTMLElement>('th, td')]
    .filter((cell) => cell.scrollWidth > cell.clientWidth + SLACK)
    .map((cell) => cell.textContent)

beforeEach(() => localStorage.clear())
afterEach(cleanup)

describe('investment accounts layout', () => {
  it.each([1400, 375])('lines up the columns between accounts at %i px', async (width) => {
    await page.viewport(width, 800)
    const client = createQueryClient()
    seedCurrencies(client)
    const screen = render(
      <MantineProvider>
        <I18nextProvider i18n={createI18n('en-US')}>
          <QueryClientProvider client={client}>
            <MemoryRouter>
              <InvestmentsPage />
            </MemoryRouter>
          </QueryClientProvider>
        </I18nextProvider>
      </MantineProvider>,
    )
    await screen.findByText(LONG)
    const edges = rightEdges()
    // The headings, and a holding and a total for each of the two accounts.
    expect(edges).toHaveLength(5)
    for (const row of edges) expect(row).toEqual(edges[0])
    expect(overflowing()).toEqual([])
    // The row of the account kept by valuation spans the table.
    const form = list().querySelector('form')!.closest('td')!
    expect(form.colSpan).toBe(8)
    expect(document.documentElement.scrollWidth).toBeLessThanOrEqual(
      width > 1000 ? document.documentElement.clientWidth : PHONE_WIDTH_BEFORE,
    )
  })

  it.each([1400, 375])('lines up the columns with an account collapsed at %i px', async (width) => {
    await page.viewport(width, 800)
    localStorage.setItem('money-redux.investments.collapsed', JSON.stringify(['a-2']))
    const client = createQueryClient()
    seedCurrencies(client)
    const screen = render(
      <MantineProvider>
        <I18nextProvider i18n={createI18n('en-US')}>
          <QueryClientProvider client={client}>
            <MemoryRouter>
              <InvestmentsPage />
            </MemoryRouter>
          </QueryClientProvider>
        </I18nextProvider>
      </MantineProvider>,
    )
    await screen.findByRole('button', { name: `Expand ${'Canary two'.repeat(10)}` })
    const edges = totalEdges()
    // The headings, the open account's holding and total, and the collapsed account's row.
    expect(edges).toHaveLength(4)
    for (const row of edges) expect(row).toEqual(edges[0])
    expect(overflowing()).toEqual([])
  })
})
