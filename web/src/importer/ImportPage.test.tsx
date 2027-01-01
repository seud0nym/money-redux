import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { onBookLocked } from '../api/session'
import { BOOK_STATE_KEY, setRekeyDone } from '../book/useBook'
import { createI18n } from '../i18n'
import { ImportPage } from './ImportPage'
import { useImportEvents } from './useImport'

const formatLocale = vi.hoisted(() => ({ value: undefined as string | undefined }))
vi.mock('../settings/FormatSettings', () => ({ useFormatLocale: () => formatLocale.value }))

function WithEvents() {
  useImportEvents()
  return <ImportPage />
}

// Synthetic data only.
const marker = { accountName: '_MoneyRedux', accountNumber: '0123456789' }
const idle = { state: 'IDLE', step: null, reason: null, mnyId: null, result: null }

const get = vi.fn()
const post = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    POST: (...args: unknown[]) => post(...args),
  },
}))

function renderPage(withEvents = false, client = createQueryClient()) {
  client.setDefaultOptions({ queries: { retry: false } })
  // As the book gate leaves it before it shows any page.
  if (!client.getQueryData(BOOK_STATE_KEY)) {
    client.setQueryData(BOOK_STATE_KEY, {
      state: 'UNLOCKED',
      encrypted: false,
      secretsAllowed: true,
    })
  }
  return render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>{withEvents ? <WithEvents /> : <ImportPage />}</MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

function info(status: unknown) {
  get.mockResolvedValue({ data: { marker, status } })
}

describe('ImportPage', () => {
  afterEach(() => {
    get.mockReset()
    vi.unstubAllGlobals()
    formatLocale.value = undefined
  })

  it('shows the marker account and its number', async () => {
    info(idle)
    renderPage()
    expect(await screen.findByText('_MoneyRedux')).toBeInTheDocument()
    expect(screen.getByTestId('marker-number')).toHaveTextContent('0123456789')
    expect(screen.getByRole('button', { name: 'Import' })).toBeDisabled()
  })

  it('asks the browser not to offer to save the password', async () => {
    info(idle)
    renderPage()
    await screen.findByText('Money file')
    expect(screen.getByLabelText(/Password/)).toHaveAttribute('autocomplete', 'new-password')
  })

  it('uploads the file with the request header and the password', async () => {
    info(idle)
    const fetchMock = vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ ...idle, state: 'RUNNING', step: 'EXTRACTING' }),
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPage()
    const user = userEvent.setup()
    await screen.findByText('Money file')
    await user.upload(
      document.querySelector('input[type="file"]') as HTMLInputElement,
      new File(['x'], 'canary.mny', { type: 'application/octet-stream' }),
    )
    await user.type(screen.getByLabelText(/Password/), 'canary-password')
    await user.click(screen.getByRole('button', { name: 'Import' }))

    expect(fetchMock).toHaveBeenCalledTimes(1)
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit]
    expect(url).toBe('/api/import')
    expect((init.headers as Record<string, string>)['X-MoneyRedux-Request']).toBeTruthy()
    expect((init.headers as Record<string, string>)['X-MoneyRedux-Build']).toBe('dev')
    const form = init.body as FormData
    expect(form.get('password')).toBe('canary-password')
    expect(form.get('file')).toBeInstanceOf(File)
    expect(await screen.findByText('Reading the Money file…')).toBeInTheDocument()
  })

  it('sends the file last-modified time, and no confirmOlder when not ticked', async () => {
    info(idle)
    const fetchMock = vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ ...idle, state: 'RUNNING', step: 'EXTRACTING' }),
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPage()
    const user = userEvent.setup()
    await screen.findByText('Money file')
    const input = document.querySelector('input[type="file"]') as HTMLInputElement
    await user.upload(
      input,
      new File(['x'], 'canary.mny', {
        type: 'application/octet-stream',
        lastModified: 1700000000000,
      }),
    )
    await user.click(screen.getByRole('button', { name: 'Import' }))
    const first = (fetchMock.mock.calls[0] as [string, RequestInit])[1].body as FormData
    expect(first.get('lastModified')).toBe('1700000000000')
    expect(first.has('confirmOlder')).toBe(false)
  })

  it('sends confirmOlder when ticked', async () => {
    info(idle)
    const fetchMock = vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ ...idle, state: 'RUNNING', step: 'EXTRACTING' }),
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPage()
    const user = userEvent.setup()
    await screen.findByText('Money file')
    const input = document.querySelector('input[type="file"]') as HTMLInputElement
    await user.upload(
      input,
      new File(['x'], 'canary.mny', {
        type: 'application/octet-stream',
        lastModified: 1700000000000,
      }),
    )
    await user.click(screen.getByLabelText(/older snapshot/i))
    await user.click(screen.getByRole('button', { name: 'Import' }))
    const second = (fetchMock.mock.calls[0] as [string, RequestInit])[1].body as FormData
    expect(second.get('lastModified')).toBe('1700000000000')
    expect(second.get('confirmOlder')).toBe('true')
  })

  it('clears the older-snapshot confirmation when another file is chosen', async () => {
    info(idle)
    renderPage()
    const user = userEvent.setup()
    await screen.findByText('Money file')
    const input = document.querySelector('input[type="file"]') as HTMLInputElement
    await user.upload(input, new File(['x'], 'canary-one.mny'))
    const box = screen.getByLabelText(/older snapshot/i)
    await user.click(box)
    expect(box).toBeChecked()
    await user.upload(input, new File(['y'], 'canary-two.mny'))
    expect(screen.getByLabelText(/older snapshot/i)).not.toBeChecked()
  })

  it('says before a re-import that tidied payees and categories go back to Money’s', async () => {
    info(idle)
    renderPage()
    expect(await screen.findByText(/merges, renames, moves and added aliases/)).toBeInTheDocument()
    expect(
      screen.getByText(/Balancing done here in Money’s accounts is undone too/),
    ).toBeInTheDocument()
  })

  it('shows the blocked notice instead of the form when this window may not send secrets', async () => {
    info({ ...idle, state: 'FAILED', reason: 'DIFFERENT_FILE' })
    const client = createQueryClient()
    client.setQueryData(BOOK_STATE_KEY, {
      state: 'UNLOCKED',
      encrypted: false,
      secretsAllowed: false,
    })
    renderPage(false, client)
    expect(await screen.findByTestId('secrets-blocked')).toHaveTextContent(/a Money file/)
    expect(document.querySelector('input')).toBeNull()
    expect(screen.queryByRole('button', { name: 'Import' })).not.toBeInTheDocument()
    // What the last import did is still told.
    expect(screen.getByText('Your book was not changed.')).toBeInTheDocument()
  })

  it('formats re-import text with the stored locale while the UI language is English', async () => {
    formatLocale.value = 'de-DE'
    info({
      ...idle,
      state: 'DONE',
      result: {
        importRunId: 2,
        reimport: true,
        identityAdopted: false,
        checksPassed: true,
        counts: { ACCOUNT: 1234, PAYEE: 0 },
        replacedAppEdits: 1234,
        synced: {
          txn: { INSERTED: 1234, UPDATED: 0 },
          statement: { APP_REMOVED: 1234, MADE_UNFINISHED: 1 },
        },
      },
    })
    renderPage()
    expect(await screen.findByText('All checks passed.')).toBeInTheDocument()
    expect(screen.getByText('Accounts')).toBeInTheDocument()
    expect(screen.queryByText('Payees')).not.toBeInTheDocument()
    expect(
      screen.getByText('1.234 changes made here were replaced by Money’s version.'),
    ).toBeInTheDocument()
    expect(screen.getByRole('cell', { name: '1.234' })).toBeInTheDocument()
    expect(
      screen.getByRole('row', { name: 'Statements 1.234 made here removed, 1 unfinished again' }),
    ).toBeInTheDocument()
    expect(screen.getByRole('row', { name: 'Transactions 1.234 added' })).toBeInTheDocument()
  })

  describe('when a re-import would remove entries made here', () => {
    const refused = {
      ...idle,
      state: 'FAILED',
      reason: 'APP_ENTRIES_NOT_CONFIRMED',
      removal: { total: 3, rows: { txn: 2, payee: 1 }, appAccounts: ['Canary Jar'] },
    }

    async function chooseFile(user: ReturnType<typeof userEvent.setup>) {
      await screen.findByText('Money file')
      const input = document.querySelector('input[type="file"]') as HTMLInputElement
      await user.upload(input, new File(['x'], 'canary.mny'))
      return input
    }

    function stubUpload() {
      const fetchMock = vi.fn().mockResolvedValue({ ok: false, json: async () => ({}) })
      vi.stubGlobal('fetch', fetchMock)
      return (call: number) =>
        (fetchMock.mock.calls[call] as [string, RequestInit])[1].body as FormData
    }

    it('says what would go, and which accounts are only here', async () => {
      info(refused)
      renderPage()
      const table = await screen.findByRole('table', {
        name: 'Entries made here would be removed',
      })
      expect(within(table).getByRole('row', { name: 'Transactions 2' })).toBeInTheDocument()
      expect(within(table).getByRole('row', { name: 'Payees 1' })).toBeInTheDocument()
      expect(screen.getByText('Canary Jar')).toBeInTheDocument()
      expect(screen.getByText('Your book was not changed.')).toBeInTheDocument()
      expect(screen.queryByText('The import did not finish')).not.toBeInTheDocument()
    })

    it('says how many statements of accounts made here would be unfinished again', async () => {
      info({
        ...refused,
        removal: {
          ...refused.removal,
          rows: { txn: 1, statement: 2 },
          unfinishedStatements: 1,
        },
      })
      renderPage()
      const table = await screen.findByRole('table', {
        name: 'Entries made here would be removed',
      })
      expect(within(table).getByRole('row', { name: 'Statements 2' })).toBeInTheDocument()
      expect(screen.getByText(/^1 finished statement of an account made here/)).toBeInTheDocument()
    })

    it('says so without the box in a window that may not send secrets', async () => {
      info(refused)
      const client = createQueryClient()
      client.setQueryData(BOOK_STATE_KEY, {
        state: 'UNLOCKED',
        encrypted: false,
        secretsAllowed: false,
      })
      renderPage(false, client)
      expect(await screen.findByTestId('secrets-blocked')).toBeInTheDocument()
      expect(
        screen.getByRole('table', { name: 'Entries made here would be removed' }),
      ).toBeInTheDocument()
      expect(screen.getByText('Your book was not changed.')).toBeInTheDocument()
      expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
    })

    it('sends the number confirmed only when the box is ticked', async () => {
      info(refused)
      const form = stubUpload()
      renderPage()
      const user = userEvent.setup()
      await chooseFile(user)
      await user.click(screen.getByRole('button', { name: 'Import' }))
      expect(form(0).has('confirmRemovals')).toBe(false)
      await user.click(screen.getByLabelText('Remove these 3 entries made here'))
      await user.click(screen.getByRole('button', { name: 'Import' }))
      expect(form(1).get('confirmRemovals')).toBe('3')
      // For that import only.
      expect(screen.getByLabelText('Remove these 3 entries made here')).not.toBeChecked()
    })

    it('clears the box when another file is chosen or the number changes', async () => {
      info(refused)
      const client = createQueryClient()
      renderPage(false, client)
      const user = userEvent.setup()
      const input = await chooseFile(user)
      await user.click(screen.getByLabelText(/Remove these 3 entries/))
      await user.upload(input, new File(['y'], 'canary-two.mny'))
      expect(screen.getByLabelText(/Remove these 3 entries/)).not.toBeChecked()
      await user.click(screen.getByLabelText(/Remove these 3 entries/))
      act(() => {
        client.setQueryData(['import'], {
          marker,
          status: { ...refused, removal: { ...refused.removal, total: 4 } },
        })
      })
      expect(await screen.findByLabelText(/Remove these 4 entries/)).not.toBeChecked()
      // The first number again, but another refusal: it may be for other entries.
      act(() => {
        client.setQueryData(['import'], { marker, status: refused })
      })
      expect(await screen.findByLabelText(/Remove these 3 entries/)).not.toBeChecked()
    })
  })

  it('names a failure by its reason and says the book is unchanged', async () => {
    info({ ...idle, state: 'FAILED', reason: 'DIFFERENT_FILE' })
    renderPage()
    expect(
      await screen.findByText(/not the Money file this book was imported from/),
    ).toBeInTheDocument()
    expect(screen.getByText('Your book was not changed.')).toBeInTheDocument()
  })

  it('says when the import ran out of memory', async () => {
    info({ ...idle, state: 'FAILED', reason: 'OUT_OF_MEMORY' })
    renderPage()
    expect(await screen.findByText(/The app ran out of memory/)).toBeInTheDocument()
  })

  it('marks the cached currencies stale when a poll sees the run finish', async () => {
    const client = createQueryClient()
    // As a screen opened before the first import leaves it: an empty list, cached for good.
    client.setQueryData(['currencies'], { currencies: [] })
    const running = { ...idle, state: 'RUNNING', step: 'IMPORTING' }
    const done = {
      ...idle,
      state: 'DONE',
      result: { importRunId: 1, reimport: false, checksPassed: true, counts: {}, synced: {} },
    }
    get.mockResolvedValueOnce({ data: { marker, status: running } })
    get.mockResolvedValue({ data: { marker, status: done } })
    renderPage(false, client)
    await screen.findByRole('status')
    expect(client.getQueryState(['currencies'])?.isInvalidated).toBe(false)

    // The poll (no socket message) finds the run done.
    await act(() => client.refetchQueries({ queryKey: ['import'] }))
    await waitFor(() => expect(client.getQueryState(['currencies'])?.isInvalidated).toBe(true))
  })

  describe('the offer to encrypt after an import with a Money password', () => {
    const title = "Encrypt this book with the Money file's password"
    const done = (moneyPassword: boolean, importRunId = 1) => ({
      ...idle,
      state: 'DONE',
      result: {
        importRunId,
        reimport: false,
        checksPassed: true,
        counts: {},
        synced: {},
        moneyPassword,
      },
    })
    const client = (state: object) => {
      const c = createQueryClient()
      c.setQueryData(BOOK_STATE_KEY, { state: 'UNLOCKED', secretsAllowed: true, ...state })
      return c
    }

    afterEach(() => {
      post.mockReset()
      setRekeyDone(null)
    })

    it.each([
      ['an import without a password', false, { encrypted: false }],
      ['an encrypted book', true, { encrypted: true }],
      ['a window that may not send a password', true, { encrypted: false, secretsAllowed: false }],
    ])('is not made for %s', async (_, moneyPassword, state) => {
      info(done(moneyPassword))
      renderPage(false, client(state))
      expect(await screen.findByText('Import finished')).toBeInTheDocument()
      expect(screen.queryByText(title)).not.toBeInTheDocument()
    })

    it('can be declined, and stays declined for that run', async () => {
      info(done(true, 7))
      const c = client({ encrypted: false })
      const page = renderPage(false, c)
      const user = userEvent.setup()
      await user.click(await screen.findByRole('button', { name: 'Not now' }))
      expect(screen.queryByText(title)).not.toBeInTheDocument()
      page.unmount()
      // As after the server was out of reach: the same run, read afresh.
      renderPage(false, client({ encrypted: false }))
      expect(await screen.findByText('Import finished')).toBeInTheDocument()
      expect(screen.queryByText(title)).not.toBeInTheDocument()
      expect(post).not.toHaveBeenCalled()
    })

    it('is made again for a run of the same number after a restore', async () => {
      info(done(true, 8))
      const page = renderPage(false, client({ encrypted: false }))
      await userEvent.setup().click(await screen.findByRole('button', { name: 'Not now' }))
      page.unmount()
      renderPage(false, client({ encrypted: false, replacements: 1 }))
      expect(await screen.findByText(title)).toBeInTheDocument()
    })

    it('asks for the password again, and shows the recovery key before it encrypts', async () => {
      info(done(true))
      post.mockResolvedValueOnce({ data: { recoveryKey: 'CANARY-AAAA-BBBB-CCCC' } })
      renderPage(false, client({ encrypted: false }))
      const user = userEvent.setup()
      await user.click(await screen.findByRole('button', { name: 'Encrypt this book' }))
      expect(screen.getByText(/It was not kept/)).toBeInTheDocument()
      expect(screen.getByText('What stays on the disk')).toBeInTheDocument()
      await user.type(screen.getByLabelText('Money file password'), 'canary-money-password')
      await user.type(screen.getByLabelText('Type the password again'), 'canary-money-password')
      await user.click(screen.getByRole('button', { name: 'Continue' }))

      expect(await screen.findByText('CANARY-AAAA-BBBB-CCCC')).toBeInTheDocument()
      expect(post).toHaveBeenCalledTimes(1)
      expect(post).toHaveBeenCalledWith('/api/book/encrypt/key', {
        body: { password: 'canary-money-password' },
      })
      expect(screen.getByText('What stays on the disk')).toBeInTheDocument()
    })

    it('tells what stays on the disk once the book is encrypted', async () => {
      info(idle)
      setRekeyDone('encrypted')
      renderPage(false, client({ encrypted: true }))
      expect(await screen.findByRole('status')).toHaveTextContent(/backups/i)
    })
  })

  describe('a new book', () => {
    const running = { ...idle, state: 'RUNNING', step: 'EXTRACTING' }

    function newBookInfo(defaultBaseCurrency: string | null) {
      get.mockResolvedValue({
        data: {
          marker,
          status: idle,
          newBook: true,
          baseCurrencies: ['AUD', 'EUR', 'USD'],
          defaultBaseCurrency,
        },
      })
    }

    function stubUpload() {
      const fetchMock = vi.fn().mockResolvedValue({ ok: true, json: async () => running })
      vi.stubGlobal('fetch', fetchMock)
      return fetchMock
    }

    async function chooseFile(user: ReturnType<typeof userEvent.setup>) {
      await user.upload(
        document.querySelector('input[type="file"]') as HTMLInputElement,
        new File(['x'], 'canary.mny', { type: 'application/octet-stream' }),
      )
    }

    it('shows the base currency preselected from the default, and the generic book name', async () => {
      newBookInfo('AUD')
      renderPage()
      const currency = await screen.findByRole('combobox', { name: 'Base currency' })
      expect(currency).toHaveValue('AUD')
      expect(screen.getByLabelText('Book name')).toHaveValue('My finances')
      expect(screen.queryByText(/merges, renames, moves/)).not.toBeInTheDocument()
    })

    it('sends baseCurrency and bookName with the file', async () => {
      newBookInfo('AUD')
      const fetchMock = stubUpload()
      renderPage()
      const user = userEvent.setup()
      await screen.findByLabelText('Book name')
      await chooseFile(user)
      await user.click(screen.getByRole('button', { name: 'Import' }))

      expect(fetchMock).toHaveBeenCalledTimes(1)
      const form = (fetchMock.mock.calls[0] as [string, RequestInit])[1].body as FormData
      expect(form.get('baseCurrency')).toBe('AUD')
      expect(form.get('bookName')).toBe('My finances')
      expect(form.get('file')).toBeInstanceOf(File)
    })

    it('sends an edited book name', async () => {
      newBookInfo('AUD')
      const fetchMock = stubUpload()
      renderPage()
      const user = userEvent.setup()
      const name = await screen.findByLabelText('Book name')
      await user.clear(name)
      await user.type(name, 'CANARY_BOOK_NAME')
      await chooseFile(user)
      await user.click(screen.getByRole('button', { name: 'Import' }))
      const form = (fetchMock.mock.calls[0] as [string, RequestInit])[1].body as FormData
      expect(form.get('bookName')).toBe('CANARY_BOOK_NAME')
    })

    it('leaves the currency empty and the start button disabled until one is chosen', async () => {
      newBookInfo(null)
      const fetchMock = stubUpload()
      renderPage()
      const user = userEvent.setup()
      const currency = await screen.findByRole('combobox', { name: 'Base currency' })
      expect(currency).toHaveValue('')
      await chooseFile(user)
      expect(screen.getByRole('button', { name: 'Import' })).toBeDisabled()

      await user.click(currency)
      await user.click(await screen.findByRole('option', { name: 'EUR' }))
      expect(screen.getByRole('button', { name: 'Import' })).toBeEnabled()
      await user.click(screen.getByRole('button', { name: 'Import' }))
      const form = (fetchMock.mock.calls[0] as [string, RequestInit])[1].body as FormData
      expect(form.get('baseCurrency')).toBe('EUR')
    })

    it('shows neither field and sends neither part when the book already exists', async () => {
      get.mockResolvedValue({
        data: {
          marker,
          status: idle,
          newBook: false,
          baseCurrencies: [],
          defaultBaseCurrency: null,
        },
      })
      const fetchMock = stubUpload()
      renderPage()
      const user = userEvent.setup()
      await screen.findByText('Money file')
      expect(screen.queryByLabelText('Base currency')).not.toBeInTheDocument()
      expect(screen.queryByLabelText('Book name')).not.toBeInTheDocument()
      await chooseFile(user)
      await user.click(screen.getByRole('button', { name: 'Import' }))
      const form = (fetchMock.mock.calls[0] as [string, RequestInit])[1].body as FormData
      expect(form.has('baseCurrency')).toBe(false)
      expect(form.has('bookName')).toBe(false)
    })
  })

  describe('when the upload response and the WebSocket race', () => {
    class FakeSocket {
      static last: FakeSocket
      onopen: (() => void) | null = null
      onmessage: ((e: { data: string }) => void) | null = null
      onclose: (() => void) | null = null
      constructor() {
        FakeSocket.last = this
      }
      close() {}
    }

    async function startUpload() {
      vi.stubGlobal('WebSocket', FakeSocket)
      let resolveFetch!: (v: unknown) => void
      const fetchMock = vi.fn().mockReturnValue(new Promise((r) => (resolveFetch = r)))
      vi.stubGlobal('fetch', fetchMock)
      renderPage(true)
      const user = userEvent.setup()
      await screen.findByText('Money file')
      await user.upload(
        document.querySelector('input[type="file"]') as HTMLInputElement,
        new File(['x'], 'canary.mny', { type: 'application/octet-stream' }),
      )
      await user.click(screen.getByRole('button', { name: 'Import' }))
      const send = (status: unknown) =>
        act(() => FakeSocket.last.onmessage?.({ data: JSON.stringify({ type: 'import', status }) }))
      const respond = (status: unknown) =>
        act(async () => resolveFetch({ ok: true, json: async () => status }))
      return { send, respond }
    }

    const running = { ...idle, state: 'RUNNING', step: 'EXTRACTING' }

    it('keeps a FAILED that arrives before the upload resolves, with the form enabled', async () => {
      info(idle)
      const { send, respond } = await startUpload()
      await send({ ...idle, state: 'FAILED', reason: 'DIFFERENT_FILE' })
      await respond(running)
      await waitFor(() => expect(screen.getByLabelText(/Password/)).toBeEnabled())
      expect(screen.getByText(/not the Money file this book was imported from/)).toBeInTheDocument()
      expect(screen.queryByText('Reading the Money file…')).not.toBeInTheDocument()
    })

    it('drops a 202 answered after a book state, which may be from a service now gone', async () => {
      info(idle)
      const { respond } = await startUpload()
      const book = (state: string) =>
        act(() =>
          FakeSocket.last.onmessage?.({
            data: JSON.stringify({ type: 'book', state, encrypted: true }),
          }),
        )
      // A book state arrives first (the book opened again, its lock missed): the import service the
      // upload went to may be gone, so its answer is not taken over the status the window has.
      await book('UNLOCKED')
      await respond(running)
      await waitFor(() => expect(screen.getByLabelText(/Password/)).toBeEnabled())
      expect(screen.queryByText('Reading the Money file…')).not.toBeInTheDocument()
    })

    it('asks for the status when a first connection snapshot made it drop the 202', async () => {
      info(idle)
      const { respond } = await startUpload()
      // The socket's first connection: only the book's state, unchanged; every import message
      // of this run went before it. The server now reports the run.
      info(running)
      act(() =>
        FakeSocket.last.onmessage?.({
          data: JSON.stringify({ type: 'book', state: 'UNLOCKED', encrypted: true }),
        }),
      )
      await respond(running)
      await waitFor(() => expect(get).toHaveBeenCalledTimes(2))
      expect(await screen.findByText('Reading the Money file…')).toBeInTheDocument()
      expect(screen.getByLabelText(/Password/)).toBeDisabled()
    })

    it('tells the book gate when the upload finds the book locked', async () => {
      info(idle)
      const locked = vi.fn()
      const stop = onBookLocked(locked)
      try {
        vi.stubGlobal('WebSocket', FakeSocket)
        vi.stubGlobal(
          'fetch',
          vi.fn().mockResolvedValue({
            ok: false,
            status: 423,
            json: async () => ({ code: 'BOOK_LOCKED', params: {} }),
          }),
        )
        renderPage(true)
        const user = userEvent.setup()
        await screen.findByText('Money file')
        await user.upload(
          document.querySelector('input[type="file"]') as HTMLInputElement,
          new File(['x'], 'canary.mny', { type: 'application/octet-stream' }),
        )
        await user.click(screen.getByRole('button', { name: 'Import' }))
        await waitFor(() => expect(locked).toHaveBeenCalledTimes(1))
      } finally {
        stop()
      }
    })

    it('still works in the normal order: 202, then progress, then DONE', async () => {
      info({ ...idle, state: 'FAILED', reason: 'DIFFERENT_FILE' })
      const { send, respond } = await startUpload()
      await respond(running)
      expect(await screen.findByText('Reading the Money file…')).toBeInTheDocument()
      await send({ ...idle, state: 'DONE', result: null })
      await waitFor(() =>
        expect(screen.queryByText('Reading the Money file…')).not.toBeInTheDocument(),
      )
    })
  })
})
