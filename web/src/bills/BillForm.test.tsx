import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom'
import type { MemoryRouterProps } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { seedCurrencies } from '../test/currencies'
import { BillScreen } from './BillForm'
import { OccurrenceModal } from './OccurrenceModal'
import type { Bill } from './useBills'

// Synthetic data only.
const accounts = {
  groups: [],
  accounts: [
    { uid: 'a-1', name: 'Canary Cheque', kind: 'bank', currency: 'USD', closed: false },
    { uid: 'a-2', name: 'Canary Saver', kind: 'bank', currency: 'USD', closed: false },
  ],
}

const schedule = {
  uid: 's-1',
  version: 7,
  active: true,
  imported: false,
  hasEntries: false,
  accountUid: 'a-1',
  accountName: 'Canary Cheque',
  currency: 'USD',
  payeeUid: 'p-1',
  payeeName: 'Canary Power',
  amountCents: -10000,
  amountMethod: 'fixed',
  frequency: 'monthly',
  intervalCount: 1,
  startOn: '2030-01-10',
  nextDueOn: '2030-02-10',
  occurrencesDone: 1,
  autoEnter: false,
  autoEnterDays: 0,
  lines: [
    { uid: 'l-1', amountCents: -6000, categoryUid: 'c-1', categoryPath: ['Canary Bills'] },
    { uid: 'l-2', amountCents: -4000, categoryPath: [] },
  ],
  exceptions: [] as Record<string, unknown>[],
}

const get = vi.fn()
const post = vi.fn()
const put = vi.fn()
const del = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...a: unknown[]) => get(...a),
    POST: (...a: unknown[]) => post(...a),
    PUT: (...a: unknown[]) => put(...a),
    DELETE: (...a: unknown[]) => del(...a),
  },
}))

let detail: typeof schedule & { memo?: string }

type At = NonNullable<MemoryRouterProps['initialEntries']>[number]

function wrap(ui: React.ReactNode, at: At = '/', client = createQueryClient()) {
  seedCurrencies(client)
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter initialEntries={[at]}>{ui}</MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const screenAt = (at: string) =>
  wrap(
    <Routes>
      <Route path="/bills/new" element={<BillScreen />} />
      <Route path="/bills/:uid/edit" element={<BillScreen />} />
      <Route path="/bills" element={<p data-testid="bills-list" />} />
    </Routes>,
    at,
  )

beforeEach(() => {
  detail = structuredClone(schedule)
  for (const m of [get, post, put, del]) m.mockReset()
  get.mockImplementation((path: string) => {
    const data =
      path === '/api/accounts'
        ? accounts
        : path === '/api/schedules/{uid}'
          ? detail
          : path === '/api/schedule-dates'
            ? { dates: ['2030-02-10', '2030-03-10'] }
            : { payees: [], categories: [] }
    return Promise.resolve({ data, error: undefined })
  })
  const ok = () => Promise.resolve({ data: detail, error: undefined })
  put.mockImplementation(ok)
  del.mockImplementation(ok)
})

describe('bill editor', () => {
  it('takes no change while a save is on its way, and takes it again when refused', async () => {
    detail = { ...schedule, lines: [{ ...schedule.lines[0], amountCents: -10000 }] }
    let answer: (value: unknown) => void = () => {}
    put.mockImplementation(() => new Promise((resolve) => (answer = resolve)))
    screenAt('/bills/s-1/edit')
    const memo = await screen.findByLabelText('Memo')
    await userEvent.type(memo, 'canary memo{Enter}')
    await waitFor(() => expect(memo).toHaveAttribute('readonly'))
    expect(memo).toHaveFocus()

    const fields = ['Payee', 'Amount', 'Category', 'Number', 'Memo', 'Every', 'First date']
    for (const name of [
      ...fields,
      'Next due',
      'Last date (optional)',
      'Number of payments (optional)',
    ]) {
      expect(screen.getByLabelText(name, { selector: 'input' })).toHaveAttribute('readonly')
    }
    await userEvent.keyboard(' more')
    expect(memo).toHaveValue('canary memo')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'deposit')
    expect(screen.getByLabelText('Type')).toHaveValue('bill')
    await userEvent.selectOptions(screen.getByLabelText('Pay from'), 'a-2')
    expect(screen.getByLabelText('Pay from')).toHaveValue('a-1')
    await userEvent.selectOptions(screen.getByLabelText('Frequency'), 'weekly')
    expect(screen.getByLabelText('Frequency')).toHaveValue('monthly')
    await userEvent.click(screen.getByLabelText('Enter automatically'))
    expect(screen.getByLabelText('Enter automatically')).not.toBeChecked()
    expect(screen.getByRole('button', { name: 'Split' })).toBeDisabled()

    memo.focus()
    await act(async () =>
      answer({ error: { code: 'STALE' }, response: new Response(null, { status: 409 }) }),
    )
    await screen.findByRole('alert')
    expect(memo).toHaveFocus()
    await userEvent.type(memo, ' more')
    expect(memo).toHaveValue('canary memo more')
    expect(screen.getByRole('button', { name: 'Split' })).toBeEnabled()
  })

  it.each([['End bill'], ['Delete bill']])(
    'takes no change while %s is on its way',
    async (action) => {
      const hold = () => new Promise(() => {})
      post.mockImplementation(hold)
      del.mockImplementation(hold)
      screenAt('/bills/s-1/edit')
      await userEvent.click(await screen.findByRole('button', { name: action }))
      const dialog = await screen.findByRole('dialog')
      await userEvent.click(within(dialog).getByRole('button', { name: action }))
      // The dialog can be closed while the write is still out.
      await userEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }))
      await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
      const memo = screen.getByLabelText('Memo')
      await userEvent.type(memo, 'canary')
      expect(memo).toHaveValue('')
      // A split bill's category field opens the split editor.
      await userEvent.click(screen.getByLabelText('Category'))
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    },
  )

  it('previews the rule in words with the dates the server gives', async () => {
    screenAt('/bills/s-1/edit')
    const preview = await screen.findByTestId('preview')
    expect(preview).toHaveTextContent('Every month on day 10')
    expect(await within(preview).findAllByRole('listitem')).toHaveLength(2)
    // The stored next date leads the preview while the rule is unchanged.
    const query = get.mock.calls.find(([p]) => p === '/api/schedule-dates')?.[1].params.query
    expect(query.nextDueOn).toBe('2030-02-10')
  })

  it('saves the schedule at the version read, keeping its lines', async () => {
    screenAt('/bills/s-1/edit')
    await userEvent.type(await screen.findByLabelText('Memo'), 'canary memo')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByTestId('bills-list')).toBeInTheDocument()
    const [path, options] = put.mock.calls[0]
    expect(path).toBe('/api/schedules/{uid}')
    expect(options.params.query.version).toBe(7)
    expect(options.body).toMatchObject({
      payeeUid: 'p-1',
      memo: 'canary memo',
      amountCents: -10000,
      nextDueOn: null,
      lines: [
        { uid: 'l-1', amountCents: -6000, categoryUid: 'c-1' },
        { uid: 'l-2', amountCents: -4000, categoryUid: null },
      ],
    })
  })

  it('shows and changes how many days early a bill is entered', async () => {
    detail = { ...schedule, autoEnter: true, autoEnterDays: 3 }
    screenAt('/bills/s-1/edit')
    const early = await screen.findByLabelText('Days before it is due')
    expect(early).toHaveValue('3')
    await userEvent.clear(early)
    await userEvent.type(early, '32')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(
      'Days before it is due is not valid.',
    )
    expect(put).not.toHaveBeenCalled()

    await userEvent.clear(early)
    await userEvent.type(early, '5')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByTestId('bills-list')).toBeInTheDocument()
    expect(put.mock.calls[0][1].body).toMatchObject({ autoEnter: true, autoEnterDays: 5 })
  })

  it('sends no days early for a bill that is not entered automatically', async () => {
    detail = { ...schedule, autoEnter: true, autoEnterDays: 3 }
    screenAt('/bills/s-1/edit')
    await userEvent.click(await screen.findByLabelText('Enter automatically'))
    expect(screen.queryByLabelText('Days before it is due')).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByTestId('bills-list')).toBeInTheDocument()
    expect(put.mock.calls[0][1].body).toMatchObject({ autoEnter: false, autoEnterDays: 0 })
  })

  it('will not save split lines that do not add up to the amount', async () => {
    screenAt('/bills/s-1/edit')
    const amount = await screen.findByLabelText('Amount')
    await userEvent.clear(amount)
    await userEvent.type(amount, '120.00')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('do not add up')
    expect(put).not.toHaveBeenCalled()
  })

  it('shows what is left to assign in the split editor', async () => {
    screenAt('/bills/s-1/edit')
    await userEvent.click(await screen.findByRole('button', { name: 'Split' }))
    const dialog = await screen.findByRole('dialog')
    const total = within(dialog).getByLabelText('Total')
    await userEvent.clear(total)
    await userEvent.type(total, '125.00')
    expect(within(dialog).getByText('Left to assign: $25.00')).toBeInTheDocument()
  })

  it('opens a new bill before there is any account', async () => {
    get.mockImplementation((path: string) =>
      Promise.resolve({
        data:
          path === '/api/accounts'
            ? { groups: [], accounts: [] }
            : { dates: [], payees: [], categories: [] },
        error: undefined,
      }),
    )
    screenAt('/bills/new')
    await userEvent.type(await screen.findByLabelText('Amount'), '25')
    expect(screen.getByLabelText('Amount')).toHaveValue('25')
  })

  it('creates a deposit, making a payee for a new name', async () => {
    post.mockImplementation(() => Promise.resolve({ data: detail, error: undefined }))
    screenAt('/bills/new')
    await userEvent.selectOptions(await screen.findByLabelText('Type'), 'deposit')
    await userEvent.selectOptions(screen.getByLabelText('Deposit into'), 'a-2')
    await userEvent.type(screen.getByLabelText('Payee', { selector: 'input' }), 'Canary Employer')
    await userEvent.type(screen.getByLabelText('Amount'), '2500')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByTestId('bills-list')).toBeInTheDocument()
    // The payee is made by the same write, not by a request of its own.
    expect(post.mock.calls.map(([p]) => p)).toEqual(['/api/schedules'])
    expect(post.mock.calls[0][1].body).toMatchObject({
      accountUid: 'a-2',
      payeeUid: null,
      newPayeeName: 'Canary Employer',
      amountCents: 250000,
      currencyCode: 'USD',
      lines: [{ uid: null, amountCents: 250000 }],
    })
  })

  it('keeps the currency an amount was typed in when the account changes to another', async () => {
    const answer = get.getMockImplementation()!
    let currency = 'USD'
    get.mockImplementation((path: string) =>
      path === '/api/accounts'
        ? Promise.resolve({
            data: { groups: [], accounts: accounts.accounts.map((a) => ({ ...a, currency })) },
            error: undefined,
          })
        : answer(path),
    )
    post.mockResolvedValue({
      data: undefined,
      error: { code: 'ACCOUNT_CURRENCY_CHANGED', params: { field: 'currencyCode' } },
    })
    screenAt('/bills/new')
    await userEvent.selectOptions(await screen.findByLabelText('Pay from'), 'a-1')
    await userEvent.type(screen.getByLabelText('Amount'), '50')
    // Another window changes it; the refusal reads the accounts afresh.
    currency = 'EUR'
    const reads = () => get.mock.calls.filter(([p]) => p === '/api/accounts').length
    const before = reads()
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('currency has changed')
    await waitFor(() => expect(reads()).toBeGreaterThan(before))
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2))
    // Typed again, it is in the new currency.
    await userEvent.clear(screen.getByLabelText('Amount'))
    await userEvent.type(screen.getByLabelText('Amount'), '60')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(3))
    expect(post.mock.calls.map(([, o]) => o.body.currencyCode)).toEqual(['USD', 'USD', 'EUR'])
  })

  it('offers a split the transfers of the currency it starts over in', async () => {
    const answer = get.getMockImplementation()!
    let currency = 'USD'
    get.mockImplementation((path: string) => {
      const [cheque, saver] = accounts.accounts
      const euro = { ...saver, uid: 'a-9', name: 'Canary Euro', currency: 'EUR' }
      return path === '/api/accounts'
        ? Promise.resolve({
            data: { groups: [], accounts: [{ ...cheque, currency }, saver, euro] },
            error: undefined,
          })
        : answer(path)
    })
    post.mockResolvedValue({
      data: undefined,
      error: { code: 'ACCOUNT_CURRENCY_CHANGED', params: { field: 'currencyCode' } },
    })
    screenAt('/bills/new')
    await userEvent.selectOptions(await screen.findByLabelText('Pay from'), 'a-1')
    await userEvent.type(screen.getByLabelText('Amount'), '50')
    currency = 'EUR'
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('currency has changed')

    await userEvent.click(screen.getByRole('button', { name: 'Split' }))
    const dialog = within(await screen.findByRole('dialog'))
    const target = () => dialog.getByLabelText('Line 1: Category', { selector: 'input' })
    await userEvent.type(target(), 'canary')
    expect(
      await screen.findByRole('option', { name: 'Transfer: Canary Saver' }),
    ).toBeInTheDocument()
    expect(screen.queryByRole('option', { name: 'Transfer: Canary Euro' })).not.toBeInTheDocument()

    await userEvent.clear(dialog.getByLabelText('Total'))
    await userEvent.click(target())
    expect(await screen.findByRole('option', { name: 'Transfer: Canary Euro' })).toBeInTheDocument()
    expect(screen.queryByRole('option', { name: 'Transfer: Canary Saver' })).not.toBeInTheDocument()
  })

  it('drops the amounts when the account chosen is in another currency', async () => {
    const answer = get.getMockImplementation()!
    get.mockImplementation((path: string) =>
      path === '/api/accounts'
        ? Promise.resolve({
            data: {
              groups: [],
              accounts: [
                ...accounts.accounts,
                { ...accounts.accounts[0], uid: 'a-9', name: 'Canary Euro', currency: 'EUR' },
              ],
            },
            error: undefined,
          })
        : answer(path),
    )
    screenAt('/bills/new')
    const from = await screen.findByLabelText('Pay from')
    await userEvent.selectOptions(from, 'a-1')
    await userEvent.type(screen.getByLabelText('Amount'), '50')
    // Another account in the same currency keeps the amount, and so does choosing none.
    await userEvent.selectOptions(from, 'a-2')
    await userEvent.selectOptions(from, '')
    expect(screen.getByLabelText('Amount')).toHaveValue('50')
    await userEvent.selectOptions(from, 'a-9')
    expect(screen.getByLabelText('Amount')).toHaveValue('')
  })

  it('sends the currency read with a stored bill, not that of an older account list', async () => {
    detail.currency = 'EUR'
    screenAt('/bills/s-1/edit')
    await userEvent.click(await screen.findByRole('button', { name: 'Save' }))
    await waitFor(() => expect(put).toHaveBeenCalledTimes(1))
    expect(put.mock.calls[0][1].body.currencyCode).toBe('EUR')
  })

  it('saves a reminder with no account without giving it one', async () => {
    Object.assign(detail, { accountUid: null, accountName: null, lines: [] })
    screenAt('/bills/s-1/edit')
    const amount = await screen.findByLabelText('Amount')
    expect(screen.getByLabelText('Pay from')).toHaveDisplayValue('No account: a reminder only')
    await userEvent.clear(amount)
    await userEvent.type(amount, '12.50')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(put).toHaveBeenCalledTimes(1))
    expect(put.mock.calls[0][1].body).toMatchObject({
      accountUid: null,
      currencyCode: null,
      amountCents: -1250,
    })
  })

  it("drops a reminder's amount when its account is in another currency", async () => {
    Object.assign(detail, { accountUid: null, accountName: null, currency: 'EUR', lines: [] })
    screenAt('/bills/s-1/edit')
    const from = await screen.findByLabelText('Pay from')
    await userEvent.selectOptions(from, 'a-1')
    expect(screen.getByLabelText('Amount')).toHaveValue('')
    // Typed again in the account's currency, then back to none: it is not the base currency's.
    await userEvent.type(screen.getByLabelText('Amount'), '5')
    await userEvent.selectOptions(from, '')
    expect(screen.getByLabelText('Amount')).toHaveValue('')
  })

  it('sends the same uid when a new bill is saved again', async () => {
    post.mockResolvedValueOnce({ data: undefined, error: { code: 'UNKNOWN', params: {} } })
    post.mockResolvedValue({ data: detail, error: undefined })
    screenAt('/bills/new')
    await userEvent.selectOptions(await screen.findByLabelText('Pay from'), 'a-1')
    await userEvent.type(screen.getByLabelText('Amount'), '50')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await screen.findByRole('alert')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2))
    expect(post.mock.calls[0][1].body.uid).toBeTruthy()
    expect(post.mock.calls[1][1].body.uid).toBe(post.mock.calls[0][1].body.uid)
  })

  it('says when the preview could not be worked out', async () => {
    const answer = get.getMockImplementation()!
    get.mockImplementation((path: string) =>
      path === '/api/schedule-dates'
        ? Promise.resolve({
            data: undefined,
            error: { code: 'BAD_REQUEST', params: { field: 'monthDay2' } },
          })
        : answer(path),
    )
    screenAt('/bills/s-1/edit')
    expect(await screen.findByRole('alert')).toHaveTextContent('Second day is not valid.')
  })

  it('creates a transfer as money out of one account into another', async () => {
    post.mockResolvedValue({ data: detail, error: undefined })
    screenAt('/bills/new')
    await userEvent.selectOptions(await screen.findByLabelText('Type'), 'transfer')
    await userEvent.selectOptions(screen.getByLabelText('Pay from'), 'a-1')
    await userEvent.selectOptions(screen.getByLabelText('Transfer to'), 'a-2')
    await userEvent.type(screen.getByLabelText('Amount'), '50')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    expect(post.mock.calls[0][1].body).toMatchObject({
      amountCents: -5000,
      lines: [{ transferAccountUid: 'a-2', amountCents: -5000 }],
    })
  })

  it('shows a stale save by its code and reads the schedule again on Reload', async () => {
    put.mockResolvedValue({ data: undefined, error: { code: 'STALE', params: {} } })
    screenAt('/bills/s-1/edit')
    await userEvent.click(await screen.findByRole('button', { name: 'Save' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('changed elsewhere')
    detail.memo = 'canary newer'
    await userEvent.click(screen.getByRole('button', { name: 'Reload' }))
    expect(await screen.findByDisplayValue('canary newer')).toBeInTheDocument()
  })

  it('keeps what is typed when the schedule is read again, and saves at the version first read', async () => {
    put.mockResolvedValue({ data: undefined, error: { code: 'STALE', params: {} } })
    const client = createQueryClient()
    wrap(
      <Routes>
        <Route path="/bills/:uid/edit" element={<BillScreen />} />
      </Routes>,
      '/bills/s-1/edit',
      client,
    )
    const memo = await screen.findByLabelText('Memo')
    await userEvent.type(memo, 'canary typed')
    detail = { ...detail, version: 8, memo: 'canary elsewhere' }

    // As a change message from another window does.
    await act(() => client.invalidateQueries({ queryKey: ['schedule', 's-1'] }))

    expect(memo).toHaveValue('canary typed')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('changed elsewhere')
    expect(put.mock.calls[0][1].params.query.version).toBe(7)
  })

  it('ends a bill after confirming', async () => {
    post.mockResolvedValue({ data: detail, error: undefined })
    screenAt('/bills/s-1/edit')
    await userEvent.click(await screen.findByRole('button', { name: 'End bill' }))
    const dialog = await screen.findByRole('dialog')
    expect(post).not.toHaveBeenCalled()
    await userEvent.click(within(dialog).getByRole('button', { name: 'End bill' }))
    expect(await screen.findByTestId('bills-list')).toBeInTheDocument()
    expect(post).toHaveBeenCalledWith('/api/schedules/{uid}/end', {
      params: { path: { uid: 's-1' }, query: { version: 7 } },
    })
  })

  async function confirmDelete() {
    await userEvent.click(await screen.findByRole('button', { name: 'Delete bill' }))
    const dialog = await screen.findByRole('dialog')
    expect(del).not.toHaveBeenCalled()
    await userEvent.click(within(dialog).getByRole('button', { name: 'Delete bill' }))
  }

  it('deletes a bill that nothing was entered from, after confirming', async () => {
    del.mockResolvedValue({ error: undefined, response: { ok: true } })
    screenAt('/bills/s-1/edit')
    await confirmDelete()
    expect(await screen.findByTestId('bills-list')).toBeInTheDocument()
    expect(del).toHaveBeenCalledWith('/api/schedules/{uid}', {
      params: { path: { uid: 's-1' }, query: { version: 7 } },
    })
  })

  it('offers to delete an ended bill that nothing was entered from', async () => {
    detail.active = false
    screenAt('/bills/s-1/edit')
    expect(await screen.findByRole('button', { name: 'Delete bill' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'End bill' })).not.toBeInTheDocument()
  })

  it('offers no delete once a transaction was entered from the bill', async () => {
    detail.hasEntries = true
    screenAt('/bills/s-1/edit')
    expect(await screen.findByRole('button', { name: 'End bill' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Delete bill' })).not.toBeInTheDocument()
  })

  it('offers no delete for a new bill', async () => {
    screenAt('/bills/new')
    expect(await screen.findByRole('button', { name: 'Save' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Delete bill' })).not.toBeInTheDocument()
  })

  it.each([
    ['STALE', 'changed elsewhere'],
    ['SCHEDULE_HAS_ENTRIES', 'it can only be ended'],
  ])('shows a delete refused with %s and stays on the bill', async (code, text) => {
    del.mockResolvedValue({ error: { code, params: {} }, response: { ok: false } })
    screenAt('/bills/s-1/edit')
    await confirmDelete()
    expect(await screen.findByRole('alert')).toHaveTextContent(text)
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(screen.queryByTestId('bills-list')).not.toBeInTheDocument()
  })
})

describe('changing one occurrence', () => {
  const bill = {
    scheduleUid: 's-1',
    occurrenceOn: '2030-02-10',
    dueOn: '2030-02-10',
    currency: 'USD',
    payeeName: 'Canary Power',
    amountCents: -10000,
  } as Bill
  const open = () => {
    const onClose = vi.fn()
    wrap(<OccurrenceModal bill={bill} units={() => 2} locale="en-US" onClose={onClose} />)
    return onClose
  }

  it('sends the new amount and date for that occurrence only', async () => {
    const onClose = open()
    const amount = await screen.findByLabelText('Amount')
    expect(amount).toHaveValue('100.00')
    await userEvent.clear(amount)
    await userEvent.type(amount, '80')
    const due = screen.getByLabelText('Due')
    await userEvent.clear(due)
    await userEvent.type(due, '2030-02-12')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(put).toHaveBeenCalledWith('/api/schedules/{uid}/exceptions/{occurrenceOn}', {
      params: { path: { uid: 's-1', occurrenceOn: '2030-02-10' }, query: { version: 7 } },
      body: { action: 'change', movedToOn: '2030-02-12', amountCents: -8000 },
    })
  })

  it('writes nothing when nothing was changed', async () => {
    const onClose = open()
    await screen.findByLabelText('Amount')
    await userEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(onClose).toHaveBeenCalled()
    expect(put).not.toHaveBeenCalled()
  })

  it('undoes a change already made', async () => {
    detail.exceptions = [{ occurrenceOn: '2030-02-10', action: 'change', amountCents: -8000 }]
    open()
    await userEvent.click(await screen.findByRole('button', { name: 'Undo change' }))
    await waitFor(() => expect(del).toHaveBeenCalledTimes(1))
  })
})

describe('a bill made from a transaction', () => {
  const txn = {
    uid: 't-1',
    version: 3,
    accountUid: 'a-1',
    postedOn: '2030-03-05',
    kind: 'standard',
    number: '101',
    payeeUid: 'p-1',
    payeeName: 'Canary Power',
    memo: 'Canary memo',
    amountCents: -12345,
    splits: [
      { uid: 's-1', amountCents: -12345, categoryUid: 'c-1', categoryPath: ['Canary Bills'] },
    ],
  }
  const BACK = '/accounts/a-1?txn=t-1'

  function Where() {
    const { pathname, search } = useLocation()
    return <p data-testid="where">{pathname + search}</p>
  }

  function open(client?: ReturnType<typeof createQueryClient>) {
    get.mockImplementation((path: string) => {
      if (path === '/api/accounts') return Promise.resolve({ data: accounts })
      if (path === '/api/transactions/{uid}') return Promise.resolve({ data: txn })
      return Promise.resolve({ data: path === '/api/schedules/dates' ? { dates: [] } : {} })
    })
    wrap(
      <Routes>
        <Route path="/bills/new" element={<BillScreen />} />
        <Route path="/accounts/:uid" element={<Where />} />
      </Routes>,
      { pathname: '/bills/new', search: '?from=t-1', state: { back: BACK } },
      client,
    )
  }

  test('is filled in from a fresh read, not one kept from before an edit', async () => {
    const client = createQueryClient()
    client.setQueryData(['transaction', 't-1'], { ...txn, amountCents: -1, memo: 'Canary old' })
    open(client)
    expect(await screen.findByLabelText('Amount')).toHaveValue('123.45')
    expect(screen.getByDisplayValue('Canary memo')).toBeInTheDocument()
  })

  test('is filled in from it, monthly from a month later, and saves nothing by itself', async () => {
    open()
    expect(await screen.findByLabelText('Amount')).toHaveValue('123.45')
    expect(screen.getByLabelText('Pay from')).toHaveValue('a-1')
    expect(screen.getByLabelText('Frequency')).toHaveValue('monthly')
    expect(screen.getByLabelText('First date')).toHaveValue('2030-04-05')
    expect(screen.getByDisplayValue('Canary Power')).toBeInTheDocument()
    expect(screen.getByDisplayValue('Canary Bills')).toBeInTheDocument()
    expect(screen.getByDisplayValue('Canary memo')).toBeInTheDocument()
    expect(post).not.toHaveBeenCalled()
  })

  test('keeps what is typed when a later read of the transaction fails', async () => {
    const user = userEvent.setup()
    const client = createQueryClient()
    open(client)
    const memo = await screen.findByDisplayValue('Canary memo')
    await user.type(memo, ' typed')
    get.mockImplementation((path: string) =>
      Promise.resolve(
        path === '/api/accounts'
          ? { data: accounts }
          : path === '/api/transactions/{uid}'
            ? { error: { code: 'NOT_FOUND' } }
            : { data: { dates: [] } },
      ),
    )
    await act(async () => {
      await client.invalidateQueries({ queryKey: ['transaction'] })
      // The client tells of it a tick later.
      await new Promise((done) => setTimeout(done, 20))
    })
    expect(client.getQueryState(['transaction', 't-1'])?.status).toBe('error')
    expect(screen.getByDisplayValue('Canary memo typed')).toBeInTheDocument()
  })

  test('cancelling goes back to the account at the transaction', async () => {
    const user = userEvent.setup()
    open()
    await user.click(await screen.findByRole('button', { name: 'Cancel' }))
    expect(screen.getByTestId('where')).toHaveTextContent(BACK)
    expect(post).not.toHaveBeenCalled()
  })

  test('saving creates the schedule and goes back too', async () => {
    const user = userEvent.setup()
    post.mockResolvedValue({ data: {}, response: { ok: true } })
    open()
    await user.click(await screen.findByRole('button', { name: 'Save' }))
    await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent(BACK))
    const [path, init] = post.mock.calls[0] as [string, { body: Record<string, unknown> }]
    expect(path).toBe('/api/schedules')
    expect(init.body).toMatchObject({ amountCents: -12345, startOn: '2030-04-05', number: null })
  })
})
