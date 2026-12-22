import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { App } from '../app/App'
import { createI18n } from '../i18n'
import { Secret } from './useBook'

// Synthetic values only.
const PASSWORD = 'CANARY_PASSWORD_MONEY_8d4e'
const CLAIM_TOKEN = 'CANARY_CLAIM_TOKEN_2b7a'
const KEY = 'ABCD-EFGH-JKMN-PQRS-TVWX-YZ01-2345-6789-ABCD-EFGH-JKMN-PQRS-TVWX-Z9Y8'
const HEX = 'cd'.repeat(32)
const idle = { state: 'IDLE', step: null, reason: null, mnyId: null, result: null }
const running = { ...idle, state: 'RUNNING', step: 'EXTRACTING' }
const done = {
  ...idle,
  state: 'DONE',
  result: { reimport: false, checksPassed: true, counts: { ACCOUNT: 3 }, replacedAppEdits: 0 },
}

/** What the server would answer; a test changes it as the server's state changes. */
const server = vi.hoisted(() => ({
  book: {} as Record<string, unknown>,
  status: {} as Record<string, unknown>,
}))
const post = vi.hoisted(() => vi.fn())
vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => {
      let data: unknown = { status: 'ok' }
      if (path === '/api/book/state') data = { secretsAllowed: true, ...server.book }
      else if (path === '/api/import') {
        const noBook = server.book.state === 'NO_BOOK'
        data = {
          marker: { accountName: '_MoneyRedux', accountNumber: '0123456789' },
          status: server.status,
          newBook: noBook,
          chooseProtection: noBook,
          baseCurrencies: noBook ? ['AUD'] : [],
          defaultBaseCurrency: noBook ? 'AUD' : null,
        }
      } else if (path === '/api/currencies')
        data = (await import('../test/currencies')).TEST_CURRENCIES
      else if (path === '/api/accounts') data = { groups: [], accounts: [] }
      return { data, error: undefined }
    }),
    POST: (...args: unknown[]) => post(...args),
  },
}))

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

/** The server's news, over the socket; what it answers from now on follows. */
function bookIs(book: Record<string, unknown>) {
  server.book = book
  act(() => FakeSocket.last.onmessage?.({ data: JSON.stringify({ type: 'book', ...book }) }))
}
function importIs(status: Record<string, unknown>) {
  server.status = status
  act(() => FakeSocket.last.onmessage?.({ data: JSON.stringify({ type: 'import', status }) }))
}

function renderApp(path = '/') {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  render(
    <I18nextProvider i18n={createI18n('en')}>
      <QueryClientProvider client={client}>
        <MemoryRouter initialEntries={[path]}>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    </I18nextProvider>,
  )
  return client
}

const NO_BOOK = { state: 'NO_BOOK', encrypted: false, recoveryKeyPending: false, replacements: 0 }
const PENDING = { state: 'UNLOCKED', encrypted: true, recoveryKeyPending: true, replacements: 0 }
const CONFIRMED = { ...PENDING, recoveryKeyPending: false, replacements: 0 }

/** The confirm request's answer, after which the server no longer reports the key as pending. */
const confirmed = async () => {
  server.book = CONFIRMED
  return { data: CONFIRMED }
}

const refused = (code: string) => ({ data: undefined, error: { code, params: {} } })

/** Starts an import from the setup screen, protected with the Money file's password. */
async function startImport(answer: unknown = { ...running, claimToken: CLAIM_TOKEN }) {
  vi.stubGlobal(
    'fetch',
    vi.fn(async () => {
      server.status = running
      return { ok: true, status: 202, json: async () => answer }
    }),
  )
  await userEvent.click(await screen.findByRole('button', { name: 'Import from Microsoft Money' }))
  await screen.findByText('Money file')
  await userEvent.upload(
    document.querySelector('input[type="file"]') as HTMLInputElement,
    new File(['x'], 'canary.mny'),
  )
  await userEvent.type(screen.getByLabelText(/if the file has one/), PASSWORD)
  await userEvent.click(screen.getByRole('button', { name: 'Import' }))
  expect(await screen.findByText('Reading the Money file…')).toBeInTheDocument()
}

beforeEach(() => {
  vi.stubGlobal('WebSocket', FakeSocket)
  server.book = NO_BOOK
  server.status = idle
  post.mockReset()
  sessionStorage.clear()
})
afterEach(() => vi.unstubAllGlobals())

describe('a book made by an import (D18.10)', () => {
  it('shows the recovery key, which must be confirmed, before the book', async () => {
    const client = renderApp()
    await startImport()
    // The socket still says there is no book, as on a reconnect: the running import stays shown.
    bookIs(NO_BOOK)
    expect(screen.getByText('Reading the Money file…')).toBeInTheDocument()

    post.mockResolvedValueOnce({ data: { recoveryKey: KEY } })
    bookIs(PENDING)
    importIs(done)
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
    expect(post).toHaveBeenCalledWith('/api/book/recovery-key/claim', {
      body: { claimToken: CLAIM_TOKEN },
    })
    expect(screen.queryByRole('link', { name: 'About' })).not.toBeInTheDocument()
    const cached = JSON.stringify(
      [
        client
          .getQueryCache()
          .getAll()
          .map((q) => q.state.data),
        client
          .getMutationCache()
          .getAll()
          .map((m) => m.state),
      ],
      (_key, value: unknown) => (value instanceof Secret ? `Secret(${value.take()})` : value),
    )
    for (const secret of [KEY, CLAIM_TOKEN, PASSWORD]) expect(cached).not.toContain(secret)

    const group = screen.getByLabelText(/last group of four/)
    expect(screen.getByRole('button', { name: 'Open my book' })).toBeDisabled()
    post.mockResolvedValueOnce(refused('RECOVERY_NOT_CONFIRMED'))
    await userEvent.type(group, 'XXXX')
    await userEvent.click(screen.getByRole('button', { name: 'Open my book' }))
    expect(await screen.findByText(/not the recovery key's last group/)).toBeInTheDocument()

    post.mockImplementationOnce(confirmed)
    await userEvent.clear(group)
    await userEvent.type(group, 'z9y8')
    await userEvent.click(screen.getByRole('button', { name: 'Open my book' }))
    expect(post).toHaveBeenLastCalledWith('/api/book/recovery-key/confirm', {
      body: { lastGroup: 'z9y8' },
    })
    // The app opens at the import's result.
    expect(await screen.findByText('All checks passed.')).toBeInTheDocument()
    expect(screen.queryByTestId('recovery-key')).not.toBeInTheDocument()
    expect(screen.queryByText(/You have not saved your recovery key/)).not.toBeInTheDocument()
  })

  it('keeps the app closed when the book is made before the upload is answered', async () => {
    let answer: (response: unknown) => void = () => {}
    vi.stubGlobal(
      'fetch',
      vi.fn(() => new Promise((resolve) => (answer = resolve))),
    )
    renderApp()
    await userEvent.click(
      await screen.findByRole('button', { name: 'Import from Microsoft Money' }),
    )
    await screen.findByText('Money file')
    await userEvent.upload(
      document.querySelector('input[type="file"]') as HTMLInputElement,
      new File(['x'], 'canary.mny'),
    )
    await userEvent.type(screen.getByLabelText(/if the file has one/), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Import' }))
    bookIs(PENDING)
    importIs(done)
    expect(await screen.findByLabelText('Getting the recovery key')).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'About' })).not.toBeInTheDocument()
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY } })
    answer({ ok: true, status: 202, json: async () => ({ ...running, claimToken: CLAIM_TOKEN }) })
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
  })

  it('offers to try again when the key cannot be fetched', async () => {
    renderApp()
    await startImport()
    post.mockResolvedValueOnce(refused('INTERNAL'))
    bookIs(PENDING)
    const retry = await screen.findByRole('button', { name: 'Try again' })
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY } })
    await userEvent.click(retry)
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
  })

  it('opens the app, with the notice, when the claim is no longer good', async () => {
    renderApp()
    await startImport()
    post.mockResolvedValueOnce(refused('RECOVERY_CLAIM_INVALID'))
    bookIs(PENDING)
    expect(await screen.findByText(/You have not saved your recovery key/)).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'About' })).toBeInTheDocument()
  })

  it('leaves the key it showed once the book was locked and unlocked in another window', async () => {
    renderApp()
    await startImport()
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY } })
    bookIs({ ...PENDING, stateNumber: 5 })
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
    // This window heard of neither. The lock voided the claim, so the key cannot be confirmed here.
    post.mockResolvedValueOnce(refused('RECOVERY_CLAIM_INVALID'))
    bookIs({ ...PENDING, stateNumber: 7 })
    expect(await screen.findByText(/You have not saved your recovery key/)).toBeInTheDocument()
    expect(screen.queryByTestId('recovery-key')).toBeNull()
  })

  it('opens the app at once for a book with no password', async () => {
    renderApp()
    await startImport({ ...running, claimToken: null })
    bookIs({ state: 'UNLOCKED', encrypted: false, recoveryKeyPending: false, replacements: 0 })
    importIs(done)
    // The app first: the setup screen may show the same result for a moment before it gives way.
    expect(await screen.findByRole('link', { name: 'About' })).toBeInTheDocument()
    expect(await screen.findByText('All checks passed.')).toBeInTheDocument()
    expect(post).not.toHaveBeenCalled()
  })

  it('returns to the form when the import fails, with the choice to set up an empty book', async () => {
    renderApp()
    await startImport()
    importIs({ ...idle, state: 'FAILED', reason: 'EXTRACT_FAILED' })
    expect(await screen.findByText(/No book was made/)).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Set up an empty book instead' }))
    expect(screen.getByRole('heading', { name: 'Set up your book' })).toBeInTheDocument()
  })

  it('shows a running import to a window that did not start it, and then the notice', async () => {
    server.status = running
    renderApp()
    expect(await screen.findByText('Reading the Money file…')).toBeInTheDocument()
    bookIs(PENDING)
    expect(await screen.findByText(/You have not saved your recovery key/)).toBeInTheDocument()
    expect(post).not.toHaveBeenCalled()
  })
})

describe('a recovery key not yet confirmed', () => {
  it('is confirmed in Settings once it is shown again, and the notice goes', async () => {
    server.book = PENDING
    renderApp()
    await userEvent.click(await screen.findByRole('button', { name: 'Save it now' }))
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY, hex: HEX } })
    expect(screen.queryByLabelText(/last group of four/)).not.toBeInTheDocument()
    const show = await screen.findByRole('button', { name: 'Show recovery key' })
    await userEvent.type(
      show.closest('form')?.querySelector('input[type="password"]') as HTMLInputElement,
      PASSWORD,
    )
    await userEvent.click(show)
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
    post.mockImplementationOnce(confirmed)
    await userEvent.type(screen.getByLabelText(/last group of four/), 'Z9Y8')
    await userEvent.click(screen.getByRole('button', { name: 'I have saved it' }))
    await waitFor(() =>
      expect(screen.queryByText(/You have not saved your recovery key/)).not.toBeInTheDocument(),
    )
    expect(screen.queryByLabelText(/last group of four/)).not.toBeInTheDocument()
  })

  it('gives no notice once it is confirmed', async () => {
    server.book = CONFIRMED
    renderApp()
    expect(await screen.findByRole('link', { name: 'About' })).toBeInTheDocument()
    expect(screen.queryByText(/You have not saved your recovery key/)).not.toBeInTheDocument()
  })
})
