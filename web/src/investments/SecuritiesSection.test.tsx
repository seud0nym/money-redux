import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { seedCurrencies } from '../test/currencies'
import { SecuritiesSection } from './SecuritiesSection'

// Synthetic data only.
function security(over: Record<string, unknown> = {}) {
  return {
    uid: 's-1',
    name: 'Canary Fund',
    symbol: 'CNRY',
    exchange: null,
    kind: 'etf',
    currencyCode: 'USD',
    hidden: false,
    closed: false,
    taxExempt: false,
    maturityOn: null,
    notes: null,
    version: 7,
    currencyLocked: true,
    hasHistory: true,
    ...over,
  }
}

const get = vi.fn()
const post = vi.fn()
const put = vi.fn()
const del = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    POST: (...args: unknown[]) => post(...args),
    PUT: (...args: unknown[]) => put(...args),
    DELETE: (...args: unknown[]) => del(...args),
  },
}))

function renderSection() {
  const client = createQueryClient()
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <SecuritiesSection />
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

describe('securities section', () => {
  beforeEach(() => {
    for (const m of [get, post, put, del]) m.mockReset()
    get.mockResolvedValue({
      data: {
        securities: [
          security(),
          security({
            uid: 's-2',
            name: 'Canary Unused',
            symbol: null,
            version: 3,
            currencyLocked: false,
            hasHistory: false,
          }),
          security({ uid: 's-3', name: 'Canary Hidden', hidden: true }),
        ],
      },
      error: undefined,
    })
  })

  it('lists securities, hiding hidden and closed ones until asked', async () => {
    renderSection()
    expect(await screen.findByText('Canary Fund')).toBeInTheDocument()
    expect(screen.queryByText('Canary Hidden')).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('switch', { name: 'Show hidden and closed' }))
    expect(screen.getByText('Canary Hidden')).toBeInTheDocument()
  })

  it('offers delete only for a security with no history', async () => {
    renderSection()
    await screen.findByText('Canary Fund')
    expect(screen.getByRole('button', { name: 'Delete Canary Unused' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Delete Canary Fund' })).not.toBeInTheDocument()
  })

  it('creates a security with the form fields', async () => {
    post.mockResolvedValue({ data: security({ uid: 's-9' }), error: undefined })
    renderSection()
    await screen.findByText('Canary Fund')
    await userEvent.click(screen.getByRole('button', { name: 'New security' }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.type(within(dialog).getByLabelText('Name'), 'Canary New')
    await userEvent.type(within(dialog).getByLabelText('Symbol'), 'CNEW')
    await userEvent.selectOptions(within(dialog).getByLabelText('Kind'), 'bond')
    await userEvent.selectOptions(within(dialog).getByLabelText('Currency'), 'AUD')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save security' }))
    await waitFor(() => expect(post).toHaveBeenCalled())
    expect(post.mock.calls[0][1].body).toEqual({
      name: 'Canary New',
      symbol: 'CNEW',
      exchange: null,
      kind: 'bond',
      currencyCode: 'AUD',
      hidden: false,
      closed: false,
      taxExempt: false,
      maturityOn: null,
      notes: null,
    })
  })

  it('asks for a name before sending', async () => {
    renderSection()
    await screen.findByText('Canary Fund')
    await userEvent.click(screen.getByRole('button', { name: 'New security' }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save security' }))
    expect(await within(dialog).findByText('Enter a name.')).toBeInTheDocument()
    expect(post).not.toHaveBeenCalled()
  })

  it('edits a security with its version, and fixes the currency once it has history', async () => {
    put.mockResolvedValue({ data: security({ closed: true }), error: undefined })
    renderSection()
    await userEvent.click(await screen.findByRole('button', { name: 'Edit Canary Fund' }))
    const dialog = await screen.findByRole('dialog')
    expect(within(dialog).getByLabelText('Currency')).toBeDisabled()
    await userEvent.click(within(dialog).getByRole('switch', { name: /^Closed/ }))
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save security' }))
    await waitFor(() => expect(put).toHaveBeenCalled())
    const args = put.mock.calls[0][1]
    expect(args.params).toEqual({ path: { uid: 's-1' }, query: { version: 7 } })
    expect(args.body).toMatchObject({ name: 'Canary Fund', closed: true, currencyCode: 'USD' })
  })

  it('shows the server error as text', async () => {
    put.mockResolvedValue({ data: undefined, error: { code: 'STALE', params: {} } })
    renderSection()
    await userEvent.click(await screen.findByRole('button', { name: 'Edit Canary Fund' }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save security' }))
    expect(await within(dialog).findByRole('alert')).toBeInTheDocument()
    // The list is read again, so the next editor opens on the current version.
    await waitFor(() => expect(get.mock.calls.length).toBeGreaterThan(1))
  })

  it('deletes an unused security after confirmation', async () => {
    del.mockResolvedValue({ error: undefined })
    renderSection()
    await userEvent.click(await screen.findByRole('button', { name: 'Delete Canary Unused' }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Delete security' }))
    await waitFor(() => expect(del).toHaveBeenCalled())
    expect(del.mock.calls[0][1].params).toEqual({ path: { uid: 's-2' }, query: { version: 3 } })
  })
})
