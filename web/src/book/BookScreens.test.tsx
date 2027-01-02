import { MantineProvider } from '@mantine/core'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, render, renderHook, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import type { ReactNode } from 'react'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { SecuritySettings } from './SecuritySettings'
import { SetupPage } from './SetupPage'
import { UnlockPage } from './UnlockPage'
import {
  applyBookStatus,
  BOOK_STATE_KEY,
  MACHINE_KEY_KEY,
  RECOVERY_KEY_FILE,
  Secret,
  setRekeyDone,
  useBookState,
  useChangePassword,
  useFinishRotate,
  useKnownBookState,
  useLock,
} from './useBook'

// Synthetic values only: canary password and a made-up recovery key.
const PASSWORD = 'CANARY_PASSWORD_9c1e'
const KEY = 'ABCD-EFGH-JKMN-PQRS-TVWX-YZ01-2345-6789-ABCD-EFGH-JKMN-PQRS-TVWX-Z9Y8'
const ISSUANCE = '7f0c1d52-synthetic-issuance'
const HEX = 'ab'.repeat(32)
const COPY_LEFT = /An unencrypted copy of this book is still beside it/

const post = vi.fn()
const get = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    POST: (...args: unknown[]) => post(...args),
  },
}))

function newClient() {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  return client
}

/** A client whose window the server said may send secrets (standalone, or loopback). */
function allowedClient(state: 'NO_BOOK' | 'LOCKED' | 'UNLOCKED', encrypted: boolean) {
  const client = newClient()
  client.setQueryData(BOOK_STATE_KEY, { state, encrypted, secretsAllowed: true })
  return client
}

function renderWith(node: ReactNode, client: QueryClient) {
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>{node}</QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  return client
}

/**
 * Everything the mutation cache keeps: each mutation's variables and answer. A {@link Secret} box is
 * opened, since its text is a private field that JSON would leave out: one the request did not
 * empty shows its text here.
 */
function mutationCacheText(client: QueryClient) {
  return JSON.stringify(
    client
      .getMutationCache()
      .getAll()
      .map((m) => [m.state.variables, m.state.data, m.state.context]),
    (_key, value: unknown) => (value instanceof Secret ? `Secret(${value.take()})` : value),
  )
}

/** Starts again with a fresh page, for a second look in one test. */
function cleanupAndRender(node: ReactNode, client: QueryClient) {
  cleanup()
  renderWith(node, client)
}

const refused = (code: string, params: Record<string, string> = {}) => ({
  data: undefined,
  error: { code, params },
})

beforeEach(() => {
  post.mockReset()
  get.mockReset()
  setRekeyDone(null)
})

/** A client whose window the server said may not send secrets (server mode, plain HTTP, LAN). */
function blockedClient(state: 'NO_BOOK' | 'LOCKED' | 'UNLOCKED', encrypted: boolean) {
  const client = newClient()
  client.setQueryData(BOOK_STATE_KEY, { state, encrypted, secretsAllowed: false })
  return client
}

describe('a window that may not send secrets', () => {
  it('says so on the unlock screen instead of asking for the password', () => {
    renderWith(<UnlockPage />, blockedClient('LOCKED', true))
    expect(screen.getByTestId('secrets-blocked')).toHaveTextContent(/not encrypted/)
    expect(screen.queryByLabelText('Password')).toBeNull()
    expect(screen.queryByRole('button', { name: 'Unlock' })).toBeNull()
  })

  it('leaves setup, with a password or without, to the server itself', () => {
    renderWith(<SetupPage />, blockedClient('NO_BOOK', false))
    expect(screen.getByTestId('secrets-blocked')).toBeInTheDocument()
    expect(screen.queryByLabelText('Password')).toBeNull()
    expect(screen.queryByRole('button', { name: 'Continue' })).toBeNull()
    expect(screen.queryByRole('button', { name: 'Continue without a password' })).toBeNull()
  })

  it('does not ask for the password to show the recovery key', () => {
    renderWith(<SecuritySettings />, blockedClient('UNLOCKED', true))
    expect(screen.getByTestId('secrets-blocked')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Show recovery key' })).toBeNull()
    expect(post).not.toHaveBeenCalled()
  })
})

describe('UnlockPage', () => {
  it('is ready to type in: the password, or the recovery key once that is asked for', async () => {
    renderWith(<UnlockPage />, allowedClient('LOCKED', true))
    expect(screen.getByLabelText('Password')).toHaveFocus()
    await userEvent.click(screen.getByRole('button', { name: 'Forgot password?' }))
    expect(screen.getByLabelText('Recovery key')).toHaveFocus()
    await userEvent.click(screen.getByRole('button', { name: 'Use the password instead' }))
    expect(screen.getByLabelText('Password')).toHaveFocus()
  })

  it('unlocks with the password, which the browser is not offered to save', async () => {
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true } })
    const client = renderWith(<UnlockPage />, allowedClient('LOCKED', true))
    const input = screen.getByLabelText('Password')
    expect(input).toHaveAttribute('autocomplete', 'new-password')
    await userEvent.type(input, PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    await waitFor(() =>
      expect(client.getQueryData(BOOK_STATE_KEY)).toEqual({
        state: 'UNLOCKED',
        encrypted: true,
        secretsAllowed: true,
      }),
    )
    expect(post).toHaveBeenCalledWith('/api/book/unlock', { body: { password: PASSWORD } })
    expect(input).toHaveValue('')
  })

  it('shows a wrong password, and a throttle with its seconds, from the catalogue', async () => {
    post.mockResolvedValueOnce(refused('UNLOCK_FAILED'))
    post.mockResolvedValueOnce(refused('UNLOCK_THROTTLED', { retryAfterSeconds: '4' }))
    const client = renderWith(<UnlockPage />, allowedClient('LOCKED', true))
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
    const client = renderWith(<UnlockPage />, allowedClient('LOCKED', true))
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    expect(
      await screen.findByRole('heading', { name: 'Unlock with the recovery key' }),
    ).toBeInTheDocument()
    expect(mutationCacheText(client)).not.toContain(PASSWORD)
    expect(screen.getByText(/the book is lost/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Use the password instead' })).toBeNull()
    await userEvent.type(screen.getByLabelText('Recovery key'), KEY)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    await waitFor(() =>
      expect(post).toHaveBeenLastCalledWith('/api/book/unlock', { body: { recoveryKey: KEY } }),
    )
    expect(mutationCacheText(client)).not.toContain(KEY)
  })

  it('keeps a lock that came over the socket while its unlock was answered', async () => {
    let answer: (value: unknown) => void = () => {}
    post.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    const client = renderWith(<UnlockPage />, allowedClient('LOCKED', true))
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    await waitFor(() => expect(post).toHaveBeenCalled())
    // The book opened, then another window locked it; the socket's lock arrives first.
    applyBookStatus(client, { state: 'UNLOCKED', encrypted: true })
    applyBookStatus(client, { state: 'LOCKED', encrypted: true })
    answer({ data: { state: 'UNLOCKED', encrypted: true } })
    await waitFor(() => expect(client.isMutating()).toBe(0))
    expect(client.getQueryData(BOOK_STATE_KEY)).toEqual({
      state: 'LOCKED',
      encrypted: true,
      secretsAllowed: true,
    })
  })

  it('offers the recovery key through Forgot password?', async () => {
    renderWith(<UnlockPage />, allowedClient('LOCKED', true))
    await userEvent.click(screen.getByRole('button', { name: 'Forgot password?' }))
    expect(screen.getByLabelText('Recovery key')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Use the password instead' }))
    expect(screen.getByLabelText('Password')).toBeInTheDocument()
  })
})

describe('SetupPage', () => {
  it('asks for the password twice and warns, without refusing, when it is short', async () => {
    renderWith(<SetupPage />, allowedClient('NO_BOOK', false))
    await userEvent.type(screen.getByLabelText('Password'), 'short')
    expect(screen.getByText(/This password is short/)).toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Type the password again'), 'shorx')
    expect(screen.getByText('The passwords do not match.')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Continue' }))
    expect(post).not.toHaveBeenCalled()
  })

  it('shows the recovery key, downloads it under the fixed name, and needs its last group', async () => {
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY, issuanceId: ISSUANCE } })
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
    const client = renderWith(<SetupPage />, allowedClient('NO_BOOK', false))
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
        body: { issuanceId: ISSUANCE, lastGroup: 'z9y8' },
      }),
    )
    await waitFor(() =>
      expect(client.getQueryData(BOOK_STATE_KEY)).toEqual({
        state: 'UNLOCKED',
        encrypted: true,
        secretsAllowed: true,
      }),
    )
    // The group is part of the key: forgotten once the screen that sent it is gone.
    cleanup()
    await waitFor(() => expect(mutationCacheText(client)).not.toContain('z9y8'))
  })

  it('makes a plain book only after the confirmation that states the risk', async () => {
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: false } })
    renderWith(<SetupPage />, allowedClient('NO_BOOK', false))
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
    const client = renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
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
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', false))
    expect(screen.getByText(/This book is not encrypted/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Show recovery key' })).toBeNull()
  })
})

describe('SecuritySettings: changing the encryption (D18.6)', () => {
  const NEW_PASSWORD = 'CANARY_NEW_PASSWORD_4b7f'

  it('encrypts a plain book after the recovery key is confirmed, and says what stays on the disk', async () => {
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY, issuanceId: ISSUANCE } })
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true } })
    const client = renderWith(<SecuritySettings />, allowedClient('UNLOCKED', false))
    // Before anything is sent: the old plain copy may remain, and earlier backups are unencrypted.
    expect(screen.getByText(/may remain on the disk/)).toBeInTheDocument()
    expect(
      screen.getByText(/Backups and copies of the book made before now are still unencrypted/),
    ).toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the password again'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Continue' }))
    expect(post).toHaveBeenCalledWith('/api/book/encrypt/key', { body: { password: PASSWORD } })
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
    expect(mutationCacheText(client)).not.toContain(KEY)
    expect(mutationCacheText(client)).not.toContain(PASSWORD)

    await userEvent.type(screen.getByLabelText(/last group of four/), 'z9y8')
    await userEvent.click(screen.getByRole('button', { name: 'Encrypt the book' }))
    await waitFor(() =>
      expect(post).toHaveBeenLastCalledWith('/api/book/encrypt', {
        body: { issuanceId: ISSUANCE, lastGroup: 'z9y8' },
      }),
    )
    await waitFor(() =>
      expect(client.getQueryData(BOOK_STATE_KEY)).toEqual({
        state: 'UNLOCKED',
        encrypted: true,
        secretsAllowed: true,
      }),
    )
    expect(await screen.findByText('The book is now encrypted.')).toBeInTheDocument()
  })

  it('says that a key another window has superseded was not used', async () => {
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY, issuanceId: ISSUANCE } })
    post.mockResolvedValueOnce(refused('RECOVERY_KEY_SUPERSEDED'))
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', false))
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the password again'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Continue' }))
    await userEvent.type(await screen.findByLabelText(/last group of four/), 'z9y8')
    await userEvent.click(screen.getByRole('button', { name: 'Encrypt the book' }))
    expect(await screen.findByText(/This recovery key was not used/)).toBeInTheDocument()
  })

  it('reports a failed encryption after Settings remounts', async () => {
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY, issuanceId: ISSUANCE } })
    let answer: (value: unknown) => void = () => {}
    post.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    function GatedSettings() {
      return useKnownBookState()?.state === 'UNLOCKED' ? <SecuritySettings /> : null
    }
    const client = renderWith(<GatedSettings />, allowedClient('UNLOCKED', false))
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the password again'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Continue' }))
    await userEvent.type(await screen.findByLabelText(/last group of four/), 'z9y8')
    await userEvent.click(screen.getByRole('button', { name: 'Encrypt the book' }))
    act(() => applyBookStatus(client, { state: 'REKEYING', encrypted: false }))
    expect(screen.queryByRole('button', { name: 'Encrypt the book' })).not.toBeInTheDocument()
    await act(async () => answer(refused('BOOK_REKEY_FAILED')))
    act(() => applyBookStatus(client, { state: 'UNLOCKED', encrypted: false }))
    expect(await screen.findByText(/The book is as it was/)).toBeInTheDocument()
  })

  it('reports a plain copy left by a failed removal of encryption after Settings remounts', async () => {
    let answer: (value: unknown) => void = () => {}
    post.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    function GatedSettings() {
      return useKnownBookState()?.state === 'UNLOCKED' ? <SecuritySettings /> : null
    }
    const client = renderWith(<GatedSettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(screen.getByRole('button', { name: 'Remove encryption' }))
    await userEvent.click(screen.getByLabelText(/I understand that the book/))
    await userEvent.type(screen.getByLabelText('Current password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Remove encryption' }))
    act(() => applyBookStatus(client, { state: 'REKEYING', encrypted: true }))
    await act(async () => answer(refused('BOOK_REKEY_PLAIN_COPY_LEFT')))
    act(() => applyBookStatus(client, { state: 'UNLOCKED', encrypted: true, plainCopyLeft: true }))
    expect(await screen.findByText(/The book is as it was/)).toBeInTheDocument()
    expect(screen.getByText(COPY_LEFT)).toBeInTheDocument()

    // Another change reported in its place leaves the warning, which goes with the copy.
    act(() => setRekeyDone('passwordChanged'))
    expect(screen.getByText(COPY_LEFT)).toBeInTheDocument()
    act(() => applyBookStatus(client, { state: 'UNLOCKED', encrypted: true }))
    expect(screen.queryByText(COPY_LEFT)).toBeNull()
  })

  it('reports a new recovery key whose key file is pending after Settings remounts', async () => {
    post.mockResolvedValueOnce({
      data: { recoveryKey: KEY, issuanceId: ISSUANCE, machineKeyDropped: true },
    })
    let answer: (value: unknown) => void = () => {}
    post.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    function GatedSettings() {
      return useKnownBookState()?.state === 'UNLOCKED' ? <SecuritySettings /> : null
    }
    const client = renderWith(<GatedSettings />, allowedClient('UNLOCKED', true))
    client.setQueryData(MACHINE_KEY_KEY, true)
    await userEvent.click(screen.getByRole('button', { name: 'Replace recovery key' }))
    await userEvent.type(screen.getByLabelText('Current password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Get a new recovery key' }))
    await userEvent.type(await screen.findByLabelText(/last group of four/), 'z9y8')
    await userEvent.click(screen.getByRole('button', { name: 'Replace the key' }))
    act(() => applyBookStatus(client, { state: 'REKEYING', encrypted: true }))
    await act(async () => answer(refused('BOOK_REKEY_KEY_FILE_PENDING')))
    act(() => applyBookStatus(client, { state: 'UNLOCKED', encrypted: true }))
    const notice = await screen.findByRole('alert')
    expect(notice).toHaveTextContent('The recovery key is replaced.')
    expect(notice).toHaveTextContent(/its key file is not finished yet/)
    expect(client.getQueryData(MACHINE_KEY_KEY)).toBe(false)
  })

  it('changes the password with the current one, or with the recovery key', async () => {
    post.mockResolvedValue({ data: { state: 'UNLOCKED', encrypted: true } })
    const client = renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(screen.getByRole('button', { name: 'Change password' }))
    expect(screen.getByText(/the book itself is not changed/)).toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Current password'), '   ')
    await userEvent.type(screen.getByLabelText('New password'), NEW_PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the new password again'), NEW_PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Change password' }))
    await waitFor(() =>
      expect(post).toHaveBeenCalledWith('/api/book/password', {
        body: { password: '   ', newPassword: NEW_PASSWORD },
      }),
    )
    expect(await screen.findByText('The password is changed.')).toBeInTheDocument()
    for (const secret of [PASSWORD, NEW_PASSWORD]) {
      expect(mutationCacheText(client)).not.toContain(secret)
    }

    await userEvent.click(screen.getByRole('button', { name: 'Change password' }))
    await userEvent.click(screen.getByRole('button', { name: 'Use the recovery key instead' }))
    await userEvent.type(screen.getByLabelText('Recovery key'), KEY)
    await userEvent.type(screen.getByLabelText('New password'), NEW_PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the new password again'), NEW_PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Change password' }))
    await waitFor(() =>
      expect(post).toHaveBeenLastCalledWith('/api/book/password', {
        body: { recoveryKey: KEY, newPassword: NEW_PASSWORD },
      }),
    )
    expect(mutationCacheText(client)).not.toContain(KEY)
  })

  it('does not send a new password typed differently twice', async () => {
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(screen.getByRole('button', { name: 'Change password' }))
    await userEvent.type(screen.getByLabelText('Current password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('New password'), NEW_PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the new password again'), 'other')
    await userEvent.click(screen.getByRole('button', { name: 'Change password' }))
    expect(screen.getByText('The passwords do not match.')).toBeInTheDocument()
    expect(post).not.toHaveBeenCalled()
  })

  it('replaces the recovery key once the new one is confirmed', async () => {
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY, issuanceId: ISSUANCE } })
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true } })
    const client = renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(screen.getByRole('button', { name: 'Replace recovery key' }))
    await userEvent.type(screen.getByLabelText('Current password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Get a new recovery key' }))
    expect(post).toHaveBeenCalledWith('/api/book/rotate/key', { body: { password: PASSWORD } })
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
    expect(screen.getByText(/still open with the old recovery key/)).toBeInTheDocument()
    expect(mutationCacheText(client)).not.toContain(KEY)
    await userEvent.type(screen.getByLabelText(/last group of four/), 'Z9Y8')
    await userEvent.click(screen.getByRole('button', { name: 'Replace the key' }))
    await waitFor(() =>
      expect(post).toHaveBeenLastCalledWith('/api/book/rotate', {
        body: { issuanceId: ISSUANCE, lastGroup: 'Z9Y8' },
      }),
    )
    expect(await screen.findByText(/The recovery key is replaced/)).toBeInTheDocument()
  })

  it('removes encryption only once the warning is confirmed, and says when plain data reaches the disk', async () => {
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: false } })
    const client = renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(screen.getByRole('button', { name: 'Remove encryption' }))
    expect(screen.getByText(/in plain form from its first step/)).toBeInTheDocument()
    expect(screen.getByText(/the encrypted book stays in use/)).toBeInTheDocument()
    expect(screen.getByText(/the removal is complete/)).toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Current password'), PASSWORD)
    const submit = screen.getByRole('button', { name: 'Remove encryption' })
    expect(submit).toBeDisabled()
    await userEvent.click(screen.getByLabelText(/will not be encrypted/))
    await userEvent.click(submit)
    await waitFor(() =>
      expect(post).toHaveBeenCalledWith('/api/book/decrypt', {
        body: { password: PASSWORD, confirmNotEncrypted: true },
      }),
    )
    await waitFor(() =>
      expect(client.getQueryData(BOOK_STATE_KEY)).toEqual({
        state: 'UNLOCKED',
        encrypted: false,
        secretsAllowed: true,
      }),
    )
    expect(mutationCacheText(client)).not.toContain(PASSWORD)
  })

  it('hides a recovery key shown before the key was replaced', async () => {
    const SHOWN = 'CANARY_OLD_KEY_3d5f'
    post.mockResolvedValueOnce({ data: { recoveryKey: SHOWN, hex: 'CANARY_OLD_HEX_3d5f' } })
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Show recovery key' }))
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(SHOWN)
    // As the rotation's own request records it, even when this page missed the re-keying screen.
    act(() => setRekeyDone('rotated'))
    expect(document.body.textContent).not.toContain(SHOWN)
    expect(screen.getByRole('button', { name: 'Show recovery key' })).toBeInTheDocument()
  })

  it('claims no wipe anywhere on the page', async () => {
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(screen.getByRole('button', { name: 'Remove encryption' }))
    const encrypted = document.body.textContent ?? ''
    cleanupAndRender(<SecuritySettings />, allowedClient('UNLOCKED', false))
    const plain = document.body.textContent ?? ''
    for (const text of [encrypted, plain]) {
      expect(text).not.toMatch(/(securely|safely) (deleted|erased|wiped)|has been (wiped|erased)/i)
    }
  })

  it('offers no change to a window that may not send secrets', () => {
    renderWith(<SecuritySettings />, blockedClient('UNLOCKED', false))
    expect(screen.queryByRole('button', { name: 'Continue' })).toBeNull()
    cleanupAndRender(<SecuritySettings />, blockedClient('UNLOCKED', true))
    for (const name of ['Change password', 'Replace recovery key', 'Remove encryption']) {
      expect(screen.queryByRole('button', { name })).toBeNull()
    }
  })
})

describe('SecuritySettings: machine key (D18.5)', () => {
  const MACHINE_KEY = 'ZYXW-VTSR-QPNM-KJHG-FEDC-BA98-7654-3210-ZYXW-VTSR-QPNM-KJHG-FEDC-BA98'

  it('makes a machine key after the password is typed again, shows it once, and keeps it out of the cache', async () => {
    get.mockResolvedValue({ data: { present: false } })
    post.mockResolvedValueOnce({ data: { machineKey: MACHINE_KEY } })
    const client = renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    expect(await screen.findByTestId('machine-key-state')).toHaveTextContent('no machine key')
    expect(screen.getByText(/outside the folder of every book in its list/)).toBeInTheDocument()
    expect(screen.getByText(/the server does not start and no book can be opened/)).toBeVisible()
    expect(screen.getByText(/add this book's key on a new line/)).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Make a machine key' }))
    await userEvent.type(screen.getByLabelText('Book password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Make a machine key' }))
    expect(await screen.findByTestId('machine-key')).toHaveTextContent(MACHINE_KEY)
    expect(post).toHaveBeenCalledWith('/api/book/machine-key', { body: { password: PASSWORD } })
    expect(screen.getByTestId('machine-key-state')).toHaveTextContent('has a machine key')
    const cached = mutationCacheText(client)
    for (const secret of [MACHINE_KEY, PASSWORD]) expect(cached).not.toContain(secret)
    await userEvent.click(screen.getByRole('button', { name: 'Done' }))
    expect(screen.queryByTestId('machine-key')).toBeNull()
  })

  it('revokes the machine key after the password is typed again', async () => {
    get.mockResolvedValue({ data: { present: true } })
    post.mockResolvedValueOnce({ data: { present: false } })
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    expect(await screen.findByTestId('machine-key-state')).toHaveTextContent('has a machine key')
    await userEvent.click(screen.getByRole('button', { name: 'Revoke the machine key' }))
    await userEvent.type(screen.getByLabelText('Book password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Revoke the machine key' }))
    await waitFor(() =>
      expect(screen.getByTestId('machine-key-state')).toHaveTextContent('no machine key'),
    )
    expect(post).toHaveBeenCalledWith('/api/book/machine-key/revoke', {
      body: { password: PASSWORD },
    })
  })

  it('says why a machine key was not made', async () => {
    get.mockResolvedValue({ data: { present: false } })
    post.mockResolvedValueOnce(refused('UNLOCK_FAILED'))
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(await screen.findByRole('button', { name: 'Make a machine key' }))
    await userEvent.type(screen.getByLabelText('Book password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Make a machine key' }))
    expect(await screen.findByRole('alert')).toHaveTextContent("not the book's password")
    expect(screen.queryByTestId('machine-key')).toBeNull()
  })

  it('offers no machine key until it is known whether the book has one', async () => {
    get.mockResolvedValue(refused('INTERNAL_ERROR'))
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    expect(
      await screen.findByText(/could not find out whether the book has a machine key/),
    ).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Make a machine key' })).toBeNull()
    expect(screen.queryByRole('button', { name: 'Replace the machine key' })).toBeNull()
  })

  it('stops showing a new key once the book no longer has it', async () => {
    get.mockResolvedValue({ data: { present: false } })
    post.mockResolvedValueOnce({ data: { machineKey: MACHINE_KEY } })
    const client = renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(await screen.findByRole('button', { name: 'Make a machine key' }))
    await userEvent.type(screen.getByLabelText('Book password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Make a machine key' }))
    expect(await screen.findByTestId('machine-key')).toHaveTextContent(MACHINE_KEY)
    // A password changed with the recovery key makes the key file afresh, without the machine wrap.
    act(() => client.setQueryData(['machine-key'], false))
    await waitFor(() => expect(screen.queryByTestId('machine-key')).toBeNull())
  })

  it('lets no re-key or password change start while a machine key is being made', async () => {
    get.mockResolvedValue({ data: { present: false } })
    let answer: (value: unknown) => void = () => {}
    post.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(await screen.findByRole('button', { name: 'Make a machine key' }))
    await userEvent.type(screen.getByLabelText('Book password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Make a machine key' }))
    // A re-key drops the machine wrap: it must not run under a key that is on its way.
    await userEvent.click(screen.getByRole('button', { name: 'Remove encryption' }))
    await userEvent.click(screen.getByLabelText('I understand that the book will not be encrypted'))
    await userEvent.type(screen.getByLabelText('Current password'), PASSWORD)
    expect(screen.getByRole('button', { name: 'Remove encryption' })).toBeDisabled()
    act(() => answer({ data: { machineKey: MACHINE_KEY } }))
    expect(await screen.findByTestId('machine-key')).toHaveTextContent(MACHINE_KEY)
    expect(screen.getByRole('button', { name: 'Remove encryption' })).toBeEnabled()
  })

  it('is not held up by a save that is not a change to the book keys', async () => {
    get.mockResolvedValue({ data: { present: false } })
    post.mockReturnValueOnce(new Promise(() => {}))
    const client = renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    const { result } = renderHook(() => useLock(), {
      wrapper: ({ children }) => (
        <QueryClientProvider client={client}>{children}</QueryClientProvider>
      ),
    })
    act(() => result.current.mutate())
    await userEvent.click(await screen.findByRole('button', { name: 'Make a machine key' }))
    await userEvent.type(screen.getByLabelText('Book password'), PASSWORD)
    expect(screen.getByRole('button', { name: 'Make a machine key' })).toBeEnabled()
  })

  it('makes or revokes no machine key while a new recovery key waits to be confirmed', async () => {
    get.mockResolvedValue({ data: { present: true } })
    post.mockResolvedValueOnce({ data: { recoveryKey: KEY, issuanceId: ISSUANCE } })
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(screen.getByRole('button', { name: 'Replace recovery key' }))
    await userEvent.type(screen.getByLabelText('Current password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Get a new recovery key' }))
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
    // The server would drop the staged key: it must be confirmed or cancelled first.
    await userEvent.click(await screen.findByRole('button', { name: 'Revoke the machine key' }))
    await userEvent.type(screen.getByLabelText('Book password'), PASSWORD)
    expect(screen.getByTestId('machine-key-wait')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Revoke the machine key' })).toBeDisabled()
    await userEvent.click(screen.getAllByRole('button', { name: 'Cancel' })[0])
    await waitFor(() => expect(screen.queryByTestId('recovery-key')).toBeNull())
    expect(screen.queryByTestId('machine-key-wait')).toBeNull()
    expect(screen.getByRole('button', { name: 'Revoke the machine key' })).toBeEnabled()
  })

  it.each([
    ['confirmed', { data: { state: 'UNLOCKED', encrypted: true } }],
    ['in use with its key file pending', refused('BOOK_REKEY_KEY_FILE_PENDING')],
  ])(
    'lets a machine key be made once the new recovery key is %s, while the form stays',
    async (_, answer) => {
      get.mockResolvedValue({ data: { present: false } })
      post.mockResolvedValueOnce({ data: { recoveryKey: KEY, issuanceId: ISSUANCE } })
      post.mockResolvedValueOnce(answer)
      renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
      await userEvent.click(screen.getByRole('button', { name: 'Replace recovery key' }))
      await userEvent.type(screen.getByLabelText('Current password'), PASSWORD)
      await userEvent.click(screen.getByRole('button', { name: 'Get a new recovery key' }))
      expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
      await userEvent.click(await screen.findByRole('button', { name: 'Make a machine key' }))
      expect(screen.getByTestId('machine-key-wait')).toBeInTheDocument()
      // No re-keying screen in this test: the form stays mounted after the confirmation.
      await userEvent.type(screen.getByLabelText(/last group of four/), 'Z9Y8')
      await userEvent.click(screen.getByRole('button', { name: 'Replace the key' }))
      await waitFor(() => expect(screen.queryByTestId('machine-key-wait')).toBeNull())
      await userEvent.type(screen.getByLabelText('Book password'), PASSWORD)
      expect(screen.getByRole('button', { name: 'Make a machine key' })).toBeEnabled()
    },
  )

  it.each([
    [true, 'warns before the recovery key is replaced that the machine key will stop working'],
    [false, 'says nothing of the machine key when replacing the recovery key keeps it'],
  ])('machineKeyDropped %s: %s', async (machineKeyDropped) => {
    get.mockResolvedValue({ data: { present: true } })
    post.mockResolvedValueOnce({
      data: { recoveryKey: KEY, issuanceId: ISSUANCE, machineKeyDropped },
    })
    const client = renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    await userEvent.click(screen.getByRole('button', { name: 'Replace recovery key' }))
    await userEvent.type(screen.getByLabelText('Current password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Get a new recovery key' }))
    expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
    // The replacement itself has not been sent: this is the step it is confirmed in.
    expect(post).toHaveBeenCalledTimes(1)
    if (machineKeyDropped) {
      expect(screen.getByTestId('machine-key-stops')).toHaveTextContent(/someone has to unlock it/)
    } else {
      expect(screen.queryByTestId('machine-key-stops')).toBeNull()
    }
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true } })
    await userEvent.type(screen.getByLabelText(/last group of four/), 'Z9Y8')
    await userEvent.click(screen.getByRole('button', { name: 'Replace the key' }))
    await waitFor(() => expect(client.getQueryData(['machine-key'])).toBe(!machineKeyDropped))
    expect(post).toHaveBeenLastCalledWith('/api/book/rotate', {
      body: { issuanceId: ISSUANCE, lastGroup: 'Z9Y8' },
    })
  })

  it.each([true, false])(
    'before the recovery key is replaced, says if sign-in passwords stop unlocking (%s)',
    async (signInUnlockDropped) => {
      get.mockResolvedValue({ data: { present: false } })
      post.mockResolvedValueOnce({
        data: { recoveryKey: KEY, issuanceId: ISSUANCE, signInUnlockDropped },
      })
      const client = renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
      await userEvent.click(screen.getByRole('button', { name: 'Replace recovery key' }))
      await userEvent.type(screen.getByLabelText('Current password'), PASSWORD)
      await userEvent.click(screen.getByRole('button', { name: 'Get a new recovery key' }))
      expect(await screen.findByTestId('recovery-key')).toHaveTextContent(KEY)
      expect(screen.queryAllByTestId('sign-in-unlock-stops')).toHaveLength(
        signInUnlockDropped ? 1 : 0,
      )
      client.setQueryData(['sign-in-unlock'], signInUnlockDropped)
      post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true } })
      await userEvent.type(screen.getByLabelText(/last group of four/), 'Z9Y8')
      await userEvent.click(screen.getByRole('button', { name: 'Replace the key' }))
      await waitFor(() => expect(client.getQueryData(['sign-in-unlock'])).toBe(false))
    },
  )

  it.each([
    ['has a machine key', { data: { present: true } }],
    // Another window may have made one since this answer.
    ['no machine key', { data: { present: false } }],
    ['could not find out', refused('INTERNAL_ERROR')],
  ])('warns that the recovery key removes the machine key: %s', async (state, answer) => {
    get.mockResolvedValue(answer)
    renderWith(<SecuritySettings />, allowedClient('UNLOCKED', true))
    expect(await screen.findByText(new RegExp(state))).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Change password' }))
    expect(screen.queryByTestId('machine-key-stops')).toBeNull()
    await userEvent.click(screen.getByRole('button', { name: 'Use the recovery key instead' }))
    expect(screen.getByTestId('machine-key-stops')).toHaveTextContent(/use the current password/)
    await userEvent.click(screen.getByRole('button', { name: 'Use the current password instead' }))
    expect(screen.queryByTestId('machine-key-stops')).toBeNull()
  })

  it('records at once whether a finished rotation dropped the machine key', async () => {
    const client = allowedClient('UNLOCKED', true)
    client.setQueryData(['machine-key'], true)
    post.mockResolvedValue({ data: { state: 'UNLOCKED', encrypted: true } })
    const { result } = renderHook(() => useFinishRotate(), {
      wrapper: ({ children }) => (
        <QueryClientProvider client={client}>{children}</QueryClientProvider>
      ),
    })
    await act(() =>
      result.current.mutateAsync({
        issuanceId: ISSUANCE,
        lastGroup: 'Z9Y8',
        machineKeyDropped: false,
      }),
    )
    expect(client.getQueryData(['machine-key'])).toBe(true)
    await act(() =>
      result.current.mutateAsync({
        issuanceId: ISSUANCE,
        lastGroup: 'Z9Y8',
        machineKeyDropped: true,
      }),
    )
    expect(client.getQueryData(['machine-key'])).toBe(false)
  })

  it('records at once that a password changed with the recovery key dropped the machine key, and not with the password', async () => {
    const NEW_PASSWORD = 'CANARY_NEW_PASSWORD_4b7f'
    const client = allowedClient('UNLOCKED', true)
    client.setQueryData(['machine-key'], true)
    post.mockResolvedValue({ data: { state: 'UNLOCKED', encrypted: true } })
    const { result } = renderHook(() => useChangePassword(), {
      wrapper: ({ children }) => (
        <QueryClientProvider client={client}>{children}</QueryClientProvider>
      ),
    })
    await act(() =>
      result.current.mutateAsync({
        password: new Secret(PASSWORD),
        newPassword: new Secret(NEW_PASSWORD),
      }),
    )
    expect(client.getQueryData(['machine-key'])).toBe(true)
    await act(() =>
      result.current.mutateAsync({
        recoveryKey: new Secret(KEY),
        newPassword: new Secret(NEW_PASSWORD),
      }),
    )
    expect(client.getQueryData(['machine-key'])).toBe(false)
  })

  it('is not offered to a window that may not send secrets', () => {
    renderWith(<SecuritySettings />, blockedClient('UNLOCKED', true))
    expect(screen.queryByRole('button', { name: 'Make a machine key' })).toBeNull()
    expect(get).not.toHaveBeenCalledWith('/api/book/machine-key')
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

  it('drops the mutations, which keep what they saved, as the book locks', async () => {
    const client = newClient()
    client.setQueryData(BOOK_STATE_KEY, {
      state: 'UNLOCKED',
      encrypted: true,
      secretsAllowed: true,
    })
    await client
      .getMutationCache()
      .build(client, { mutationFn: async (entry: string) => entry })
      .execute('CANARY_SAVED_ENTRY_7f3a')
    expect(mutationCacheText(client)).toContain('CANARY_SAVED_ENTRY_7f3a')
    applyBookStatus(client, { state: 'LOCKED', encrypted: true })
    expect(mutationCacheText(client)).not.toContain('CANARY_SAVED_ENTRY_7f3a')
    // Whether this window may send secrets is not the book's to change.
    expect(client.getQueryData(BOOK_STATE_KEY)).toEqual({
      state: 'LOCKED',
      encrypted: true,
      secretsAllowed: true,
    })
  })
})

describe('useBookState', () => {
  it('drops book data when a fetch finds the book locked, as when a 423 sends it back', async () => {
    const client = newClient()
    client.setQueryData(BOOK_STATE_KEY, {
      state: 'UNLOCKED',
      encrypted: true,
      secretsAllowed: true,
    })
    client.setQueryData(['accounts'], { canary: 'CANARY_PAYEE_5e6f' })
    get.mockResolvedValue({ data: { state: 'LOCKED', encrypted: true, secretsAllowed: true } })
    // The cached state is stale, so mounting fetches it again, as the gate does after a 423.
    const { result } = renderHook(() => useBookState(), {
      wrapper: ({ children }) => (
        <QueryClientProvider client={client}>{children}</QueryClientProvider>
      ),
    })
    await waitFor(() => expect(result.current.data?.state).toBe('LOCKED'))
    expect(client.getQueryData(['accounts'])).toBeUndefined()
  })

  it('asks the server when a lock was answered after another state came, and drops the data', async () => {
    const client = allowedClient('UNLOCKED', true)
    client.setQueryData(['accounts'], { canary: 'CANARY_PAYEE_8d2b' })
    get.mockResolvedValue({ data: { state: 'UNLOCKED', encrypted: true, secretsAllowed: true } })
    let answer: (value: unknown) => void = () => {}
    post.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    const { result } = renderHook(() => ({ state: useBookState(), lock: useLock() }), {
      wrapper: ({ children }) => (
        <QueryClientProvider client={client}>{children}</QueryClientProvider>
      ),
    })
    await waitFor(() => expect(result.current.state.isFetching).toBe(false))
    act(() => result.current.lock.mutate())
    await waitFor(() => expect(post).toHaveBeenCalledWith('/api/book/lock'))
    // A reconnect's snapshot, from before the lock; then the socket drops before it says locked.
    act(() => applyBookStatus(client, { state: 'UNLOCKED', encrypted: true }))
    get.mockResolvedValue({ data: { state: 'LOCKED', encrypted: true, secretsAllowed: true } })
    answer({ data: { state: 'LOCKED', encrypted: true } })
    await waitFor(() => expect(result.current.state.data?.state).toBe('LOCKED'))
    expect(client.getQueryData(['accounts'])).toBeUndefined()
  })

  it('keeps a lock that arrived while an older state was on its way', async () => {
    const client = newClient()
    let answer: (value: unknown) => void = () => {}
    get.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    const { result } = renderHook(() => useBookState(), {
      wrapper: ({ children }) => (
        <QueryClientProvider client={client}>{children}</QueryClientProvider>
      ),
    })
    await waitFor(() => expect(get).toHaveBeenCalled())
    // The socket says locked; then the state read before the lock arrives.
    applyBookStatus(client, { state: 'LOCKED', encrypted: true })
    answer({ data: { state: 'UNLOCKED', encrypted: true, secretsAllowed: true } })
    await waitFor(() => expect(result.current.isFetching).toBe(false))
    expect(result.current.data).toEqual({ state: 'LOCKED', encrypted: true, secretsAllowed: true })
  })
})
