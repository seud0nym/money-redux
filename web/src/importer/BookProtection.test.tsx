import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { BOOK_STATE_KEY, Secret } from '../book/useBook'
import { createI18n } from '../i18n'
import { ImportPage } from './ImportPage'

// Synthetic values only.
const MONEY_PASSWORD = 'CANARY_PASSWORD_MONEY_3a1f'
const BOOK_PASSWORD = 'CANARY_PASSWORD_BOOK_7c2d'
const CLAIM_TOKEN = 'CANARY_CLAIM_TOKEN_5e9b'
const marker = { accountName: '_MoneyRedux', accountNumber: '0123456789' }
const idle = { state: 'IDLE', step: null, reason: null, mnyId: null, result: null }
const running = { ...idle, state: 'RUNNING', step: 'EXTRACTING' }

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))

/** The import screen; with no book unless `book` says there is one. */
async function renderPage({
  status = idle,
  book = { state: 'NO_BOOK', encrypted: false },
  onStarted = vi.fn(),
}: {
  status?: unknown
  book?: { state: string; encrypted: boolean }
  onStarted?: (token: string | null) => void
} = {}) {
  const noBook = book.state === 'NO_BOOK'
  get.mockResolvedValue({
    data: {
      marker,
      status,
      newBook: noBook,
      chooseProtection: noBook,
      baseCurrencies: ['AUD', 'USD'],
      defaultBaseCurrency: 'AUD',
    },
  })
  const client = createQueryClient()
  client.setQueryData(BOOK_STATE_KEY, { ...book, secretsAllowed: true })
  render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <ImportPage onStarted={onStarted} />
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  await screen.findByText('Money file')
  return client
}

function stubUpload(answer: unknown = { ...running, claimToken: CLAIM_TOKEN }) {
  const fetchMock = vi.fn().mockResolvedValue({ ok: true, json: async () => answer })
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

/** The parts of the one upload sent, without the file. */
function sentParts(fetchMock: ReturnType<typeof stubUpload>) {
  expect(fetchMock).toHaveBeenCalledTimes(1)
  const form = (fetchMock.mock.calls[0] as [string, RequestInit])[1].body as FormData
  const { file, lastModified, ...parts } = Object.fromEntries(form.entries())
  expect(file).toBeInstanceOf(File)
  expect(lastModified).toBeTruthy()
  return parts
}

const chooseFile = () =>
  userEvent.upload(
    document.querySelector('input[type="file"]') as HTMLInputElement,
    new File(['x'], 'canary.mny', { type: 'application/octet-stream' }),
  )
const typeMoneyPassword = () =>
  userEvent.type(screen.getByLabelText(/if the file has one/), MONEY_PASSWORD)
const importButton = () => screen.getByRole('button', { name: 'Import' })

const newBook = { baseCurrency: 'AUD', bookName: 'My finances' }

describe('protecting the book an import makes (D18.10)', () => {
  afterEach(() => {
    get.mockReset()
    vi.unstubAllGlobals()
  })

  it("uses the Money file's password by default, with nothing more to type", async () => {
    const fetchMock = stubUpload()
    await renderPage()
    await chooseFile()
    await typeMoneyPassword()
    expect(screen.getByLabelText('Use the same password as the Money file')).toBeChecked()
    expect(screen.getByText(/the Money file’s password will open it/)).toBeInTheDocument()
    expect(screen.getByText(/you will be shown a recovery key/)).toBeInTheDocument()
    expect(screen.queryByLabelText('Book password')).not.toBeInTheDocument()
    await userEvent.click(importButton())
    expect(sentParts(fetchMock)).toEqual({
      ...newBook,
      password: MONEY_PASSWORD,
      protection: 'same',
    })
  })

  it('takes a different password typed twice, and only when both are the same', async () => {
    const fetchMock = stubUpload()
    await renderPage()
    await chooseFile()
    await typeMoneyPassword()
    await userEvent.click(screen.getByLabelText('Use a different password'))
    expect(importButton()).toBeDisabled()
    await userEvent.type(screen.getByLabelText('Book password'), BOOK_PASSWORD)
    expect(importButton()).toBeDisabled()
    const again = screen.getByLabelText('Type the book password again')
    await userEvent.type(again, 'CANARY_PASSWORD_TYPO')
    expect(screen.getByText('The passwords do not match.')).toBeInTheDocument()
    expect(importButton()).toBeDisabled()
    await userEvent.clear(again)
    await userEvent.type(again, BOOK_PASSWORD)
    await userEvent.click(importButton())
    expect(sentParts(fetchMock)).toEqual({
      ...newBook,
      password: MONEY_PASSWORD,
      protection: 'other',
      bookPassword: BOOK_PASSWORD,
    })
  })

  it('asks for a book password when the Money file has none', async () => {
    const fetchMock = stubUpload()
    await renderPage()
    await chooseFile()
    expect(screen.queryByLabelText(/same password/)).not.toBeInTheDocument()
    expect(screen.getByLabelText('Use a password')).toBeChecked()
    expect(importButton()).toBeDisabled()
    await userEvent.type(screen.getByLabelText('Book password'), BOOK_PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the book password again'), BOOK_PASSWORD)
    await userEvent.click(importButton())
    expect(sentParts(fetchMock)).toEqual({
      ...newBook,
      protection: 'other',
      bookPassword: BOOK_PASSWORD,
    })
  })

  it('makes a book with no password only once the risk is confirmed', async () => {
    const fetchMock = stubUpload({ ...running, claimToken: null })
    const onStarted = vi.fn()
    await renderPage({ onStarted })
    await chooseFile()
    await typeMoneyPassword()
    await userEvent.click(screen.getByLabelText('No password'))
    expect(screen.getByText(/will be able to read your book/)).toBeInTheDocument()
    expect(screen.queryByText(/you will be shown a recovery key/)).not.toBeInTheDocument()
    expect(importButton()).toBeDisabled()
    await userEvent.click(screen.getByRole('checkbox'))
    await userEvent.click(importButton())
    expect(sentParts(fetchMock)).toEqual({
      ...newBook,
      password: MONEY_PASSWORD,
      protection: 'none',
      confirmNotEncrypted: 'true',
    })
    await waitFor(() => expect(onStarted).toHaveBeenCalledWith(null))
  })

  it('asks for the confirmation again after another choice was made', async () => {
    await renderPage()
    await userEvent.click(screen.getByLabelText('No password'))
    await userEvent.click(screen.getByRole('checkbox'))
    await userEvent.click(screen.getByLabelText('Use a password'))
    await userEvent.click(screen.getByLabelText('No password'))
    expect(screen.getByRole('checkbox')).not.toBeChecked()
  })

  it('asks the browser to save none of the passwords (#250)', async () => {
    await renderPage()
    const fields = [...document.querySelectorAll('input[type="password"]')]
    expect(fields).toHaveLength(3)
    for (const field of fields) expect(field).toHaveAttribute('autocomplete', 'new-password')
  })

  it('hands over the claim token, and keeps no secret in a cache', async () => {
    stubUpload()
    const onStarted = vi.fn()
    const client = await renderPage({ onStarted })
    await chooseFile()
    await typeMoneyPassword()
    await userEvent.click(screen.getByLabelText('Use a different password'))
    await userEvent.type(screen.getByLabelText('Book password'), BOOK_PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the book password again'), BOOK_PASSWORD)
    await userEvent.click(importButton())
    await waitFor(() => expect(onStarted).toHaveBeenCalledWith(CLAIM_TOKEN))
    expect(await screen.findByText('Reading the Money file…')).toBeInTheDocument()
    // Nor in the page, now that the server has them.
    expect(screen.getByLabelText(/if the file has one/)).toHaveValue('')
    expect(document.body.innerHTML).not.toContain(BOOK_PASSWORD)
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
      // A box the request did not empty would show its text.
      (_key, value: unknown) => (value instanceof Secret ? `Secret(${value.take()})` : value),
    )
    expect(cached).toContain('RUNNING')
    for (const secret of [MONEY_PASSWORD, BOOK_PASSWORD, CLAIM_TOKEN])
      expect(cached).not.toContain(secret)
  })

  it('says that a failed import made no book', async () => {
    await renderPage({ status: { ...idle, state: 'FAILED', reason: 'EXTRACT_FAILED' } })
    expect(screen.getByText('No book was made, so you can try again.')).toBeInTheDocument()
    expect(screen.queryByText('Your book was not changed.')).not.toBeInTheDocument()
  })
})

describe('importing again into a book', () => {
  afterEach(() => {
    get.mockReset()
    vi.unstubAllGlobals()
  })

  it('says an encrypted book keeps its own password, and offers no choice', async () => {
    const fetchMock = stubUpload(running)
    await renderPage({ book: { state: 'UNLOCKED', encrypted: true } })
    expect(screen.getByText(/This book keeps its own password/)).toBeInTheDocument()
    expect(screen.queryByRole('radio')).not.toBeInTheDocument()
    await chooseFile()
    await typeMoneyPassword()
    await userEvent.click(importButton())
    expect(sentParts(fetchMock)).toEqual({ password: MONEY_PASSWORD })
  })

  it('says nothing of a book password for a book that has none', async () => {
    await renderPage({ book: { state: 'UNLOCKED', encrypted: false } })
    expect(screen.queryByText(/This book keeps its own password/)).not.toBeInTheDocument()
  })
})
