import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { seedCurrencies } from '../test/currencies'
import { AccountScreen } from './AccountForm'

// Synthetic data only.
const list = {
  groups: [{ uid: 'g-1', name: 'Everyday', sortOrder: 1 }],
  accounts: [
    { uid: 'a-1', name: 'Canary Cheque', kind: 'bank', currency: 'USD', closed: false },
    { uid: 'a-9', name: 'Canary Broker', kind: 'investment', currency: 'USD', closed: false },
  ],
}
const detail = {
  uid: 'a-1',
  name: 'Canary Cheque',
  kind: 'bank',
  groupUid: 'g-1',
  currency: 'USD',
  currencyLocked: false,
  balanceCents: 0,
  clearedBalanceCents: 0,
  reconciledBalanceCents: 0,
  closed: false,
  closedOn: null,
  openedOn: '2020-01-01',
  favourite: false,
  includeInForecast: true,
  institutionUid: 'i-1',
  version: 7,
  sortOrder: 3,
  relatedAccountUid: null,
  notes: null,
}

const get = vi.fn()
const post = vi.fn()
const put = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...a: unknown[]) => get(...a),
    POST: (...a: unknown[]) => post(...a),
    PUT: (...a: unknown[]) => put(...a),
  },
}))

function renderAt(path: string) {
  const client = createQueryClient()
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter initialEntries={[path]}>
            <Routes>
              <Route path="/accounts" element={<p data-testid="list-page" />} />
              <Route path="/accounts/new" element={<AccountScreen />} />
              <Route path="/accounts/:uid/edit" element={<AccountScreen />} />
            </Routes>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

beforeEach(() => {
  get.mockReset()
  post.mockReset()
  put.mockReset()
  get.mockImplementation(async (path: string) =>
    path === '/api/accounts'
      ? { data: list, error: undefined }
      : { data: structuredClone(detail), error: undefined },
  )
})

describe('kind-dependent fields', () => {
  it('shows card fields only for a credit card, and a related account only for an investment', async () => {
    renderAt('/accounts/new')
    const kind = await screen.findByLabelText('Kind')
    expect(screen.queryByLabelText('Credit limit')).not.toBeInTheDocument()
    expect(screen.queryByLabelText('Related account')).not.toBeInTheDocument()
    await userEvent.selectOptions(kind, 'credit_card')
    expect(screen.getByLabelText('Credit limit')).toBeInTheDocument()
    expect(screen.getByLabelText('Payment due day')).toBeInTheDocument()
    await userEvent.selectOptions(kind, 'investment')
    expect(screen.queryByLabelText('Credit limit')).not.toBeInTheDocument()
    expect(screen.getByLabelText('Related account')).toBeInTheDocument()
    expect(screen.queryByLabelText('Interest rate')).not.toBeInTheDocument()
  })

  it('says under the related account that linking leaves it out of the forecast', async () => {
    renderAt('/accounts/new')
    await userEvent.selectOptions(await screen.findByLabelText('Kind'), 'investment')
    expect(screen.getByLabelText('Related account')).toHaveAccessibleDescription(
      'Linking a bank or cash account leaves it out of the forecast. To put it back, turn on Include in forecast on that account.',
    )
  })

  it('explains that a card with no payment rule can use a finished statement minimum', async () => {
    renderAt('/accounts/new')
    await userEvent.selectOptions(await screen.findByLabelText('Kind'), 'credit_card')
    expect(screen.getByLabelText('Payment amount')).toHaveAccessibleDescription(
      /first payment after a finished statement uses that statement's entered minimum/,
    )
  })

  it('cannot change the kind of an existing account', async () => {
    renderAt('/accounts/a-1/edit')
    const kind = await screen.findByLabelText('Kind')
    expect(kind).toHaveAttribute('readonly')
    expect(screen.getByLabelText('Name')).toHaveValue('Canary Cheque')
  })

  it('cannot change the currency of an account the server says is fixed, and says why', async () => {
    renderAt('/accounts/a-1/edit')
    expect(await screen.findByLabelText('Currency')).toBeEnabled()
    cleanup()
    get.mockImplementation(async (path: string) =>
      path === '/api/accounts'
        ? { data: list, error: undefined }
        : { data: { ...detail, currencyLocked: true }, error: undefined },
    )
    renderAt('/accounts/a-1/edit')
    const currency = await screen.findByLabelText('Currency')
    expect(currency).toBeDisabled()
    expect(currency).toHaveValue('USD')
    expect(currency).toHaveAccessibleDescription(/^Fixed: this account came from Microsoft Money/)
  })

  it('creates an account, sending amounts as integer minor units, and returns to the list', async () => {
    post.mockResolvedValue({ data: { ...detail, uid: 'a-new' }, error: undefined })
    renderAt('/accounts/new')
    await userEvent.type(await screen.findByLabelText('Name'), 'Canary Card')
    await userEvent.selectOptions(screen.getByLabelText('Kind'), 'credit_card')
    await userEvent.type(screen.getByLabelText('Credit limit'), '5,000.50')
    await userEvent.type(screen.getByLabelText('Payment due day'), '15')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByTestId('list-page')).toBeInTheDocument()
    const body = post.mock.calls[0][1].body
    expect(body).toMatchObject({
      name: 'Canary Card',
      kind: 'credit_card',
      creditLimitCents: 500050,
      paymentDueDay: 15,
      minimumPaymentCents: null,
      relatedAccountUid: null,
    })
    // The default group is asked for by leaving groupUid out.
    expect(body).not.toHaveProperty('groupUid')
  })

  it('sends how a card is paid, and refuses the statement balance without a closing day', async () => {
    post.mockResolvedValue({ data: { ...detail, uid: 'a-new' }, error: undefined })
    renderAt('/accounts/new')
    await userEvent.type(await screen.findByLabelText('Name'), 'Canary Card')
    await userEvent.selectOptions(screen.getByLabelText('Kind'), 'credit_card')
    const rule = screen.getByLabelText('Payment amount')
    expect(rule).toHaveDisplayValue('Bill amount')
    await userEvent.selectOptions(rule, 'Statement balance')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(screen.getByLabelText('Statement closing day')).toHaveAttribute('aria-invalid', 'true')
    expect(post).not.toHaveBeenCalled()
    await userEvent.type(screen.getByLabelText('Statement closing day'), '-1')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await screen.findByTestId('list-page')
    expect(post.mock.calls[0][1].body).toMatchObject({
      statementDay: -1,
      paymentRule: 'statement_balance',
    })
  })

  it('keeps the statement day and payment rule of a card it edits', async () => {
    const card = {
      ...detail,
      kind: 'credit_card',
      statementDay: 20,
      paymentRule: 'statement_balance',
    }
    get.mockImplementation(async (path: string) =>
      path === '/api/accounts'
        ? { data: list, error: undefined }
        : { data: structuredClone(card), error: undefined },
    )
    put.mockResolvedValue({ data: card, error: undefined })
    renderAt('/accounts/a-1/edit')
    expect(await screen.findByLabelText('Statement closing day')).toHaveValue('20')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await screen.findByTestId('list-page')
    expect(put.mock.calls[0][1].body).toMatchObject({
      statementDay: 20,
      paymentRule: 'statement_balance',
    })
  })

  it('keeps the related account of a cash account it edits', async () => {
    const cash = { ...detail, kind: 'cash', relatedAccountUid: 'a-9' }
    get.mockImplementation(async (path: string) =>
      path === '/api/accounts'
        ? { data: list, error: undefined }
        : { data: structuredClone(cash), error: undefined },
    )
    put.mockResolvedValue({ data: cash, error: undefined })
    renderAt('/accounts/a-1/edit')
    await userEvent.type(await screen.findByLabelText('Name'), ' Renamed')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await screen.findByTestId('list-page')
    expect(put.mock.calls[0][1].body).toMatchObject({
      name: 'Canary Cheque Renamed',
      relatedAccountUid: 'a-9',
    })
  })

  it('sends no related account for a new account that is not an investment', async () => {
    post.mockResolvedValue({ data: detail, error: undefined })
    renderAt('/accounts/new')
    await userEvent.type(await screen.findByLabelText('Name'), 'Canary Cash')
    const kind = screen.getByLabelText('Kind')
    await userEvent.selectOptions(kind, 'investment')
    await userEvent.selectOptions(screen.getByLabelText('Related account'), 'a-1')
    await userEvent.selectOptions(kind, 'cash')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await screen.findByTestId('list-page')
    expect(post.mock.calls[0][1].body).toMatchObject({ kind: 'cash', relatedAccountUid: null })
  })

  it('sends no group when "No group" is chosen, and the kind default for forecasting', async () => {
    post.mockResolvedValue({ data: detail, error: undefined })
    renderAt('/accounts/new')
    await userEvent.type(await screen.findByLabelText('Name'), 'Canary Loan')
    await userEvent.selectOptions(screen.getByLabelText('Kind'), 'loan')
    expect(screen.getByLabelText('Include in forecast')).not.toBeChecked()
    await userEvent.selectOptions(screen.getByLabelText('Account group'), '')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await screen.findByTestId('list-page')
    expect(post.mock.calls[0][1].body).toMatchObject({ groupUid: null, includeInForecast: false })
  })
})

describe('validation and server errors', () => {
  it('refuses a blank name before sending and highlights the field', async () => {
    renderAt('/accounts/new')
    await userEvent.click(await screen.findByRole('button', { name: 'Save' }))
    expect(screen.getByText('Name is not valid.')).toBeInTheDocument()
    expect(screen.getByLabelText('Name')).toHaveAttribute('aria-invalid', 'true')
    expect(post).not.toHaveBeenCalled()
    // Typing in the field clears its error.
    await userEvent.type(screen.getByLabelText('Name'), 'Canary')
    expect(screen.queryByText('Name is not valid.')).not.toBeInTheDocument()
    expect(screen.getByLabelText('Name')).not.toHaveAttribute('aria-invalid', 'true')
  })

  it('refuses an amount that is not a number', async () => {
    renderAt('/accounts/new')
    await userEvent.selectOptions(await screen.findByLabelText('Kind'), 'credit_card')
    await userEvent.type(screen.getByLabelText('Name'), 'Canary Card')
    await userEvent.type(screen.getByLabelText('Credit limit'), 'abc')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(screen.getByText('Credit limit is not a valid amount.')).toBeInTheDocument()
    expect(screen.getByLabelText('Credit limit')).toHaveAttribute('aria-invalid', 'true')
    expect(post).not.toHaveBeenCalled()
  })

  it('shows a server error code through i18n, highlighting the field it names', async () => {
    post.mockResolvedValue({
      data: undefined,
      error: { code: 'ACCOUNT_CLOSED_BEFORE_OPENED', params: { field: 'closedOn' } },
    })
    renderAt('/accounts/new')
    await userEvent.type(await screen.findByLabelText('Name'), 'Canary')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(
      await screen.findByText('The closing date cannot be before the opening date.'),
    ).toBeInTheDocument()
    expect(screen.getByLabelText('Closed on')).toHaveAttribute('aria-invalid', 'true')
  })

  it('asks for a reload after a save from an outdated page, and keeps what was typed', async () => {
    put.mockResolvedValue({ data: undefined, error: { code: 'WEB_APP_OUTDATED', params: {} } })
    renderAt('/accounts/a-1/edit')
    const name = await screen.findByLabelText('Name')
    await userEvent.type(name, ' edited')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByText(/The app has been updated.*Reload the page/)).toBeInTheDocument()
    expect(screen.getByLabelText('Name')).toHaveValue('Canary Cheque edited')
    expect(screen.queryByTestId('list-page')).not.toBeInTheDocument()
  })

  it('refuses a stale save and reloads on request', async () => {
    put.mockResolvedValue({ data: undefined, error: { code: 'STALE', params: {} } })
    renderAt('/accounts/a-1/edit')
    const name = await screen.findByLabelText('Name')
    await userEvent.type(name, ' edited')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(put.mock.calls[0][1].params.query.version).toBe(7)
    expect(await screen.findByText(/changed elsewhere/)).toBeInTheDocument()
    expect(screen.queryByTestId('list-page')).not.toBeInTheDocument()
    get.mockImplementation(async (path: string) =>
      path === '/api/accounts'
        ? { data: list, error: undefined }
        : { data: { ...detail, name: 'Canary Renamed', version: 8 }, error: undefined },
    )
    await userEvent.click(screen.getByRole('button', { name: 'Reload' }))
    await waitFor(() => expect(screen.getByLabelText('Name')).toHaveValue('Canary Renamed'))
    expect(screen.queryByText(/changed elsewhere/)).not.toBeInTheDocument()
  })
})

describe('background refresh', () => {
  it('keeps what is typed, and the version read, when the account is read again', async () => {
    put.mockResolvedValue({ data: detail, error: undefined })
    const view = renderAt('/accounts/a-1/edit')
    await userEvent.type(await screen.findByLabelText('Name'), ' edited')
    // A refresh (such as after a reconnect) brings a newer version.
    get.mockImplementation(async (path: string) =>
      path === '/api/accounts'
        ? { data: list, error: undefined }
        : { data: { ...detail, name: 'Canary Other', version: 9 }, error: undefined },
    )
    window.dispatchEvent(new Event('online'))
    await new Promise((r) => setTimeout(r, 50))
    expect(screen.getByLabelText('Name')).toHaveValue('Canary Cheque edited')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await screen.findByTestId('list-page')
    expect(put.mock.calls[0][1].params.query.version).toBe(7)
    view.unmount()
  })
})

describe('failed background read', () => {
  it('keeps the form and typed text, and says the refresh failed', async () => {
    const client = createQueryClient()
    seedCurrencies(client)
    client.setDefaultOptions({ queries: { retry: false } })
    render(
      <MantineProvider>
        <I18nextProvider i18n={createI18n('en-US')}>
          <QueryClientProvider client={client}>
            <MemoryRouter initialEntries={['/accounts/a-1/edit']}>
              <Routes>
                <Route path="/accounts/:uid/edit" element={<AccountScreen />} />
              </Routes>
            </MemoryRouter>
          </QueryClientProvider>
        </I18nextProvider>
      </MantineProvider>,
    )
    await userEvent.type(await screen.findByLabelText('Name'), ' edited')
    get.mockResolvedValue({ data: undefined, error: {} })
    await client.refetchQueries({ queryKey: ['accounts'] })
    expect(
      await screen.findByText('The latest changes could not be read. What you have typed is kept.'),
    ).toBeInTheDocument()
    expect(screen.getByLabelText('Name')).toHaveValue('Canary Cheque edited')
  })
})

describe('close and reopen', () => {
  it('closes an account by setting its closing date, keeping fields it does not edit', async () => {
    put.mockResolvedValue({ data: detail, error: undefined })
    renderAt('/accounts/a-1/edit')
    await userEvent.click(await screen.findByRole('button', { name: 'Close account' }))
    await screen.findByTestId('list-page')
    const body = put.mock.calls[0][1].body
    expect(body.closedOn).toMatch(/^\d{4}-\d{2}-\d{2}$/)
    expect(body).toMatchObject({ institutionUid: 'i-1', sortOrder: 3 })
  })

  it('reopens a closed account by clearing its closing date', async () => {
    get.mockImplementation(async (path: string) =>
      path === '/api/accounts'
        ? { data: list, error: undefined }
        : { data: { ...detail, closed: true, closedOn: '2024-05-01' }, error: undefined },
    )
    put.mockResolvedValue({ data: detail, error: undefined })
    renderAt('/accounts/a-1/edit')
    await userEvent.click(await screen.findByRole('button', { name: 'Reopen account' }))
    await screen.findByTestId('list-page')
    expect(put.mock.calls[0][1].body.closedOn).toBeNull()
  })
})

describe('pseudo-locale', () => {
  it('shows no plain English label', async () => {
    get.mockImplementation(async (path: string) =>
      path === '/api/accounts'
        ? { data: list, error: undefined }
        : { data: detail, error: undefined },
    )
    const client = createQueryClient()
    seedCurrencies(client)
    render(
      <MantineProvider>
        <I18nextProvider i18n={createI18n('pseudo')}>
          <QueryClientProvider client={client}>
            <MemoryRouter initialEntries={['/accounts/new']}>
              <Routes>
                <Route path="/accounts/new" element={<AccountScreen />} />
              </Routes>
            </MemoryRouter>
          </QueryClientProvider>
        </I18nextProvider>
      </MantineProvider>,
    )
    expect(await screen.findAllByRole('button', { name: /\[/ })).not.toHaveLength(0)
    expect(screen.queryByText('Save')).not.toBeInTheDocument()
    expect(screen.queryByLabelText('Name')).not.toBeInTheDocument()
  })
})
