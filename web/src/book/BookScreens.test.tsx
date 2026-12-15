import { MantineProvider } from '@mantine/core'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import type { ReactNode } from 'react'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { SecuritySettings } from './SecuritySettings'
import { SetupPage } from './SetupPage'
import { UnlockPage } from './UnlockPage'
import { applyBookStatus, BOOK_STATE_KEY, RECOVERY_KEY_FILE } from './useBook'

// Synthetic values only: canary password and a made-up recovery key.
const PASSWORD = 'CANARY_PASSWORD_9c1e'
const KEY = 'ABCD-EFGH-JKMN-PQRS-TVWX-YZ01-2345-6789-ABCD-EFGH-JKMN-PQRS-TVWX-Z9Y8'
const HEX = 'ab'.repeat(32)

const post = vi.fn()
vi.mock('../api/client', () => ({
  api: { GET: vi.fn(), POST: (...args: unknown[]) => post(...args) },
}))

function newClient() {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  return client
}

function renderWith(node: ReactNode, client: QueryClient = newClient()) {
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>{node}</QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  return client
}

/** Everything the mutation cache keeps: each mutation's variables and answer. */
function mutationCacheText(client: QueryClient) {
  return JSON.stringify(
    client
      .getMutationCache()
      .getAll()
      .map((m) => [m.state.variables, m.state.data, m.state.context]),
  )
}

const refused = (code: string, params: Record<string, string> = {}) => ({
  data: undefined,
  error: { code, params },
})

beforeEach(() => post.mockReset())

describe('UnlockPage', () => {
  it('unlocks with the password, which the browser is not offered to save', async () => {
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true } })
    const client = renderWith(<UnlockPage />)
    const input = screen.getByLabelText('Password')
    expect(input).toHaveAttribute('autocomplete', 'new-password')
    await userEvent.type(input, PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    await waitFor(() =>
      expect(client.getQueryData(BOOK_STATE_KEY)).toEqual({ state: 'UNLOCKED', encrypted: true }),
    )
    expect(post).toHaveBeenCalledWith('/api/book/unlock', { body: { password: PASSWORD } })
    expect(input).toHaveValue('')
  })

  it('shows a wrong password, and a throttle with its seconds, from the catalogue', async () => {
    post.mockResolvedValueOnce(refused('UNLOCK_FAILED'))
    post.mockResolvedValueOnce(refused('UNLOCK_THROTTLED', { retryAfterSeconds: '4' }))
    const client = renderWith(<UnlockPage />)
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(
      "That is not the book's password or recovery key.",
    )
    // The failed mutation is still shown, but keeps no password.
    expect(mutationCacheText(client)).not.toContain(PASSWORD)
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    expect(await screen.findByText(/Wait 4 seconds/)).toBeInTheDocument()
    expect(document.body.textContent).not.toContain(PASSWORD)
  })

  it('turns to the recovery key when the key file is missing, and says the book is otherwise lost', async () => {
    post.mockResolvedValueOnce(refused('BOOK_KEY_FILE_MISSING'))
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true } })
    renderWith(<UnlockPage />)
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    expect(
      await screen.findByRole('heading', { name: 'Unlock with the recovery key' }),
    ).toBeInTheDocument()
    expect(screen.getByText(/the book is lost/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Use the password instead' })).toBeNull()
    await userEvent.type(screen.getByLabelText('Recovery key'), KEY)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    await waitFor(() =>
      expect(post).toHaveBeenLastCalledWith('/api/book/unlock', { body: { recoveryKey: KEY } }),
    )
  })

  it('offers the recovery key through Forgot password?', async () => {
    renderWith(<UnlockPage />)
    await userEvent.click(screen.getByRole('button', { name: 'Forgot password?' }))
    expect(screen.getByLabelText('Recovery key')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Use the password instead' }))
    expect(screen.getByLabelText('Password')).toBeInTheDocument()
  })
})

describe('SetupPage', () => {
  it('asks for the password twice and warns, without refusing, when it is short', async () => {
    renderWith(<SetupPage />)
    await userEvent.type(screen.getByLabelText('Password'), 'short')
    expect(screen.getByText(/This password is short/)).toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Type the password again'), 'shorx')
    expect(screen.getByText('The passwords do not match.')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Continue' }))
    expect(post).not.toHaveBeenCalled()
  })

  it('shows the recovery key, downloads it under the fixed name, and needs its last group', async () => {
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY } })
    post.mockResolvedValueOnce(refused('RECOVERY_NOT_CONFIRMED'))
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true } })
    const blobs: Blob[] = []
    const names: string[] = []
    URL.createObjectURL = vi.fn((b: Blob) => {
      blobs.push(b)
      return 'blob:test'
    })
    URL.revokeObjectURL = vi.fn()
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (
      this: HTMLAnchorElement,
    ) {
      names.push(this.download)
    })
    const client = renderWith(<SetupPage />)
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the password again'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Continue' }))
    expect(post).toHaveBeenCalledWith('/api/book/setup/key', { body: { password: PASSWORD } })
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
    // Never in the query cache.
    expect(
      JSON.stringify(
        client
          .getQueryCache()
          .getAll()
          .map((q) => q.state.data),
      ),
    ).not.toContain(KEY)
    // Nor in the mutation cache, which keeps a mutation's variables and answer.
    expect(mutationCacheText(client)).not.toContain(KEY)
    expect(mutationCacheText(client)).not.toContain(PASSWORD)

    await userEvent.click(screen.getByRole('button', { name: 'Download as a text file' }))
    expect(names).toEqual([RECOVERY_KEY_FILE])
    expect(await blobs[0].text()).toContain(KEY)
    click.mockRestore()

    const group = screen.getByLabelText(/last group of four/)
    await userEvent.type(group, 'XXXX')
    await userEvent.click(screen.getByRole('button', { name: 'Make the book' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(
      "That is not the recovery key's last group",
    )
    await userEvent.clear(group)
    await userEvent.type(group, 'z9y8')
    await userEvent.click(screen.getByRole('button', { name: 'Make the book' }))
    await waitFor(() =>
      expect(post).toHaveBeenLastCalledWith('/api/book/setup/encrypted', {
        body: { lastGroup: 'z9y8' },
      }),
    )
    await waitFor(() =>
      expect(client.getQueryData(BOOK_STATE_KEY)).toEqual({ state: 'UNLOCKED', encrypted: true }),
    )
  })

  it('makes a plain book only after the confirmation that states the risk', async () => {
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: false } })
    renderWith(<SetupPage />)
    await userEvent.click(screen.getByRole('button', { name: 'Continue without a password' }))
    expect(await screen.findByText(/will be able to read your book/)).toBeInTheDocument()
    expect(post).not.toHaveBeenCalled()
    await userEvent.click(screen.getByRole('button', { name: 'Make it without a password' }))
    await waitFor(() =>
      expect(post).toHaveBeenCalledWith('/api/book/setup/plain', {
        body: { confirmNotEncrypted: true },
      }),
    )
  })
})

describe('SecuritySettings', () => {
  it('shows the recovery key and its hex form after the password is typed again', async () => {
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY, hex: HEX } })
    const client = newClient()
    client.setQueryData(BOOK_STATE_KEY, { state: 'UNLOCKED', encrypted: true })
    renderWith(<SecuritySettings />, client)
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Show recovery key' }))
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
    expect(screen.getByTestId('recovery-key-hex')).toHaveTextContent(HEX)
    const cached = mutationCacheText(client)
    for (const secret of [KEY, HEX, PASSWORD]) expect(cached).not.toContain(secret)
    await userEvent.click(screen.getByRole('button', { name: 'Hide' }))
    expect(screen.queryByTestId('recovery-key')).toBeNull()
  })

  it('offers no recovery key for a plain book', () => {
    const client = newClient()
    client.setQueryData(BOOK_STATE_KEY, { state: 'UNLOCKED', encrypted: false })
    renderWith(<SecuritySettings />, client)
    expect(screen.getByText(/This book is not encrypted/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Show recovery key' })).toBeNull()
  })
})

describe('applyBookStatus', () => {
  it('drops every cached query of book data when the book is locked', () => {
    const client = newClient()
    client.setQueryData(BOOK_STATE_KEY, { state: 'UNLOCKED', encrypted: true })
    client.setQueryData(['accounts'], { canary: 'CANARY_PAYEE_1b2c' })
    applyBookStatus(client, { state: 'LOCKED', encrypted: true })
    expect(client.getQueryData(['accounts'])).toBeUndefined()
    expect(client.getQueryData(BOOK_STATE_KEY)).toEqual({ state: 'LOCKED', encrypted: true })
  })
})
