// The Bills table at phone width: the important cells and actions must fit in a real browser.
import { AppShell, MantineProvider } from '@mantine/core'
import '@mantine/core/styles.css'
import { QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { page } from 'vitest/browser'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { seedCurrencies } from '../test/currencies'
import { BillsPage } from './BillsPage'

const bills = [
  {
    scheduleUid: 's-1',
    occurrenceOn: '2030-01-10',
    dueOn: '2030-01-10',
    overdue: false,
    accountUid: 'a-1',
    accountName: 'Canary Cheque',
    currency: 'USD',
    payeeName: 'Canary Power',
    amountCents: -12345,
    amountMethod: 'fixed',
    frequency: 'monthly',
    intervalCount: 1,
    autoEnter: false,
    linesMatch: true,
    version: 4242,
    lines: [],
  },
]

vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async () => ({ data: { bills }, error: undefined })),
    POST: vi.fn(),
  },
}))

vi.mock('./AccountsForecast', () => ({ AccountsForecast: () => <div /> }))
vi.mock('../settings/FormatSettings', () => ({ useFormatLocale: () => 'en-GB' }))

afterEach(cleanup)

describe('bills list layout', () => {
  it('shows the due date, payee, amount and actions without sideways scrolling at 360 px', async () => {
    await page.viewport(360, 800)
    const client = createQueryClient()
    seedCurrencies(client)
    const screen = render(
      <MantineProvider>
        <I18nextProvider i18n={createI18n('en-US')}>
          <QueryClientProvider client={client}>
            <AppShell padding="md">
              <AppShell.Main>
                <MemoryRouter>
                  <BillsPage />
                </MemoryRouter>
              </AppShell.Main>
            </AppShell>
          </QueryClientProvider>
        </I18nextProvider>
      </MantineProvider>,
    )

    const row = await screen.findByTestId('bill')
    expect(row.children[0]).toHaveTextContent('10/01/2030')
    expect(row.children[1]).toHaveTextContent('Canary Power')
    expect(row.children[3]).toHaveTextContent('-US$123.45')
    expect(screen.getByRole('button', { name: /Enter Canary Power/ })).toBeVisible()
    expect(screen.getByRole('button', { name: /Skip Canary Power/ })).toBeVisible()
    expect(
      screen.getByRole('button', { name: /Change this occurrence of Canary Power/ }),
    ).toBeVisible()
    expect(screen.getByRole('link', { name: 'Edit Canary Power' })).toBeVisible()

    const bounds = row.getBoundingClientRect()
    expect(bounds.left).toBeGreaterThanOrEqual(0)
    expect(bounds.right).toBeLessThanOrEqual(document.documentElement.clientWidth)
    expect(document.documentElement.scrollWidth).toBeLessThanOrEqual(
      document.documentElement.clientWidth,
    )
    expect(row.children[2]).not.toBeVisible()
    expect(row.children[0].scrollWidth).toBeLessThanOrEqual(row.children[0].clientWidth)
  })
})
