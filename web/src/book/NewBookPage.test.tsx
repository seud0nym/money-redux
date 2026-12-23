import { MantineProvider } from '@mantine/core'
import { type QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import type { ReactNode } from 'react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { BookGate } from './BookGate'
import { NewBookPage } from './NewBookPage'
import { applyBookStatus, BOOK_STATE_KEY } from './useBook'

// Synthetic values only.
const NAME = 'CANARY_BOOK_485'
const DATA = 'CANARY_BOOK_DATA_485'
const CURRENCIES = ['AUD', 'JPY', 'USD']

const post = vi.fn()
const get = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    POST: (...args: unknown[]) => post(...args),
  },
}))

const status = (newBook: boolean) => ({
  state: 'UNLOCKED' as const,
  encrypted: false,
  recoveryKeyPending: false,
  replacements: 0,
  stateNumber: 7,
  passwordChanges: 0,
  newBook,
})

/** What the server's GET routes answer. */
function server({ defaultCurrency = 'AUD' as string | null, importState = 'IDLE' } = {}) {
  get.mockImplementation(async (path: string) => {
    if (path === '/api/book/new') {
      return { data: { baseCurrencies: CURRENCIES, defaultBaseCurrency: defaultCurrency } }
    }
    if (path === '/api/import') {
      return {
        data: {
          status: { state: importState },
          marker: { accountName: 'CANARY_MARKER', accountNumber: '0000' },
          newBook: true,
          baseCurrencies: CURRENCIES,
          defaultBaseCurrency: defaultCurrency,
          chooseProtection: false,
        },
      }
    }
    if (path === '/api/book/state') return { data: { ...status(true), secretsAllowed: true } }
    return { data: undefined, error: undefined }
  })
}

function newClient() {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  return client
}

function renderWith(node: ReactNode, client: QueryClient = newClient()) {
  render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>{node}</MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  return client
}

const makeButton = () => screen.getByRole('button', { name: 'Make the book' })
const currencyInput = () => screen.findByRole('combobox', { name: 'Base currency' })

beforeEach(() => {
  post.mockReset()
  get.mockReset()
  server()
})

describe('NewBookPage', () => {
  it('asks for a name and base currency, filled in with the defaults', async () => {
    renderWith(<NewBookPage />)
    const currency = await currencyInput()
    await waitFor(() => expect(currency).toHaveValue('AUD'))
    expect(screen.getByRole('heading', { name: 'Name your book' })).toBeInTheDocument()
    expect(screen.getByLabelText('Book name')).toHaveValue('My finances')
    expect(makeButton()).toBeEnabled()
  })

  it('does not make a book with a blank name', async () => {
    renderWith(<NewBookPage />)
    await waitFor(async () => expect(await currencyInput()).toHaveValue('AUD'))
    await userEvent.clear(screen.getByLabelText('Book name'))
    expect(makeButton()).toBeDisabled()
    await userEvent.type(screen.getByLabelText('Book name'), '   ')
    expect(makeButton()).toBeDisabled()
    expect(post).not.toHaveBeenCalled()
  })

  it('does not make a book until a currency is chosen', async () => {
    server({ defaultCurrency: null })
    renderWith(<NewBookPage />)
    const currency = await currencyInput()
    expect(makeButton()).toBeDisabled()
    await userEvent.click(currency)
    await userEvent.click(await screen.findByRole('option', { name: 'JPY' }))
    expect(makeButton()).toBeEnabled()
  })

  it('posts the trimmed name and currency, and takes the answered state', async () => {
    post.mockResolvedValueOnce({ data: status(false) })
    const client = newClient()
    client.setQueryData(BOOK_STATE_KEY, { ...status(true), secretsAllowed: true })
    renderWith(<NewBookPage />, client)
    await waitFor(async () => expect(await currencyInput()).toHaveValue('AUD'))
    await userEvent.clear(screen.getByLabelText('Book name'))
    await userEvent.type(screen.getByLabelText('Book name'), `  ${NAME}  `)
    await userEvent.click(makeButton())
    await waitFor(() =>
      expect(client.getQueryData(BOOK_STATE_KEY)).toEqual({
        ...status(false),
        secretsAllowed: true,
      }),
    )
    expect(post).toHaveBeenCalledWith('/api/book/new', {
      body: { name: NAME, baseCurrency: 'AUD' },
    })
  })

  it('shows a refusal from the catalogue', async () => {
    post.mockResolvedValueOnce({ error: { code: 'BOOK_EXISTS', params: {} } })
    renderWith(<NewBookPage />)
    await waitFor(async () => expect(await currencyInput()).toHaveValue('AUD'))
    await userEvent.click(makeButton())
    const alert = await screen.findByRole('alert')
    expect(alert).not.toHaveTextContent('BOOK_EXISTS')
    expect(alert).not.toBeEmptyDOMElement()
  })

  it('turns to the Money import and back', async () => {
    renderWith(<NewBookPage />)
    await userEvent.click(
      await screen.findByRole('button', { name: 'Import from Microsoft Money' }),
    )
    expect(await screen.findByRole('heading', { name: 'Import from Money' })).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Set up an empty book instead' }))
    expect(await screen.findByRole('heading', { name: 'Name your book' })).toBeInTheDocument()
  })

  it.each(['RUNNING', 'FAILED'])('shows an import that is %s without a click', async (state) => {
    server({ importState: state })
    renderWith(<NewBookPage />)
    expect(await screen.findByRole('heading', { name: 'Import from Money' })).toBeInTheDocument()
  })
})

describe('the gate over a new book', () => {
  beforeEach(() => {
    vi.stubGlobal(
      'WebSocket',
      class {
        close() {}
      },
    )
  })
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('shows the form instead of the app, and the app once the book is made', async () => {
    post.mockResolvedValueOnce({ data: status(false) })
    renderWith(
      <BookGate>
        <p>{DATA}</p>
      </BookGate>,
    )
    expect(await screen.findByRole('heading', { name: 'Name your book' })).toBeInTheDocument()
    expect(screen.queryByText(DATA)).toBeNull()
    await waitFor(async () => expect(await currencyInput()).toHaveValue('AUD'))
    await userEvent.click(makeButton())
    expect(await screen.findByText(DATA)).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Name your book' })).toBeNull()
  })
})

describe('the state of a new book', () => {
  it('invalidates every other query when the book has been made', () => {
    const client = newClient()
    act(() => applyBookStatus(client, status(true)))
    client.setQueryData(['accounts'], [DATA])
    expect(client.getQueryState(['accounts'])?.isInvalidated).toBe(false)
    act(() => applyBookStatus(client, status(false)))
    expect(client.getQueryState(['accounts'])?.isInvalidated).toBe(true)
  })
})
